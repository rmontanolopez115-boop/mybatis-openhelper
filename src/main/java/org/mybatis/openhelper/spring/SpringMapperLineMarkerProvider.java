package org.mybatis.openhelper.spring;

import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo;
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerProvider;
import com.intellij.codeInsight.navigation.NavigationGutterIconBuilder;
import com.intellij.openapi.project.DumbService;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiIdentifier;
import com.intellij.psi.PsiVariable;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import org.mybatis.openhelper.settings.MyBatisSettingsState;

import java.util.*;

/**
 * Gutter navigation from Spring-injected MyBatis mapper fields and constructor/setter parameters
 * directly to the Mapper interface and its mapped XML files (with registration source tooltip).
 */
public final class SpringMapperLineMarkerProvider extends RelatedItemLineMarkerProvider {
    @Override
    protected void collectNavigationMarkers(@NotNull PsiElement element,
                                            @NotNull Collection<? super RelatedItemLineMarkerInfo<?>> result) {
        if (DumbService.isDumb(element.getProject())) return;
        MyBatisSettingsState settings = MyBatisSettingsState.getInstance();
        if (!settings.gutterIconsEnabled) return;

        if (!(element instanceof PsiIdentifier) || !(element.getParent() instanceof PsiVariable)) {
            return;
        }
        PsiVariable variable = (PsiVariable) element.getParent();
        if (variable.getNameIdentifier() != element) return;
        if (!SpringMapperModel.isSpringInjectionSite(variable)) return;

        PsiClass mapperClass = SpringMapperModel.resolveInjectedMapperType(variable);
        if (mapperClass == null) return;

        List<SpringMapperModel.MapperRegistration> regs = SpringMapperModel.findRegistrations(mapperClass, variable);
        if (regs.isEmpty()) return;

        List<PsiElement> targets = new ArrayList<>();
        targets.add(mapperClass.getNameIdentifier() != null ? mapperClass.getNameIdentifier() : mapperClass);
        String qn = mapperClass.getQualifiedName();
        if (qn != null) {
            for (XmlTag root : MapperXmlSupport.mapperRoots(mapperClass.getProject(), qn)) {
                if (root.isValid()) targets.add(root);
            }
        }
        for (SpringMapperModel.MapperRegistration reg : regs) {
            if (reg.navigationTarget != null && reg.navigationTarget.isValid()
                    && !targets.contains(reg.navigationTarget)) {
                targets.add(reg.navigationTarget);
            }
        }

        String regLabel = regs.get(0).description;
        String tooltip = "MyBatis Spring Mapper bean '" + mapperClass.getName()
                + "' (registered via " + regLabel + ")";

        result.add(NavigationGutterIconBuilder.create(settings.resolveJavaIcon())
                .setTargets(targets)
                .setTooltipText(tooltip)
                .createLineMarkerInfo(element));
    }
}
