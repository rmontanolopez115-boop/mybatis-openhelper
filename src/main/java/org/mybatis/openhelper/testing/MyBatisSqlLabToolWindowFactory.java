package org.mybatis.openhelper.testing;

import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.application.WriteAction;
import com.intellij.openapi.ide.CopyPasteManager;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.IndexNotReadyException;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.SimpleToolWindowPanel;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.SmartPointerManager;
import com.intellij.psi.SmartPsiElementPointer;
import com.intellij.psi.xml.XmlTag;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTabbedPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.navigation.MapperXmlSupport;

import javax.swing.*;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Offline, strictly read-only SQL Lab Tool Window built purely with IDEA Community 2021.1 Swing APIs.
 * Provides interactive offline workspaces for:
 * <ol>
 *   <li>MyBatis Log -&gt; SQL conversion preview with clean SQL copy &amp; handoff to Slow SQL diagnosis</li>
 *   <li>Live-editable Parameterized SQL preview (re-evaluating against current PSI including unsaved edits)</li>
 *   <li>Offline EXPLAIN output analysis &amp; slow SQL diagnosis</li>
 * </ol>
 * Never executes any SQL against a real database and never stores credentials.
 */
public final class MyBatisSqlLabToolWindowFactory implements ToolWindowFactory, DumbAware {
    public static final String TOOL_WINDOW_ID = "MyBatis OpenHelper SQL Lab";
    public static final int TAB_LOG_TO_SQL = 0;
    public static final int TAB_PARAMETERIZED = 1;
    public static final int TAB_EXPLAIN = 2;

    public static final Key<SqlLabPanel> SQL_LAB_PANEL_KEY =
            Key.create("mybatis.openhelper.sqlLabPanel");

    @Override
    public void createToolWindowContent(@NotNull Project project, @NotNull ToolWindow toolWindow) {
        SqlLabPanel panel = createPanel(project);
        ContentFactory factory = ApplicationManager.getApplication().getService(ContentFactory.class);
        if (factory == null) return;
        Content content = factory.createContent(panel, "", false);
        toolWindow.getContentManager().addContent(content);
    }

    @NotNull
    public static SqlLabPanel createPanel(@NotNull Project project) {
        SqlLabPanel panel = new SqlLabPanel(project);
        project.putUserData(SQL_LAB_PANEL_KEY, panel);
        return panel;
    }

    @Nullable
    public static SqlLabPanel getPanel(@NotNull Project project) {
        return project.getUserData(SQL_LAB_PANEL_KEY);
    }

    /**
     * Loads a log conversion result into SQL Lab Tab 0 and activates the tool window when running interactively.
     *
     * @return {@code true} if the SQL Lab tool window was activated in interactive UI, {@code false} otherwise
     */
    public static boolean showLogConversion(@NotNull Project project,
                                            @Nullable String rawLogInput,
                                            @NotNull MyBatisLogConverter.ConversionResult result) {
        return activateAndApply(project, TAB_LOG_TO_SQL,
                panel -> panel.displayLogConversion(rawLogInput, result));
    }

    /**
     * Loads a parameterized SQL statement, editable bindings, and evaluation preview into SQL Lab Tab 1.
     */
    public static boolean showParameterizedPreview(@NotNull Project project,
                                                   @NotNull XmlTag statementTag,
                                                   @NotNull Map<String, Object> bindings,
                                                   @NotNull ParameterizedSqlTester.TestPreviewResult result) {
        PreparedParameterizedPreview prepared = prepareParameterizedPreview(project, statementTag, bindings);
        return activateAndApply(project, TAB_PARAMETERIZED,
                panel -> panel.applyParameterizedPreview(prepared.pointer, prepared.formattedBindings, result));
    }

    private static final class PreparedParameterizedPreview {
        final @Nullable SmartPsiElementPointer<XmlTag> pointer;
        final String formattedBindings;

        PreparedParameterizedPreview(@Nullable SmartPsiElementPointer<XmlTag> pointer,
                                     @NotNull String formattedBindings) {
            this.pointer = pointer;
            this.formattedBindings = formattedBindings;
        }
    }

    @NotNull
    private static PreparedParameterizedPreview prepareParameterizedPreview(@NotNull Project project,
                                                                            @NotNull XmlTag statementTag,
                                                                            @NotNull Map<String, Object> bindings) {
        return ReadAction.compute(() -> {
            if (!statementTag.isValid()) {
                return new PreparedParameterizedPreview(null, ParameterizedSqlTester.formatBindingsForEditor(bindings));
            }
            SmartPsiElementPointer<XmlTag> pointer = SmartPointerManager.getInstance(project)
                    .createSmartPsiElementPointer(statementTag);
            String formatted = DumbService.isDumb(project)
                    ? ParameterizedSqlTester.formatBindingsForEditor(bindings)
                    : ParameterizedSqlTester.formatBindingsForSqlLab(statementTag, bindings);
            return new PreparedParameterizedPreview(pointer, formatted);
        });
    }

    private static void runOnEdt(@NotNull Project project, @NotNull Runnable action) {
        Application app = ApplicationManager.getApplication();
        if (app == null || app.isDispatchThread()) {
            if (!project.isDisposed()) {
                action.run();
            }
        } else {
            app.invokeLater(() -> {
                if (!project.isDisposed()) {
                    action.run();
                }
            }, ModalityState.any());
        }
    }

