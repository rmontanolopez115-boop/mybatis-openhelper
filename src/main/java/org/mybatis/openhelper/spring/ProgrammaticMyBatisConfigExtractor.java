package org.mybatis.openhelper.spring;

import com.intellij.ide.highlighter.JavaFileType;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.PsiSearchHelper;
import com.intellij.psi.search.UsageSearchContext;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.util.PsiUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Statically and conservatively extracts explicit programmatic MyBatis / Spring registrations from Java:
 * <ul>
 *   <li>{@code SqlSessionFactoryBean} / {@code MybatisSqlSessionFactoryBean} setters inside {@code @Bean} methods
 *       and {@code SqlSessionFactoryBeanCustomizer}s</li>
 *   <li>Statically-provable {@code TypeAliasRegistry} registrations ({@code registerAlias}, {@code registerAliases})
 *       inside {@code @Bean} methods and {@code ConfigurationCustomizer} / {@code SqlSessionFactoryBeanCustomizer}s</li>
 *   <li>Programmatic {@code @Bean} {@code MapperScannerConfigurer}, {@code MapperFactoryBean}
 *       (direct return or {@code getObject()}), and {@code SqlSessionTemplate.getMapper(...)} registrations</li>
 * </ul>
 *
 * <p>Safety rules: never inspects JUnit tests or non-Spring helper methods; never guesses runtime Spring
 * {@code @Profile} or {@code @Conditional*} gates; requires verified receiver types and bean provenance;
 * fails closed on dynamic expressions, conditional control flow, escaping variables, syntax errors,
 * and uncommitted documents.</p>
 */
final class ProgrammaticMyBatisConfigExtractor {
    static final String SQL_SESSION_FACTORY_BEAN = "org.mybatis.spring.SqlSessionFactoryBean";
    static final String MP_SQL_SESSION_FACTORY_BEAN =
            "com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean";
    static final String SQL_SESSION_FACTORY = "org.apache.ibatis.session.SqlSessionFactory";
    static final String MYBATIS_CONFIGURATION = "org.apache.ibatis.session.Configuration";
    static final String MP_CONFIGURATION = "com.baomidou.mybatisplus.core.MybatisConfiguration";
    static final String TYPE_ALIAS_REGISTRY = "org.apache.ibatis.type.TypeAliasRegistry";

    static final String CONFIG_CUSTOMIZER = "org.mybatis.spring.boot.autoconfigure.ConfigurationCustomizer";
    static final String MP_CONFIG_CUSTOMIZER = "com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer";
    static final String FACTORY_BEAN_CUSTOMIZER = "org.mybatis.spring.boot.autoconfigure.SqlSessionFactoryBeanCustomizer";
    static final String MP_FACTORY_BEAN_CUSTOMIZER = "com.baomidou.mybatisplus.autoconfigure.SqlSessionFactoryBeanCustomizer";

    static final String MAPPER_SCANNER_CONFIGURER = "org.mybatis.spring.mapper.MapperScannerConfigurer";
    static final String TK_MAPPER_SCANNER_CONFIGURER = "tk.mybatis.spring.mapper.MapperScannerConfigurer";
    static final String MAPPER_FACTORY_BEAN = "org.mybatis.spring.mapper.MapperFactoryBean";
    static final String SQL_SESSION_TEMPLATE = "org.mybatis.spring.SqlSessionTemplate";
    static final String SQL_SESSION = "org.apache.ibatis.session.SqlSession";
    private static final String FACTORY_BEAN_IFACE = "org.springframework.beans.factory.FactoryBean";
    private static final String BDRPP_IFACE = "org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor";
    private static final String BFPP_IFACE = "org.springframework.beans.factory.config.BeanFactoryPostProcessor";

    private static final Set<String> FACTORY_SETTERS = Set.of(
            "setTypeAliasesPackage",
            "setTypeAliasesSuperType",
            "setTypeAliases",
            "setMapperLocations"
    );

    private static final Set<String> SEARCH_TOKENS = Set.of(
            "setTypeAliasesPackage",
            "setTypeAliasesSuperType",
            "setTypeAliases",
            "setMapperLocations",
            "registerAlias",
            "registerAliases",
            "MapperScannerConfigurer",
            "setBasePackage",
            "MapperFactoryBean",
            "setMapperInterface",
            "SqlSessionTemplate",
            "getMapper",
            "ConfigurationCustomizer",
            "SqlSessionFactoryBeanCustomizer"
    );

    private static final class FactoryBeanState {
        @Nullable String typeAliasesPackage;
        boolean typeAliasesPackageUncertain;

        @Nullable String typeAliasesSuperTypeFqn;
        boolean typeAliasesSuperTypeUncertain;

        List<String> explicitAliasClassFqns = Collections.emptyList();
        boolean explicitAliasesUncertain;

        List<String> mapperLocations = Collections.emptyList();
        boolean mapperLocationsUncertain;
    }

    private static final class RegistryPackageCall {
        final String packageName;
        final @Nullable String superTypeFqn;
        final boolean uncertainFilter;

        RegistryPackageCall(@NotNull String packageName, @Nullable String superTypeFqn) {
            this(packageName, superTypeFqn, false);
        }

        RegistryPackageCall(@NotNull String packageName, @Nullable String superTypeFqn, boolean uncertainFilter) {
            this.packageName = packageName;
            this.superTypeFqn = superTypeFqn;
            this.uncertainFilter = uncertainFilter;
        }
    }

    private static final class RegistryState {
        final Map<String, List<String>> explicitAliases = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        final Set<String> uncertainExplicitAliases = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        final List<String> implicitClassFqns = new ArrayList<>();
        final Set<String> uncertainImplicitClassFqns = new LinkedHashSet<>();
        final List<RegistryPackageCall> packageCalls = new ArrayList<>();
        final Set<String> uncertainPackages = new LinkedHashSet<>();
    }

    private ProgrammaticMyBatisConfigExtractor() {}

    static boolean isSqlSessionFactoryBeanType(@Nullable PsiType type) {
        if (type == null) return false;
        return InheritanceUtil.isInheritor(type, SQL_SESSION_FACTORY_BEAN)
                || InheritanceUtil.isInheritor(type, MP_SQL_SESSION_FACTORY_BEAN);
    }

    static boolean isTypeAliasRegistryType(@Nullable PsiType type) {
        return type != null && InheritanceUtil.isInheritor(type, TYPE_ALIAS_REGISTRY);
    }

    static boolean isConfigurationType(@Nullable PsiType type) {
        if (type == null) return false;
        return InheritanceUtil.isInheritor(type, MYBATIS_CONFIGURATION)
                || InheritanceUtil.isInheritor(type, MP_CONFIGURATION);
    }

    static boolean isSqlSessionFactoryType(@Nullable PsiType type) {
        return type != null && InheritanceUtil.isInheritor(type, SQL_SESSION_FACTORY);
    }

    static boolean isConfigurationCustomizerType(@Nullable PsiType type) {
        if (type == null) return false;
        return InheritanceUtil.isInheritor(type, CONFIG_CUSTOMIZER)
                || InheritanceUtil.isInheritor(type, MP_CONFIG_CUSTOMIZER);
    }

    static boolean isSqlSessionFactoryBeanCustomizerType(@Nullable PsiType type) {
        if (type == null) return false;
        return InheritanceUtil.isInheritor(type, FACTORY_BEAN_CUSTOMIZER)
                || InheritanceUtil.isInheritor(type, MP_FACTORY_BEAN_CUSTOMIZER);
    }

    static boolean isMapperScannerConfigurerType(@Nullable PsiType type) {
        if (type == null) return false;
        return InheritanceUtil.isInheritor(type, MAPPER_SCANNER_CONFIGURER)
                || InheritanceUtil.isInheritor(type, TK_MAPPER_SCANNER_CONFIGURER);
    }

    static boolean isMapperFactoryBeanType(@Nullable PsiType type) {
        return type != null && InheritanceUtil.isInheritor(type, MAPPER_FACTORY_BEAN);
    }

    static boolean isSqlSessionTemplateType(@Nullable PsiType type) {
        return type != null && InheritanceUtil.isInheritor(type, SQL_SESSION_TEMPLATE);
    }

    static boolean isSqlSessionType(@Nullable PsiType type) {
        return type != null && (InheritanceUtil.isInheritor(type, SQL_SESSION_TEMPLATE)
                || InheritanceUtil.isInheritor(type, SQL_SESSION));
    }

