package org.mybatis.openhelper.spring;

import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ModuleRootManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.searches.ReferencesSearch;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PsiUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.navigation.MapperXmlSupport;

import java.util.*;

/**
 * Semantic model for Spring / Spring Boot mapper bean registration, dependency injection sites,
 * and MyBatis-Plus {@code BaseMapper} / global configuration recognition.
 * Strictly Community Edition compatible (zero Ultimate Spring SDK dependencies).
 */
public final class SpringMapperModel {
    public static final String MAPPER_ANNOTATION = "org.apache.ibatis.annotations.Mapper";

    public static final Set<String> MYBATIS_PLUS_BASE_MAPPERS = Set.of(
            "com.baomidou.mybatisplus.core.mapper.BaseMapper",
            "com.baomidou.mybatisplus.mapper.BaseMapper",
            "com.github.yulichang.base.MPJBaseMapper"
    );

    public static final Set<String> MYBATIS_PLUS_PAGE_TYPES = Set.of(
            "com.baomidou.mybatisplus.core.metadata.IPage",
            "com.baomidou.mybatisplus.extension.plugins.pagination.Page",
            "com.baomidou.mybatisplus.plugins.Page"
    );

    public static final Set<String> MYBATIS_PLUS_WRAPPER_TYPES = Set.of(
            "com.baomidou.mybatisplus.core.conditions.Wrapper",
            "com.baomidou.mybatisplus.core.conditions.AbstractWrapper",
            "com.baomidou.mybatisplus.core.conditions.query.QueryWrapper",
            "com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper",
            "com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper",
            "com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper"
    );

    private static final Set<String> INJECTION_ANNOTATIONS = Set.of(
            "org.springframework.beans.factory.annotation.Autowired",
            "javax.annotation.Resource",
            "jakarta.annotation.Resource",
            "javax.inject.Inject",
            "jakarta.inject.Inject"
    );

    private static final Set<String> SPRING_STEREOTYPES = Set.of(
            "org.springframework.stereotype.Component",
            "org.springframework.stereotype.Service",
            "org.springframework.stereotype.Repository",
            "org.springframework.stereotype.Controller",
            "org.springframework.web.bind.annotation.RestController",
            "org.springframework.context.annotation.Configuration",
            "org.springframework.boot.autoconfigure.SpringBootApplication"
    );

    private static final Set<String> MAPPER_SPRING_STEREOTYPES = Set.of(
            "org.springframework.stereotype.Repository",
            "org.springframework.stereotype.Component"
    );

    private static final Set<String> LOMBOK_CONSTRUCTOR_ANNOTATIONS = Set.of(
            "lombok.RequiredArgsConstructor",
            "lombok.AllArgsConstructor"
    );

    private static final Set<String> OPTIONAL_WRAPPER_TYPES = Set.of(
            "java.util.Optional",
            "org.springframework.beans.factory.ObjectProvider",
            "javax.inject.Provider",
            "jakarta.inject.Provider"
    );

    public static final class MapperRegistration {
        public enum Kind {
            MAPPER_ANNOTATION,
            MAPPER_SCAN,
            MAPPER_SCANNER_CONFIGURER,
            MAPPER_FACTORY_BEAN,
            SPRING_STEREOTYPE
        }

        public final Kind kind;
        public final String description;
        public final @Nullable PsiElement navigationTarget;

        public MapperRegistration(@NotNull Kind kind,
                                  @NotNull String description,
                                  @Nullable PsiElement navigationTarget) {
            this.kind = kind;
            this.description = description;
            this.navigationTarget = navigationTarget;
        }
    }

    private SpringMapperModel() {}

    public static boolean isMyBatisPlusMapper(@Nullable PsiClass cls) {
        if (cls == null || !cls.isInterface() || cls.isAnnotationType()) return false;
        String qn = cls.getQualifiedName();
        if (qn != null && MYBATIS_PLUS_BASE_MAPPERS.contains(qn)) return false;
        for (String baseFqn : MYBATIS_PLUS_BASE_MAPPERS) {
            if (InheritanceUtil.isInheritor(cls, baseFqn)) {
                return true;
            }
        }
        return false;
    }

