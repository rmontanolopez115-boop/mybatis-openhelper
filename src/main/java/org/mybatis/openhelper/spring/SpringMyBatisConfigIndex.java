package org.mybatis.openhelper.spring;

import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectRootModificationTracker;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.util.ModificationTracker;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.psi.*;
import com.intellij.psi.search.FilenameIndex;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.PsiSearchHelper;
import com.intellij.psi.search.UsageSearchContext;
import com.intellij.psi.search.searches.AnnotatedElementsSearch;
import com.intellij.psi.util.CachedValue;
import com.intellij.psi.util.CachedValueProvider;
import com.intellij.psi.util.CachedValuesManager;
import com.intellij.psi.util.PsiModificationTracker;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlDocument;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Community-Edition-compatible, zero-external-dependency index of Spring / Spring Boot
 * and MyBatis-Plus configuration across {@code @MapperScan}, Spring XML beans,
 * programmatic {@code SqlSessionFactoryBean} / {@code MybatisSqlSessionFactoryBean}
 * {@code @Bean} methods, and base {@code application/bootstrap}.{@code properties/yml/yaml} files.
 *
 * <p>Uses only public IntelliJ Platform APIs (no Ultimate Spring SDK) and never guesses runtime Spring profiles.</p>
 */
public final class SpringMyBatisConfigIndex {
    public static final String MAPPER_SCAN = "org.mybatis.spring.annotation.MapperScan";
    public static final String MAPPER_SCANS = "org.mybatis.spring.annotation.MapperScans";
    public static final String TK_MAPPER_SCAN = "tk.mybatis.spring.annotation.MapperScan";

    private static final String MAPPER_SCANNER_CONFIGURER = "org.mybatis.spring.mapper.MapperScannerConfigurer";
    private static final String MAPPER_FACTORY_BEAN = "org.mybatis.spring.mapper.MapperFactoryBean";
    private static final String SQL_SESSION_FACTORY_BEAN = "org.mybatis.spring.SqlSessionFactoryBean";
    private static final String MP_SQL_SESSION_FACTORY_BEAN = "com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean";
    static final String MYBATIS_SPRING_NS = "http://mybatis.org/schema/mybatis-spring";
    static final String SPRING_P_NS = "http://www.springframework.org/schema/p";
    static final String SPRING_C_NS = "http://www.springframework.org/schema/c";

    private static final Key<CachedValue<ConfigSnapshot>> CACHE_KEY =
            Key.create("mybatis.openhelper.springConfigIndex");
    private static final AtomicLong REVISION_SEQ = new AtomicLong(1L);

    public static final class MapperScanEntry {
        public final Set<String> basePackages;
        public final @Nullable String annotationClassFqn;
        public final @Nullable String markerInterfaceFqn;
        public final String sourceLabel;
        public final @Nullable PsiElement sourceElement;
        public final @Nullable Module sourceModule;
        public final boolean hasDynamicPlaceholder;
        public final boolean conditional;

        MapperScanEntry(@NotNull Set<String> basePackages,
                        @Nullable String annotationClassFqn,
                        @Nullable String markerInterfaceFqn,
                        @NotNull String sourceLabel,
                        @Nullable PsiElement sourceElement,
                        @Nullable Module sourceModule,
                        boolean hasDynamicPlaceholder) {
            this(basePackages, annotationClassFqn, markerInterfaceFqn, sourceLabel, sourceElement,
                    sourceModule, hasDynamicPlaceholder, false);
        }

        MapperScanEntry(@NotNull Set<String> basePackages,
                        @Nullable String annotationClassFqn,
                        @Nullable String markerInterfaceFqn,
                        @NotNull String sourceLabel,
                        @Nullable PsiElement sourceElement,
                        @Nullable Module sourceModule,
                        boolean hasDynamicPlaceholder,
                        boolean conditional) {
            this.basePackages = Collections.unmodifiableSet(new LinkedHashSet<>(basePackages));
            this.annotationClassFqn = annotationClassFqn;
            this.markerInterfaceFqn = markerInterfaceFqn;
            this.sourceLabel = sourceLabel;
            this.sourceElement = sourceElement;
            this.sourceModule = sourceModule;
            this.hasDynamicPlaceholder = hasDynamicPlaceholder;
            this.conditional = conditional;
        }
    }

    public static final class FactoryBeanEntry {
        public final String mapperInterfaceFqn;
        public final String sourceLabel;
        public final @Nullable PsiElement sourceElement;
        public final @Nullable Module sourceModule;
        public final boolean conditional;

        FactoryBeanEntry(@NotNull String mapperInterfaceFqn,
                         @NotNull String sourceLabel,
                         @Nullable PsiElement sourceElement,
                         @Nullable Module sourceModule) {
            this(mapperInterfaceFqn, sourceLabel, sourceElement, sourceModule, false);
        }

        FactoryBeanEntry(@NotNull String mapperInterfaceFqn,
                         @NotNull String sourceLabel,
                         @Nullable PsiElement sourceElement,
                         @Nullable Module sourceModule,
                         boolean conditional) {
            this.mapperInterfaceFqn = mapperInterfaceFqn;
            this.sourceLabel = sourceLabel;
            this.sourceElement = sourceElement;
            this.sourceModule = sourceModule;
            this.conditional = conditional;
        }
    }

    public static final class DynamicRegistrationEntry {
        public final @Nullable Module sourceModule;

        DynamicRegistrationEntry(@Nullable Module sourceModule) {
            this.sourceModule = sourceModule;
        }
    }

    public static final class TypeAliasPackageEntry {
        public final String packagePattern;
        public final @Nullable String superTypeFqn;
        public final @Nullable Module sourceModule;
        public final String sourceId;
        public final boolean uncertainFilter;

        TypeAliasPackageEntry(@NotNull String packagePattern,
                              @Nullable String superTypeFqn,
                              @Nullable Module sourceModule,
                              @NotNull String sourceId) {
            this(packagePattern, superTypeFqn, sourceModule, sourceId, false);
        }

        TypeAliasPackageEntry(@NotNull String packagePattern,
                              @Nullable String superTypeFqn,
                              @Nullable Module sourceModule,
                              @NotNull String sourceId,
                              boolean uncertainFilter) {
            this.packagePattern = packagePattern;
            this.superTypeFqn = superTypeFqn;
            this.sourceModule = sourceModule;
            this.sourceId = sourceId;
            this.uncertainFilter = uncertainFilter;
        }
    }

    public static final class TypeAliasClassEntry {
        public final @Nullable String explicitAlias;
        public final String classFqn;
        public final @Nullable Module sourceModule;
        public final String sourceId;

        TypeAliasClassEntry(@NotNull String classFqn,
                            @Nullable Module sourceModule,
                            @NotNull String sourceId) {
            this(null, classFqn, sourceModule, sourceId);
        }

        TypeAliasClassEntry(@Nullable String explicitAlias,
                            @NotNull String classFqn,
                            @Nullable Module sourceModule,
                            @NotNull String sourceId) {
            this.explicitAlias = explicitAlias;
            this.classFqn = classFqn;
            this.sourceModule = sourceModule;
            this.sourceId = sourceId;
        }
    }

    public static final class MapperLocationEntry {
        public final String pattern;
        public final @Nullable Module sourceModule;
        public final @Nullable VirtualFile configFile;

        MapperLocationEntry(@NotNull String pattern,
                            @Nullable Module sourceModule,
                            @Nullable VirtualFile configFile) {
            this.pattern = pattern;
            this.sourceModule = sourceModule;
            this.configFile = configFile;
        }
    }

