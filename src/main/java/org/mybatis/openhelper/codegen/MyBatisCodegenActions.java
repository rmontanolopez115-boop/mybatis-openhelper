package org.mybatis.openhelper.codegen;

import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import org.mybatis.openhelper.navigation.PaginationGenerator;

/**
 * Registered IDE editor / Generate-menu actions exposing Phase 5 generators with mandatory safe diff preview.
 */
public final class MyBatisCodegenActions {
    private MyBatisCodegenActions() {}

    @Nullable
    private static PsiElement elementAtCaret(@NotNull AnActionEvent e) {
        PsiFile file = e.getData(CommonDataKeys.PSI_FILE);
        Editor editor = e.getData(CommonDataKeys.EDITOR);
        if (file == null) return null;
        if (editor == null) return file;
        int offset = editor.getCaretModel().getOffset();
        PsiElement el = file.findElementAt(offset);
        if (el == null && offset > 0) el = file.findElementAt(offset - 1);
        return el;
    }

    public static final class DeriveMethodQueryAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            PsiElement el = elementAtCaret(e);
            PsiMethod method = PsiTreeUtil.getParentOfType(el, PsiMethod.class, false);
            PsiClass cls = PsiTreeUtil.getParentOfType(el, PsiClass.class, false);
            boolean visible = (method != null && MethodNameQueryDeriver.canDerive(method))
                    || (cls != null && MapperXmlSupport.isMappableInterface(cls)
                    && MapperXmlSupport.uniqueMapperRoot(cls) != null);
            e.getPresentation().setEnabledAndVisible(visible);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) return;
            PsiElement el = elementAtCaret(e);
            PsiMethod method = PsiTreeUtil.getParentOfType(el, PsiMethod.class, false);
            if (method != null && MethodNameQueryDeriver.canDerive(method)) {
                SafeChangeApplier.previewAndApply(project, MethodNameQueryDeriver.planForExistingMethod(method));
                return;
            }
            PsiClass cls = PsiTreeUtil.getParentOfType(el, PsiClass.class, false);
            if (cls != null && !ApplicationManager.getApplication().isHeadlessEnvironment()) {
                String name = Messages.showInputDialog(project,
                        "Enter MyBatis query method name (e.g. findByStatusAndAgeGreaterThanOrderByIdDesc):",
                        "Derive MyBatis Query from Method Name", null);
                if (name != null && !name.isBlank()) {
                    SafeChangeApplier.previewAndApply(project,
                            MethodNameQueryDeriver.planForNewMethodName(cls, name.trim()));
                }
            }
        }
    }

    public static final class ReverseGenerateFromSqlAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            PsiFile file = e.getData(CommonDataKeys.PSI_FILE);
            Editor editor = e.getData(CommonDataKeys.EDITOR);
            if (project == null || file == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            // Available on .sql files OR on a mapper XML <select> tag
            PsiElement el = elementAtCaret(e);
            XmlTag select = el != null ? GenerateResultMapAndModelFromSelectIntention.enclosingSelect(el) : null;
            if (select != null && SqlReverseGenerator.canPlanFromSelect(select)) {
                e.getPresentation().setEnabledAndVisible(true);
                return;
            }
            if (GenerateFromSqlIntention.isSqlFile(file)) {
                String sql = SqlReverseGenerator.extractSqlAtCaretOrSelection(file, editor);
                PsiClass mapper = sql != null ? SqlReverseGenerator.findUniqueTargetMapper(project, sql) : null;
                boolean ok = mapper != null && SqlReverseGenerator.canPlanFromSql(project, sql, mapper);
                e.getPresentation().setEnabledAndVisible(ok);
                return;
            }
            e.getPresentation().setEnabledAndVisible(false);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            PsiFile file = e.getData(CommonDataKeys.PSI_FILE);
            Editor editor = e.getData(CommonDataKeys.EDITOR);
            if (project == null || file == null || DumbService.isDumb(project)) return;

            PsiElement el = elementAtCaret(e);
            XmlTag select = el != null ? GenerateResultMapAndModelFromSelectIntention.enclosingSelect(el) : null;
            if (select != null) {
                SafeChangeApplier.previewAndApply(project,
                        SqlReverseGenerator.planResultMapAndModelFromSelect(select, null));
                return;
            }
            if (GenerateFromSqlIntention.isSqlFile(file)) {
                String sql = SqlReverseGenerator.extractSqlAtCaretOrSelection(file, editor);
                if (sql == null) return;
                PsiClass mapper = SqlReverseGenerator.findUniqueTargetMapper(project, sql);
                if (mapper == null) return;
                SafeChangeApplier.previewAndApply(project,
                        SqlReverseGenerator.planFromSql(project, sql, mapper, null, null));
            }
        }
    }

    public static final class GenerateDdlAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            PsiElement el = elementAtCaret(e);
            PsiClass cls = PsiTreeUtil.getParentOfType(el, PsiClass.class, false);
            e.getPresentation().setEnabledAndVisible(ClassToDdlGenerator.canCreateDdlFile(cls));
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) return;
            PsiElement el = elementAtCaret(e);
            PsiClass cls = PsiTreeUtil.getParentOfType(el, PsiClass.class, false);
            if (cls == null) return;
            SafeChangeApplier.previewAndApply(project, ClassToDdlGenerator.planCreateDdlFile(cls, null));
        }
    }

    public static final class GenerateJoinAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            PsiElement el = elementAtCaret(e);
            PsiClass cls = PsiTreeUtil.getParentOfType(el, PsiClass.class, false);
            boolean ok = cls != null && cls.isInterface()
                    && JoinQueryGenerator.canPlanJoin(cls, JoinQueryGenerator.JoinMode.FLAT);
            e.getPresentation().setEnabledAndVisible(ok);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) return;
            PsiElement el = elementAtCaret(e);
            PsiClass cls = PsiTreeUtil.getParentOfType(el, PsiClass.class, false);
            if (cls == null) return;
            SafeChangeApplier.previewAndApply(project,
                    JoinQueryGenerator.planJoinQuery(cls, JoinQueryGenerator.JoinMode.FLAT, null, null));
        }
    }

    public static final class GenerateJoinJsonAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            PsiElement el = elementAtCaret(e);
            PsiClass cls = PsiTreeUtil.getParentOfType(el, PsiClass.class, false);
            boolean ok = cls != null && cls.isInterface()
                    && JoinQueryGenerator.canPlanJoin(cls, JoinQueryGenerator.JoinMode.JSON_AGGREGATION);
            e.getPresentation().setEnabledAndVisible(ok);
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) return;
            PsiElement el = elementAtCaret(e);
            PsiClass cls = PsiTreeUtil.getParentOfType(el, PsiClass.class, false);
            if (cls == null) return;
            SafeChangeApplier.previewAndApply(project,
                    JoinQueryGenerator.planJoinQuery(cls, JoinQueryGenerator.JoinMode.JSON_AGGREGATION, null, null));
        }
    }

    public static final class GeneratePaginationPreviewAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            PsiElement el = elementAtCaret(e);
            PsiMethod method = PsiTreeUtil.getParentOfType(el, PsiMethod.class, false);
            if (method != null && PaginationGenerator.canPaginateMethod(method)) {
                e.getPresentation().setEnabledAndVisible(true);
                return;
            }
            XmlTag select = el != null ? GenerateResultMapAndModelFromSelectIntention.enclosingSelect(el) : null;
            e.getPresentation().setEnabledAndVisible(
                    select != null && PaginationGenerator.canPaginateXmlTag(select));
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) return;
            PsiElement el = elementAtCaret(e);
            PsiMethod method = PsiTreeUtil.getParentOfType(el, PsiMethod.class, false);
            if (method != null) {
                SafeChangeApplier.previewAndApply(project, PaginationGenerator.planFromMethod(method));
                return;
            }
            XmlTag select = el != null ? GenerateResultMapAndModelFromSelectIntention.enclosingSelect(el) : null;
            if (select != null) {
                SafeChangeApplier.previewAndApply(project, PaginationGenerator.planFromXmlTag(select));
            }
        }
    }

    public static final class GeneratePageHelperPaginationAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            PsiElement el = elementAtCaret(e);
            PsiMethod method = PsiTreeUtil.getParentOfType(el, PsiMethod.class, false);
            if (method != null && PaginationGenerator.canPaginateMethod(method, PaginationGenerator.PaginationMode.PAGE_HELPER)) {
                e.getPresentation().setEnabledAndVisible(true);
                return;
            }
            XmlTag select = el != null ? GenerateResultMapAndModelFromSelectIntention.enclosingSelect(el) : null;
            e.getPresentation().setEnabledAndVisible(
                    select != null && PaginationGenerator.canPaginateXmlTag(select, PaginationGenerator.PaginationMode.PAGE_HELPER));
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) return;
            PsiElement el = elementAtCaret(e);
            PsiMethod method = PsiTreeUtil.getParentOfType(el, PsiMethod.class, false);
            if (method != null) {
                SafeChangeApplier.previewAndApply(project,
                        PaginationGenerator.planFromMethod(method, PaginationGenerator.PaginationMode.PAGE_HELPER));
                return;
            }
            XmlTag select = el != null ? GenerateResultMapAndModelFromSelectIntention.enclosingSelect(el) : null;
            if (select != null) {
                SafeChangeApplier.previewAndApply(project,
                        PaginationGenerator.planFromXmlTag(select, PaginationGenerator.PaginationMode.PAGE_HELPER));
            }
        }
    }

    public static final class GenerateMyBatisPlusPaginationAction extends AnAction {
        @Override
        public void update(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) {
                e.getPresentation().setEnabledAndVisible(false);
                return;
            }
            PsiElement el = elementAtCaret(e);
            PsiMethod method = PsiTreeUtil.getParentOfType(el, PsiMethod.class, false);
            if (method != null && PaginationGenerator.canPaginateMethod(method, PaginationGenerator.PaginationMode.MYBATIS_PLUS_PAGE)) {
                e.getPresentation().setEnabledAndVisible(true);
                return;
            }
            XmlTag select = el != null ? GenerateResultMapAndModelFromSelectIntention.enclosingSelect(el) : null;
            e.getPresentation().setEnabledAndVisible(
                    select != null && PaginationGenerator.canPaginateXmlTag(select, PaginationGenerator.PaginationMode.MYBATIS_PLUS_PAGE));
        }

        @Override
        public void actionPerformed(@NotNull AnActionEvent e) {
            Project project = e.getProject();
            if (project == null || DumbService.isDumb(project)) return;
            PsiElement el = elementAtCaret(e);
            PsiMethod method = PsiTreeUtil.getParentOfType(el, PsiMethod.class, false);
            if (method != null) {
                SafeChangeApplier.previewAndApply(project,
                        PaginationGenerator.planFromMethod(method, PaginationGenerator.PaginationMode.MYBATIS_PLUS_PAGE));
                return;
            }
            XmlTag select = el != null ? GenerateResultMapAndModelFromSelectIntention.enclosingSelect(el) : null;
            if (select != null) {
                SafeChangeApplier.previewAndApply(project,
                        PaginationGenerator.planFromXmlTag(select, PaginationGenerator.PaginationMode.MYBATIS_PLUS_PAGE));
            }
        }
    }
}