    public static boolean isMyBatisPlusPageType(@Nullable PsiType type) {
        if (type == null) return false;
        for (String fqn : MYBATIS_PLUS_PAGE_TYPES) {
            if (InheritanceUtil.isInheritor(type, fqn)) return true;
        }
        return false;
    }

    public static boolean isMyBatisPlusWrapperType(@Nullable PsiType type) {
        if (type == null) return false;
        for (String fqn : MYBATIS_PLUS_WRAPPER_TYPES) {
            if (InheritanceUtil.isInheritor(type, fqn)) return true;
        }
        return false;
    }

    /**
     * Returns whether an interface is a recognizable MyBatis / MyBatis-Plus mapper
     * (via {@code @Mapper}, XML mapper file, SQL annotations, {@code BaseMapper}, or Spring registration).
     */
    public static boolean isCandidateMapperInterface(@Nullable PsiClass cls) {
        if (cls == null || !MapperXmlSupport.isMappableInterface(cls)) return false;
        String qn = cls.getQualifiedName();
        if (qn == null) return false;
        if (cls.getAnnotation(MAPPER_ANNOTATION) != null) return true;
        if (isMyBatisPlusMapper(cls)) return true;
        if (!MapperXmlSupport.mapperRoots(cls.getProject(), qn).isEmpty()) return true;
        for (PsiMethod m : cls.getMethods()) {
            if (MapperXmlSupport.hasSqlAnnotation(m)) return true;
        }
        return false;
    }

    public static boolean isSpringManagedMapper(@Nullable PsiClass cls) {
        return isSpringManagedMapper(cls, null);
    }

    public static boolean isSpringManagedMapper(@Nullable PsiClass cls, @Nullable PsiElement injectionContext) {
        return !findRegistrations(cls, injectionContext).isEmpty();
    }

    @NotNull
    public static List<MapperRegistration> findRegistrations(@Nullable PsiClass mapperInterface) {
        return findRegistrations(mapperInterface, null);
    }