    public static final class ConfigSnapshot {
        public static final ConfigSnapshot EMPTY = new ConfigSnapshot(
                Collections.emptyList(),
                Collections.emptyMap(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyMap(),
                Collections.emptySet(),
                Collections.emptyList(),
                false,
                false,
                0L
        );

        public final List<MapperScanEntry> mapperScans;
        public final Map<String, List<FactoryBeanEntry>> factoryBeansByFqn;
        public final List<DynamicRegistrationEntry> dynamicRegistrations;
        public final List<TypeAliasPackageEntry> typeAliasPackages;
        public final List<TypeAliasClassEntry> typeAliasClasses;
        public final List<MapperLocationEntry> mapperLocations;
        public final List<String> tablePrefixes;
        public final Map<Module, List<String>> tablePrefixesByModule;
        public final Set<String> logicDeleteFields;
        final List<VirtualFile> trackedJavaFiles;
        public final boolean hasAnyDynamicMapperScan;
        public final boolean hasSpringConfig;
        public final long revision;

        ConfigSnapshot(@NotNull List<MapperScanEntry> mapperScans,
                       @NotNull Map<String, List<FactoryBeanEntry>> factoryBeansByFqn,
                       @NotNull List<DynamicRegistrationEntry> dynamicRegistrations,
                       @NotNull List<TypeAliasPackageEntry> typeAliasPackages,
                       @NotNull List<TypeAliasClassEntry> typeAliasClasses,
                       @NotNull List<MapperLocationEntry> mapperLocations,
                       @NotNull List<String> tablePrefixes,
                       @NotNull Map<Module, List<String>> tablePrefixesByModule,
                       @NotNull Set<String> logicDeleteFields,
                       @NotNull List<VirtualFile> trackedJavaFiles,
                       boolean hasAnyDynamicMapperScan,
                       boolean hasSpringConfig,
                       long revision) {
            this.mapperScans = Collections.unmodifiableList(mapperScans);
            this.factoryBeansByFqn = Collections.unmodifiableMap(factoryBeansByFqn);
            this.dynamicRegistrations = Collections.unmodifiableList(dynamicRegistrations);
            this.typeAliasPackages = Collections.unmodifiableList(typeAliasPackages);
            this.typeAliasClasses = Collections.unmodifiableList(typeAliasClasses);
            this.mapperLocations = Collections.unmodifiableList(mapperLocations);
            this.tablePrefixes = Collections.unmodifiableList(tablePrefixes);
            this.tablePrefixesByModule = Collections.unmodifiableMap(tablePrefixesByModule);
            this.logicDeleteFields = Collections.unmodifiableSet(logicDeleteFields);
            this.trackedJavaFiles = Collections.unmodifiableList(trackedJavaFiles);
            this.hasAnyDynamicMapperScan = hasAnyDynamicMapperScan;
            this.hasSpringConfig = hasSpringConfig;
            this.revision = revision;
        }
    }

    private SpringMyBatisConfigIndex() {}

    @NotNull
    public static ConfigSnapshot getConfig(@NotNull Project project) {
        if (DumbService.isDumb(project)) return ConfigSnapshot.EMPTY;
        return CachedValuesManager.getManager(project).getCachedValue(project, CACHE_KEY, () -> {
            List<VirtualFile> configFiles = findBootConfigFiles(project);
            FileDocumentManager fdm = FileDocumentManager.getInstance();
            PsiDocumentManager psiDocManager = PsiDocumentManager.getInstance(project);
            ConfigSnapshot snapshot = buildSnapshot(project, configFiles, fdm, psiDocManager);
            List<VirtualFile> trackedJava = snapshot.trackedJavaFiles;
            ModificationTracker liveConfigTracker = () -> computeLiveStamp(configFiles, trackedJava, fdm, psiDocManager);
            return CachedValueProvider.Result.create(
                    snapshot,
                    PsiModificationTracker.MODIFICATION_COUNT,
                    VirtualFileManager.VFS_STRUCTURE_MODIFICATIONS,
                    ProjectRootModificationTracker.getInstance(project),
                    liveConfigTracker
            );
        }, false);
    }

    /**
     * Returns an O(1) modification tracker backed by the cached Spring config snapshot's
     * monotonic revision (covering both Spring Boot config files and programmatic Java config files).
     */
    @NotNull
    public static ModificationTracker captureLiveConfigTracker(@NotNull Project project) {
        if (DumbService.isDumb(project)) return ModificationTracker.EVER_CHANGED;
        return () -> getConfig(project).revision;
    }

    private static long computeLiveStamp(@NotNull List<VirtualFile> bootFiles,
                                         @NotNull List<VirtualFile> javaFiles,
                                         @NotNull FileDocumentManager fdm,
                                         @NotNull PsiDocumentManager psiDocManager) {
        long stamp = 31L;
        for (VirtualFile vf : bootFiles) {
            if (!vf.isValid()) return System.nanoTime();
            stamp = 31L * stamp + vf.getModificationStamp();
            Document doc = fdm.getCachedDocument(vf);
            if (doc != null) {
                stamp = 31L * stamp + doc.getModificationStamp();
            }
        }
        for (VirtualFile vf : javaFiles) {
            if (!vf.isValid()) return System.nanoTime();
            stamp = 31L * stamp + vf.getModificationStamp();
            Document doc = fdm.getCachedDocument(vf);
            if (doc != null) {
                stamp = 31L * stamp + doc.getModificationStamp();
                stamp = 31L * stamp + (psiDocManager.isUncommited(doc) ? 1L : 2L);
            }
        }
        return stamp;
    }

    @NotNull
    private static ConfigSnapshot buildSnapshot(@NotNull Project project,
                                                @NotNull List<VirtualFile> bootConfigFiles,
                                                @NotNull FileDocumentManager fdm,
                                                @NotNull PsiDocumentManager psiDocManager) {
        List<MapperScanEntry> mapperScans = new ArrayList<>();
        Map<String, List<FactoryBeanEntry>> factoryBeans = new LinkedHashMap<>();
        List<DynamicRegistrationEntry> dynamicRegistrations = new ArrayList<>();
        List<TypeAliasPackageEntry> typeAliasPackages = new ArrayList<>();
        List<TypeAliasClassEntry> typeAliasClasses = new ArrayList<>();
        List<MapperLocationEntry> mapperLocations = new ArrayList<>();
        Set<String> tablePrefixes = new LinkedHashSet<>();
        Map<Module, List<String>> tablePrefixesByModule = new LinkedHashMap<>();
        Set<String> logicDeleteFields = new LinkedHashSet<>();
        Set<VirtualFile> trackedJavaFiles = new LinkedHashSet<>();
        boolean[] hasDynamicScan = {false};
        boolean[] hasSpringConfig = {false};

        // 1. Java @MapperScan / @MapperScans annotations
        collectMapperScanAnnotations(project, fdm, psiDocManager, mapperScans, dynamicRegistrations,
                trackedJavaFiles, hasDynamicScan, hasSpringConfig);

        // 2. Programmatic Java @Bean / Customizer configuration (SqlSessionFactoryBean,
        //    TypeAliasRegistry, MapperScannerConfigurer, MapperFactoryBean)
        PsiManager psiManager = PsiManager.getInstance(project);
        ProgrammaticMyBatisConfigExtractor.collect(
                project, fdm, psiDocManager, psiManager,
                mapperScans, factoryBeans, dynamicRegistrations,
                typeAliasPackages, typeAliasClasses, mapperLocations, trackedJavaFiles,
                hasDynamicScan, hasSpringConfig);

        // 3. Spring XML beans (MapperScannerConfigurer, MapperFactoryBean, SqlSessionFactoryBean, <mybatis:scan>)
        collectSpringXmlBeans(project, fdm, psiDocManager, mapperScans, factoryBeans, dynamicRegistrations,
                typeAliasPackages, typeAliasClasses, mapperLocations, trackedJavaFiles, hasDynamicScan, hasSpringConfig);

        // 4. Base Spring Boot application/bootstrap .properties/.yml/.yaml files (no profile guessing)
        List<ParsedBootFile> parsedBootFiles = new ArrayList<>();
        for (VirtualFile vf : bootConfigFiles) {
            ProgressManager.checkCanceled();
            if (!vf.isValid() || vf.isDirectory()) continue;
            String text = readCurrentText(vf, fdm, psiManager);
            if (text == null || text.isBlank()) continue;
            Module module = ModuleUtilCore.findModuleForFile(vf, project);
            Map<String, List<String>> props = parseConfigFile(vf.getName(), text);
            if (props.isEmpty()) continue;
            parsedBootFiles.add(new ParsedBootFile(vf, module, props));
        }

        // Resolve per-module super-types per prefix (mybatis.* vs mybatis-plus.*) so split files
        // (e.g. application.yml + application.properties) respect each other and fail closed on
        // dynamic/SpEL or conflicting super-types.
        Map<Object, SuperTypeResolution> mybatisSuperByMod = new LinkedHashMap<>();
        Map<Object, SuperTypeResolution> mpSuperByMod = new LinkedHashMap<>();
        for (ParsedBootFile bf : parsedBootFiles) {
            Object modKey = bf.module != null ? bf.module : Boolean.TRUE;
            mergeBootSuperType(mybatisSuperByMod, modKey, valuesFor(bf.props, "mybatis.type-aliases-super-type"));
            mergeBootSuperType(mpSuperByMod, modKey, valuesFor(bf.props, "mybatis-plus.type-aliases-super-type"));
        }

        for (ParsedBootFile bf : parsedBootFiles) {
            Object modKey = bf.module != null ? bf.module : Boolean.TRUE;
            extractBootProperties(bf.props, bf.vf, bf.module,
                    mybatisSuperByMod.getOrDefault(modKey, SuperTypeResolution.ABSENT),
                    mpSuperByMod.getOrDefault(modKey, SuperTypeResolution.ABSENT),
                    typeAliasPackages, mapperLocations,
                    tablePrefixes, tablePrefixesByModule, logicDeleteFields, hasSpringConfig);
        }

        return new ConfigSnapshot(
                mapperScans,
                factoryBeans,
                dynamicRegistrations,
                typeAliasPackages,
                typeAliasClasses,
                mapperLocations,
                new ArrayList<>(tablePrefixes),
                tablePrefixesByModule,
                logicDeleteFields,
                new ArrayList<>(trackedJavaFiles),
                hasDynamicScan[0],
                hasSpringConfig[0],
                REVISION_SEQ.incrementAndGet()
        );
    }