    private static void commitPendingDocumentsIfOnEdt(@NotNull Project project) {
        Application app = ApplicationManager.getApplication();
        if (app == null || !app.isDispatchThread() || project.isDisposed()) {
            return;
        }
        PsiDocumentManager psiDocManager = PsiDocumentManager.getInstance(project);
        boolean hasUncommitted = ReadAction.compute(psiDocManager::hasUncommitedDocuments);
        if (!hasUncommitted) {
            return;
        }
        if (app.isWriteAccessAllowed()) {
            psiDocManager.commitAllDocuments();
        } else {
            WriteAction.run(psiDocManager::commitAllDocuments);
        }
    }

    @NotNull
    private static String describeFailure(@NotNull Throwable error) {
        String detail = error.getMessage();
        return (detail != null && !detail.isBlank())
                ? error.getClass().getSimpleName() + ": " + detail
                : error.getClass().getSimpleName();
    }

    /**
     * Loads a slow SQL diagnosis report into SQL Lab Tab 2.
     */
    public static boolean showSlowSqlReport(@NotNull Project project,
                                            @Nullable String sqlInput,
                                            @Nullable String namespace,
                                            @NotNull ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport report) {
        return activateAndApply(project, TAB_EXPLAIN,
                panel -> panel.displaySlowSqlReport(sqlInput, namespace, report));
    }

    /**
     * Loads a parsed EXPLAIN plan report into SQL Lab Tab 2.
     */
    public static boolean showExplainReport(@NotNull Project project,
                                            @Nullable String rawExplain,
                                            @NotNull ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport report) {
        return activateAndApply(project, TAB_EXPLAIN,
                panel -> panel.displayExplainReport(rawExplain, report));
    }

    private static boolean activateAndApply(@NotNull Project project,
                                            int tabIndex,
                                            @NotNull Consumer<SqlLabPanel> updater) {
        SqlLabPanel existing = getPanel(project);
        if (existing != null) {
            updater.accept(existing);
            existing.selectTab(tabIndex);
        }
        if (ApplicationManager.getApplication().isHeadlessEnvironment()
                || ApplicationManager.getApplication().isUnitTestMode()) {
            return false;
        }
        ToolWindowManager mgr = ToolWindowManager.getInstance(project);
        if (mgr == null) return false;
        ToolWindow tw = mgr.getToolWindow(TOOL_WINDOW_ID);
        if (tw == null) return false;
        tw.activate(() -> {
            SqlLabPanel panel = getPanel(project);
            if (panel != null) {
                if (panel != existing) {
                    updater.accept(panel);
                }
                panel.selectTab(tabIndex);
            }
        });
        return true;
    }

    /**
     * Interactive offline SQL Lab panel backing the tool window and directly testable in IDEA fixture tests.
     */
    public static final class SqlLabPanel extends SimpleToolWindowPanel {
        private final Project project;
        private final JBTabbedPane tabs = new JBTabbedPane();

        // Tab 0: Log to SQL
        private final JBTextArea logInputArea = new JBTextArea(6, 60);
        private final JBTextArea logOutputArea = new JBTextArea(8, 60);
        private final JLabel logStatusLabel = new JLabel("Read-only offline preview — never executes SQL or saves credentials.");
        private final JButton convertLogButton = new JButton("Convert to SQL");
        private final JButton loadLatestLogButton = new JButton("Load Latest Console Log");
        private final JButton copyLogSqlButton = new JButton("Copy Clean SQL");
        private final JButton offlineReplayButton = new JButton("Offline Replay Audit");
        private final JButton copyReplayScriptButton = new JButton("Copy Replay Script");
        private final JButton sendLogToExplainButton = new JButton("Send to EXPLAIN / Slow SQL");
        private final JButton clearLogButton = new JButton("Clear");
        private final JComboBox<String> logEntrySelector = new JComboBox<>();
        private @Nullable MyBatisLogConverter.ConversionResult currentLogResult;
        private @Nullable MyBatisLogConverter.OfflineReplayReport currentReplayReport;

        // Tab 1: Parameterized Preview
        private final JLabel statementLabel = new JLabel("No statement bound yet.");
        private final JLabel previewStatusLabel = new JLabel("Offline OGNL evaluation & parameter binding preview only.");
        private final JBTextArea bindingsArea = new JBTextArea(6, 30);
        private final JBTextArea previewOutputArea = new JBTextArea(9, 50);
        private final JBScrollPane bindingsScrollPane = new JBScrollPane(bindingsArea);
        private final JBScrollPane previewScrollPane = new JBScrollPane(previewOutputArea);
        private JSplitPane parameterizedSplit;
        private boolean parameterizedDividerInitialized;
        private final JButton evaluatePreviewButton = new JButton("Evaluate Preview");
        private final JButton resetBindingsButton = new JButton("Reset Defaults");
        private final JButton copyRenderedSqlButton = new JButton("Copy Rendered SQL");
        private final JButton copyPreparedSqlButton = new JButton("Copy Prepared SQL");
        private final JButton sendPreviewToExplainButton = new JButton("Send to EXPLAIN / Slow SQL");
        private @Nullable SmartPsiElementPointer<XmlTag> boundStatementPointer;
        private @Nullable ParameterizedSqlTester.TestPreviewResult currentPreviewResult;

        // Tab 2: EXPLAIN & Slow SQL
        private final JBTextArea explainInputArea = new JBTextArea(6, 60);
        private final JBTextArea explainOutputArea = new JBTextArea(8, 60);
        private final JLabel explainStatusLabel = new JLabel("Offline static diagnosis only — never connects to any DB.");
        private final JButton analyzeExplainButton = new JButton("Analyze Pasted EXPLAIN");
        private final JButton diagnoseSqlButton = new JButton("Diagnose SQL (Offline)");
        private final JButton copyExplainSqlButton = new JButton("Copy EXPLAIN Preview");
        private @Nullable String activeExplainNamespace;
        private @Nullable ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport currentSlowSqlReport;

