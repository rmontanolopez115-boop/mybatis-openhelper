package org.mybatis.openhelper.navigation;

import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleManager;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectRootModificationTracker;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.searches.AnnotatedElementsSearch;
import com.intellij.psi.util.CachedValue;
import com.intellij.psi.util.CachedValueProvider;
import com.intellij.psi.util.CachedValuesManager;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PsiModificationTracker;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.spring.SpringMapperModel;
import org.mybatis.openhelper.spring.SpringMyBatisConfigIndex;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

final class TypeAliases {
    static final String ALIAS_ANNOTATION = "org.apache.ibatis.type.Alias";

    static final class Entry {
        final String displayName;
        final Set<PsiClass> targets = new LinkedHashSet<>();

        Entry(String displayName) {
            this.displayName = displayName;
        }
    }

    private static final class RegistryCache {
        volatile Map<String, Entry> projectWide;
        final ConcurrentHashMap<Module, Map<String, Entry>> perModule = new ConcurrentHashMap<>();
    }

    private static final Key<CachedValue<RegistryCache>> CACHE = Key.create("mybatis.openhelper.typeAliases");

    // Standard MyBatis built-in reference type aliases (case-insensitive).
    static final Map<String, String> BUILTIN;

    static {
        Map<String, String> map = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        map.put("string", "java.lang.String");
        map.put("byte", "java.lang.Byte");
        map.put("long", "java.lang.Long");
        map.put("short", "java.lang.Short");
        map.put("int", "java.lang.Integer");
        map.put("integer", "java.lang.Integer");
        map.put("double", "java.lang.Double");
        map.put("float", "java.lang.Float");
        map.put("boolean", "java.lang.Boolean");
        map.put("decimal", "java.math.BigDecimal");
        map.put("bigdecimal", "java.math.BigDecimal");
        map.put("biginteger", "java.math.BigInteger");
        map.put("object", "java.lang.Object");
        map.put("date", "java.util.Date");
        map.put("map", "java.util.Map");
        map.put("hashmap", "java.util.HashMap");
        map.put("list", "java.util.List");
        map.put("arraylist", "java.util.ArrayList");
        map.put("collection", "java.util.Collection");
        map.put("iterator", "java.util.Iterator");
        BUILTIN = Collections.unmodifiableMap(map);
    }

    private TypeAliases() {}

    static Map<String, Entry> userAliases(Project project) {
        return userAliases(project, null);
    }

    static Map<String, Entry> userAliases(Project project, @Nullable PsiElement context) {
        if (DumbService.isDumb(project)) return Collections.emptyMap();
        RegistryCache cache = CachedValuesManager.getManager(project).getCachedValue(project, CACHE,
                () -> CachedValueProvider.Result.create(new RegistryCache(),
                        PsiModificationTracker.MODIFICATION_COUNT,
                        VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
                        ProjectRootModificationTracker.getInstance(project),
                        SpringMyBatisConfigIndex.captureLiveConfigTracker(project)), false);

        Module ctxModule = resolveContextModule(project, context);
        if (ctxModule == null) {
            Map<String, Entry> wide = cache.projectWide;
            if (wide == null) {
                wide = buildRegistry(project, null);
                cache.projectWide = wide;
            }
            return wide;
        }
        return cache.perModule.computeIfAbsent(ctxModule, m -> buildRegistry(project, m));
    }

    static List<PsiClass> resolveClasses(Project project, String raw, boolean allowAliases) {
        return resolveClasses(project, null, raw, allowAliases);
    }

    static List<PsiClass> resolveClasses(Project project, @Nullable PsiElement context, String raw, boolean allowAliases) {
        if (raw == null || raw.isBlank() || raw.contains("${") || raw.contains("#{") || raw.contains("[")) {
            return Collections.emptyList();
        }
        String name = raw.trim();
        if (allowAliases) {
            Entry entry = userAliases(project, context).get(name);
            if (entry != null && !entry.targets.isEmpty()) {
                return new ArrayList<>(entry.targets);
            }
        }
        Module ctxModule = resolveContextModule(project, context);
        List<PsiClass> direct = findByFqn(project, ctxModule, name);
        if (!direct.isEmpty()) return direct;

        if (allowAliases) {
            String builtinFqn = BUILTIN.get(name);
            if (builtinFqn != null) {
                return findByFqn(project, ctxModule, builtinFqn);
            }
        }
        return Collections.emptyList();
    }