    private static void collectMapperScanAnnotations(@NotNull Project project,
                                                     @NotNull FileDocumentManager fdm,
                                                     @NotNull PsiDocumentManager psiDocManager,
                                                     @NotNull List<MapperScanEntry> out,
                                                     @NotNull List<DynamicRegistrationEntry> dynamicRegistrations,
                                                     @NotNull Set<VirtualFile> trackedJavaFiles,
                                                     boolean[] hasDynamicScan,
                                                     boolean[] hasSpringConfig) {
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        GlobalSearchScope allScope = GlobalSearchScope.allScope(project);
        GlobalSearchScope projectScope = GlobalSearchScope.projectScope(project);

        for (String annFqn : new String[]{MAPPER_SCAN, TK_MAPPER_SCAN}) {
            Set<PsiClass> visitedOwners = new HashSet<>();
            for (PsiClass annClass : facade.findClasses(annFqn, allScope)) {
                if (!annClass.isAnnotationType()) continue;
                AnnotatedElementsSearch.searchPsiClasses(annClass, projectScope).forEach(cls -> {
                    ProgressManager.checkCanceled();
                    if (!visitedOwners.add(cls) || cls.isAnnotationType()) return true;
                    if (trackAndCheckUncommitted(cls, trackedJavaFiles, fdm, psiDocManager, dynamicRegistrations, hasDynamicScan)) {
                        return true;
                    }
                    boolean gated = SpringStaticEval.isProfileOrConditionalGated(cls);
                    for (PsiAnnotation ann : cls.getAnnotations()) {
                        if (annFqn.equals(ann.getQualifiedName())) {
                            hasSpringConfig[0] = true;
                            parseMapperScanAnnotation(ann, cls, gated, out, hasDynamicScan,
                                    trackedJavaFiles, fdm, psiDocManager);
                        }
                    }
                    return true;
                });
            }
        }

        Set<PsiClass> visitedContainerOwners = new HashSet<>();
        for (PsiClass containerAnn : facade.findClasses(MAPPER_SCANS, allScope)) {
            if (!containerAnn.isAnnotationType()) continue;
            AnnotatedElementsSearch.searchPsiClasses(containerAnn, projectScope).forEach(cls -> {
                ProgressManager.checkCanceled();
                if (!visitedContainerOwners.add(cls) || cls.isAnnotationType()) return true;
                if (trackAndCheckUncommitted(cls, trackedJavaFiles, fdm, psiDocManager, dynamicRegistrations, hasDynamicScan)) {
                    return true;
                }
                PsiAnnotation scans = cls.getAnnotation(MAPPER_SCANS);
                if (scans == null) return true;
                hasSpringConfig[0] = true;
                boolean gated = SpringStaticEval.isProfileOrConditionalGated(cls);
                PsiAnnotationMemberValue val = scans.findDeclaredAttributeValue("value");
                if (val instanceof PsiArrayInitializerMemberValue) {
                    for (PsiAnnotationMemberValue item : ((PsiArrayInitializerMemberValue) val).getInitializers()) {
                        if (item instanceof PsiAnnotation) {
                            parseMapperScanAnnotation((PsiAnnotation) item, cls, gated, out, hasDynamicScan,
                                    trackedJavaFiles, fdm, psiDocManager);
                        }
                    }
                } else if (val instanceof PsiAnnotation) {
                    parseMapperScanAnnotation((PsiAnnotation) val, cls, gated, out, hasDynamicScan,
                            trackedJavaFiles, fdm, psiDocManager);
                }
                return true;
            });
        }
    }

    private static boolean trackAndCheckUncommitted(@NotNull PsiClass cls,
                                                    @NotNull Set<VirtualFile> trackedJavaFiles,
                                                    @NotNull FileDocumentManager fdm,
                                                    @NotNull PsiDocumentManager psiDocManager,
                                                    @NotNull List<DynamicRegistrationEntry> dynamicRegistrations,
                                                    boolean[] hasDynamicScan) {
        PsiFile file = cls.getContainingFile();
        VirtualFile vf = file != null ? file.getVirtualFile() : null;
        if (vf == null) return false;
        trackedJavaFiles.add(vf);
        Document doc = fdm.getCachedDocument(vf);
        if (doc != null && psiDocManager.isUncommited(doc)) {
            Module mod = ModuleUtilCore.findModuleForPsiElement(cls);
            dynamicRegistrations.add(new DynamicRegistrationEntry(mod));
            hasDynamicScan[0] = true;
            return true;
        }
        return false;
    }

