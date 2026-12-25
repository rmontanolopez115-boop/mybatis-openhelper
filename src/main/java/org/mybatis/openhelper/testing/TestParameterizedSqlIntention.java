package org.mybatis.openhelper.testing;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.Key;
import com.intellij.psi.PsiElement;
import com.intellij.psi.xml.XmlTag;
import com.intellij.util.IncorrectOperationException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Map;

/**
 * Intention action for offline parameterized SQL testing and dynamic SQL binding preview
 * on MyBatis XML statements and Java mapper methods. Sends the statement, editable bindings,
 * and preview result directly into the SQL Lab tool window. Strictly read-only preview (never executes DB queries).
 */
public final class TestParameterizedSqlIntention extends PsiElementBaseIntentionAction {
    public static final Key<ParameterizedSqlTester.TestPreviewResult> LAST_TEST_RESULT_KEY =
            Key.create("mybatis.openhelper.lastParameterizedSqlResult");
    public static final Key<Map<String, Object>> TEST_BINDINGS_OVERRIDE_KEY =
            Key.create("mybatis.openhelper.testBindingsOverride");

    @Override
    public @NotNull String getFamilyName() {
        return "MyBatis OpenHelper";
    }

    @Override
    public @NotNull String getText() {
        return "Test / preview parameterized MyBatis SQL (offline)";
    }

    @Override
    public boolean startInWriteAction() {
        return false;
    }

    @Override
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (DumbService.isDumb(project)) return false;
        return ParameterizedSqlTester.resolveStatementTag(element) != null;
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element)
            throws IncorrectOperationException {
        XmlTag tag = ParameterizedSqlTester.resolveStatementTag(element);
        if (tag == null) return;
        runParameterizedPreview(project, tag);
    }

    static void runParameterizedPreview(@NotNull Project project, @NotNull XmlTag tag) {
        Map<String, Object> bindings = project.getUserData(TEST_BINDINGS_OVERRIDE_KEY);
        if (bindings == null) {
            bindings = ParameterizedSqlTester.buildDefaultBindings(tag);
        }

        ParameterizedSqlTester.TestPreviewResult result = ParameterizedSqlTester.evaluateAndRender(tag, bindings);
        project.putUserData(LAST_TEST_RESULT_KEY, result);

        boolean shownInLab = MyBatisSqlLabToolWindowFactory.showParameterizedPreview(project, tag, bindings, result);
        if (!shownInLab
                && !ApplicationManager.getApplication().isHeadlessEnvironment()
                && !ApplicationManager.getApplication().isUnitTestMode()) {
            String initial = ParameterizedSqlTester.formatBindingsForEditor(bindings);
            String edited = Messages.showMultilineInputDialog(
                    project,
                    "Edit parameter bindings (key = value, offline preview only — never executed against any DB):",
                    "Parameterized MyBatis SQL Preview",
                    initial,
                    null,
                    null);
            if (edited == null) return;
            bindings = ParameterizedSqlTester.parseUserBindings(edited);
            result = ParameterizedSqlTester.evaluateAndRender(tag, bindings);
            project.putUserData(LAST_TEST_RESULT_KEY, result);
            Messages.showInfoMessage(project, result.formatReport(),
                    "Parameterized MyBatis SQL Preview (Offline Read-Only)");
        }
    }

    @Nullable
    public static ParameterizedSqlTester.TestPreviewResult getLastResult(@NotNull Project project) {
        return project.getUserData(LAST_TEST_RESULT_KEY);
    }

    public static void setTestBindingsOverride(@NotNull Project project, @Nullable Map<String, Object> bindings) {
        project.putUserData(TEST_BINDINGS_OVERRIDE_KEY, bindings);
    }
}
