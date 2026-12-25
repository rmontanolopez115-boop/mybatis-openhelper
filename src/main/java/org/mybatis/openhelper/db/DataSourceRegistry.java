package org.mybatis.openhelper.db;

import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.ModificationTracker;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.search.FilenameIndex;
import com.intellij.psi.search.GlobalSearchScope;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.LocalSchemaModel;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Project-level registry of offline, credential-free database metadata sources
 * (local DDL directories/files, offline metadata snapshot JSON files, and in-memory mock catalogs for tests).
 * Never opens network sockets, loads JDBC drivers, or stores credentials.
 */
@State(
        name = "MyBatisOpenHelperDataSources",
        storages = @Storage("mybatisOpenHelperDataSources.xml")
)
public final class DataSourceRegistry implements PersistentStateComponent<DataSourceRegistry.State>, ModificationTracker {
    public static final String DEFAULT_LOCAL_DDL_ID = "default-local-ddl";

    public static final class DataSourceEntry {
        public String id = "";
        public String displayName = "";
        public DatabaseMetadataModel.DataSourceKind kind = DatabaseMetadataModel.DataSourceKind.LOCAL_DDL;
        public MyBatisSettingsState.PaginationDialect dialect = MyBatisSettingsState.PaginationDialect.MYSQL;
        public String schemaName = "";
        public List<String> pathPatterns = new ArrayList<>();
        public List<String> namespacePrefixes = new ArrayList<>();
        public boolean enabled = true;

        public DataSourceEntry() {}

        static DataSourceEntry fromDescriptor(@NotNull DatabaseMetadataModel.DataSourceDescriptor d) {
            DataSourceEntry e = new DataSourceEntry();
            e.id = d.id;
            e.displayName = d.displayName;
            e.kind = d.kind;
            e.dialect = d.dialect;
            e.schemaName = d.schemaName != null ? d.schemaName : "";
            e.pathPatterns = new ArrayList<>(d.pathPatterns);
            e.namespacePrefixes = new ArrayList<>(d.namespacePrefixes);
            e.enabled = d.enabled;
            return e;
        }

        DatabaseMetadataModel.DataSourceDescriptor toDescriptor() {
            return new DatabaseMetadataModel.DataSourceDescriptor(
                    id, displayName,
                    kind != null ? kind : DatabaseMetadataModel.DataSourceKind.LOCAL_DDL,
                    dialect != null ? dialect : MyBatisSettingsState.PaginationDialect.MYSQL,
                    schemaName,
                    pathPatterns != null ? pathPatterns : Collections.emptyList(),
                    namespacePrefixes != null ? namespacePrefixes : Collections.emptyList(),
                    enabled
            );
        }
    }

    public static final class State {
        public String activeDataSourceId = DEFAULT_LOCAL_DDL_ID;
        public List<DataSourceEntry> entries = new ArrayList<>();
    }

    private final Project project;
    private State state = new State();
    private final Map<String, DatabaseMetadataModel.SchemaCatalog> mockCatalogs = new ConcurrentHashMap<>();
    private final AtomicLong modCount = new AtomicLong(0);

    public DataSourceRegistry(@NotNull Project project) {
        this.project = project;
    }

    @NotNull
    public static DataSourceRegistry getInstance(@NotNull Project project) {
        return project.getService(DataSourceRegistry.class);
    }

    @Override
    public @Nullable State getState() {
        return state;
    }

    @Override
    public void loadState(@NotNull State loaded) {
        State clean = new State();
        clean.activeDataSourceId = loaded.activeDataSourceId != null && !loaded.activeDataSourceId.isBlank()
                ? loaded.activeDataSourceId : DEFAULT_LOCAL_DDL_ID;
        if (loaded.entries != null) {
            for (DataSourceEntry e : loaded.entries) {
                if (e == null || e.id == null || e.id.isBlank()) continue;
                try {
                    e.toDescriptor(); // Enforce offline/credential-free validation on load
                    clean.entries.add(e);
                } catch (IllegalArgumentException ignored) {
                    // Drop unsafe persisted entries rather than allowing invalid config
                }
            }
        }
        this.state = clean;
        modCount.incrementAndGet();
    }

    @Override
    public long getModificationCount() {
        return modCount.get();
    }

    public boolean hasConfiguredOrMockDataSources() {
        return !state.entries.isEmpty() || !mockCatalogs.isEmpty();
    }