    private static void parseMapperScanAnnotation(@NotNull PsiAnnotation ann,
                                                  @NotNull PsiClass ownerClass,
                                                  boolean conditional,
                                                  @NotNull List<MapperScanEntry> out,
                                                  boolean[] hasDynamicScan,
                                                  @NotNull Set<VirtualFile> trackedJavaFiles,
                                                  @NotNull FileDocumentManager fdm,
                                                  @NotNull PsiDocumentManager psiDocManager) {
        Set<String> packages = new LinkedHashSet<>();
        boolean dynamic = false;

        for (String attrName : new String[]{"value", "basePackages"}) {
            PsiAnnotationMemberValue raw = ann.findDeclaredAttributeValue(attrName);
            if (raw == null) continue;
            for (PsiAnnotationMemberValue item : unwrapArray(raw)) {
                if (!(item instanceof PsiExpression)) {
                    dynamic = true;
                    continue;
                }
                SpringStaticEval.StaticResult<String> res = SpringStaticEval.resolveStaticString(
                        (PsiExpression) item, ownerClass, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                if (res.uncertain || res.value == null) {
                    dynamic = true;
                    continue;
                }
                String s = res.value.trim();
                if (SpringStaticEval.containsPlaceholder(s)) {
                    dynamic = true;
                } else if (!s.isEmpty()) {
                    for (String part : splitPackageList(s)) {
                        if (SpringStaticEval.containsPlaceholder(part)) dynamic = true;
                        else if (!part.isEmpty()) packages.add(part);
                    }
                }
            }
        }

        PsiAnnotationMemberValue basePkgClasses = ann.findDeclaredAttributeValue("basePackageClasses");
        if (basePkgClasses != null) {
            for (PsiAnnotationMemberValue item : unwrapArray(basePkgClasses)) {
                String clsFqn = null;
                if (item instanceof PsiExpression) {
                    SpringStaticEval.StaticResult<String> res = SpringStaticEval.resolveStaticClassFqn(
                            (PsiExpression) item, ownerClass, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
                    if (!res.uncertain) clsFqn = res.value;
                }
                if (clsFqn != null) {
                    int dot = clsFqn.lastIndexOf('.');
                    if (dot > 0) packages.add(clsFqn.substring(0, dot));
                    else dynamic = true;
                } else {
                    dynamic = true;
                }
            }
        }

        // MyBatis-Spring default: if no value/basePackages/basePackageClasses are specified,
        // @MapperScan scans the package of the annotated configuration class.
        if (packages.isEmpty() && !dynamic) {
            PsiFile file = ownerClass.getContainingFile();
            if (file instanceof PsiJavaFile) {
                String ownerPkg = ((PsiJavaFile) file).getPackageName();
                if (!ownerPkg.isEmpty()) packages.add(ownerPkg);
            }
        }

        boolean filterUncertain = false;
        String annotationClassFqn = null;
        PsiAnnotationMemberValue rawAnnAttr = ann.findDeclaredAttributeValue("annotationClass");
        if (rawAnnAttr != null) {
            annotationClassFqn = resolveAnnotationClassValue(rawAnnAttr, ownerClass,
                    trackedJavaFiles, fdm, psiDocManager);
            if (annotationClassFqn == null) {
                filterUncertain = true;
            } else if ("java.lang.annotation.Annotation".equals(annotationClassFqn)) {
                annotationClassFqn = null; // MyBatis-Spring default (no filter)
            }
        }

        String markerInterfaceFqn = null;
        PsiAnnotationMemberValue rawMarkerAttr = ann.findDeclaredAttributeValue("markerInterface");
        if (rawMarkerAttr != null) {
            markerInterfaceFqn = resolveAnnotationClassValue(rawMarkerAttr, ownerClass,
                    trackedJavaFiles, fdm, psiDocManager);
            if (markerInterfaceFqn == null) {
                filterUncertain = true;
            } else if ("java.lang.Class".equals(markerInterfaceFqn)) {
                markerInterfaceFqn = null; // MyBatis-Spring default (no filter)
            }
        }

        if (filterUncertain) {
            dynamic = true;
            packages.clear();
            annotationClassFqn = null;
            markerInterfaceFqn = null;
        }

        if (dynamic) hasDynamicScan[0] = true;
        Module module = ModuleUtilCore.findModuleForPsiElement(ownerClass);
        String label = "@MapperScan on " + (ownerClass.getName() != null ? ownerClass.getName() : "class");
        out.add(new MapperScanEntry(packages, annotationClassFqn, markerInterfaceFqn, label, ann, module, dynamic, conditional));
    }

    private static void collectSpringXmlBeans(@NotNull Project project,
                                              @NotNull FileDocumentManager fdm,
                                              @NotNull PsiDocumentManager psiDocManager,
                                              @NotNull List<MapperScanEntry> mapperScans,
                                              @NotNull Map<String, List<FactoryBeanEntry>> factoryBeans,
                                              @NotNull List<DynamicRegistrationEntry> dynamicRegistrations,
                                              @NotNull List<TypeAliasPackageEntry> typeAliasPackages,
                                              @NotNull List<TypeAliasClassEntry> typeAliasClasses,
                                              @NotNull List<MapperLocationEntry> mapperLocations,
                                              @NotNull Set<VirtualFile> trackedFiles,
                                              boolean[] hasDynamicScan,
                                              boolean[] hasSpringConfig) {
        GlobalSearchScope xmlScope = GlobalSearchScope.getScopeRestrictedByFileTypes(
                GlobalSearchScope.projectScope(project), XmlFileType.INSTANCE);
        PsiSearchHelper searchHelper = PsiSearchHelper.getInstance(project);
        Set<VirtualFile> candidateFiles = new LinkedHashSet<>();
        for (String token : new String[]{
                "MapperScannerConfigurer", "MapperFactoryBean",
                "SqlSessionFactoryBean", "MybatisSqlSessionFactoryBean",
                "mybatis-spring"}) {
            searchHelper.processCandidateFilesForText(xmlScope, UsageSearchContext.ANY, true, token, vf -> {
                candidateFiles.add(vf);
                return true;
            });
        }
        if (candidateFiles.isEmpty()) return;

        PsiManager psiManager = PsiManager.getInstance(project);
        for (VirtualFile vf : candidateFiles) {
            ProgressManager.checkCanceled();
            if (!vf.isValid() || vf.isDirectory()) continue;
            trackedFiles.add(vf);
            Module module = ModuleUtilCore.findModuleForFile(vf, project);
            Document doc = fdm.getCachedDocument(vf);
            if (doc != null && psiDocManager.isUncommited(doc)) {
                dynamicRegistrations.add(new DynamicRegistrationEntry(module));
                hasDynamicScan[0] = true;
                continue;
            }
            PsiFile psi = psiManager.findFile(vf);
            if (!(psi instanceof XmlFile)) continue;
            if (PsiTreeUtil.hasErrorElements(psi)) {
                dynamicRegistrations.add(new DynamicRegistrationEntry(module));
                hasDynamicScan[0] = true;
                continue;
            }
            XmlDocument xmlDoc = ((XmlFile) psi).getDocument();
            XmlTag root = xmlDoc == null ? null : xmlDoc.getRootTag();
            if (root == null || !"beans".equals(root.getLocalName())) continue;

            Map<String, XmlBeanDef> beansById = new LinkedHashMap<>();
            indexXmlBeansById(root, false, beansById);

            int[] xmlBeanIdx = {0};
            collectSpringBeansTag(root, false, vf, module, beansById, xmlBeanIdx,
                    mapperScans, factoryBeans, dynamicRegistrations,
                    typeAliasPackages, typeAliasClasses, mapperLocations, hasDynamicScan, hasSpringConfig);
        }
    }

    @Nullable
    private static String resolveAnnotationClassValue(@NotNull PsiAnnotationMemberValue value,
                                                      @NotNull PsiClass ownerClass,
                                                      @NotNull Set<VirtualFile> trackedJavaFiles,
                                                      @NotNull FileDocumentManager fdm,
                                                      @NotNull PsiDocumentManager psiDocManager) {
        if (!(value instanceof PsiExpression)) return null;
        SpringStaticEval.StaticResult<String> res = SpringStaticEval.resolveStaticClassFqn(
                (PsiExpression) value, ownerClass, trackedJavaFiles, fdm, psiDocManager, new HashSet<>());
        if (res.uncertain || res.value == null || res.value.isBlank()) return null;
        return res.value;
    }

    private static final class XmlBeanDef {
        final @Nullable XmlTag tag; // null when ambiguous duplicate id in same file
        final boolean gated;

        XmlBeanDef(@Nullable XmlTag tag, boolean gated) {
            this.tag = tag;
            this.gated = gated;
        }
    }

    private static void indexXmlBeansById(@NotNull XmlTag beansTag,
                                          boolean parentProfileGated,
                                          @NotNull Map<String, XmlBeanDef> beansById) {
        String profileAttr = beansTag.getAttributeValue("profile");
        boolean gated = parentProfileGated || (profileAttr != null && !profileAttr.isBlank());
        for (XmlTag sub : beansTag.getSubTags()) {
            String local = sub.getLocalName();
            if ("beans".equals(local)) {
                indexXmlBeansById(sub, gated, beansById);
                continue;
            }
            if (!"bean".equals(local)) continue;
            String id = sub.getAttributeValue("id");
            if (id != null && !id.isBlank()) {
                String trimmed = id.trim();
                beansById.merge(trimmed, new XmlBeanDef(sub, gated),
                        (a, b) -> new XmlBeanDef(null, a.gated || b.gated));
            }
        }
    }

    private static final class XmlPropValue {
        enum Kind { ABSENT, NULL, KNOWN, DYNAMIC }

        static final XmlPropValue ABSENT = new XmlPropValue(Kind.ABSENT, Collections.emptyList());
        static final XmlPropValue NULL = new XmlPropValue(Kind.NULL, Collections.emptyList());
        static final XmlPropValue DYNAMIC = new XmlPropValue(Kind.DYNAMIC, Collections.emptyList());

        final Kind kind;
        final List<String> values;

        private XmlPropValue(Kind kind, List<String> values) {
            this.kind = kind;
            this.values = values;
        }

        static XmlPropValue knownSingle(@NotNull String value) {
            return new XmlPropValue(Kind.KNOWN, Collections.singletonList(value));
        }

        static XmlPropValue knownList(@NotNull List<String> values) {
            return new XmlPropValue(Kind.KNOWN, values);
        }

        @Nullable
        String firstValue() {
            return values.isEmpty() ? null : values.get(0);
        }
    }

    private static void collectSpringBeansTag(@NotNull XmlTag beansTag,
                                              boolean parentProfileGated,
                                              @NotNull VirtualFile vf,
                                              @Nullable Module module,
                                              @NotNull Map<String, XmlBeanDef> beansById,
                                              int[] xmlBeanIdx,
                                              @NotNull List<MapperScanEntry> mapperScans,
                                              @NotNull Map<String, List<FactoryBeanEntry>> factoryBeans,
                                              @NotNull List<DynamicRegistrationEntry> dynamicRegistrations,
                                              @NotNull List<TypeAliasPackageEntry> typeAliasPackages,
                                              @NotNull List<TypeAliasClassEntry> typeAliasClasses,
                                              @NotNull List<MapperLocationEntry> mapperLocations,
                                              boolean[] hasDynamicScan,
                                              boolean[] hasSpringConfig) {
        String profileAttr = beansTag.getAttributeValue("profile");
        boolean gated = parentProfileGated || (profileAttr != null && !profileAttr.isBlank());
        for (XmlTag sub : beansTag.getSubTags()) {
            String local = sub.getLocalName();
            if ("beans".equals(local)) {
                collectSpringBeansTag(sub, gated, vf, module, beansById, xmlBeanIdx,
                        mapperScans, factoryBeans, dynamicRegistrations,
                        typeAliasPackages, typeAliasClasses, mapperLocations, hasDynamicScan, hasSpringConfig);
                continue;
            }
            if ("scan".equals(local) && MYBATIS_SPRING_NS.equals(sub.getNamespace())) {
                hasSpringConfig[0] = true;
                parseMyBatisXmlScanTag(sub, gated, vf, module, mapperScans, hasDynamicScan);
                continue;
            }
            if (!"bean".equals(local)) continue;
            if ("true".equalsIgnoreCase(sub.getAttributeValue("abstract"))) continue;

            // Resolve parent bean inheritance chain (same file, non-cyclic)
            List<XmlTag> chain = new ArrayList<>();
            boolean hasExternalParent = false;
            boolean effectiveGated = gated;
            Set<XmlTag> seen = new HashSet<>();
            XmlTag cur = sub;
            while (cur != null && seen.add(cur) && chain.size() < 8) {
                chain.add(cur);
                String parentId = cur.getAttributeValue("parent");
                if (parentId == null || parentId.isBlank()) break;
                XmlBeanDef parentDef = beansById.get(parentId.trim());
                if (parentDef == null || parentDef.tag == null) {
                    hasExternalParent = true;
                    break;
                }
                if (parentDef.gated) effectiveGated = true;
                cur = parentDef.tag;
            }
            if (cur != null && cur.getAttributeValue("parent") != null
                    && !cur.getAttributeValue("parent").isBlank() && !hasExternalParent) {
                hasExternalParent = true; // cycle or depth cap
            }
            Collections.reverse(chain); // parent -> child order

            String beanClass = null;
            boolean hasFactoryMethod = false;
            for (XmlTag tag : chain) {
                String c = tag.getAttributeValue("class");
                if (c != null && !c.isBlank()) beanClass = c.trim();
                String fm = tag.getAttributeValue("factory-method");
                String fb = tag.getAttributeValue("factory-bean");
                if ((fm != null && !fm.isBlank()) || (fb != null && !fb.isBlank())) {
                    hasFactoryMethod = true;
                }
            }
            if (beanClass == null || beanClass.isBlank()) continue;
            int currentBeanIdx = xmlBeanIdx[0]++;

            if (MAPPER_SCANNER_CONFIGURER.equals(beanClass)
                    || beanClass.endsWith(".MapperScannerConfigurer")) {
                hasSpringConfig[0] = true;
                String label = "MapperScannerConfigurer in " + vf.getName();
                if (hasExternalParent || hasFactoryMethod) {
                    hasDynamicScan[0] = true;
                    mapperScans.add(new MapperScanEntry(
                            Collections.emptySet(), null, null, label, sub, module, true, effectiveGated));
                    continue;
                }
                XmlPropValue basePkgProp = readSpringScalarProperty(chain, "basePackage", true);
                XmlPropValue annClassProp = readSpringScalarProperty(chain, "annotationClass", false);
                XmlPropValue markerProp = readSpringScalarProperty(chain, "markerInterface", false);

                boolean filterUncertain = annClassProp.kind == XmlPropValue.Kind.DYNAMIC
                        || markerProp.kind == XmlPropValue.Kind.DYNAMIC;
                String annClassFqn = normalizeXmlAnnotationFilter(annClassProp);
                String markerIfaceFqn = normalizeXmlMarkerFilter(markerProp);

                boolean dynamic = filterUncertain || basePkgProp.kind == XmlPropValue.Kind.DYNAMIC;
                Set<String> pkgs = new LinkedHashSet<>();
                if (!filterUncertain && basePkgProp.kind == XmlPropValue.Kind.KNOWN && basePkgProp.firstValue() != null) {
                    for (String part : splitPackageList(basePkgProp.firstValue())) {
                        if (SpringStaticEval.containsPlaceholder(part)) dynamic = true;
                        else if (!part.isEmpty()) pkgs.add(part);
                    }
                }
                if (filterUncertain) {
                    pkgs.clear();
                    annClassFqn = null;
                    markerIfaceFqn = null;
                }
                if (dynamic) hasDynamicScan[0] = true;
                if (dynamic || !pkgs.isEmpty()) {
                    mapperScans.add(new MapperScanEntry(
                            pkgs, annClassFqn, markerIfaceFqn, label, sub, module, dynamic, effectiveGated));
                }
            } else if (MAPPER_FACTORY_BEAN.equals(beanClass)
                    || beanClass.endsWith(".MapperFactoryBean")) {
                hasSpringConfig[0] = true;
                if (hasFactoryMethod) {
                    dynamicRegistrations.add(new DynamicRegistrationEntry(module));
                    hasDynamicScan[0] = true;
                    continue;
                }
                XmlPropValue propVal = readSpringScalarProperty(chain, "mapperInterface", false);
                XmlPropValue effectiveVal = propVal.kind != XmlPropValue.Kind.ABSENT
                        ? propVal
                        : readMapperFactoryBeanCtorArg(chain);
                if (effectiveVal.kind == XmlPropValue.Kind.DYNAMIC
                        || (effectiveVal.kind == XmlPropValue.Kind.ABSENT && hasExternalParent)) {
                    dynamicRegistrations.add(new DynamicRegistrationEntry(module));
                    hasDynamicScan[0] = true;
                } else if (effectiveVal.kind == XmlPropValue.Kind.KNOWN) {
                    String clean = cleanFqnOrNull(effectiveVal.firstValue());
                    if (clean != null) {
                        factoryBeans.computeIfAbsent(clean, k -> new ArrayList<>())
                                .add(new FactoryBeanEntry(clean, "MapperFactoryBean in " + vf.getName(),
                                        sub, module, effectiveGated));
                    }
                }
            } else if (!effectiveGated && (SQL_SESSION_FACTORY_BEAN.equals(beanClass)
                    || MP_SQL_SESSION_FACTORY_BEAN.equals(beanClass)
                    || beanClass.endsWith(".SqlSessionFactoryBean")
                    || beanClass.endsWith(".MybatisSqlSessionFactoryBean"))) {
                hasSpringConfig[0] = true;
                if (hasExternalParent || hasFactoryMethod) continue;

                String sourceId = "xml:" + vf.getPath() + "#" + currentBeanIdx;
                XmlPropValue aliasPkgProp = readSpringScalarProperty(chain, "typeAliasesPackage", true);
                XmlPropValue superTypeProp = readSpringScalarProperty(chain, "typeAliasesSuperType", false);
                if (aliasPkgProp.kind == XmlPropValue.Kind.KNOWN
                        && aliasPkgProp.firstValue() != null) {
                    boolean uncertainSuper = superTypeProp.kind == XmlPropValue.Kind.DYNAMIC;
                    String superType = uncertainSuper
                            ? null
                            : SpringStaticEval.normalizeSuperType(
                                    superTypeProp.kind == XmlPropValue.Kind.KNOWN ? cleanFqnOrNull(superTypeProp.firstValue()) : null);
                    for (String part : splitPackageList(aliasPkgProp.firstValue())) {
                        if (!part.isEmpty() && !SpringStaticEval.containsPlaceholder(part)) {
                            typeAliasPackages.add(new TypeAliasPackageEntry(
                                    part, superType, module, sourceId, uncertainSuper));
                        }
                    }
                }

                XmlPropValue typeAliasesProp = readSpringListProperty(chain, "typeAliases");
                if (typeAliasesProp.kind == XmlPropValue.Kind.KNOWN) {
                    for (String rawFqn : typeAliasesProp.values) {
                        String clean = cleanFqnOrNull(rawFqn);
                        if (clean != null) {
                            typeAliasClasses.add(new TypeAliasClassEntry(clean, module, sourceId));
                        }
                    }
                }

                XmlPropValue locsProp = readSpringListProperty(chain, "mapperLocations");
                if (locsProp.kind == XmlPropValue.Kind.KNOWN) {
                    for (String loc : locsProp.values) {
                        if (!loc.isEmpty() && !SpringStaticEval.containsPlaceholder(loc)) {
                            mapperLocations.add(new MapperLocationEntry(loc, module, vf));
                        }
                    }
                }
            }
        }
    }

    private static void parseMyBatisXmlScanTag(@NotNull XmlTag scanTag,
                                               boolean gated,
                                               @NotNull VirtualFile vf,
                                               @Nullable Module module,
                                               @NotNull List<MapperScanEntry> mapperScans,
                                               boolean[] hasDynamicScan) {
        String basePackage = scanTag.getAttributeValue("base-package");
        String annAttr = scanTag.getAttributeValue("annotation");
        String markerAttr = scanTag.getAttributeValue("marker-interface");

        boolean filterUncertain = false;
        String annClassFqn = null;
        if (annAttr != null) {
            String trimmed = annAttr.trim();
            if (trimmed.isEmpty() || SpringStaticEval.containsPlaceholder(trimmed)) {
                filterUncertain = true;
            } else if (!"java.lang.annotation.Annotation".equals(trimmed)) {
                annClassFqn = trimmed;
            }
        }
        String markerIfaceFqn = null;
        if (markerAttr != null) {
            String trimmed = markerAttr.trim();
            if (trimmed.isEmpty() || SpringStaticEval.containsPlaceholder(trimmed)) {
                filterUncertain = true;
            } else if (!"java.lang.Class".equals(trimmed)) {
                markerIfaceFqn = trimmed;
            }
        }

        boolean dynamic = filterUncertain;
        Set<String> pkgs = new LinkedHashSet<>();
        if (!filterUncertain && basePackage != null) {
            for (String part : splitPackageList(basePackage)) {
                if (SpringStaticEval.containsPlaceholder(part)) dynamic = true;
                else if (!part.isEmpty()) pkgs.add(part);
            }
        }
        if (filterUncertain) {
            pkgs.clear();
            annClassFqn = null;
            markerIfaceFqn = null;
        }
        if (dynamic) hasDynamicScan[0] = true;
        if (dynamic || !pkgs.isEmpty()) {
            mapperScans.add(new MapperScanEntry(
                    pkgs, annClassFqn, markerIfaceFqn,
                    "<mybatis:scan> in " + vf.getName(), scanTag, module, dynamic, gated));
        }
    }

    @Nullable
    private static String normalizeXmlAnnotationFilter(@NotNull XmlPropValue prop) {
        if (prop.kind != XmlPropValue.Kind.KNOWN) return null;
        String clean = cleanFqnOrNull(prop.firstValue());
        return "java.lang.annotation.Annotation".equals(clean) ? null : clean;
    }

    @Nullable
    private static String normalizeXmlMarkerFilter(@NotNull XmlPropValue prop) {
        if (prop.kind != XmlPropValue.Kind.KNOWN) return null;
        String clean = cleanFqnOrNull(prop.firstValue());
        return "java.lang.Class".equals(clean) ? null : clean;
    }

    @NotNull
    private static XmlPropValue readSpringScalarProperty(@NotNull List<XmlTag> beanChain,
                                                         @NotNull String propertyName,
                                                         boolean allowPartialPlaceholders) {
        XmlPropValue result = XmlPropValue.ABSENT;
        for (XmlTag beanTag : beanChain) {
            // 1. Spring p: namespace attributes (p:prop="..." or p:prop-ref="...")
            for (XmlAttribute attr : beanTag.getAttributes()) {
                if (!isSpringPAttr(attr)) continue;
                String local = attr.getLocalName();
                if (propertyName.equals(local)) {
                    result = parseScalarStringAttr(attr.getValue(), allowPartialPlaceholders);
                } else if ((propertyName + "-ref").equals(local)) {
                    result = XmlPropValue.DYNAMIC;
                }
            }
            // 2. <property name="..."> subtags (override p: on same bean)
            for (XmlTag prop : beanTag.getSubTags()) {
                if (!"property".equals(prop.getLocalName())) continue;
                if (!propertyName.equals(prop.getAttributeValue("name"))) continue;
                result = parseScalarPropertyOrArgTag(prop, allowPartialPlaceholders);
            }
        }
        return result;
    }

    @NotNull
    private static XmlPropValue readSpringListProperty(@NotNull List<XmlTag> beanChain,
                                                       @NotNull String propertyName) {
        XmlPropValue result = XmlPropValue.ABSENT;
        for (XmlTag beanTag : beanChain) {
            for (XmlAttribute attr : beanTag.getAttributes()) {
                if (!isSpringPAttr(attr)) continue;
                String local = attr.getLocalName();
                if (propertyName.equals(local)) {
                    result = parseListStringAttr(attr.getValue());
                } else if ((propertyName + "-ref").equals(local)) {
                    result = XmlPropValue.DYNAMIC;
                }
            }
            for (XmlTag prop : beanTag.getSubTags()) {
                if (!"property".equals(prop.getLocalName())) continue;
                if (!propertyName.equals(prop.getAttributeValue("name"))) continue;
                result = parseListPropertyTag(prop);
            }
        }
        return result;
    }

    @NotNull
    private static XmlPropValue readMapperFactoryBeanCtorArg(@NotNull List<XmlTag> beanChain) {
        XmlPropValue result = XmlPropValue.ABSENT;
        for (XmlTag beanTag : beanChain) {
            // 1. Spring c: namespace attributes (c:mapperInterface, c:_0, c:_ and -ref variants)
            int cAttrCount = 0;
            XmlPropValue cVal = XmlPropValue.ABSENT;
            for (XmlAttribute attr : beanTag.getAttributes()) {
                if (!isSpringCAttr(attr)) continue;
                cAttrCount++;
                String local = attr.getLocalName();
                if ("mapperInterface".equals(local) || "_0".equals(local) || "_".equals(local)) {
                    cVal = parseScalarStringAttr(attr.getValue(), false);
                } else {
                    cVal = XmlPropValue.DYNAMIC;
                }
            }
            if (cAttrCount > 1) {
                result = XmlPropValue.DYNAMIC;
            } else if (cAttrCount == 1) {
                result = cVal;
            }

            // 2. <constructor-arg> subtags
            List<XmlTag> ctorArgs = new ArrayList<>();
            for (XmlTag sub : beanTag.getSubTags()) {
                if ("constructor-arg".equals(sub.getLocalName())) {
                    ctorArgs.add(sub);
                }
            }
            if (ctorArgs.size() > 1) {
                result = XmlPropValue.DYNAMIC;
            } else if (ctorArgs.size() == 1) {
                XmlTag arg = ctorArgs.get(0);
                String name = arg.getAttributeValue("name");
                String index = arg.getAttributeValue("index");
                String type = arg.getAttributeValue("type");
                boolean nameOk = name == null || name.isBlank() || "mapperInterface".equals(name.trim());
                boolean indexOk = index == null || index.isBlank() || "0".equals(index.trim());
                boolean typeOk = type == null || type.isBlank()
                        || "java.lang.Class".equals(type.trim()) || "Class".equals(type.trim());
                if (!nameOk || !indexOk || !typeOk) {
                    result = XmlPropValue.DYNAMIC;
                } else {
                    result = parseScalarPropertyOrArgTag(arg, false);
                }
            }
        }
        return result;
    }

    @NotNull
    private static XmlPropValue parseScalarPropertyOrArgTag(@NotNull XmlTag tag, boolean allowPartialPlaceholders) {
        if (tag.getAttribute("ref") != null) return XmlPropValue.DYNAMIC;
        XmlAttribute valAttr = tag.getAttribute("value");
        List<XmlTag> significant = new ArrayList<>();
        for (XmlTag sub : tag.getSubTags()) {
            if ("description".equals(sub.getLocalName())) continue;
            significant.add(sub);
        }
        if (significant.size() > 1) return XmlPropValue.DYNAMIC;
        if (valAttr != null) {
            if (!significant.isEmpty()) return XmlPropValue.DYNAMIC;
            return parseScalarStringAttr(valAttr.getValue(), allowPartialPlaceholders);
        }
        if (significant.isEmpty()) return XmlPropValue.DYNAMIC;
        XmlTag sub = significant.get(0);
        String local = sub.getLocalName();
        if ("null".equals(local)) {
            if (sub.getSubTags().length > 0 || !sub.getValue().getTrimmedText().isEmpty()) {
                return XmlPropValue.DYNAMIC;
            }
            return XmlPropValue.NULL;
        }
        if ("value".equals(local)) {
            if (!isSupportedXmlValueTag(sub)) return XmlPropValue.DYNAMIC;
            return parseScalarStringAttr(sub.getValue().getTrimmedText(), allowPartialPlaceholders);
        }
        // <ref>, <bean>, <idref>, <list>, etc. -> dynamic/non-static
        return XmlPropValue.DYNAMIC;
    }

    static boolean isSupportedXmlValueTag(@NotNull XmlTag valueTag) {
        if (valueTag.getSubTags().length > 0) return false;
        String typeAttr = valueTag.getAttributeValue("type");
        if (typeAttr == null || typeAttr.isBlank()) return true;
        String trimmed = typeAttr.trim();
        return "java.lang.Class".equals(trimmed)
                || "Class".equals(trimmed)
                || "java.lang.String".equals(trimmed)
                || "String".equals(trimmed);
    }

    @NotNull
    private static XmlPropValue parseScalarStringAttr(@Nullable String raw, boolean allowPartialPlaceholders) {
        if (raw == null) return XmlPropValue.DYNAMIC;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return XmlPropValue.DYNAMIC;
        if (!allowPartialPlaceholders && SpringStaticEval.containsPlaceholder(trimmed)) {
            return XmlPropValue.DYNAMIC;
        }
        return XmlPropValue.knownSingle(trimmed);
    }

    @NotNull
    private static XmlPropValue parseListPropertyTag(@NotNull XmlTag propTag) {
        if (propTag.getAttribute("ref") != null) return XmlPropValue.DYNAMIC;
        XmlAttribute valAttr = propTag.getAttribute("value");
        List<XmlTag> significant = new ArrayList<>();
        for (XmlTag sub : propTag.getSubTags()) {
            if ("description".equals(sub.getLocalName())) continue;
            significant.add(sub);
        }
        if (significant.size() > 1) return XmlPropValue.DYNAMIC;
        if (valAttr != null) {
            if (!significant.isEmpty()) return XmlPropValue.DYNAMIC;
            return parseListStringAttr(valAttr.getValue());
        }
        if (significant.isEmpty()) return XmlPropValue.DYNAMIC;
        XmlTag sub = significant.get(0);
        String local = sub.getLocalName();
        if ("null".equals(local)) {
            if (sub.getSubTags().length > 0 || !sub.getValue().getTrimmedText().isEmpty()) {
                return XmlPropValue.DYNAMIC;
            }
            return XmlPropValue.NULL;
        }
        List<String> items = new ArrayList<>();
        if ("value".equals(local)) {
            if (!isSupportedXmlValueTag(sub)) return XmlPropValue.DYNAMIC;
            String txt = sub.getValue().getTrimmedText();
            if (txt.isEmpty() || SpringStaticEval.containsPlaceholder(txt)) return XmlPropValue.DYNAMIC;
            for (String part : splitCommaOrSemicolon(txt)) {
                if (SpringStaticEval.containsPlaceholder(part)) return XmlPropValue.DYNAMIC;
                items.add(part);
            }
            return items.isEmpty() ? XmlPropValue.DYNAMIC : XmlPropValue.knownList(items);
        }
        if ("array".equals(local) || "list".equals(local) || "set".equals(local)) {
            for (XmlTag child : sub.getSubTags()) {
                if ("description".equals(child.getLocalName())) continue;
                if (!"value".equals(child.getLocalName()) || !isSupportedXmlValueTag(child)) {
                    return XmlPropValue.DYNAMIC;
                }
                String txt = child.getValue().getTrimmedText();
                if (txt.isEmpty() || SpringStaticEval.containsPlaceholder(txt)) return XmlPropValue.DYNAMIC;
                items.add(txt);
            }
            return XmlPropValue.knownList(items);
        }
        return XmlPropValue.DYNAMIC;
    }

    @NotNull
    private static XmlPropValue parseListStringAttr(@Nullable String raw) {
        if (raw == null || raw.isBlank()) return XmlPropValue.DYNAMIC;
        List<String> items = new ArrayList<>();
        for (String part : splitCommaOrSemicolon(raw)) {
            if (SpringStaticEval.containsPlaceholder(part)) return XmlPropValue.DYNAMIC;
            items.add(part);
        }
        return items.isEmpty() ? XmlPropValue.DYNAMIC : XmlPropValue.knownList(items);
    }

    static boolean isSpringPAttr(@NotNull XmlAttribute attr) {
        return SPRING_P_NS.equals(attr.getNamespace()) || attr.getName().startsWith("p:");
    }

    static boolean isSpringCAttr(@NotNull XmlAttribute attr) {
        return SPRING_C_NS.equals(attr.getNamespace()) || attr.getName().startsWith("c:");
    }

    private static final class ParsedBootFile {
        final VirtualFile vf;
        final @Nullable Module module;
        final Map<String, List<String>> props;

        ParsedBootFile(@NotNull VirtualFile vf, @Nullable Module module, @NotNull Map<String, List<String>> props) {
            this.vf = vf;
            this.module = module;
            this.props = props;
        }
    }

    private static final class SuperTypeResolution {
        static final SuperTypeResolution ABSENT = new SuperTypeResolution(false, null, false);
        static final SuperTypeResolution UNCERTAIN = new SuperTypeResolution(true, null, true);

        final boolean present;
        final @Nullable String fqn;
        final boolean uncertain;

        SuperTypeResolution(boolean present, @Nullable String fqn, boolean uncertain) {
            this.present = present;
            this.fqn = fqn;
            this.uncertain = uncertain;
        }
    }

    private static void mergeBootSuperType(@NotNull Map<Object, SuperTypeResolution> byMod,
                                           @NotNull Object modKey,
                                           @NotNull List<String> rawValues) {
        if (rawValues.isEmpty()) return;
        SuperTypeResolution current = byMod.getOrDefault(modKey, SuperTypeResolution.ABSENT);
        for (String raw : rawValues) {
            if (current.uncertain) break;
            if (raw == null || raw.isBlank() || SpringStaticEval.containsPlaceholder(raw)) {
                current = SuperTypeResolution.UNCERTAIN;
                break;
            }
            String norm = SpringStaticEval.normalizeSuperType(raw);
            if (!current.present) {
                current = new SuperTypeResolution(true, norm, false);
            } else if (!Objects.equals(current.fqn, norm)) {
                current = SuperTypeResolution.UNCERTAIN;
            }
        }
        byMod.put(modKey, current);
    }

    private static void extractBootProperties(@NotNull Map<String, List<String>> props,
                                              @NotNull VirtualFile vf,
                                              @Nullable Module module,
                                              @NotNull SuperTypeResolution mybatisSuper,
                                              @NotNull SuperTypeResolution mpSuper,
                                              @NotNull List<TypeAliasPackageEntry> typeAliasPackages,
                                              @NotNull List<MapperLocationEntry> mapperLocations,
                                              @NotNull Set<String> tablePrefixes,
                                              @NotNull Map<Module, List<String>> tablePrefixesByModule,
                                              @NotNull Set<String> logicDeleteFields,
                                              boolean[] hasSpringConfig) {
        String mybatisSourceId = "boot:" + vf.getPath() + ":mybatis";
        String mpSourceId = "boot:" + vf.getPath() + ":mybatis-plus";

        for (String val : valuesFor(props, "mybatis.type-aliases-package")) {
            hasSpringConfig[0] = true;
            for (String part : splitPackageList(val)) {
                if (!part.isEmpty() && !SpringStaticEval.containsPlaceholder(part)) {
                    typeAliasPackages.add(new TypeAliasPackageEntry(
                            part, mybatisSuper.uncertain ? null : mybatisSuper.fqn,
                            module, mybatisSourceId, mybatisSuper.uncertain));
                }
            }
        }
        for (String val : valuesFor(props, "mybatis-plus.type-aliases-package")) {
            hasSpringConfig[0] = true;
            for (String part : splitPackageList(val)) {
                if (!part.isEmpty() && !SpringStaticEval.containsPlaceholder(part)) {
                    typeAliasPackages.add(new TypeAliasPackageEntry(
                            part, mpSuper.uncertain ? null : mpSuper.fqn,
                            module, mpSourceId, mpSuper.uncertain));
                }
            }
        }

        for (String key : new String[]{"mybatis.mapper-locations", "mybatis-plus.mapper-locations"}) {
            for (String val : valuesFor(props, key)) {
                hasSpringConfig[0] = true;
                for (String loc : splitCommaOrSemicolon(val)) {
                    if (!loc.isEmpty() && !SpringStaticEval.containsPlaceholder(loc)) {
                        mapperLocations.add(new MapperLocationEntry(loc, module, vf));
                    }
                }
            }
        }

        for (String val : valuesFor(props, "mybatis-plus.global-config.db-config.table-prefix")) {
            hasSpringConfig[0] = true;
            String trimmed = val.trim();
            if (!trimmed.isEmpty() && !SpringStaticEval.containsPlaceholder(trimmed)) {
                tablePrefixes.add(trimmed);
                if (module != null) {
                    List<String> list = tablePrefixesByModule.computeIfAbsent(module, k -> new ArrayList<>());
                    if (!list.contains(trimmed)) list.add(trimmed);
                }
            }
        }

        for (String val : valuesFor(props, "mybatis-plus.global-config.db-config.logic-delete-field")) {
            hasSpringConfig[0] = true;
            String trimmed = val.trim();
            if (!trimmed.isEmpty() && !SpringStaticEval.containsPlaceholder(trimmed)) {
                logicDeleteFields.add(trimmed);
            }
        }
    }

    @NotNull
    private static List<String> valuesFor(@NotNull Map<String, List<String>> props, @NotNull String normalizedKey) {
        return props.getOrDefault(normalizedKey, Collections.emptyList());
    }

    @NotNull
    private static List<VirtualFile> findBootConfigFiles(@NotNull Project project) {
        GlobalSearchScope scope = GlobalSearchScope.projectScope(project);
        Set<String> matchedNames = new LinkedHashSet<>();
        FilenameIndex.processAllFileNames(name -> {
            if (isSpringBootConfigFileName(name)) {
                matchedNames.add(name);
            }
            return true;
        }, scope, null);

        Set<VirtualFile> files = new LinkedHashSet<>();
        for (String name : matchedNames) {
            files.addAll(FilenameIndex.getVirtualFilesByName(project, name, scope));
        }
        List<VirtualFile> sorted = new ArrayList<>(files);
        sorted.sort(Comparator.comparing(VirtualFile::getPath));
        return sorted;
    }

    static boolean isSpringBootConfigFileName(@Nullable String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        if (!(lower.endsWith(".properties") || lower.endsWith(".yml") || lower.endsWith(".yaml"))) {
            return false;
        }
        String base = lower.substring(0, lower.lastIndexOf('.'));
        // Only index base unconditional config files; never guess runtime profile activation
        // from application-<profile>.* or bootstrap-<profile>.*.
        return base.equals("application") || base.equals("bootstrap");
    }

    /**
     * Parses a Spring Boot {@code .properties}, {@code .yml}, or {@code .yaml} config file
     * into normalized kebab-case keys mapped to string values (pure JDK 11, zero external libs).
     */
    @NotNull
    public static Map<String, List<String>> parseConfigFile(@NotNull String fileName, @NotNull String content) {
        String lower = fileName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".properties")) {
            return parseProperties(content);
        }
        if (lower.endsWith(".yml") || lower.endsWith(".yaml")) {
            return parseYaml(content);
        }
        return Collections.emptyMap();
    }