        private @Nullable String lastCopiedText;

        SqlLabPanel(@NotNull Project project) {
            super(true, true);
            this.project = project;
            tabs.addTab("Log to SQL (Offline)", buildLogTab());
            tabs.addTab("Parameterized Preview", buildParameterizedTab());
            tabs.addTab("EXPLAIN & Slow SQL", buildExplainTab());
            setContent(tabs);
        }

        private JPanel buildLogTab() {
            JPanel panel = new JPanel(new BorderLayout(6, 6));
            logInputArea.getEmptyText().setText("Paste MyBatis log lines (==> Preparing: / ==> Parameters:)...");
            logOutputArea.setEditable(false);

            convertLogButton.addActionListener(e -> {
                String raw = logInputArea.getText();
                MyBatisLogConverter.ConversionResult result = MyBatisLogConverter.convert(raw);
                project.putUserData(MyBatisLogConsoleFilterProvider.LAST_LOG_CONVERSION_KEY, result);
                project.putUserData(MyBatisLogConsoleFilterProvider.LAST_LOG_RAW_INPUT_KEY, raw);
                displayLogConversion(raw, result);
            });

            loadLatestLogButton.addActionListener(e -> {
                MyBatisLogConverter.ConversionResult last = MyBatisLogConsoleFilterProvider.getLastConversion(project);
                String raw = MyBatisLogConsoleFilterProvider.getLastRawLogInput(project);
                if (last != null) {
                    displayLogConversion(raw, last);
                } else {
                    logOutputArea.setText("No console or editor log conversion recorded yet in this project session.");
                    logStatusLabel.setText("No log conversion recorded yet.");
                }
            });

            copyLogSqlButton.addActionListener(e -> {
                if (currentLogResult != null && !currentLogResult.isEmpty()) {
                    copyToClipboard(currentLogResult.formatCleanSql());
                    logStatusLabel.setText("Copied clean SQL (" + currentLogResult.entries.size() + " statement(s)).");
                }
            });

            offlineReplayButton.addActionListener(e -> runOfflineLogReplay());

            copyReplayScriptButton.addActionListener(e -> {
                MyBatisLogConverter.OfflineReplayReport report = currentReplayReport;
                if (report == null && currentLogResult != null && !currentLogResult.isEmpty()) {
                    report = MyBatisLogConverter.buildOfflineReplay(null, currentLogResult);
                }
                if (report != null && !report.steps.isEmpty()) {
                    copyToClipboard(report.buildSafeReplayScript());
                    String redactionNote = report.hasSensitiveData ? ", sensitive values redacted" : "";
                    logStatusLabel.setText("Copied read-only offline replay script ("
                            + report.readyCount + " ready, " + report.blockedCount + " guarded" + redactionNote + ").");
                }
            });

            sendLogToExplainButton.addActionListener(e -> {
                MyBatisLogConverter.ConvertedEntry selected = getSelectedLogEntry();
                if (selected != null) {
                    String ns = selected.inferMapperNamespace();
                    runSlowSqlDiagnosis(selected.executablePreviewSql, selected.formattedPreviewSql, ns, true);
                }
            });

            clearLogButton.addActionListener(e -> {
                logInputArea.setText("");
                logOutputArea.setText("");
                currentLogResult = null;
                currentReplayReport = null;
                logEntrySelector.removeAllItems();
                logStatusLabel.setText("Cleared. Read-only offline preview — never executes SQL.");
            });

            JPanel controls = new JPanel(new FlowLayout(FlowLayout.LEFT));
            controls.add(convertLogButton);
            controls.add(loadLatestLogButton);
            controls.add(copyLogSqlButton);
            controls.add(offlineReplayButton);
            controls.add(copyReplayScriptButton);
            controls.add(sendLogToExplainButton);
            controls.add(clearLogButton);

            JPanel statusRow = new JPanel(new BorderLayout(6, 2));
            statusRow.add(logStatusLabel, BorderLayout.CENTER);
            statusRow.add(logEntrySelector, BorderLayout.EAST);

            JPanel header = new JPanel(new BorderLayout(4, 2));
            header.add(controls, BorderLayout.NORTH);
            header.add(statusRow, BorderLayout.SOUTH);

            JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT,
                    new JBScrollPane(logInputArea), new JBScrollPane(logOutputArea));
            split.setResizeWeight(0.42);
            panel.add(header, BorderLayout.NORTH);
            panel.add(split, BorderLayout.CENTER);
            return panel;
        }

