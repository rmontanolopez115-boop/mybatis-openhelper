package org.mybatis.openhelper.db;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.*;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.IndexNotReadyException;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.SimpleToolWindowPanel;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.psi.PsiDirectory;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import com.intellij.ui.treeStructure.Tree;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;

import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreePath;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Offline Schema Explorer Tool Window built purely with IDEA Community 2021.1 Platform Swing/Tree APIs.
 * Displays configured local DDL and offline metadata snapshot data sources (zero credentials, zero live DB connections)
 * and offers diff-previewed CRUD generation/merge and offline database consistency checks.
 */
public final class MyBatisSchemaToolWindowFactory implements ToolWindowFactory, DumbAware {
    public static final String TOOL_WINDOW_ID = "MyBatis OpenHelper Schema";

    static final String INDEXING_MESSAGE = "Indexing in progress...";
    static final String INDEX_RETRY_EXHAUSTED_MESSAGE = "Indexing in progress; click Refresh to retry.";
    static final String CANCELLED_MESSAGE = "Schema refresh cancelled; click Refresh to retry.";
    static final int MAX_AUTO_SMART_RETRIES = 6;
    static final int MAX_SMART_MODE_INDEX_NOT_READY_RETRIES = 1;

    public static final class TableNodeValue {
        public final DatabaseMetadataModel.SchemaCatalog catalog;
        public final DatabaseMetadataModel.TableMetadata table;

        TableNodeValue(@NotNull DatabaseMetadataModel.SchemaCatalog catalog,
                       @NotNull DatabaseMetadataModel.TableMetadata table) {
            this.catalog = catalog;
            this.table = table;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder(table.tableName);
            if (table.duplicateDefinition) sb.append(" [DUPLICATE]");
            if (table.comment != null && !table.comment.isBlank()) {
                sb.append(" — ").append(table.comment);
            }
            return sb.toString();
        }
    }

    public static final class DataSourceNodeValue {
        public final DatabaseMetadataModel.DataSourceDescriptor descriptor;
        public final boolean active;