    @NotNull
    private static Map<String, List<String>> parseProperties(@NotNull String content) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        Map<String, List<String>> section = new LinkedHashMap<>();
        String[] rawLines = content.split("\\r?\\n");
        StringBuilder logical = new StringBuilder();
        for (String raw : rawLines) {
            String trimmed = raw.trim();
            if (logical.length() == 0 && (trimmed.equals("#---") || trimmed.equals("!---"))) {
                mergeIfUnconditionalSection(section, out);
                section = new LinkedHashMap<>();
                continue;
            }
            if (logical.length() == 0 && (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!"))) {
                continue;
            }
            boolean cont = raw.endsWith("\\") && !raw.endsWith("\\\\");
            if (cont) {
                logical.append(raw, 0, raw.length() - 1);
                continue;
            }
            logical.append(trimmed);
            String line = logical.toString().trim();
            logical.setLength(0);
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("!")) continue;

            int sep = findPropertySeparator(line);
            if (sep <= 0) continue;
            String rawKey = line.substring(0, sep).trim();
            String rawVal = line.substring(sep + 1).trim();
            // Support indexed list syntax: mybatis.mapper-locations[0]=...
            rawKey = rawKey.replaceAll("\\[\\d+]", "");
            String normKey = normalizeBootKey(rawKey);
            if (!normKey.isEmpty() && !rawVal.isEmpty()) {
                section.computeIfAbsent(normKey, k -> new ArrayList<>()).add(unquote(rawVal));
            }
        }
        mergeIfUnconditionalSection(section, out);
        return out;
    }