        private JPanel buildParameterizedTab() {
            JPanel panel = new JPanel(new BorderLayout(4, 4));
            bindingsArea.setEditable(true);
            bindingsArea.setMargin(new Insets(4, 6, 4, 6));
            bindingsArea.getEmptyText().setText(
                    "Invoke 'Test / preview parameterized MyBatis SQL (offline)' on a mapper statement, then edit key = value bindings here...");
            previewOutputArea.setEditable(false);
            previewOutputArea.setMargin(new Insets(4, 6, 4, 6));
            previewOutputArea.getEmptyText().setText(
                    "Rendered prepared (?) SQL, bound parameters, preview SQL, warnings, and offline schema checks appear here.");

            evaluatePreviewButton.addActionListener(e -> reevaluateBoundStatement(false));
            resetBindingsButton.addActionListener(e -> reevaluateBoundStatement(true));

            copyRenderedSqlButton.addActionListener(e -> {
                if (currentPreviewResult != null) {
                    copyToClipboard(currentPreviewResult.formattedPreviewSql);
                    previewStatusLabel.setText("Copied rendered preview SQL.");
                }
            });

            copyPreparedSqlButton.addActionListener(e -> {
                if (currentPreviewResult != null) {
                    copyToClipboard(currentPreviewResult.preparedSql);
                    previewStatusLabel.setText("Copied prepared (?) SQL.");
                }
            });

            sendPreviewToExplainButton.addActionListener(e -> {
                if (currentPreviewResult != null) {
                    String ns = currentPreviewResult.mapperNamespace;
                    runSlowSqlDiagnosis(currentPreviewResult.renderedSql, currentPreviewResult.formattedPreviewSql, ns, true);
                }
            });

            JPanel controls = new JPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
            controls.add(evaluatePreviewButton);
            controls.add(resetBindingsButton);
            controls.add(copyRenderedSqlButton);
            controls.add(copyPreparedSqlButton);
            controls.add(sendPreviewToExplainButton);

            JPanel infoBar = new JPanel(new BorderLayout(4, 1));
            infoBar.add(statementLabel, BorderLayout.NORTH);
            infoBar.add(previewStatusLabel, BorderLayout.SOUTH);

            JPanel header = new JPanel(new BorderLayout(4, 2));
            header.add(controls, BorderLayout.NORTH);
            header.add(infoBar, BorderLayout.SOUTH);

            bindingsScrollPane.setMinimumSize(new Dimension(220, 100));
            bindingsScrollPane.setPreferredSize(new Dimension(340, 180));
            JPanel bindingsContainer = new JPanel(new BorderLayout(0, 2));
            bindingsContainer.add(new JLabel("Parameter Bindings (key = value):"), BorderLayout.NORTH);
            bindingsContainer.add(bindingsScrollPane, BorderLayout.CENTER);
            bindingsContainer.setMinimumSize(new Dimension(220, 120));

            previewScrollPane.setMinimumSize(new Dimension(280, 100));
            previewScrollPane.setPreferredSize(new Dimension(560, 180));
            JPanel previewContainer = new JPanel(new BorderLayout(0, 2));
            previewContainer.add(new JLabel("Preview Output (Offline Read-Only):"), BorderLayout.NORTH);
            previewContainer.add(previewScrollPane, BorderLayout.CENTER);
            previewContainer.setMinimumSize(new Dimension(280, 120));

            // Bottom tool windows are wide and short: side-by-side keeps bindings directly visible without clipping.
            parameterizedSplit = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, bindingsContainer, previewContainer);
            parameterizedSplit.setResizeWeight(0.36);
            parameterizedSplit.setContinuousLayout(true);
            parameterizedSplit.setDividerLocation(340);
            parameterizedSplit.addComponentListener(new ComponentAdapter() {
                @Override
                public void componentResized(ComponentEvent e) {
                    adjustParameterizedSplitLayout();
                }

                @Override
                public void componentShown(ComponentEvent e) {
                    adjustParameterizedSplitLayout();
                }
            });