    static PsiClass resolveUniqueClass(Project project, String raw, boolean allowAliases) {
        return resolveUniqueClass(project, null, raw, allowAliases);
    }

    static PsiClass resolveUniqueClass(Project project, @Nullable PsiElement context, String raw, boolean allowAliases) {
        List<PsiClass> classes = resolveClasses(project, context, raw, allowAliases);
        return classes.size() == 1 ? classes.get(0) : null;
    }

    static List<PsiClass> findByFqn(Project project, String fqn) {
        return findByFqn(project, (Module) null, fqn);
    }

    static List<PsiClass> findByFqn(Project project, @Nullable Module ctxModule, String fqn) {
        if (fqn == null || fqn.isBlank()) return Collections.emptyList();
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        if (ctxModule != null && !ctxModule.isDisposed()) {
            GlobalSearchScope modScope = GlobalSearchScope.moduleWithDependenciesScope(ctxModule);
            List<PsiClass> scoped = findInScope(facade, modScope, fqn);
            if (!scoped.isEmpty()) return scoped;
        }
        List<PsiClass> inProject = findInScope(facade, GlobalSearchScope.projectScope(project), fqn);
        if (!inProject.isEmpty()) return inProject;

        GlobalSearchScope allScope = ctxModule != null && !ctxModule.isDisposed()
                ? GlobalSearchScope.moduleWithDependenciesAndLibrariesScope(ctxModule, true)
                : GlobalSearchScope.allScope(project);
        PsiClass libraryClass = facade.findClass(fqn, allScope);
        if (libraryClass == null && fqn.indexOf('$') >= 0) {
            libraryClass = facade.findClass(fqn.replace('$', '.'), allScope);
        }
        return libraryClass == null ? Collections.emptyList() : Collections.singletonList(libraryClass);
    }

    private static List<PsiClass> findInScope(JavaPsiFacade facade, GlobalSearchScope scope, String fqn) {
        PsiClass[] found = facade.findClasses(fqn, scope);
        if (found.length == 0 && fqn.indexOf('$') >= 0) {
            found = facade.findClasses(fqn.replace('$', '.'), scope);
        }
        if (found.length == 0) return Collections.emptyList();
        return new ArrayList<>(new LinkedHashSet<>(Arrays.asList(found)));
    }

    @Nullable
    private static Module resolveContextModule(Project project, @Nullable PsiElement context) {
        if (context == null) return null;
        if (ModuleManager.getInstance(project).getModules().length <= 1) return null;
        Module module = ModuleUtilCore.findModuleForPsiElement(context);
        return module != null && !module.isDisposed() ? module : null;
    }

    static String declaredAlias(PsiClass cls) {
        if (cls == null) return null;
        for (PsiAnnotation annotation : cls.getAnnotations()) {
            if (!ALIAS_ANNOTATION.equals(annotation.getQualifiedName())) continue;
            if (annotation.resolveAnnotationType() == null) continue;
            PsiAnnotationMemberValue value = annotation.findDeclaredAttributeValue("value");
            if (value == null) continue;
            Object evaluated = JavaPsiFacade.getInstance(cls.getProject())
                    .getConstantEvaluationHelper().computeConstantExpression(value);
            if (evaluated instanceof String && !((String) evaluated).isBlank()) {
                return ((String) evaluated).trim();
            }
        }
        return null;
    }

    private static Map<String, Entry> buildRegistry(Project project, @Nullable Module ctxModule) {
        Map<String, Entry> registry = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        GlobalSearchScope projectScope = GlobalSearchScope.projectScope(project);
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);

