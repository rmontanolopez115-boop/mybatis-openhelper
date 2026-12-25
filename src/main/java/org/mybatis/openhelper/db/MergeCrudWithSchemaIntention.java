package org.mybatis.openhelper.db;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import com.intellij.util.IncorrectOperationException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.codegen.CodegenSupport;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;
import org.mybatis.openhelper.navigation.MapperXmlSupport;

/**
 * Registered intention on a Java entity class, MyBatis mapper interface, or mapper XML file
 * to incrementally merge CRUD artifacts with the resolved offline schema via diff preview.
 */
public final class MergeCrudWithSchemaIntention extends PsiElementBaseIntentionAction implements IntentionAction {
    public static final String TEXT = "Incremental merge MyBatis CRUD with offline schema";

    public MergeCrudWithSchemaIntention() {
        setText(TEXT);
    }

    @Override
    public @NotNull String getFamilyName() {
        return "MyBatis OpenHelper";
    }

    @Override
    public boolean startInWriteAction() {
        return false;
    }

    @Override
    public @org.jetbrains.annotations.Nullable PsiElement getElementToMakeWritable(@NotNull PsiFile currentFile) {
        return currentFile;
    }

    @Nullable
    static GenerationPlan buildPlanForElement(@NotNull PsiElement element) {
        PsiFile file = element.getContainingFile();
        if (file instanceof XmlFile) {
            XmlTag root = ((XmlFile) file).getRootTag();
            if (IncrementalCrudMerger.isMyBatisMapperTag(root)) {
                return CrudCodeGenerator.planMergeForExistingXml((XmlFile) file);
            }
            return null;
        }
        PsiClass cls = PsiTreeUtil.getParentOfType(element, PsiClass.class, false);
        if (cls == null) return null;
        if (cls.isInterface()) {
            return MapperXmlSupport.isMappableInterface(cls)
                    ? CrudCodeGenerator.planMergeForExistingMapper(cls)
                    : null;
        }
        return CodegenSupport.isProjectEntityClass(cls)
                ? CrudCodeGenerator.planMergeForExistingEntity(cls)
                : null;
    }

    static boolean canMergeForElement(@NotNull PsiElement element) {
        Project project = element.getProject();
        PsiFile file = element.getContainingFile();
        if (file instanceof XmlFile) {
            XmlTag root = ((XmlFile) file).getRootTag();
            if (!IncrementalCrudMerger.isMyBatisMapperTag(root)) return false;
            String ns = root.getAttributeValue("namespace");
            if (ns == null || ns.isBlank()) return false;
            DatabaseMetadataModel.CatalogResolution res =
                    DataSourceRegistry.getInstance(project).resolveForNamespace(ns.trim());
            return !res.ambiguous && res.catalog != null && !res.catalog.isEmpty();
        }
        PsiClass cls = PsiTreeUtil.getParentOfType(element, PsiClass.class, false);
        if (cls == null) return false;
        if (cls.isInterface()) {
            if (!MapperXmlSupport.isMappableInterface(cls)) return false;
            DatabaseMetadataModel.CatalogResolution res =
                    DataSourceRegistry.getInstance(project).resolveForNamespace(cls.getQualifiedName());
            return !res.ambiguous && res.catalog != null && !res.catalog.isEmpty();
        }
        if (!CodegenSupport.isProjectEntityClass(cls)) return false;
        DatabaseMetadataModel.CatalogResolution res =
                DataSourceRegistry.getInstance(project).resolveForNamespace(cls.getQualifiedName());
        if (res.ambiguous || res.catalog == null || res.catalog.isEmpty()) return false;
        DatabaseMetadataModel.TableMetadata table = CrudCodeGenerator.resolveTableForEntity(cls, res.catalog);
        return table != null && !table.duplicateDefinition;
    }

    @Override
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (DumbService.isDumb(project)) return false;
        return canMergeForElement(element);
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element)
            throws IncorrectOperationException {
        if (DumbService.isDumb(project)) return;
        GenerationPlan plan = buildPlanForElement(element);
        if (plan != null) {
            SafeChangeApplier.previewAndApply(project, plan);
        }
    }
}