    static void collect(@NotNull Project project,
                        @NotNull FileDocumentManager fdm,
                        @NotNull PsiDocumentManager psiDocManager,
                        @NotNull PsiManager psiManager,
                        @NotNull List<SpringMyBatisConfigIndex.MapperScanEntry> mapperScans,
                        @NotNull Map<String, List<SpringMyBatisConfigIndex.FactoryBeanEntry>> factoryBeans,
                        @NotNull List<SpringMyBatisConfigIndex.DynamicRegistrationEntry> dynamicRegistrations,
                        @NotNull List<SpringMyBatisConfigIndex.TypeAliasPackageEntry> typeAliasPackages,
                        @NotNull List<SpringMyBatisConfigIndex.TypeAliasClassEntry> typeAliasClasses,
                        @NotNull List<SpringMyBatisConfigIndex.MapperLocationEntry> mapperLocations,
                        @NotNull Set<VirtualFile> trackedJavaFiles,
                        boolean[] hasDynamicScan,
                        boolean[] hasSpringConfig) {
        GlobalSearchScope javaScope = GlobalSearchScope.getScopeRestrictedByFileTypes(
                GlobalSearchScope.projectScope(project), JavaFileType.INSTANCE);
        PsiSearchHelper searchHelper = PsiSearchHelper.getInstance(project);
        Set<VirtualFile> candidateFiles = new LinkedHashSet<>();
        for (String token : SEARCH_TOKENS) {
            searchHelper.processCandidateFilesForText(javaScope, UsageSearchContext.IN_CODE, true, token, vf -> {
                candidateFiles.add(vf);
                return true;
            });
        }
        if (candidateFiles.isEmpty()) return;

        for (VirtualFile vf : candidateFiles) {
            ProgressManager.checkCanceled();
            if (!vf.isValid() || vf.isDirectory()) continue;
            trackedJavaFiles.add(vf);
            Module module = ModuleUtilCore.findModuleForFile(vf, project);

            Document doc = fdm.getCachedDocument(vf);
            if (doc != null && psiDocManager.isUncommited(doc)) {
                // Fail closed while editor edits to this configuration file are uncommitted:
                // serve no stale aliases/registrations and suppress spurious inspection warnings.
                dynamicRegistrations.add(new SpringMyBatisConfigIndex.DynamicRegistrationEntry(module));
                hasDynamicScan[0] = true;
                continue;
            }

            PsiFile psiFile = psiManager.findFile(vf);
            if (!(psiFile instanceof PsiJavaFile)) continue;
            if (PsiTreeUtil.hasErrorElements(psiFile)) continue;

            inspectJavaFile((PsiJavaFile) psiFile, vf, module, fdm, psiDocManager,
                    mapperScans, factoryBeans, dynamicRegistrations,
                    typeAliasPackages, typeAliasClasses, mapperLocations, trackedJavaFiles,
                    hasDynamicScan, hasSpringConfig);
        }
    }

