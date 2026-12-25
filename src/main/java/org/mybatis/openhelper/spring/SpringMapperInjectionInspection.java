package org.mybatis.openhelper.spring;

import com.intellij.codeInspection.*;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.codeStyle.JavaCodeStyleManager;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.PsiTreeUtil;
import org.jetbrains.annotations.NotNull;

/**
 * Community-Edition-compatible inspection checking Spring / Spring Boot MyBatis mapper injection:
 * <ul>
 *   <li>Flags {@code @Autowired}/{@code @Resource}/{@code @Inject}/constructor-injected MyBatis mappers
 *       that are neither annotated with {@code @Mapper} nor covered by {@code @MapperScan} /
 *       {@code MapperScannerConfigurer} / {@code MapperFactoryBean}, offering an {@code Add @Mapper} quick fix.</li>
 *   <li>Flags non-existent literal base packages declared in {@code @MapperScan}.</li>
 * </ul>
 * Fails closed when dynamic {@code ${...}} scan placeholders exist or when injection is marked optional.
 */
public final class SpringMapperInjectionInspection extends AbstractBaseJavaLocalInspectionTool {
    public static final String SHORT_NAME = "MyBatisSpringMapperInjection";

    @Override
    public @NotNull String getShortName() {
        return SHORT_NAME;
    }

    @Override
    public @NotNull PsiElementVisitor buildVisitor(@NotNull ProblemsHolder holder, boolean isOnTheFly) {
        Project project = holder.getProject();
        if (DumbService.isDumb(project)) return PsiElementVisitor.EMPTY_VISITOR;

        return new JavaElementVisitor() {
            @Override
            public void visitField(PsiField field) {
                checkInjectionVariable(field, holder);
            }

            @Override
            public void visitParameter(PsiParameter parameter) {
                checkInjectionVariable(parameter, holder);
            }

            @Override
            public void visitAnnotation(PsiAnnotation annotation) {
                String qn = annotation.getQualifiedName();
                if (!SpringMyBatisConfigIndex.MAPPER_SCAN.equals(qn)
                        && !SpringMyBatisConfigIndex.TK_MAPPER_SCAN.equals(qn)) {
                    return;
                }
                checkMapperScanPackages(annotation, holder);
            }
        };
    }

    private static void checkInjectionVariable(@NotNull PsiVariable variable, @NotNull ProblemsHolder holder) {
        if (!SpringMapperModel.isSpringInjectionSite(variable)) return;
        if (SpringMapperModel.isOptionalInjection(variable)) return;
        if (SpringStaticEval.isBeanExistenceConditionGated(variable)) return;

        PsiClass mapperClass = SpringMapperModel.resolveInjectedMapperType(variable);
        if (mapperClass == null) return;
        if (SpringMapperModel.isSpringManagedMapper(mapperClass, variable)) return;

        Project project = variable.getProject();
        // Fail closed if any visible dynamic, uncommitted, or profile/conditional registration covers this mapper.
        if (SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(mapperClass, variable)) return;

        PsiElement anchor = variable.getTypeElement() != null
                ? variable.getTypeElement()
                : (variable.getNameIdentifier() != null ? variable.getNameIdentifier() : variable);

        String mapperName = mapperClass.getName() != null ? mapperClass.getName() : "mapper";
        String message = "MyBatis mapper '" + mapperName
                + "' is injected by Spring but not registered via @Mapper, @MapperScan, Spring XML, or @Bean";

        boolean canAddMapperAnn = mapperClass.isWritable()
                && mapperClass.getManager().isInProject(mapperClass)
                && JavaPsiFacade.getInstance(project)
                .findClass(SpringMapperModel.MAPPER_ANNOTATION, GlobalSearchScope.allScope(project)) != null;

        if (canAddMapperAnn) {
            holder.registerProblem(anchor, message, ProblemHighlightType.WARNING, new AddMapperAnnotationFix(mapperClass));
        } else {
            holder.registerProblem(anchor, message, ProblemHighlightType.WARNING);
        }
    }

    private static void checkMapperScanPackages(@NotNull PsiAnnotation annotation, @NotNull ProblemsHolder holder) {
        PsiClass owner = PsiTreeUtil.getParentOfType(annotation, PsiClass.class);
        if (owner != null && SpringStaticEval.isProfileOrConditionalGated(owner)) return;

        Project project = annotation.getProject();
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        PsiConstantEvaluationHelper eval = facade.getConstantEvaluationHelper();

        for (String attr : new String[]{"value", "basePackages"}) {
            PsiAnnotationMemberValue raw = annotation.findDeclaredAttributeValue(attr);
            if (raw == null) continue;
            PsiAnnotationMemberValue[] items = raw instanceof PsiArrayInitializerMemberValue
                    ? ((PsiArrayInitializerMemberValue) raw).getInitializers()
                    : new PsiAnnotationMemberValue[]{raw};
            for (PsiAnnotationMemberValue item : items) {
                Object val = eval.computeConstantExpression(item);
                if (!(val instanceof String)) continue;
                String pkg = ((String) val).trim();
                if (pkg.isEmpty() || pkg.contains("*") || SpringStaticEval.containsPlaceholder(pkg)
                        || pkg.contains(",") || pkg.contains(";") || containsWhitespace(pkg)) {
                    continue;
                }
                String normalized = pkg.replace('/', '.');
                if (facade.findPackage(normalized) == null) {
                    holder.registerProblem(item,
                            "Base package '" + pkg + "' in @MapperScan does not resolve to a package in project",
                            ProblemHighlightType.WEAK_WARNING);
                }
            }
        }
    }

    private static boolean containsWhitespace(@NotNull String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.isWhitespace(s.charAt(i))) return true;
        }
        return false;
    }

    private static final class AddMapperAnnotationFix implements LocalQuickFix {
        private final SmartPsiElementPointer<PsiClass> mapperPointer;
        private final String mapperName;

        AddMapperAnnotationFix(@NotNull PsiClass mapperClass) {
            this.mapperPointer = SmartPointerManager.getInstance(mapperClass.getProject())
                    .createSmartPsiElementPointer(mapperClass);
            this.mapperName = mapperClass.getName() != null ? mapperClass.getName() : "mapper";
        }

        @Override
        public @NotNull String getFamilyName() {
            return "Add @Mapper annotation";
        }

        @Override
        public @NotNull String getName() {
            return "Add @Mapper to '" + mapperName + "'";
        }

        @Override
        public void applyFix(@NotNull Project project, @NotNull ProblemDescriptor descriptor) {
            PsiClass mapper = mapperPointer.getElement();
            if (mapper == null || !mapper.isValid() || !mapper.isWritable()) return;
            if (mapper.getAnnotation(SpringMapperModel.MAPPER_ANNOTATION) != null) return;
            PsiModifierList modifiers = mapper.getModifierList();
            if (modifiers == null) return;
            modifiers.addAnnotation(SpringMapperModel.MAPPER_ANNOTATION);
            JavaCodeStyleManager.getInstance(project).shortenClassReferences(modifiers);
        }
    }
}