        // 1. Explicit <typeAlias> entries from mybatis-config.xml
        for (MapperIndex.ExplicitAlias item : MapperIndex.explicitAliases(project)) {
            ProgressManager.checkCanceled();
            if (!isConfigVisible(item.sourceModule, ctxModule)) continue;
            GlobalSearchScope scope = effectiveScope(project, projectScope, item.sourceModule, ctxModule);
            List<PsiClass> targets = findInScope(facade, scope, item.type);
            if (targets.isEmpty()) {
                targets = ctxModule == null
                        ? findByFqn(project, null, item.type)
                        : findLibraryOnlyByFqn(facade, ctxModule, project, item.type);
            }
            for (PsiClass target : targets) {
                String alias = item.alias;
                if (alias == null) {
                    alias = declaredAlias(target);
                    if (alias == null) alias = target.getName();
                }
                register(registry, alias, target);
            }
        }

        // 2. <package name="..."/> recursive scanning from mybatis-config.xml
        for (MapperIndex.AliasPackage pkgEntry : MapperIndex.aliasPackages(project)) {
            ProgressManager.checkCanceled();
            if (!isConfigVisible(pkgEntry.sourceModule, ctxModule)) continue;
            GlobalSearchScope scope = effectiveScope(project, projectScope, pkgEntry.sourceModule, ctxModule);
            PsiPackage pkg = facade.findPackage(pkgEntry.packageName);
            if (pkg != null) {
                scanPackage(pkg, scope, null, null, Collections.emptyList(), new HashSet<>(), registry);
            }
        }

        // 3. Spring / Boot type-aliases-package & programmatic SqlSessionFactoryBean configs
        SpringMyBatisConfigIndex.ConfigSnapshot springConfig = SpringMyBatisConfigIndex.getConfig(project);
        List<SpringMyBatisConfigIndex.TypeAliasPackageEntry> visibleSpringPkgs = new ArrayList<>();
        for (SpringMyBatisConfigIndex.TypeAliasPackageEntry entry : springConfig.typeAliasPackages) {
            if (isConfigVisible(entry.sourceModule, ctxModule)) {
                visibleSpringPkgs.add(entry);
            }
        }
        for (SpringMyBatisConfigIndex.TypeAliasPackageEntry entry : visibleSpringPkgs) {
            ProgressManager.checkCanceled();
            GlobalSearchScope scope = effectiveScope(project, projectScope, entry.sourceModule, ctxModule);
            scanSpringAliasPackage(facade, scope, entry, visibleSpringPkgs, registry);
        }

        // 4. Programmatic explicit setTypeAliases(Class<?>...) and TypeAliasRegistry registrations
        for (SpringMyBatisConfigIndex.TypeAliasClassEntry entry : springConfig.typeAliasClasses) {
            ProgressManager.checkCanceled();
            if (!isConfigVisible(entry.sourceModule, ctxModule)) continue;
            GlobalSearchScope scope = effectiveScope(project, projectScope, entry.sourceModule, ctxModule);
            List<PsiClass> targets = findInScope(facade, scope, entry.classFqn);
            if (targets.isEmpty()) {
                targets = findLibraryOnlyByFqn(facade, ctxModule, project, entry.classFqn);
            }
            for (PsiClass target : targets) {
                if (entry.explicitAlias != null) {
                    register(registry, entry.explicitAlias, target);
                } else {
                    if (!isPackageScanEligible(target)) continue;
                    String alias = declaredAlias(target);
                    if (alias == null) alias = target.getName();
                    register(registry, alias, target);
                }
            }
        }

        // 5. @org.apache.ibatis.type.Alias annotated project classes (module-isolated when multi-module)
        Set<PsiClass> visitedAliased = new HashSet<>();
        for (PsiClass aliasAnnotation : facade.findClasses(ALIAS_ANNOTATION, GlobalSearchScope.allScope(project))) {
            if (!aliasAnnotation.isAnnotationType()) continue;
            AnnotatedElementsSearch.searchPsiClasses(aliasAnnotation, projectScope).forEach(cls -> {
                ProgressManager.checkCanceled();
                if (!visitedAliased.add(cls)) return true;
                if (!isPackageScanEligible(cls)) return true;
                if (ctxModule != null) {
                    Module clsMod = ModuleUtilCore.findModuleForPsiElement(cls);
                    if (!isConfigVisible(clsMod, ctxModule)) return true;
                }
                String alias = declaredAlias(cls);
                if (alias != null) register(registry, alias, cls);
                return true;
            });
        }

