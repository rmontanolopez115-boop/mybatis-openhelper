package org.mybatis.openhelper.navigation;

import com.intellij.openapi.project.DumbService;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.search.SearchScope;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.refactoring.rename.RenameJavaMethodProcessor;
import com.intellij.refactoring.rename.UnresolvableCollisionUsageInfo;
import com.intellij.usageView.UsageInfo;
import org.jetbrains.annotations.NotNull;

import java.util.List;
import java.util.Map;

public final class MapperRenameProcessor extends RenameJavaMethodProcessor {
    @Override
    public boolean canProcessElement(@NotNull PsiElement element) {
        return element instanceof PsiMethod && !DumbService.isDumb(element.getProject())
                && !MapperIndex.targets((PsiMethod) element).isEmpty();
    }

    @Override
    public void prepareRenaming(@NotNull PsiElement element, @NotNull String newName,
                                @NotNull Map<PsiElement, String> allRenames, @NotNull SearchScope scope) {
        // IDEA calls every matching processor here. Its Java processor already adds overrides.
    }

    @Override
    public void findCollisions(@NotNull PsiElement element, @NotNull String newName,
                               @NotNull Map<? extends PsiElement, String> allRenames, @NotNull List<UsageInfo> result) {
        super.findCollisions(element, newName, allRenames, result);
        PsiMethod method = (PsiMethod) element;
        if (newName.equals(method.getName())) return;
        for (XmlAttributeValue id : MapperIndex.targets(method)) {
            PsiClass mapper = MapperStatements.owner(id);
            if (mapper == null || MapperStatements.visibleMethods(mapper, method.getName()).size() != 1) continue;
            String namespace = mapper.getQualifiedName();
            if (MapperIndex.contains(method.getProject(), namespace, newName)
                    || !MapperStatements.visibleMethods(mapper, newName).isEmpty()) {
                result.add(new UnresolvableCollisionUsageInfo(id, method) {
                    @Override
                    public String getDescription() {
                        return "Mapper " + namespace + " already has a statement or method named " + newName;
                    }
                });
            }
        }
    }
}
