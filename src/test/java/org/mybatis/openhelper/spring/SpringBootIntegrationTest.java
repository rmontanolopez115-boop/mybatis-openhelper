package org.mybatis.openhelper.spring;

import com.intellij.codeInsight.daemon.GutterMark;
import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.codeInspection.LocalInspectionEP;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.psi.*;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.navigation.MissingMapperStatementInspection;

import java.util.*;

public class SpringBootIntegrationTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Mapper {}");
        myFixture.addClass("package org.apache.ibatis.type; public @interface Alias { String value(); }");
        myFixture.addClass("package org.springframework.beans.factory.annotation; public @interface Autowired { boolean required() default true; }");
        myFixture.addClass("package javax.annotation; public @interface Resource { String name() default \"\"; }");
        myFixture.addClass("package javax.inject; public @interface Inject {}");
        myFixture.addClass("package org.springframework.stereotype; public @interface Component {}");
        myFixture.addClass("package org.springframework.stereotype; public @interface Service {}");
        myFixture.addClass("package org.springframework.stereotype; public @interface Repository {}");
        myFixture.addClass("package org.springframework.context.annotation; public @interface Configuration {}");
        myFixture.addClass("package lombok; public @interface RequiredArgsConstructor {}");
        myFixture.addClass("package java.util; public final class Optional<T> {}");
        myFixture.addClass("package org.mybatis.spring.annotation; "
                + "public @interface MapperScan {"
                + "  String[] value() default {};"
                + "  String[] basePackages() default {};"
                + "  Class<?>[] basePackageClasses() default {};"
                + "  Class<? extends java.lang.annotation.Annotation> annotationClass() default java.lang.annotation.Annotation.class;"
                + "  Class<?> markerInterface() default Class.class;"
                + "}");
        myFixture.addClass("package org.mybatis.spring.annotation; "
                + "public @interface MapperScans { MapperScan[] value(); }");
    }

    public void testSpringMapperInjectionInspectionQuickFixAndGutterNavigation() {
        assertTrue("SpringMapperInjectionInspection must be registered in plugin.xml",
                LocalInspectionEP.LOCAL_INSPECTION.getExtensionList().stream()
                        .anyMatch(ep -> SpringMapperInjectionInspection.SHORT_NAME.equals(ep.shortName)));
        myFixture.enableInspections(SpringMapperInjectionInspection.class);

        // 1. Unregistered mapper (has XML, no @Mapper, no @MapperScan)
        PsiClass unregMapper = myFixture.addClass(
                "package demo.unreg; public interface UnregMapper { void find(); }");
        myFixture.addFileToProject("UnregMapper.xml",
                "<mapper namespace='demo.unreg.UnregMapper'><select id='find'>SELECT 1</select></mapper>");

        // 2. @Mapper annotated mapper
        myFixture.addClass("package demo.ann; import org.apache.ibatis.annotations.Mapper; "
                + "@Mapper public interface AnnMapper { void find(); }");
        myFixture.addFileToProject("AnnMapper.xml",
                "<mapper namespace='demo.ann.AnnMapper'><select id='find'>SELECT 1</select></mapper>");

        // 3. @MapperScan covered mapper (including wildcard & annotationClass filter negative)
        myFixture.addClass("package demo.scanned; public interface ScannedMapper { void find(); }");
        myFixture.addFileToProject("ScannedMapper.xml",
                "<mapper namespace='demo.scanned.ScannedMapper'><select id='find'>SELECT 1</select></mapper>");
        PsiFile appConfig = myFixture.addFileToProject("demo/AppConfig.java",
                "package demo;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@Configuration\n"
                        + "@MapperScan({\"demo.scanned\", \"demo.nonexistent.pkg\"})\n"
                        + "public class AppConfig {}\n");

        // Verify @MapperScan reference resolves to PsiPackage and flags typo package
        int scanOffset = appConfig.getText().indexOf("demo.scanned") + 2;
        PsiReference scanRef = appConfig.findReferenceAt(scanOffset);
        assertNotNull("Expected @MapperScan package reference", scanRef);
        PsiElement resolvedPkg = scanRef.resolve();
        assertTrue(resolvedPkg instanceof PsiPackage);
        assertEquals("demo.scanned", ((PsiPackage) resolvedPkg).getQualifiedName());

        myFixture.configureFromExistingVirtualFile(appConfig.getVirtualFile());
        List<HighlightInfo> configHighlights = myFixture.doHighlighting();
        assertTrue("Expected warning for non-existent @MapperScan package",
                configHighlights.stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("demo.nonexistent.pkg")));

        // 4. Service injecting all mappers via @Autowired, @Resource, constructor, Lombok, and optional
        PsiFile serviceFile = myFixture.addFileToProject("demo/UserService.java",
                "package demo;\n"
                        + "import demo.unreg.UnregMapper;\n"
                        + "import demo.ann.AnnMapper;\n"
                        + "import demo.scanned.ScannedMapper;\n"
                        + "import org.springframework.beans.factory.annotation.Autowired;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "import javax.annotation.Resource;\n"
                        + "import java.util.Optional;\n"
                        + "@Service\n"
                        + "public class UserService {\n"
                        + "    @Autowired private UnregMapper <caret>unregMapper;\n"
                        + "    @Autowired(required = false) private UnregMapper optionalUnreg;\n"
                        + "    @Autowired private Optional<UnregMapper> wrappedOptional;\n"
                        + "    @Autowired private AnnMapper annMapper;\n"
                        + "    @Resource private ScannedMapper scannedMapper;\n"
                        + "}\n");

        myFixture.configureFromExistingVirtualFile(serviceFile.getVirtualFile());
        List<HighlightInfo> highlights = myFixture.doHighlighting();
        long unregWarnings = highlights.stream()
                .filter(h -> h.getDescription() != null && h.getDescription().contains("UnregMapper"))
                .count();
        assertEquals("Only required UnregMapper injection should warn (optional/Ann/Scanned must stay silent)",
                1, unregWarnings);
        assertFalse("AnnMapper must not warn",
                highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("AnnMapper")));
        assertFalse("ScannedMapper must not warn",
                highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("ScannedMapper")));

        // Verify gutter navigation markers on registered injected fields (AnnMapper & ScannedMapper)
        List<GutterMark> gutters = myFixture.findAllGutters();
        assertTrue("Expected gutter markers for registered Spring mapper injections",
                gutters.stream().anyMatch(g -> g.getTooltipText() != null
                        && g.getTooltipText().contains("ScannedMapper")
                        && g.getTooltipText().contains("@MapperScan")));
        assertTrue("Expected gutter marker for @Mapper annotated injection",
                gutters.stream().anyMatch(g -> g.getTooltipText() != null
                        && g.getTooltipText().contains("AnnMapper")
                        && g.getTooltipText().contains("@Mapper")));

        // Apply Add @Mapper quick fix on UnregMapper injection
        int unregTypePos = serviceFile.getText().indexOf("UnregMapper unregMapper");
        myFixture.getEditor().getCaretModel().moveToOffset(unregTypePos + 2);
        IntentionAction fix = myFixture.findSingleIntention("Add @Mapper to 'UnregMapper'");
        assertNotNull(fix);
        myFixture.launchAction(fix);
        assertNotNull("Quick fix must add @Mapper to UnregMapper",
                unregMapper.getAnnotation(SpringMapperModel.MAPPER_ANNOTATION));

        // Re-highlight: warning should disappear
        List<HighlightInfo> afterFix = myFixture.doHighlighting();
        assertTrue("Warning should clear after Add @Mapper quick fix",
                afterFix.stream().noneMatch(h -> h.getDescription() != null && h.getDescription().contains("UnregMapper")));
    }

    public void testSpringXmlBeansConstructorInjectionLombokAndFailClosedDynamicScan() {
        myFixture.enableInspections(SpringMapperInjectionInspection.class);

        myFixture.addClass("package demo.xmlpkg; public interface XmlScannedMapper { void run(); }");
        myFixture.addFileToProject("XmlScannedMapper.xml",
                "<mapper namespace='demo.xmlpkg.XmlScannedMapper'><select id='run'>SELECT 1</select></mapper>");

        myFixture.addClass("package demo.fb; public interface FactoryBeanMapper { void run(); }");
        myFixture.addFileToProject("FactoryBeanMapper.xml",
                "<mapper namespace='demo.fb.FactoryBeanMapper'><select id='run'>SELECT 1</select></mapper>");

        myFixture.addClass("package demo.plain; public interface PlainUnregMapper { void run(); }");
        myFixture.addFileToProject("PlainUnregMapper.xml",
                "<mapper namespace='demo.plain.PlainUnregMapper'><select id='run'>SELECT 1</select></mapper>");

        PsiFile springXml = myFixture.addFileToProject("applicationContext.xml",
                "<beans xmlns='http://www.springframework.org/schema/beans'>\n"
                        + "  <bean class='org.mybatis.spring.mapper.MapperScannerConfigurer'>\n"
                        + "    <property name='basePackage' value='demo.xmlpkg'/>\n"
                        + "  </bean>\n"
                        + "  <bean id='fbMapper' class='org.mybatis.spring.mapper.MapperFactoryBean'>\n"
                        + "    <property name='mapperInterface' value='demo.fb.FactoryBeanMapper'/>\n"
                        + "  </bean>\n"
                        + "</beans>\n");

        // Verify Spring XML PSI references resolve to PsiPackage and PsiClass
        PsiReference pkgRef = springXml.findReferenceAt(springXml.getText().indexOf("demo.xmlpkg") + 2);
        assertNotNull(pkgRef);
        assertTrue(pkgRef.resolve() instanceof PsiPackage);

        PsiReference clsRef = springXml.findReferenceAt(springXml.getText().indexOf("demo.fb.FactoryBeanMapper") + 3);
        assertNotNull(clsRef);
        assertTrue(clsRef.resolve() instanceof PsiClass);
        assertEquals("demo.fb.FactoryBeanMapper", ((PsiClass) clsRef.resolve()).getQualifiedName());

        // Single-constructor injection & Lombok @RequiredArgsConstructor
        PsiFile ctorService = myFixture.addFileToProject("demo/CtorService.java",
                "package demo;\n"
                        + "import demo.xmlpkg.XmlScannedMapper;\n"
                        + "import demo.fb.FactoryBeanMapper;\n"
                        + "import demo.plain.PlainUnregMapper;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "@Service\n"
                        + "public class CtorService {\n"
                        + "    public CtorService(XmlScannedMapper a, FactoryBeanMapper b, PlainUnregMapper c) {}\n"
                        + "}\n");
        myFixture.configureFromExistingVirtualFile(ctorService.getVirtualFile());
        List<HighlightInfo> ctorHighlights = myFixture.doHighlighting();
        assertTrue("Expected warning for unregistered PlainUnregMapper in constructor injection",
                ctorHighlights.stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("PlainUnregMapper")));
        assertFalse("XmlScannedMapper must be recognized via MapperScannerConfigurer",
                ctorHighlights.stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("XmlScannedMapper")));
        assertFalse("FactoryBeanMapper must be recognized via MapperFactoryBean",
                ctorHighlights.stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("FactoryBeanMapper")));

        // Lombok @RequiredArgsConstructor private final field
        PsiFile lombokService = myFixture.addFileToProject("demo/LombokService.java",
                "package demo;\n"
                        + "import demo.plain.PlainUnregMapper;\n"
                        + "import lombok.RequiredArgsConstructor;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "@Service @RequiredArgsConstructor\n"
                        + "public class LombokService {\n"
                        + "    private final PlainUnregMapper mapper;\n"
                        + "}\n");
        myFixture.configureFromExistingVirtualFile(lombokService.getVirtualFile());
        assertTrue("Lombok @RequiredArgsConstructor final mapper field must be checked",
                myFixture.doHighlighting().stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("PlainUnregMapper")));

        // Dynamic ${...} @MapperScan must fail closed and silence warnings
        myFixture.addFileToProject("demo/DynamicConfig.java",
                "package demo; import org.mybatis.spring.annotation.MapperScan; "
                        + "@MapperScan(\"${app.mappers}\") public class DynamicConfig {}");
        myFixture.configureFromExistingVirtualFile(lombokService.getVirtualFile());
        assertTrue("Dynamic @MapperScan must fail closed (zero false warnings)",
                myFixture.doHighlighting().stream().noneMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("PlainUnregMapper")));
    }

    public void testSpringBootConfigTypeAliasesSuperTypeWildcardAndLiveInvalidation() {
        myFixture.addClass("package demo.domain; public class BaseEntity {}");
        PsiClass userClass = myFixture.addClass("package demo.domain; public class UserEntity extends BaseEntity {}");
        myFixture.addClass("package demo.domain; public class NonEntityHelper {}");
        PsiClass orderClass = myFixture.addClass("package demo.order.model; public class OrderItem {}");
        myFixture.addClass("package demo; public interface DemoMapper { void find(); }");

        PsiFile yml = myFixture.addFileToProject("application.yml",
                "mybatis:\n"
                        + "  type-aliases-package: demo.domain\n"
                        + "  type-aliases-super-type: demo.domain.BaseEntity\n"
                        + "  mapper-locations:\n"
                        + "    - classpath*:mapper/**/*.xml\n");
        myFixture.addFileToProject("application.properties",
                "mybatis-plus.type-aliases-package=demo.*.model\n");

        PsiFile xml = myFixture.addFileToProject("DemoMapper.xml",
                "<mapper namespace='demo.DemoMapper'>\n"
                        + "  <select id='a' resultType='userEntity'>SELECT 1</select>\n"
                        + "  <select id='b' resultType='nonEntityHelper'>SELECT 1</select>\n"
                        + "  <select id='c' resultType='orderItem'>SELECT 1</select>\n"
                        + "</mapper>\n");

        // UserEntity extends BaseEntity -> resolves via application.yml
        PsiReference userRef = xml.findReferenceAt(xml.getText().indexOf("userEntity") + 2);
        assertNotNull(userRef);
        assertEquals(userClass, userRef.resolve());

        // NonEntityHelper does NOT extend BaseEntity -> excluded by type-aliases-super-type!
        PsiReference helperRef = xml.findReferenceAt(xml.getText().indexOf("nonEntityHelper") + 2);
        assertNotNull(helperRef);
        assertNull("NonEntityHelper must be filtered out by type-aliases-super-type", helperRef.resolve());

        // OrderItem matches wildcard demo.*.model in application.properties!
        PsiReference orderRef = xml.findReferenceAt(xml.getText().indexOf("orderItem") + 2);
        assertNotNull(orderRef);
        assertEquals(orderClass, orderRef.resolve());

        // Completion in resultType includes userEntity and orderItem, excludes nonEntityHelper
        myFixture.configureByText("CompMapper.xml",
                "<mapper namespace='demo.DemoMapper'><select id='x' resultType='<caret>'/></mapper>");
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new LinkedHashSet<>();
        if (items != null) {
            for (LookupElement item : items) names.add(item.getLookupString());
        }
        assertTrue(names.contains("UserEntity"));
        assertTrue(names.contains("OrderItem"));
        assertFalse(names.contains("NonEntityHelper"));

        // Live edit to application.yml removes super-type -> NonEntityHelper now resolves immediately!
        PsiDocumentManager pdm = PsiDocumentManager.getInstance(getProject());
        Document doc = pdm.getDocument(yml);
        assertNotNull(doc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            doc.setText("mybatis:\n  type-aliases-package: demo.domain\n");
            pdm.commitDocument(doc);
        });
        PsiReference helperAfterEdit = xml.findReferenceAt(xml.getText().indexOf("nonEntityHelper") + 2);
        assertNotNull(helperAfterEdit);
        assertNotNull("Live edit to application.yml must invalidate TypeAliases cache", helperAfterEdit.resolve());
    }

    public void testMapperScanRecognizedByMissingMapperXmlInspection() {
        myFixture.enableInspections(MissingMapperStatementInspection.class);
        myFixture.addFileToProject("demo/ScanApp.java",
                "package demo; import org.mybatis.spring.annotation.MapperScan; "
                        + "@MapperScan(\"demo.dao\") public class ScanApp {}");
        PsiFile mapperFile = myFixture.addFileToProject("demo/dao/OrderMapper.java",
                "package demo.dao;\n"
                        + "public interface OrderMapper {\n"
                        + "    String findCode(long id);\n"
                        + "}\n");
        myFixture.configureFromExistingVirtualFile(mapperFile.getVirtualFile());
        List<HighlightInfo> highlights = myFixture.doHighlighting();
        assertTrue("@MapperScan-registered mapper with unannotated methods should be flagged when XML is missing",
                highlights.stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("OrderMapper")));
    }
}
