package org.mybatis.openhelper.testing;

import com.intellij.codeInspection.LocalInspectionTool;
import com.intellij.codeInspection.ProblemHighlightType;
import com.intellij.codeInspection.ProblemsHolder;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiElementVisitor;
import com.intellij.psi.XmlElementVisitor;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.mybatis.openhelper.navigation.MapperXmlSupport;

/**
 * Conservative offline inspection that highlights static slow-SQL and index-usage risks
 * in MyBatis XML mapper statements without connecting to any real database.
 */
public final class MyBatisSlowSqlInspection extends LocalInspectionTool {
    @Override
    public @NotNull String getShortName() {
        return "MyBatisSlowSql";
    }

    @Override
    public @NotNull PsiElementVisitor buildVisitor(@NotNull ProblemsHolder holder, boolean isOnTheFly) {
        if (DumbService.isDumb(holder.getProject())) {
            return PsiElementVisitor.EMPTY_VISITOR;
        }
        if (!(holder.getFile() instanceof XmlFile)) {
            return PsiElementVisitor.EMPTY_VISITOR;
        }
        XmlTag root = ((XmlFile) holder.getFile()).getRootTag();
        if (!MapperXmlSupport.isMapper(root)) {
            return PsiElementVisitor.EMPTY_VISITOR;
        }

        return new XmlElementVisitor() {
            @Override
            public void visitXmlTag(XmlTag tag) {
                if (tag.getParentTag() != root || !MapperXmlSupport.isStatement(tag)) return;
                if ("insert".equals(tag.getName())) return;
                if (com.intellij.psi.util.PsiTreeUtil.hasErrorElements(tag)) return;
                ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport report =
                        ExecutionPlanAndSlowSqlAnalyzer.diagnoseStatement(tag);
                if (report.findings.isEmpty()) return;

                TextRange tagRange = tag.getTextRange();
                for (ExecutionPlanAndSlowSqlAnalyzer.DiagnosticFinding finding : report.findings) {
                    TextRange relRange = toRelativeRange(tagRange, finding.directFileRange);
                    PsiElement anchor = tag;
                    ProblemHighlightType highlightType =
                            finding.severity == ExecutionPlanAndSlowSqlAnalyzer.Severity.WARNING
                                    ? ProblemHighlightType.GENERIC_ERROR_OR_WARNING
                                    : ProblemHighlightType.WEAK_WARNING;
                    if (relRange != null) {
                        holder.registerProblem(anchor,
                                finding.message + " — " + finding.recommendation,
                                highlightType, relRange);
                    } else {
                        int nameLen = Math.min(tag.getName().length() + 1, Math.max(1, tagRange.getLength()));
                        holder.registerProblem(anchor,
                                finding.message + " — " + finding.recommendation,
                                highlightType, new TextRange(0, nameLen));
                    }
                }
            }
        };
    }

    private static TextRange toRelativeRange(@NotNull TextRange parentRange, TextRange fileRange) {
        if (fileRange == null) return null;
        if (fileRange.getStartOffset() < parentRange.getStartOffset()
                || fileRange.getEndOffset() > parentRange.getEndOffset()
                || fileRange.isEmpty()) {
            return null;
        }
        return new TextRange(
                fileRange.getStartOffset() - parentRange.getStartOffset(),
                fileRange.getEndOffset() - parentRange.getStartOffset()
        );
    }
}
