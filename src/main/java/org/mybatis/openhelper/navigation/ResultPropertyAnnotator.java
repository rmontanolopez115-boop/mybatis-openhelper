package org.mybatis.openhelper.navigation;

import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.lang.annotation.AnnotationHolder;
import com.intellij.lang.annotation.Annotator;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.ElementManipulators;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiType;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import org.jetbrains.annotations.NotNull;

import java.util.List;

public final class ResultPropertyAnnotator implements Annotator {
    @Override
    public void annotate(@NotNull PsiElement element, @NotNull AnnotationHolder holder) {
        if (!(element instanceof XmlAttributeValue) || DumbService.isDumb(element.getProject())) return;
        XmlAttributeValue value = (XmlAttributeValue) element;
        if (value.getContainingFile().getFileType() != XmlFileType.INSTANCE
                || !value.getManager().isInProject(value)) return;
        if (!(value.getParent() instanceof XmlAttribute)) return;
        XmlAttribute attribute = (XmlAttribute) value.getParent();
        if (!ResultMapModel.isResultPropertyAttribute(attribute)) return;

        TextRange valueRange = ElementManipulators.getValueTextRange(value);
        if (valueRange.isEmpty()) return;
        TextRange trimmed = XmlIdReferences.trimmedRange(valueRange, valueRange.substring(value.getText()));
        if (trimmed == null) return;
        String path = trimmed.substring(value.getText());
        if (!path.matches(ParameterModel.PATH)) return;

        PsiType ownerType = ResultMapModel.ownerTypeForPropertyTag(attribute.getParent());
        if (ownerType == null) return;

        List<ResultMapModel.Segment> segments = ResultMapModel.resolveSegments(ownerType, path);
        for (ResultMapModel.Segment segment : segments) {
            if (segment.resolved == null) {
                if (!segment.checkableOwner) return;
                PsiClass ownerClass = PsiUtil.resolveClassInType(segment.ownerType);
                String ownerName = ownerClass != null && ownerClass.getQualifiedName() != null
                        ? ownerClass.getQualifiedName() : segment.ownerType.getPresentableText();
                int docStart = value.getTextRange().getStartOffset() + trimmed.getStartOffset() + segment.offset;
                holder.newAnnotation(HighlightSeverity.WEAK_WARNING,
                                "Unknown MyBatis resultMap property '" + segment.name + "' in " + ownerName)
                        .range(TextRange.from(docStart, segment.length))
                        .create();
                return;
            }
        }
    }
}