            panel.add(header, BorderLayout.NORTH);
            panel.add(parameterizedSplit, BorderLayout.CENTER);
            return panel;
        }

        void adjustParameterizedSplitLayout() {
            if (parameterizedSplit == null) return;
            int w = parameterizedSplit.getWidth();
            int h = parameterizedSplit.getHeight();
            if (w <= 0 || h <= 0) return;

            boolean preferVertical = w < 620 && h > w;
            int targetOrientation = preferVertical ? JSplitPane.VERTICAL_SPLIT : JSplitPane.HORIZONTAL_SPLIT;
            if (parameterizedSplit.getOrientation() != targetOrientation) {
                parameterizedSplit.setOrientation(targetOrientation);
                parameterizedDividerInitialized = false;
            }

            int dividerSize = Math.max(0, parameterizedSplit.getDividerSize());
            if (targetOrientation == JSplitPane.HORIZONTAL_SPLIT) {
                int minLeft = Math.min(220, Math.max(120, w / 3));
                int maxLeft = Math.max(minLeft, w - Math.min(280, Math.max(140, w / 3)) - dividerSize);
                int current = parameterizedSplit.getDividerLocation();
                if (!parameterizedDividerInitialized || current < minLeft || current > maxLeft) {
                    int desired = Math.max(minLeft, Math.min(maxLeft, (int) (w * 0.36)));
                    parameterizedSplit.setDividerLocation(desired);
                    parameterizedDividerInitialized = true;
                }
            } else {
                int minTop = Math.min(120, Math.max(80, h / 3));
                int maxTop = Math.max(minTop, h - Math.min(120, Math.max(80, h / 3)) - dividerSize);
                int current = parameterizedSplit.getDividerLocation();
                if (!parameterizedDividerInitialized || current < minTop || current > maxTop) {
                    int desired = Math.max(minTop, Math.min(maxTop, (int) (h * 0.42)));
                    parameterizedSplit.setDividerLocation(desired);
                    parameterizedDividerInitialized = true;
                }
            }
        }

        private JPanel buildExplainTab() {
            JPanel panel = new JPanel(new BorderLayout(6, 6));
            explainInputArea.getEmptyText().setText(
                    "Paste MySQL EXPLAIN (tabular / \\G / FORMAT=JSON / FORMAT=TREE / ANALYZE), "
                            + "PostgreSQL EXPLAIN (text / ANALYZE / FORMAT JSON / YAML), Oracle DBMS_XPLAN, SQLite EXPLAIN QUERY PLAN, or raw SELECT SQL...");
            explainOutputArea.setEditable(false);

            analyzeExplainButton.addActionListener(e -> {
                String raw = explainInputArea.getText();
                ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport report =
                        ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(raw);
                project.putUserData(MyBatisTestingActions.LAST_EXPLAIN_REPORT_KEY, report);
                displayExplainReport(raw, report);
            });

            diagnoseSqlButton.addActionListener(e -> {
                String sql = explainInputArea.getText();
                runSlowSqlDiagnosis(sql, sql, activeExplainNamespace, false);
            });

            copyExplainSqlButton.addActionListener(e -> {
                if (currentSlowSqlReport != null && currentSlowSqlReport.explainPreview.allowed
                        && currentSlowSqlReport.explainPreview.explainSql != null) {
                    copyToClipboard(currentSlowSqlReport.explainPreview.explainSql);
                    explainStatusLabel.setText("Copied read-only EXPLAIN preview SQL.");
                }
            });

            JPanel controls = new JPanel(new FlowLayout(FlowLayout.LEFT));
            controls.add(analyzeExplainButton);
            controls.add(diagnoseSqlButton);
            controls.add(copyExplainSqlButton);

            JPanel header = new JPanel(new BorderLayout(4, 2));
            header.add(controls, BorderLayout.NORTH);
            header.add(explainStatusLabel, BorderLayout.SOUTH);

            JSplitPane split = new JSplitPane(JSplitPane.VERTICAL_SPLIT,
                    new JBScrollPane(explainInputArea), new JBScrollPane(explainOutputArea));
            split.setResizeWeight(0.42);
            panel.add(header, BorderLayout.NORTH);
            panel.add(split, BorderLayout.CENTER);
            return panel;
        }

        public void selectTab(int index) {
            if (index >= 0 && index < tabs.getTabCount()) {
                tabs.setSelectedIndex(index);
            }
        }

        public int getSelectedTabIndex() {
            return tabs.getSelectedIndex();
        }

        public void displayLogConversion(@Nullable String rawLogInput,
                                         @NotNull MyBatisLogConverter.ConversionResult result) {
            this.currentLogResult = result;
            this.currentReplayReport = null;
            if (rawLogInput != null && !rawLogInput.equals(logInputArea.getText())) {
                logInputArea.setText(rawLogInput);
                logInputArea.setCaretPosition(0);
            }
            logEntrySelector.removeAllItems();
            for (int i = 0; i < result.entries.size(); i++) {
                MyBatisLogConverter.ConvertedEntry e = result.entries.get(i);
                StringBuilder label = new StringBuilder("#").append(i + 1);
                if (e.threadName != null && !e.threadName.isBlank()) {
                    label.append(" [").append(e.threadName).append(']');
                }
                if (e.mapperOrLogger != null && !e.mapperOrLogger.isBlank()) {
                    label.append(' ').append(e.mapperOrLogger);
                }
                label.append(" (").append(e.statementKind)
                        .append(e.readOnlySafe && e.complete ? ", OK" : ", GUARD").append(')');
                logEntrySelector.addItem(label.toString());
            }
            if (logEntrySelector.getItemCount() > 0) {
                logEntrySelector.setSelectedIndex(0);
            }
            logOutputArea.setText(result.formatAll());
            logOutputArea.setCaretPosition(0);

            if (result.isEmpty()) {
                logStatusLabel.setText("No MyBatis Preparing/Parameters entries found (offline read-only).");
            } else {
                long completeCount = result.entries.stream().filter(e -> e.complete).count();
                long readOnlyCount = result.entries.stream().filter(e -> e.readOnlySafe).count();
                logStatusLabel.setText("Converted " + result.entries.size() + " statement(s) ("
                        + completeCount + " complete, " + readOnlyCount + " read-only SELECT) — offline preview only.");
            }
        }

        @Nullable
        private MyBatisLogConverter.ConvertedEntry getSelectedLogEntry() {
            if (currentLogResult == null || currentLogResult.isEmpty()) return null;
            int idx = logEntrySelector.getSelectedIndex();
            if (idx < 0 || idx >= currentLogResult.entries.size()) {
                idx = 0;
            }
            return currentLogResult.entries.get(idx);
        }

        void runOfflineLogReplay() {
            if (project.isDisposed()) return;
            MyBatisLogConverter.ConversionResult conv = this.currentLogResult;
            if (conv == null || conv.isEmpty()) {
                String raw = logInputArea.getText();
                if (raw != null && !raw.isBlank()) {
                    conv = MyBatisLogConverter.convert(raw);
                    this.currentLogResult = conv;
                }
            }
            if (conv == null || conv.isEmpty()) {
                runOnEdt(project, () -> {
                    currentReplayReport = null;
                    logStatusLabel.setText("No converted MyBatis log entries to replay offline.");
                });
                return;
            }
            if (DumbService.isDumb(project)) {
                runOnEdt(project, () -> {
                    currentReplayReport = null;
                    logStatusLabel.setText("Indexing in progress — offline replay audit unavailable until indexing finishes.");
                });
                return;
            }
            final MyBatisLogConverter.ConversionResult targetConv = conv;
            MyBatisLogConverter.OfflineReplayReport report;
            try {
                report = ReadAction.compute(() -> {
                    if (DumbService.isDumb(project)) {
                        throw IndexNotReadyException.create();
                    }
                    return MyBatisLogConverter.buildOfflineReplay(project, targetConv);
                });
            } catch (IndexNotReadyException e) {
                runOnEdt(project, () -> {
                    currentReplayReport = null;
                    logStatusLabel.setText("Indexing in progress — offline replay audit unavailable until indexing finishes.");
                });
                return;
            } catch (ProcessCanceledException pce) {
                runOnEdt(project, () -> {
                    currentReplayReport = null;
                    logStatusLabel.setText("Offline replay audit cancelled.");
                });
                throw pce;
            }
            runOnEdt(project, () -> {
                this.currentReplayReport = report;
                logOutputArea.setText(report.formatReport());
                logOutputArea.setCaretPosition(0);
                String redactionNote = report.hasSensitiveData ? ", sensitive data redacted" : "";
                logStatusLabel.setText("Offline replay audit: " + report.steps.size() + " step(s) ("
                        + report.readyCount + " ready read-only, " + report.blockedCount + " blocked, "
                        + report.incompleteCount + " incomplete" + redactionNote + ") — zero DB execution.");
            });
        }

        public void displayParameterizedPreview(@NotNull XmlTag statementTag,
                                                @NotNull Map<String, Object> bindings,
                                                @NotNull ParameterizedSqlTester.TestPreviewResult result) {
            PreparedParameterizedPreview prepared = prepareParameterizedPreview(project, statementTag, bindings);
            applyParameterizedPreview(prepared.pointer, prepared.formattedBindings, result);
        }

        private void applyParameterizedPreview(@Nullable SmartPsiElementPointer<XmlTag> pointer,
                                               @NotNull String formattedBindings,
                                               @NotNull ParameterizedSqlTester.TestPreviewResult result) {
            runOnEdt(project, () -> {
                this.boundStatementPointer = pointer;
                this.currentPreviewResult = result;
                bindingsArea.setText(formattedBindings);
                bindingsArea.setCaretPosition(0);
                updateParameterizedReadout(result);
                adjustParameterizedSplitLayout();
                revalidate();
                repaint();
            });
        }

        private static final class EvaluationOutcome {
            final boolean missingStatement;
            final boolean indexing;
            final @Nullable ParameterizedSqlTester.TestPreviewResult result;
            final @Nullable String formattedBindings;

            private EvaluationOutcome(boolean missingStatement,
                                      boolean indexing,
                                      @Nullable ParameterizedSqlTester.TestPreviewResult result,
                                      @Nullable String formattedBindings) {
                this.missingStatement = missingStatement;
                this.indexing = indexing;
                this.result = result;
                this.formattedBindings = formattedBindings;
            }

            static EvaluationOutcome missing() {
                return new EvaluationOutcome(true, false, null, null);
            }

            static EvaluationOutcome indexing() {
                return new EvaluationOutcome(false, true, null, null);
            }

            static EvaluationOutcome success(@NotNull ParameterizedSqlTester.TestPreviewResult result,
                                             @Nullable String formattedBindings) {
                return new EvaluationOutcome(false, false, result, formattedBindings);
            }
        }

        void reevaluateBoundStatement(boolean resetToDefaults) {
            if (project.isDisposed()) return;
            SmartPsiElementPointer<XmlTag> pointer = this.boundStatementPointer;
            if (pointer == null) {
                applyUnavailableBoundStatement(resetToDefaults);
                return;
            }
            if (DumbService.isDumb(project)) {
                applyIndexingUnavailable();
                return;
            }

            String rawBindingsText = resetToDefaults ? null : bindingsArea.getText();
            EvaluationOutcome outcome;
            try {
                // Commit pending editor documents on EDT before acquiring ReadAction so unsaved edits are reflected.
                commitPendingDocumentsIfOnEdt(project);
                outcome = ReadAction.compute(() ->
                        evaluateBoundPointerInReadAction(pointer, resetToDefaults, rawBindingsText));
            } catch (IndexNotReadyException e) {
                applyIndexingUnavailable();
                return;
            } catch (ProcessCanceledException pce) {
                applyCancelledEvaluation();
                throw pce;
            } catch (RuntimeException | Error ex) {
                applyFailedEvaluation(ex);
                throw ex;
            }

            if (outcome.indexing) {
                applyIndexingUnavailable();
                return;
            }
            if (outcome.missingStatement || outcome.result == null) {
                applyUnavailableBoundStatement(resetToDefaults);
                return;
            }

            ParameterizedSqlTester.TestPreviewResult evaluated = outcome.result;
            String formattedBindings = outcome.formattedBindings;
            runOnEdt(project, () -> {
                if (formattedBindings != null) {
                    bindingsArea.setText(formattedBindings);
                    bindingsArea.setCaretPosition(0);
                }
                this.currentPreviewResult = evaluated;
                project.putUserData(TestParameterizedSqlIntention.LAST_TEST_RESULT_KEY, evaluated);
                updateParameterizedReadout(evaluated);
            });
        }

        @NotNull
        private EvaluationOutcome evaluateBoundPointerInReadAction(
                @NotNull SmartPsiElementPointer<XmlTag> pointer,
                boolean resetToDefaults,
                @Nullable String rawBindingsText) {
            if (project.isDisposed()) {
                return EvaluationOutcome.missing();
            }
            if (DumbService.isDumb(project)) {
                return EvaluationOutcome.indexing();
            }
            XmlTag tag = pointer.getElement();
            if (tag == null || !tag.isValid() || !MapperXmlSupport.isStatement(tag)
                    || !MapperXmlSupport.isMapper(tag.getParentTag())) {
                return EvaluationOutcome.missing();
            }

            Map<String, Object> bindings;
            String formattedBindings = null;
            java.util.List<String> parseWarnings = new java.util.ArrayList<>();
            if (resetToDefaults) {
                bindings = ParameterizedSqlTester.buildDefaultBindings(tag);
                formattedBindings = ParameterizedSqlTester.formatBindingsForSqlLab(tag, bindings);
            } else {
                bindings = ParameterizedSqlTester.parseUserBindingsWithWarnings(rawBindingsText, parseWarnings);
            }

            ParameterizedSqlTester.TestPreviewResult result =
                    ParameterizedSqlTester.evaluateAndRender(tag, bindings, parseWarnings);
            return EvaluationOutcome.success(result, formattedBindings);
        }

        private void applyUnavailableBoundStatement(boolean resetToDefaults) {
            runOnEdt(project, () -> {
                ParameterizedSqlTester.TestPreviewResult last = TestParameterizedSqlIntention.getLastResult(project);
                if (last != null && !resetToDefaults) {
                    this.currentPreviewResult = last;
                    updateParameterizedReadout(last);
                    previewStatusLabel.setText("Statement reference is no longer valid; showing last recorded preview.");
                } else {
                    this.currentPreviewResult = null;
                    previewOutputArea.setText("No active MyBatis XML statement is bound (or the statement was removed). "
                            + "Invoke 'Test / preview parameterized MyBatis SQL (offline)' on a statement first.");
                    previewOutputArea.setCaretPosition(0);
                    previewStatusLabel.setText("Bound statement unavailable.");
                }
            });
        }

        private void applyIndexingUnavailable() {
            runOnEdt(project, () -> {
                this.currentPreviewResult = null;
                previewStatusLabel.setText("Indexing in progress — preview unavailable until indexing finishes.");
                previewOutputArea.setText("IDE indexing is in progress. Please wait until indexing finishes and click 'Evaluate Preview' again.");
                previewOutputArea.setCaretPosition(0);
            });
        }

        private void applyCancelledEvaluation() {
            runOnEdt(project, () -> {
                this.currentPreviewResult = null;
                previewStatusLabel.setText("Preview evaluation cancelled; click 'Evaluate Preview' to retry.");
                previewOutputArea.setText("Preview evaluation was cancelled before completion. Click 'Evaluate Preview' to retry.");
                previewOutputArea.setCaretPosition(0);
            });
        }

        private void applyFailedEvaluation(@NotNull Throwable error) {
            String summary = describeFailure(error);
            runOnEdt(project, () -> {
                this.currentPreviewResult = null;
                previewStatusLabel.setText("Preview evaluation failed (" + error.getClass().getSimpleName() + ").");
                previewOutputArea.setText("Failed to evaluate parameterized SQL preview:\n" + summary);
                previewOutputArea.setCaretPosition(0);
            });
        }

        void runSlowSqlDiagnosis(@NotNull String sqlToAnalyze,
                                 @Nullable String sqlForDisplay,
                                 @Nullable String namespace,
                                 boolean switchToExplainTab) {
            if (project.isDisposed()) return;
            if (DumbService.isDumb(project)) {
                applyExplainUnavailable(
                        "Indexing in progress — offline schema diagnosis unavailable until indexing finishes.",
                        "IDE indexing is in progress. Please wait until indexing finishes and retry.",
                        sqlForDisplay, namespace, switchToExplainTab);
                return;
            }

            ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport report;
            try {
                report = ReadAction.compute(() -> {
                    if (DumbService.isDumb(project)) {
                        throw IndexNotReadyException.create();
                    }
                    return ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(project, sqlToAnalyze, namespace);
                });
            } catch (IndexNotReadyException e) {
                applyExplainUnavailable(
                        "Indexing in progress — offline schema diagnosis unavailable until indexing finishes.",
                        "IDE indexing is in progress. Please wait until indexing finishes and retry.",
                        sqlForDisplay, namespace, switchToExplainTab);
                return;
            } catch (ProcessCanceledException pce) {
                applyExplainUnavailable(
                        "Slow SQL diagnosis cancelled; retry to run again.",
                        "Slow SQL diagnosis was cancelled before completion.",
                        sqlForDisplay, namespace, switchToExplainTab);
                throw pce;
            } catch (RuntimeException | Error ex) {
                applyExplainUnavailable(
                        "Slow SQL diagnosis failed (" + ex.getClass().getSimpleName() + ").",
                        "Failed to diagnose SQL:\n" + describeFailure(ex),
                        sqlForDisplay, namespace, switchToExplainTab);
                throw ex;
            }

            runOnEdt(project, () -> {
                project.putUserData(DiagnoseSqlPerformanceIntention.LAST_SLOW_SQL_REPORT_KEY, report);
                displaySlowSqlReport(sqlForDisplay, namespace, report);
                if (switchToExplainTab) {
                    selectTab(TAB_EXPLAIN);
                }
            });
        }

        private void applyExplainUnavailable(@NotNull String status,
                                             @NotNull String output,
                                             @Nullable String sqlForDisplay,
                                             @Nullable String namespace,
                                             boolean switchToExplainTab) {
            runOnEdt(project, () -> {
                this.activeExplainNamespace = namespace;
                this.currentSlowSqlReport = null;
                if (sqlForDisplay != null) {
                    explainInputArea.setText(sqlForDisplay);
                    explainInputArea.setCaretPosition(0);
                }
                explainOutputArea.setText(output);
                explainOutputArea.setCaretPosition(0);
                explainStatusLabel.setText(status);
                if (switchToExplainTab) {
                    selectTab(TAB_EXPLAIN);
                }
            });
        }

        private void updateParameterizedReadout(@NotNull ParameterizedSqlTester.TestPreviewResult result) {
            String nsSuffix = result.mapperNamespace != null ? " [" + result.mapperNamespace + "]" : "";
            statementLabel.setText("Statement: <" + result.tagName + " id=\"" + result.statementId + "\">" + nsSuffix);
            previewStatusLabel.setText((result.readOnlySafe ? "READ-ONLY SELECT" : "READ-ONLY GUARD (" + result.statementKind + ")")
                    + " | " + result.boundParameters.size() + " bound param(s) | "
                    + result.warnings.size() + " warning(s) | "
                    + result.schemaDiagnostics.size() + " schema note(s) — offline preview only.");
            previewOutputArea.setText(result.formatReport());
            previewOutputArea.setCaretPosition(0);
        }

        public void displaySlowSqlReport(@Nullable String sqlInput,
                                         @Nullable String namespace,
                                         @NotNull ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport report) {
            this.activeExplainNamespace = namespace;
            this.currentSlowSqlReport = report;
            if (sqlInput != null) {
                explainInputArea.setText(sqlInput);
                explainInputArea.setCaretPosition(0);
            }
            explainOutputArea.setText(report.formatSummary());
            explainOutputArea.setCaretPosition(0);
            String nsInfo = namespace != null ? " | Namespace: " + namespace : "";
            explainStatusLabel.setText("Slow SQL diagnosis: " + report.findings.size() + " finding(s)"
                    + nsInfo + " — offline static analysis only.");
        }

        public void displayExplainReport(@Nullable String rawExplain,
                                         @NotNull ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport report) {
            this.currentSlowSqlReport = null;
            if (rawExplain != null) {
                explainInputArea.setText(rawExplain);
                explainInputArea.setCaretPosition(0);
            }
            explainOutputArea.setText(report.formatSummary());
            explainOutputArea.setCaretPosition(0);
            explainStatusLabel.setText("Parsed EXPLAIN (" + report.format + "): "
                    + report.findings.size() + " bottleneck(s), " + report.errors.size() + " error(s) — offline only.");
        }

        private void copyToClipboard(@NotNull String text) {
            this.lastCopiedText = text;
            try {
                CopyPasteManager.getInstance().setContents(new StringSelection(text));
            } catch (Throwable ignored) {
                // Headless/sandbox clipboard environments may be unavailable; lastCopiedText still tracks copy content.
            }
        }

        // Package/public accessors for testing & inspection
        @NotNull public JBTabbedPane getTabbedPane() { return tabs; }
        @NotNull public JBTextArea getLogInputArea() { return logInputArea; }
        @NotNull public JBTextArea getLogOutputArea() { return logOutputArea; }
        @NotNull public JLabel getLogStatusLabel() { return logStatusLabel; }
        @NotNull public JButton getConvertLogButton() { return convertLogButton; }
        @NotNull public JButton getLoadLatestLogButton() { return loadLatestLogButton; }
        @NotNull public JButton getCopyLogSqlButton() { return copyLogSqlButton; }
        @NotNull public JButton getOfflineReplayButton() { return offlineReplayButton; }
        @NotNull public JButton getCopyReplayScriptButton() { return copyReplayScriptButton; }
        @NotNull public JButton getSendLogToExplainButton() { return sendLogToExplainButton; }
        @NotNull public JButton getClearLogButton() { return clearLogButton; }
        @NotNull public JComboBox<String> getLogEntrySelector() { return logEntrySelector; }

        @NotNull public JLabel getStatementLabel() { return statementLabel; }
        @NotNull public JLabel getPreviewStatusLabel() { return previewStatusLabel; }
        @NotNull public JBTextArea getBindingsArea() { return bindingsArea; }
        @NotNull public JBTextArea getPreviewOutputArea() { return previewOutputArea; }
        @NotNull public JBScrollPane getBindingsScrollPane() { return bindingsScrollPane; }
        @NotNull public JBScrollPane getPreviewScrollPane() { return previewScrollPane; }
        @NotNull public JSplitPane getParameterizedSplitPane() { return parameterizedSplit; }
        @NotNull public JButton getEvaluatePreviewButton() { return evaluatePreviewButton; }
        @NotNull public JButton getResetBindingsButton() { return resetBindingsButton; }
        @NotNull public JButton getCopyRenderedSqlButton() { return copyRenderedSqlButton; }
        @NotNull public JButton getCopyPreparedSqlButton() { return copyPreparedSqlButton; }
        @NotNull public JButton getSendPreviewToExplainButton() { return sendPreviewToExplainButton; }

        @NotNull public JBTextArea getExplainInputArea() { return explainInputArea; }
        @NotNull public JBTextArea getExplainOutputArea() { return explainOutputArea; }
        @NotNull public JLabel getExplainStatusLabel() { return explainStatusLabel; }
        @NotNull public JButton getAnalyzeExplainButton() { return analyzeExplainButton; }
        @NotNull public JButton getDiagnoseSqlButton() { return diagnoseSqlButton; }
        @NotNull public JButton getCopyExplainSqlButton() { return copyExplainSqlButton; }
        @Nullable public SmartPsiElementPointer<XmlTag> getBoundStatementPointer() { return boundStatementPointer; }
        void setBoundStatementPointerForTest(@Nullable SmartPsiElementPointer<XmlTag> pointer) { this.boundStatementPointer = pointer; }
        @Nullable public String getLastCopiedText() { return lastCopiedText; }
        @Nullable public ParameterizedSqlTester.TestPreviewResult getCurrentPreviewResult() { return currentPreviewResult; }
        @Nullable public MyBatisLogConverter.ConversionResult getCurrentLogResult() { return currentLogResult; }
        @Nullable public MyBatisLogConverter.OfflineReplayReport getCurrentReplayReport() { return currentReplayReport; }
        @Nullable public ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport getCurrentSlowSqlReport() { return currentSlowSqlReport; }
    }
}
