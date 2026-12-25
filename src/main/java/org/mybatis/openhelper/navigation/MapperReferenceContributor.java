package org.mybatis.openhelper.navigation;

import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.util.TextRange;
import com.intellij.patterns.PlatformPatterns;
import com.intellij.psi.*;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.util.IncorrectOperationException;
import com.intellij.util.ProcessingContext;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

public final class MapperReferenceContributor extends PsiReferenceContributor {
    static final class MapperStatementReference extends PsiReferenceBase<XmlAttributeValue> {
        MapperStatementReference(@NotNull XmlAttributeValue element) {
            super(element, true);
        }

        @Override
        public @NotNull TextRange getRangeInElement() {
            if (!myElement.isValid()) {
                return TextRange.EMPTY_RANGE;
            }
            return ElementManipulators.getValueTextRange(myElement);
        }

        @Override
        public @Nullable PsiMethod resolve() {
            if (!myElement.isValid() || DumbService.isDumb(myElement.getProject())) {
                return null;
            }
            return MapperStatements.uniqueMethod(myElement);
        }

        @Override
        public boolean isReferenceTo(@NotNull PsiElement element) {
            if (!(element instanceof PsiMethod)) {
                return false;
            }
            PsiMethod resolved = resolve();
            // Equivalent signatures can belong to independent modules with the same FQN.
            return resolved != null && resolved.equals(element);
        }

        @Override
        public PsiElement handleElementRename(@NotNull String newElementName) throws IncorrectOperationException {
            TextRange range = getRangeInElement();
            if (range.isEmpty()) {
                return myElement;
            }
            PsiElement updated = ElementManipulators.handleContentChange(myElement, range, newElementName);
            if (updated instanceof XmlAttributeValue) {
                setRangeInElement(ElementManipulators.getValueTextRange((XmlAttributeValue) updated));
            }
            return updated;
        }
    }

    @Override
    public void registerReferenceProviders(@NotNull PsiReferenceRegistrar registrar) {
        registrar.registerReferenceProvider(PlatformPatterns.psiElement(XmlAttributeValue.class), new PsiReferenceProvider() {
            @Override
            public PsiReference @NotNull [] getReferencesByElement(@NotNull PsiElement element, @NotNull ProcessingContext context) {
                if (DumbService.isDumb(element.getProject())) return PsiReference.EMPTY_ARRAY;
                if (!(element instanceof XmlAttributeValue)) return PsiReference.EMPTY_ARRAY;
                XmlAttributeValue value = (XmlAttributeValue) element;
                if (!MapperStatements.isStatementId(value)) return PsiReference.EMPTY_ARRAY;
                // Keep ambiguous/overloaded statement IDs unreferenced so ambiguity protection never relaxes.
                if (MapperStatements.methods(value).size() > 1) return PsiReference.EMPTY_ARRAY;
                return new PsiReference[]{new MapperStatementReference(value)};
            }
        });
    }
}