    @NotNull
    public static List<MapperRegistration> findRegistrations(@Nullable PsiClass mapperInterface,
                                                             @Nullable PsiElement injectionContext) {
        if (mapperInterface == null || !mapperInterface.isInterface() || mapperInterface.isAnnotationType()) {
            return Collections.emptyList();
        }
        String fqn = mapperInterface.getQualifiedName();
        if (fqn == null) return Collections.emptyList();

        List<MapperRegistration> regs = new ArrayList<>();

        // 1. @org.apache.ibatis.annotations.Mapper
        PsiAnnotation mapperAnn = mapperInterface.getAnnotation(MAPPER_ANNOTATION);
        if (mapperAnn != null) {
            regs.add(new MapperRegistration(MapperRegistration.Kind.MAPPER_ANNOTATION, "@Mapper", mapperAnn));
        }

        // 2. @MapperScan / <mybatis:scan> / MapperScannerConfigurer
        Project project = mapperInterface.getProject();
        SpringMyBatisConfigIndex.ConfigSnapshot config = SpringMyBatisConfigIndex.getConfig(project);
        String pkg = packageOf(mapperInterface);
        Module mapperModule = ModuleUtilCore.findModuleForPsiElement(mapperInterface);
        Module contextModule = injectionContext != null
                ? ModuleUtilCore.findModuleForPsiElement(injectionContext)
                : null;

        for (SpringMyBatisConfigIndex.MapperScanEntry scan : config.mapperScans) {
            if (scan.conditional) continue;
            if (!isConfigVisibleForMapper(scan.sourceModule, mapperModule, contextModule)) continue;
            if (!matchesAnyPackage(scan.basePackages, pkg)) continue;
            if (!matchesScanFilter(mapperInterface, scan)) continue;
            MapperRegistration.Kind kind = (scan.sourceLabel.startsWith("@MapperScan")
                    || scan.sourceLabel.startsWith("<mybatis:scan>"))
                    ? MapperRegistration.Kind.MAPPER_SCAN
                    : MapperRegistration.Kind.MAPPER_SCANNER_CONFIGURER;
            regs.add(new MapperRegistration(kind, scan.sourceLabel, scan.sourceElement));
        }

        // 3. Spring XML / @Bean MapperFactoryBean (and SqlSession/SqlSessionTemplate.getMapper)
        List<SpringMyBatisConfigIndex.FactoryBeanEntry> fbEntries = config.factoryBeansByFqn.get(fqn);
        if (fbEntries != null) {
            for (SpringMyBatisConfigIndex.FactoryBeanEntry entry : fbEntries) {
                if (entry.conditional) continue;
                if (!isConfigVisibleForMapper(entry.sourceModule, mapperModule, contextModule)) continue;
                regs.add(new MapperRegistration(
                        MapperRegistration.Kind.MAPPER_FACTORY_BEAN,
                        entry.sourceLabel,
                        entry.sourceElement
                ));
            }
        }

        // 4. @Repository / @Component directly on mapper interface (only when already registered via MyBatis/MP
        // or explicitly annotated as a Spring bean stereotype)
        if (regs.isEmpty()) {
            for (String stereotype : MAPPER_SPRING_STEREOTYPES) {
                PsiAnnotation ann = mapperInterface.getAnnotation(stereotype);
                if (ann != null && isCandidateMapperInterface(mapperInterface)) {
                    String shortName = stereotype.substring(stereotype.lastIndexOf('.') + 1);
                    regs.add(new MapperRegistration(
                            MapperRegistration.Kind.SPRING_STEREOTYPE,
                            "@" + shortName,
                            ann
                    ));
                }
            }
        }

        return regs;
    }

    /**
     * Returns whether a mapper interface may be satisfied at runtime by a dynamic placeholder,
     * an uncommitted config edit, or a profile/conditional-gated registration visible in its module.
     * Used by {@link SpringMapperInjectionInspection} to fail closed without false-positive warnings.
     */
    public static boolean hasPossibleConditionalOrDynamicRegistration(@Nullable PsiClass mapperInterface) {
        return hasPossibleConditionalOrDynamicRegistration(mapperInterface, null);
    }

    public static boolean hasPossibleConditionalOrDynamicRegistration(@Nullable PsiClass mapperInterface,
                                                                      @Nullable PsiElement injectionContext) {
        if (mapperInterface == null || !mapperInterface.isInterface() || mapperInterface.isAnnotationType()) {
            return false;
        }
        String fqn = mapperInterface.getQualifiedName();
        if (fqn == null) return false;

        Project project = mapperInterface.getProject();
        SpringMyBatisConfigIndex.ConfigSnapshot config = SpringMyBatisConfigIndex.getConfig(project);
        Module mapperModule = ModuleUtilCore.findModuleForPsiElement(mapperInterface);
        Module contextModule = injectionContext != null
                ? ModuleUtilCore.findModuleForPsiElement(injectionContext)
                : null;
        String pkg = packageOf(mapperInterface);

        for (SpringMyBatisConfigIndex.DynamicRegistrationEntry dyn : config.dynamicRegistrations) {
            if (isConfigVisibleForMapper(dyn.sourceModule, mapperModule, contextModule)) {
                return true;
            }
        }

        for (SpringMyBatisConfigIndex.MapperScanEntry scan : config.mapperScans) {
            if (!isConfigVisibleForMapper(scan.sourceModule, mapperModule, contextModule)) continue;
            if (scan.hasDynamicPlaceholder) return true;
            if (scan.conditional) {
                if (scan.basePackages.isEmpty()) return true;
                if (matchesAnyPackage(scan.basePackages, pkg) && matchesScanFilter(mapperInterface, scan)) {
                    return true;
                }
            }
        }

        List<SpringMyBatisConfigIndex.FactoryBeanEntry> fbEntries = config.factoryBeansByFqn.get(fqn);
        if (fbEntries != null) {
            for (SpringMyBatisConfigIndex.FactoryBeanEntry entry : fbEntries) {
                if (entry.conditional && isConfigVisibleForMapper(entry.sourceModule, mapperModule, contextModule)) {
                    return true;
                }
            }
        }
        return hasDirectMapperBeanMethod(mapperInterface, mapperModule, contextModule);
    }

