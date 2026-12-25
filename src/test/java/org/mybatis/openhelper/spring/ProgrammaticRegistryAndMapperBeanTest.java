package org.mybatis.openhelper.spring;

import com.intellij.codeInsight.daemon.GutterMark;
import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.psi.*;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.navigation.MissingMapperStatementInspection;

import java.util.*;

/**
 * IDEA 2021.1 fixture tests for statically-provable {@code TypeAliasRegistry} registrations,
 * {@code ConfigurationCustomizer}/{@code SqlSessionFactoryBeanCustomizer}, and programmatic
 * {@code MapperScannerConfigurer} / {@code MapperFactoryBean} / {@code SqlSessionTemplate} {@code @Bean}
 * registration — covering positive/negative entry points, profile/conditional gates, dynamic fail-closed,
 * cross-config ambiguity/conflicts, and live committed/uncommitted edit invalidation.
 */
public class ProgrammaticRegistryAndMapperBeanTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Class<T> {}");
        myFixture.addClass("package java.lang.annotation; public interface Annotation {}");
        myFixture.addClass("package org.apache.ibatis.type; public @interface Alias { String value(); }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Mapper {}");
        myFixture.addClass("package org.apache.ibatis.type; "
                + "public class TypeAliasRegistry { "
                + "  public void registerAlias(Class<?> type) {} "
                + "  public void registerAlias(String alias, Class<?> value) {} "
                + "  public void registerAlias(String alias, String value) {} "
                + "  public void registerAliases(String packageName) {} "
                + "  public void registerAliases(String packageName, Class<?> superType) {} "
                + "}");
        myFixture.addClass("package org.apache.ibatis.session; "
                + "import org.apache.ibatis.type.TypeAliasRegistry; "
                + "public class Configuration { "
                + "  public TypeAliasRegistry getTypeAliasRegistry() { return null; } "
                + "}");
        myFixture.addClass("package org.apache.ibatis.session; "
                + "public interface SqlSessionFactory { Configuration getConfiguration(); }");
        myFixture.addClass("package com.baomidou.mybatisplus.core; "
                + "import org.apache.ibatis.session.Configuration; "
                + "public class MybatisConfiguration extends Configuration {}");
        myFixture.addClass("package org.mybatis.spring; "
                + "import org.apache.ibatis.session.Configuration; "
                + "import org.apache.ibatis.session.SqlSessionFactory; "
                + "public class SqlSessionFactoryBean { "
                + "  public void setConfiguration(Configuration c) {} "
                + "  public void setTypeAliasesPackage(String pkg) {} "
                + "  public void setTypeAliasesSuperType(Class<?> superType) {} "
                + "  public SqlSessionFactory getObject() { return null; } "
                + "}");
        myFixture.addClass("package com.baomidou.mybatisplus.extension.spring; "
                + "import org.apache.ibatis.session.Configuration; "
                + "import org.apache.ibatis.session.SqlSessionFactory; "
                + "public class MybatisSqlSessionFactoryBean { "
                + "  public void setConfiguration(Configuration c) {} "
                + "  public void setTypeAliasesPackage(String pkg) {} "
                + "  public SqlSessionFactory getObject() { return null; } "
                + "}");
        myFixture.addClass("package org.mybatis.spring.boot.autoconfigure; "
                + "import org.apache.ibatis.session.Configuration; "
                + "public interface ConfigurationCustomizer { void customize(Configuration configuration); }");
        myFixture.addClass("package com.baomidou.mybatisplus.autoconfigure; "
                + "import com.baomidou.mybatisplus.core.MybatisConfiguration; "
                + "public interface ConfigurationCustomizer { void customize(MybatisConfiguration configuration); }");
        myFixture.addClass("package org.mybatis.spring.boot.autoconfigure; "
                + "import org.mybatis.spring.SqlSessionFactoryBean; "
                + "public interface SqlSessionFactoryBeanCustomizer { void customize(SqlSessionFactoryBean factoryBean); }");
        myFixture.addClass("package org.springframework.beans.factory.config; public interface BeanFactoryPostProcessor {}");
        myFixture.addClass("package org.springframework.beans.factory.support; "
                + "import org.springframework.beans.factory.config.BeanFactoryPostProcessor; "
                + "public interface BeanDefinitionRegistryPostProcessor extends BeanFactoryPostProcessor {}");
        myFixture.addClass("package org.springframework.beans.factory; public interface FactoryBean<T> { T getObject(); }");
        myFixture.addClass("package org.mybatis.spring.mapper; "
                + "import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor; "
                + "public class MapperScannerConfigurer implements BeanDefinitionRegistryPostProcessor { "
                + "  public void setBasePackage(String basePackage) {} "
                + "  public void setAnnotationClass(Class<? extends java.lang.annotation.Annotation> annotationClass) {} "
                + "  public void setMarkerInterface(Class<?> markerInterface) {} "
                + "}");
        myFixture.addClass("package org.mybatis.spring.mapper; "
                + "import org.springframework.beans.factory.FactoryBean; "
                + "public class MapperFactoryBean<T> implements FactoryBean<T> { "
                + "  public MapperFactoryBean() {} "
                + "  public MapperFactoryBean(Class<T> mapperInterface) {} "
                + "  public void setMapperInterface(Class<T> mapperInterface) {} "
                + "  public T getObject() { return null; } "
                + "}");
        myFixture.addClass("package org.mybatis.spring; "
                + "public class SqlSessionTemplate { public <T> T getMapper(Class<T> type) { return null; } }");
        myFixture.addClass("package org.mybatis.spring.annotation; "
                + "public @interface MapperScan { String[] value() default {}; String[] basePackages() default {}; }");
        myFixture.addClass("package org.springframework.context.annotation; public @interface Configuration {}");
        myFixture.addClass("package org.springframework.context.annotation; public @interface Bean {}");
        myFixture.addClass("package org.springframework.context.annotation; public @interface Profile { String[] value(); }");
        myFixture.addClass("package org.springframework.context.annotation; public @interface Conditional { Class<?>[] value(); }");
        myFixture.addClass("package org.springframework.boot.autoconfigure.condition; "
                + "import org.springframework.context.annotation.Conditional; "
                + "@Conditional(Object.class) public @interface ConditionalOnProperty { String value() default \"\"; }");
        myFixture.addClass("package org.springframework.boot.autoconfigure.condition; "
                + "public @interface ConditionalOnMissingBean {}");
        myFixture.addClass("package org.springframework.beans.factory.annotation; "
                + "public @interface Autowired { boolean required() default true; }");
        myFixture.addClass("package org.springframework.beans.factory.annotation; public @interface Value { String value(); }");
        myFixture.addClass("package org.springframework.stereotype; public @interface Component {}");
        myFixture.addClass("package org.springframework.stereotype; public @interface Service {}");
        myFixture.addClass("package org.junit.jupiter.api; public @interface Test {}");
    }

    private PsiElement resolve(PsiFile file, String token, int delta) {
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        PsiReference ref = file.findReferenceAt(pos + delta);
        return ref == null ? null : ref.resolve();
    }

    private ResolveResult[] multiResolve(PsiFile file, String token, int delta) {
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        PsiReference ref = file.findReferenceAt(pos + delta);
        assertNotNull("Expected reference at " + token, ref);
        assertTrue(ref instanceof PsiPolyVariantReference);
        return ((PsiPolyVariantReference) ref).multiResolve(false);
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

    public void testTypeAliasRegistryPositiveEntryPointsAndNavigation() {
        myFixture.addClass("package demo.base; public class BaseModel { public Long id; }");
        PsiClass userModel = myFixture.addClass("package demo.reg; public class UserModel { public String email; }");
        PsiClass fqnModel = myFixture.addClass("package demo.reg; public class FqnModel {}");
        PsiClass implicitModel = myFixture.addClass("package demo.reg; public class ImplicitModel {}");
        PsiClass annotatedModel = myFixture.addClass(
                "package demo.reg; import org.apache.ibatis.type.Alias; @Alias(\"goldTag\") public class TaggedModel {}");
        PsiClass scannedModel = myFixture.addClass("package demo.scanpkg; public class ScannedModel extends demo.base.BaseModel {}");
        myFixture.addClass("package demo.scanpkg; public class FilteredOutModel {}");
        PsiClass mpModel = myFixture.addClass("package demo.mp; public class MpEntity {}");
        PsiClass sfModel = myFixture.addClass("package demo.sf; public class SfEntity {}");
        PsiClass sfObjModel = myFixture.addClass("package demo.sf; public class SfObjEntity {}");
        PsiClass lambdaModel = myFixture.addClass("package demo.cust; public class LambdaEntity {}");
        PsiClass anonModel = myFixture.addClass("package demo.cust; public class AnonEntity {}");
        PsiClass compCustModel = myFixture.addClass("package demo.cust; public class CompCustEntity {}");
        PsiClass mpCustModel = myFixture.addClass("package demo.cust; public class MpCustEntity {}");
        PsiClass fbCustModel = myFixture.addClass("package demo.fbcust; public class FbCustEntity {}");
        PsiClass fbCustRegModel = myFixture.addClass("package demo.fbcust; public class FbCustRegEntity {}");
        myFixture.addClass("package demo; public interface RegMapper { void find(); }");

        myFixture.addClass("package demo.consts; public final class RegConsts { "
                + "public static final String ALIAS_PREFIX = \"custom\"; "
                + "public static final String SCAN_PKG = \"demo.scanpkg\"; "
                + "public static final Class<?> BASE = demo.base.BaseModel.class; "
                + "}");

        PsiFile javaConfig = myFixture.addFileToProject("demo/RegistryBeansConfig.java",
                "package demo;\n"
                        + "import demo.consts.RegConsts;\n"
                        + "import demo.reg.*;\n"
                        + "import demo.mp.MpEntity;\n"
                        + "import demo.sf.*;\n"
                        + "import demo.cust.*;\n"
                        + "import demo.fbcust.FbCustRegEntity;\n"
                        + "import com.baomidou.mybatisplus.core.MybatisConfiguration;\n"
                        + "import org.apache.ibatis.session.Configuration;\n"
                        + "import org.apache.ibatis.session.SqlSessionFactory;\n"
                        + "import org.apache.ibatis.type.TypeAliasRegistry;\n"
                        + "import org.mybatis.spring.SqlSessionFactoryBean;\n"
                        + "import org.mybatis.spring.boot.autoconfigure.ConfigurationCustomizer;\n"
                        + "import org.mybatis.spring.boot.autoconfigure.SqlSessionFactoryBeanCustomizer;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@org.springframework.context.annotation.Configuration\n"
                        + "public class RegistryBeansConfig {\n"
                        + "    @Bean\n"
                        + "    public org.apache.ibatis.session.Configuration mybatisConfig() {\n"
                        + "        org.apache.ibatis.session.Configuration cfg = new org.apache.ibatis.session.Configuration();\n"
                        + "        TypeAliasRegistry reg = cfg.getTypeAliasRegistry();\n"
                        + "        String userAlias = RegConsts.ALIAS_PREFIX + \"User\";\n"
                        + "        reg.registerAlias(userAlias, UserModel.class);\n"
                        + "        reg.registerAlias(\"fqnAlias\", \"demo.reg.FqnModel\");\n"
                        + "        reg.registerAlias(ImplicitModel.class);\n"
                        + "        reg.registerAlias(TaggedModel.class);\n"
                        + "        reg.registerAliases(RegConsts.SCAN_PKG, RegConsts.BASE);\n"
                        + "        reg.registerAliases(\"demo.mp\", Object.class);\n"
                        + "        return cfg;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MybatisConfiguration mpConfig() {\n"
                        + "        MybatisConfiguration cfg = new MybatisConfiguration();\n"
                        + "        cfg.getTypeAliasRegistry().registerAlias(\"mpCust\", MpCustEntity.class);\n"
                        + "        return cfg;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactory factoryWithConfig() {\n"
                        + "        org.apache.ibatis.session.Configuration cfg = new org.apache.ibatis.session.Configuration();\n"
                        + "        cfg.getTypeAliasRegistry().registerAlias(\"sfAlias\", SfEntity.class);\n"
                        + "        SqlSessionFactoryBean bean = new SqlSessionFactoryBean();\n"
                        + "        bean.setConfiguration(cfg);\n"
                        + "        SqlSessionFactory sf = bean.getObject();\n"
                        + "        sf.getConfiguration().getTypeAliasRegistry().registerAlias(\"sfObjAlias\", SfObjEntity.class);\n"
                        + "        return sf;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public ConfigurationCustomizer lambdaCustomizer() {\n"
                        + "        return cfg -> cfg.getTypeAliasRegistry().registerAlias(\"lambdaAlias\", LambdaEntity.class);\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public ConfigurationCustomizer anonCustomizer() {\n"
                        + "        return new ConfigurationCustomizer() {\n"
                        + "            @Override\n"
                        + "            public void customize(org.apache.ibatis.session.Configuration c) {\n"
                        + "                c.getTypeAliasRegistry().registerAlias(\"anonAlias\", AnonEntity.class);\n"
                        + "            }\n"
                        + "        };\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactoryBeanCustomizer fbCustomizer() {\n"
                        + "        return bean -> {\n"
                        + "            bean.setTypeAliasesPackage(\"demo.fbcust\");\n"
                        + "            org.apache.ibatis.session.Configuration cfg = new org.apache.ibatis.session.Configuration();\n"
                        + "            cfg.getTypeAliasRegistry().registerAlias(\"fbCustReg\", FbCustRegEntity.class);\n"
                        + "            bean.setConfiguration(cfg);\n"
                        + "        };\n"
                        + "    }\n"
                        + "}\n");

        myFixture.addFileToProject("demo/ComponentCustomizer.java",
                "package demo;\n"
                        + "import demo.cust.CompCustEntity;\n"
                        + "import org.apache.ibatis.session.Configuration;\n"
                        + "import org.mybatis.spring.boot.autoconfigure.ConfigurationCustomizer;\n"
                        + "import org.springframework.stereotype.Component;\n"
                        + "@Component\n"
                        + "public class ComponentCustomizer implements ConfigurationCustomizer {\n"
                        + "    @Override\n"
                        + "    public void customize(Configuration configuration) {\n"
                        + "        configuration.getTypeAliasRegistry().registerAlias(\"compAlias\", CompCustEntity.class);\n"
                        + "    }\n"
                        + "}\n");

        // Verify Java PSI navigation references in registerAliases / registerAlias(String, String)
        PsiElement pkgTarget = resolve(javaConfig, "\"demo.mp\"", 2);
        assertTrue("Expected PsiPackage ref in registerAliases literal", pkgTarget instanceof PsiPackage);
        assertEquals("demo.mp", ((PsiPackage) pkgTarget).getQualifiedName());

        PsiElement clsTarget = resolve(javaConfig, "\"demo.reg.FqnModel\"", 2);
        assertEquals("Expected PsiClass ref in registerAlias(alias, fqn) literal", fqnModel, clsTarget);

        PsiFile xml = myFixture.addFileToProject("RegMapper.xml",
                "<mapper namespace='demo.RegMapper'>\n"
                        + "  <resultMap id='uMap' type='customUser'><result property='email' column='email'/></resultMap>\n"
                        + "  <select id='s1' resultType='CUSTOMUSER'/>\n"
                        + "  <select id='s2' resultType='fqnAlias'/>\n"
                        + "  <select id='s3' resultType='implicitModel'/>\n"
                        + "  <select id='s4' resultType='goldTag'/>\n"
                        + "  <select id='s5' resultType='scannedModel'/>\n"
                        + "  <select id='s6' resultType='filteredOutModel'/>\n"
                        + "  <select id='s7' resultType='mpEntity'/>\n"
                        + "  <select id='s8' resultType='mpCust'/>\n"
                        + "  <select id='s9' resultType='sfAlias'/>\n"
                        + "  <select id='s10' resultType='sfObjAlias'/>\n"
                        + "  <select id='s11' resultType='lambdaAlias'/>\n"
                        + "  <select id='s12' resultType='anonAlias'/>\n"
                        + "  <select id='s13' resultType='compAlias'/>\n"
                        + "  <select id='s14' resultType='fbCustEntity'/>\n"
                        + "  <select id='s15' resultType='fbCustReg'/>\n"
                        + "</mapper>\n");

        assertEquals(userModel, resolve(xml, "resultType='CUSTOMUSER'", 12));
        assertEquals(fqnModel, resolve(xml, "resultType='fqnAlias'", 12));
        assertEquals(implicitModel, resolve(xml, "resultType='implicitModel'", 12));
        assertEquals(annotatedModel, resolve(xml, "resultType='goldTag'", 12));
        assertEquals(scannedModel, resolve(xml, "resultType='scannedModel'", 12));
        assertNull("FilteredOutModel must be excluded by registerAliases superType",
                resolve(xml, "resultType='filteredOutModel'", 12));
        assertEquals("Object.class superType must act as unfiltered scan", mpModel, resolve(xml, "resultType='mpEntity'", 12));
        assertEquals(mpCustModel, resolve(xml, "resultType='mpCust'", 12));
        assertEquals(sfModel, resolve(xml, "resultType='sfAlias'", 12));
        assertEquals(sfObjModel, resolve(xml, "resultType='sfObjAlias'", 12));
        assertEquals(lambdaModel, resolve(xml, "resultType='lambdaAlias'", 12));
        assertEquals(anonModel, resolve(xml, "resultType='anonAlias'", 12));
        assertEquals(compCustModel, resolve(xml, "resultType='compAlias'", 12));
        assertEquals(fbCustModel, resolve(xml, "resultType='fbCustEntity'", 12));
        assertEquals(fbCustRegModel, resolve(xml, "resultType='fbCustReg'", 12));

        // Property navigation through TypeAliasRegistry alias
        PsiElement prop = resolve(xml, "property='email'", 11);
        assertTrue(prop instanceof PsiField);

        // Completion includes TypeAliasRegistry aliases
        myFixture.configureByText("RegComp.xml",
                "<mapper namespace='demo.RegMapper'><select id='q' resultType='<caret>'/></mapper>");
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new LinkedHashSet<>();
        if (items != null) {
            for (LookupElement item : items) names.add(item.getLookupString());
        }
        assertTrue(names.contains("customUser"));
        assertTrue(names.contains("fqnAlias"));
        assertTrue(names.contains("lambdaAlias"));
        assertTrue(names.contains("compAlias"));
        assertFalse(names.contains("FilteredOutModel"));
    }

    public void testTypeAliasRegistryNegativeEntryPointsProfilesConditionalsAndConflicts() {
        myFixture.addClass("package demo.neg; public class HelperEntity {}");
        myFixture.addClass("package demo.neg; public class NonCompCustEntity {}");
        myFixture.addClass("package demo.neg; public class TestEntity {}");
        myFixture.addClass("package demo.neg; public class WrongReturnEntity {}");
        myFixture.addClass("package demo.neg; public class DeadLocalEntity {}");
        myFixture.addClass("package demo.neg; public class FakeRegEntity {}");
        myFixture.addClass("package demo.neg; public class ProfileEntity {}");
        myFixture.addClass("package demo.neg; public class MetaProfileEntity {}");
        myFixture.addClass("package demo.neg; public class CondPropEntity {}");
        myFixture.addClass("package demo.neg; public class CondMissingEntity {}");
        myFixture.addClass("package demo.neg; public class BranchEntity {}");
        myFixture.addClass("package demo.neg; public class CondOverA {}");
        myFixture.addClass("package demo.neg; public class CondOverB {}");
        myFixture.addClass("package demo.neg; public class DynArgEntity {}");
        myFixture.addClass("package demo.neg; public class WildcardPkgEntity {}");

        // Conflict / ambiguity targets
        PsiClass dupA = myFixture.addClass("package demo.dup; public class DupA { public Long id; }");
        PsiClass dupB = myFixture.addClass("package demo.dup; public class DupB { public Long id; }");
        myFixture.addClass("package demo.shared; public interface IBaseA {}");
        myFixture.addClass("package demo.shared; public interface IBaseB {}");
        myFixture.addClass("package demo.shared; public class OnlyBaseA implements IBaseA {}");
        PsiClass bothBases = myFixture.addClass("package demo.shared; public class BothBases implements IBaseA, IBaseB {}");
        myFixture.addClass("package demo; public interface NegRegMapper { void find(); }");

        // Meta-annotated @Profile("dev")
        myFixture.addClass("package demo.meta; import org.springframework.context.annotation.Profile; "
                + "@Profile(\"dev\") public @interface DevOnly {}");
        // Unrelated fake registry
        myFixture.addClass("package demo.fake; public class FakeRegistry { public void registerAlias(String a, Class<?> c) {} }");

        myFixture.addFileToProject("demo/PlainNonComponentCustomizer.java",
                "package demo;\n"
                        + "import demo.neg.NonCompCustEntity;\n"
                        + "import org.apache.ibatis.session.Configuration;\n"
                        + "import org.mybatis.spring.boot.autoconfigure.ConfigurationCustomizer;\n"
                        + "public class PlainNonComponentCustomizer implements ConfigurationCustomizer {\n"
                        + "    @Override\n"
                        + "    public void customize(Configuration c) {\n"
                        + "        c.getTypeAliasRegistry().registerAlias(\"nonCompAlias\", NonCompCustEntity.class);\n"
                        + "    }\n"
                        + "}\n");

        myFixture.addFileToProject("demo/NegRegistryConfig.java",
                "package demo;\n"
                        + "import demo.dup.*;\n"
                        + "import demo.fake.FakeRegistry;\n"
                        + "import demo.meta.DevOnly;\n"
                        + "import demo.neg.*;\n"
                        + "import demo.shared.IBaseA;\n"
                        + "import org.apache.ibatis.session.Configuration;\n"
                        + "import org.apache.ibatis.type.TypeAliasRegistry;\n"
                        + "import org.junit.jupiter.api.Test;\n"
                        + "import org.springframework.beans.factory.annotation.Value;\n"
                        + "import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;\n"
                        + "import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Profile;\n"
                        + "@org.springframework.context.annotation.Configuration\n"
                        + "public class NegRegistryConfig {\n"
                        + "    private String mutableName = \"mutAlias\";\n"
                        + "    @Value(\"${app.alias}\") private final String valAlias = \"valAlias\";\n"
                        + "    public Configuration notABeanHelper() {\n"
                        + "        Configuration c = new Configuration();\n"
                        + "        c.getTypeAliasRegistry().registerAlias(\"helperAlias\", HelperEntity.class);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Test @Bean\n"
                        + "    public Configuration testBean() {\n"
                        + "        Configuration c = new Configuration();\n"
                        + "        c.getTypeAliasRegistry().registerAlias(\"testAlias\", TestEntity.class);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public String wrongReturnTypeBean() {\n"
                        + "        Configuration c = new Configuration();\n"
                        + "        c.getTypeAliasRegistry().registerAlias(\"wrongRetAlias\", WrongReturnEntity.class);\n"
                        + "        FakeRegistry fake = new FakeRegistry();\n"
                        + "        fake.registerAlias(\"fakeRegAlias\", FakeRegEntity.class);\n"
                        + "        return \"ignored\";\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public Configuration deadLocalAndDynamicBean(boolean flag, String paramAlias) {\n"
                        + "        Configuration real = new Configuration();\n"
                        + "        Configuration dead = new Configuration();\n"
                        + "        dead.getTypeAliasRegistry().registerAlias(\"deadLocalAlias\", DeadLocalEntity.class);\n"
                        + "        TypeAliasRegistry reg = real.getTypeAliasRegistry();\n"
                        + "        if (flag) { reg.registerAlias(\"branchAlias\", BranchEntity.class); }\n"
                        + "        reg.registerAlias(\"condOverAlias\", CondOverA.class);\n"
                        + "        if (flag) { reg.registerAlias(\"condOverAlias\", CondOverB.class); }\n"
                        + "        reg.registerAlias(paramAlias, DynArgEntity.class);\n"
                        + "        reg.registerAlias(mutableName, DynArgEntity.class);\n"
                        + "        reg.registerAlias(valAlias, DynArgEntity.class);\n"
                        + "        reg.registerAliases(\"demo.*\");\n"
                        + "        reg.registerAlias(\"ambigAlias\", DupA.class);\n"
                        + "        reg.registerAliases(\"demo.shared\", IBaseA.class);\n"
                        + "        return real;\n"
                        + "    }\n"
                        + "    @Bean @Profile(\"dev\")\n"
                        + "    public Configuration profileBean() {\n"
                        + "        Configuration c = new Configuration();\n"
                        + "        c.getTypeAliasRegistry().registerAlias(\"profileAlias\", ProfileEntity.class);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean @DevOnly\n"
                        + "    public Configuration metaProfileBean() {\n"
                        + "        Configuration c = new Configuration();\n"
                        + "        c.getTypeAliasRegistry().registerAlias(\"metaProfileAlias\", MetaProfileEntity.class);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean @ConditionalOnProperty(\"feature.enabled\")\n"
                        + "    public Configuration condPropBean() {\n"
                        + "        Configuration c = new Configuration();\n"
                        + "        c.getTypeAliasRegistry().registerAlias(\"condPropAlias\", CondPropEntity.class);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean @ConditionalOnMissingBean\n"
                        + "    public Configuration condMissingBean() {\n"
                        + "        Configuration c = new Configuration();\n"
                        + "        c.getTypeAliasRegistry().registerAlias(\"condMissingAlias\", CondMissingEntity.class);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public Configuration dupPartnerBean() {\n"
                        + "        Configuration c = new Configuration();\n"
                        + "        c.getTypeAliasRegistry().registerAlias(\"ambigAlias\", DupB.class);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "}\n");

        myFixture.addFileToProject("application.yml",
                "mybatis:\n"
                        + "  type-aliases-package: demo.shared\n"
                        + "  type-aliases-super-type: demo.shared.IBaseB\n");

        PsiFile xml = myFixture.addFileToProject("NegRegMapper.xml",
                "<mapper namespace='demo.NegRegMapper'>\n"
                        + "  <resultMap id='ambigMap' type='ambigAlias'><result property='missingProp' column='x'/></resultMap>\n"
                        + "  <select id='n1' resultType='helperAlias'/>\n"
                        + "  <select id='n2' resultType='nonCompAlias'/>\n"
                        + "  <select id='n3' resultType='testAlias'/>\n"
                        + "  <select id='n4' resultType='wrongRetAlias'/>\n"
                        + "  <select id='n5' resultType='deadLocalAlias'/>\n"
                        + "  <select id='n6' resultType='fakeRegAlias'/>\n"
                        + "  <select id='n7' resultType='profileAlias'/>\n"
                        + "  <select id='n8' resultType='metaProfileAlias'/>\n"
                        + "  <select id='n9' resultType='condPropAlias'/>\n"
                        + "  <select id='n10' resultType='condMissingAlias'/>\n"
                        + "  <select id='n11' resultType='branchAlias'/>\n"
                        + "  <select id='n12' resultType='condOverAlias'/>\n"
                        + "  <select id='n13' resultType='mutAlias'/>\n"
                        + "  <select id='n14' resultType='valAlias'/>\n"
                        + "  <select id='n15' resultType='wildcardPkgEntity'/>\n"
                        + "  <select id='c1' resultType='ambigAlias'/>\n"
                        + "  <select id='c2' resultType='onlyBaseA'/>\n"
                        + "  <select id='c3' resultType='bothBases'/>\n"
                        + "</mapper>\n");

        assertNull("Non-@Bean helper must be ignored", resolve(xml, "resultType='helperAlias'", 12));
        assertNull("Non-@Component ConfigurationCustomizer must be ignored", resolve(xml, "resultType='nonCompAlias'", 12));
        assertNull("@Test @Bean must be ignored", resolve(xml, "resultType='testAlias'", 12));
        assertNull("@Bean with unrelated return type must be ignored", resolve(xml, "resultType='wrongRetAlias'", 12));
        assertNull("Dead unreturned Configuration local must be ignored", resolve(xml, "resultType='deadLocalAlias'", 12));
        assertNull("Unrelated FakeRegistry must be ignored", resolve(xml, "resultType='fakeRegAlias'", 12));
        assertNull("@Profile bean must fail closed", resolve(xml, "resultType='profileAlias'", 12));
        assertNull("Meta-@Profile bean must fail closed", resolve(xml, "resultType='metaProfileAlias'", 12));
        assertNull("@ConditionalOnProperty bean must fail closed", resolve(xml, "resultType='condPropAlias'", 12));
        assertNull("@ConditionalOnMissingBean bean must fail closed", resolve(xml, "resultType='condMissingAlias'", 12));
        assertNull("Conditional branch must fail closed", resolve(xml, "resultType='branchAlias'", 12));
        assertNull("Conditional override of earlier alias must fail closed", resolve(xml, "resultType='condOverAlias'", 12));
        assertNull("Mutable field alias must fail closed", resolve(xml, "resultType='mutAlias'", 12));
        assertNull("@Value field alias must fail closed", resolve(xml, "resultType='valAlias'", 12));
        assertNull("Wildcard in registerAliases must fail closed", resolve(xml, "resultType='wildcardPkgEntity'", 12));

        // Ambiguous explicit alias fails closed on resolve(), exposes both on multiResolve(), annotator silent
        assertNull("Ambiguous TypeAliasRegistry alias must return null on resolve()", resolve(xml, "resultType='ambigAlias'", 12));
        ResolveResult[] targets = multiResolve(xml, "resultType='ambigAlias'", 12);
        assertEquals(2, targets.length);
        Set<PsiElement> set = new LinkedHashSet<>();
        for (ResolveResult r : targets) set.add(r.getElement());
        assertTrue(set.contains(dupA));
        assertTrue(set.contains(dupB));

        myFixture.configureFromExistingVirtualFile(xml.getVirtualFile());
        assertTrue("ResultPropertyAnnotator must stay silent on ambiguous TypeAliasRegistry alias",
                myFixture.doHighlighting().stream().noneMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("missingProp")));

        // SuperType conflict between TypeAliasRegistry and application.yml
        assertNull("Disagreed superType candidate must fail closed", resolve(xml, "resultType='onlyBaseA'", 12));
        assertEquals("Agreed BothBases must resolve", bothBases, resolve(xml, "resultType='bothBases'", 12));
    }

    public void testProgrammaticMapperScannerConfigurerAndMapperFactoryBeanPositive() {
        myFixture.enableInspections(SpringMapperInjectionInspection.class, MissingMapperStatementInspection.class);

        myFixture.addClass("package demo.marker; public @interface CustomMapperAnn {}");
        myFixture.addClass("package demo.marker; public interface BaseDao {}");

        PsiClass scanned1 = myFixture.addClass("package demo.scan1; public interface ScanOneMapper { void find(); }");
        myFixture.addFileToProject("ScanOneMapper.xml",
                "<mapper namespace='demo.scan1.ScanOneMapper'><select id='find'>SELECT 1</select></mapper>");

        PsiClass scannedWild = myFixture.addClass("package demo.mod.wild; public interface WildMapper { void find(); }");
        myFixture.addFileToProject("WildMapper.xml",
                "<mapper namespace='demo.mod.wild.WildMapper'><select id='find'>SELECT 1</select></mapper>");

        PsiClass filteredMatch = myFixture.addClass(
                "package demo.filtered; import demo.marker.*; @CustomMapperAnn public interface FilteredMatchMapper extends BaseDao { void find(); }");
        myFixture.addFileToProject("FilteredMatchMapper.xml",
                "<mapper namespace='demo.filtered.FilteredMatchMapper'><select id='find'>SELECT 1</select></mapper>");

        PsiClass filteredMiss = myFixture.addClass(
                "package demo.filtered; public interface FilteredMissMapper { void find(); }");
        myFixture.addFileToProject("FilteredMissMapper.xml",
                "<mapper namespace='demo.filtered.FilteredMissMapper'><select id='find'>SELECT 1</select></mapper>");

        PsiClass ctorFbMapper = myFixture.addClass("package demo.fb; public interface CtorFbMapper { void find(); }");
        myFixture.addFileToProject("CtorFbMapper.xml",
                "<mapper namespace='demo.fb.CtorFbMapper'><select id='find'>SELECT 1</select></mapper>");

        PsiClass setterFbMapper = myFixture.addClass("package demo.fb; public interface SetterFbMapper { void find(); }");
        myFixture.addFileToProject("SetterFbMapper.xml",
                "<mapper namespace='demo.fb.SetterFbMapper'><select id='find'>SELECT 1</select></mapper>");

        PsiClass overwrittenMapper = myFixture.addClass("package demo.fb; public interface OverwrittenMapper { void find(); }");
        myFixture.addFileToProject("OverwrittenMapper.xml",
                "<mapper namespace='demo.fb.OverwrittenMapper'><select id='find'>SELECT 1</select></mapper>");

        PsiClass getObjMapper = myFixture.addClass("package demo.fb; public interface GetObjMapper { void find(); }");
        myFixture.addFileToProject("GetObjMapper.xml",
                "<mapper namespace='demo.fb.GetObjMapper'><select id='find'>SELECT 1</select></mapper>");

        PsiClass tplMapper = myFixture.addClass("package demo.fb; public interface TemplateMapper { void find(); }");
        myFixture.addFileToProject("TemplateMapper.xml",
                "<mapper namespace='demo.fb.TemplateMapper'><select id='find'>SELECT 1</select></mapper>");

        PsiFile missingXmlMapper = myFixture.addFileToProject("demo/scan1/NoXmlScannedMapper.java",
                "package demo.scan1; public interface NoXmlScannedMapper { String load(long id); }");

        myFixture.addClass("package demo.consts; public final class ScanConsts { "
                + "public static final String SCAN_PKG = \"demo.scan1, demo.*.wild\"; "
                + "public static final Class<demo.fb.SetterFbMapper> SETTER_MAPPER = demo.fb.SetterFbMapper.class; "
                + "}");

        PsiFile beanCfg = myFixture.addFileToProject("demo/ProgrammaticMapperBeansConfig.java",
                "package demo;\n"
                        + "import demo.consts.ScanConsts;\n"
                        + "import demo.fb.*;\n"
                        + "import demo.marker.*;\n"
                        + "import org.mybatis.spring.SqlSessionTemplate;\n"
                        + "import org.mybatis.spring.mapper.MapperFactoryBean;\n"
                        + "import org.mybatis.spring.mapper.MapperScannerConfigurer;\n"
                        + "import org.springframework.beans.factory.support.BeanDefinitionRegistryPostProcessor;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@Configuration\n"
                        + "public class ProgrammaticMapperBeansConfig {\n"
                        + "    @Bean\n"
                        + "    public static MapperScannerConfigurer primaryScanner() {\n"
                        + "        MapperScannerConfigurer cfg = new MapperScannerConfigurer();\n"
                        + "        cfg.setBasePackage(ScanConsts.SCAN_PKG);\n"
                        + "        return cfg;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public static BeanDefinitionRegistryPostProcessor filteredScanner() {\n"
                        + "        MapperScannerConfigurer cfg = new MapperScannerConfigurer();\n"
                        + "        cfg.setBasePackage(\"demo.filtered\");\n"
                        + "        cfg.setAnnotationClass(CustomMapperAnn.class);\n"
                        + "        cfg.setMarkerInterface(BaseDao.class);\n"
                        + "        return cfg;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MapperFactoryBean<CtorFbMapper> ctorMapperBean() {\n"
                        + "        return new MapperFactoryBean<>(CtorFbMapper.class);\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MapperFactoryBean<?> setterMapperBean() {\n"
                        + "        MapperFactoryBean<SetterFbMapper> fb = new MapperFactoryBean<>();\n"
                        + "        fb.setMapperInterface(OverwrittenMapper.class);\n"
                        + "        fb.setMapperInterface(ScanConsts.SETTER_MAPPER);\n"
                        + "        return fb;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public GetObjMapper getObjMapperBean() {\n"
                        + "        MapperFactoryBean<GetObjMapper> fb = new MapperFactoryBean<>(GetObjMapper.class);\n"
                        + "        return fb.getObject();\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public TemplateMapper templateMapperBean(SqlSessionTemplate tpl) {\n"
                        + "        return tpl.getMapper(TemplateMapper.class);\n"
                        + "    }\n"
                        + "}\n");

        // Verify Java package literal PSI reference on MapperScannerConfigurer.setBasePackage
        PsiElement pkgRef = resolve(beanCfg, "\"demo.filtered\"", 2);
        assertTrue("Expected PsiPackage ref in MapperScannerConfigurer.setBasePackage", pkgRef instanceof PsiPackage);
        assertEquals("demo.filtered", ((PsiPackage) pkgRef).getQualifiedName());

        // Verify registration state
        assertTrue(SpringMapperModel.isSpringManagedMapper(scanned1));
        assertTrue(SpringMapperModel.isSpringManagedMapper(scannedWild));
        assertTrue(SpringMapperModel.isSpringManagedMapper(filteredMatch));
        assertFalse("FilteredMissMapper lacks @CustomMapperAnn / BaseDao",
                SpringMapperModel.isSpringManagedMapper(filteredMiss));
        assertTrue(SpringMapperModel.isSpringManagedMapper(ctorFbMapper));
        assertTrue(SpringMapperModel.isSpringManagedMapper(setterFbMapper));
        assertFalse("Overwritten earlier setMapperInterface must not leak",
                SpringMapperModel.isSpringManagedMapper(overwrittenMapper));
        assertTrue(SpringMapperModel.isSpringManagedMapper(getObjMapper));
        assertTrue(SpringMapperModel.isSpringManagedMapper(tplMapper));

        // Verify SpringMapperInjectionInspection + Gutter navigation
        PsiFile service = myFixture.addFileToProject("demo/ConsumerService.java",
                "package demo;\n"
                        + "import demo.scan1.ScanOneMapper;\n"
                        + "import demo.mod.wild.WildMapper;\n"
                        + "import demo.filtered.*;\n"
                        + "import demo.fb.*;\n"
                        + "import org.springframework.beans.factory.annotation.Autowired;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "@Service\n"
                        + "public class ConsumerService {\n"
                        + "    @Autowired private ScanOneMapper scanOne;\n"
                        + "    @Autowired private WildMapper wildMapper;\n"
                        + "    @Autowired private FilteredMatchMapper filteredMatch;\n"
                        + "    @Autowired private FilteredMissMapper filteredMiss;\n"
                        + "    @Autowired private CtorFbMapper ctorFb;\n"
                        + "    @Autowired private SetterFbMapper setterFb;\n"
                        + "    @Autowired private OverwrittenMapper overwritten;\n"
                        + "    @Autowired private GetObjMapper getObj;\n"
                        + "    @Autowired private TemplateMapper tplMapper;\n"
                        + "}\n");

        myFixture.configureFromExistingVirtualFile(service.getVirtualFile());
        List<HighlightInfo> highlights = myFixture.doHighlighting();
        assertFalse(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("ScanOneMapper")));
        assertFalse(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("WildMapper")));
        assertFalse(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("FilteredMatchMapper")));
        assertFalse(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("CtorFbMapper")));
        assertFalse(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("SetterFbMapper")));
        assertFalse(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("GetObjMapper")));
        assertFalse(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("TemplateMapper")));
        assertTrue("FilteredMissMapper must warn",
                highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("FilteredMissMapper")));
        assertTrue("OverwrittenMapper must warn",
                highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("OverwrittenMapper")));

        // Gutter navigation markers show programmatic @Bean registration sources
        List<GutterMark> gutters = myFixture.findAllGutters();
        assertTrue(gutters.stream().anyMatch(g -> g.getTooltipText() != null
                && g.getTooltipText().contains("ScanOneMapper")
                && g.getTooltipText().contains("MapperScannerConfigurer @Bean primaryScanner")));
        assertTrue(gutters.stream().anyMatch(g -> g.getTooltipText() != null
                && g.getTooltipText().contains("CtorFbMapper")
                && g.getTooltipText().contains("MapperFactoryBean @Bean ctorMapperBean")));
        assertTrue(gutters.stream().anyMatch(g -> g.getTooltipText() != null
                && g.getTooltipText().contains("TemplateMapper")
                && g.getTooltipText().contains("SqlSessionTemplate @Bean templateMapperBean")));

        // MissingMapperStatementInspection recognizes programmatic MapperScannerConfigurer @Bean mappers
        myFixture.configureFromExistingVirtualFile(missingXmlMapper.getVirtualFile());
        assertTrue("Programmatic MapperScannerConfigurer mapper missing XML should be flagged",
                myFixture.doHighlighting().stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("NoXmlScannedMapper")));
    }

    public void testProgrammaticMapperBeansNegativeEntryPointsProfilesConditionalsAndFailClosed() {
        myFixture.enableInspections(SpringMapperInjectionInspection.class);

        // Invalid entry point mappers (must NOT register AND MUST still warn in inspection!)
        PsiClass nonBeanMapper = myFixture.addClass("package demo.invalid; public interface NonBeanMapper { void f(); }");
        myFixture.addFileToProject("NonBeanMapper.xml", "<mapper namespace='demo.invalid.NonBeanMapper'><select id='f'>SELECT 1</select></mapper>");
        PsiClass testBeanMapper = myFixture.addClass("package demo.invalid; public interface TestBeanMapper { void f(); }");
        myFixture.addFileToProject("TestBeanMapper.xml", "<mapper namespace='demo.invalid.TestBeanMapper'><select id='f'>SELECT 1</select></mapper>");
        PsiClass deadFbMapper = myFixture.addClass("package demo.invalid; public interface DeadFbMapper { void f(); }");
        myFixture.addFileToProject("DeadFbMapper.xml", "<mapper namespace='demo.invalid.DeadFbMapper'><select id='f'>SELECT 1</select></mapper>");
        PsiClass missingSetterMapper = myFixture.addClass("package demo.invalid; public interface MissingSetterMapper { void f(); }");
        myFixture.addFileToProject("MissingSetterMapper.xml", "<mapper namespace='demo.invalid.MissingSetterMapper'><select id='f'>SELECT 1</select></mapper>");
        PsiClass plainUnregMapper = myFixture.addClass("package demo.plain; public interface PlainUnregMapper { void f(); }");
        myFixture.addFileToProject("PlainUnregMapper.xml", "<mapper namespace='demo.plain.PlainUnregMapper'><select id='f'>SELECT 1</select></mapper>");
        myFixture.addClass("package demo.invalid; public class ConcreteNotMapper {}");

        // Profile / conditional gated mappers (must NOT claim managed, NO gutter, AND inspection fails closed!)
        PsiClass profileScanMapper = myFixture.addClass("package demo.profscan; public interface ProfileScanMapper { void f(); }");
        myFixture.addFileToProject("ProfileScanMapper.xml", "<mapper namespace='demo.profscan.ProfileScanMapper'><select id='f'>SELECT 1</select></mapper>");
        PsiClass condScannerMapper = myFixture.addClass("package demo.condscan; public interface CondScannerMapper { void f(); }");
        myFixture.addFileToProject("CondScannerMapper.xml", "<mapper namespace='demo.condscan.CondScannerMapper'><select id='f'>SELECT 1</select></mapper>");
        PsiClass profileFbMapper = myFixture.addClass("package demo.proffb; public interface ProfileFbMapper { void f(); }");
        myFixture.addFileToProject("ProfileFbMapper.xml", "<mapper namespace='demo.proffb.ProfileFbMapper'><select id='f'>SELECT 1</select></mapper>");
        PsiClass xmlProfileMapper = myFixture.addClass("package demo.xmlprof; public interface XmlProfileMapper { void f(); }");
        myFixture.addFileToProject("XmlProfileMapper.xml", "<mapper namespace='demo.xmlprof.XmlProfileMapper'><select id='f'>SELECT 1</select></mapper>");

        myFixture.addFileToProject("profileContext.xml",
                "<beans xmlns='http://www.springframework.org/schema/beans'>\n"
                        + "  <beans profile='staging'>\n"
                        + "    <bean class='org.mybatis.spring.mapper.MapperFactoryBean'>\n"
                        + "      <property name='mapperInterface' value='demo.xmlprof.XmlProfileMapper'/>\n"
                        + "    </bean>\n"
                        + "  </beans>\n"
                        + "</beans>\n");

        myFixture.addFileToProject("demo/ProfileScanConfig.java",
                "package demo;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "import org.springframework.context.annotation.Profile;\n"
                        + "@Configuration @Profile(\"dev\") @MapperScan(\"demo.profscan\")\n"
                        + "public class ProfileScanConfig {}\n");

        myFixture.addFileToProject("demo/InvalidAndGatedConfig.java",
                "package demo;\n"
                        + "import demo.invalid.*;\n"
                        + "import demo.proffb.ProfileFbMapper;\n"
                        + "import org.junit.jupiter.api.Test;\n"
                        + "import org.mybatis.spring.mapper.MapperFactoryBean;\n"
                        + "import org.mybatis.spring.mapper.MapperScannerConfigurer;\n"
                        + "import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "import org.springframework.context.annotation.Profile;\n"
                        + "@Configuration\n"
                        + "public class InvalidAndGatedConfig {\n"
                        + "    public MapperFactoryBean<NonBeanMapper> notABean() {\n"
                        + "        return new MapperFactoryBean<>(NonBeanMapper.class);\n"
                        + "    }\n"
                        + "    @Test @Bean\n"
                        + "    public MapperFactoryBean<TestBeanMapper> testBean() {\n"
                        + "        return new MapperFactoryBean<>(TestBeanMapper.class);\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public String deadFactoryBean() {\n"
                        + "        MapperFactoryBean<DeadFbMapper> unused = new MapperFactoryBean<>(DeadFbMapper.class);\n"
                        + "        return \"not-a-mapper\";\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MapperFactoryBean<MissingSetterMapper> missingSetter() {\n"
                        + "        return new MapperFactoryBean<>();\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MapperFactoryBean<ConcreteNotMapper> nonInterfaceBean() {\n"
                        + "        return new MapperFactoryBean<>(ConcreteNotMapper.class);\n"
                        + "    }\n"
                        + "    @Bean @ConditionalOnProperty(\"scan.enabled\")\n"
                        + "    public static MapperScannerConfigurer condScanner() {\n"
                        + "        MapperScannerConfigurer c = new MapperScannerConfigurer();\n"
                        + "        c.setBasePackage(\"demo.condscan\");\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean @Profile(\"dev\")\n"
                        + "    public MapperFactoryBean<ProfileFbMapper> profileFb() {\n"
                        + "        return new MapperFactoryBean<>(ProfileFbMapper.class);\n"
                        + "    }\n"
                        + "}\n");

        // None of invalid or gated mappers may be reported as unconditionally Spring-managed
        assertFalse(SpringMapperModel.isSpringManagedMapper(nonBeanMapper));
        assertFalse(SpringMapperModel.isSpringManagedMapper(testBeanMapper));
        assertFalse(SpringMapperModel.isSpringManagedMapper(deadFbMapper));
        assertFalse(SpringMapperModel.isSpringManagedMapper(missingSetterMapper));
        assertFalse(SpringMapperModel.isSpringManagedMapper(plainUnregMapper));
        assertFalse(SpringMapperModel.isSpringManagedMapper(profileScanMapper));
        assertFalse(SpringMapperModel.isSpringManagedMapper(condScannerMapper));
        assertFalse(SpringMapperModel.isSpringManagedMapper(profileFbMapper));
        assertFalse(SpringMapperModel.isSpringManagedMapper(xmlProfileMapper));

        PsiFile svc = myFixture.addFileToProject("demo/MixedService.java",
                "package demo;\n"
                        + "import demo.invalid.*;\n"
                        + "import demo.plain.PlainUnregMapper;\n"
                        + "import demo.profscan.ProfileScanMapper;\n"
                        + "import demo.condscan.CondScannerMapper;\n"
                        + "import demo.proffb.ProfileFbMapper;\n"
                        + "import demo.xmlprof.XmlProfileMapper;\n"
                        + "import org.springframework.beans.factory.annotation.Autowired;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "@Service\n"
                        + "public class MixedService {\n"
                        + "    @Autowired private NonBeanMapper a;\n"
                        + "    @Autowired private TestBeanMapper b;\n"
                        + "    @Autowired private DeadFbMapper c;\n"
                        + "    @Autowired private MissingSetterMapper d;\n"
                        + "    @Autowired private PlainUnregMapper e;\n"
                        + "    @Autowired private ProfileScanMapper f;\n"
                        + "    @Autowired private CondScannerMapper g;\n"
                        + "    @Autowired private ProfileFbMapper h;\n"
                        + "    @Autowired private XmlProfileMapper i;\n"
                        + "}\n");

        myFixture.configureFromExistingVirtualFile(svc.getVirtualFile());
        List<HighlightInfo> highlights = myFixture.doHighlighting();
        // Invalid entry points & plain unregistered MUST still warn!
        assertTrue(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("NonBeanMapper")));
        assertTrue(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("TestBeanMapper")));
        assertTrue(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("DeadFbMapper")));
        assertTrue(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("MissingSetterMapper")));
        assertTrue(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("PlainUnregMapper")));
        // Profile / conditional gated registrations MUST fail closed (no false warnings) AND emit no gutter!
        assertFalse(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("ProfileScanMapper")));
        assertFalse(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("CondScannerMapper")));
        assertFalse(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("ProfileFbMapper")));
        assertFalse(highlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("XmlProfileMapper")));
        assertTrue("Profile/conditional gated mappers must not show registered gutter markers",
                myFixture.findAllGutters().stream().noneMatch(g -> g.getTooltipText() != null
                        && g.getTooltipText().contains("MyBatis Spring Mapper bean")));

        // Now add dynamic / conditional @Bean MapperScannerConfigurer -> fails closed (no registration, inspection silent)
        myFixture.addFileToProject("demo/DynamicBeanConfig.java",
                "package demo;\n"
                        + "import org.mybatis.spring.mapper.MapperScannerConfigurer;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@Configuration\n"
                        + "public class DynamicBeanConfig {\n"
                        + "    @Bean\n"
                        + "    public static MapperScannerConfigurer dynScanner(boolean flag) {\n"
                        + "        MapperScannerConfigurer c = new MapperScannerConfigurer();\n"
                        + "        c.setBasePackage(\"demo.plain\");\n"
                        + "        if (flag) { c.setBasePackage(\"demo.other\"); }\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "}\n");
        assertFalse("Conditional overwrite on MapperScannerConfigurer must not claim PlainUnregMapper registered",
                SpringMapperModel.isSpringManagedMapper(plainUnregMapper));
        myFixture.configureFromExistingVirtualFile(svc.getVirtualFile());
        assertTrue("Dynamic/conditional MapperScannerConfigurer @Bean must fail closed in inspection",
                myFixture.doHighlighting().stream().noneMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("PlainUnregMapper")));
    }

    public void testDynamicFilterConditionalReturnAndEscapingBeanFailClosed() {
        myFixture.enableInspections(SpringMapperInjectionInspection.class);

        PsiClass mA = myFixture.addClass("package demo.esc; public interface EscMapperA { void f(); }");
        PsiClass mB = myFixture.addClass("package demo.esc; public interface EscMapperB { void f(); }");
        PsiClass mC = myFixture.addClass("package demo.esc2; public interface EscMapperC { void f(); }");
        myFixture.addFileToProject("EscMapperA.xml", "<mapper namespace='demo.esc.EscMapperA'><select id='f'>SELECT 1</select></mapper>");
        myFixture.addFileToProject("EscMapperB.xml", "<mapper namespace='demo.esc.EscMapperB'><select id='f'>SELECT 1</select></mapper>");
        myFixture.addFileToProject("EscMapperC.xml", "<mapper namespace='demo.esc2.EscMapperC'><select id='f'>SELECT 1</select></mapper>");

        myFixture.addFileToProject("demo/EscapingBeansConfig.java",
                "package demo;\n"
                        + "import demo.esc.*;\n"
                        + "import org.mybatis.spring.mapper.MapperFactoryBean;\n"
                        + "import org.mybatis.spring.mapper.MapperScannerConfigurer;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@Configuration\n"
                        + "public class EscapingBeansConfig {\n"
                        + "    private void mutateScanner(MapperScannerConfigurer c) {}\n"
                        + "    private void mutateFb(MapperFactoryBean<?> fb) {}\n"
                        + "    @Bean\n"
                        + "    public static MapperScannerConfigurer dynFilterScanner(Class<? extends java.lang.annotation.Annotation> dynAnn) {\n"
                        + "        MapperScannerConfigurer c = new MapperScannerConfigurer();\n"
                        + "        c.setBasePackage(\"demo.esc2\");\n"
                        + "        c.setAnnotationClass(dynAnn);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MapperScannerConfigurer escapingScanner() {\n"
                        + "        MapperScannerConfigurer c = new MapperScannerConfigurer();\n"
                        + "        c.setBasePackage(\"demo.esc\");\n"
                        + "        mutateScanner(c);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MapperFactoryBean<?> conditionalReturnFb(boolean flag) {\n"
                        + "        if (flag) { return new MapperFactoryBean<>(EscMapperA.class); }\n"
                        + "        return new MapperFactoryBean<>(EscMapperB.class);\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MapperFactoryBean<EscMapperA> escapingFb() {\n"
                        + "        MapperFactoryBean<EscMapperA> fb = new MapperFactoryBean<>(EscMapperA.class);\n"
                        + "        mutateFb(fb);\n"
                        + "        return fb;\n"
                        + "    }\n"
                        + "}\n");

        assertFalse("Conditional/escaping MapperFactoryBean must not claim EscMapperA managed",
                SpringMapperModel.isSpringManagedMapper(mA));
        assertFalse("Conditional return MapperFactoryBean must not claim EscMapperB managed",
                SpringMapperModel.isSpringManagedMapper(mB));
        assertFalse("Dynamic annotationClass filter on MapperScannerConfigurer must fail closed",
                SpringMapperModel.isSpringManagedMapper(mC));
        assertTrue("Dynamic/escaping registrations must activate fail-closed inspection guard",
                SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(mA));
        assertTrue(SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(mC));
    }

    public void testStaticConstantTrackingForProgrammaticScannerAndFactoryBean() {
        myFixture.enableInspections(SpringMapperInjectionInspection.class);
        PsiClass one = myFixture.addClass("package demo.cst.one; public interface ConstScanMapper { void f(); }");
        myFixture.addFileToProject("ConstScanMapper.xml",
                "<mapper namespace='demo.cst.one.ConstScanMapper'><select id='f'>SELECT 1</select></mapper>");
        PsiClass fbOne = myFixture.addClass("package demo.cst.one; public interface ConstFbMapper { void f(); }");
        myFixture.addFileToProject("ConstFbMapper.xml",
                "<mapper namespace='demo.cst.one.ConstFbMapper'><select id='f'>SELECT 1</select></mapper>");
        PsiClass two = myFixture.addClass("package demo.cst.two; public interface ConstScanMapperTwo { void f(); }");
        myFixture.addFileToProject("ConstScanMapperTwo.xml",
                "<mapper namespace='demo.cst.two.ConstScanMapperTwo'><select id='f'>SELECT 1</select></mapper>");
        PsiClass fbTwo = myFixture.addClass("package demo.cst.two; public interface ConstFbMapperTwo { void f(); }");
        myFixture.addFileToProject("ConstFbMapperTwo.xml",
                "<mapper namespace='demo.cst.two.ConstFbMapperTwo'><select id='f'>SELECT 1</select></mapper>");

        PsiFile constFile = myFixture.addFileToProject("demo/cst/ScanConsts.java",
                "package demo.cst;\n"
                        + "public final class ScanConsts {\n"
                        + "    public static final String SCAN_PKG = \"demo.cst.one\";\n"
                        + "    public static final Class<?> FB_CLASS = demo.cst.one.ConstFbMapper.class;\n"
                        + "}\n");
        myFixture.addFileToProject("demo/cst/ConstBeanConfig.java",
                "package demo.cst;\n"
                        + "import org.mybatis.spring.mapper.MapperFactoryBean;\n"
                        + "import org.mybatis.spring.mapper.MapperScannerConfigurer;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "@org.springframework.context.annotation.Configuration\n"
                        + "public class ConstBeanConfig {\n"
                        + "    @Bean\n"
                        + "    public MapperScannerConfigurer constScanner() {\n"
                        + "        MapperScannerConfigurer c = new MapperScannerConfigurer();\n"
                        + "        c.setBasePackage(ScanConsts.SCAN_PKG);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MapperFactoryBean<?> constFb() {\n"
                        + "        return new MapperFactoryBean<>(ScanConsts.FB_CLASS);\n"
                        + "    }\n"
                        + "}\n");

        assertTrue(SpringMapperModel.isSpringManagedMapper(one));
        assertTrue(SpringMapperModel.isSpringManagedMapper(fbOne));

        Document constDoc = editUncommitted(constFile,
                "package demo.cst;\n"
                        + "public final class ScanConsts {\n"
                        + "    public static final String SCAN_PKG = \"demo.cst.two\";\n"
                        + "    public static final Class<?> FB_CLASS = demo.cst.two.ConstFbMapperTwo.class;\n"
                        + "}\n");
        assertFalse("Uncommitted constants must not serve stale scanner package",
                SpringMapperModel.isSpringManagedMapper(one));
        assertFalse("Uncommitted constants must not serve stale MapperFactoryBean class",
                SpringMapperModel.isSpringManagedMapper(fbOne));
        assertFalse(SpringMapperModel.isSpringManagedMapper(two));
        assertFalse(SpringMapperModel.isSpringManagedMapper(fbTwo));
        assertTrue(SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(one));
        assertTrue(SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(fbOne));

        commitDoc(constDoc);
        assertFalse(SpringMapperModel.isSpringManagedMapper(one));
        assertFalse(SpringMapperModel.isSpringManagedMapper(fbOne));
        assertTrue(SpringMapperModel.isSpringManagedMapper(two));
        assertTrue(SpringMapperModel.isSpringManagedMapper(fbTwo));
    }

    public void testAliasedConfigReceiverAndConditionalRegistryPackageFailClosed() {
        myFixture.enableInspections(SpringMapperInjectionInspection.class);
        PsiClass scanA = myFixture.addClass("package demo.alias.a; public interface AliasScanA { void f(); }");
        myFixture.addFileToProject("AliasScanA.xml",
                "<mapper namespace='demo.alias.a.AliasScanA'><select id='f'>SELECT 1</select></mapper>");
        PsiClass scanB = myFixture.addClass("package demo.alias.b; public interface AliasScanB { void f(); }");
        myFixture.addFileToProject("AliasScanB.xml",
                "<mapper namespace='demo.alias.b.AliasScanB'><select id='f'>SELECT 1</select></mapper>");
        PsiClass fbA = myFixture.addClass("package demo.alias.fb; public interface AliasFbA { void f(); }");
        myFixture.addFileToProject("AliasFbA.xml",
                "<mapper namespace='demo.alias.fb.AliasFbA'><select id='f'>SELECT 1</select></mapper>");
        PsiClass fbB = myFixture.addClass("package demo.alias.fb; public interface AliasFbB { void f(); }");
        myFixture.addFileToProject("AliasFbB.xml",
                "<mapper namespace='demo.alias.fb.AliasFbB'><select id='f'>SELECT 1</select></mapper>");
        myFixture.addClass("package demo.alias.one; public class OneEntity {}");
        myFixture.addClass("package demo.alias.two; public class TwoEntity {}");
        myFixture.addClass("package demo.pkgshare; public class SharedA {}");
        myFixture.addClass("package demo.pkgshare; public class SharedB {}");

        myFixture.addFileToProject("demo/AliasConfig.java",
                "package demo;\n"
                        + "import demo.alias.fb.*;\n"
                        + "import org.apache.ibatis.session.Configuration;\n"
                        + "import org.apache.ibatis.session.SqlSessionFactory;\n"
                        + "import org.mybatis.spring.SqlSessionFactoryBean;\n"
                        + "import org.mybatis.spring.mapper.MapperFactoryBean;\n"
                        + "import org.mybatis.spring.mapper.MapperScannerConfigurer;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "@org.springframework.context.annotation.Configuration\n"
                        + "public class AliasConfig {\n"
                        + "    @Bean\n"
                        + "    public MapperScannerConfigurer aliasScanner() {\n"
                        + "        MapperScannerConfigurer c = new MapperScannerConfigurer();\n"
                        + "        c.setBasePackage(\"demo.alias.a\");\n"
                        + "        MapperScannerConfigurer other = c;\n"
                        + "        other.setBasePackage(\"demo.alias.b\");\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MapperFactoryBean<?> aliasFb() {\n"
                        + "        MapperFactoryBean<AliasFbA> fb = new MapperFactoryBean<>();\n"
                        + "        fb.setMapperInterface(AliasFbA.class);\n"
                        + "        MapperFactoryBean<AliasFbA> other = fb;\n"
                        + "        other.setMapperInterface(AliasFbB.class);\n"
                        + "        return fb;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactory aliasSsf() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        f.setTypeAliasesPackage(\"demo.alias.one\");\n"
                        + "        SqlSessionFactoryBean other = f;\n"
                        + "        other.setTypeAliasesPackage(\"demo.alias.two\");\n"
                        + "        return f.getObject();\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public Configuration condRegistry(boolean flag) {\n"
                        + "        Configuration c = new Configuration();\n"
                        + "        org.apache.ibatis.type.TypeAliasRegistry reg = c.getTypeAliasRegistry();\n"
                        + "        if (flag) { reg.registerAliases(\"demo.pkgshare\"); }\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "}\n");
        // Static Boot package scan of demo.pkgshare must fail closed against the conditional
        // TypeAliasRegistry.registerAliases(package) call in the same method.
        myFixture.addFileToProject("application.yml",
                "mybatis:\n"
                        + "  type-aliases-package: demo.pkgshare\n");

        assertFalse("Aliased MapperScannerConfigurer must fail closed",
                SpringMapperModel.isSpringManagedMapper(scanA));
        assertFalse("Aliased MapperScannerConfigurer must not claim alias target either",
                SpringMapperModel.isSpringManagedMapper(scanB));
        assertTrue(SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(scanA));
        assertFalse("Aliased MapperFactoryBean must fail closed",
                SpringMapperModel.isSpringManagedMapper(fbA));
        assertFalse(SpringMapperModel.isSpringManagedMapper(fbB));
        assertTrue(SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(fbA));

        PsiFile aliasXml = myFixture.addFileToProject("AliasSsfMapper.xml",
                "<mapper namespace='demo.AliasSsfMapper'>\n"
                        + "  <select id='a1' resultType='oneEntity'/>\n"
                        + "  <select id='a2' resultType='twoEntity'/>\n"
                        + "  <select id='a3' resultType='sharedA'/>\n"
                        + "  <select id='a4' resultType='sharedB'/>\n"
                        + "</mapper>\n");
        assertNull("Aliased SqlSessionFactoryBean setters must fail closed",
                resolve(aliasXml, "resultType='oneEntity'", 12));
        assertNull("Aliased SqlSessionFactoryBean setters must not leak alias target",
                resolve(aliasXml, "resultType='twoEntity'", 12));
        assertNull("Conditional registerAliases package must fail closed against static Boot scan",
                resolve(aliasXml, "resultType='sharedA'", 12));
        assertNull("Conditional package conflict must reject every class in the shared package",
                resolve(aliasXml, "resultType='sharedB'", 12));
    }

    public void testLiveCommittedAndUncommittedEditInvalidationForRegistryAndMapperBeans() {
        myFixture.enableInspections(SpringMapperInjectionInspection.class);

        PsiClass alpha = myFixture.addClass("package demo.live; public class Alpha {}");
        PsiClass beta = myFixture.addClass("package demo.live; public class Beta {}");
        PsiClass m1 = myFixture.addClass("package demo.m1; public interface FirstMapper { void f(); }");
        PsiClass m2 = myFixture.addClass("package demo.m2; public interface SecondMapper { void f(); }");
        PsiClass m3 = myFixture.addClass("package demo.m3; public interface ScanLiveMapper { void f(); }");
        myFixture.addFileToProject("FirstMapper.xml", "<mapper namespace='demo.m1.FirstMapper'><select id='f'>SELECT 1</select></mapper>");
        myFixture.addFileToProject("SecondMapper.xml", "<mapper namespace='demo.m2.SecondMapper'><select id='f'>SELECT 1</select></mapper>");
        myFixture.addFileToProject("ScanLiveMapper.xml", "<mapper namespace='demo.m3.ScanLiveMapper'><select id='f'>SELECT 1</select></mapper>");

        PsiFile constFile = myFixture.addFileToProject("demo/LiveRegConst.java",
                "package demo; public final class LiveRegConst { public static final String ALIAS = \"liveAlias\"; }\n");
        PsiFile liveCfg = myFixture.addFileToProject("demo/LiveAllConfig.java",
                "package demo;\n"
                        + "import demo.live.*;\n"
                        + "import demo.m1.FirstMapper;\n"
                        + "import demo.m2.SecondMapper;\n"
                        + "import org.apache.ibatis.session.Configuration;\n"
                        + "import org.mybatis.spring.mapper.MapperFactoryBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "@org.springframework.context.annotation.Configuration\n"
                        + "public class LiveAllConfig {\n"
                        + "    @Bean\n"
                        + "    public Configuration cfg() {\n"
                        + "        Configuration c = new Configuration();\n"
                        + "        c.getTypeAliasRegistry().registerAlias(LiveRegConst.ALIAS, Alpha.class);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MapperFactoryBean<FirstMapper> m1Bean() {\n"
                        + "        return new MapperFactoryBean<>(FirstMapper.class);\n"
                        + "    }\n"
                        + "}\n");
        PsiFile liveScan = myFixture.addFileToProject("demo/LiveScanConfig.java",
                "package demo;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "@MapperScan(\"demo.m3\")\n"
                        + "public class LiveScanConfig {}\n");

        PsiFile xml = myFixture.addFileToProject("LiveCheck.xml",
                "<mapper namespace='demo.m1.FirstMapper'>"
                        + "<select id='f' resultType='liveAlias'/>"
                        + "<select id='g' resultType='renamedAlias'/>"
                        + "</mapper>");
        PsiFile svc = myFixture.addFileToProject("demo/LiveSvc.java",
                "package demo;\n"
                        + "import demo.m1.FirstMapper;\n"
                        + "import org.springframework.beans.factory.annotation.Autowired;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "@Service public class LiveSvc { @Autowired private FirstMapper m1; }\n");

        // Initial committed state
        assertEquals(alpha, resolve(xml, "resultType='liveAlias'", 12));
        assertTrue(SpringMapperModel.isSpringManagedMapper(m1));
        assertFalse(SpringMapperModel.isSpringManagedMapper(m2));
        assertTrue(SpringMapperModel.isSpringManagedMapper(m3));

        // 1. Uncommitted edit to referenced constant class -> fails closed immediately (no stale alias)
        Document constDoc = editUncommitted(constFile,
                "package demo; public final class LiveRegConst { public static final String ALIAS = \"renamedAlias\"; }\n");
        assertNull("Uncommitted edit to constant class must fail closed on TypeAliasRegistry alias",
                resolve(xml, "resultType='liveAlias'", 12));
        commitDoc(constDoc);
        assertNull(resolve(xml, "resultType='liveAlias'", 12));
        assertEquals(alpha, resolve(xml, "resultType='renamedAlias'", 12));

        // 2. Uncommitted edit to LiveAllConfig -> fails closed immediately
        //    (no stale alias, no stale MapperFactoryBean registration, inspection guard active)
        Document cfgDoc = editUncommitted(liveCfg,
                "package demo;\n"
                        + "import demo.live.*;\n"
                        + "import demo.m1.FirstMapper;\n"
                        + "import demo.m2.SecondMapper;\n"
                        + "import org.apache.ibatis.session.Configuration;\n"
                        + "import org.mybatis.spring.mapper.MapperFactoryBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "@org.springframework.context.annotation.Configuration\n"
                        + "public class LiveAllConfig {\n"
                        + "    @Bean\n"
                        + "    public Configuration cfg() {\n"
                        + "        Configuration c = new Configuration();\n"
                        + "        c.getTypeAliasRegistry().registerAlias(\"liveAlias\", Beta.class);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MapperFactoryBean<SecondMapper> m2Bean() {\n"
                        + "        return new MapperFactoryBean<>(SecondMapper.class);\n"
                        + "    }\n"
                        + "}\n");

        assertNull("Uncommitted edit must fail closed on TypeAliasRegistry alias",
                resolve(xml, "resultType='renamedAlias'", 12));
        assertFalse("Uncommitted edit must not serve stale MapperFactoryBean registration",
                SpringMapperModel.isSpringManagedMapper(m1));
        assertTrue("Uncommitted config edit must activate fail-closed inspection guard",
                SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(m1));
        assertTrue(PsiDocumentManager.getInstance(getProject()).isUncommited(cfgDoc));

        // 3. Commit (still unsaved on disk) -> Beta and SecondMapper active, FirstMapper now genuinely warns!
        commitDoc(cfgDoc);
        assertEquals(beta, resolve(xml, "resultType='liveAlias'", 12));
        assertFalse(SpringMapperModel.isSpringManagedMapper(m1));
        assertFalse(SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(m1));
        assertTrue(SpringMapperModel.isSpringManagedMapper(m2));
        myFixture.configureFromExistingVirtualFile(svc.getVirtualFile());
        assertTrue("After commit removing FirstMapper @Bean, inspection must warn",
                myFixture.doHighlighting().stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("FirstMapper")));

        // 4. Uncommitted edit to @MapperScan file -> fails closed immediately, then updates on commit
        Document scanDoc = editUncommitted(liveScan,
                "package demo;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "@MapperScan(\"demo.other\")\n"
                        + "public class LiveScanConfig {}\n");
        assertFalse("Uncommitted @MapperScan edit must not serve stale registration",
                SpringMapperModel.isSpringManagedMapper(m3));
        assertTrue("Uncommitted @MapperScan edit must activate fail-closed inspection guard",
                SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(m3));
        commitDoc(scanDoc);
        assertFalse(SpringMapperModel.isSpringManagedMapper(m3));
        assertFalse(SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(m3));
    }
}