    public synchronized void registerDataSource(@NotNull DatabaseMetadataModel.DataSourceDescriptor descriptor) {
        if (DEFAULT_LOCAL_DDL_ID.equals(descriptor.id)) {
            throw new IllegalArgumentException("Cannot overwrite reserved built-in data source id: " + DEFAULT_LOCAL_DDL_ID);
        }
        state.entries.removeIf(e -> descriptor.id.equals(e.id));
        state.entries.add(DataSourceEntry.fromDescriptor(descriptor));
        modCount.incrementAndGet();
    }

    public synchronized boolean removeDataSource(@NotNull String id) {
        boolean removed = state.entries.removeIf(e -> id.equals(e.id));
        if (id.equals(state.activeDataSourceId)) {
            state.activeDataSourceId = DEFAULT_LOCAL_DDL_ID;
        }
        if (removed) modCount.incrementAndGet();
        return removed;
    }

    public synchronized void setActiveDataSourceId(@Nullable String id) {
        state.activeDataSourceId = (id == null || id.isBlank()) ? DEFAULT_LOCAL_DDL_ID : id.trim();
        modCount.incrementAndGet();
    }

    @NotNull
    public synchronized String getActiveDataSourceId() {
        return state.activeDataSourceId != null ? state.activeDataSourceId : DEFAULT_LOCAL_DDL_ID;
    }

    /**
     * Registers an isolated in-memory mock metadata catalog (for testing and offline simulations).
     * Never persisted to disk and never connects to any real database.
     */
    public void registerMockCatalog(@NotNull DatabaseMetadataModel.SchemaCatalog catalog) {
        mockCatalogs.put(catalog.descriptor.id, catalog);
        modCount.incrementAndGet();
    }

    public void unregisterMockCatalog(@NotNull String id) {
        if (mockCatalogs.remove(id) != null) {
            modCount.incrementAndGet();
        }
    }

    public synchronized void clearAllCustomAndMockDataSources() {
        state.entries.clear();
        state.activeDataSourceId = DEFAULT_LOCAL_DDL_ID;
        mockCatalogs.clear();
        modCount.incrementAndGet();
    }

    @NotNull
    public synchronized List<DatabaseMetadataModel.DataSourceDescriptor> listDataSources() {
        Map<String, DatabaseMetadataModel.DataSourceDescriptor> ordered = new LinkedHashMap<>();
        ordered.put(DEFAULT_LOCAL_DDL_ID, defaultLocalDdlDescriptor());
        for (DataSourceEntry e : state.entries) {
            ordered.put(e.id, e.toDescriptor());
        }
        for (DatabaseMetadataModel.SchemaCatalog mock : mockCatalogs.values()) {
            ordered.put(mock.descriptor.id, mock.descriptor);
        }
        return new ArrayList<>(ordered.values());
    }

    @NotNull
    public DatabaseMetadataModel.DataSourceDescriptor defaultLocalDdlDescriptor() {
        MyBatisSettingsState.PaginationDialect dialect = MyBatisSettingsState.getInstance().paginationDialect;
        return new DatabaseMetadataModel.DataSourceDescriptor(
                DEFAULT_LOCAL_DDL_ID,
                "Project Local DDL (*.sql / *.ddl)",
                DatabaseMetadataModel.DataSourceKind.LOCAL_DDL,
                dialect != null ? dialect : MyBatisSettingsState.PaginationDialect.MYSQL,
                null,
                Collections.emptyList(),
                Collections.emptyList(),
                true
        );
    }

    @Nullable
    public DatabaseMetadataModel.SchemaCatalog loadCatalog(@NotNull String dataSourceId) {
        DatabaseMetadataModel.SchemaCatalog mock = mockCatalogs.get(dataSourceId);
        if (mock != null) {
            return mock;
        }
        if (DEFAULT_LOCAL_DDL_ID.equals(dataSourceId)) {
            return loadLocalDdlCatalog(defaultLocalDdlDescriptor());
        }
        DatabaseMetadataModel.DataSourceDescriptor desc = findDescriptor(dataSourceId);
        if (desc == null) return null;
        return loadForDescriptor(desc);
    }

    @NotNull
    public DatabaseMetadataModel.SchemaCatalog loadActiveCatalog() {
        String activeId = getActiveDataSourceId();
        DatabaseMetadataModel.SchemaCatalog active = loadCatalog(activeId);
        if (active != null && active.descriptor.enabled) {
            return active;
        }
        return loadLocalDdlCatalog(defaultLocalDdlDescriptor());
    }

