package org.mybatis.openhelper.navigation;

import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.*;
import com.intellij.psi.search.SearchScope;
import com.intellij.psi.util.PropertyUtilBase;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import com.intellij.refactoring.rename.RenameJavaMethodProcessor;
import com.intellij.refactoring.rename.RenameJavaVariableProcessor;
import com.intellij.refactoring.rename.UnresolvableCollisionUsageInfo;
import com.intellij.usageView.UsageInfo;
import org.jetbrains.annotations.NotNull;

import java.util.*;

/**
 * Safe refactoring support for Java fields, setters, and getters bound to MyBatis
 * {@code <resultMap>} {@code property} attributes (including {@code private} fields).
 */
public final class ResultPropertyRenameProcessor {
    private ResultPropertyRenameProcessor() {}

    public static final class FieldProcessor extends RenameJavaVariableProcessor {
        @Override
        public boolean canProcessElement(@NotNull PsiElement element) {
            if (!(element instanceof PsiField) || DumbService.isDumb(element.getProject())) return false;
            PsiField field = (PsiField) element;
            return field.getManager().isInProject(field)
                    && !field.hasModifierProperty(PsiModifier.STATIC)
                    && !ResultPropertyReferences.findXmlReferences(field).isEmpty();
        }

        @Override
        public @NotNull Collection<PsiReference> findReferences(@NotNull PsiElement element,
                                                                @NotNull SearchScope searchScope,
                                                                boolean searchInCommentsAndStrings) {
            Collection<PsiReference> base = super.findReferences(element, searchScope, searchInCommentsAndStrings);
            return mergeXmlReferences(base, ResultPropertyReferences.findXmlReferences(element));
        }

        @Override
        public void findCollisions(@NotNull PsiElement element, @NotNull String newName,
                                   @NotNull Map<? extends PsiElement, String> allRenames,
                                   @NotNull List<UsageInfo> result) {
            super.findCollisions(element, newName, allRenames, result);
            if (!(element instanceof PsiField)) return;
            PsiField field = (PsiField) element;
            if (newName.equals(field.getName())) return;
            checkXmlPropertyCollisions(field, newName, result);
        }
    }

    public static final class MethodProcessor extends RenameJavaMethodProcessor {
        @Override
        public boolean canProcessElement(@NotNull PsiElement element) {
            if (!(element instanceof PsiMethod) || DumbService.isDumb(element.getProject())) return false;
            PsiMethod method = (PsiMethod) element;
            return method.getManager().isInProject(method)
                    && !method.hasModifierProperty(PsiModifier.STATIC)
                    && MapperIndex.targets(method).isEmpty()
                    && !ResultPropertyReferences.findXmlReferences(method).isEmpty();
        }

        @Override
        public @NotNull Collection<PsiReference> findReferences(@NotNull PsiElement element,
                                                                @NotNull SearchScope searchScope,
                                                                boolean searchInCommentsAndStrings) {
            Collection<PsiReference> base = super.findReferences(element, searchScope, searchInCommentsAndStrings);
            return mergeXmlReferences(base, ResultPropertyReferences.findXmlReferences(element));
        }

        @Override
        public void findCollisions(@NotNull PsiElement element, @NotNull String newName,
                                   @NotNull Map<? extends PsiElement, String> allRenames,
                                   @NotNull List<UsageInfo> result) {
            super.findCollisions(element, newName, allRenames, result);
            if (!(element instanceof PsiMethod)) return;
            PsiMethod method = (PsiMethod) element;
            if (newName.equals(method.getName())) return;

            boolean isSetter = PropertyUtilBase.isSimplePropertySetter(method);
            boolean isGetter = PropertyUtilBase.isSimplePropertyGetter(method);
            String newProp = PropertyUtilBase.getPropertyName(newName);
            boolean validAccessor = (isSetter && newName.startsWith("set") && newProp != null && !newProp.isBlank())
                    || (isGetter && (newName.startsWith("get") || newName.startsWith("is")) && newProp != null && !newProp.isBlank());
            if (!validAccessor) {
                for (ResultPropertyReferences.PropertyReference ref : ResultPropertyReferences.findXmlReferences(method)) {
                    result.add(new UnresolvableCollisionUsageInfo(ref.getElement(), method) {
                        @Override
                        public String getDescription() {
                            return "Renaming '" + method.getName() + "' to '" + newName
                                    + "' breaks MyBatis resultMap property binding";
                        }
                    });
                }
                return;
            }
            checkXmlPropertyCollisions(method, newProp, result);
        }
    }

