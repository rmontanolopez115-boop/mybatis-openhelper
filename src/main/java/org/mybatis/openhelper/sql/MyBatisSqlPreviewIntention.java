package org.mybatis.openhelper.sql;

import com.intellij.codeInsight.hint.HintManager;
import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import com.intellij.psi.PsiElement;
import com.intellij.psi.xml.XmlTag;
import com.intellij.util.IncorrectOperationException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;

/**
 * XML intention action that expands dynamic MyBatis SQL ({@code <include>}, {@code <where>},
 * {@code <set>}, {@code <trim>}, {@code <if>}, {@code <choose>}, {@code <foreach>}) and displays
 * an inline preview with static analysis notes.
 */
public final class MyBatisSqlPreviewIntention extends PsiElementBaseIntentionAction {
    public static final Key<String> LAST_PREVIEW_KEY = Key.create("mybatis.openhelper.lastSqlPreview");

    @Override
    public @NotNull String getFamilyName() {
        return "MyBatis OpenHelper";
    }

    @Override
    public @NotNull String getText() {
        return "Preview expanded MyBatis SQL";
    }

    @Override
    public boolean startInWriteAction() {
        return false;
    }

    @Override
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (DumbService.isDumb(project)) return false;
        return SqlSchemaCompletion.findEnclosingSqlRoot(element) != null;
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element)
            throws IncorrectOperationException {
        XmlTag tag = SqlSchemaCompletion.findEnclosingSqlRoot(element);
        if (tag == null) return;
        String preview = renderPreview(tag);
        project.putUserData(LAST_PREVIEW_KEY, preview);
        if (editor != null && !ApplicationManager.getApplication().isHeadlessEnvironment()) {
            HintManager.getInstance().showInformationHint(editor, preview);
        }
    }

    @NotNull
    public static String renderPreview(@NotNull XmlTag statementOrSqlTag) {
        DynamicSqlExpander.ExpandedSql expanded = DynamicSqlExpander.expand(statementOrSqlTag);
        SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyze(expanded);
        StringBuilder sb = new StringBuilder();
        String id = statementOrSqlTag.getAttributeValue("id");
        sb.append("<").append(statementOrSqlTag.getName());
        if (id != null && !id.isBlank()) {
            sb.append(" id=\"").append(id).append('"');
        }
        sb.append(">\n");
        sb.append(expanded.formatPreview());

        List<String> notes = collectNotes(statementOrSqlTag, expanded, analysis);
        if (!notes.isEmpty()) {
            sb.append("\n\nNotes:");
            for (String note : notes) {
                sb.append("\n- ").append(note);
            }
        }
        return sb.toString();
    }

    @NotNull
    static List<String> collectNotes(@NotNull XmlTag tag,
                                     @NotNull DynamicSqlExpander.ExpandedSql expanded,
                                     @NotNull SqlAnalyzer.AnalysisResult analysis) {
        List<String> notes = new ArrayList<>();
        if (expanded.expandedIncludeCount > 0) {
            notes.add("Expanded " + expanded.expandedIncludeCount + " <include> fragment(s)");
        }
        for (DynamicSqlExpander.Diagnostic d : expanded.diagnostics) {
            notes.add(d.message);
        }
        for (SqlAnalyzer.SyntaxIssue issue : analysis.syntaxIssues) {
            notes.add(issue.message);
        }
        if (!"sql".equals(tag.getName())
                && (analysis.statementKind == SqlAnalyzer.StatementKind.UPDATE
                || analysis.statementKind == SqlAnalyzer.StatementKind.DELETE)) {
            if (!analysis.hasWhereClause && !expanded.hasUnresolvedInclude) {
                notes.add("Dangerous " + analysis.statementKind + " without WHERE clause");
            } else if (expanded.dynamicWhereMayBeEmpty) {
                notes.add("Dynamic WHERE in " + analysis.statementKind + " may become empty at runtime");
            } else if (analysis.hasTautologyWhere) {
                notes.add("Tautological WHERE clause in " + analysis.statementKind);
            }
        }
        if (!analysis.dollarRisks.isEmpty()) {
            notes.add("Contains " + analysis.dollarRisks.size() + " raw '${...}' interpolation(s)");
        }
        return notes;
    }

    @Nullable
    public static String getLastPreview(@NotNull Project project) {
        return project.getUserData(LAST_PREVIEW_KEY);
    }
}
