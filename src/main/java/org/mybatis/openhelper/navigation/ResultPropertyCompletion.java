package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.completion.*;
import com.intellij.codeInsight.lookup.LookupElementBuilder;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiType;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import org.jetbrains.annotations.NotNull;

import java.util.Map;

public final class ResultPropertyCompletion extends CompletionContributor {
    @Override
    public void fillCompletionVariants(@NotNull CompletionParameters parameters, @NotNull CompletionResultSet result) {
        if (parameters.getCompletionType() != CompletionType.BASIC) return;
        Project project = parameters.getOriginalFile().getProject();
        if (DumbService.isDumb(project)) return;

        XmlAttributeValue attrValue = PsiTreeUtil.getParentOfType(parameters.getPosition(), XmlAttributeValue.class, false);
        if (attrValue == null || !(attrValue.getParent() instanceof XmlAttribute)) return;
        XmlAttribute attribute = (XmlAttribute) attrValue.getParent();
        if (!ResultMapModel.isResultPropertyAttribute(attribute)) return;

        String typed = XmlIdCompletion.typedPrefix(attrValue, parameters.getOffset());
        if (typed == null) return;
        String clean = typed.stripLeading();

        PsiType ownerType = ResultMapModel.ownerTypeForPropertyTag(attribute.getParent());
        if (ownerType == null) return;

        String prefix = clean;
        PsiType targetType = ownerType;
        int lastDot = clean.lastIndexOf('.');
        if (lastDot >= 0) {
            String parentPath = clean.substring(0, lastDot);
            prefix = clean.substring(lastDot + 1);
            targetType = ResultMapModel.resolvePathType(ownerType, parentPath);
            if (targetType == null) return;
        }

        Map<String, ResultMapModel.PropertyInfo> props = ResultMapModel.propertiesOf(targetType, false);
        CompletionResultSet filtered = result.withPrefixMatcher(prefix);
        for (ResultMapModel.PropertyInfo prop : props.values()) {
            LookupElementBuilder builder = LookupElementBuilder.create(prop.target, prop.name);
            if (prop.type != null) {
                builder = builder.withTypeText(prop.type.getPresentableText(), true);
            }
            filtered.addElement(builder);
        }
    }
}