    private static Collection<PsiReference> mergeXmlReferences(Collection<PsiReference> base,
                                                               List<ResultPropertyReferences.PropertyReference> xmlRefs) {
        if (xmlRefs.isEmpty()) return base;
        List<PsiReference> merged = new ArrayList<>(base.size() + xmlRefs.size());
        Set<String> seen = new HashSet<>();
        for (PsiReference ref : base) {
            merged.add(ref);
            seen.add(refKey(ref));
        }
        for (ResultPropertyReferences.PropertyReference ref : xmlRefs) {
            if (seen.add(refKey(ref))) {
                merged.add(ref);
            }
        }
        return merged;
    }

    private static String refKey(PsiReference ref) {
        PsiElement el = ref.getElement();
        TextRange r = ref.getRangeInElement();
        return System.identityHashCode(el) + ":" + r.getStartOffset() + ":" + r.getEndOffset();
    }

    private static void checkXmlPropertyCollisions(PsiElement target, String newPropName, List<UsageInfo> result) {
        for (ResultPropertyReferences.PropertyReference ref : ResultPropertyReferences.findXmlReferences(target)) {
            XmlAttributeValue val = ref.getElement();
            if (!val.isWritable()) {
                result.add(new UnresolvableCollisionUsageInfo(val, target) {
                    @Override
                    public String getDescription() {
                        return "Referenced MyBatis resultMap file is not writable";
                    }
                });
                continue;
            }
            if (!(val.getParent() instanceof XmlAttribute)) continue;
            XmlAttribute attr = (XmlAttribute) val.getParent();
            XmlTag itemTag = attr.getParent();
            if (itemTag == null) continue;
            XmlTag container = itemTag.getParentTag();
            if (container == null) continue;

            TextRange valueRange = ElementManipulators.getValueTextRange(val);
            TextRange segRange = ref.getRangeInElement();
            String rawText = val.getText();
            String updatedInner = rawText.substring(valueRange.getStartOffset(), segRange.getStartOffset())
                    + newPropName
                    + rawText.substring(segRange.getEndOffset(), valueRange.getEndOffset());
            String updatedPath = updatedInner.trim();

            // Check duplicate sibling property mapping in the same container (or extends chain for resultMap)
            if (hasOtherMapping(container, itemTag, updatedPath)) {
                result.add(new UnresolvableCollisionUsageInfo(val, target) {
                    @Override
                    public String getDescription() {
                        return "MyBatis resultMap already maps property '" + updatedPath + "'";
                    }
                });
                continue;
            }

            // Check bean-level collision on the segment owner type (e.g., renaming field onto an existing setter)
            PsiType ownerType = ResultMapModel.ownerTypeForPropertyTag(itemTag);
            if (ownerType != null) {
                String prefix = rawText.substring(valueRange.getStartOffset(), segRange.getStartOffset()).trim();
                PsiType segOwner = ownerType;
                if (prefix.endsWith(".")) {
                    segOwner = ResultMapModel.resolvePathType(ownerType, prefix.substring(0, prefix.length() - 1));
                }
                if (segOwner != null) {
                    ResultMapModel.PropertyInfo existing = ResultMapModel.propertiesOf(segOwner, false).get(newPropName);
                    if (existing != null && existing.target != null
                            && !target.getManager().areElementsEquivalent(existing.target, target)) {
                        String ownerText = segOwner.getPresentableText();
                        result.add(new UnresolvableCollisionUsageInfo(val, target) {
                            @Override
                            public String getDescription() {
                                return "Target property '" + newPropName + "' already exists on " + ownerText;
                            }
                        });
                    }
                }
            }
        }
    }

    private static boolean hasOtherMapping(XmlTag container, XmlTag excludeTag, String propertyPath) {
        for (XmlTag sub : container.getSubTags()) {
            if (sub == excludeTag || !MapperStatements.isMapperTag(sub)) continue;
            XmlAttribute p = sub.getAttribute("property");
            if (p != null && ResultMapModel.isResultPropertyAttribute(p) && p.getValue() != null
                    && propertyPath.equals(p.getValue().trim())) {
                return true;
            }
        }
        if ("resultMap".equals(container.getName())) {
            Set<XmlTag> visited = new HashSet<>();
            visited.add(container);
            String ext = container.getAttributeValue("extends");
            while (ext != null && !ext.isBlank()) {
                XmlTag parent = XmlIdReferences.resolveUniqueResultMapTag(container, ext);
                if (parent == null || !visited.add(parent)) break;
                for (XmlTag sub : parent.getSubTags()) {
                    XmlAttribute p = sub.getAttribute("property");
                    if (p != null && ResultMapModel.isResultPropertyAttribute(p) && p.getValue() != null
                            && propertyPath.equals(p.getValue().trim())) {
                        return true;
                    }
                }
                ext = parent.getAttributeValue("extends");
                container = parent;
            }
        }
        return false;
    }
}