    private static boolean hasDirectMapperBeanMethod(@NotNull PsiClass mapperInterface,
                                                     @Nullable Module mapperModule,
                                                     @Nullable Module contextModule) {
        Project project = mapperInterface.getProject();
        String targetFqn = mapperInterface.getQualifiedName();
        if (targetFqn == null) return false;
        boolean[] found = {false};
        ReferencesSearch.search(mapperInterface, GlobalSearchScope.projectScope(project)).forEach(ref -> {
            PsiElement el = ref.getElement();
            PsiElement parent = el.getParent();
            if (!(parent instanceof PsiTypeElement) || !(parent.getParent() instanceof PsiMethod)) {
                return true;
            }
            PsiMethod method = (PsiMethod) parent.getParent();
            if (method.getReturnTypeElement() != parent) return true;
            if (SpringStaticEval.isTestMethod(method)) return true;
            if (!SpringStaticEval.hasAnnotationOrMeta(method, SpringStaticEval.BEAN_ANNOTATION)) return true;
            PsiClass retCls = PsiUtil.resolveClassInType(method.getReturnType());
            if (retCls == null || !targetFqn.equals(retCls.getQualifiedName())) return true;
            Module beanModule = ModuleUtilCore.findModuleForPsiElement(method);
            if (!isConfigVisibleForMapper(beanModule, mapperModule, contextModule)) return true;
            PsiCodeBlock body = method.getBody();
            if (body != null) {
                List<PsiReturnStatement> rets = SpringStaticEval.directReturnStatements(body);
                if (rets.size() == 1) {
                    PsiExpression val = PsiUtil.skipParenthesizedExprDown(rets.get(0).getReturnValue());
                    if (val instanceof PsiLiteralExpression && "null".equals(val.getText().trim())) {
                        return true;
                    }
                }
            }
            found[0] = true;
            return false;
        });
        return found[0];
    }

    /**
     * Matches MyBatis-Spring {@code ClassPathMapperScanner#registerFilters()} semantics:
     * <ul>
     *   <li>If neither {@code annotationClass} nor {@code markerInterface} is set, all interfaces match.</li>
     *   <li>{@code annotationClass} matches direct or meta-annotations ({@code AnnotationTypeFilter}).</li>
     *   <li>{@code markerInterface} matches sub-interfaces only, excluding the marker interface itself.</li>
     *   <li>When both are set, either include filter matches (OR semantics).</li>
     * </ul>
     */
    private static boolean matchesScanFilter(@NotNull PsiClass mapperInterface,
                                             @NotNull SpringMyBatisConfigIndex.MapperScanEntry scan) {
        if (scan.annotationClassFqn == null && scan.markerInterfaceFqn == null) {
            return true;
        }
        boolean matchesAnn = scan.annotationClassFqn != null
                && SpringStaticEval.hasAnnotationOrMeta(mapperInterface, scan.annotationClassFqn);
        boolean matchesMarker = scan.markerInterfaceFqn != null
                && !scan.markerInterfaceFqn.equals(mapperInterface.getQualifiedName())
                && InheritanceUtil.isInheritor(mapperInterface, scan.markerInterfaceFqn);
        return matchesAnn || matchesMarker;
    }