        return registry;
    }

    private static boolean isConfigVisible(@Nullable Module configModule, @Nullable Module ctxModule) {
        if (ctxModule == null || configModule == null) return true;
        return SpringMapperModel.areModulesRelated(configModule, ctxModule);
    }

    private static GlobalSearchScope effectiveScope(Project project,
                                                    GlobalSearchScope projectScope,
                                                    @Nullable Module configModule,
                                                    @Nullable Module ctxModule) {
        if (ctxModule == null || configModule == null || ctxModule.isDisposed() || configModule.isDisposed()) {
            return projectScope;
        }
        if (SpringMapperModel.moduleDependsOn(ctxModule, configModule)) {
            return GlobalSearchScope.moduleWithDependenciesScope(ctxModule);
        }
        return GlobalSearchScope.moduleWithDependenciesScope(configModule);
    }

    private static void scanSpringAliasPackage(JavaPsiFacade facade,
                                               GlobalSearchScope scope,
                                               SpringMyBatisConfigIndex.TypeAliasPackageEntry entry,
                                               List<SpringMyBatisConfigIndex.TypeAliasPackageEntry> allVisible,
                                               Map<String, Entry> registry) {
        String packagePattern = entry.packagePattern;
        if (packagePattern == null || packagePattern.isBlank()) return;
        if (entry.uncertainFilter) return;
        String norm = packagePattern.trim().replace('/', '.');
        if (!norm.contains("*")) {
            PsiPackage pkg = facade.findPackage(norm);
            if (pkg != null) {
                scanPackage(pkg, scope, entry.superTypeFqn, entry, allVisible, new HashSet<>(), registry);
            }
            return;
        }
        String prefix = concretePackagePrefix(norm);
        PsiPackage rootPkg = facade.findPackage(prefix);
        if (rootPkg != null) {
            scanWildcardPackage(rootPkg, scope, norm, entry, allVisible, new HashSet<>(), registry);
        }
    }

    private static String concretePackagePrefix(String pattern) {
        String[] parts = pattern.split("\\.");
        List<String> concrete = new ArrayList<>();
        for (String part : parts) {
            if (part.contains("*")) break;
            concrete.add(part);
        }
        return String.join(".", concrete);
    }

    private static void scanWildcardPackage(PsiPackage pkg,
                                            GlobalSearchScope scope,
                                            String pattern,
                                            SpringMyBatisConfigIndex.TypeAliasPackageEntry sourceEntry,
                                            List<SpringMyBatisConfigIndex.TypeAliasPackageEntry> allVisible,
                                            Set<String> visited,
                                            Map<String, Entry> registry) {
        String qName = pkg.getQualifiedName();
        if (!visited.add(qName)) return;
        ProgressManager.checkCanceled();
        if (SpringMapperModel.matchPackagePattern(pattern, qName)) {
            for (PsiClass cls : pkg.getClasses(scope)) {
                registerIfAccepted(cls, sourceEntry.superTypeFqn, sourceEntry, allVisible, registry);
            }
        }
        for (PsiPackage sub : pkg.getSubPackages(scope)) {
            scanWildcardPackage(sub, scope, pattern, sourceEntry, allVisible, visited, registry);
        }
    }

    private static void scanPackage(PsiPackage pkg,
                                    GlobalSearchScope scope,
                                    @Nullable String superTypeFqn,
                                    @Nullable SpringMyBatisConfigIndex.TypeAliasPackageEntry sourceEntry,
                                    List<SpringMyBatisConfigIndex.TypeAliasPackageEntry> allVisible,
                                    Set<String> visited,
                                    Map<String, Entry> registry) {
        String qName = pkg.getQualifiedName();
        if (!visited.add(qName)) return;
        ProgressManager.checkCanceled();
        for (PsiClass cls : pkg.getClasses(scope)) {
            registerIfAccepted(cls, superTypeFqn, sourceEntry, allVisible, registry);
        }
        for (PsiPackage sub : pkg.getSubPackages(scope)) {
            scanPackage(sub, scope, superTypeFqn, sourceEntry, allVisible, visited, registry);
        }
    }

    private static void registerIfAccepted(PsiClass cls,
                                           @Nullable String superTypeFqn,
                                           @Nullable SpringMyBatisConfigIndex.TypeAliasPackageEntry sourceEntry,
                                           List<SpringMyBatisConfigIndex.TypeAliasPackageEntry> allVisible,
                                           Map<String, Entry> registry) {
        if (!isPackageScanEligible(cls)) return;
        if (sourceEntry != null && sourceEntry.uncertainFilter) return;
        if (superTypeFqn != null && !matchesSuperType(cls, superTypeFqn)) return;
        if (sourceEntry != null && hasConflictingSuperTypeFilter(cls, sourceEntry, allVisible)) {
            return;
        }
        String alias = declaredAlias(cls);
        if (alias == null) alias = cls.getName();
        register(registry, alias, cls);
    }

    /**
     * Fails closed when two distinct visible Spring configurations scan the same package
     * with conflicting {@code typeAliasesSuperType} filters (one accepts {@code cls}, the other rejects it).
     */
    private static boolean hasConflictingSuperTypeFilter(PsiClass cls,
                                                         SpringMyBatisConfigIndex.TypeAliasPackageEntry source,
                                                         List<SpringMyBatisConfigIndex.TypeAliasPackageEntry> allVisible) {
        String clsPkg = packageOf(cls);
        for (SpringMyBatisConfigIndex.TypeAliasPackageEntry other : allVisible) {
            if (other.sourceId.equals(source.sourceId)) continue;
            if (!SpringMapperModel.matchPackagePattern(other.packagePattern, clsPkg)) continue;
            if (other.uncertainFilter) {
                // Another visible configuration scans the same package with a dynamic/unresolvable
                // super-type filter: we cannot prove whether it accepts or rejects this class.
                return true;
            }
            if (!matchesSuperType(cls, other.superTypeFqn)) {
                return true;
            }
        }
        return false;
    }

    private static String packageOf(PsiClass cls) {
        PsiFile file = cls.getContainingFile();
        if (file instanceof PsiJavaFile) {
            return ((PsiJavaFile) file).getPackageName();
        }
        String qn = cls.getQualifiedName();
        if (qn == null) return "";
        int dot = qn.lastIndexOf('.');
        return dot > 0 ? qn.substring(0, dot) : "";
    }

    private static List<PsiClass> findLibraryOnlyByFqn(JavaPsiFacade facade,
                                                       @Nullable Module ctxModule,
                                                       Project project,
                                                       String fqn) {
        GlobalSearchScope allScope = ctxModule != null && !ctxModule.isDisposed()
                ? GlobalSearchScope.moduleWithDependenciesAndLibrariesScope(ctxModule, true)
                : GlobalSearchScope.allScope(project);
        PsiClass libClass = facade.findClass(fqn, allScope);
        if (libClass == null && fqn.indexOf('$') >= 0) {
            libClass = facade.findClass(fqn.replace('$', '.'), allScope);
        }
        if (libClass == null || libClass.getManager().isInProject(libClass)) {
            return Collections.emptyList();
        }
        return Collections.singletonList(libClass);
    }

    private static boolean matchesSuperType(PsiClass cls, @Nullable String superTypeFqn) {
        if (superTypeFqn == null || superTypeFqn.isBlank() || "java.lang.Object".equals(superTypeFqn)) return true;
        if (superTypeFqn.equals(cls.getQualifiedName())) return false;
        return InheritanceUtil.isInheritor(cls, superTypeFqn);
    }

    private static boolean isPackageScanEligible(PsiClass cls) {
        return cls != null
                && cls.getName() != null
                && !cls.isInterface()
                && !cls.isAnnotationType()
                && !(cls instanceof PsiAnonymousClass)
                && cls.getContainingClass() == null;
    }

    private static void register(Map<String, Entry> registry, String alias, PsiClass target) {
        if (alias == null || alias.isBlank() || target == null) return;
        registry.computeIfAbsent(alias, Entry::new).targets.add(target);
    }
}