    private static void mergeIfUnconditionalSection(@NotNull Map<String, List<String>> section,
                                                    @NotNull Map<String, List<String>> out) {
        if (section.isEmpty()) return;
        // Skip profile/cloud-platform-gated documents rather than guessing runtime activation.
        if (section.containsKey("spring.config.activate.on-profile")
                || section.containsKey("spring.config.activate.on-cloud-platform")
                || section.containsKey("spring.config.activate.on-platform")
                || section.containsKey("spring.profiles")
                || section.containsKey("spring.profiles.active")
                || section.containsKey("spring.profiles.include")
                || section.containsKey("spring.profiles.default")) {
            return;
        }
        for (Map.Entry<String, List<String>> e : section.entrySet()) {
            out.computeIfAbsent(e.getKey(), k -> new ArrayList<>()).addAll(e.getValue());
        }
    }

    private static int findPropertySeparator(@NotNull String line) {
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (c == '\\') {
                i++;
                continue;
            }
            if (c == '=' || c == ':') return i;
        }
        return -1;
    }

    @NotNull
    private static Map<String, List<String>> parseYaml(@NotNull String content) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        Map<String, List<String>> docOut = new LinkedHashMap<>();
        Deque<int[]> indentStack = new ArrayDeque<>();
        Deque<String> keyStack = new ArrayDeque<>();

        String[] lines = content.split("\\r?\\n");
        for (String raw : lines) {
            String stripped = stripYamlComment(raw);
            if (stripped.trim().isEmpty()) continue;
            String trimmed = stripped.trim();
            if (trimmed.equals("---") || trimmed.equals("...")) {
                mergeIfUnconditionalSection(docOut, out);
                docOut = new LinkedHashMap<>();
                indentStack.clear();
                keyStack.clear();
                continue;
            }

            int indent = countLeadingSpaces(stripped);

            // YAML sequence item: "- value"
            if (trimmed.startsWith("- ") || trimmed.equals("-")) {
                while (!indentStack.isEmpty() && indentStack.peek()[0] >= indent) {
                    // Sequence items may be aligned at the same indent as their parent key in YAML
                    if (indentStack.peek()[0] == indent && !keyStack.isEmpty()) {
                        break;
                    }
                    indentStack.pop();
                    keyStack.pop();
                }
                if (!keyStack.isEmpty() && trimmed.length() > 2) {
                    String itemVal = unquote(trimmed.substring(2).trim());
                    if (!itemVal.isEmpty()) {
                        String fullKey = normalizeBootKey(joinKeyStack(keyStack));
                        docOut.computeIfAbsent(fullKey, k -> new ArrayList<>()).add(itemVal);
                    }
                }
                continue;
            }

            int colon = findYamlColon(trimmed);
            if (colon <= 0) continue;

            String keyPart = unquote(trimmed.substring(0, colon).trim());
            String valPart = trimmed.substring(colon + 1).trim();

            while (!indentStack.isEmpty() && indentStack.peek()[0] >= indent) {
                indentStack.pop();
                keyStack.pop();
            }

            indentStack.push(new int[]{indent});
            keyStack.push(keyPart);

            if (!valPart.isEmpty()) {
                String fullKey = normalizeBootKey(joinKeyStack(keyStack));
                if (valPart.startsWith("[") && valPart.endsWith("]")) {
                    String inner = valPart.substring(1, valPart.length() - 1);
                    for (String item : inner.split(",")) {
                        String cleaned = unquote(item.trim());
                        if (!cleaned.isEmpty()) {
                            docOut.computeIfAbsent(fullKey, k -> new ArrayList<>()).add(cleaned);
                        }
                    }
                } else {
                    String cleaned = unquote(valPart);
                    if (!cleaned.isEmpty()) {
                        docOut.computeIfAbsent(fullKey, k -> new ArrayList<>()).add(cleaned);
                    }
                }
            }
        }
        mergeIfUnconditionalSection(docOut, out);
        return out;
    }

    @NotNull
    private static String joinKeyStack(@NotNull Deque<String> stack) {
        List<String> parts = new ArrayList<>(stack);
        Collections.reverse(parts);
        return String.join(".", parts);
    }

    private static int countLeadingSpaces(@NotNull String line) {
        int i = 0;
        while (i < line.length() && (line.charAt(i) == ' ' || line.charAt(i) == '\t')) {
            i++;
        }
        return i;
    }

    @NotNull
    private static String stripYamlComment(@NotNull String line) {
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"' && i + 1 < line.length()) {
                    i++;
                    continue;
                }
                if (c == quote) quote = 0;
            } else {
                if (c == '\'' || c == '"') {
                    quote = c;
                } else if (c == '#' && (i == 0 || Character.isWhitespace(line.charAt(i - 1)))) {
                    return line.substring(0, i);
                }
            }
        }
        return line;
    }

    private static int findYamlColon(@NotNull String trimmed) {
        char quote = 0;
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == ':' && (i + 1 == trimmed.length() || Character.isWhitespace(trimmed.charAt(i + 1)))) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Normalizes Spring Boot relaxed binding keys (camelCase / underscore -> kebab-case, lowercase).
     * Example: {@code mybatisPlus.typeAliasesPackage} -> {@code mybatis-plus.type-aliases-package}.
     */
    @NotNull
    public static String normalizeBootKey(@NotNull String rawKey) {
        StringBuilder sb = new StringBuilder(rawKey.length() + 8);
        for (int i = 0; i < rawKey.length(); i++) {
            char c = rawKey.charAt(i);
            if (c == '_') {
                sb.append('-');
            } else if (Character.isUpperCase(c)) {
                if (sb.length() > 0 && sb.charAt(sb.length() - 1) != '.' && sb.charAt(sb.length() - 1) != '-') {
                    sb.append('-');
                }
                sb.append(Character.toLowerCase(c));
            } else {
                sb.append(Character.toLowerCase(c));
            }
        }
        return sb.toString();
    }

    @NotNull
    private static String unquote(@NotNull String s) {
        if (s.length() >= 2) {
            char first = s.charAt(0);
            char last = s.charAt(s.length() - 1);
            if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
                return s.substring(1, s.length() - 1).trim();
            }
        }
        return s;
    }

    @NotNull
    private static List<PsiAnnotationMemberValue> unwrapArray(@NotNull PsiAnnotationMemberValue value) {
        if (value instanceof PsiArrayInitializerMemberValue) {
            return Arrays.asList(((PsiArrayInitializerMemberValue) value).getInitializers());
        }
        return Collections.singletonList(value);
    }

    @NotNull
    public static List<String> splitPackageList(@NotNull String raw) {
        List<String> out = new ArrayList<>();
        for (String part : raw.split("[,;\\s]+")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) out.add(trimmed);
        }
        return out;
    }

    @NotNull
    private static List<String> splitCommaOrSemicolon(@NotNull String raw) {
        List<String> out = new ArrayList<>();
        for (String part : raw.split("[,;]+")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) out.add(trimmed);
        }
        return out;
    }

    @Nullable
    private static String cleanFqnOrNull(@Nullable String raw) {
        if (raw == null || raw.isBlank() || SpringStaticEval.containsPlaceholder(raw)) return null;
        return raw.trim();
    }

    @Nullable
    private static String readCurrentText(@NotNull VirtualFile vf,
                                          @NotNull FileDocumentManager fdm,
                                          @NotNull PsiManager psiManager) {
        Document doc = fdm.getCachedDocument(vf);
        if (doc != null) return doc.getText();
        PsiFile psiFile = psiManager.findFile(vf);
        if (psiFile != null) return psiFile.getText();
        try {
            return VfsUtilCore.loadText(vf);
        } catch (IOException ignored) {
            return null;
        }
    }
}
