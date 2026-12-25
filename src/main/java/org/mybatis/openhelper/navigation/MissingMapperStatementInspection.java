package org.mybatis.openhelper.navigation;

import com.intellij.codeInspection.AbstractBaseJavaLocalInspectionTool;
import com.intellij.codeInspection.LocalQuickFix;
import com.intellij.codeInspection.ProblemDescriptor;
import com.intellij.codeInspection.ProblemsHolder;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;

/**
 * Detects MyBatis mapper interfaces missing a mapper XML file and mapper methods
 * missing an XML statement (when not implemented by MyBatis SQL annotations),
 * offering safe creation quick fixes when unambiguous.
 */
public final class MissingMapperStatementInspection extends AbstractBaseJavaLocalInspectionTool {
    public static final String SHORT_NAME = "MyBatisMissingMapperStatement";

    @Override
    public @NotNull String getShortName() {
        return SHORT_NAME;
    }

    @Override
    public @NotNull PsiElementVisitor buildVisitor(@NotNull ProblemsHolder holder, boolean isOnTheFly) {
        if (DumbService.isDumb(holder.getProject())) return PsiElementVisitor.EMPTY_VISITOR;
        return new JavaElementVisitor() {
            @Override
            public void visitClass(PsiClass aClass) {
                if (!MapperCoverage.isMissingMapperXml(aClass)) return;
                PsiIdentifier nameId = aClass.getNameIdentifier();
                if (nameId == null) return;
                if (MapperCoverage.canCreateMapperXml(aClass)) {
                    holder.registerProblem(
                            nameId,
                            "MyBatis mapper '" + aClass.getName() + "' has no mapper XML file",
                            new GenerateMapperXmlQuickFix()
                    );
                } else {
                    holder.registerProblem(
                            nameId,
                            "MyBatis mapper '" + aClass.getName() + "' has no mapper XML file"
                    );
                }
            }

            @Override
            public void visitMethod(PsiMethod method) {
                if (!MapperCoverage.isMissingStatement(method)) return;
                PsiIdentifier nameId = method.getNameIdentifier();
                PsiClass owner = method.getContainingClass();
                if (nameId == null || owner == null) return;

                List<LocalQuickFix> fixes = new ArrayList<>();
                if (MapperCoverage.canCreateStatement(method)) {
                    fixes.add(new CreateStatementQuickFix());
                } else if (MapperCoverage.canCreateMapperXml(owner)) {
                    fixes.add(new GenerateMapperXmlQuickFix());
                }

                String message;
                if (MapperCoverage.isOverloadedInMapper(owner, method)) {
                    message = "MyBatis XML statement '" + method.getName()
                            + "' is missing (automatic creation skipped: overloaded method name)";
                } else if (owner.getQualifiedName() != null
                        && MapperIndex.mapperRoots(method.getProject(), owner.getQualifiedName()).size() > 1) {
                    message = "MyBatis XML statement '" + method.getName()
                            + "' is missing (automatic creation skipped: multiple mapper XML files share this namespace)";
                } else {
                    message = "MyBatis XML statement '" + method.getName() + "' is not defined";
                }

                holder.registerProblem(nameId, message, fixes.toArray(LocalQuickFix.EMPTY_ARRAY));
            }
        };
    }

    private static final class CreateStatementQuickFix implements LocalQuickFix {
        @Override
        public @NotNull String getFamilyName() {
            return CreateMapperStatementIntention.TEXT;
        }

        @Override
        public void applyFix(@NotNull Project project, @NotNull ProblemDescriptor descriptor) {
            PsiElement element = descriptor.getPsiElement();
            if (element == null || !(element.getParent() instanceof PsiMethod)) return;
            MapperCoverage.createStatement((PsiMethod) element.getParent());
        }
    }

    private static final class GenerateMapperXmlQuickFix implements LocalQuickFix {
        @Override
        public @NotNull String getFamilyName() {
            return GenerateMapperXmlIntention.TEXT;
        }

        @Override
        public void applyFix(@NotNull Project project, @NotNull ProblemDescriptor descriptor) {
            PsiElement element = descriptor.getPsiElement();
            if (element == null) return;
            PsiElement parent = element.getParent();
            PsiClass owner = null;
            if (parent instanceof PsiClass) {
                owner = (PsiClass) parent;
            } else if (parent instanceof PsiMethod) {
                owner = ((PsiMethod) parent).getContainingClass();
            }
            if (owner != null) {
                MapperCoverage.createMapperXml(owner, false);
            }
        }
    }
}
