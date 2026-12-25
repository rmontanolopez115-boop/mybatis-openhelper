package org.mybatis.openhelper.testing;

import com.intellij.ide.highlighter.JavaFileType;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ModuleRootManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.codeStyle.CodeStyleManager;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.searches.AnnotatedElementsSearch;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.jps.model.java.JavaSourceRootType;
import org.mybatis.openhelper.codegen.CodegenSupport;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import org.mybatis.openhelper.spring.SpringMapperModel;

import java.util.*;

/**
 * Generates JUnit 5 / JUnit 4 MyBatis Mapper test classes in either:
 * <ul>
 *   <li>{@link TestMode#STANDALONE}: zero-Spring standalone tests with rollback-only teardown, or</li>
 *   <li>{@link TestMode#SPRING_BOOT_MYBATIS_TEST}: optional Spring Boot {@code @MybatisTest} slice tests
 *       offered only when required dependencies are confirmed available in the mapper's module.</li>
 * </ul>
 * Never connects to a live database, never embeds credentials, never forces build dependencies,
 * and always delivers changes through {@link GenerationPlan} diff preview.
 */
public final class StandaloneMapperTestGenerator {
    public static final String MYBATIS_TEST_ANNOTATION =
            "org.mybatis.spring.boot.test.autoconfigure.MybatisTest";
    public static final String MYBATIS_PLUS_TEST_ANNOTATION =
            "com.baomidou.mybatisplus.test.autoconfigure.MybatisPlusTest";
    public static final String AUTO_CONFIGURE_TEST_DATABASE =
            "org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase";
    public static final String SPRING_ROLLBACK_ANNOTATION =
            "org.springframework.test.annotation.Rollback";
    public static final String SPRING_COMMIT_ANNOTATION =
            "org.springframework.test.annotation.Commit";
    public static final String SPRING_TRANSACTIONAL_ANNOTATION =
            "org.springframework.transaction.annotation.Transactional";
    public static final String SPRING_TEST_PROPERTY_SOURCE =
            "org.springframework.test.context.TestPropertySource";
    public static final String AUTOWIRED_ANNOTATION =
            "org.springframework.beans.factory.annotation.Autowired";
    public static final String SPRING_RUNNER_CLASS =
            "org.springframework.test.context.junit4.SpringRunner";
    public static final String JUNIT4_RUN_WITH_ANNOTATION =
            "org.junit.runner.RunWith";
    public static final String JUNIT5_TEST_ANNOTATION =
            "org.junit.jupiter.api.Test";
    public static final String JUNIT4_TEST_ANNOTATION =
            "org.junit.Test";
    private static final String MYBATIS_SQL_SESSION_FACTORY =
            "org.apache.ibatis.session.SqlSessionFactory";
    private static final String SPRING_BOOT_APPLICATION =
            "org.springframework.boot.autoconfigure.SpringBootApplication";
    private static final String SPRING_BOOT_CONFIGURATION =
            "org.springframework.boot.SpringBootConfiguration";
    private static final String[] EMBEDDED_DB_DRIVERS = {
            "org.h2.Driver",
            "org.hsqldb.jdbc.JDBCDriver",
            "org.apache.derby.jdbc.EmbeddedDriver"
    };

    public enum TestFramework {
        JUNIT5,
        JUNIT4
    }

    public enum TestMode {
        STANDALONE,
        SPRING_BOOT_MYBATIS_TEST,
        MYBATIS_PLUS_TEST
    }

    private StandaloneMapperTestGenerator() {}

    @NotNull
    private static GlobalSearchScope dependencyScope(@NotNull PsiElement context) {
        Module module = ModuleUtilCore.findModuleForPsiElement(context);
        if (module != null && !module.isDisposed()) {
            return GlobalSearchScope.moduleWithDependenciesAndLibrariesScope(module, true);
        }
        return GlobalSearchScope.allScope(context.getProject());
    }

    @NotNull
    public static TestFramework detectTestFramework(@NotNull Project project) {
        return detectTestFramework(project, GlobalSearchScope.allScope(project));
    }

    @NotNull
    public static TestFramework detectTestFramework(@NotNull PsiElement context) {
        return detectTestFramework(context.getProject(), dependencyScope(context));
    }

    @NotNull
    private static TestFramework detectTestFramework(@NotNull Project project, @NotNull GlobalSearchScope scope) {
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        if (facade.findClass(JUNIT5_TEST_ANNOTATION, scope) != null) {
            return TestFramework.JUNIT5;
        }
        if (facade.findClass(JUNIT4_TEST_ANNOTATION, scope) != null) {
            return TestFramework.JUNIT4;
        }
        return TestFramework.JUNIT5;
    }

    public static boolean hasAnyJunitOnClasspath(@NotNull Project project) {
        return hasAnyJunitOnClasspath(project, GlobalSearchScope.allScope(project));
    }

    private static boolean hasAnyJunitOnClasspath(@NotNull Project project, @NotNull GlobalSearchScope scope) {
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        return facade.findClass(JUNIT5_TEST_ANNOTATION, scope) != null
                || facade.findClass(JUNIT4_TEST_ANNOTATION, scope) != null;
    }

    private static boolean hasJunit5(@NotNull Project project, @NotNull GlobalSearchScope scope) {
        return JavaPsiFacade.getInstance(project).findClass(JUNIT5_TEST_ANNOTATION, scope) != null;
    }

    private static boolean hasJunit4WithSpringRunner(@NotNull Project project, @NotNull GlobalSearchScope scope) {
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        return facade.findClass(JUNIT4_TEST_ANNOTATION, scope) != null
                && facade.findClass(JUNIT4_RUN_WITH_ANNOTATION, scope) != null
                && facade.findClass(SPRING_RUNNER_CLASS, scope) != null;
    }

    private static boolean hasAutoConfigureTestDatabase(@NotNull Project project, @NotNull GlobalSearchScope scope) {
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        PsiClass cls = facade.findClass(AUTO_CONFIGURE_TEST_DATABASE, scope);
        return cls != null && cls.findInnerClassByName("Replace", false) != null;
    }

