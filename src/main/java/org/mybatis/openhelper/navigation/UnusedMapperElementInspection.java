package org.mybatis.openhelper.navigation;

import com.intellij.codeInspection.*;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiElementVisitor;
import com.intellij.psi.XmlElementVisitor;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;

/**
 * Detects unused top-level MyBatis XML statements, {@code <resultMap>} definitions,
 * and {@code <sql>} fragments and offers safe deletion when unambiguous.
 */
public final class UnusedMapperElementInspection extends LocalInspectionTool {
    public static final String SHORT_NAME = "MyBatisUnusedMapperElement";

    @Override
    public @NotNull String getShortName() {
        return SHORT_NAME;
    }

    @Override
    public @NotNull PsiElementVisitor buildVisitor(@NotNull ProblemsHolder holder, boolean isOnTheFly) {
        if (DumbService.isDumb(holder.getProject())) return PsiElementVisitor.EMPTY_VISITOR;
        return new XmlElementVisitor() {
            @Override
            public void visitXmlTag(XmlTag tag) {
                MapperUsageAnalyzer.UnusedKind kind = MapperUsageAnalyzer.classifyUnused(tag);
                if (kind == null) return;
                XmlAttribute idAttr = tag.getAttribute("id");
                if (idAttr == null || idAttr.getValueElement() == null) return;
                XmlAttributeValue idValue = idAttr.getValueElement();
                String id = idAttr.getValue();
                holder.registerProblem(
                        idValue,
                        "Unused MyBatis " + kind.label + " '" + id + "'",
                        ProblemHighlightType.LIKE_UNUSED_SYMBOL,
                        new DeleteUnusedMapperElementQuickFix(kind)
                );
            }
        };
    }

    static final class DeleteUnusedMapperElementQuickFix implements LocalQuickFix {
        private final MapperUsageAnalyzer.UnusedKind kind;

        DeleteUnusedMapperElementQuickFix(MapperUsageAnalyzer.UnusedKind kind) {
            this.kind = kind;
        }

        @Override
        public @NotNull String getName() {
            return "Delete unused MyBatis " + kind.label;
        }

        @Override
        public @NotNull String getFamilyName() {
            return "Delete unused MyBatis mapping";
        }

        @Override
        public void applyFix(@NotNull Project project, @NotNull ProblemDescriptor descriptor) {
            PsiElement element = descriptor.getPsiElement();
            if (!(element instanceof XmlAttributeValue)) return;
            XmlTag tag = XmlIdReferences.tagOf((XmlAttributeValue) element);
            if (tag != null) {
                MapperUsageAnalyzer.safeDelete(tag);
            }
        }
    }
}