    private static boolean isConfigVisibleForMapper(@Nullable Module configModule,
                                                    @Nullable Module mapperModule,
                                                    @Nullable Module contextModule) {
        if (configModule == null || configModule.isDisposed()) {
            return true;
        }
        if (mapperModule != null && !areModulesRelated(configModule, mapperModule)) {
            return false;
        }
        if (contextModule != null && !areModulesRelated(configModule, contextModule)) {
            return false;
        }
        return true;
    }

    /**
     * Checks whether a field or parameter is a Spring dependency-injection target.
     */
    public static boolean isSpringInjectionSite(@Nullable PsiVariable variable) {
        if (variable == null) return false;
        if (variable instanceof PsiField) {
            PsiField field = (PsiField) variable;
            if (field.hasModifierProperty(PsiModifier.STATIC)) return false;
            if (hasAnyAnnotation(field, INJECTION_ANNOTATIONS)) return true;
            // Lombok @RequiredArgsConstructor / @AllArgsConstructor on Spring stereotype class
            PsiClass owner = field.getContainingClass();
            if (owner != null && isSpringComponentClass(owner) && hasAnyAnnotation(owner, LOMBOK_CONSTRUCTOR_ANNOTATIONS)) {
                if (field.hasModifierProperty(PsiModifier.FINAL) && field.hasInitializer()) {
                    return false;
                }
                if (field.hasModifierProperty(PsiModifier.FINAL) || owner.getAnnotation("lombok.AllArgsConstructor") != null) {
                    return true;
                }
            }
            return false;
        }
        if (variable instanceof PsiParameter) {
            PsiParameter param = (PsiParameter) variable;
            PsiElement scope = param.getDeclarationScope();
            if (!(scope instanceof PsiMethod)) return false;
            PsiMethod method = (PsiMethod) scope;
            if (hasAnyAnnotation(method, INJECTION_ANNOTATIONS)) return true;
            if (method.isConstructor()) {
                PsiClass owner = method.getContainingClass();
                if (owner != null && isSpringComponentClass(owner) && owner.getConstructors().length == 1) {
                    return true;
                }
            }
            return false;
        }
        return false;
    }