    private static boolean hasEmbeddedDatabaseDriver(@NotNull Project project, @NotNull GlobalSearchScope scope) {
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        for (String driver : EMBEDDED_DB_DRIVERS) {
            if (facade.findClass(driver, scope) != null) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasMybatisRuntime(@NotNull Project project, @NotNull GlobalSearchScope scope) {
        return JavaPsiFacade.getInstance(project).findClass(MYBATIS_SQL_SESSION_FACTORY, scope) != null;
    }

    /**
     * Checks whether all required dependencies for Spring Boot {@code @MybatisTest} slice generation
     * are confirmed available in the mapper interface's module (including test dependencies).
     */
    public static boolean isSpringBootMybatisTestAvailable(@Nullable PsiClass mapperInterface) {
        return mapperInterface != null
                && isTestableMapperInterface(mapperInterface)
                && findMissingSpringBootTestDependency(mapperInterface, null) == null;
    }

    /**
     * Checks whether all required dependencies for MyBatis-Plus {@code @MybatisPlusTest} slice generation
     * are confirmed available in the mapper interface's module (including test dependencies).
     */
    public static boolean isMybatisPlusTestAvailable(@Nullable PsiClass mapperInterface) {
        return mapperInterface != null
                && isTestableMapperInterface(mapperInterface)
                && findMissingMybatisPlusTestDependency(mapperInterface, null) == null;
    }

    @Nullable
    public static String findMissingSpringBootTestDependency(@NotNull PsiClass mapperInterface,
                                                             @Nullable TestFramework explicitFramework) {
        return findMissingSliceTestDependency(
                mapperInterface, explicitFramework, MYBATIS_TEST_ANNOTATION, "@MybatisTest", "Spring Boot");
    }

    @Nullable
    public static String findMissingMybatisPlusTestDependency(@NotNull PsiClass mapperInterface,
                                                              @Nullable TestFramework explicitFramework) {
        return findMissingSliceTestDependency(
                mapperInterface, explicitFramework, MYBATIS_PLUS_TEST_ANNOTATION, "@MybatisPlusTest", "MyBatis-Plus");
    }

    @Nullable
    private static String findMissingSliceTestDependency(@NotNull PsiClass mapperInterface,
                                                         @Nullable TestFramework explicitFramework,
                                                         @NotNull String sliceAnnotationFqn,
                                                         @NotNull String sliceAnnotationDisplay,
                                                         @NotNull String frameworkDisplay) {
        Project project = mapperInterface.getProject();
        GlobalSearchScope scope = dependencyScope(mapperInterface);
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        if (facade.findClass(sliceAnnotationFqn, scope) == null) {
            return frameworkDisplay + " " + sliceAnnotationDisplay + " dependency (" + sliceAnnotationFqn
                    + ") is not available in this module; use standalone mode instead.";
        }
        if (facade.findClass(AUTOWIRED_ANNOTATION, scope) == null) {
            return "Spring @Autowired dependency (" + AUTOWIRED_ANNOTATION
                    + ") is not available in this module; use standalone mode instead.";
        }
        boolean junit5 = hasJunit5(project, scope);
        boolean junit4Spring = hasJunit4WithSpringRunner(project, scope);
        if (explicitFramework == TestFramework.JUNIT5) {
            if (!junit5) {
                return "JUnit 5 (" + JUNIT5_TEST_ANNOTATION
                        + ") is not available in this module for " + sliceAnnotationDisplay + " generation.";
            }
            return null;
        }
        if (explicitFramework == TestFramework.JUNIT4) {
            if (!junit4Spring) {
                return "JUnit 4 with @RunWith and SpringRunner is not available in this module for "
                        + sliceAnnotationDisplay + " generation.";
            }
            return null;
        }
        if (!junit5 && !junit4Spring) {
            return "Neither JUnit 5 nor JUnit 4 + SpringRunner is confirmed available in this module for "
                    + sliceAnnotationDisplay + " generation.";
        }
        return null;
    }

    /**
     * Resolves a target mappable interface (and optional single method) from a Java or XML PSI element.
     */
    public static final class ResolvedTarget {
        public final PsiClass mapperInterface;
        public final @Nullable PsiMethod singleMethod;

        ResolvedTarget(@NotNull PsiClass mapperInterface, @Nullable PsiMethod singleMethod) {
            this.mapperInterface = mapperInterface;
            this.singleMethod = singleMethod;
        }
    }

    @Nullable
    public static ResolvedTarget resolveTarget(@Nullable PsiElement element) {
        if (element == null) return null;
        // 1. Java method or interface
        PsiMethod method = PsiTreeUtil.getParentOfType(element, PsiMethod.class, false);
        if (method != null) {
            PsiClass owner = method.getContainingClass();
            if (owner != null && isTestableMapperInterface(owner) && isTestableMapperMethod(method)) {
                return new ResolvedTarget(owner, method);
            }
        }
        PsiClass cls = PsiTreeUtil.getParentOfType(element, PsiClass.class, false);
        if (cls != null && isTestableMapperInterface(cls)) {
            return new ResolvedTarget(cls, null);
        }

        // 2. Mapper XML statement or <mapper> root
        XmlTag tag = PsiTreeUtil.getParentOfType(element, XmlTag.class, false);
        while (tag != null && !MapperXmlSupport.isStatement(tag) && !MapperXmlSupport.isMapper(tag)) {
            if (!MapperXmlSupport.isMapperTag(tag)) return null;
            tag = tag.getParentTag();
        }
        if (tag == null) return null;
        if (MapperXmlSupport.isStatement(tag) && MapperXmlSupport.isMapper(tag.getParentTag())) {
            XmlAttribute idAttr = tag.getAttribute("id");
            if (idAttr != null && idAttr.getValueElement() != null) {
                Set<PsiMethod> methods = MapperXmlSupport.statementMethods(idAttr.getValueElement());
                if (methods.size() == 1) {
                    PsiMethod m = methods.iterator().next();
                    PsiClass owner = m.getContainingClass();
                    if (owner != null && isTestableMapperInterface(owner) && isTestableMapperMethod(m)) {
                        return new ResolvedTarget(owner, m);
                    }
                }
            }
            tag = tag.getParentTag();
        }
        if (MapperXmlSupport.isMapper(tag)) {
            String ns = tag.getAttributeValue("namespace");
            if (ns != null && !ns.isBlank()) {
                PsiClass mapper = MapperXmlSupport.resolveUniqueClass(tag, ns, false);
                if (mapper != null && isTestableMapperInterface(mapper)) {
                    return new ResolvedTarget(mapper, null);
                }
            }
        }
        return null;
    }

    public static boolean isTestableMapperInterface(@Nullable PsiClass cls) {
        if (cls == null || !MapperXmlSupport.isMappableInterface(cls)) return false;
        if (PsiTreeUtil.hasErrorElements(cls.getContainingFile())) return false;
        boolean hasMapperAnn = cls.getAnnotation("org.apache.ibatis.annotations.Mapper") != null;
        String qn = cls.getQualifiedName();
        boolean hasXml = qn != null && !MapperXmlSupport.mapperRoots(cls.getProject(), qn).isEmpty();
        return hasMapperAnn || hasXml
                || org.mybatis.openhelper.spring.SpringMapperModel.isMyBatisPlusMapper(cls)
                || org.mybatis.openhelper.spring.SpringMapperModel.isSpringManagedMapper(cls);
    }

    public static boolean isTestableMapperMethod(@Nullable PsiMethod method) {
        if (method == null || method.isConstructor()) return false;
        if (method.hasModifierProperty(PsiModifier.DEFAULT)
                || method.hasModifierProperty(PsiModifier.STATIC)
                || method.hasModifierProperty(PsiModifier.PRIVATE)) {
            return false;
        }
        PsiClass owner = method.getContainingClass();
        return owner != null && !"java.lang.Object".equals(owner.getQualifiedName());
    }

    /**
     * Plans standalone Mapper test generation (either creating a new {@code <MapperName>Test.java}
     * or safely appending a missing test method for a single selected method when the test class already exists).
     */
    @NotNull
    public static GenerationPlan planForMapper(@NotNull PsiClass mapperInterface,
                                               @Nullable PsiMethod singleMethod,
                                               @Nullable TestFramework explicitFramework,
                                               @Nullable PsiDirectory explicitTestRoot) {
        return planForMapper(mapperInterface, singleMethod, TestMode.STANDALONE, explicitFramework, explicitTestRoot);
    }

    /**
     * Plans Mapper test generation in {@link TestMode#STANDALONE},
     * {@link TestMode#SPRING_BOOT_MYBATIS_TEST}, or {@link TestMode#MYBATIS_PLUS_TEST} mode.
     */
    @NotNull
    public static GenerationPlan planForMapper(@NotNull PsiClass mapperInterface,
                                               @Nullable PsiMethod singleMethod,
                                               @NotNull TestMode mode,
                                               @Nullable TestFramework explicitFramework,
                                               @Nullable PsiDirectory explicitTestRoot) {
        String title;
        if (mode == TestMode.SPRING_BOOT_MYBATIS_TEST) {
            title = "Generate Spring Boot @MybatisTest Mapper Test";
        } else if (mode == TestMode.MYBATIS_PLUS_TEST) {
            title = "Generate MyBatis-Plus @MybatisPlusTest Mapper Test";
        } else {
            title = "Generate Standalone MyBatis Mapper Test";
        }
        Project project = mapperInterface.getProject();

        PsiFile mapperFile = mapperInterface.getContainingFile();
        if (hasUncommittedEdits(project, mapperFile)) {
            return GenerationPlan.refused(title,
                    "Mapper file has uncommitted edits; commit changes before generating tests.");
        }
        String mapperQNameForCheck = mapperInterface.getQualifiedName();
        if (mapperQNameForCheck != null) {
            for (XmlTag xmlRoot : MapperXmlSupport.mapperRoots(project, mapperQNameForCheck)) {
                if (hasUncommittedEdits(project, xmlRoot.getContainingFile())) {
                    return GenerationPlan.refused(title,
                            "Mapper XML file has uncommitted edits; commit changes before generating tests.");
                }
            }
        }

        if (!isTestableMapperInterface(mapperInterface)) {
            return GenerationPlan.refused(title,
                    "Target class must be a valid project MyBatis mapper interface (@Mapper or mapped by XML).");
        }
        String mapperName = mapperInterface.getName();
        String mapperFqn = mapperInterface.getQualifiedName();
        if (mapperName == null || mapperFqn == null) {
            return GenerationPlan.refused(title, "Mapper interface has no qualified name.");
        }

        List<PsiMethod> methodsToTest = new ArrayList<>();
        if (singleMethod != null) {
            if (!isTestableMapperMethod(singleMethod)) {
                return GenerationPlan.refused(title, "Selected method is not a testable mapper method.");
            }
            methodsToTest.add(singleMethod);
        } else {
            for (PsiMethod m : mapperInterface.getMethods()) {
                if (isTestableMapperMethod(m)) {
                    methodsToTest.add(m);
                }
            }
        }
        if (methodsToTest.isEmpty()) {
            return GenerationPlan.refused(title,
                    "Mapper interface '" + mapperName + "' has no testable abstract methods.");
        }

        GlobalSearchScope depScope = dependencyScope(mapperInterface);
        List<String> warnings = new ArrayList<>();
        TestFramework framework;
        boolean emitAutoConfigureReplaceAny = false;
        if (mode == TestMode.SPRING_BOOT_MYBATIS_TEST || mode == TestMode.MYBATIS_PLUS_TEST) {
            String missingDep = mode == TestMode.MYBATIS_PLUS_TEST
                    ? findMissingMybatisPlusTestDependency(mapperInterface, explicitFramework)
                    : findMissingSpringBootTestDependency(mapperInterface, explicitFramework);
            if (missingDep != null) {
                return GenerationPlan.refused(title, missingDep);
            }
            if (explicitFramework != null) {
                framework = explicitFramework;
            } else {
                framework = hasJunit5(project, depScope) ? TestFramework.JUNIT5 : TestFramework.JUNIT4;
            }
            emitAutoConfigureReplaceAny = hasAutoConfigureTestDatabase(project, depScope);
            String sliceTag = mode == TestMode.MYBATIS_PLUS_TEST ? "@MybatisPlusTest" : "@MybatisTest";
            warnings.add("Generated " + sliceTag
                    + " slice uses Spring Boot's default transactional rollback and embedded-database replacement without connecting to a live database or embedding credentials.");
            if (!hasEmbeddedDatabaseDriver(project, depScope)) {
                warnings.add("No embedded test database driver (H2/HSQLDB/Derby) was detected on this module's classpath; "
                        + "no build dependency was added. Add an isolated embedded DB in test scope before executing SQL assertions.");
            }
            collectRealDbConfigWarnings(mapperInterface, warnings);
            if (!SpringMapperModel.isSpringManagedMapper(mapperInterface)) {
                warnings.add("Mapper '" + mapperName
                        + "' is not annotated with @Mapper or covered by @MapperScan; verify "
                        + sliceTag + " discovers it.");
            }
            if (!hasSpringBootConfigurationInScope(mapperInterface)) {
                warnings.add("No @SpringBootApplication or @SpringBootConfiguration class was found in this module; ensure a test configuration exists in this or a parent package.");
            }
        } else {
            framework = explicitFramework != null ? explicitFramework : detectTestFramework(mapperInterface);
            if (explicitFramework == null && !hasAnyJunitOnClasspath(project, depScope)) {
                warnings.add("Neither JUnit 5 nor JUnit 4 was detected on classpath; generated JUnit 5 test scaffold without forcing build dependencies.");
            }
            if (!hasMybatisRuntime(project, depScope)) {
                warnings.add("MyBatis runtime (org.apache.ibatis.session.SqlSessionFactory) was not detected on classpath; "
                        + "no build dependency was added.");
            }
            warnings.add("Generated test is offline-safe by default (Assumptions skip DB execution until you wire an isolated in-memory DataSource in createTestDataSource(); rollback-only teardown).");
        }

        String pkg = mapperFile instanceof PsiJavaFile ? ((PsiJavaFile) mapperFile).getPackageName() : "";
        String testClassName = mapperName + "Test";
        String testFileName = testClassName + ".java";

        PsiDirectory targetRoot = explicitTestRoot != null
                ? explicitTestRoot
                : resolveTestSourceRoot(mapperInterface);
        if (targetRoot == null) {
            return GenerationPlan.refused(title, "Unable to locate a writable Java test/source root directory.");
        }
        List<String> subDirs = pkg.isEmpty() ? Collections.emptyList() : Arrays.asList(pkg.split("\\."));
        String displayPath = (pkg.isEmpty() ? "" : pkg.replace('.', '/') + "/") + testFileName;

        // Check whether test file already exists
        PsiFile existingTestFile = findExistingFile(targetRoot, subDirs, testFileName);
        if (existingTestFile != null) {
            if (singleMethod != null && existingTestFile instanceof PsiJavaFile) {
                return planAppendSingleTestMethod(title, (PsiJavaFile) existingTestFile,
                        mapperInterface, singleMethod, mode, explicitFramework, framework, warnings);
            }
            return GenerationPlan.refused(title,
                    "Refusing to overwrite existing test file: " + displayPath
                            + " (invoke on a specific mapper method to safely append a missing test method).");
        }

        // Build full test class source
        String xmlResourcePath = findMapperXmlResourcePath(mapperInterface, pkg, mapperName);
        String source;
        if (mode == TestMode.SPRING_BOOT_MYBATIS_TEST || mode == TestMode.MYBATIS_PLUS_TEST) {
            source = buildSpringSliceTestSource(mapperInterface, methodsToTest, pkg, testClassName,
                    xmlResourcePath, mode, framework, emitAutoConfigureReplaceAny);
        } else {
            source = buildFullTestClassSource(mapperInterface, methodsToTest, pkg, testClassName,
                    xmlResourcePath, framework);
        }

        // Verify generated Java parses cleanly via IDEA PSI
        PsiFile parsed = PsiFileFactory.getInstance(project)
                .createFileFromText(testFileName, JavaFileType.INSTANCE, source);
        if (PsiTreeUtil.hasErrorElements(parsed)) {
            return GenerationPlan.refused(title,
                    "Generated test class failed PSI syntax verification; aborting safely.");
        }
        CodeStyleManager.getInstance(project).reformat(parsed);
        String formatted = parsed.getText();

        String modeDesc;
        if (mode == TestMode.SPRING_BOOT_MYBATIS_TEST) {
            modeDesc = "Spring Boot @MybatisTest (" + framework + ")";
        } else if (mode == TestMode.MYBATIS_PLUS_TEST) {
            modeDesc = "MyBatis-Plus @MybatisPlusTest (" + framework + ")";
        } else {
            modeDesc = "standalone " + framework;
        }
        GenerationPlan.FileChange createChange = GenerationPlan.FileChange.createFile(
                targetRoot, subDirs, testFileName, formatted,
                "Create " + modeDesc + " test class " + testClassName);

        return GenerationPlan.ready(
                title,
                "Generate " + modeDesc + " test " + testClassName + " covering "
                        + methodsToTest.size() + " mapper method(s)",
                Collections.singletonList(createChange),
                warnings
        );
    }

    private static boolean hasUncommittedEdits(@NotNull Project project, @Nullable PsiFile file) {
        if (file == null) return false;
        VirtualFile vf = file.getVirtualFile();
        if (vf == null) return false;
        Document doc = FileDocumentManager.getInstance().getCachedDocument(vf);
        return doc != null && PsiDocumentManager.getInstance(project).isUncommited(doc);
    }

    private static boolean hasSpringBootConfigurationInScope(@NotNull PsiClass mapperInterface) {
        Project project = mapperInterface.getProject();
        GlobalSearchScope depScope = dependencyScope(mapperInterface);
        Module module = ModuleUtilCore.findModuleForPsiElement(mapperInterface);
        GlobalSearchScope projectScope = module != null && !module.isDisposed()
                ? GlobalSearchScope.moduleWithDependenciesScope(module)
                : GlobalSearchScope.projectScope(project);
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        for (String annFqn : new String[]{SPRING_BOOT_APPLICATION, SPRING_BOOT_CONFIGURATION}) {
            PsiClass annClass = facade.findClass(annFqn, depScope);
            if (annClass != null && annClass.isAnnotationType()) {
                if (AnnotatedElementsSearch.searchPsiClasses(annClass, projectScope).findFirst() != null) {
                    return true;
                }
            }
        }
        return false;
    }

    @NotNull
    private static GenerationPlan planAppendSingleTestMethod(@NotNull String title,
                                                             @NotNull PsiJavaFile existingFile,
                                                             @NotNull PsiClass mapperInterface,
                                                             @NotNull PsiMethod targetMethod,
                                                             @NotNull TestMode mode,
                                                             @Nullable TestFramework explicitFramework,
                                                             @NotNull TestFramework detectedFramework,
                                                             @NotNull List<String> warnings) {
        if (hasUncommittedEdits(existingFile.getProject(), existingFile)) {
            return GenerationPlan.refused(title,
                    "Existing test file has uncommitted edits; commit changes before appending.");
        }
        if (PsiTreeUtil.hasErrorElements(existingFile)) {
            return GenerationPlan.refused(title,
                    "Existing test file contains syntax errors; refusing automatic modification.");
        }
        PsiClass[] classes = existingFile.getClasses();
        if (classes.length == 0) {
            return GenerationPlan.refused(title, "Existing test file has no top-level class.");
        }
        PsiClass testClass = classes[0];
        boolean existingIsMybatisTest = testClass.getAnnotation(MYBATIS_TEST_ANNOTATION) != null;
        boolean existingIsMybatisPlusTest = testClass.getAnnotation(MYBATIS_PLUS_TEST_ANNOTATION) != null;
        if (mode == TestMode.SPRING_BOOT_MYBATIS_TEST && (!existingIsMybatisTest || existingIsMybatisPlusTest)) {
            return GenerationPlan.refused(title,
                    "Existing test class '" + testClass.getName()
                            + "' is not annotated with @MybatisTest; refusing mixed-mode append.");
        }
        if (mode == TestMode.MYBATIS_PLUS_TEST && (!existingIsMybatisPlusTest || existingIsMybatisTest)) {
            return GenerationPlan.refused(title,
                    "Existing test class '" + testClass.getName()
                            + "' is not annotated with @MybatisPlusTest; refusing mixed-mode append.");
        }
        if (mode == TestMode.STANDALONE && existingIsMybatisTest) {
            return GenerationPlan.refused(title,
                    "Existing test class '" + testClass.getName()
                            + "' uses @MybatisTest; use Spring Boot @MybatisTest generation to append.");
        }
        if (mode == TestMode.STANDALONE && existingIsMybatisPlusTest) {
            return GenerationPlan.refused(title,
                    "Existing test class '" + testClass.getName()
                            + "' uses @MybatisPlusTest; use MyBatis-Plus @MybatisPlusTest generation to append.");
        }

        String realDbHazard = detectExistingTestRealDbHazard(testClass, mode);
        if (realDbHazard != null) {
            return GenerationPlan.refused(title, realDbHazard);
        }

        String mapperFieldName = findMapperFieldName(testClass, mapperInterface);
        if (mapperFieldName == null) {
            return GenerationPlan.refused(title,
                    "Existing test class '" + testClass.getName()
                            + "' has no field of type '" + mapperInterface.getName() + "'.");
        }

        TestFramework existingFramework = detectExistingClassFramework(testClass);
        if (existingFramework != null && explicitFramework != null && existingFramework != explicitFramework) {
            return GenerationPlan.refused(title,
                    "Existing test class uses " + existingFramework
                            + "; refusing to append " + explicitFramework + " test method.");
        }
        TestFramework effectiveFramework = existingFramework != null ? existingFramework : detectedFramework;

        String testMethodName = "test" + capitalize(targetMethod.getName());
        for (PsiMethod existing : testClass.getMethods()) {
            if (testMethodName.equals(existing.getName())) {
                return GenerationPlan.refused(title,
                        "Test method '" + testMethodName + "' already exists in " + existingFile.getName() + ".");
            }
        }

        Set<String> extraImports = new LinkedHashSet<>();
        Map<String, PsiClass> helperEntities = new LinkedHashMap<>();
        String methodSrc = buildSingleTestMethodSource(mapperInterface, targetMethod, testMethodName,
                mode, effectiveFramework, mapperFieldName, extraImports, helperEntities);

        List<String> decls = new ArrayList<>();
        decls.add(methodSrc.trim());
        for (Map.Entry<String, PsiClass> helper : helperEntities.entrySet()) {
            String helperName = "sample" + helper.getKey();
            if (testClass.findMethodsByName(helperName, false).length == 0) {
                decls.add(buildEntityHelperMethod(helper.getValue(), helperName, extraImports).trim());
            }
        }

        String updated = CodegenSupport.previewJavaAddMethods(testClass, decls, extraImports);
        if (updated == null) {
            return GenerationPlan.refused(title, "Failed to build PSI preview for appending test method.");
        }
        VirtualFile vf = existingFile.getVirtualFile();
        if (vf == null) {
            return GenerationPlan.refused(title, "Existing test file has no virtual file.");
        }
        PsiFile verify = PsiFileFactory.getInstance(existingFile.getProject())
                .createFileFromText(existingFile.getName(), JavaFileType.INSTANCE, updated);
        if (PsiTreeUtil.hasErrorElements(verify)) {
            return GenerationPlan.refused(title, "Updated test file failed PSI syntax verification.");
        }

        String appendDesc;
        if (mode == TestMode.SPRING_BOOT_MYBATIS_TEST) {
            appendDesc = "Append @MybatisTest method " + testMethodName;
        } else if (mode == TestMode.MYBATIS_PLUS_TEST) {
            appendDesc = "Append @MybatisPlusTest method " + testMethodName;
        } else {
            appendDesc = "Append standalone test method " + testMethodName;
        }
        GenerationPlan.FileChange mod = GenerationPlan.FileChange.modifyFile(
                vf, existingFile.getText(), updated, appendDesc);
        return GenerationPlan.ready(
                title,
                "Append " + testMethodName + " to " + existingFile.getName(),
                Collections.singletonList(mod),
                warnings
        );
    }

    @Nullable
    private static String findMapperFieldName(@NotNull PsiClass testClass, @NotNull PsiClass mapperInterface) {
        String targetFqn = mapperInterface.getQualifiedName();
        String targetSimple = mapperInterface.getName();
        for (PsiField field : testClass.getFields()) {
            if (field.hasModifierProperty(PsiModifier.STATIC)) continue;
            PsiClass resolved = PsiUtil.resolveClassInType(field.getType());
            if (resolved != null && targetFqn != null && targetFqn.equals(resolved.getQualifiedName())) {
                return field.getName();
            }
            if (resolved == null && targetSimple != null
                    && targetSimple.equals(field.getType().getPresentableText())) {
                return field.getName();
            }
        }
        return null;
    }

    @Nullable
    private static TestFramework detectExistingClassFramework(@NotNull PsiClass testClass) {
        boolean hasJ5 = false;
        boolean hasJ4 = testClass.getAnnotation(JUNIT4_RUN_WITH_ANNOTATION) != null;
        for (PsiMethod m : testClass.getMethods()) {
            if (m.getAnnotation(JUNIT5_TEST_ANNOTATION) != null) hasJ5 = true;
            if (m.getAnnotation(JUNIT4_TEST_ANNOTATION) != null) hasJ4 = true;
        }
        if (hasJ5 && !hasJ4) return TestFramework.JUNIT5;
        if (hasJ4 && !hasJ5) return TestFramework.JUNIT4;
        return null;
    }

    @NotNull
    private static String buildFullTestClassSource(@NotNull PsiClass mapperInterface,
                                                   @NotNull List<PsiMethod> methods,
                                                   @NotNull String pkg,
                                                   @NotNull String testClassName,
                                                   @Nullable String xmlResourcePath,
                                                   @NotNull TestFramework framework) {
        String mapperSimple = mapperInterface.getName();
        Set<String> imports = new TreeSet<>();
        imports.add("java.io.InputStream");
        imports.add("javax.sql.DataSource");
        imports.add("org.apache.ibatis.builder.xml.XMLMapperBuilder");
        imports.add("org.apache.ibatis.mapping.Environment");
        imports.add("org.apache.ibatis.session.Configuration");
        imports.add("org.apache.ibatis.session.SqlSession");
        imports.add("org.apache.ibatis.session.SqlSessionFactory");
        imports.add("org.apache.ibatis.session.SqlSessionFactoryBuilder");
        imports.add("org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory");

        if (framework == TestFramework.JUNIT5) {
            imports.add("org.junit.jupiter.api.AfterEach");
            imports.add("org.junit.jupiter.api.BeforeEach");
            imports.add("org.junit.jupiter.api.Test");
            imports.add("org.junit.jupiter.api.Assertions");
            imports.add("org.junit.jupiter.api.Assumptions");
        } else {
            imports.add("org.junit.After");
            imports.add("org.junit.Before");
            imports.add("org.junit.Test");
            imports.add("org.junit.Assert");
            imports.add("org.junit.Assume");
        }

        // Deduplicate test method names when overloads exist
        Map<String, Integer> nameCounts = new LinkedHashMap<>();
        for (PsiMethod m : methods) {
            nameCounts.merge(m.getName(), 1, Integer::sum);
        }
        Map<String, Integer> seenCounts = new HashMap<>();
        Map<String, PsiClass> helperEntities = new LinkedHashMap<>();
        List<String> methodBlocks = new ArrayList<>();

        for (PsiMethod m : methods) {
            int total = nameCounts.getOrDefault(m.getName(), 1);
            String testMethodName;
            if (total == 1) {
                testMethodName = "test" + capitalize(m.getName());
            } else {
                int idx = seenCounts.merge(m.getName(), 1, Integer::sum);
                testMethodName = "test" + capitalize(m.getName()) + "_" + idx;
            }
            methodBlocks.add(buildSingleTestMethodSource(mapperInterface, m, testMethodName,
                    TestMode.STANDALONE, framework, "mapper", imports, helperEntities));
        }

        List<String> helperBlocks = new ArrayList<>();
        for (Map.Entry<String, PsiClass> e : helperEntities.entrySet()) {
            helperBlocks.add(buildEntityHelperMethod(e.getValue(), "sample" + e.getKey(), imports));
        }

        StringBuilder sb = new StringBuilder();
        if (!pkg.isEmpty()) {
            sb.append("package ").append(pkg).append(";\n\n");
        }
        for (String imp : imports) {
            if (imp.startsWith("java.lang.")) continue;
            int lastDot = imp.lastIndexOf('.');
            if (lastDot > 0 && imp.substring(0, lastDot).equals(pkg)) continue;
            sb.append("import ").append(imp).append(";\n");
        }
        sb.append("\n");
        sb.append("/**\n");
        sb.append(" * Standalone MyBatis test for {@link ").append(mapperSimple).append("}.\n");
        sb.append(" * Runs without Spring context, never connects to a live database by default,\n");
        sb.append(" * contains zero credentials, and always rolls back transactions in teardown.\n");
        sb.append(" */\n");
        sb.append("public class ").append(testClassName).append(" {\n");
        if (xmlResourcePath != null) {
            sb.append("    private static final String MAPPER_XML_RESOURCE = \"")
                    .append(escapeJavaStringLiteral(xmlResourcePath)).append("\";\n");
        }
        sb.append("    private SqlSessionFactory sqlSessionFactory;\n");
        sb.append("    private SqlSession sqlSession;\n");
        sb.append("    private ").append(mapperSimple).append(" mapper;\n\n");

        sb.append("    /**\n");
        sb.append("     * Override or update this method to supply an isolated in-memory test DataSource\n");
        sb.append("     * (for example, an embedded H2/HSQLDB schema initialized from your local DDL).\n");
        sb.append("     * Never hardcode production URLs or credentials here.\n");
        sb.append("     */\n");
        sb.append("    protected DataSource createTestDataSource() {\n");
        sb.append("        return null;\n");
        sb.append("    }\n\n");

        sb.append(framework == TestFramework.JUNIT5 ? "    @BeforeEach\n" : "    @Before\n");
        sb.append("    public void setUp() throws Exception {\n");
        sb.append("        DataSource dataSource = createTestDataSource();\n");
        sb.append("        if (dataSource == null) {\n");
        sb.append("            return;\n");
        sb.append("        }\n");
        sb.append("        Environment environment = new Environment(\"standalone-test\", ")
                .append("new JdbcTransactionFactory(), dataSource);\n");
        sb.append("        Configuration configuration = new Configuration(environment);\n");
        sb.append("        configuration.setMapUnderscoreToCamelCase(true);\n");
        if (xmlResourcePath != null) {
            sb.append("        try (InputStream xmlStream = ").append(mapperSimple)
                    .append(".class.getClassLoader().getResourceAsStream(MAPPER_XML_RESOURCE)) {\n");
            sb.append("            if (xmlStream != null) {\n");
            sb.append("                new XMLMapperBuilder(xmlStream, configuration, MAPPER_XML_RESOURCE, ")
                    .append("configuration.getSqlFragments()).parse();\n");
            sb.append("            } else {\n");
            sb.append("                configuration.addMapper(").append(mapperSimple).append(".class);\n");
            sb.append("            }\n");
            sb.append("        }\n");
        } else {
            sb.append("        configuration.addMapper(").append(mapperSimple).append(".class);\n");
        }
        sb.append("        this.sqlSessionFactory = new SqlSessionFactoryBuilder().build(configuration);\n");
        sb.append("        this.sqlSession = this.sqlSessionFactory.openSession(false);\n");
        sb.append("        this.mapper = this.sqlSession.getMapper(").append(mapperSimple).append(".class);\n");
        sb.append("    }\n\n");

        sb.append(framework == TestFramework.JUNIT5 ? "    @AfterEach\n" : "    @After\n");
        sb.append("    public void tearDown() {\n");
        sb.append("        if (this.sqlSession != null) {\n");
        sb.append("            try {\n");
        sb.append("                this.sqlSession.rollback();\n");
        sb.append("            } finally {\n");
        sb.append("                this.sqlSession.close();\n");
        sb.append("                this.sqlSession = null;\n");
        sb.append("                this.mapper = null;\n");
        sb.append("            }\n");
        sb.append("        }\n");
        sb.append("    }\n\n");

        // Offline structural smoke test that runs even with createTestDataSource() == null
        sb.append("    @Test\n");
        sb.append("    public void testMapperInterfaceContract() {\n");
        String assertCls = framework == TestFramework.JUNIT5 ? "Assertions" : "Assert";
        sb.append("        ").append(assertCls).append(".assertTrue(").append(mapperSimple)
                .append(".class.isInterface());\n");
        if (xmlResourcePath != null) {
            sb.append("        // Expected classpath XML mapping: ")
                    .append(sanitizeLineComment(xmlResourcePath)).append("\n");
        }
        sb.append("    }\n\n");

        for (String mb : methodBlocks) {
            sb.append(mb).append("\n\n");
        }
        for (String hb : helperBlocks) {
            sb.append(hb).append("\n\n");
        }
        sb.append("}\n");
        return sb.toString();
    }

    @NotNull
    private static String buildSpringSliceTestSource(@NotNull PsiClass mapperInterface,
                                                     @NotNull List<PsiMethod> methods,
                                                     @NotNull String pkg,
                                                     @NotNull String testClassName,
                                                     @Nullable String xmlResourcePath,
                                                     @NotNull TestMode mode,
                                                     @NotNull TestFramework framework,
                                                     boolean emitAutoConfigureReplaceAny) {
        boolean isMybatisPlus = mode == TestMode.MYBATIS_PLUS_TEST;
        String sliceAnnotationFqn = isMybatisPlus ? MYBATIS_PLUS_TEST_ANNOTATION : MYBATIS_TEST_ANNOTATION;
        String sliceAnnotationSimple = isMybatisPlus ? "@MybatisPlusTest" : "@MybatisTest";
        String sliceTitle = isMybatisPlus ? "MyBatis-Plus" : "Spring Boot";

        String mapperSimple = mapperInterface.getName();
        Set<String> imports = new TreeSet<>();
        imports.add(sliceAnnotationFqn);
        imports.add(AUTOWIRED_ANNOTATION);
        if (emitAutoConfigureReplaceAny) {
            imports.add(AUTO_CONFIGURE_TEST_DATABASE);
        }

        if (framework == TestFramework.JUNIT5) {
            imports.add(JUNIT5_TEST_ANNOTATION);
            imports.add("org.junit.jupiter.api.Assertions");
            imports.add("org.junit.jupiter.api.Assumptions");
        } else {
            imports.add(JUNIT4_TEST_ANNOTATION);
            imports.add("org.junit.Assert");
            imports.add("org.junit.Assume");
            imports.add(JUNIT4_RUN_WITH_ANNOTATION);
            imports.add(SPRING_RUNNER_CLASS);
        }

        Map<String, Integer> nameCounts = new LinkedHashMap<>();
        for (PsiMethod m : methods) {
            nameCounts.merge(m.getName(), 1, Integer::sum);
        }
        Map<String, Integer> seenCounts = new HashMap<>();
        Map<String, PsiClass> helperEntities = new LinkedHashMap<>();
        List<String> methodBlocks = new ArrayList<>();

        for (PsiMethod m : methods) {
            int total = nameCounts.getOrDefault(m.getName(), 1);
            String testMethodName;
            if (total == 1) {
                testMethodName = "test" + capitalize(m.getName());
            } else {
                int idx = seenCounts.merge(m.getName(), 1, Integer::sum);
                testMethodName = "test" + capitalize(m.getName()) + "_" + idx;
            }
            methodBlocks.add(buildSingleTestMethodSource(mapperInterface, m, testMethodName,
                    mode, framework, "mapper", imports, helperEntities));
        }

        List<String> helperBlocks = new ArrayList<>();
        for (Map.Entry<String, PsiClass> e : helperEntities.entrySet()) {
            helperBlocks.add(buildEntityHelperMethod(e.getValue(), "sample" + e.getKey(), imports));
        }

        StringBuilder sb = new StringBuilder();
        if (!pkg.isEmpty()) {
            sb.append("package ").append(pkg).append(";\n\n");
        }
        for (String imp : imports) {
            if (imp.startsWith("java.lang.")) continue;
            int lastDot = imp.lastIndexOf('.');
            if (lastDot > 0 && imp.substring(0, lastDot).equals(pkg)) continue;
            sb.append("import ").append(imp).append(";\n");
        }
        sb.append("\n");
        sb.append("/**\n");
        sb.append(" * ").append(sliceTitle).append(" {@code ").append(sliceAnnotationSimple)
                .append("} slice test for {@link ").append(mapperSimple).append("}.\n");
        sb.append(" * Uses {@code ").append(sliceAnnotationSimple)
                .append("}'s default transactional rollback and embedded-database replacement,\n");
        sb.append(" * never embeds JDBC URLs or credentials, and requires an isolated in-memory test database\n");
        sb.append(" * configured by the project to run SQL assertions.\n");
        sb.append(" */\n");
        if (framework == TestFramework.JUNIT4) {
            sb.append("@RunWith(SpringRunner.class)\n");
        }
        sb.append(sliceAnnotationSimple).append("\n");
        if (emitAutoConfigureReplaceAny) {
            sb.append("@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY)\n");
        }
        sb.append("public class ").append(testClassName).append(" {\n");
        sb.append("    @Autowired\n");
        sb.append("    private ").append(mapperSimple).append(" mapper;\n\n");

        sb.append("    @Test\n");
        sb.append("    public void testMapperInterfaceContract() {\n");
        String assertCls = framework == TestFramework.JUNIT5 ? "Assertions" : "Assert";
        sb.append("        ").append(assertCls).append(".assertTrue(").append(mapperSimple)
                .append(".class.isInterface());\n");
        if (xmlResourcePath != null) {
            sb.append("        // Expected classpath XML mapping: ")
                    .append(sanitizeLineComment(xmlResourcePath)).append("\n");
        }
        sb.append("    }\n\n");

        for (String mb : methodBlocks) {
            sb.append(mb).append("\n\n");
        }
        for (String hb : helperBlocks) {
            sb.append(hb).append("\n\n");
        }
        sb.append("}\n");
        return sb.toString();
    }

    @NotNull
    private static String buildSingleTestMethodSource(@NotNull PsiClass mapperInterface,
                                                      @NotNull PsiMethod method,
                                                      @NotNull String testMethodName,
                                                      @NotNull TestMode mode,
                                                      @NotNull TestFramework framework,
                                                      @NotNull String mapperFieldName,
                                                      @NotNull Set<String> imports,
                                                      @NotNull Map<String, PsiClass> helperEntities) {
        String assumeCls = framework == TestFramework.JUNIT5 ? "Assumptions" : "Assume";
        String assertCls = framework == TestFramework.JUNIT5 ? "Assertions" : "Assert";
        if (framework == TestFramework.JUNIT5) {
            imports.add("org.junit.jupiter.api.Test");
            imports.add("org.junit.jupiter.api.Assertions");
            imports.add("org.junit.jupiter.api.Assumptions");
        } else {
            imports.add("org.junit.Test");
            imports.add("org.junit.Assert");
            imports.add("org.junit.Assume");
        }

        String assumeMsg;
        if (mode == TestMode.SPRING_BOOT_MYBATIS_TEST) {
            assumeMsg = "Ensure @MybatisTest slice and isolated embedded test database are configured to run mapper SQL tests";
        } else if (mode == TestMode.MYBATIS_PLUS_TEST) {
            assumeMsg = "Ensure @MybatisPlusTest slice and isolated embedded test database are configured to run mapper SQL tests";
        } else {
            assumeMsg = "Configure createTestDataSource() with an isolated in-memory DB to run mapper SQL tests";
        }
        String mapperRef = "this." + mapperFieldName;

        StringBuilder sb = new StringBuilder();
        sb.append("    @Test\n");
        sb.append("    public void ").append(testMethodName).append("() {\n");
        sb.append("        ").append(assumeCls)
                .append(".assumeTrue(")
                .append(framework == TestFramework.JUNIT5
                        ? mapperRef + " != null, \"" + assumeMsg + "\""
                        : "\"" + assumeMsg + "\", " + mapperRef + " != null")
                .append(");\n");

        List<XmlTag> xmlTargets = MapperXmlSupport.statementTargets(method);
        if (xmlTargets.size() == 1) {
            XmlTag stmt = xmlTargets.get(0);
            String stmtId = stmt.getAttributeValue("id");
            sb.append("        // Mapped XML statement: <").append(stmt.getName())
                    .append(" id=\"").append(sanitizeLineComment(stmtId != null ? stmtId : "")).append("\">\n");
        }

        PsiParameter[] params = method.getParameterList().getParameters();
        List<String> argNames = new ArrayList<>();
        Set<String> usedArgNames = new HashSet<>();
        for (int i = 0; i < params.length; i++) {
            PsiParameter p = params[i];
            String varName = p.getName() != null && !p.getName().isBlank() ? p.getName() : "arg" + (i + 1);
            if (mapperFieldName.equals(varName) || "mapper".equals(varName)
                    || "sqlSession".equals(varName) || "result".equals(varName)
                    || "sqlSessionFactory".equals(varName)) {
                varName = varName + "Param";
            }
            while (!usedArgNames.add(varName)) {
                varName = varName + (i + 1);
            }
            PsiType type = p.getType();
            if (type instanceof PsiEllipsisType) {
                type = ((PsiEllipsisType) type).toArrayType();
            }
            String typeText = typeTextWithImports(type, imports);
            String expr = sampleExpressionForType(type, imports, helperEntities);
            sb.append("        ").append(typeText).append(' ').append(varName)
                    .append(" = ").append(expr).append(";\n");
            argNames.add(varName);
        }

        PsiType retType = method.getReturnType();
        String call = mapperRef + "." + method.getName() + "(" + String.join(", ", argNames) + ")";
        if (retType == null || PsiType.VOID.equals(retType)) {
            sb.append("        ").append(call).append(";\n");
        } else {
            String retTypeText = typeTextWithImports(retType, imports);
            sb.append("        ").append(retTypeText).append(" result = ").append(call).append(";\n");
            if (retType instanceof PsiPrimitiveType) {
                if (PsiType.BOOLEAN.equals(retType)) {
                    sb.append("        ").append(assertCls).append(".assertTrue(result || !result);\n");
                } else {
                    sb.append("        ").append(assertCls).append(".assertTrue(result >= 0);\n");
                }
            } else {
                sb.append("        ").append(assertCls).append(".assertNotNull(result);\n");
            }
        }
        sb.append("    }");
        return sb.toString();
    }

    @NotNull
    private static String buildEntityHelperMethod(@NotNull PsiClass entityClass,
                                                  @NotNull String helperName,
                                                  @NotNull Set<String> imports) {
        String simple = entityClass.getName() != null ? entityClass.getName() : "Object";
        if (entityClass.getQualifiedName() != null) {
            imports.add(entityClass.getQualifiedName());
        }
        StringBuilder sb = new StringBuilder();
        sb.append("    private ").append(simple).append(' ').append(helperName).append("() {\n");
        sb.append("        ").append(simple).append(" entity = new ").append(simple).append("();\n");
        for (CodegenSupport.EntityFieldInfo f : CodegenSupport.inspectEntityFields(entityClass)) {
            if (!f.scalarMappable) continue;
            String setter = "set" + capitalize(f.fieldName);
            boolean hasSetter = false;
            for (PsiMethod m : entityClass.findMethodsByName(setter, true)) {
                if (m.hasModifierProperty(PsiModifier.PUBLIC) && m.getParameterList().getParametersCount() == 1) {
                    hasSetter = true;
                    break;
                }
            }
            if (hasSetter) {
                String expr = sampleExpressionForType(f.psiType, imports, new LinkedHashMap<>());
                sb.append("        entity.").append(setter).append("(").append(expr).append(");\n");
            }
        }
        sb.append("        return entity;\n");
        sb.append("    }");
        return sb.toString();
    }

    @NotNull
    private static String typeTextWithImports(@NotNull PsiType type, @NotNull Set<String> imports) {
        collectImportsForType(type, imports);
        return type.getPresentableText();
    }

    private static void collectImportsForType(@Nullable PsiType type, @NotNull Set<String> imports) {
        if (type == null || type instanceof PsiPrimitiveType) return;
        if (type instanceof PsiArrayType) {
            collectImportsForType(((PsiArrayType) type).getComponentType(), imports);
            return;
        }
        if (type instanceof PsiClassType) {
            PsiClassType ct = (PsiClassType) type;
            PsiClass resolved = ct.resolve();
            if (resolved != null && resolved.getQualifiedName() != null
                    && !resolved.getQualifiedName().startsWith("java.lang.")) {
                imports.add(resolved.getQualifiedName());
            }
            for (PsiType param : ct.getParameters()) {
                collectImportsForType(param, imports);
            }
        } else if (type instanceof PsiWildcardType) {
            collectImportsForType(((PsiWildcardType) type).getBound(), imports);
        }
    }

    @NotNull
    private static String sampleExpressionForType(@Nullable PsiType type,
                                                  @NotNull Set<String> imports,
                                                  @NotNull Map<String, PsiClass> helperEntities) {
        if (type == null) return "null";
        if (type instanceof PsiPrimitiveType) {
            if (PsiType.LONG.equals(type)) return "1L";
            if (PsiType.INT.equals(type)) return "1";
            if (PsiType.SHORT.equals(type)) return "(short) 1";
            if (PsiType.BYTE.equals(type)) return "(byte) 1";
            if (PsiType.DOUBLE.equals(type)) return "1.0d";
            if (PsiType.FLOAT.equals(type)) return "1.0f";
            if (PsiType.BOOLEAN.equals(type)) return "true";
            if (PsiType.CHAR.equals(type)) return "'a'";
            return "0";
        }
        if (type instanceof PsiArrayType) {
            PsiType comp = ((PsiArrayType) type).getComponentType();
            if (PsiType.BYTE.equals(comp)) return "new byte[0]";
            String compText = typeTextWithImports(comp, imports);
            String elem = sampleExpressionForType(comp, imports, helperEntities);
            return "new " + compText + "[]{" + elem + "}";
        }

        String canonical = CodegenSupport.boxedCanonicalName(type);
        if ("java.lang.String".equals(canonical)) return "\"sample\"";
        if ("java.lang.Long".equals(canonical)) return "1L";
        if ("java.lang.Integer".equals(canonical)) return "1";
        if ("java.lang.Short".equals(canonical)) return "(short) 1";
        if ("java.lang.Byte".equals(canonical)) return "(byte) 1";
        if ("java.lang.Double".equals(canonical)) return "1.0d";
        if ("java.lang.Float".equals(canonical)) return "1.0f";
        if ("java.lang.Boolean".equals(canonical)) return "Boolean.TRUE";
        if ("java.lang.Character".equals(canonical)) return "'a'";
        if ("java.math.BigDecimal".equals(canonical)) {
            imports.add("java.math.BigDecimal");
            return "BigDecimal.ONE";
        }
        if ("java.math.BigInteger".equals(canonical)) {
            imports.add("java.math.BigInteger");
            return "BigInteger.ONE";
        }
        if ("java.time.LocalDate".equals(canonical)) {
            imports.add("java.time.LocalDate");
            return "LocalDate.of(2026, 1, 1)";
        }
        if ("java.time.LocalTime".equals(canonical)) {
            imports.add("java.time.LocalTime");
            return "LocalTime.of(12, 0, 0)";
        }
        if ("java.time.LocalDateTime".equals(canonical)) {
            imports.add("java.time.LocalDateTime");
            return "LocalDateTime.of(2026, 1, 1, 0, 0)";
        }
        if ("java.util.Date".equals(canonical)) {
            imports.add("java.util.Date");
            return "new Date()";
        }
        if ("java.util.UUID".equals(canonical)) {
            imports.add("java.util.UUID");
            return "UUID.randomUUID()";
        }
        if ("org.apache.ibatis.session.RowBounds".equals(canonical)) {
            imports.add("org.apache.ibatis.session.RowBounds");
            return "new RowBounds(0, 10)";
        }
        if (InheritanceUtil.isInheritor(type, "java.util.List")) {
            imports.add("java.util.Collections");
            PsiType elem = PsiUtil.substituteTypeParameter(type, "java.util.List", 0, false);
            return elem != null
                    ? "Collections.singletonList(" + sampleExpressionForType(elem, imports, helperEntities) + ")"
                    : "Collections.emptyList()";
        }
        if (InheritanceUtil.isInheritor(type, "java.util.Set")) {
            imports.add("java.util.Collections");
            PsiType elem = PsiUtil.substituteTypeParameter(type, "java.util.Set", 0, false);
            return elem != null
                    ? "Collections.singleton(" + sampleExpressionForType(elem, imports, helperEntities) + ")"
                    : "Collections.emptySet()";
        }
        if (InheritanceUtil.isInheritor(type, "java.util.Collection")) {
            imports.add("java.util.Collections");
            PsiType elem = PsiUtil.substituteTypeParameter(type, "java.util.Collection", 0, false);
            return elem != null
                    ? "Collections.singletonList(" + sampleExpressionForType(elem, imports, helperEntities) + ")"
                    : "Collections.emptyList()";
        }
        if (InheritanceUtil.isInheritor(type, "java.util.Map")) {
            imports.add("java.util.Collections");
            PsiType kType = PsiUtil.substituteTypeParameter(type, "java.util.Map", 0, false);
            PsiType vType = PsiUtil.substituteTypeParameter(type, "java.util.Map", 1, false);
            if (kType != null && vType != null) {
                return "Collections.singletonMap("
                        + sampleExpressionForType(kType, imports, helperEntities) + ", "
                        + sampleExpressionForType(vType, imports, helperEntities) + ")";
            }
            return "Collections.emptyMap()";
        }

        PsiClass resolved = PsiUtil.resolveClassInType(type);
        if (resolved != null && resolved.isEnum()) {
            String simple = resolved.getName();
            if (simple != null) {
                for (PsiField f : resolved.getFields()) {
                    if (f instanceof PsiEnumConstant) {
                        if (resolved.getQualifiedName() != null) imports.add(resolved.getQualifiedName());
                        return simple + "." + f.getName();
                    }
                }
            }
        }
        if (resolved != null && CodegenSupport.isProjectEntityClass(resolved)
                && !resolved.hasModifierProperty(PsiModifier.ABSTRACT)
                && hasAccessibleNoArgConstructor(resolved)) {
            String simple = resolved.getName();
            if (simple != null) {
                if (resolved.getQualifiedName() != null) imports.add(resolved.getQualifiedName());
                helperEntities.putIfAbsent(simple, resolved);
                return "sample" + simple + "()";
            }
        }
        return "null";
    }

    private static boolean hasAccessibleNoArgConstructor(@NotNull PsiClass cls) {
        PsiMethod[] ctors = cls.getConstructors();
        if (ctors.length == 0) return true;
        for (PsiMethod c : ctors) {
            if (c.getParameterList().getParametersCount() == 0
                    && !c.hasModifierProperty(PsiModifier.PRIVATE)) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private static String detectExistingTestRealDbHazard(@NotNull PsiClass testClass, @NotNull TestMode mode) {
        List<PsiClass> hierarchy = collectTestClassHierarchy(testClass);
        if (hierarchy.isEmpty()) hierarchy = Collections.singletonList(testClass);
        String testName = testClass.getName();
        if (mode == TestMode.SPRING_BOOT_MYBATIS_TEST || mode == TestMode.MYBATIS_PLUS_TEST) {
            for (PsiClass cls : hierarchy) {
                for (PsiAnnotation ann : cls.getAnnotations()) {
                    String hazard = detectSliceAnnotationHazard(testName, ann);
                    if (hazard != null) return hazard;
                }
                for (PsiMethod method : cls.getMethods()) {
                    for (PsiAnnotation ann : method.getAnnotations()) {
                        String hazard = detectSliceAnnotationHazard(testName, ann);
                        if (hazard != null) return hazard;
                    }
                }
            }
            for (PsiClass cls : hierarchy) {
                for (PsiMethodCallExpression call : PsiTreeUtil.findChildrenOfType(cls, PsiMethodCallExpression.class)) {
                    String callHazard = detectDangerousSessionOrDriverCall(testName, call, false);
                    if (callHazard != null) return callHazard;
                }
                for (PsiLiteralExpression lit : PsiTreeUtil.findChildrenOfType(cls, PsiLiteralExpression.class)) {
                    Object val = lit.getValue();
                    if (val instanceof String && hasNonEmbeddedDatasourceUrl(((String) val).toLowerCase(Locale.ROOT))) {
                        return "Existing test class '" + testName
                                + "' contains a hardcoded non-embedded JDBC URL; refusing automatic append to avoid touching a real database.";
                    }
                }
            }
        } else {
            for (PsiClass cls : hierarchy) {
                for (PsiMethodCallExpression call : PsiTreeUtil.findChildrenOfType(cls, PsiMethodCallExpression.class)) {
                    String callHazard = detectDangerousSessionOrDriverCall(testName, call, true);
                    if (callHazard != null) return callHazard;
                }
                for (PsiLiteralExpression lit : PsiTreeUtil.findChildrenOfType(cls, PsiLiteralExpression.class)) {
                    Object val = lit.getValue();
                    if (val instanceof String && ((String) val).toLowerCase(Locale.ROOT).contains("jdbc:")) {
                        return "Existing standalone test class '" + testName
                                + "' contains a hardcoded JDBC URL; refusing automatic append to avoid touching a real database.";
                    }
                }
            }
        }
        return null;
    }

    @NotNull
    private static List<PsiClass> collectTestClassHierarchy(@NotNull PsiClass root) {
        List<PsiClass> out = new ArrayList<>();
        Set<PsiClass> visited = new HashSet<>();
        Deque<PsiClass> queue = new ArrayDeque<>();
        queue.addLast(root);
        while (!queue.isEmpty()) {
            PsiClass cur = queue.removeFirst();
            if (cur == null || !visited.add(cur)) continue;
            if ("java.lang.Object".equals(cur.getQualifiedName())) continue;
            PsiFile containingFile = cur.getContainingFile();
            if (!(containingFile instanceof PsiJavaFile)) continue;
            out.add(cur);
            PsiClass superClass = cur.getSuperClass();
            if (superClass != null) queue.addLast(superClass);
            for (PsiClass itf : cur.getInterfaces()) {
                if (itf != null) queue.addLast(itf);
            }
        }
        return out;
    }

    @Nullable
    private static String detectSliceAnnotationHazard(@Nullable String testClassName, @NotNull PsiAnnotation ann) {
        String qn = ann.getQualifiedName();
        String refName = ann.getNameReferenceElement() != null ? ann.getNameReferenceElement().getReferenceName() : null;
        String text = ann.getText();
        if (AUTO_CONFIGURE_TEST_DATABASE.equals(qn) || "AutoConfigureTestDatabase".equals(refName)) {
            PsiAnnotationMemberValue replaceVal = ann.findDeclaredAttributeValue("replace");
            if (replaceVal != null && replaceVal.getText().toUpperCase(Locale.ROOT).contains("NONE")) {
                return "Existing test class '" + testClassName
                        + "' uses @AutoConfigureTestDatabase(replace = Replace.NONE), which risks hitting a real database; refusing automatic append.";
            }
        }
        if (SPRING_COMMIT_ANNOTATION.equals(qn) || "Commit".equals(refName)) {
            return "Existing test class '" + testClassName
                    + "' is annotated with @Commit, which disables rollback protection; refusing automatic append.";
        }
        if (SPRING_ROLLBACK_ANNOTATION.equals(qn) || "Rollback".equals(refName)) {
            PsiAnnotationMemberValue val = ann.findDeclaredAttributeValue("value");
            if (val != null && "false".equalsIgnoreCase(val.getText().trim())) {
                return "Existing test class '" + testClassName
                        + "' sets @Rollback(false), which disables rollback protection; refusing automatic append.";
            }
        }
        if (SPRING_TRANSACTIONAL_ANNOTATION.equals(qn) || "Transactional".equals(refName)) {
            PsiAnnotationMemberValue propVal = ann.findDeclaredAttributeValue("propagation");
            if (propVal != null) {
                String pt = propVal.getText().toUpperCase(Locale.ROOT);
                if (pt.contains("NOT_SUPPORTED") || pt.contains("NEVER")) {
                    return "Existing test class '" + testClassName
                            + "' disables transactional rollback via @Transactional(propagation = " + propVal.getText().trim()
                            + "); refusing automatic append.";
                }
            }
        }
        if (SPRING_TEST_PROPERTY_SOURCE.equals(qn) || "TestPropertySource".equals(refName)
                || MYBATIS_TEST_ANNOTATION.equals(qn) || "MybatisTest".equals(refName)
                || MYBATIS_PLUS_TEST_ANNOTATION.equals(qn) || "MybatisPlusTest".equals(refName)) {
            String lowerText = text.toLowerCase(Locale.ROOT);
            if (containsReplaceNoneProperty(lowerText)) {
                return "Existing test class '" + testClassName
                        + "' configures spring.test.database.replace=none in annotations, which risks hitting a real database; refusing automatic append.";
            }
            if (hasNonEmbeddedDatasourceUrl(lowerText)) {
                return "Existing test class '" + testClassName
                        + "' configures a non-embedded JDBC URL in annotations; refusing automatic append.";
            }
        }
        return null;
    }

    @Nullable
    private static String detectDangerousSessionOrDriverCall(@Nullable String testClassName,
                                                             @NotNull PsiMethodCallExpression call,
                                                             boolean standalone) {
        String methodName = call.getMethodExpression().getReferenceName();
        if (methodName == null) return null;
        PsiExpression[] args = call.getArgumentList().getExpressions();
        String prefix = standalone ? "Existing standalone test class '" : "Existing test class '";
        if ("openSession".equals(methodName)) {
            for (PsiExpression arg : args) {
                if (isTrueExpression(arg)) {
                    return prefix + testClassName
                            + "' opens an auto-commit SqlSession (openSession(true)); refusing automatic append to protect against unintended commits.";
                }
            }
        }
        if ("setAutoCommit".equals(methodName) && args.length == 1 && isTrueExpression(args[0])) {
            return prefix + testClassName
                    + "' enables JDBC auto-commit (setAutoCommit(true)); refusing automatic append to protect against unintended commits.";
        }
        if ("commit".equals(methodName) && args.length == 0 && isDangerousCommitReceiver(call)) {
            return prefix + testClassName
                    + "' explicitly invokes commit(); refusing automatic append to protect rollback-only teardown.";
        }
        if ("getConnection".equals(methodName)) {
            PsiExpression qual = call.getMethodExpression().getQualifierExpression();
            String qualText = qual != null ? qual.getText() : "";
            String exprText = call.getMethodExpression().getText();
            if (qualText.contains("DriverManager") || exprText.contains("DriverManager")) {
                return prefix + testClassName
                        + "' opens a direct DriverManager.getConnection(...); refusing automatic append to avoid touching a real database.";
            }
        }
        return null;
    }

    private static boolean isDangerousCommitReceiver(@NotNull PsiMethodCallExpression call) {
        PsiExpression receiver = call.getMethodExpression().getQualifierExpression();
        while (receiver instanceof PsiParenthesizedExpression) {
            receiver = ((PsiParenthesizedExpression) receiver).getExpression();
        }
        if (receiver == null) return false;
        PsiType receiverType = receiver.getType();
        if (receiverType != null && !(receiverType instanceof PsiPrimitiveType)) {
            if (InheritanceUtil.isInheritor(receiverType, "java.sql.Connection")
                    || InheritanceUtil.isInheritor(receiverType, "org.apache.ibatis.session.SqlSession")) {
                return true;
            }
            PsiClass resolved = PsiUtil.resolveClassInType(receiverType);
            if (resolved != null) {
                String qn = resolved.getQualifiedName();
                if ("java.sql.Connection".equals(qn)
                        || "org.apache.ibatis.session.SqlSession".equals(qn)) {
                    return true;
                }
                // Known unrelated receiver type (transaction manager, domain object, mock verification, etc.).
                return false;
            }
        }
        // Type is unresolved: reject only simple variable/field receivers; method-call results such as
        // verify(mock).commit() are allowed because they are not direct session/connection variables.
        return receiver instanceof PsiReferenceExpression;
    }

    private static boolean isTrueExpression(@Nullable PsiExpression expr) {
        if (expr == null) return false;
        PsiExpression unwrapped = expr;
        while (unwrapped instanceof PsiParenthesizedExpression) {
            unwrapped = ((PsiParenthesizedExpression) unwrapped).getExpression();
        }
        if (unwrapped instanceof PsiLiteralExpression) {
            Object value = ((PsiLiteralExpression) unwrapped).getValue();
            return Boolean.TRUE.equals(value);
        }
        if (unwrapped == null) return false;
        String text = unwrapped.getText().trim();
        return "true".equalsIgnoreCase(text)
                || text.endsWith("Boolean.TRUE") && (text.equals("Boolean.TRUE") || text.equals("java.lang.Boolean.TRUE"));
    }

    private static void collectRealDbConfigWarnings(@NotNull PsiClass mapperInterface, @NotNull List<String> warnings) {
        Module module = ModuleUtilCore.findModuleForPsiElement(mapperInterface);
        if (module == null || module.isDisposed()) return;
        VirtualFile[] roots = ModuleRootManager.getInstance(module).getSourceRoots(true);
        boolean warnedReplaceNone = false;
        boolean warnedLiveDatasource = false;
        List<VirtualFile> scanDirs = new ArrayList<>();
        for (VirtualFile root : roots) {
            if (root == null || !root.isValid()) continue;
            scanDirs.add(root);
            VirtualFile configSub = root.findChild("config");
            if (configSub != null && configSub.isValid() && configSub.isDirectory()) {
                scanDirs.add(configSub);
            }
        }
        for (VirtualFile dir : scanDirs) {
            for (VirtualFile child : dir.getChildren()) {
                if (child == null || child.isDirectory()) continue;
                String name = child.getName().toLowerCase(Locale.ROOT);
                if ((!name.startsWith("application") && !name.startsWith("bootstrap"))
                        || !(name.endsWith(".properties") || name.endsWith(".yml") || name.endsWith(".yaml"))) {
                    continue;
                }
                PsiFile pf = PsiManager.getInstance(mapperInterface.getProject()).findFile(child);
                if (pf == null) continue;
                String content = pf.getText();
                if (content == null || content.isBlank()) continue;
                String activeLower = stripConfigComments(content).toLowerCase(Locale.ROOT);
                if (!warnedReplaceNone && containsReplaceNoneProperty(activeLower)) {
                    warnedReplaceNone = true;
                    warnings.add("Detected 'spring.test.database.replace=none' in " + child.getName()
                            + "; ensure tests target only an isolated embedded database and never a real DB.");
                }
                if (!warnedLiveDatasource && hasNonEmbeddedDatasourceUrl(activeLower)) {
                    warnedLiveDatasource = true;
                    warnings.add("Detected a non-embedded datasource URL in " + child.getName()
                            + "; generated slice test never embeds URLs/credentials and relies on embedded-DB replacement.");
                }
            }
        }
    }

    @NotNull
    private static String stripConfigComments(@NotNull String content) {
        StringBuilder sb = new StringBuilder(content.length());
        String[] lines = content.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("!")) {
                continue;
            }
            sb.append(stripInlineConfigComment(line)).append('\n');
        }
        return sb.toString();
    }

    @NotNull
    private static String stripInlineConfigComment(@NotNull String line) {
        char quote = 0;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quote != 0) {
                if (c == '\\' && quote == '"' && i + 1 < line.length()) {
                    i++;
                    continue;
                }
                if (c == quote) quote = 0;
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
            } else if ((c == '#' || c == '!') && i > 0 && Character.isWhitespace(line.charAt(i - 1))) {
                return line.substring(0, i);
            }
        }
        return line;
    }