        DataSourceNodeValue(@NotNull DatabaseMetadataModel.DataSourceDescriptor descriptor, boolean active) {
            this.descriptor = descriptor;
            this.active = active;
        }

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder(descriptor.displayName);
            sb.append(" [").append(descriptor.kind.name()).append(", ").append(descriptor.dialect.name()).append("]");
            if (active) sb.append(" *active*");
            if (!descriptor.namespacePrefixes.isEmpty()) {
                sb.append(" ns=").append(String.join(",", descriptor.namespacePrefixes));
            }
            return sb.toString();
        }
    }

    static final class SchemaToolWindowPanel extends SimpleToolWindowPanel implements Disposable {
        private final Tree tree;
        private final DefaultMutableTreeNode root;
        private final DefaultTreeModel treeModel;
        private final SchemaTreeController controller;

        SchemaToolWindowPanel(@NotNull Tree tree,
                              @NotNull DefaultMutableTreeNode root,
                              @NotNull DefaultTreeModel treeModel,
                              @NotNull SchemaTreeController controller) {
            super(true, true);
            this.tree = tree;
            this.root = root;
            this.treeModel = treeModel;
            this.controller = controller;
        }

        void refresh() {
            controller.refresh();
        }

        @NotNull
        Tree getTree() {
            return tree;
        }

        @NotNull
        DefaultMutableTreeNode getRootNode() {
            return root;
        }

        @NotNull
        DefaultTreeModel getTreeModel() {
            return treeModel;
        }

        boolean isAwaitingSmartRefresh() {
            return controller.isAwaitingSmartRefresh();
        }

        boolean isSmartRefreshScheduled() {
            return controller.isSmartRefreshScheduled();
        }

        @Override
        public void dispose() {
            controller.dispose();
        }
    }

    static final class SchemaTreeController implements Disposable {
        private final Project project;
        private final DefaultMutableTreeNode root;
        private final DefaultTreeModel model;
        private final Supplier<List<DefaultMutableTreeNode>> childrenLoader;
        private final Consumer<Runnable> smartScheduler;

        private final Object stateLock = new Object();
        private boolean disposed;
        private long refreshGeneration;
        private boolean awaitingSmartRefresh;
        private boolean smartRefreshScheduled;
        private int consecutiveAutoSmartRetries;
        private int consecutiveSmartIndexNotReadyRetries;

        SchemaTreeController(@NotNull Project project,
                             @NotNull DefaultMutableTreeNode root,
                             @NotNull DefaultTreeModel model) {
            this(project, root, model,
                    () -> buildTreeChildrenInReadAction(project),
                    runnable -> scheduleSmartInvokeLater(project, runnable));
        }

        SchemaTreeController(@NotNull Project project,
                             @NotNull DefaultMutableTreeNode root,
                             @NotNull DefaultTreeModel model,
                             @NotNull Supplier<List<DefaultMutableTreeNode>> childrenLoader,
                             @NotNull Consumer<Runnable> smartScheduler) {
            this.project = project;
            this.root = root;
            this.model = model;
            this.childrenLoader = childrenLoader;
            this.smartScheduler = smartScheduler;
        }

        void refresh() {
            refreshInternal(false);
        }

        boolean isAwaitingSmartRefresh() {
            synchronized (stateLock) {
                return awaitingSmartRefresh;
            }
        }

        boolean isSmartRefreshScheduled() {
            synchronized (stateLock) {
                return smartRefreshScheduled;
            }
        }

        boolean isDisposed() {
            synchronized (stateLock) {
                return disposed;
            }
        }

        @Override
        public void dispose() {
            synchronized (stateLock) {
                disposed = true;
                awaitingSmartRefresh = false;
                smartRefreshScheduled = false;
                refreshGeneration++;
            }
        }

        private void refreshInternal(boolean fromSmartCallback) {
            final long gen;
            synchronized (stateLock) {
                if (disposed || project.isDisposed()) {
                    return;
                }
                gen = ++refreshGeneration;
                if (!fromSmartCallback) {
                    consecutiveAutoSmartRetries = 0;
                    consecutiveSmartIndexNotReadyRetries = 0;
                }
            }

            if (isProjectDumb(project)) {
                handleIndexing(gen, fromSmartCallback, true);
                return;
            }

            List<DefaultMutableTreeNode> children;
            try {
                children = ReadAction.compute(() -> {
                    if (isInactive(gen)) {
                        return null;
                    }
                    return childrenLoader.get();
                });
            } catch (IndexNotReadyException e) {
                handleIndexing(gen, fromSmartCallback, isProjectDumb(project));
                return;
            } catch (ProcessCanceledException pce) {
                clearPendingSmartRefreshIfCurrent(gen);
                if (!isInactive(gen)) {
                    applyTreeChildren(gen, List.of(new DefaultMutableTreeNode(CANCELLED_MESSAGE)));
                }
                throw pce;
            } catch (RuntimeException | Error ex) {
                if (isInactive(gen)) {
                    return;
                }
                clearPendingSmartRefreshIfCurrent(gen);
                applyTreeChildren(gen, List.of(new DefaultMutableTreeNode(formatFailureMessage(ex))));
                throw ex;
            }

            if (children == null) {
                return;
            }
            synchronized (stateLock) {
                if (disposed || project.isDisposed() || refreshGeneration != gen) {
                    return;
                }
                awaitingSmartRefresh = false;
                consecutiveAutoSmartRetries = 0;
                consecutiveSmartIndexNotReadyRetries = 0;
            }
            applyTreeChildren(gen, children);
        }

        private void handleIndexing(long gen, boolean fromSmartCallback, boolean stillDumb) {
            boolean shouldSchedule = false;
            String placeholderMessage = INDEXING_MESSAGE;

            synchronized (stateLock) {
                if (disposed || project.isDisposed() || refreshGeneration != gen) {
                    return;
                }
                boolean allowRetry;
                if (!fromSmartCallback) {
                    allowRetry = true;
                    if (!stillDumb) {
                        consecutiveSmartIndexNotReadyRetries = 1;
                    }
                } else {
                    consecutiveAutoSmartRetries++;
                    if (!stillDumb) {
                        consecutiveSmartIndexNotReadyRetries++;
                    } else {
                        consecutiveSmartIndexNotReadyRetries = 0;
                    }
                    allowRetry = consecutiveAutoSmartRetries <= MAX_AUTO_SMART_RETRIES
                            && consecutiveSmartIndexNotReadyRetries <= MAX_SMART_MODE_INDEX_NOT_READY_RETRIES;
                }

                if (allowRetry) {
                    awaitingSmartRefresh = true;
                    if (!smartRefreshScheduled) {
                        smartRefreshScheduled = true;
                        shouldSchedule = true;
                    }
                } else {
                    awaitingSmartRefresh = false;
                    placeholderMessage = INDEX_RETRY_EXHAUSTED_MESSAGE;
                }
            }

            applyTreeChildren(gen, List.of(new DefaultMutableTreeNode(placeholderMessage)));

            if (shouldSchedule) {
                scheduleSmartRefresh();
            }
        }

        private void scheduleSmartRefresh() {
            try {
                if (isInactive()) {
                    clearSmartRefreshScheduled();
                    return;
                }
                smartScheduler.accept(this::runScheduledSmartRefresh);
            } catch (Throwable t) {
                clearSmartRefreshScheduled();
                if (isInactive()) {
                    return;
                }
                throw t;
            }
        }

        private void runScheduledSmartRefresh() {
            synchronized (stateLock) {
                smartRefreshScheduled = false;
                if (disposed || project.isDisposed() || !awaitingSmartRefresh) {
                    return;
                }
            }
            try {
                refreshInternal(true);
            } catch (ProcessCanceledException ignored) {
                // Cancelled state is already reflected in the tree; do not leak PCE to IdeEventQueue.
            }
        }

        private void clearPendingSmartRefreshIfCurrent(long gen) {
            synchronized (stateLock) {
                if (refreshGeneration == gen) {
                    awaitingSmartRefresh = false;
                }
            }
        }

        private void clearSmartRefreshScheduled() {
            synchronized (stateLock) {
                smartRefreshScheduled = false;
            }
        }

        private boolean isInactive() {
            synchronized (stateLock) {
                return disposed || project.isDisposed();
            }
        }

        private boolean isInactive(long expectedGen) {
            synchronized (stateLock) {
                return disposed || project.isDisposed() || refreshGeneration != expectedGen;
            }
        }

        private void applyTreeChildren(long gen, @NotNull List<DefaultMutableTreeNode> children) {
            applyTreeChildrenOnEdt(project, root, model, children, () -> isInactive(gen));
        }
    }

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        if (project.isDisposed()) return;
        ContentFactory factory = ApplicationManager.getApplication().getService(ContentFactory.class);
        if (factory == null) return;
        SchemaToolWindowPanel panel = createSchemaPanel(project, null);
        try {
            Content content = factory.createContent(panel, "", false);
            Disposer.register(content, panel);
            toolWindow.getContentManager().addContent(content);
        } catch (RuntimeException | Error ex) {
            Disposer.dispose(panel);
            throw ex;
        }
    }

    @NotNull
    public static SimpleToolWindowPanel createPanel(@NotNull Project project) {
        return createSchemaPanel(project, null);
    }

    @NotNull
    static SchemaToolWindowPanel createPanel(@NotNull Project project, @Nullable Disposable parentDisposable) {
        return createSchemaPanel(project, parentDisposable);
    }

    @NotNull
    private static SchemaToolWindowPanel createSchemaPanel(@NotNull Project project,
                                                           @Nullable Disposable parentDisposable) {
        DefaultMutableTreeNode root = new DefaultMutableTreeNode("Offline Data Sources");
        DefaultTreeModel treeModel = new DefaultTreeModel(root);
        Tree tree = new Tree(treeModel);
        tree.setRootVisible(true);

        SchemaTreeController controller = new SchemaTreeController(project, root, treeModel);
        SchemaToolWindowPanel panel = new SchemaToolWindowPanel(tree, root, treeModel, controller);
        if (parentDisposable != null) {
            Disposer.register(parentDisposable, panel);
        }

        DefaultActionGroup group = new DefaultActionGroup();
        group.add(new DumbAwareAction("Refresh Offline Schemas", "Reload local DDL and metadata snapshots", AllIcons.Actions.Refresh) {
            @Override
            public void actionPerformed(@NotNull AnActionEvent e) {
                panel.refresh();
            }
        });
        group.add(new AnAction("Generate / Merge CRUD (Preview)",
                "Generate or incrementally merge MyBatis CRUD from selected table with diff preview",
                AllIcons.Actions.Execute) {
            @Override
            public void update(@NotNull AnActionEvent e) {
                e.getPresentation().setEnabled(selectedTable(tree) != null && !DumbService.isDumb(project));
            }

            @Override
            public void actionPerformed(@NotNull AnActionEvent e) {
                TableNodeValue selected = selectedTable(tree);
                if (selected == null || DumbService.isDumb(project)) return;
                GenerationPlan plan;
                try {
                    plan = ReadAction.compute(() -> {
                        if (DumbService.isDumb(project)) {
                            throw IndexNotReadyException.create();
                        }
                        PsiDirectory srcRoot = CrudCodeGenerator.resolveJavaSourceRoot(project, null);
                        PsiDirectory resRoot = CrudCodeGenerator.resolveXmlResourceRoot(project, null, srcRoot);
                        String basePkg = selected.catalog.descriptor.namespacePrefixes.isEmpty()
                                ? "demo" : selected.catalog.descriptor.namespacePrefixes.get(0);
                        CrudGenerationConfig cfg = CrudGenerationConfig.builder(basePkg + ".entity", basePkg + ".mapper")
                                .javaSourceRoot(srcRoot)
                                .xmlResourceRoot(resRoot)
                                .allowIncrementalMerge(true)
                                .build();
                        return CrudCodeGenerator.planCrudForTable(
                                project, selected.catalog, selected.table.tableName, cfg);
                    });
                } catch (IndexNotReadyException ignored) {
                    return;
                }
                SafeChangeApplier.previewAndApply(project, plan);
            }
        });
        group.add(new AnAction("Check Database Consistency",
                "Audit offline schema, entity classes, and mapper XML consistency",
                AllIcons.General.InspectionsOK) {
            @Override
            public void actionPerformed(@NotNull AnActionEvent e) {
                if (DumbService.isDumb(project)) return;
                DataSourceNodeValue ds = selectedDataSource(tree);
                String dsId = ds != null ? ds.descriptor.id : null;
                DatabaseConsistencyChecker.ConsistencyReport report;
                try {
                    report = ReadAction.compute(() -> {
                        if (DumbService.isDumb(project)) {
                            throw IndexNotReadyException.create();
                        }
                        return DatabaseConsistencyChecker.checkProject(project, dsId);
                    });
                } catch (IndexNotReadyException ignored) {
                    return;
                }
                project.putUserData(MyBatisDbActions.LAST_CONSISTENCY_REPORT_KEY, report);
                if (!ApplicationManager.getApplication().isHeadlessEnvironment()
                        && !ApplicationManager.getApplication().isUnitTestMode()) {
                    if (report.isClean()) {
                        Messages.showInfoMessage(project, report.formatSummary(), "MyBatis Database Consistency Check");
                    } else {
                        Messages.showWarningDialog(project, report.formatSummary(), "MyBatis Database Consistency Check");
                    }
                }
            }
        });

        ActionToolbar toolbar = ActionManager.getInstance()
                .createActionToolbar("MyBatisOpenHelperSchemaToolbar", group, true);
        toolbar.setTargetComponent(panel);
        panel.setToolbar(toolbar.getComponent());
        panel.setContent(new JBScrollPane(tree));

        panel.refresh();
        return panel;
    }

    public static void rebuildTree(@NotNull Project project,
                                   @NotNull DefaultMutableTreeNode root,
                                   @NotNull DefaultTreeModel model) {
        if (project.isDisposed()) return;
        if (DumbService.isDumb(project)) {
            applyTreeChildrenOnEdt(project, root, model,
                    List.of(new DefaultMutableTreeNode(INDEXING_MESSAGE)),
                    project::isDisposed);
            return;
        }

        List<DefaultMutableTreeNode> children;
        try {
            children = ReadAction.compute(() -> buildTreeChildrenInReadAction(project));
        } catch (IndexNotReadyException e) {
            applyTreeChildrenOnEdt(project, root, model,
                    List.of(new DefaultMutableTreeNode(INDEXING_MESSAGE)),
                    project::isDisposed);
            return;
        } catch (ProcessCanceledException pce) {
            applyTreeChildrenOnEdt(project, root, model,
                    List.of(new DefaultMutableTreeNode(CANCELLED_MESSAGE)),
                    project::isDisposed);
            throw pce;
        } catch (RuntimeException | Error ex) {
            applyTreeChildrenOnEdt(project, root, model,
                    List.of(new DefaultMutableTreeNode(formatFailureMessage(ex))),
                    project::isDisposed);
            throw ex;
        }

        applyTreeChildrenOnEdt(project, root, model, children, project::isDisposed);
    }

    private static boolean isProjectDumb(@NotNull Project project) {
        if (project.isDisposed()) return false;
        return DumbService.isDumb(project);
    }

    private static void scheduleSmartInvokeLater(@NotNull Project project, @NotNull Runnable runnable) {
        if (project.isDisposed()) return;
        DumbService dumbService = DumbService.getInstance(project);
        if (dumbService != null) {
            dumbService.smartInvokeLater(runnable, ModalityState.any());
        }
    }

    @NotNull
    private static String formatFailureMessage(@NotNull Throwable ex) {
        String detail = ex.getMessage();
        String summary = (detail != null && !detail.isBlank())
                ? ex.getClass().getSimpleName() + ": " + detail
                : ex.getClass().getSimpleName();
        return "Failed to load offline schemas: " + summary;
    }

    @NotNull
    private static List<DefaultMutableTreeNode> buildTreeChildrenInReadAction(@NotNull Project project) {
        if (project.isDisposed()) {
            return List.of();
        }
        if (DumbService.isDumb(project)) {
            throw IndexNotReadyException.create();
        }
        DataSourceRegistry registry = DataSourceRegistry.getInstance(project);
        String activeId = registry.getActiveDataSourceId();
        List<DatabaseMetadataModel.DataSourceDescriptor> sources = registry.listDataSources();

        List<DefaultMutableTreeNode> nodes = new ArrayList<>();
        for (DatabaseMetadataModel.DataSourceDescriptor desc : sources) {
            if (!desc.enabled) continue;
            DefaultMutableTreeNode dsNode = new DefaultMutableTreeNode(
                    new DataSourceNodeValue(desc, desc.id.equals(activeId)));
            DatabaseMetadataModel.SchemaCatalog catalog = registry.loadCatalog(desc.id);
            if (catalog != null) {
                for (DatabaseMetadataModel.TableMetadata table : catalog.allTables()) {
                    DefaultMutableTreeNode tableNode = new DefaultMutableTreeNode(new TableNodeValue(catalog, table));
                    for (DatabaseMetadataModel.ColumnMetadata col : table.allColumns()) {
                        StringBuilder colLabel = new StringBuilder(col.name).append(" : ").append(col.sqlType);
                        if (col.primaryKey) colLabel.append(" [PK]");
                        if (col.autoGenerated) colLabel.append(" [AUTO]");
                        if (col.notNull && !col.primaryKey) colLabel.append(" [NOT NULL]");
                        tableNode.add(new DefaultMutableTreeNode(colLabel.toString()));
                    }
                    for (DatabaseMetadataModel.ForeignKeyMetadata fk : table.foreignKeys) {
                        tableNode.add(new DefaultMutableTreeNode(
                                "FK " + fk.columnName + " -> " + fk.referencedTable + "." + fk.referencedColumn));
                    }
                    dsNode.add(tableNode);
                }
                for (String warn : catalog.warnings) {
                    dsNode.add(new DefaultMutableTreeNode("Warning: " + warn));
                }
            }
            nodes.add(dsNode);
        }
        return nodes;
    }

    private static void applyTreeChildrenOnEdt(@NotNull Project project,
                                               @NotNull DefaultMutableTreeNode root,
                                               @NotNull DefaultTreeModel model,
                                               @NotNull List<DefaultMutableTreeNode> children,
                                               @NotNull BooleanSupplier cancelled) {
        Runnable apply = () -> {
            if (project.isDisposed() || cancelled.getAsBoolean()) return;
            root.removeAllChildren();
            for (DefaultMutableTreeNode child : children) {
                root.add(child);
            }
            model.reload();
        };
        Application app = ApplicationManager.getApplication();
        if (app == null || app.isDispatchThread()) {
            apply.run();
        } else {
            app.invokeLater(apply, ModalityState.any(), ignored -> project.isDisposed() || cancelled.getAsBoolean());
        }
    }

    @Nullable
    private static TableNodeValue selectedTable(@NotNull Tree tree) {
        TreePath path = tree.getSelectionPath();
        if (path == null) return null;
        Object last = path.getLastPathComponent();
        if (last instanceof DefaultMutableTreeNode) {
            Object uo = ((DefaultMutableTreeNode) last).getUserObject();
            if (uo instanceof TableNodeValue) return (TableNodeValue) uo;
        }
        return null;
    }

    @Nullable
    private static DataSourceNodeValue selectedDataSource(@NotNull Tree tree) {
        TreePath path = tree.getSelectionPath();
        if (path == null) return null;
        for (Object part : path.getPath()) {
            if (part instanceof DefaultMutableTreeNode) {
                Object uo = ((DefaultMutableTreeNode) part).getUserObject();
                if (uo instanceof DataSourceNodeValue) return (DataSourceNodeValue) uo;
            }
        }
        return null;
    }
}