    public static boolean isOptionalInjection(@NotNull PsiVariable variable) {
        PsiType type = variable.getType();
        PsiClass raw = PsiUtil.resolveClassInType(type);
        if (raw != null && raw.getQualifiedName() != null && OPTIONAL_WRAPPER_TYPES.contains(raw.getQualifiedName())) {
            return true;
        }
        if (hasAutowiredRequiredFalse(variable)) return true;
        if (variable instanceof PsiParameter) {
            PsiElement scope = ((PsiParameter) variable).getDeclarationScope();
            if (scope instanceof PsiModifierListOwner && hasAutowiredRequiredFalse((PsiModifierListOwner) scope)) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    public static PsiClass resolveInjectedMapperType(@NotNull PsiVariable variable) {
        PsiType type = variable.getType();
        PsiClass cls = PsiUtil.resolveClassInType(type);
        if (cls == null) return null;
        if (cls.getQualifiedName() != null && OPTIONAL_WRAPPER_TYPES.contains(cls.getQualifiedName())) {
            PsiType unwrapped = PsiUtil.substituteTypeParameter(type, cls.getQualifiedName(), 0, false);
            cls = PsiUtil.resolveClassInType(unwrapped);
        }
        return isCandidateMapperInterface(cls) ? cls : null;
    }

    public static boolean isSpringComponentClass(@Nullable PsiClass cls) {
        if (cls == null || cls.isInterface() || cls.isAnnotationType()) return false;
        if (hasAnyAnnotation(cls, SPRING_STEREOTYPES)) return true;
        // Meta-annotations (one level, e.g. custom stereotype annotated with @Component)
        for (PsiAnnotation ann : cls.getAnnotations()) {
            PsiClass annType = ann.resolveAnnotationType();
            if (annType != null && hasAnyAnnotation(annType, SPRING_STEREOTYPES)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Resolves configured MyBatis-Plus {@code table-prefix} values applicable to an entity class,
     * preferring entries from the entity's own module or modules depending on it.
     */
    @NotNull
    public static List<String> tablePrefixesForEntity(@NotNull PsiClass entityClass) {
        Project project = entityClass.getProject();
        SpringMyBatisConfigIndex.ConfigSnapshot config = SpringMyBatisConfigIndex.getConfig(project);
        if (config.tablePrefixes.isEmpty()) return Collections.emptyList();

        PsiFile file = entityClass.getContainingFile();
        VirtualFile vf = file != null ? file.getVirtualFile() : null;
        Module entityModule = ModuleUtilCore.findModuleForPsiElement(entityClass);

        Set<String> result = new LinkedHashSet<>();
        if (entityModule != null) {
            List<String> own = config.tablePrefixesByModule.get(entityModule);
            if (own != null) result.addAll(own);
        }
        for (Map.Entry<Module, List<String>> entry : config.tablePrefixesByModule.entrySet()) {
            if (isVisibleFromModule(entry.getKey(), vf)) {
                result.addAll(entry.getValue());
            }
        }
        if (result.isEmpty()) {
            result.addAll(config.tablePrefixes);
        }
        return new ArrayList<>(result);
    }

    /**
     * Extracts a concrete relative directory path (e.g. {@code ["mapper"]}) under resources root
     * from {@code mybatis.mapper-locations} / {@code mybatis-plus.mapper-locations} when unambiguous.
     */
    @Nullable
    public static List<String> resolveConfiguredMapperSubDir(@NotNull PsiClass mapperClass) {
        Project project = mapperClass.getProject();
        SpringMyBatisConfigIndex.ConfigSnapshot config = SpringMyBatisConfigIndex.getConfig(project);
        if (config.mapperLocations.isEmpty()) return null;

        PsiFile file = mapperClass.getContainingFile();
        VirtualFile vf = file != null ? file.getVirtualFile() : null;
        Set<List<String>> dirs = new LinkedHashSet<>();
        for (SpringMyBatisConfigIndex.MapperLocationEntry loc : config.mapperLocations) {
            if (!isVisibleFromModule(loc.sourceModule, vf)) continue;
            List<String> parsed = parseClasspathDirectoryPrefix(loc.pattern);
            if (parsed != null) dirs.add(parsed);
        }
        return dirs.size() == 1 ? dirs.iterator().next() : null;
    }

    @Nullable
    static List<String> parseClasspathDirectoryPrefix(@NotNull String rawPattern) {
        String p = rawPattern.trim();
        if (p.startsWith("classpath*:")) {
            p = p.substring("classpath*:".length());
        } else if (p.startsWith("classpath:")) {
            p = p.substring("classpath:".length());
        } else {
            return null;
        }
        while (p.startsWith("/")) p = p.substring(1);
        if (p.isEmpty()) return null;

        String[] segments = p.split("/");
        List<String> concrete = new ArrayList<>();
        for (String seg : segments) {
            if (seg.isEmpty() || seg.contains("*") || seg.contains("?") || seg.endsWith(".xml")) {
                break;
            }
            if (seg.equals(".") || seg.equals("..")) return null;
            concrete.add(seg);
        }
        return concrete.isEmpty() ? null : concrete;
    }

    public static boolean matchesAnyPackage(@NotNull Collection<String> patterns, @NotNull String pkg) {
        for (String pattern : patterns) {
            if (matchPackagePattern(pattern, pkg)) return true;
        }
        return false;
    }

    /**
     * Matches a Java package name against a MyBatis-Spring / Spring Boot package pattern.
     * Supports exact prefix ({@code com.demo.mapper} matches {@code com.demo.mapper} and subpackages)
     * as well as Ant-style wildcards ({@code *}, {@code **}).
     */
    public static boolean matchPackagePattern(@NotNull String pattern, @NotNull String pkg) {
        String normPat = pattern.trim().replace('/', '.');
        while (normPat.endsWith(".")) normPat = normPat.substring(0, normPat.length() - 1);
        if (normPat.isEmpty()) return false;
        if (!normPat.contains("*")) {
            return pkg.equals(normPat) || pkg.startsWith(normPat + ".");
        }
        String[] patParts = normPat.split("\\.");
        String[] pkgParts = pkg.isEmpty() ? new String[0] : pkg.split("\\.");
        return matchSegments(patParts, 0, pkgParts, 0);
    }

    private static boolean matchSegments(String[] pat, int pi, String[] pkg, int qi) {
        if (pi == pat.length) {
            // Matching the pattern prefix also matches all subpackages
            return true;
        }
        String token = pat[pi];
        if ("**".equals(token)) {
            if (matchSegments(pat, pi + 1, pkg, qi)) return true;
            return qi < pkg.length && matchSegments(pat, pi, pkg, qi + 1);
        }
        if (qi >= pkg.length) return false;
        if (!matchWildcardSegment(token, pkg[qi])) return false;
        return matchSegments(pat, pi + 1, pkg, qi + 1);
    }

    private static boolean matchWildcardSegment(String pattern, String value) {
        if ("*".equals(pattern)) return true;
        if (!pattern.contains("*")) return pattern.equals(value);
        String regex = "\\Q" + pattern.replace("*", "\\E.*\\Q") + "\\E";
        return value.matches(regex);
    }

    public static boolean isVisibleFromModule(@Nullable Module configModule, @Nullable VirtualFile targetFile) {
        if (configModule == null || targetFile == null || configModule.isDisposed()) {
            return true;
        }
        GlobalSearchScope scope = GlobalSearchScope.moduleWithDependenciesScope(configModule);
        return scope.contains(targetFile);
    }

    public static boolean moduleDependsOn(@NotNull Module source, @NotNull Module target) {
        if (source.equals(target)) return true;
        if (source.isDisposed() || target.isDisposed()) return false;
        Set<Module> visited = new HashSet<>();
        Deque<Module> queue = new ArrayDeque<>();
        queue.add(source);
        visited.add(source);
        while (!queue.isEmpty()) {
            Module cur = queue.poll();
            if (cur.isDisposed()) continue;
            for (Module dep : ModuleRootManager.getInstance(cur).getDependencies()) {
                if (dep.equals(target)) return true;
                if (visited.add(dep)) queue.add(dep);
            }
        }
        return false;
    }

    public static boolean areModulesRelated(@Nullable Module a, @Nullable Module b) {
        if (a == null || b == null || a.isDisposed() || b.isDisposed()) {
            return true;
        }
        return moduleDependsOn(a, b) || moduleDependsOn(b, a);
    }

    @NotNull
    private static String packageOf(@NotNull PsiClass cls) {
        PsiFile file = cls.getContainingFile();
        if (file instanceof PsiJavaFile) {
            return ((PsiJavaFile) file).getPackageName();
        }
        String qn = cls.getQualifiedName();
        if (qn == null) return "";
        int dot = qn.lastIndexOf('.');
        return dot > 0 ? qn.substring(0, dot) : "";
    }

    private static boolean hasAnyAnnotation(@NotNull PsiModifierListOwner owner, @NotNull Set<String> fqns) {
        for (PsiAnnotation ann : owner.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (qn != null && fqns.contains(qn)) return true;
        }
        return false;
    }

    private static boolean hasAutowiredRequiredFalse(@NotNull PsiModifierListOwner owner) {
        PsiAnnotation autowired = owner.getAnnotation("org.springframework.beans.factory.annotation.Autowired");
        if (autowired == null) return false;
        PsiAnnotationMemberValue req = autowired.findDeclaredAttributeValue("required");
        if (req == null) return false;
        Object evaluated = JavaPsiFacade.getInstance(owner.getProject())
                .getConstantEvaluationHelper().computeConstantExpression(req);
        return Boolean.FALSE.equals(evaluated);
    }
}
