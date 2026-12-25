package org.mybatis.openhelper.navigation;

import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.util.TextRange;
import com.intellij.patterns.PlatformPatterns;
import com.intellij.psi.*;
import com.intellij.psi.util.PropertyUtilBase;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import com.intellij.util.IncorrectOperationException;
import com.intellij.util.ProcessingContext;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

public final class ResultPropertyReferences extends PsiReferenceContributor {
    static final class PropertyReference extends PsiReferenceBase<XmlAttributeValue> {
        private final PsiElement target;

        PropertyReference(XmlAttributeValue element, TextRange range, PsiElement target) {
            super(element, range, true);
            this.target = target;
        }

        @Override
        public PsiElement resolve() {
            return target;
        }

        @Override
        public PsiElement handleElementRename(@NotNull String newElementName) throws IncorrectOperationException {
            if (target instanceof PsiMethod) {
                String prop = PropertyUtilBase.getPropertyName(newElementName);
                if (prop == null || prop.isBlank()) return myElement;
                return super.handleElementRename(prop);
            }
            return super.handleElementRename(newElementName);
        }
    }

    static List<PropertyReference> findXmlReferences(PsiElement target) {
        if (target == null || !target.isValid() || DumbService.isDumb(target.getProject())) {
            return Collections.emptyList();
        }
        List<PropertyReference> found = new ArrayList<>();
        for (List<XmlAttributeValue> defs : MapperIndex.definitions(target.getProject(), "resultMap").values()) {
            for (XmlAttributeValue idVal : defs) {
                if (!idVal.isValid()) continue;
                XmlTag resultMap = XmlIdReferences.tagOf(idVal);
                if (resultMap == null) continue;
                for (XmlTag child : PsiTreeUtil.findChildrenOfType(resultMap, XmlTag.class)) {
                    XmlAttribute prop = child.getAttribute("property");
                    if (prop == null || !ResultMapModel.isResultPropertyAttribute(prop)) continue;
                    XmlAttributeValue val = prop.getValueElement();
                    if (val == null) continue;
                    for (PsiReference ref : val.getReferences()) {
                        if (ref instanceof PropertyReference
                                && target.getManager().areElementsEquivalent(ref.resolve(), target)) {
                            found.add((PropertyReference) ref);
                        }
                    }
                }
            }
        }
        return found;
    }

    @Override
    public void registerReferenceProviders(@NotNull PsiReferenceRegistrar registrar) {
        registrar.registerReferenceProvider(PlatformPatterns.psiElement(XmlAttributeValue.class), new PsiReferenceProvider() {
            @Override
            public PsiReference @NotNull [] getReferencesByElement(@NotNull PsiElement element, @NotNull ProcessingContext context) {
                if (DumbService.isDumb(element.getProject())) return PsiReference.EMPTY_ARRAY;
                if (!(element instanceof XmlAttributeValue)) return PsiReference.EMPTY_ARRAY;
                XmlAttributeValue value = (XmlAttributeValue) element;
                if (value.getContainingFile().getFileType() != XmlFileType.INSTANCE
                        || !value.getManager().isInProject(value)) return PsiReference.EMPTY_ARRAY;
                if (!(value.getParent() instanceof XmlAttribute)) return PsiReference.EMPTY_ARRAY;
                XmlAttribute attribute = (XmlAttribute) value.getParent();
                if (!ResultMapModel.isResultPropertyAttribute(attribute)) return PsiReference.EMPTY_ARRAY;

                TextRange valueRange = ElementManipulators.getValueTextRange(value);
                if (valueRange.isEmpty()) return PsiReference.EMPTY_ARRAY;
                TextRange trimmed = XmlIdReferences.trimmedRange(valueRange, valueRange.substring(value.getText()));
                if (trimmed == null) return PsiReference.EMPTY_ARRAY;
                String path = trimmed.substring(value.getText());
                if (!path.matches(ParameterModel.PATH)) return PsiReference.EMPTY_ARRAY;

                PsiType ownerType = ResultMapModel.ownerTypeForPropertyTag(attribute.getParent());
                if (ownerType == null) return PsiReference.EMPTY_ARRAY;

                List<ResultMapModel.Segment> segments = ResultMapModel.resolveSegments(ownerType, path);
                List<PsiReference> refs = new ArrayList<>();
                for (ResultMapModel.Segment segment : segments) {
                    if (segment.resolved == null || segment.resolved.target == null) break;
                    refs.add(new PropertyReference(value,
                            TextRange.from(trimmed.getStartOffset() + segment.offset, segment.length),
                            segment.resolved.target));
                }
                return refs.toArray(PsiReference.EMPTY_ARRAY);
            }
        });
    }
}
