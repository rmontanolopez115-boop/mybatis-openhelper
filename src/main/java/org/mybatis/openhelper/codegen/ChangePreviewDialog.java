package org.mybatis.openhelper.codegen;

import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.DiffManager;
import com.intellij.diff.DiffRequestPanel;
import com.intellij.diff.contents.DiffContent;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.ui.JBSplitter;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBScrollPane;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.*;

/**
 * Interactive modal diff preview dialog allowing developers to review every created or modified file
 * side-by-side before confirming any write. Cancelling performs zero file edits.
 */
public final class ChangePreviewDialog extends DialogWrapper {
    private final Project project;
    private final GenerationPlan plan;
    private DiffRequestPanel diffPanel;
    private JBList<GenerationPlan.FileChange> fileList;

    public ChangePreviewDialog(@NotNull Project project, @NotNull GenerationPlan plan) {
        super(project, true);
        this.project = project;
        this.plan = plan;
        setTitle("MyBatis OpenHelper Preview: " + plan.title);
        setOKButtonText("Apply Changes");
        setCancelButtonText("Cancel");
        init();
    }

    @Override
    protected @Nullable JComponent createCenterPanel() {
        JPanel root = new JPanel(new BorderLayout(0, 8));
        root.setPreferredSize(new Dimension(960, 620));

        // Summary + warnings banner
        JPanel top = new JPanel();
        top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS));
        JLabel summaryLabel = new JLabel(plan.summary);
        summaryLabel.setFont(summaryLabel.getFont().deriveFont(Font.BOLD));
        top.add(summaryLabel);
        for (String warning : plan.warnings) {
            JLabel warnLabel = new JLabel("Note: " + warning);
            top.add(warnLabel);
        }
        root.add(top, BorderLayout.NORTH);

        DefaultListModel<GenerationPlan.FileChange> model = new DefaultListModel<>();
        for (GenerationPlan.FileChange change : plan.changes) {
            model.addElement(change);
        }
        fileList = new JBList<>(model);
        fileList.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        fileList.setCellRenderer(new DefaultListCellRenderer() {
            @Override
            public Component getListCellRendererComponent(JList<?> list, Object value, int index,
                                                          boolean isSelected, boolean cellHasFocus) {
                super.getListCellRendererComponent(list, value, index, isSelected, cellHasFocus);
                if (value instanceof GenerationPlan.FileChange) {
                    GenerationPlan.FileChange fc = (GenerationPlan.FileChange) value;
                    String badge = fc.kind == GenerationPlan.ChangeKind.CREATE_FILE ? "[CREATE] " : "[MODIFY] ";
                    setText(badge + fc.fileName + " — " + fc.summary);
                    setToolTipText(fc.displayPath);
                }
                return this;
            }
        });

        diffPanel = DiffManager.getInstance().createRequestPanel(project, getDisposable(), getWindow());
        fileList.addListSelectionListener(e -> {
            if (!e.getValueIsAdjusting()) {
                updateDiffForSelection();
            }
        });

        JBSplitter splitter = new JBSplitter(false, 0.28f);
        splitter.setFirstComponent(new JBScrollPane(fileList));
        splitter.setSecondComponent(diffPanel.getComponent());
        root.add(splitter, BorderLayout.CENTER);

        if (!plan.changes.isEmpty()) {
            fileList.setSelectedIndex(0);
            updateDiffForSelection();
        }
        return root;
    }

    private void updateDiffForSelection() {
        GenerationPlan.FileChange selected = fileList.getSelectedValue();
        if (selected == null || diffPanel == null) return;
        FileType fileType = FileTypeManager.getInstance().getFileTypeByFileName(selected.fileName);
        DiffContentFactory factory = DiffContentFactory.getInstance();
        DiffContent before = factory.create(project, selected.beforeContent, fileType);
        DiffContent after = factory.create(project, selected.afterContent, fileType);
        String leftTitle = selected.kind == GenerationPlan.ChangeKind.CREATE_FILE ? "(New File)" : "Before";
        SimpleDiffRequest request = new SimpleDiffRequest(
                selected.displayPath, before, after, leftTitle, "After (Proposed)");
        diffPanel.setRequest(request);
    }
}