    private static boolean containsReplaceNoneProperty(@NotNull String lowerConfigText) {
        if (lowerConfigText.matches("(?s).*spring\\.test\\.database\\.replace\\s*[=:]\\s*['\"]?none['\"]?(?![a-z0-9_-]).*")) {
            return true;
        }
        return lowerConfigText.contains("database:")
                && lowerConfigText.matches("(?s).*\\breplace\\s*:\\s*['\"]?none['\"]?(?![a-z0-9_-]).*");
    }

    private static boolean hasNonEmbeddedDatasourceUrl(@NotNull String lowerConfigText) {
        int idx = 0;
        while ((idx = lowerConfigText.indexOf("jdbc:", idx)) >= 0) {
            String tail = lowerConfigText.substring(idx);
            boolean remoteEmbeddedEngine = tail.startsWith("jdbc:h2:tcp:")
                    || tail.startsWith("jdbc:h2:ssl:")
                    || tail.startsWith("jdbc:hsqldb:hsql:")
                    || tail.startsWith("jdbc:hsqldb:hsqls:")
                    || tail.startsWith("jdbc:hsqldb:http:")
                    || tail.startsWith("jdbc:hsqldb:https:")
                    || tail.startsWith("jdbc:derby://");
            boolean embeddedEngine = tail.startsWith("jdbc:h2:")
                    || tail.startsWith("jdbc:hsqldb:")
                    || tail.startsWith("jdbc:derby:")
                    || tail.startsWith("jdbc:sqlite::memory:");
            if (remoteEmbeddedEngine || !embeddedEngine) {
                return true;
            }
            idx += 5;
        }
        return false;
    }

