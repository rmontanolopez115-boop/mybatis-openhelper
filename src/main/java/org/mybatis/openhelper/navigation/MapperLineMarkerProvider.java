package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo;
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider;
import com.intellij.codeInsight.navigation.NavigationGutterIconBuilder;
import com.intellij.openapi.project.DumbService;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiIdentifier;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlToken;
import com.intellij.psi.xml.XmlTokenType;
import org.jetbrains.annotations.NotNull;
import org.mybatis.openhelper.settings.MyBatisSettingsState;

import javax.swing.*;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

public final class MapperLineMarkerProvider extends RelatedItemLineMarkerProvider {
    @Override
    protected void collectNavigationMarkers(@NotNull PsiElement element, @NotNull Collection<? super RelatedItemLineMarkerInfo<?>> result) {
        if (DumbService.isDumb(element.getProject())) return;
        MyBatisSettingsState settings = MyBatisSettingsState.getInstance();
        if (!settings.gutterIconsEnabled) return;

        List<? extends PsiElement> targets = javaTargets(element);
        Icon icon;
        String tooltip;
        if (!targets.isEmpty()) {
            icon = settings.resolveJavaIcon();
            tooltip = "Navigate to MyBatis XML statement";
        } else {
            targets = xmlTargets(element);
            if (targets.isEmpty()) return;
            icon = settings.resolveXmlIcon();
            tooltip = "Navigate to MyBatis Mapper method";
        }
        result.add(NavigationGutterIconBuilder.create(icon)
                .setTargets(targets)
                .setTooltipText(tooltip)
                .createLineMarkerInfo(element));
    }

    private static List<XmlAttributeValue> javaTargets(PsiElement element) {
        if (!(element instanceof PsiIdentifier) || !(element.getParent() instanceof PsiMethod))
            return Collections.emptyList();
        PsiMethod method = (PsiMethod) element.getParent();
        return method.getNameIdentifier() == element ? MapperIndex.targets(method) : Collections.emptyList();
    }

    private static List<PsiElement> xmlTargets(PsiElement element) {
        if (!(element instanceof XmlToken) || ((XmlToken) element).getTokenType() != XmlTokenType.XML_ATTRIBUTE_VALUE_TOKEN)
            return Collections.emptyList();
        if (!(element.getParent() instanceof XmlAttributeValue)) return Collections.emptyList();
        List<PsiElement> targets = new ArrayList<>();
        for (PsiMethod method : MapperStatements.methods((XmlAttributeValue) element.getParent())) {
            if (method.getNameIdentifier() != null) targets.add(method.getNameIdentifier());
        }
        return targets;
    }
}
