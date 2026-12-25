package org.mybatis.openhelper.sql;

import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleManager;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectRootModificationTracker;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.util.ModificationTracker;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.search.FilenameIndex;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.CachedValue;
import com.intellij.psi.util.CachedValueProvider;
import com.intellij.psi.util.CachedValuesManager;
import com.intellij.psi.util.PsiModificationTracker;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.db.DataSourceRegistry;
import org.mybatis.openhelper.db.DatabaseMetadataModel;
import org.mybatis.openhelper.navigation.MapperXmlSupport;

import java.io.IOException;
import java.util.*;

/**
 * Project-scoped cache of local DDL schemas parsed from {@code .sql} and {@code .ddl} files.
 * Reads live open documents first so unsaved DDL edits invalidate and reflect immediately.
 */
public final class LocalSchemaIndex {
    private static final Key<CachedValue<LocalSchemaModel.LocalSchema>> CACHE_KEY =
            Key.create("mybatis.openhelper.localSchema");
    private static final Key<CachedValue<LocalSchemaModel.LocalSchema>> MODULE_CACHE_KEY =
            Key.create("mybatis.openhelper.moduleLocalSchema");

    private LocalSchemaIndex() {}

    @NotNull
    public static LocalSchemaModel.LocalSchema getSchema(@NotNull Project project) {
        DataSourceRegistry registry = DataSourceRegistry.getInstance(project);
        if (registry.hasConfiguredOrMockDataSources()) {
            DatabaseMetadataModel.SchemaCatalog active = registry.loadActiveCatalog();
            return toLocalSchemaWithViews(project, active);
        }
        return getProjectLocalDdlSchema(project);
    }

    /**
     * Resolves the offline schema bound to a mapper namespace or Java FQN via {@link DataSourceRegistry}.
     * Fails closed (returns {@link LocalSchemaModel.LocalSchema#EMPTY}) when multiple data sources match ambiguously.
     */
    @NotNull
    public static LocalSchemaModel.LocalSchema getSchemaForNamespace(@NotNull Project project,
                                                                     @Nullable String namespaceOrFqn) {
        DataSourceRegistry registry = DataSourceRegistry.getInstance(project);
        if (!registry.hasConfiguredOrMockDataSources()) {
            return getProjectLocalDdlSchema(project);
        }
        DatabaseMetadataModel.CatalogResolution res = registry.resolveForNamespace(namespaceOrFqn);
        if (res.ambiguous || res.catalog == null) {
            return LocalSchemaModel.LocalSchema.EMPTY;
        }
        return toLocalSchemaWithViews(project, res.catalog);
    }

    @NotNull
    private static LocalSchemaModel.LocalSchema toLocalSchemaWithViews(@NotNull Project project,
                                                                       @NotNull DatabaseMetadataModel.SchemaCatalog catalog) {
        LocalSchemaModel.LocalSchema base = catalog.toLocalSchema();
        if (catalog.descriptor.kind != DatabaseMetadataModel.DataSourceKind.LOCAL_DDL
                || catalog.sourceFiles.isEmpty()) {
            return base;
        }
        LocalSchemaModel.Builder builder = new LocalSchemaModel.Builder();
        FileDocumentManager fdm = FileDocumentManager.getInstance();
        PsiManager psiManager = PsiManager.getInstance(project);
        for (VirtualFile vf : catalog.sourceFiles) {
            ProgressManager.checkCanceled();
            if (!vf.isValid() || vf.isDirectory()) continue;
            String text = readCurrentText(vf, fdm, psiManager);
            if (text != null && !text.isBlank()) {
                builder.addSource(vf, text);
            }
        }
        LocalSchemaModel.LocalSchema parsed = builder.build();
        return base.withViewsFrom(parsed);
    }

    @NotNull
    public static LocalSchemaModel.LocalSchema getSchemaForTag(@NotNull XmlTag tag) {
        Project project = tag.getProject();
        DataSourceRegistry registry = DataSourceRegistry.getInstance(project);
        if (registry.hasConfiguredOrMockDataSources()) {
            XmlTag mapper = MapperXmlSupport.mapperRoot(tag, false);
            String ns = mapper != null ? mapper.getAttributeValue("namespace") : null;
            return getSchemaForNamespace(project, ns);
        }
        return getSchemaForElement(tag);
    }