    private static void inspectJavaFile(@NotNull PsiJavaFile javaFile,
                                        @NotNull VirtualFile vf,
                                        @Nullable Module module,
                                        @NotNull FileDocumentManager fdm,
                                        @NotNull PsiDocumentManager psiDocManager,
                                        @NotNull List<SpringMyBatisConfigIndex.MapperScanEntry> mapperScans,
                                        @NotNull Map<String, List<SpringMyBatisConfigIndex.FactoryBeanEntry>> factoryBeans,
                                        @NotNull List<SpringMyBatisConfigIndex.DynamicRegistrationEntry> dynamicRegistrations,
                                        @NotNull List<SpringMyBatisConfigIndex.TypeAliasPackageEntry> typeAliasPackages,
                                        @NotNull List<SpringMyBatisConfigIndex.TypeAliasClassEntry> typeAliasClasses,
                                        @NotNull List<SpringMyBatisConfigIndex.MapperLocationEntry> mapperLocations,
                                        @NotNull Set<VirtualFile> trackedJavaFiles,
                                        boolean[] hasDynamicScan,
                                        boolean[] hasSpringConfig) {
        // 1. Inspect @Bean methods
        for (PsiMethod method : PsiTreeUtil.findChildrenOfType(javaFile, PsiMethod.class)) {
            ProgressManager.checkCanceled();
            PsiCodeBlock body = method.getBody();
            if (body == null) continue;
            if (SpringStaticEval.isTestMethod(method)) continue;
            if (!SpringStaticEval.hasAnnotationOrMeta(method, SpringStaticEval.BEAN_ANNOTATION)) continue;

            boolean gated = SpringStaticEval.isProfileOrConditionalGated(method);
            PsiType retType = method.getReturnType();

            // 1a. MapperScannerConfigurer @Bean (also tracked when gated for fail-closed inspection)
            extractMapperScannerConfigurerBean(method, body, retType, gated, module, fdm, psiDocManager,
                    mapperScans, trackedJavaFiles, hasDynamicScan, hasSpringConfig);

            // 1b. MapperFactoryBean / SqlSessionTemplate.getMapper @Bean (also tracked when gated)
            extractMapperFactoryBeanOrTemplate(method, body, retType, gated, module, fdm, psiDocManager,
                    factoryBeans, dynamicRegistrations, trackedJavaFiles, hasDynamicScan, hasSpringConfig);

            // Type aliases & mapperLocations are never guessed from @Profile / @Conditional* beans
            if (gated) continue;

            // 1c. SqlSessionFactoryBean / MybatisSqlSessionFactoryBean setters
            extractFactoryBeanSetters(body, vf, method.getName(), module, fdm, psiDocManager,
                    typeAliasPackages, typeAliasClasses, mapperLocations, trackedJavaFiles, hasSpringConfig);

            // 1d. Direct TypeAliasRegistry calls in valid @Bean return-type methods
            if (isConfigurationType(retType)
                    || isSqlSessionFactoryType(retType)
                    || isSqlSessionFactoryBeanType(retType)
                    || isTypeAliasRegistryType(retType)) {
                extractTypeAliasRegistryCalls(body, retType, null, null,
                        "java:" + vf.getPath() + "#" + method.getName() + "#reg",
                        module, fdm, psiDocManager,
                        typeAliasPackages, typeAliasClasses, trackedJavaFiles, hasSpringConfig);
            }

            // 1e. ConfigurationCustomizer @Bean (lambda or anonymous class)
            if (isConfigurationCustomizerType(retType)) {
                extractConfigurationCustomizerBean(method, body, vf, module, fdm, psiDocManager,
                        typeAliasPackages, typeAliasClasses, trackedJavaFiles, hasSpringConfig);
            }

            // 1f. SqlSessionFactoryBeanCustomizer @Bean (lambda or anonymous class)
            if (isSqlSessionFactoryBeanCustomizerType(retType)) {
                extractFactoryBeanCustomizerBean(method, body, vf, module, fdm, psiDocManager,
                        typeAliasPackages, typeAliasClasses, mapperLocations, trackedJavaFiles, hasSpringConfig);
            }
        }

        // 2. Inspect Spring component classes implementing ConfigurationCustomizer / SqlSessionFactoryBeanCustomizer
        for (PsiClass cls : PsiTreeUtil.findChildrenOfType(javaFile, PsiClass.class)) {
            ProgressManager.checkCanceled();
            if (cls.isInterface() || cls.isAnnotationType() || cls.hasModifierProperty(PsiModifier.ABSTRACT)
                    || cls instanceof PsiAnonymousClass) {
                continue;
            }
            if (!SpringMapperModel.isSpringComponentClass(cls)) continue;
            if (SpringStaticEval.isProfileOrConditionalGated(cls)) continue;

            PsiType clsType = JavaPsiFacade.getElementFactory(javaFile.getProject()).createType(cls);
            boolean isCfgCust = isConfigurationCustomizerType(clsType);
            boolean isFbCust = isSqlSessionFactoryBeanCustomizerType(clsType);
            if (!isCfgCust && !isFbCust) continue;

            for (PsiMethod m : cls.findMethodsByName("customize", false)) {
                PsiCodeBlock body = m.getBody();
                if (body == null) continue;
                if (SpringStaticEval.isTestMethod(m) || SpringStaticEval.isProfileOrConditionalGated(m)) continue;
                PsiParameter[] params = m.getParameterList().getParameters();
                if (params.length != 1) continue;
                PsiType paramType = params[0].getType();
                String clsLabel = cls.getQualifiedName() != null ? cls.getQualifiedName() : cls.getName();
                if (isCfgCust && isConfigurationType(paramType)) {
                    extractTypeAliasRegistryCalls(body, null, params[0], null,
                            "java:" + vf.getPath() + "#" + clsLabel + "#customize",
                            module, fdm, psiDocManager,
                            typeAliasPackages, typeAliasClasses, trackedJavaFiles, hasSpringConfig);
                } else if (isFbCust && isSqlSessionFactoryBeanType(paramType)) {
                    extractFactoryBeanSetters(body, vf, clsLabel + ".customize", module, fdm, psiDocManager,
                            typeAliasPackages, typeAliasClasses, mapperLocations, trackedJavaFiles, hasSpringConfig);
                    extractTypeAliasRegistryCalls(body, null, null, params[0],
                            "java:" + vf.getPath() + "#" + clsLabel + "#customize#reg",
                            module, fdm, psiDocManager,
                            typeAliasPackages, typeAliasClasses, trackedJavaFiles, hasSpringConfig);
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // SqlSessionFactoryBean / MybatisSqlSessionFactoryBean setters
    // -------------------------------------------------------------------------

    private static void extractFactoryBeanSetters(@NotNull PsiElement scopeRoot,
                                                  @NotNull VirtualFile vf,
                                                  @NotNull String methodLabel,
                                                  @Nullable Module module,
                                                  @NotNull FileDocumentManager fdm,
                                                  @NotNull PsiDocumentManager psiDocManager,
                                                  @NotNull List<SpringMyBatisConfigIndex.TypeAliasPackageEntry> typeAliasPackages,
                                                  @NotNull List<SpringMyBatisConfigIndex.TypeAliasClassEntry> typeAliasClasses,
                                                  @NotNull List<SpringMyBatisConfigIndex.MapperLocationEntry> mapperLocations,
                                                  @NotNull Set<VirtualFile> trackedJavaFiles,
                                                  boolean[] hasSpringConfig) {
        Map<Object, FactoryBeanState> states = new LinkedHashMap<>();
        List<PsiMethodCallExpression> calls = SpringStaticEval.directMethodCalls(scopeRoot);

        for (PsiMethodCallExpression call : calls) {
            String methodName = call.getMethodExpression().getReferenceName();
            if (methodName == null || !FACTORY_SETTERS.contains(methodName)) continue;

            PsiType receiverType = resolveReceiverType(call);
            if (!isSqlSessionFactoryBeanType(receiverType)) continue;

            hasSpringConfig[0] = true;
            Object receiverKey = resolveReceiverKey(call);
            FactoryBeanState state = states.computeIfAbsent(receiverKey, k -> new FactoryBeanState());
            if (receiverKey instanceof PsiVariable
                    && SpringStaticEval.isVariableAliased((PsiVariable) receiverKey, scopeRoot)) {
                // Mutations may flow through an untracked local alias: fail closed for every property.
                state.typeAliasesPackageUncertain = true;
                state.typeAliasesSuperTypeUncertain = true;
                state.explicitAliasesUncertain = true;
                state.mapperLocationsUncertain = true;
                continue;
            }
            boolean conditional = SpringStaticEval.isConditionallyExecuted(call, scopeRoot);
            PsiExpression[] args = call.getArgumentList().getExpressions();

            if ("setTypeAliasesPackage".equals(methodName)) {
                if (conditional || args.length != 1) {
                    state.typeAliasesPackageUncertain = true;
                } else {
                    SpringStaticEval.StaticResult<String> res = SpringStaticEval.resolveStaticString(
                            args[0], scopeRoot, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    if (res.uncertain || (res.value != null && SpringStaticEval.containsPlaceholder(res.value))) {
                        state.typeAliasesPackageUncertain = true;
                    } else {
                        state.typeAliasesPackage = res.value;
                        state.typeAliasesPackageUncertain = false;
                    }
                }
            } else if ("setTypeAliasesSuperType".equals(methodName)) {
                if (conditional || args.length != 1) {
                    state.typeAliasesSuperTypeUncertain = true;
                } else {
                    SpringStaticEval.StaticResult<String> res = SpringStaticEval.resolveStaticClassFqn(
                            args[0], scopeRoot, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    if (res.uncertain) {
                        state.typeAliasesSuperTypeUncertain = true;
                    } else {
                        state.typeAliasesSuperTypeFqn = SpringStaticEval.normalizeSuperType(res.value);
                        state.typeAliasesSuperTypeUncertain = false;
                    }
                }
            } else if ("setTypeAliases".equals(methodName)) {
                if (conditional || args.length == 0) {
                    state.explicitAliasesUncertain = true;
                } else {
                    SpringStaticEval.StaticResult<List<String>> res = SpringStaticEval.resolveStaticClassList(
                            args, scopeRoot, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    if (res.uncertain || res.value == null) {
                        state.explicitAliasesUncertain = true;
                    } else {
                        state.explicitAliasClassFqns = res.value;
                        state.explicitAliasesUncertain = false;
                    }
                }
            } else if ("setMapperLocations".equals(methodName)) {
                if (conditional || args.length == 0) {
                    state.mapperLocationsUncertain = true;
                } else {
                    SpringStaticEval.StaticResult<List<String>> res = SpringStaticEval.resolveStaticMapperLocations(
                            args, scopeRoot, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    if (res.uncertain || res.value == null) {
                        state.mapperLocationsUncertain = true;
                    } else {
                        state.mapperLocations = res.value;
                        state.mapperLocationsUncertain = false;
                    }
                }
            }
        }

        int beanIdx = 0;
        for (FactoryBeanState state : states.values()) {
            String sourceId = "java:" + vf.getPath() + "#" + methodLabel + "#" + (beanIdx++);
            if (!state.typeAliasesPackageUncertain
                    && state.typeAliasesPackage != null
                    && !state.typeAliasesPackage.isBlank()) {
                boolean uncertainSuper = state.typeAliasesSuperTypeUncertain;
                for (String part : SpringMyBatisConfigIndex.splitPackageList(state.typeAliasesPackage)) {
                    if (!part.isEmpty() && !SpringStaticEval.containsPlaceholder(part)) {
                        typeAliasPackages.add(new SpringMyBatisConfigIndex.TypeAliasPackageEntry(
                                part, uncertainSuper ? null : state.typeAliasesSuperTypeFqn,
                                module, sourceId, uncertainSuper));
                    }
                }
            }
            if (!state.explicitAliasesUncertain && !state.explicitAliasClassFqns.isEmpty()) {
                for (String fqn : state.explicitAliasClassFqns) {
                    typeAliasClasses.add(new SpringMyBatisConfigIndex.TypeAliasClassEntry(
                            fqn, module, sourceId));
                }
            }
            if (!state.mapperLocationsUncertain && !state.mapperLocations.isEmpty()) {
                for (String loc : state.mapperLocations) {
                    if (!loc.isEmpty() && !SpringStaticEval.containsPlaceholder(loc)) {
                        mapperLocations.add(new SpringMyBatisConfigIndex.MapperLocationEntry(loc, module, vf));
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // TypeAliasRegistry & Customizer extraction
    // -------------------------------------------------------------------------

    private static void extractConfigurationCustomizerBean(@NotNull PsiMethod method,
                                                           @NotNull PsiCodeBlock body,
                                                           @NotNull VirtualFile vf,
                                                           @Nullable Module module,
                                                           @NotNull FileDocumentManager fdm,
                                                           @NotNull PsiDocumentManager psiDocManager,
                                                           @NotNull List<SpringMyBatisConfigIndex.TypeAliasPackageEntry> typeAliasPackages,
                                                           @NotNull List<SpringMyBatisConfigIndex.TypeAliasClassEntry> typeAliasClasses,
                                                           @NotNull Set<VirtualFile> trackedJavaFiles,
                                                           boolean[] hasSpringConfig) {
        PsiExpression returned = resolveSingleUnconditionalReturn(body);
        if (returned == null) return;
        PsiExpression target = unwrapEffectivelyConstantExpr(returned, body);
        if (target instanceof PsiLambdaExpression) {
            PsiLambdaExpression lambda = (PsiLambdaExpression) target;
            PsiParameter[] params = lambda.getParameterList().getParameters();
            PsiElement lambdaBody = lambda.getBody();
            if (params.length == 1 && lambdaBody != null) {
                extractTypeAliasRegistryCalls(lambdaBody, null, params[0], null,
                        "java:" + vf.getPath() + "#" + method.getName() + "#customizer",
                        module, fdm, psiDocManager,
                        typeAliasPackages, typeAliasClasses, trackedJavaFiles, hasSpringConfig);
            }
        } else if (target instanceof PsiNewExpression) {
            PsiAnonymousClass anon = ((PsiNewExpression) target).getAnonymousClass();
            if (anon != null) {
                for (PsiMethod m : anon.findMethodsByName("customize", false)) {
                    PsiCodeBlock mBody = m.getBody();
                    PsiParameter[] params = m.getParameterList().getParameters();
                    if (mBody != null && params.length == 1 && isConfigurationType(params[0].getType())) {
                        extractTypeAliasRegistryCalls(mBody, null, params[0], null,
                                "java:" + vf.getPath() + "#" + method.getName() + "#customizer",
                                module, fdm, psiDocManager,
                                typeAliasPackages, typeAliasClasses, trackedJavaFiles, hasSpringConfig);
                    }
                }
            }
        }
    }

    private static void extractFactoryBeanCustomizerBean(@NotNull PsiMethod method,
                                                         @NotNull PsiCodeBlock body,
                                                         @NotNull VirtualFile vf,
                                                         @Nullable Module module,
                                                         @NotNull FileDocumentManager fdm,
                                                         @NotNull PsiDocumentManager psiDocManager,
                                                         @NotNull List<SpringMyBatisConfigIndex.TypeAliasPackageEntry> typeAliasPackages,
                                                         @NotNull List<SpringMyBatisConfigIndex.TypeAliasClassEntry> typeAliasClasses,
                                                         @NotNull List<SpringMyBatisConfigIndex.MapperLocationEntry> mapperLocations,
                                                         @NotNull Set<VirtualFile> trackedJavaFiles,
                                                         boolean[] hasSpringConfig) {
        PsiExpression returned = resolveSingleUnconditionalReturn(body);
        if (returned == null) return;
        PsiExpression target = unwrapEffectivelyConstantExpr(returned, body);
        if (target instanceof PsiLambdaExpression) {
            PsiLambdaExpression lambda = (PsiLambdaExpression) target;
            PsiParameter[] params = lambda.getParameterList().getParameters();
            PsiElement lambdaBody = lambda.getBody();
            if (params.length == 1 && lambdaBody != null) {
                extractFactoryBeanSetters(lambdaBody, vf, method.getName() + ".customizer", module, fdm, psiDocManager,
                        typeAliasPackages, typeAliasClasses, mapperLocations, trackedJavaFiles, hasSpringConfig);
                extractTypeAliasRegistryCalls(lambdaBody, null, null, params[0],
                        "java:" + vf.getPath() + "#" + method.getName() + "#fbCustomizer",
                        module, fdm, psiDocManager,
                        typeAliasPackages, typeAliasClasses, trackedJavaFiles, hasSpringConfig);
            }
        } else if (target instanceof PsiNewExpression) {
            PsiAnonymousClass anon = ((PsiNewExpression) target).getAnonymousClass();
            if (anon != null) {
                for (PsiMethod m : anon.findMethodsByName("customize", false)) {
                    PsiCodeBlock mBody = m.getBody();
                    PsiParameter[] params = m.getParameterList().getParameters();
                    if (mBody != null && params.length == 1 && isSqlSessionFactoryBeanType(params[0].getType())) {
                        extractFactoryBeanSetters(mBody, vf, method.getName() + ".customizer", module, fdm, psiDocManager,
                                typeAliasPackages, typeAliasClasses, mapperLocations, trackedJavaFiles, hasSpringConfig);
                        extractTypeAliasRegistryCalls(mBody, null, null, params[0],
                                "java:" + vf.getPath() + "#" + method.getName() + "#fbCustomizer",
                                module, fdm, psiDocManager,
                                typeAliasPackages, typeAliasClasses, trackedJavaFiles, hasSpringConfig);
                    }
                }
            }
        }
    }

    private static void extractTypeAliasRegistryCalls(@NotNull PsiElement scopeRoot,
                                                      @Nullable PsiType beanReturnType,
                                                      @Nullable PsiParameter customizerCfgParam,
                                                      @Nullable PsiParameter customizerFbParam,
                                                      @NotNull String sourceIdPrefix,
                                                      @Nullable Module module,
                                                      @NotNull FileDocumentManager fdm,
                                                      @NotNull PsiDocumentManager psiDocManager,
                                                      @NotNull List<SpringMyBatisConfigIndex.TypeAliasPackageEntry> typeAliasPackages,
                                                      @NotNull List<SpringMyBatisConfigIndex.TypeAliasClassEntry> typeAliasClasses,
                                                      @NotNull Set<VirtualFile> trackedJavaFiles,
                                                      boolean[] hasSpringConfig) {
        List<PsiMethodCallExpression> calls = SpringStaticEval.directMethodCalls(scopeRoot);
        if (calls.isEmpty()) return;

        // Precompute unconditionally connected Configuration / SqlSessionFactory / TypeAliasRegistry roots
        Set<PsiElement> connectedConfigs = new LinkedHashSet<>();
        Set<PsiElement> connectedRegistries = new LinkedHashSet<>();
        Set<PsiElement> connectedFactories = new LinkedHashSet<>();
        Set<PsiElement> connectedFactoryBeans = new LinkedHashSet<>();

        if (customizerCfgParam != null) {
            connectedConfigs.add(customizerCfgParam);
        }
        if (customizerFbParam != null) {
            connectedFactoryBeans.add(customizerFbParam);
        }

        if (scopeRoot instanceof PsiCodeBlock && beanReturnType != null) {
            PsiExpression singleReturn = resolveSingleUnconditionalReturn((PsiCodeBlock) scopeRoot);
            if (singleReturn != null) {
                PsiExpression retExpr = PsiUtil.skipParenthesizedExprDown(singleReturn);
                if (retExpr instanceof PsiTypeCastExpression) {
                    retExpr = PsiUtil.skipParenthesizedExprDown(((PsiTypeCastExpression) retExpr).getOperand());
                }
                if (isConfigurationType(beanReturnType)) {
                    recordVariableIfRef(retExpr, scopeRoot, connectedConfigs);
                } else if (isTypeAliasRegistryType(beanReturnType)) {
                    recordVariableIfRef(retExpr, scopeRoot, connectedRegistries);
                } else if (isSqlSessionFactoryBeanType(beanReturnType)) {
                    recordVariableIfRef(retExpr, scopeRoot, connectedFactoryBeans);
                } else if (isSqlSessionFactoryType(beanReturnType)) {
                    recordVariableIfRef(retExpr, scopeRoot, connectedFactories);
                    PsiExpression unwrapped = unwrapEffectivelyConstantExpr(retExpr, scopeRoot);
                    if (unwrapped instanceof PsiMethodCallExpression
                            && "getObject".equals(((PsiMethodCallExpression) unwrapped).getMethodExpression().getReferenceName())) {
                        PsiExpression qual = PsiUtil.skipParenthesizedExprDown(
                                ((PsiMethodCallExpression) unwrapped).getMethodExpression().getQualifierExpression());
                        if (qual != null && isSqlSessionFactoryBeanType(qual.getType())) {
                            recordVariableIfRef(qual, scopeRoot, connectedFactoryBeans);
                        }
                    }
                }
            }
        }

        // Propagate factoryBean.setConfiguration(cfg) -> cfg is connected when factoryBean is connected
        for (PsiMethodCallExpression call : calls) {
            if (!"setConfiguration".equals(call.getMethodExpression().getReferenceName())) continue;
            if (SpringStaticEval.isConditionallyExecuted(call, scopeRoot)) continue;
            PsiExpression qual = PsiUtil.skipParenthesizedExprDown(call.getMethodExpression().getQualifierExpression());
            if (qual == null || !isSqlSessionFactoryBeanType(qual.getType())) continue;
            if (!isExprInConnectedSet(qual, connectedFactoryBeans, scopeRoot)) continue;
            PsiExpression[] args = call.getArgumentList().getExpressions();
            if (args.length == 1) {
                recordVariableIfRef(args[0], scopeRoot, connectedConfigs);
            }
        }

        Map<Object, RegistryState> states = new LinkedHashMap<>();
        for (PsiMethodCallExpression call : calls) {
            String methodName = call.getMethodExpression().getReferenceName();
            if (!"registerAlias".equals(methodName) && !"registerAliases".equals(methodName)) continue;

            PsiType receiverType = resolveReceiverType(call);
            if (!isTypeAliasRegistryType(receiverType)) continue;

            if (!isConnectedRegistryReceiver(call, scopeRoot, connectedConfigs, connectedRegistries,
                    connectedFactories, connectedFactoryBeans)) {
                continue;
            }

            hasSpringConfig[0] = true;
            Object receiverKey = resolveRegistryReceiverKey(call, scopeRoot);
            RegistryState state = states.computeIfAbsent(receiverKey, k -> new RegistryState());
            boolean conditional = SpringStaticEval.isConditionallyExecuted(call, scopeRoot);
            PsiExpression[] args = call.getArgumentList().getExpressions();

            if ("registerAlias".equals(methodName)) {
                if (args.length == 1) {
                    SpringStaticEval.StaticResult<String> clsRes = SpringStaticEval.resolveStaticClassFqn(
                            args[0], scopeRoot, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    if (conditional) {
                        if (!clsRes.uncertain && clsRes.value != null) {
                            state.uncertainImplicitClassFqns.add(clsRes.value);
                        }
                    } else if (!clsRes.uncertain && clsRes.value != null) {
                        state.implicitClassFqns.add(clsRes.value);
                    }
                } else if (args.length == 2) {
                    SpringStaticEval.StaticResult<String> aliasRes = SpringStaticEval.resolveStaticString(
                            args[0], scopeRoot, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    if (aliasRes.uncertain || aliasRes.value == null || aliasRes.value.isBlank()
                            || SpringStaticEval.containsPlaceholder(aliasRes.value)) {
                        continue;
                    }
                    String alias = aliasRes.value.trim();
                    if (conditional) {
                        state.uncertainExplicitAliases.add(alias);
                        continue;
                    }
                    PsiType arg1Type = args[1].getType();
                    SpringStaticEval.StaticResult<String> targetRes;
                    if (arg1Type != null && CommonClassNames.JAVA_LANG_STRING.equals(arg1Type.getCanonicalText())) {
                        targetRes = SpringStaticEval.resolveStaticString(
                                args[1], scopeRoot, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                        if (!targetRes.uncertain && (targetRes.value == null || targetRes.value.isBlank()
                                || SpringStaticEval.containsPlaceholder(targetRes.value))) {
                            targetRes = SpringStaticEval.StaticResult.uncertain();
                        }
                    } else {
                        targetRes = SpringStaticEval.resolveStaticClassFqn(
                                args[1], scopeRoot, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    }
                    if (targetRes.uncertain || targetRes.value == null || targetRes.value.isBlank()) {
                        state.uncertainExplicitAliases.add(alias);
                    } else {
                        state.explicitAliases.computeIfAbsent(alias, k -> new ArrayList<>()).add(targetRes.value.trim());
                    }
                }
            } else {
                // registerAliases(String packageName) or registerAliases(String packageName, Class<?> superType)
                if (args.length == 1 || args.length == 2) {
                    SpringStaticEval.StaticResult<String> pkgRes = SpringStaticEval.resolveStaticString(
                            args[0], scopeRoot, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    if (pkgRes.uncertain || pkgRes.value == null || pkgRes.value.isBlank()
                            || !isSingleConcretePackage(pkgRes.value)) {
                        continue;
                    }
                    String pkg = pkgRes.value.trim();
                    if (conditional) {
                        state.uncertainPackages.add(pkg);
                        state.packageCalls.add(new RegistryPackageCall(pkg, null, true));
                        continue;
                    }
                    String superTypeFqn = null;
                    if (args.length == 2) {
                        SpringStaticEval.StaticResult<String> superRes = SpringStaticEval.resolveStaticClassFqn(
                                args[1], scopeRoot, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                        if (superRes.uncertain) {
                            state.uncertainPackages.add(pkg);
                            state.packageCalls.add(new RegistryPackageCall(pkg, null, true));
                            continue;
                        }
                        superTypeFqn = SpringStaticEval.normalizeSuperType(superRes.value);
                    }
                    state.packageCalls.add(new RegistryPackageCall(pkg, superTypeFqn));
                }
            }
        }

        int regIdx = 0;
        for (RegistryState state : states.values()) {
            String sourceId = sourceIdPrefix + "#" + (regIdx++);
            for (Map.Entry<String, List<String>> entry : state.explicitAliases.entrySet()) {
                if (state.uncertainExplicitAliases.contains(entry.getKey())) continue;
                for (String fqn : entry.getValue()) {
                    typeAliasClasses.add(new SpringMyBatisConfigIndex.TypeAliasClassEntry(
                            entry.getKey(), fqn, module, sourceId));
                }
            }
            for (String fqn : state.implicitClassFqns) {
                if (state.uncertainImplicitClassFqns.contains(fqn)) continue;
                typeAliasClasses.add(new SpringMyBatisConfigIndex.TypeAliasClassEntry(
                        fqn, module, sourceId));
            }
            for (RegistryPackageCall pkgCall : state.packageCalls) {
                if (pkgCall.uncertainFilter) {
                    typeAliasPackages.add(new SpringMyBatisConfigIndex.TypeAliasPackageEntry(
                            pkgCall.packageName, null, module, sourceId, true));
                    continue;
                }
                if (state.uncertainPackages.contains(pkgCall.packageName)) continue;
                typeAliasPackages.add(new SpringMyBatisConfigIndex.TypeAliasPackageEntry(
                        pkgCall.packageName, pkgCall.superTypeFqn, module, sourceId));
            }
        }
    }

    private static boolean isSingleConcretePackage(@NotNull String raw) {
        String s = raw.trim();
        if (s.isEmpty() || SpringStaticEval.containsPlaceholder(s)) return false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '*' || c == ',' || c == ';' || Character.isWhitespace(c)) return false;
        }
        return true;
    }

    private static boolean isConnectedRegistryReceiver(@NotNull PsiMethodCallExpression call,
                                                       @NotNull PsiElement scopeRoot,
                                                       @NotNull Set<PsiElement> connectedConfigs,
                                                       @NotNull Set<PsiElement> connectedRegistries,
                                                       @NotNull Set<PsiElement> connectedFactories,
                                                       @NotNull Set<PsiElement> connectedFactoryBeans) {
        PsiExpression qual = PsiUtil.skipParenthesizedExprDown(call.getMethodExpression().getQualifierExpression());
        if (qual == null) return false;
        if (isExprInConnectedSet(qual, connectedRegistries, scopeRoot)) return true;

        PsiExpression unwrapped = unwrapEffectivelyConstantExpr(qual, scopeRoot);
        if (unwrapped instanceof PsiMethodCallExpression
                && "getTypeAliasRegistry".equals(((PsiMethodCallExpression) unwrapped).getMethodExpression().getReferenceName())) {
            PsiExpression cfgExpr = PsiUtil.skipParenthesizedExprDown(
                    ((PsiMethodCallExpression) unwrapped).getMethodExpression().getQualifierExpression());
            return isConnectedConfigurationExpr(cfgExpr, scopeRoot, connectedConfigs, connectedFactories, connectedFactoryBeans);
        }
        return false;
    }

    private static boolean isConnectedConfigurationExpr(@Nullable PsiExpression cfgExpr,
                                                        @NotNull PsiElement scopeRoot,
                                                        @NotNull Set<PsiElement> connectedConfigs,
                                                        @NotNull Set<PsiElement> connectedFactories,
                                                        @NotNull Set<PsiElement> connectedFactoryBeans) {
        if (cfgExpr == null || !isConfigurationType(cfgExpr.getType())) return false;
        if (isExprInConnectedSet(cfgExpr, connectedConfigs, scopeRoot)) return true;

        PsiExpression unwrapped = unwrapEffectivelyConstantExpr(cfgExpr, scopeRoot);
        if (unwrapped instanceof PsiMethodCallExpression
                && "getConfiguration".equals(((PsiMethodCallExpression) unwrapped).getMethodExpression().getReferenceName())) {
            PsiExpression sfExpr = PsiUtil.skipParenthesizedExprDown(
                    ((PsiMethodCallExpression) unwrapped).getMethodExpression().getQualifierExpression());
            if (sfExpr == null || !isSqlSessionFactoryType(sfExpr.getType())) return false;
            if (isExprInConnectedSet(sfExpr, connectedFactories, scopeRoot)) return true;
            PsiExpression sfUnwrapped = unwrapEffectivelyConstantExpr(sfExpr, scopeRoot);
            if (sfUnwrapped instanceof PsiMethodCallExpression
                    && "getObject".equals(((PsiMethodCallExpression) sfUnwrapped).getMethodExpression().getReferenceName())) {
                PsiExpression fbExpr = PsiUtil.skipParenthesizedExprDown(
                        ((PsiMethodCallExpression) sfUnwrapped).getMethodExpression().getQualifierExpression());
                return fbExpr != null && isSqlSessionFactoryBeanType(fbExpr.getType())
                        && isExprInConnectedSet(fbExpr, connectedFactoryBeans, scopeRoot);
            }
        }
        return false;
    }

    @NotNull
    private static Object resolveRegistryReceiverKey(@NotNull PsiMethodCallExpression call, @NotNull PsiElement scopeRoot) {
        PsiExpression qual = PsiUtil.skipParenthesizedExprDown(call.getMethodExpression().getQualifierExpression());
        PsiExpression unwrapped = unwrapEffectivelyConstantExpr(qual, scopeRoot);
        if (unwrapped instanceof PsiMethodCallExpression
                && "getTypeAliasRegistry".equals(((PsiMethodCallExpression) unwrapped).getMethodExpression().getReferenceName())) {
            PsiExpression owner = PsiUtil.skipParenthesizedExprDown(
                    ((PsiMethodCallExpression) unwrapped).getMethodExpression().getQualifierExpression());
            if (owner instanceof PsiReferenceExpression) {
                PsiElement target = ((PsiReferenceExpression) owner).resolve();
                if (target instanceof PsiVariable) return target;
            }
            PsiExpression ownerUnwrapped = unwrapEffectivelyConstantExpr(owner, scopeRoot);
            if (ownerUnwrapped instanceof PsiMethodCallExpression) {
                PsiExpression sfOwner = PsiUtil.skipParenthesizedExprDown(
                        ((PsiMethodCallExpression) ownerUnwrapped).getMethodExpression().getQualifierExpression());
                if (sfOwner instanceof PsiReferenceExpression) {
                    PsiElement target = ((PsiReferenceExpression) sfOwner).resolve();
                    if (target instanceof PsiVariable) return target;
                }
            }
        }
        return resolveReceiverKey(call);
    }

    // -------------------------------------------------------------------------
    // MapperScannerConfigurer @Bean extraction
    // -------------------------------------------------------------------------

    private static void extractMapperScannerConfigurerBean(@NotNull PsiMethod method,
                                                           @NotNull PsiCodeBlock body,
                                                           @Nullable PsiType retType,
                                                           boolean gated,
                                                           @Nullable Module module,
                                                           @NotNull FileDocumentManager fdm,
                                                           @NotNull PsiDocumentManager psiDocManager,
                                                           @NotNull List<SpringMyBatisConfigIndex.MapperScanEntry> mapperScans,
                                                           @NotNull Set<VirtualFile> trackedJavaFiles,
                                                           boolean[] hasDynamicScan,
                                                           boolean[] hasSpringConfig) {
        boolean retIsScanner = isMapperScannerConfigurerType(retType);
        boolean retIsPostProcessor = !retIsScanner && isPostProcessorSuperType(retType);
        if (!retIsScanner && !retIsPostProcessor) return;

        List<PsiReturnStatement> returns = SpringStaticEval.directReturnStatements(body);
        if (returns.isEmpty()) return;

        PsiElement navTarget = method.getNameIdentifier() != null ? method.getNameIdentifier() : method;
        String label = "MapperScannerConfigurer @Bean " + method.getName();

        if (returns.size() != 1 || SpringStaticEval.isConditionallyExecuted(returns.get(0), body)) {
            if (retIsScanner || returnsContainType(returns, ProgrammaticMyBatisConfigExtractor::isMapperScannerConfigurerType)) {
                hasSpringConfig[0] = true;
                hasDynamicScan[0] = true;
                mapperScans.add(new SpringMyBatisConfigIndex.MapperScanEntry(
                        Collections.emptySet(), null, null, label, navTarget, module, true, gated));
            }
            return;
        }

        PsiExpression retExpr = PsiUtil.skipParenthesizedExprDown(returns.get(0).getReturnValue());
        if (retExpr == null) return;
        if (retIsPostProcessor && !isMapperScannerConfigurerType(retExpr.getType())) return;

        hasSpringConfig[0] = true;

        PsiVariable targetVar = null;
        if (retExpr instanceof PsiReferenceExpression) {
            PsiElement resolved = ((PsiReferenceExpression) retExpr).resolve();
            if (resolved instanceof PsiLocalVariable
                    && SpringStaticEval.isEffectivelyConstantLocal((PsiLocalVariable) resolved, body)) {
                PsiExpression init = PsiUtil.skipParenthesizedExprDown(((PsiLocalVariable) resolved).getInitializer());
                if (init instanceof PsiNewExpression && isMapperScannerConfigurerType(init.getType())) {
                    targetVar = (PsiLocalVariable) resolved;
                }
            }
        } else if (retExpr instanceof PsiNewExpression && isMapperScannerConfigurerType(retExpr.getType())) {
            // Direct `return new MapperScannerConfigurer();` without basePackage set -> nothing scanned
            return;
        }

        if (targetVar == null
                || SpringStaticEval.isVariableEscapingAsArgument(targetVar, body)
                || SpringStaticEval.isVariableAliased(targetVar, body)) {
            hasDynamicScan[0] = true;
            mapperScans.add(new SpringMyBatisConfigIndex.MapperScanEntry(
                    Collections.emptySet(), null, null, label, navTarget, module, true, gated));
            return;
        }

        String basePackage = null;
        boolean basePackageUncertain = false;
        String annotationClassFqn = null;
        boolean annotationClassUncertain = false;
        String markerInterfaceFqn = null;
        boolean markerInterfaceUncertain = false;

        for (PsiMethodCallExpression call : SpringStaticEval.directMethodCalls(body)) {
            PsiExpression qual = PsiUtil.skipParenthesizedExprDown(call.getMethodExpression().getQualifierExpression());
            if (!(qual instanceof PsiReferenceExpression) || !targetVar.equals(((PsiReferenceExpression) qual).resolve())) {
                continue;
            }
            String name = call.getMethodExpression().getReferenceName();
            if (name == null) continue;
            boolean conditional = SpringStaticEval.isConditionallyExecuted(call, body);
            PsiExpression[] args = call.getArgumentList().getExpressions();

            if ("setBasePackage".equals(name)) {
                if (conditional || args.length != 1) {
                    basePackageUncertain = true;
                } else {
                    SpringStaticEval.StaticResult<String> res = SpringStaticEval.resolveStaticString(
                            args[0], body, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    if (res.uncertain) {
                        basePackageUncertain = true;
                    } else {
                        basePackage = res.value;
                        basePackageUncertain = false;
                    }
                }
            } else if ("setAnnotationClass".equals(name)) {
                if (conditional || args.length != 1) {
                    annotationClassUncertain = true;
                } else {
                    SpringStaticEval.StaticResult<String> res = SpringStaticEval.resolveStaticClassFqn(
                            args[0], body, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    if (res.uncertain) {
                        annotationClassUncertain = true;
                    } else {
                        annotationClassFqn = "java.lang.annotation.Annotation".equals(res.value) ? null : res.value;
                        annotationClassUncertain = false;
                    }
                }
            } else if ("setMarkerInterface".equals(name)) {
                if (conditional || args.length != 1) {
                    markerInterfaceUncertain = true;
                } else {
                    SpringStaticEval.StaticResult<String> res = SpringStaticEval.resolveStaticClassFqn(
                            args[0], body, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    if (res.uncertain) {
                        markerInterfaceUncertain = true;
                    } else {
                        markerInterfaceFqn = "java.lang.Class".equals(res.value) ? null : res.value;
                        markerInterfaceUncertain = false;
                    }
                }
            }
        }

        boolean dynamic = basePackageUncertain || annotationClassUncertain || markerInterfaceUncertain;
        Set<String> pkgs = new LinkedHashSet<>();
        if (!dynamic && basePackage != null) {
            for (String part : SpringMyBatisConfigIndex.splitPackageList(basePackage)) {
                if (SpringStaticEval.containsPlaceholder(part)) {
                    dynamic = true;
                } else if (!part.isEmpty()) {
                    pkgs.add(part);
                }
            }
        }

        if (dynamic) {
            hasDynamicScan[0] = true;
            mapperScans.add(new SpringMyBatisConfigIndex.MapperScanEntry(
                    Collections.emptySet(), null, null, label, navTarget, module, true, gated));
        } else if (!pkgs.isEmpty()) {
            mapperScans.add(new SpringMyBatisConfigIndex.MapperScanEntry(
                    pkgs, annotationClassFqn, markerInterfaceFqn, label, navTarget, module, false, gated));
        }
    }

    // -------------------------------------------------------------------------
    // MapperFactoryBean / SqlSessionTemplate.getMapper @Bean extraction
    // -------------------------------------------------------------------------

    private static void extractMapperFactoryBeanOrTemplate(@NotNull PsiMethod method,
                                                           @NotNull PsiCodeBlock body,
                                                           @Nullable PsiType retType,
                                                           boolean gated,
                                                           @Nullable Module module,
                                                           @NotNull FileDocumentManager fdm,
                                                           @NotNull PsiDocumentManager psiDocManager,
                                                           @NotNull Map<String, List<SpringMyBatisConfigIndex.FactoryBeanEntry>> factoryBeans,
                                                           @NotNull List<SpringMyBatisConfigIndex.DynamicRegistrationEntry> dynamicRegistrations,
                                                           @NotNull Set<VirtualFile> trackedJavaFiles,
                                                           boolean[] hasDynamicScan,
                                                           boolean[] hasSpringConfig) {
        if (retType == null || PsiType.VOID.equals(retType)) return;
        boolean retIsMfb = isMapperFactoryBeanType(retType);
        boolean retIsFactoryBean = !retIsMfb && isFactoryBeanSuperType(retType);
        PsiClass retClass = PsiUtil.resolveClassInType(retType);
        boolean retIsInterface = retClass != null && retClass.isInterface() && !retClass.isAnnotationType();

        List<PsiReturnStatement> returns = SpringStaticEval.directReturnStatements(body);
        if (returns.isEmpty()) return;

        if (returns.size() != 1 || SpringStaticEval.isConditionallyExecuted(returns.get(0), body)) {
            if (retIsMfb || bodyConstructsMapperFactoryBean(body)) {
                hasSpringConfig[0] = true;
                dynamicRegistrations.add(new SpringMyBatisConfigIndex.DynamicRegistrationEntry(module));
                hasDynamicScan[0] = true;
            } else if (retIsInterface && retClass.getQualifiedName() != null
                    && SpringMapperModel.isCandidateMapperInterface(retClass)) {
                hasSpringConfig[0] = true;
                factoryBeans.computeIfAbsent(retClass.getQualifiedName(), k -> new ArrayList<>())
                        .add(new SpringMyBatisConfigIndex.FactoryBeanEntry(
                                retClass.getQualifiedName(), "@Bean " + method.getName(),
                                method.getNameIdentifier() != null ? method.getNameIdentifier() : method,
                                module, true));
            }
            return;
        }

        PsiExpression rawRet = PsiUtil.skipParenthesizedExprDown(returns.get(0).getReturnValue());
        if (rawRet == null) return;
        PsiExpression retExpr = rawRet instanceof PsiTypeCastExpression
                ? PsiUtil.skipParenthesizedExprDown(((PsiTypeCastExpression) rawRet).getOperand())
                : rawRet;
        if (retExpr == null) return;

        PsiElement navTarget = method.getNameIdentifier() != null ? method.getNameIdentifier() : method;

        // Form 1: @Bean returns MapperFactoryBean directly
        if (retIsMfb || (retIsFactoryBean && isMapperFactoryBeanType(retExpr.getType()))) {
            hasSpringConfig[0] = true;
            extractFromMapperFactoryBeanExpr(retExpr, body, null, gated,
                    "MapperFactoryBean @Bean " + method.getName(), navTarget, module,
                    fdm, psiDocManager, factoryBeans, dynamicRegistrations, trackedJavaFiles, hasDynamicScan);
            return;
        }

        // Form 2 / 3: @Bean returns a mapper interface directly via MapperFactoryBean.getObject() or SqlSession.getMapper()
        if (!retIsInterface) return;
        if (retExpr instanceof PsiLiteralExpression && "null".equals(retExpr.getText().trim())) return;

        PsiExpression unwrappedRet = unwrapEffectivelyConstantExpr(retExpr, body);
        if (unwrappedRet instanceof PsiTypeCastExpression) {
            unwrappedRet = PsiUtil.skipParenthesizedExprDown(((PsiTypeCastExpression) unwrappedRet).getOperand());
        }
        if (unwrappedRet instanceof PsiMethodCallExpression) {
            PsiMethodCallExpression retCall = (PsiMethodCallExpression) unwrappedRet;
            String callName = retCall.getMethodExpression().getReferenceName();
            PsiExpression callQual = PsiUtil.skipParenthesizedExprDown(retCall.getMethodExpression().getQualifierExpression());
            if (callQual != null && "getObject".equals(callName) && isMapperFactoryBeanType(callQual.getType())) {
                hasSpringConfig[0] = true;
                extractFromMapperFactoryBeanExpr(callQual, body, retClass, gated,
                        "MapperFactoryBean @Bean " + method.getName(), navTarget, module,
                        fdm, psiDocManager, factoryBeans, dynamicRegistrations, trackedJavaFiles, hasDynamicScan);
                return;
            }
            if (callQual != null && "getMapper".equals(callName) && isSqlSessionType(callQual.getType())) {
                hasSpringConfig[0] = true;
                PsiExpression[] args = retCall.getArgumentList().getExpressions();
                if (args.length != 1) {
                    dynamicRegistrations.add(new SpringMyBatisConfigIndex.DynamicRegistrationEntry(module));
                    hasDynamicScan[0] = true;
                    return;
                }
                SpringStaticEval.StaticResult<String> clsRes = SpringStaticEval.resolveStaticClassFqn(
                        args[0], body, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                if (clsRes.uncertain) {
                    dynamicRegistrations.add(new SpringMyBatisConfigIndex.DynamicRegistrationEntry(module));
                    hasDynamicScan[0] = true;
                    return;
                }
                if (clsRes.value != null && isCompatibleMapperInterface(body.getProject(), module, clsRes.value, retClass)) {
                    String prefix = isSqlSessionTemplateType(callQual.getType()) ? "SqlSessionTemplate" : "SqlSession";
                    factoryBeans.computeIfAbsent(clsRes.value, k -> new ArrayList<>())
                            .add(new SpringMyBatisConfigIndex.FactoryBeanEntry(
                                    clsRes.value, prefix + " @Bean " + method.getName(), navTarget, module, gated));
                }
                return;
            }
        }

        // Conservative fail-closed: a non-test @Bean method directly returning a candidate mapper interface
        // via a custom helper/proxy prevents false-positive missing-registration warnings without claiming a gutter.
        if (retClass.getQualifiedName() != null && SpringMapperModel.isCandidateMapperInterface(retClass)) {
            hasSpringConfig[0] = true;
            factoryBeans.computeIfAbsent(retClass.getQualifiedName(), k -> new ArrayList<>())
                    .add(new SpringMyBatisConfigIndex.FactoryBeanEntry(
                            retClass.getQualifiedName(), "@Bean " + method.getName(), navTarget, module, true));
        }
    }

    private static void extractFromMapperFactoryBeanExpr(@NotNull PsiExpression fbExpr,
                                                         @NotNull PsiCodeBlock body,
                                                         @Nullable PsiClass expectedReturnInterface,
                                                         boolean gated,
                                                         @NotNull String label,
                                                         @NotNull PsiElement navTarget,
                                                         @Nullable Module module,
                                                         @NotNull FileDocumentManager fdm,
                                                         @NotNull PsiDocumentManager psiDocManager,
                                                         @NotNull Map<String, List<SpringMyBatisConfigIndex.FactoryBeanEntry>> factoryBeans,
                                                         @NotNull List<SpringMyBatisConfigIndex.DynamicRegistrationEntry> dynamicRegistrations,
                                                         @NotNull Set<VirtualFile> trackedJavaFiles,
                                                         boolean[] hasDynamicScan) {
        PsiVariable fbVar = null;
        PsiNewExpression ctorExpr = null;

        if (fbExpr instanceof PsiNewExpression && isMapperFactoryBeanType(fbExpr.getType())) {
            ctorExpr = (PsiNewExpression) fbExpr;
        } else if (fbExpr instanceof PsiReferenceExpression) {
            PsiElement resolved = ((PsiReferenceExpression) fbExpr).resolve();
            if (resolved instanceof PsiLocalVariable
                    && SpringStaticEval.isEffectivelyConstantLocal((PsiLocalVariable) resolved, body)) {
                PsiExpression init = PsiUtil.skipParenthesizedExprDown(((PsiLocalVariable) resolved).getInitializer());
                if (init instanceof PsiNewExpression && isMapperFactoryBeanType(init.getType())) {
                    fbVar = (PsiLocalVariable) resolved;
                    ctorExpr = (PsiNewExpression) init;
                }
            }
        }

        if (ctorExpr == null || (fbVar != null
                && (SpringStaticEval.isVariableEscapingAsArgument(fbVar, body)
                    || SpringStaticEval.isVariableAliased(fbVar, body)))) {
            dynamicRegistrations.add(new SpringMyBatisConfigIndex.DynamicRegistrationEntry(module));
            hasDynamicScan[0] = true;
            return;
        }

        String mapperInterfaceFqn = null;
        boolean uncertain = false;

        PsiExpressionList ctorArgsList = ctorExpr.getArgumentList();
        PsiExpression[] ctorArgs = ctorArgsList != null ? ctorArgsList.getExpressions() : PsiExpression.EMPTY_ARRAY;
        if (ctorArgs.length == 1) {
            SpringStaticEval.StaticResult<String> res = SpringStaticEval.resolveStaticClassFqn(
                    ctorArgs[0], body, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
            if (res.uncertain) {
                uncertain = true;
            } else {
                mapperInterfaceFqn = res.value;
            }
        } else if (ctorArgs.length > 1) {
            uncertain = true;
        }

        if (fbVar != null) {
            for (PsiMethodCallExpression call : SpringStaticEval.directMethodCalls(body)) {
                PsiExpression qual = PsiUtil.skipParenthesizedExprDown(call.getMethodExpression().getQualifierExpression());
                if (!(qual instanceof PsiReferenceExpression) || !fbVar.equals(((PsiReferenceExpression) qual).resolve())) {
                    continue;
                }
                if (!"setMapperInterface".equals(call.getMethodExpression().getReferenceName())) continue;
                boolean conditional = SpringStaticEval.isConditionallyExecuted(call, body);
                PsiExpression[] args = call.getArgumentList().getExpressions();
                if (conditional || args.length != 1) {
                    uncertain = true;
                } else {
                    SpringStaticEval.StaticResult<String> res = SpringStaticEval.resolveStaticClassFqn(
                            args[0], body, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    if (res.uncertain) {
                        uncertain = true;
                    } else {
                        mapperInterfaceFqn = res.value;
                        uncertain = false;
                    }
                }
            }
        }

        if (uncertain) {
            dynamicRegistrations.add(new SpringMyBatisConfigIndex.DynamicRegistrationEntry(module));
            hasDynamicScan[0] = true;
            return;
        }

        if (mapperInterfaceFqn != null
                && isCompatibleMapperInterface(body.getProject(), module, mapperInterfaceFqn, expectedReturnInterface)) {
            factoryBeans.computeIfAbsent(mapperInterfaceFqn, k -> new ArrayList<>())
                    .add(new SpringMyBatisConfigIndex.FactoryBeanEntry(
                            mapperInterfaceFqn, label, navTarget, module, gated));
        }
    }

    private static boolean isCompatibleMapperInterface(@NotNull Project project,
                                                       @Nullable Module module,
                                                       @NotNull String fqn,
                                                       @Nullable PsiClass expectedReturnInterface) {
        GlobalSearchScope scope = module != null && !module.isDisposed()
                ? GlobalSearchScope.moduleWithDependenciesAndLibrariesScope(module, true)
                : GlobalSearchScope.allScope(project);
        PsiClass resolved = JavaPsiFacade.getInstance(project).findClass(fqn, scope);
        if (resolved == null || !resolved.isInterface() || resolved.isAnnotationType()) {
            return false;
        }
        if (expectedReturnInterface == null) return true;
        String expectedFqn = expectedReturnInterface.getQualifiedName();
        return expectedFqn != null && (expectedFqn.equals(fqn) || InheritanceUtil.isInheritor(resolved, expectedFqn));
    }

    // -------------------------------------------------------------------------
    // Shared helpers
    // -------------------------------------------------------------------------

    @Nullable
    private static PsiExpression resolveSingleUnconditionalReturn(@NotNull PsiCodeBlock body) {
        List<PsiReturnStatement> returns = SpringStaticEval.directReturnStatements(body);
        if (returns.size() != 1) return null;
        PsiReturnStatement single = returns.get(0);
        if (SpringStaticEval.isConditionallyExecuted(single, body)) return null;
        return single.getReturnValue();
    }

    @Nullable
    private static PsiExpression unwrapEffectivelyConstantExpr(@Nullable PsiExpression raw, @NotNull PsiElement scopeRoot) {
        PsiExpression cur = PsiUtil.skipParenthesizedExprDown(raw);
        Set<PsiElement> visited = new HashSet<>();
        while (cur instanceof PsiReferenceExpression) {
            PsiElement target = ((PsiReferenceExpression) cur).resolve();
            if (!(target instanceof PsiLocalVariable) || !visited.add(target)) break;
            PsiLocalVariable local = (PsiLocalVariable) target;
            if (local.getInitializer() == null || !SpringStaticEval.isEffectivelyConstantLocal(local, scopeRoot)) {
                break;
            }
            cur = PsiUtil.skipParenthesizedExprDown(local.getInitializer());
        }
        return cur;
    }

    private static void recordVariableIfRef(@Nullable PsiExpression expr,
                                            @NotNull PsiElement scopeRoot,
                                            @NotNull Set<PsiElement> out) {
        PsiExpression cur = PsiUtil.skipParenthesizedExprDown(expr);
        if (cur instanceof PsiReferenceExpression) {
            PsiElement resolved = ((PsiReferenceExpression) cur).resolve();
            if (resolved instanceof PsiParameter) {
                out.add(resolved);
            } else if (resolved instanceof PsiLocalVariable
                    && SpringStaticEval.isEffectivelyConstantLocal((PsiLocalVariable) resolved, scopeRoot)) {
                out.add(resolved);
            }
        }
    }

    private static boolean isExprInConnectedSet(@Nullable PsiExpression expr,
                                                @NotNull Set<PsiElement> connected,
                                                @NotNull PsiElement scopeRoot) {
        PsiExpression cur = PsiUtil.skipParenthesizedExprDown(expr);
        if (!(cur instanceof PsiReferenceExpression)) return false;
        PsiElement resolved = ((PsiReferenceExpression) cur).resolve();
        if (resolved == null) return false;
        if (connected.contains(resolved)) return true;
        if (resolved instanceof PsiLocalVariable
                && SpringStaticEval.isEffectivelyConstantLocal((PsiLocalVariable) resolved, scopeRoot)) {
            PsiExpression init = PsiUtil.skipParenthesizedExprDown(((PsiLocalVariable) resolved).getInitializer());
            if (init instanceof PsiReferenceExpression) {
                return connected.contains(((PsiReferenceExpression) init).resolve());
            }
        }
        return false;
    }

    private static boolean isPostProcessorSuperType(@Nullable PsiType type) {
        if (type == null) return false;
        String canonical = type.getCanonicalText();
        return BDRPP_IFACE.equals(canonical) || BFPP_IFACE.equals(canonical);
    }

    private static boolean isFactoryBeanSuperType(@Nullable PsiType type) {
        if (type == null) return false;
        PsiClass cls = PsiUtil.resolveClassInType(type);
        return cls != null && FACTORY_BEAN_IFACE.equals(cls.getQualifiedName());
    }

    private static boolean returnsContainType(@NotNull List<PsiReturnStatement> returns,
                                              @NotNull java.util.function.Predicate<PsiType> predicate) {
        for (PsiReturnStatement ret : returns) {
            PsiExpression val = ret.getReturnValue();
            if (val != null && predicate.test(val.getType())) return true;
        }
        return false;
    }

    private static boolean bodyConstructsMapperFactoryBean(@NotNull PsiCodeBlock body) {
        for (PsiNewExpression expr : PsiTreeUtil.findChildrenOfType(body, PsiNewExpression.class)) {
            if (isMapperFactoryBeanType(expr.getType())) return true;
        }
        return false;
    }

    @Nullable
    private static PsiType resolveReceiverType(@NotNull PsiMethodCallExpression call) {
        PsiExpression qualifier = call.getMethodExpression().getQualifierExpression();
        if (qualifier != null) {
            return qualifier.getType();
        }
        PsiClass enclosing = PsiTreeUtil.getParentOfType(call, PsiClass.class);
        if (enclosing != null) {
            return JavaPsiFacade.getElementFactory(call.getProject()).createType(enclosing);
        }
        return null;
    }

    @NotNull
    private static Object resolveReceiverKey(@NotNull PsiMethodCallExpression call) {
        PsiExpression qualifier = PsiUtil.skipParenthesizedExprDown(call.getMethodExpression().getQualifierExpression());
        if (qualifier == null || qualifier instanceof PsiThisExpression) {
            PsiClass enclosing = PsiTreeUtil.getParentOfType(call, PsiClass.class);
            return enclosing != null ? enclosing : call;
        }
        if (qualifier instanceof PsiReferenceExpression) {
            PsiElement target = ((PsiReferenceExpression) qualifier).resolve();
            if (target instanceof PsiVariable) {
                return target;
            }
        }
        return call;
    }
}
