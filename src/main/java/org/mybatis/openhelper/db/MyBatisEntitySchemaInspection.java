package org.mybatis.openhelper.db;

import com.intellij.codeInspection.LocalInspectionTool;
import com.intellij.codeInspection.LocalQuickFix;
import com.intellij.codeInspection.ProblemDescriptor;
import com.intellij.codeInspection.ProblemsHolder;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.JavaElementVisitor;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiElementVisitor;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.annotations.NotNull;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;

import java.util.List;

/**
 * Conservative Java entity &lt;-&gt; offline database schema consistency inspection.
 * Flags missing tables/columns, incompatible SQL/Java types, primitive-on-nullable risks,
 * nullability drift, PK mismatches, column length overflows, and omitted required DB columns.
 */
public final class MyBatisEntitySchemaInspection extends LocalInspectionTool {
    public static final String SHORT_NAME = "MyBatisEntitySchemaConsistency";

    private static final class MergeEntityWithSchemaQuickFix implements LocalQuickFix {
        @Override
        public @NotNull String getFamilyName() {
            return "Merge entity and CRUD with offline schema (preview)";
        }

        @Override
        public boolean startInWriteAction() {
            return false;
        }

        @Override
        public PsiElement getElementToMakeWritable(@NotNull com.intellij.psi.PsiFile currentFile) {
            return currentFile;
        }

        @Override
        public void applyFix(@NotNull Project project, @NotNull ProblemDescriptor descriptor) {
            PsiElement el = descriptor.getPsiElement();
            PsiClass cls = PsiTreeUtil.getParentOfType(el, PsiClass.class, false);
            if (cls == null) return;
            GenerationPlan plan = CrudCodeGenerator.planMergeForExistingEntity(cls);
            SafeChangeApplier.previewAndApply(project, plan);
        }
    }

    @Override
    public @NotNull String getShortName() {
        return SHORT_NAME;
    }

    @Override
    public @NotNull PsiElementVisitor buildVisitor(@NotNull ProblemsHolder holder, boolean isOnTheFly) {
        Project project = holder.getProject();
        if (DumbService.isDumb(project)) return PsiElementVisitor.EMPTY_VISITOR;

        return new JavaElementVisitor() {
            @Override
            public void visitClass(PsiClass aClass) {
                List<DatabaseConsistencyChecker.ConsistencyIssue> issues =
                        DatabaseConsistencyChecker.checkEntityClass(aClass);
                if (issues.isEmpty()) return;

                boolean canOfferMerge = aClass.getContainingFile() != null
                        && issues.stream().anyMatch(i ->
                                i.kind == DatabaseConsistencyChecker.IssueKind.UNMAPPED_REQUIRED_COLUMN
                                        || i.kind == DatabaseConsistencyChecker.IssueKind.TYPE_MISMATCH
                                        || i.kind == DatabaseConsistencyChecker.IssueKind.NARROWING_TYPE
                                        || i.kind == DatabaseConsistencyChecker.IssueKind.PRIMITIVE_NULLABLE);

                for (DatabaseConsistencyChecker.ConsistencyIssue issue : issues) {
                    PsiElement anchor = issue.anchor != null ? issue.anchor : aClass.getNameIdentifier();
                    if (anchor == null) continue;
                    if (canOfferMerge && (issue.kind == DatabaseConsistencyChecker.IssueKind.UNMAPPED_REQUIRED_COLUMN
                            || issue.kind == DatabaseConsistencyChecker.IssueKind.TYPE_MISMATCH
                            || issue.kind == DatabaseConsistencyChecker.IssueKind.NARROWING_TYPE
                            || issue.kind == DatabaseConsistencyChecker.IssueKind.PRIMITIVE_NULLABLE)) {
                        holder.registerProblem(anchor, issue.message, issue.severity,
                                new MergeEntityWithSchemaQuickFix());
                    } else {
                        holder.registerProblem(anchor, issue.message, issue.severity);
                    }
                }
            }
        };
    }
}