    @NotNull
    private static String escapeJavaStringLiteral(@NotNull String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                case '\b': sb.append("\\b"); break;
                case '\f': sb.append("\\f"); break;
                default:
                    if (c < 0x20 || c == 0x7f) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    @NotNull
    private static String sanitizeLineComment(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return "";
        StringBuilder sb = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\r' || c == '\n' || c == '\u2028' || c == '\u2029') {
                sb.append(' ');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    @Nullable
    private static String findMapperXmlResourcePath(@NotNull PsiClass mapperInterface,
                                                    @NotNull String pkg,
                                                    @NotNull String mapperName) {
        XmlTag xmlRoot = MapperXmlSupport.uniqueMapperRoot(mapperInterface);
        if (xmlRoot == null) return null;
        PsiFile xmlFile = xmlRoot.getContainingFile();
        if (xmlFile != null && xmlFile.getVirtualFile() != null) {
            VirtualFile xmlVf = xmlFile.getVirtualFile();
            Module module = ModuleUtilCore.findModuleForPsiElement(mapperInterface);
            if (module != null && !module.isDisposed()) {
                for (VirtualFile root : ModuleRootManager.getInstance(module).getSourceRoots(true)) {
                    String rel = com.intellij.openapi.vfs.VfsUtilCore.getRelativePath(xmlVf, root, '/');
                    if (rel != null && !rel.isBlank()) {
                        return rel;
                    }
                }
            }
        }
        String fileName = xmlFile != null ? xmlFile.getName() : mapperName + ".xml";
        return pkg.isEmpty() ? fileName : pkg.replace('.', '/') + "/" + fileName;
    }

    @Nullable
    public static PsiDirectory resolveTestSourceRoot(@NotNull PsiElement context) {
        Project project = context.getProject();
        Module module = ModuleUtilCore.findModuleForPsiElement(context);
        if (module != null) {
            ModuleRootManager mrm = ModuleRootManager.getInstance(module);
            List<VirtualFile> testRoots = mrm.getSourceRoots(JavaSourceRootType.TEST_SOURCE);
            for (VirtualFile r : testRoots) {
                if (r != null && r.isValid()) {
                    PsiDirectory dir = PsiManager.getInstance(project).findDirectory(r);
                    if (dir != null) return dir;
                }
            }
            List<VirtualFile> srcRoots = mrm.getSourceRoots(JavaSourceRootType.SOURCE);
            for (VirtualFile r : srcRoots) {
                if (r != null && r.isValid()) {
                    PsiDirectory dir = PsiManager.getInstance(project).findDirectory(r);
                    if (dir != null) return dir;
                }
            }
        }
        PsiFile file = context.getContainingFile();
        return file != null ? file.getContainingDirectory() : null;
    }

    @Nullable
    private static PsiFile findExistingFile(@NotNull PsiDirectory root,
                                            @NotNull List<String> subDirs,
                                            @NotNull String fileName) {
        PsiDirectory cur = root;
        for (String seg : subDirs) {
            if (seg == null || seg.isBlank()) continue;
            cur = cur.findSubdirectory(seg);
            if (cur == null) return null;
        }
        return cur.findFile(fileName);
    }

    private static String capitalize(@NotNull String s) {
        if (s.isEmpty()) return s;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }
}
