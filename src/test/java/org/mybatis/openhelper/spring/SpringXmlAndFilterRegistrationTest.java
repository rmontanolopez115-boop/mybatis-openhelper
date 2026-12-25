package org.mybatis.openhelper.spring;

import com.intellij.codeInsight.daemon.GutterMark;
import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.psi.*;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.*;

/**
 * IDEA Community 2021.1 fixture tests covering:
 * <ul>
 *   <li>Spring XML {@code MapperFactoryBean} {@code <constructor-arg>}, {@code c:}/{@code p:} namespaces,
 *       {@code abstract}/{@code parent} inheritance, {@code <mybatis:scan>}, and {@code SqlSession.getMapper}</li>
 *   <li>{@code MapperScannerConfigurer} static filtering ({@code annotationClass} direct + meta,
 *       {@code markerInterface} self-exclusion, combined OR semantics, default normalization, dynamic/SpEL fail-closed)</li>
 *   <li>Determinable type-alias configuration sources (Spring XML {@code SqlSessionFactoryBean.typeAliases},
 *       {@code p:} attributes, Boot split/dynamic {@code type-aliases-super-type}, cloud-platform/profile/SpEL fail-closed)</li>
 *   <li>Conditional configuration false-positive guards (composed meta-conditionals, {@code @ConditionalOnBean},
 *       direct mapper-returning {@code @Bean}, initialized Lombok {@code final} fields) and live edits</li>
 * </ul>
 */
public class SpringXmlAndFilterRegistrationTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Class<T> {}");
        myFixture.addClass("package java.lang.annotation; public interface Annotation {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Mapper {}");
        myFixture.addClass("package org.apache.ibatis.type; public @interface Alias { String value(); }");
        myFixture.addClass("package org.apache.ibatis.session; public interface SqlSession { <T> T getMapper(Class<T> type); }");
        myFixture.addClass("package org.mybatis.spring; "
                + "import org.apache.ibatis.session.SqlSession; "
                + "public class SqlSessionTemplate implements SqlSession { public <T> T getMapper(Class<T> type) { return null; } }");
        myFixture.addClass("package org.mybatis.spring.mapper; "
                + "public class MapperScannerConfigurer { "
                + "  public void setBasePackage(String basePackage) {} "
                + "  public void setAnnotationClass(Class<? extends java.lang.annotation.Annotation> ann) {} "
                + "  public void setMarkerInterface(Class<?> marker) {} "
                + "}");
        myFixture.addClass("package org.mybatis.spring.annotation; "
                + "public @interface MapperScan {"
                + "  String[] value() default {};"
                + "  String[] basePackages() default {};"
                + "  Class<? extends java.lang.annotation.Annotation> annotationClass() default java.lang.annotation.Annotation.class;"
                + "  Class<?> markerInterface() default Class.class;"
                + "}");
        myFixture.addClass("package org.springframework.beans.factory.annotation; public @interface Autowired { boolean required() default true; }");
        myFixture.addClass("package org.springframework.context.annotation; public @interface Configuration {}");
        myFixture.addClass("package org.springframework.context.annotation; public @interface Bean {}");
        myFixture.addClass("package org.springframework.context.annotation; public @interface Profile { String[] value(); }");
        myFixture.addClass("package org.springframework.context.annotation; public @interface Conditional { Class<?>[] value(); }");
        myFixture.addClass("package org.springframework.boot.autoconfigure.condition; "
                + "import org.springframework.context.annotation.Conditional; "
                + "@Conditional(Object.class) public @interface ConditionalOnProperty { String value() default \"\"; }");
        myFixture.addClass("package org.springframework.boot.autoconfigure.condition; "
                + "public @interface ConditionalOnBean { Class<?>[] value() default {}; }");
        myFixture.addClass("package org.springframework.boot.autoconfigure.condition; "
                + "public @interface ConditionalOnSingleCandidate { Class<?> value() default Object.class; }");
        myFixture.addClass("package org.springframework.boot.autoconfigure.condition; "
                + "public @interface ConditionalOnMissingBean {}");
        myFixture.addClass("package org.springframework.stereotype; public @interface Service {}");
        myFixture.addClass("package lombok; public @interface RequiredArgsConstructor {}");
    }

    private PsiElement resolve(PsiFile file, String token, int delta) {
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        PsiReference ref = file.findReferenceAt(pos + delta);
        return ref == null ? null : ref.resolve();
    }

    private Document editUncommitted(PsiFile file, String newText) {
        PsiDocumentManager pdm = PsiDocumentManager.getInstance(getProject());
        Document doc = pdm.getDocument(file);
        assertNotNull(doc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> doc.setText(newText));
        assertTrue("Expected document to remain uncommitted", pdm.isUncommited(doc));
        return doc;
    }

    private void commitDoc(Document doc) {
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                PsiDocumentManager.getInstance(getProject()).commitDocument(doc));
    }

    private void addMapper(String pkg, String name) {
        myFixture.addClass("package " + pkg + "; public interface " + name + " { void run(); }");
        myFixture.addFileToProject(name + ".xml",
                "<mapper namespace='" + pkg + "." + name + "'><select id='run'>SELECT 1</select></mapper>");
    }

    public void testSpringXmlMapperFactoryBeanConstructorArgParentMybatisScanAndLiveEdits() {
        myFixture.enableInspections(SpringMapperInjectionInspection.class);

        addMapper("demo.ctor", "CtorValMapper");
        addMapper("demo.ctor", "CtorNestedMapper");
        addMapper("demo.ctor", "CtorNamedMapper");
        addMapper("demo.ctor", "CtorNsMapper");
        addMapper("demo.ctor", "PropNsMapper");
        addMapper("demo.ctor", "OverriddenCtorMapper");
        addMapper("demo.ctor", "WinningPropMapper");
        addMapper("demo.ctor", "AbstractOnlyMapper");
        addMapper("demo.ctor", "ChildInheritedMapper");
        addMapper("demo.ctor", "ProfileCtorMapper");
        addMapper("demo.ctor", "SessionGetMapper");
        addMapper("demo.ctor", "UnregCtorMapper");
        addMapper("demo.xmlscan", "NsScannedMapper");
        addMapper("demo.xmlscanprof", "ProfileNsScanMapper");

        PsiFile xml = myFixture.addFileToProject("applicationContext.xml",
                "<beans xmlns='http://www.springframework.org/schema/beans'\n"
                        + "       xmlns:p='http://www.springframework.org/schema/p'\n"
                        + "       xmlns:c='http://www.springframework.org/schema/c'\n"
                        + "       xmlns:mybatis='http://mybatis.org/schema/mybatis-spring'>\n"
                        + "  <bean id='m1' class='org.mybatis.spring.mapper.MapperFactoryBean'>\n"
                        + "    <constructor-arg value='demo.ctor.CtorValMapper'/>\n"
                        + "  </bean>\n"
                        + "  <bean id='m2' class='org.mybatis.spring.mapper.MapperFactoryBean'>\n"
                        + "    <constructor-arg index='0' type='java.lang.Class'><value>demo.ctor.CtorNestedMapper</value></constructor-arg>\n"
                        + "  </bean>\n"
                        + "  <bean id='m3' class='org.mybatis.spring.mapper.MapperFactoryBean'>\n"
                        + "    <constructor-arg name='mapperInterface' value='demo.ctor.CtorNamedMapper'/>\n"
                        + "  </bean>\n"
                        + "  <bean id='m4' class='org.mybatis.spring.mapper.MapperFactoryBean' c:mapperInterface='demo.ctor.CtorNsMapper'/>\n"
                        + "  <bean id='m5' class='org.mybatis.spring.mapper.MapperFactoryBean' p:mapperInterface='demo.ctor.PropNsMapper'/>\n"
                        + "  <bean id='m6' class='org.mybatis.spring.mapper.MapperFactoryBean'>\n"
                        + "    <constructor-arg value='demo.ctor.OverriddenCtorMapper'/>\n"
                        + "    <property name='mapperInterface' value='demo.ctor.WinningPropMapper'/>\n"
                        + "  </bean>\n"
                        + "  <bean id='abstractBase' class='org.mybatis.spring.mapper.MapperFactoryBean' abstract='true'>\n"
                        + "    <constructor-arg value='demo.ctor.AbstractOnlyMapper'/>\n"
                        + "  </bean>\n"
                        + "  <bean id='childBean' parent='abstractBase'>\n"
                        + "    <property name='mapperInterface' value='demo.ctor.ChildInheritedMapper'/>\n"
                        + "  </bean>\n"
                        + "  <mybatis:scan base-package='demo.xmlscan'/>\n"
                        + "  <beans profile='dev'>\n"
                        + "    <bean id='profBean' class='org.mybatis.spring.mapper.MapperFactoryBean'>\n"
                        + "      <constructor-arg value='demo.ctor.ProfileCtorMapper'/>\n"
                        + "    </bean>\n"
                        + "    <mybatis:scan base-package='demo.xmlscanprof'/>\n"
                        + "  </beans>\n"
                        + "</beans>\n");

        myFixture.addFileToProject("demo/SessionBeanConfig.java",
                "package demo;\n"
                        + "import demo.ctor.SessionGetMapper;\n"
                        + "import org.apache.ibatis.session.SqlSession;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@Configuration\n"
                        + "public class SessionBeanConfig {\n"
                        + "    @Bean\n"
                        + "    public SessionGetMapper sessionGetMapper(SqlSession session) {\n"
                        + "        return session.getMapper(SessionGetMapper.class);\n"
                        + "    }\n"
                        + "}\n");

        // Verify PSI navigation references in Spring XML
        assertEquals("demo.ctor.CtorValMapper", ((PsiClass) resolve(xml, "demo.ctor.CtorValMapper", 5)).getQualifiedName());
        assertEquals("demo.ctor.CtorNsMapper", ((PsiClass) resolve(xml, "demo.ctor.CtorNsMapper", 5)).getQualifiedName());
        assertEquals("demo.ctor.PropNsMapper", ((PsiClass) resolve(xml, "demo.ctor.PropNsMapper", 5)).getQualifiedName());
        assertEquals("demo.ctor.ChildInheritedMapper", ((PsiClass) resolve(xml, "demo.ctor.ChildInheritedMapper", 5)).getQualifiedName());
        PsiElement scanPkg = resolve(xml, "base-package='demo.xmlscan'", 16);
        assertTrue("Expected PsiPackage ref for <mybatis:scan base-package>", scanPkg instanceof PsiPackage);
        assertEquals("demo.xmlscan", ((PsiPackage) scanPkg).getQualifiedName());

        PsiFile svc = myFixture.addFileToProject("demo/CtorService.java",
                "package demo;\n"
                        + "import demo.ctor.*;\n"
                        + "import demo.xmlscan.NsScannedMapper;\n"
                        + "import demo.xmlscanprof.ProfileNsScanMapper;\n"
                        + "import org.springframework.beans.factory.annotation.Autowired;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "@Service\n"
                        + "public class CtorService {\n"
                        + "    @Autowired private CtorValMapper m1;\n"
                        + "    @Autowired private CtorNestedMapper m2;\n"
                        + "    @Autowired private CtorNamedMapper m3;\n"
                        + "    @Autowired private CtorNsMapper m4;\n"
                        + "    @Autowired private PropNsMapper m5;\n"
                        + "    @Autowired private WinningPropMapper m6;\n"
                        + "    @Autowired private ChildInheritedMapper m7;\n"
                        + "    @Autowired private NsScannedMapper m8;\n"
                        + "    @Autowired private SessionGetMapper m9;\n"
                        + "    @Autowired private OverriddenCtorMapper overridden;\n"
                        + "    @Autowired private AbstractOnlyMapper abstractOnly;\n"
                        + "    @Autowired private UnregCtorMapper unreg;\n"
                        + "    @Autowired private ProfileCtorMapper profCtor;\n"
                        + "    @Autowired private ProfileNsScanMapper profScan;\n"
                        + "}\n");

        myFixture.configureFromExistingVirtualFile(svc.getVirtualFile());
        List<HighlightInfo> highlights = myFixture.doHighlighting();

        // Registered mappers must NOT warn
        for (String ok : new String[]{
                "CtorValMapper", "CtorNestedMapper", "CtorNamedMapper", "CtorNsMapper",
                "PropNsMapper", "WinningPropMapper", "ChildInheritedMapper",
                "NsScannedMapper", "SessionGetMapper"}) {
            assertFalse("Registered mapper must not warn: " + ok,
                    highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains(ok)));
        }

        // Overridden constructor-arg, abstract-only bean, and truly unregistered mapper MUST warn
        for (String warn : new String[]{"OverriddenCtorMapper", "AbstractOnlyMapper", "UnregCtorMapper"}) {
            assertTrue("Expected warning for unregistered mapper: " + warn,
                    highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains(warn)));
        }

        // Profile-gated XML registrations must NOT false-warn AND must NOT emit registered gutters
        for (String gated : new String[]{"ProfileCtorMapper", "ProfileNsScanMapper"}) {
            assertFalse("Profile-gated XML mapper must fail closed in inspection: " + gated,
                    highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains(gated)));
        }
        List<GutterMark> gutters = myFixture.findAllGutters();
        assertTrue(gutters.stream().anyMatch(g -> g.getTooltipText() != null && g.getTooltipText().contains("CtorValMapper")));
        assertTrue(gutters.stream().anyMatch(g -> g.getTooltipText() != null && g.getTooltipText().contains("NsScannedMapper")));
        assertTrue(gutters.stream().anyMatch(g -> g.getTooltipText() != null && g.getTooltipText().contains("SessionGetMapper")));
        assertFalse(gutters.stream().anyMatch(g -> g.getTooltipText() != null && g.getTooltipText().contains("ProfileCtorMapper")));
        assertFalse(gutters.stream().anyMatch(g -> g.getTooltipText() != null && g.getTooltipText().contains("ProfileNsScanMapper")));

        // Live edit: uncommitted XML edit fails closed (no stale registration, inspection silent), commit updates
        Document xmlDoc = editUncommitted(xml,
                "<beans xmlns='http://www.springframework.org/schema/beans'>\n"
                        + "  <bean id='m1' class='org.mybatis.spring.mapper.MapperFactoryBean'>\n"
                        + "    <constructor-arg value='demo.ctor.UnregCtorMapper'/>\n"
                        + "  </bean>\n"
                        + "</beans>\n");
        PsiClass ctorValClass = myFixture.findClass("demo.ctor.CtorValMapper");
        PsiClass unregClass = myFixture.findClass("demo.ctor.UnregCtorMapper");
        assertFalse("Uncommitted XML edit must not serve stale CtorValMapper registration",
                SpringMapperModel.isSpringManagedMapper(ctorValClass));
        assertTrue("Uncommitted XML edit must activate fail-closed inspection guard",
                SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(ctorValClass));

        commitDoc(xmlDoc);
        assertFalse(SpringMapperModel.isSpringManagedMapper(ctorValClass));
        assertTrue(SpringMapperModel.isSpringManagedMapper(unregClass));

        // Negative: SpEL / placeholder / ref / factory-method in XML constructor-arg fail closed
        myFixture.addFileToProject("dynamicFactoryBeans.xml",
                "<beans xmlns='http://www.springframework.org/schema/beans'>\n"
                        + "  <bean id='spelFb' class='org.mybatis.spring.mapper.MapperFactoryBean'>\n"
                        + "    <constructor-arg value='#{configBean.mapperClass}'/>\n"
                        + "  </bean>\n"
                        + "</beans>\n");
        assertFalse(SpringMapperModel.isSpringManagedMapper(ctorValClass));
        assertTrue("SpEL in XML MapperFactoryBean constructor-arg must fail closed in inspection",
                SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(ctorValClass));
    }

    public void testMapperScannerConfigurerStaticFiltersAndFailClosedDynamicFilters() {
        myFixture.enableInspections(SpringMapperInjectionInspection.class);

        myFixture.addClass("package demo.f; public @interface MarkAnn {}");
        myFixture.addClass("package demo.f; @MarkAnn public @interface MetaMarkAnn {}");
        myFixture.addClass("package demo.f; public interface BaseMarker { void ping(); }");
        myFixture.addFileToProject("BaseMarker.xml",
                "<mapper namespace='demo.f.BaseMarker'><select id='ping'>SELECT 1</select></mapper>");

        myFixture.addClass("package demo.f; @MarkAnn public interface DirectAnnMapper { void run(); }");
        myFixture.addFileToProject("DirectAnnMapper.xml",
                "<mapper namespace='demo.f.DirectAnnMapper'><select id='run'>SELECT 1</select></mapper>");

        myFixture.addClass("package demo.f; @MetaMarkAnn public interface MetaAnnMapper { void run(); }");
        myFixture.addFileToProject("MetaAnnMapper.xml",
                "<mapper namespace='demo.f.MetaAnnMapper'><select id='run'>SELECT 1</select></mapper>");

        myFixture.addClass("package demo.f; public interface MarkerSubMapper extends BaseMarker { void run(); }");
        myFixture.addFileToProject("MarkerSubMapper.xml",
                "<mapper namespace='demo.f.MarkerSubMapper'><select id='run'>SELECT 1</select></mapper>");

        myFixture.addClass("package demo.f; public interface PlainExcludedMapper { void run(); }");
        myFixture.addFileToProject("PlainExcludedMapper.xml",
                "<mapper namespace='demo.f.PlainExcludedMapper'><select id='run'>SELECT 1</select></mapper>");

        addMapper("demo.def", "DefaultFilterMapper");
        addMapper("demo.dynf", "DynFilterTargetMapper");

        PsiFile xml = myFixture.addFileToProject("scannerFilters.xml",
                "<beans xmlns='http://www.springframework.org/schema/beans'\n"
                        + "       xmlns:p='http://www.springframework.org/schema/p'>\n"
                        + "  <bean class='org.mybatis.spring.mapper.MapperScannerConfigurer'\n"
                        + "        p:basePackage='demo.f'\n"
                        + "        p:annotationClass='demo.f.MarkAnn'\n"
                        + "        p:markerInterface='demo.f.BaseMarker'/>\n"
                        + "  <bean class='org.mybatis.spring.mapper.MapperScannerConfigurer'>\n"
                        + "    <property name='basePackage' value='demo.def'/>\n"
                        + "    <property name='annotationClass' value='java.lang.annotation.Annotation'/>\n"
                        + "    <property name='markerInterface' value='java.lang.Class'/>\n"
                        + "  </bean>\n"
                        + "</beans>\n");

        // Verify XML PSI references on p:annotationClass and p:markerInterface
        assertEquals("demo.f.MarkAnn", ((PsiClass) resolve(xml, "demo.f.MarkAnn", 4)).getQualifiedName());
        assertEquals("demo.f.BaseMarker", ((PsiClass) resolve(xml, "demo.f.BaseMarker", 4)).getQualifiedName());

        // Exact MyBatis-Spring ClassPathMapperScanner filter semantics:
        // - Direct @MarkAnn matches (OR semantics with markerInterface)
        // - Meta-annotated @MetaMarkAnn matches (Spring AnnotationTypeFilter)
        // - Sub-interface MarkerSubMapper matches
        // - BaseMarker ITSELF is excluded!
        // - PlainExcludedMapper is excluded!
        // - Default Annotation / Class filters act as unfiltered
        assertTrue(SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.f.DirectAnnMapper")));
        assertTrue(SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.f.MetaAnnMapper")));
        assertTrue(SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.f.MarkerSubMapper")));
        assertFalse("markerInterface itself must NOT be registered as a mapper bean",
                SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.f.BaseMarker")));
        assertFalse("Unmatched interface must be excluded by filters",
                SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.f.PlainExcludedMapper")));
        assertTrue("Default Annotation/Class filters must normalize to unfiltered",
                SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.def.DefaultFilterMapper")));

        // Dynamic / SpEL annotationClass filter in XML MUST fail closed (NOT fail open!)
        myFixture.addFileToProject("dynFilter.xml",
                "<beans xmlns='http://www.springframework.org/schema/beans'>\n"
                        + "  <bean class='org.mybatis.spring.mapper.MapperScannerConfigurer'>\n"
                        + "    <property name='basePackage' value='demo.dynf'/>\n"
                        + "    <property name='annotationClass' value='${app.mapper.annotation}'/>\n"
                        + "  </bean>\n"
                        + "</beans>\n");
        PsiClass dynTarget = myFixture.findClass("demo.dynf.DynFilterTargetMapper");
        assertFalse("Dynamic annotationClass filter must NOT fail open and register demo.dynf unfiltered",
                SpringMapperModel.isSpringManagedMapper(dynTarget));
        assertTrue("Dynamic annotationClass filter must activate fail-closed inspection guard",
                SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(dynTarget));

        // SpEL @MapperScan must NOT produce false missing-package weak warning
        PsiFile spelScan = myFixture.addFileToProject("demo/SpelScanConfig.java",
                "package demo;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "@MapperScan(\"#{appProps.mapperPkg}\")\n"
                        + "public class SpelScanConfig {}\n");
        myFixture.configureFromExistingVirtualFile(spelScan.getVirtualFile());
        assertTrue("SpEL in @MapperScan must not trigger missing-package warning",
                myFixture.doHighlighting().stream().noneMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("does not resolve to a package")));
    }

    public void testDeterminableTypeAliasSourcesXmlBootAndFailClosedDynamicSuperType() {
        myFixture.addClass("package demo.xa; public class XmlArrayEntity {}");
        myFixture.addClass("package demo.xa; import org.apache.ibatis.type.Alias; @Alias(\"xmlNamed\") public class XmlAliasedEntity {}");
        myFixture.addClass("package demo.xa; public class XmlListEntity {}");
        myFixture.addClass("package demo.xa; public class XmlPAttrEntity {}");
        myFixture.addClass("package demo.xp; public class XmlBase {}");
        myFixture.addClass("package demo.xp; public class XmlSubEntity extends XmlBase {}");
        myFixture.addClass("package demo.xp; public class XmlNonSubEntity {}");
        myFixture.addClass("package demo.xdyn; public class XmlDynSuperEntity {}");
        myFixture.addClass("package demo.xprof; public class XmlProfEntity {}");
        myFixture.addClass("package demo.xabs; public class XmlAbstractEntity {}");

        myFixture.addClass("package demo.bsplit; public class BootBase {}");
        myFixture.addClass("package demo.bsplit; public class BootGoodEntity extends BootBase {}");
        myFixture.addClass("package demo.bsplit; public class BootFilteredEntity {}");
        myFixture.addClass("package demo.bmp; public class MpFreeEntity {}");
        myFixture.addClass("package demo.bcloud; public class CloudGatedEntity {}");
        myFixture.addClass("package demo.bspel; public class SpelSuperEntity {}");

        PsiClass mapperClass = myFixture.addClass("package demo; public interface AliasCheckMapper { void find(); }");

        PsiFile springXml = myFixture.addFileToProject("mybatis-spring.xml",
                "<beans xmlns='http://www.springframework.org/schema/beans'\n"
                        + "       xmlns:p='http://www.springframework.org/schema/p'>\n"
                        + "  <bean id='ssf1' class='org.mybatis.spring.SqlSessionFactoryBean'\n"
                        + "        p:typeAliasesPackage='demo.xp'\n"
                        + "        p:typeAliasesSuperType='demo.xp.XmlBase'\n"
                        + "        p:typeAliases='demo.xa.XmlPAttrEntity'>\n"
                        + "    <property name='mapperLocations'>\n"
                        + "      <array><value>classpath*:xml-mappers/**/*.xml</value></array>\n"
                        + "    </property>\n"
                        + "  </bean>\n"
                        + "  <bean id='ssf2' class='com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean'>\n"
                        + "    <property name='typeAliases'>\n"
                        + "      <array>\n"
                        + "        <value>demo.xa.XmlArrayEntity</value>\n"
                        + "        <value>demo.xa.XmlAliasedEntity</value>\n"
                        + "      </array>\n"
                        + "    </property>\n"
                        + "  </bean>\n"
                        + "  <bean id='ssf3' class='org.mybatis.spring.SqlSessionFactoryBean'>\n"
                        + "    <property name='typeAliases'>\n"
                        + "      <list><value>demo.xa.XmlListEntity</value></list>\n"
                        + "    </property>\n"
                        + "  </bean>\n"
                        + "  <bean id='ssfDynSuper' class='org.mybatis.spring.SqlSessionFactoryBean'>\n"
                        + "    <property name='typeAliasesPackage' value='demo.xdyn'/>\n"
                        + "    <property name='typeAliasesSuperType' value='${app.superType}'/>\n"
                        + "  </bean>\n"
                        + "  <bean id='ssfAbs' class='org.mybatis.spring.SqlSessionFactoryBean' abstract='true'>\n"
                        + "    <property name='typeAliasesPackage' value='demo.xabs'/>\n"
                        + "  </bean>\n"
                        + "  <beans profile='dev'>\n"
                        + "    <bean id='ssfProf' class='org.mybatis.spring.SqlSessionFactoryBean'>\n"
                        + "      <property name='typeAliasesPackage' value='demo.xprof'/>\n"
                        + "    </bean>\n"
                        + "  </beans>\n"
                        + "</beans>\n");

        // Split Boot config: package in application.yml, super-type in application.properties
        myFixture.addFileToProject("application.yml",
                "mybatis:\n"
                        + "  type-aliases-package: demo.bsplit\n"
                        + "mybatis-plus:\n"
                        + "  type-aliases-package: demo.bmp\n"
                        + "---\n"
                        + "spring:\n"
                        + "  config:\n"
                        + "    activate:\n"
                        + "      on-cloud-platform: kubernetes\n"
                        + "mybatis:\n"
                        + "  type-aliases-package: demo.bcloud\n");
        myFixture.addFileToProject("application.properties",
                "mybatis.type-aliases-super-type=demo.bsplit.BootBase\n");

        // Verify Spring XML PSI references on SqlSessionFactoryBean attributes
        PsiElement pkgRef = resolve(springXml, "p:typeAliasesPackage='demo.xp'", 23);
        assertTrue(pkgRef instanceof PsiPackage);
        assertEquals("demo.xp", ((PsiPackage) pkgRef).getQualifiedName());
        assertEquals("demo.xp.XmlBase", ((PsiClass) resolve(springXml, "demo.xp.XmlBase", 5)).getQualifiedName());
        assertEquals("demo.xa.XmlPAttrEntity", ((PsiClass) resolve(springXml, "demo.xa.XmlPAttrEntity", 5)).getQualifiedName());

        // Verify mapperLocations <array> extracted cleanly
        assertEquals(Collections.singletonList("xml-mappers"),
                SpringMapperModel.resolveConfiguredMapperSubDir(mapperClass));

        PsiFile mapperXml = myFixture.addFileToProject("AliasCheckMapper.xml",
                "<mapper namespace='demo.AliasCheckMapper'>\n"
                        + "  <select id='a1' resultType='xmlArrayEntity'/>\n"
                        + "  <select id='a2' resultType='xmlNamed'/>\n"
                        + "  <select id='a3' resultType='xmlListEntity'/>\n"
                        + "  <select id='a4' resultType='xmlPAttrEntity'/>\n"
                        + "  <select id='a5' resultType='xmlSubEntity'/>\n"
                        + "  <select id='a6' resultType='xmlNonSubEntity'/>\n"
                        + "  <select id='a7' resultType='xmlDynSuperEntity'/>\n"
                        + "  <select id='a8' resultType='xmlProfEntity'/>\n"
                        + "  <select id='a9' resultType='xmlAbstractEntity'/>\n"
                        + "  <select id='b1' resultType='bootGoodEntity'/>\n"
                        + "  <select id='b2' resultType='bootFilteredEntity'/>\n"
                        + "  <select id='b3' resultType='mpFreeEntity'/>\n"
                        + "  <select id='b4' resultType='cloudGatedEntity'/>\n"
                        + "</mapper>\n");

        // Positive assertions
        assertEquals("demo.xa.XmlArrayEntity", ((PsiClass) resolve(mapperXml, "resultType='xmlArrayEntity'", 12)).getQualifiedName());
        assertEquals("demo.xa.XmlAliasedEntity", ((PsiClass) resolve(mapperXml, "resultType='xmlNamed'", 12)).getQualifiedName());
        assertEquals("demo.xa.XmlListEntity", ((PsiClass) resolve(mapperXml, "resultType='xmlListEntity'", 12)).getQualifiedName());
        assertEquals("demo.xa.XmlPAttrEntity", ((PsiClass) resolve(mapperXml, "resultType='xmlPAttrEntity'", 12)).getQualifiedName());
        assertEquals("demo.xp.XmlSubEntity", ((PsiClass) resolve(mapperXml, "resultType='xmlSubEntity'", 12)).getQualifiedName());
        assertEquals("demo.bsplit.BootGoodEntity", ((PsiClass) resolve(mapperXml, "resultType='bootGoodEntity'", 12)).getQualifiedName());
        assertEquals("demo.bmp.MpFreeEntity", ((PsiClass) resolve(mapperXml, "resultType='mpFreeEntity'", 12)).getQualifiedName());

        // Negative / fail-closed assertions
        assertNull("Filtered by XML typeAliasesSuperType", resolve(mapperXml, "resultType='xmlNonSubEntity'", 12));
        assertNull("Dynamic XML typeAliasesSuperType must fail closed (never scan unfiltered)",
                resolve(mapperXml, "resultType='xmlDynSuperEntity'", 12));
        assertNull("Profile-gated XML SqlSessionFactoryBean must not guess active",
                resolve(mapperXml, "resultType='xmlProfEntity'", 12));
        assertNull("Abstract XML SqlSessionFactoryBean must be ignored",
                resolve(mapperXml, "resultType='xmlAbstractEntity'", 12));
        assertNull("Split Boot super-type in application.properties must filter application.yml package",
                resolve(mapperXml, "resultType='bootFilteredEntity'", 12));
        assertNull("Cloud-platform-gated YAML section must not guess active",
                resolve(mapperXml, "resultType='cloudGatedEntity'", 12));

        // Completion reflects XML typeAliases and excludes filtered/fail-closed entries
        myFixture.configureByText("AliasComp.xml",
                "<mapper namespace='demo.AliasCheckMapper'><select id='q' resultType='<caret>'/></mapper>");
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new LinkedHashSet<>();
        if (items != null) {
            for (LookupElement item : items) names.add(item.getLookupString());
        }
        assertTrue(names.contains("XmlArrayEntity"));
        assertTrue(names.contains("xmlNamed"));
        assertTrue(names.contains("BootGoodEntity"));
        assertFalse(names.contains("XmlDynSuperEntity"));
        assertFalse(names.contains("BootFilteredEntity"));

        // Dynamic SpEL in Boot type-aliases-super-type must fail closed
        myFixture.addFileToProject("bootstrap.yml",
                "mybatis-plus:\n"
                        + "  type-aliases-package: demo.bspel\n"
                        + "  type-aliases-super-type: '#{env.baseClass}'\n");
        PsiFile spelXml = myFixture.addFileToProject("SpelAlias.xml",
                "<mapper namespace='demo.AliasCheckMapper'><select id='s' resultType='spelSuperEntity'/></mapper>");
        assertNull("SpEL Boot type-aliases-super-type must fail closed",
                resolve(spelXml, "resultType='spelSuperEntity'", 12));

        // Live edit to Spring XML: uncommitted fails closed, commit updates
        Document doc = editUncommitted(springXml, "<beans xmlns='http://www.springframework.org/schema/beans'/>");
        assertNull("Uncommitted Spring XML edit must fail closed on XML typeAliases",
                resolve(mapperXml, "resultType='xmlArrayEntity'", 12));
        commitDoc(doc);
        assertNull("After commit removing bean, alias must stay removed",
                resolve(mapperXml, "resultType='xmlArrayEntity'", 12));
    }

    public void testSpringXmlNestedValueNodesRegistrationAliasesFiltersAndNavigation() {
        myFixture.enableInspections(SpringMapperInjectionInspection.class);

        myFixture.addClass("package demo.nv.ann; public @interface NestedMark {}");
        myFixture.addClass("package demo.nv.marker; public interface NestedMarker { void ping(); }");

        myFixture.addClass("package demo.nv.f; import demo.nv.ann.NestedMark; "
                + "@NestedMark public interface NestedAnnMapper { void run(); }");
        myFixture.addFileToProject("NestedAnnMapper.xml",
                "<mapper namespace='demo.nv.f.NestedAnnMapper'><select id='run'>SELECT 1</select></mapper>");
        myFixture.addClass("package demo.nv.f; public interface NestedMarkerSubMapper extends demo.nv.marker.NestedMarker { void run(); }");
        myFixture.addFileToProject("NestedMarkerSubMapper.xml",
                "<mapper namespace='demo.nv.f.NestedMarkerSubMapper'><select id='run'>SELECT 1</select></mapper>");
        myFixture.addClass("package demo.nv.f; public interface PlainNestedExcludedMapper { void run(); }");
        myFixture.addFileToProject("PlainNestedExcludedMapper.xml",
                "<mapper namespace='demo.nv.f.PlainNestedExcludedMapper'><select id='run'>SELECT 1</select></mapper>");

        addMapper("demo.nv.def", "DefaultNestedMapper");
        addMapper("demo.nv.fb", "NestedCtorMapper");
        addMapper("demo.nv.fb", "NestedPropMapper");

        myFixture.addClass("package demo.nv.alias; public class BaseEntity {}");
        PsiClass nestedEntity = myFixture.addClass("package demo.nv.alias; public class NestedEntity extends BaseEntity {}");
        myFixture.addClass("package demo.nv.alias; public class NestedFiltered {}");
        PsiClass nestedListEntity = myFixture.addClass("package demo.nv.extra; public class NestedListEntity {}");
        PsiClass nestedTypedEntity = myFixture.addClass("package demo.nv.extra; public class NestedTypedEntity {}");
        PsiClass nullSuperEntity = myFixture.addClass("package demo.nv.nullsuper; public class NullSuperEntity {}");
        PsiClass nestedMapper = myFixture.addClass("package demo.nv; public interface NestedAliasMapper { void find(); }");

        PsiFile xml = myFixture.addFileToProject("nestedContext.xml",
                "<beans xmlns='http://www.springframework.org/schema/beans'>\n"
                        + "  <bean class='org.mybatis.spring.mapper.MapperScannerConfigurer'>\n"
                        + "    <property name='basePackage'><value>demo.nv.f</value></property>\n"
                        + "    <property name='annotationClass'><value>demo.nv.ann.NestedMark</value></property>\n"
                        + "    <property name='markerInterface'><value>demo.nv.marker.NestedMarker</value></property>\n"
                        + "  </bean>\n"
                        + "  <bean class='org.mybatis.spring.mapper.MapperScannerConfigurer'>\n"
                        + "    <property name='basePackage'><value>demo.nv.def</value></property>\n"
                        + "    <property name='annotationClass'><value>java.lang.annotation.Annotation</value></property>\n"
                        + "    <property name='markerInterface'><null/></property>\n"
                        + "  </bean>\n"
                        + "  <bean class='org.mybatis.spring.mapper.MapperFactoryBean'>\n"
                        + "    <constructor-arg><value>demo.nv.fb.NestedCtorMapper</value></constructor-arg>\n"
                        + "  </bean>\n"
                        + "  <bean class='org.mybatis.spring.mapper.MapperFactoryBean'>\n"
                        + "    <property name='mapperInterface'><value>demo.nv.fb.NestedPropMapper</value></property>\n"
                        + "  </bean>\n"
                        + "  <bean id='ssfNested' class='org.mybatis.spring.SqlSessionFactoryBean'>\n"
                        + "    <property name='typeAliasesPackage'><value>demo.nv.alias</value></property>\n"
                        + "    <property name='typeAliasesSuperType'><value>demo.nv.alias.BaseEntity</value></property>\n"
                        + "    <property name='typeAliases'>\n"
                        + "      <list>\n"
                        + "        <value>demo.nv.extra.NestedListEntity</value>\n"
                        + "      </list>\n"
                        + "    </property>\n"
                        + "    <property name='mapperLocations'>\n"
                        + "      <array><value>classpath*:nested-xml/**/*.xml</value></array>\n"
                        + "    </property>\n"
                        + "  </bean>\n"
                        + "  <bean id='ssfTyped' class='com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean'>\n"
                        + "    <property name='typeAliases'>\n"
                        + "      <array><value type='java.lang.Class'>demo.nv.extra.NestedTypedEntity</value></array>\n"
                        + "    </property>\n"
                        + "  </bean>\n"
                        + "  <bean id='ssfNullSuper' class='org.mybatis.spring.SqlSessionFactoryBean'>\n"
                        + "    <property name='typeAliasesPackage'><value>demo.nv.nullsuper</value></property>\n"
                        + "    <property name='typeAliasesSuperType'><null/></property>\n"
                        + "  </bean>\n"
                        + "</beans>\n");

        // Nested <value> text PSI navigation (packages and classes)
        PsiElement scanPkg = resolve(xml, "<value>demo.nv.f</value>", 9);
        assertTrue("Expected PsiPackage ref inside nested <value>", scanPkg instanceof PsiPackage);
        assertEquals("demo.nv.f", ((PsiPackage) scanPkg).getQualifiedName());
        assertEquals("demo.nv.ann.NestedMark",
                ((PsiClass) resolve(xml, "<value>demo.nv.ann.NestedMark</value>", 9)).getQualifiedName());
        assertEquals("demo.nv.marker.NestedMarker",
                ((PsiClass) resolve(xml, "<value>demo.nv.marker.NestedMarker</value>", 9)).getQualifiedName());
        assertEquals("demo.nv.fb.NestedCtorMapper",
                ((PsiClass) resolve(xml, "<value>demo.nv.fb.NestedCtorMapper</value>", 9)).getQualifiedName());
        assertEquals("demo.nv.fb.NestedPropMapper",
                ((PsiClass) resolve(xml, "<value>demo.nv.fb.NestedPropMapper</value>", 9)).getQualifiedName());
        PsiElement aliasPkg = resolve(xml, "<value>demo.nv.alias</value>", 9);
        assertTrue("Expected PsiPackage ref inside nested typeAliasesPackage <value>", aliasPkg instanceof PsiPackage);
        assertEquals("demo.nv.alias", ((PsiPackage) aliasPkg).getQualifiedName());
        assertEquals("demo.nv.alias.BaseEntity",
                ((PsiClass) resolve(xml, "<value>demo.nv.alias.BaseEntity</value>", 9)).getQualifiedName());
        assertEquals("demo.nv.extra.NestedListEntity",
                ((PsiClass) resolve(xml, "<value>demo.nv.extra.NestedListEntity</value>", 9)).getQualifiedName());
        assertEquals("demo.nv.extra.NestedTypedEntity",
                ((PsiClass) resolve(xml, "demo.nv.extra.NestedTypedEntity", 5)).getQualifiedName());

        // Scanner filters and MapperFactoryBean registrations via nested <value>/<null/>
        assertTrue(SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.nv.f.NestedAnnMapper")));
        assertTrue(SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.nv.f.NestedMarkerSubMapper")));
        assertFalse("Unmatched mapper must stay excluded by nested annotation/marker filters",
                SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.nv.f.PlainNestedExcludedMapper")));
        assertTrue(SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.nv.def.DefaultNestedMapper")));
        assertTrue(SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.nv.fb.NestedCtorMapper")));
        assertTrue(SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.nv.fb.NestedPropMapper")));

        // Aliases and mapper-locations from nested <value>/<list>/<array>/<null/>
        assertEquals(Collections.singletonList("nested-xml"),
                SpringMapperModel.resolveConfiguredMapperSubDir(nestedMapper));
        PsiFile mapperXml = myFixture.addFileToProject("NestedAliasMapper.xml",
                "<mapper namespace='demo.nv.NestedAliasMapper'>\n"
                        + "  <select id='s1' resultType='nestedEntity'/>\n"
                        + "  <select id='s2' resultType='nestedFiltered'/>\n"
                        + "  <select id='s3' resultType='nestedListEntity'/>\n"
                        + "  <select id='s4' resultType='nestedTypedEntity'/>\n"
                        + "  <select id='s5' resultType='nullSuperEntity'/>\n"
                        + "</mapper>\n");
        assertEquals(nestedEntity, resolve(mapperXml, "resultType='nestedEntity'", 12));
        assertNull("Non-subtype filtered by nested <value> typeAliasesSuperType",
                resolve(mapperXml, "resultType='nestedFiltered'", 12));
        assertEquals(nestedListEntity, resolve(mapperXml, "resultType='nestedListEntity'", 12));
        assertEquals(nestedTypedEntity, resolve(mapperXml, "resultType='nestedTypedEntity'", 12));
        assertEquals("<null/> superType means unfiltered scan", nullSuperEntity,
                resolve(mapperXml, "resultType='nullSuperEntity'", 12));

        myFixture.configureByText("NestedComp.xml",
                "<mapper namespace='demo.nv.NestedAliasMapper'><select id='q' resultType='<caret>'/></mapper>");
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new LinkedHashSet<>();
        if (items != null) {
            for (LookupElement item : items) names.add(item.getLookupString());
        }
        assertTrue(names.contains("NestedEntity"));
        assertTrue(names.contains("NestedListEntity"));
        assertTrue(names.contains("NestedTypedEntity"));
        assertTrue(names.contains("NullSuperEntity"));
        assertFalse(names.contains("NestedFiltered"));

        PsiFile svc = myFixture.addFileToProject("demo/NestedConsumer.java",
                "package demo;\n"
                        + "import demo.nv.f.*;\n"
                        + "import demo.nv.def.DefaultNestedMapper;\n"
                        + "import demo.nv.fb.*;\n"
                        + "import org.springframework.beans.factory.annotation.Autowired;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "@Service\n"
                        + "public class NestedConsumer {\n"
                        + "    @Autowired private NestedAnnMapper a;\n"
                        + "    @Autowired private NestedMarkerSubMapper b;\n"
                        + "    @Autowired private PlainNestedExcludedMapper c;\n"
                        + "    @Autowired private DefaultNestedMapper d;\n"
                        + "    @Autowired private NestedCtorMapper e;\n"
                        + "    @Autowired private NestedPropMapper f;\n"
                        + "}\n");
        myFixture.configureFromExistingVirtualFile(svc.getVirtualFile());
        List<HighlightInfo> highlights = myFixture.doHighlighting();
        for (String ok : new String[]{"NestedAnnMapper", "NestedMarkerSubMapper", "DefaultNestedMapper",
                "NestedCtorMapper", "NestedPropMapper"}) {
            assertFalse("Nested XML registered mapper must not warn: " + ok,
                    highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains(ok)));
        }
        assertTrue("Filtered-out mapper must still warn",
                highlights.stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("PlainNestedExcludedMapper")));
        List<GutterMark> gutters = myFixture.findAllGutters();
        assertTrue(gutters.stream().anyMatch(g -> g.getTooltipText() != null
                && g.getTooltipText().contains("NestedAnnMapper")));
    }

    public void testSpringXmlMalformedNestedValuesFailClosed() {
        myFixture.enableInspections(SpringMapperInjectionInspection.class);

        myFixture.addClass("package demo.bad; public class BadEntity {}");
        PsiClass ambigMapper = myFixture.addClass("package demo.bad; public interface AmbigMapper { void run(); }");
        myFixture.addFileToProject("AmbigMapper.xml",
                "<mapper namespace='demo.bad.AmbigMapper'><select id='run'>SELECT 1</select></mapper>");
        myFixture.addClass("package demo.bad; public interface ValAttrNestedMapper { void run(); }");
        myFixture.addFileToProject("ValAttrNestedMapper.xml",
                "<mapper namespace='demo.bad.ValAttrNestedMapper'><select id='run'>SELECT 1</select></mapper>");

        PsiFile xml = myFixture.addFileToProject("badNestedContext.xml",
                "<beans xmlns='http://www.springframework.org/schema/beans'>\n"
                        + "  <bean class='org.mybatis.spring.SqlSessionFactoryBean'>\n"
                        + "    <property name='typeAliases'>\n"
                        + "      <array><value><bean class='demo.bad.BadEntity'/></value></array>\n"
                        + "    </property>\n"
                        + "  </bean>\n"
                        + "  <bean class='org.mybatis.spring.SqlSessionFactoryBean'>\n"
                        + "    <property name='typeAliasesPackage'>\n"
                        + "      <value>demo.bad</value>\n"
                        + "      <value>demo.bad</value>\n"
                        + "    </property>\n"
                        + "  </bean>\n"
                        + "  <bean class='org.mybatis.spring.SqlSessionFactoryBean'>\n"
                        + "    <property name='typeAliases'>\n"
                        + "      <array><value type='java.lang.Integer'>demo.bad.BadEntity</value></array>\n"
                        + "    </property>\n"
                        + "  </bean>\n"
                        + "  <bean class='org.mybatis.spring.mapper.MapperScannerConfigurer'>\n"
                        + "    <property name='basePackage' value='demo.bad'>\n"
                        + "      <value>demo.bad</value>\n"
                        + "    </property>\n"
                        + "  </bean>\n"
                        + "</beans>\n");

        PsiFile mapperXml = myFixture.addFileToProject("BadNestedMapper.xml",
                "<mapper namespace='demo.BadNestedMapper'>\n"
                        + "  <select id='s1' resultType='badEntity'/>\n"
                        + "</mapper>\n");
        assertNull("Nested <bean> inside <value>, multiple <value> children, unsupported value type must fail closed",
                resolve(mapperXml, "resultType='badEntity'", 12));
        assertFalse("Ambiguous value attribute + nested <value> scanner must not register",
                SpringMapperModel.isSpringManagedMapper(ambigMapper));
        assertTrue("Ambiguous scanner value must activate fail-closed guard",
                SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(ambigMapper));
        // Navigation for nested value inside unsupported (<bean> child) value must not resolve either
        assertNull("Unsupported nested <value> must not provide navigation",
                resolve(xml, "demo.bad.BadEntity", 5));

        myFixture.configureByText("BadNestedComp.xml",
                "<mapper namespace='demo.BadNestedMapper'><select id='q' resultType='<caret>'/></mapper>");
        LookupElement[] items = myFixture.completeBasic();
        if (items != null) {
            for (LookupElement item : items) {
                assertFalse("Fail-closed alias must not appear in completion: " + item.getLookupString(),
                        "BadEntity".equals(item.getLookupString()));
            }
        }
    }

    public void testConditionalMetaAnnotationsConditionalOnBeanCustomBeanAndLombokInitFalsePositiveGuards() {
        myFixture.enableInspections(SpringMapperInjectionInspection.class);

        myFixture.addClass("package demo.gate; import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty; "
                + "@ConditionalOnProperty(\"l1\") public @interface Level1Gate {}");
        myFixture.addClass("package demo.gate; @Level1Gate public @interface Level2Gate {}");

        addMapper("demo.meta2", "MetaGatedMapper");
        addMapper("demo.condbean", "CondBeanMapper");
        addMapper("demo.custombean", "CustomProxyMapper");
        addMapper("demo.lombokinit", "InitializedFinalMapper");
        addMapper("demo.realwarn", "TrulyUnregMapper");

        // 2-level composed meta-conditional @MapperScan (with missing package too -> must not warn!)
        PsiFile metaScanFile = myFixture.addFileToProject("demo/MetaGatedConfig.java",
                "package demo;\n"
                        + "import demo.gate.Level2Gate;\n"
                        + "import demo.custombean.CustomProxyMapper;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@Configuration @Level2Gate\n"
                        + "@MapperScan({\"demo.meta2\", \"demo.optional.missing.pkg\"})\n"
                        + "public class MetaGatedConfig {\n"
                        + "    @Bean @ConditionalOnMissingBean\n"
                        + "    public CustomProxyMapper customProxyMapper() {\n"
                        + "        return createProxy();\n"
                        + "    }\n"
                        + "    private CustomProxyMapper createProxy() { return null; }\n"
                        + "}\n");

        myFixture.configureFromExistingVirtualFile(metaScanFile.getVirtualFile());
        assertTrue("Conditionally gated @MapperScan must not emit missing-package false warning",
                myFixture.doHighlighting().stream().noneMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("demo.optional.missing.pkg")));

        // Meta-gated and custom proxy mappers must NOT claim unconditional registration
        assertFalse(SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.meta2.MetaGatedMapper")));
        assertFalse(SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.custombean.CustomProxyMapper")));

        // Service gated by @ConditionalOnBean -> no false warning for CondBeanMapper
        PsiFile condOnBeanSvc = myFixture.addFileToProject("demo/CondOnBeanService.java",
                "package demo;\n"
                        + "import demo.condbean.CondBeanMapper;\n"
                        + "import org.springframework.beans.factory.annotation.Autowired;\n"
                        + "import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "@Service @ConditionalOnBean(CondBeanMapper.class)\n"
                        + "public class CondOnBeanService {\n"
                        + "    @Autowired private CondBeanMapper mapper;\n"
                        + "}\n");
        myFixture.configureFromExistingVirtualFile(condOnBeanSvc.getVirtualFile());
        assertTrue("@ConditionalOnBean service must not false-warn",
                myFixture.doHighlighting().stream().noneMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("CondBeanMapper")));

        // Main service checking composed meta-gate, custom @Bean, Lombok initialized final, and real unregistered mapper
        PsiFile mainSvc = myFixture.addFileToProject("demo/GuardCheckService.java",
                "package demo;\n"
                        + "import demo.meta2.MetaGatedMapper;\n"
                        + "import demo.custombean.CustomProxyMapper;\n"
                        + "import demo.lombokinit.InitializedFinalMapper;\n"
                        + "import demo.realwarn.TrulyUnregMapper;\n"
                        + "import lombok.RequiredArgsConstructor;\n"
                        + "import org.springframework.beans.factory.annotation.Autowired;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "@Service @RequiredArgsConstructor\n"
                        + "public class GuardCheckService {\n"
                        + "    @Autowired private MetaGatedMapper metaGated;\n"
                        + "    @Autowired private CustomProxyMapper customProxy;\n"
                        + "    private final InitializedFinalMapper alreadyInitialized = null;\n"
                        + "    private final TrulyUnregMapper trulyUnreg;\n"
                        + "}\n");
        myFixture.configureFromExistingVirtualFile(mainSvc.getVirtualFile());
        List<HighlightInfo> highlights = myFixture.doHighlighting();
        assertFalse("2-level meta-conditional @MapperScan must fail closed (no false warning)",
                highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("MetaGatedMapper")));
        assertFalse("@Bean returning mapper interface directly must not false-warn",
                highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("CustomProxyMapper")));
        assertFalse("Initialized final field in @RequiredArgsConstructor is not injected by Lombok",
                highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("InitializedFinalMapper")));
        assertTrue("Truly unregistered Lombok final mapper MUST still warn",
                highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("TrulyUnregMapper")));
    }
}