    /**
     * Resolves the local DDL schema for a PSI element, isolating independent modules in multi-module projects
     * (using {@code moduleWithDependenciesScope}) while falling back to project-wide DDL when the module
     * and its dependencies define no DDL files of their own.
     */
    @NotNull
    public static LocalSchemaModel.LocalSchema getSchemaForElement(@NotNull PsiElement element) {
        Project project = element.getProject();
        if (ModuleManager.getInstance(project).getModules().length <= 1) {
            return getProjectLocalDdlSchema(project);
        }
        Module module = ModuleUtilCore.findModuleForPsiElement(element);
        if (module == null || module.isDisposed()) {
            return getProjectLocalDdlSchema(project);
        }
        LocalSchemaModel.LocalSchema moduleSchema = getModuleLocalDdlSchema(module);
        return moduleSchema.isEmpty() ? getProjectLocalDdlSchema(project) : moduleSchema;
    }

    @NotNull
    public static LocalSchemaModel.LocalSchema getModuleLocalDdlSchema(@NotNull Module module) {
        Project project = module.getProject();
        DataSourceRegistry registry = DataSourceRegistry.getInstance(project);
        return CachedValuesManager.getManager(project).getCachedValue(module, MODULE_CACHE_KEY, () -> {
            GlobalSearchScope scope = GlobalSearchScope.moduleWithDependenciesScope(module);
            List<VirtualFile> ddlFiles = findDdlFiles(project, scope);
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

            ModificationTracker liveDocTracker = () -> computeLiveDdlStamp(ddlFiles, fdm);
            return CachedValueProvider.Result.create(
                    builder.build(),
                    PsiModificationTracker.MODIFICATION_COUNT,
                    VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
                    ProjectRootModificationTracker.getInstance(project),
                    registry,
                    liveDocTracker
            );
        }, false);
    }

    @NotNull
    public static LocalSchemaModel.LocalSchema getProjectLocalDdlSchema(@NotNull Project project) {
        DataSourceRegistry registry = DataSourceRegistry.getInstance(project);
        return CachedValuesManager.getManager(project).getCachedValue(project, CACHE_KEY, () -> {
            List<VirtualFile> ddlFiles = findDdlFiles(project);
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

            ModificationTracker liveDocTracker = () -> computeLiveDdlStamp(ddlFiles, fdm);
            return CachedValueProvider.Result.create(
                    builder.build(),
                    PsiModificationTracker.MODIFICATION_COUNT,
                    VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
                    ProjectRootModificationTracker.getInstance(project),
                    registry,
                    liveDocTracker
            );
        }, false);
    }

    private static long computeLiveDdlStamp(@NotNull List<VirtualFile> files, @NotNull FileDocumentManager fdm) {
        long stamp = 17L;
        for (VirtualFile vf : files) {
            if (!vf.isValid()) return System.nanoTime();
            stamp = 31L * stamp + vf.getModificationStamp();
            Document doc = fdm.getCachedDocument(vf);
            if (doc != null) {
                stamp = 31L * stamp + doc.getModificationStamp();
            }
        }
        return stamp;
    }

    @NotNull
    private static List<VirtualFile> findDdlFiles(@NotNull Project project) {
        return findDdlFiles(project, GlobalSearchScope.projectScope(project));
    }

    @NotNull
    private static List<VirtualFile> findDdlFiles(@NotNull Project project, @NotNull GlobalSearchScope scope) {
        Set<VirtualFile> found = new LinkedHashSet<>();
        found.addAll(FilenameIndex.getAllFilesByExt(project, "sql", scope));
        found.addAll(FilenameIndex.getAllFilesByExt(project, "ddl", scope));
        List<VirtualFile> sorted = new ArrayList<>(found);
        sorted.sort(Comparator.comparing(VirtualFile::getPath));
        return sorted;
    }

    private static String readCurrentText(@NotNull VirtualFile vf,
                                          @NotNull FileDocumentManager fdm,
                                          @NotNull PsiManager psiManager) {
        Document doc = fdm.getCachedDocument(vf);
        if (doc != null) {
            return doc.getText();
        }
        PsiFile psiFile = psiManager.findFile(vf);
        if (psiFile != null) {
            return psiFile.getText();
        }
        try {
            return VfsUtilCore.loadText(vf);
        } catch (IOException ignored) {
            return null;
        }
    }
}