    @NotNull
    public List<DatabaseMetadataModel.SchemaCatalog> loadAllEnabledCatalogs() {
        List<DatabaseMetadataModel.SchemaCatalog> out = new ArrayList<>();
        for (DatabaseMetadataModel.DataSourceDescriptor desc : listDataSources()) {
            if (!desc.enabled) continue;
            // Skip default-local-ddl in multi-source enumeration only if custom sources exist and default is not active
            DatabaseMetadataModel.SchemaCatalog cat = loadCatalog(desc.id);
            if (cat != null) out.add(cat);
        }
        return out;
    }

    /**
     * Resolves the deterministic offline {@link DatabaseMetadataModel.SchemaCatalog} for a given
     * mapper namespace or Java FQN:
     * <ol>
     *   <li>Matches enabled custom/mock data sources by longest {@code namespacePrefixes} match
     *       (failing closed with {@code ambiguous=true} on equal-length ties across distinct sources).</li>
     *   <li>Falls back to the active data source if enabled.</li>
     *   <li>Falls back to the built-in project local DDL catalog.</li>
     * </ol>
     */
    @NotNull
    public DatabaseMetadataModel.CatalogResolution resolveForNamespace(@Nullable String namespaceOrFqn) {
        if (namespaceOrFqn != null && !namespaceOrFqn.isBlank()) {
            String target = namespaceOrFqn.trim();
            int bestLen = -1;
            List<DatabaseMetadataModel.DataSourceDescriptor> winners = new ArrayList<>();

            for (DatabaseMetadataModel.DataSourceDescriptor desc : listDataSources()) {
                if (!desc.enabled || desc.namespacePrefixes.isEmpty()) continue;
                int matchedLen = longestMatchingPrefixLength(target, desc.namespacePrefixes);
                if (matchedLen > bestLen) {
                    bestLen = matchedLen;
                    winners.clear();
                    winners.add(desc);
                } else if (matchedLen == bestLen && matchedLen > 0) {
                    winners.add(desc);
                }
            }

            if (winners.size() == 1) {
                DatabaseMetadataModel.SchemaCatalog cat = loadCatalog(winners.get(0).id);
                return cat != null ? DatabaseMetadataModel.CatalogResolution.resolved(cat)
                        : DatabaseMetadataModel.CatalogResolution.empty();
            }
            if (winners.size() > 1) {
                List<String> ids = new ArrayList<>();
                for (DatabaseMetadataModel.DataSourceDescriptor w : winners) ids.add(w.id);
                return DatabaseMetadataModel.CatalogResolution.ambiguous(
                        ids,
                        "Namespace '" + target + "' ambiguously matches multiple offline data sources: "
                                + String.join(", ", ids));
            }
        }

        // Also check auto-discovered *.schema.json when active is default and no local DDL exists?
        // Keep active resolution predictable and explicit:
        DatabaseMetadataModel.SchemaCatalog active = loadActiveCatalog();
        return DatabaseMetadataModel.CatalogResolution.resolved(active);
    }

    @Nullable
    private synchronized DatabaseMetadataModel.DataSourceDescriptor findDescriptor(@NotNull String id) {
        for (DataSourceEntry e : state.entries) {
            if (id.equals(e.id)) return e.toDescriptor();
        }
        DatabaseMetadataModel.SchemaCatalog mock = mockCatalogs.get(id);
        return mock != null ? mock.descriptor : null;
    }

    @NotNull
    private DatabaseMetadataModel.SchemaCatalog loadForDescriptor(@NotNull DatabaseMetadataModel.DataSourceDescriptor desc) {
        if (desc.kind == DatabaseMetadataModel.DataSourceKind.METADATA_SNAPSHOT) {
            return loadJsonSnapshotCatalog(desc);
        }
        return loadLocalDdlCatalog(desc);
    }

    @NotNull
    private DatabaseMetadataModel.SchemaCatalog loadLocalDdlCatalog(@NotNull DatabaseMetadataModel.DataSourceDescriptor desc) {
        List<VirtualFile> ddlFiles = findMatchingFiles(desc.pathPatterns, List.of("sql", "ddl"));
        LocalSchemaModel.Builder builder = new LocalSchemaModel.Builder();
        FileDocumentManager fdm = FileDocumentManager.getInstance();
        PsiManager psiManager = PsiManager.getInstance(project);

        for (VirtualFile vf : ddlFiles) {
            ProgressManager.checkCanceled();
            if (!vf.isValid() || vf.isDirectory()) continue;
            String text = readCurrentText(vf, fdm, psiManager);
            if (text != null && !text.isBlank()) {
                builder.addSource(vf, text);
            }
        }
        return DatabaseMetadataModel.SchemaCatalog.fromLocalSchema(desc, builder.build());
    }

    @NotNull
    private DatabaseMetadataModel.SchemaCatalog loadJsonSnapshotCatalog(@NotNull DatabaseMetadataModel.DataSourceDescriptor desc) {
        List<VirtualFile> jsonFiles = findMatchingFiles(desc.pathPatterns, List.of("json"));
        FileDocumentManager fdm = FileDocumentManager.getInstance();
        PsiManager psiManager = PsiManager.getInstance(project);

        List<DatabaseMetadataModel.TableMetadata> allTables = new ArrayList<>();
        List<VirtualFile> usedFiles = new ArrayList<>();
        List<String> warnings = new ArrayList<>();

        for (VirtualFile vf : jsonFiles) {
            ProgressManager.checkCanceled();
            if (!vf.isValid() || vf.isDirectory()) continue;
            // When pathPatterns is empty, only auto-read *.schema.json files so arbitrary package.json files are untouched
            if (desc.pathPatterns.isEmpty() && !vf.getName().endsWith(".schema.json")) continue;

            String text = readCurrentText(vf, fdm, psiManager);
            if (text == null || text.isBlank()) continue;
            OfflineSnapshotParser.ParseResult parsed = OfflineSnapshotParser.parse(desc, text, vf);
            if (!parsed.errors.isEmpty()) {
                warnings.addAll(parsed.errors);
            }
            if (parsed.catalog != null) {
                allTables.addAll(parsed.catalog.allTables());
                usedFiles.add(vf);
            }
        }
        return new DatabaseMetadataModel.SchemaCatalog(desc, allTables, usedFiles, warnings);
    }

    @NotNull
    private List<VirtualFile> findMatchingFiles(@NotNull List<String> pathPatterns, @NotNull List<String> extensions) {
        GlobalSearchScope scope = GlobalSearchScope.projectScope(project);
        Set<VirtualFile> found = new LinkedHashSet<>();
        for (String ext : extensions) {
            found.addAll(FilenameIndex.getAllFilesByExt(project, ext, scope));
        }
        List<VirtualFile> filtered = new ArrayList<>();
        for (VirtualFile vf : found) {
            if (!vf.isValid() || vf.isDirectory()) continue;
            if (matchesPathPatterns(vf, pathPatterns)) {
                filtered.add(vf);
            }
        }
        filtered.sort(Comparator.comparing(VirtualFile::getPath));
        return filtered;
    }

    private boolean matchesPathPatterns(@NotNull VirtualFile vf, @NotNull List<String> patterns) {
        if (patterns.isEmpty()) return true;
        String path = vf.getPath().replace('\\', '/');
        String basePath = project.getBasePath();
        String rel = path;
        if (basePath != null) {
            String normBase = basePath.replace('\\', '/');
            if (!normBase.endsWith("/")) normBase += "/";
            if (path.startsWith(normBase)) {
                rel = path.substring(normBase.length());
            }
        }
        for (String p : patterns) {
            String norm = p.replace('\\', '/');
            while (norm.startsWith("/")) norm = norm.substring(1);
            if (rel.equals(norm) || rel.startsWith(norm) || path.endsWith("/" + norm) || path.contains("/" + norm)) {
                return true;
            }
        }
        return false;
    }

    private static int longestMatchingPrefixLength(@NotNull String target, @NotNull List<String> prefixes) {
        int best = -1;
        for (String raw : prefixes) {
            String p = raw.endsWith(".") ? raw.substring(0, raw.length() - 1) : raw;
            if (target.equals(p) || target.startsWith(p + ".")) {
                if (p.length() > best) best = p.length();
            }
        }
        return best;
    }

    @Nullable
    private static String readCurrentText(@NotNull VirtualFile vf,
                                          @NotNull FileDocumentManager fdm,
                                          @NotNull PsiManager psiManager) {
        Document doc = fdm.getCachedDocument(vf);
        if (doc != null) return doc.getText();
        PsiFile psiFile = psiManager.findFile(vf);
        if (psiFile != null) return psiFile.getText();
        try {
            return VfsUtilCore.loadText(vf);
        } catch (IOException ignored) {
            return null;
        }
    }
}
