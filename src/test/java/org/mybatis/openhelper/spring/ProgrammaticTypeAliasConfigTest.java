package org.mybatis.openhelper.spring;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.psi.*;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.*;

/**
 * IDEA 2021.1 fixture regression tests for static-safe programmatic
 * {@code SqlSessionFactoryBean} / {@code MybatisSqlSessionFactoryBean} configuration recognition,
 * constant resolution, runtime-profile non-guessing, cross-config conflict handling,
 * and live unsaved/uncommitted edit invalidation.
 */
public class ProgrammaticTypeAliasConfigTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Class<T> {}");
        myFixture.addClass("package org.apache.ibatis.type; public @interface Alias { String value(); }");
        myFixture.addClass("package org.apache.ibatis.session; public interface SqlSessionFactory {}");
        myFixture.addClass("package org.springframework.context.annotation; public @interface Configuration {}");
        myFixture.addClass("package org.springframework.context.annotation; public @interface Bean {}");
        myFixture.addClass("package org.springframework.context.annotation; public @interface Profile { String[] value(); }");
        myFixture.addClass("package org.springframework.beans.factory.annotation; public @interface Value { String value(); }");
        myFixture.addClass("package org.springframework.core.io; public interface Resource {}");
        myFixture.addClass("package org.springframework.core.io.support; "
                + "import org.springframework.core.io.Resource; "
                + "public class PathMatchingResourcePatternResolver { "
                + "  public Resource[] getResources(String locationPattern) { return new Resource[0]; } "
                + "  public Resource getResource(String location) { return null; } "
                + "}");
        myFixture.addClass("package org.mybatis.spring; "
                + "import org.apache.ibatis.session.SqlSessionFactory; "
                + "import org.springframework.core.io.Resource; "
                + "public class SqlSessionFactoryBean { "
                + "  public void setTypeAliasesPackage(String pkg) {} "
                + "  public void setTypeAliasesSuperType(Class<?> superType) {} "
                + "  public void setTypeAliases(Class<?>... typeAliases) {} "
                + "  public void setMapperLocations(Resource... locations) {} "
                + "  public SqlSessionFactory getObject() { return null; } "
                + "}");
        myFixture.addClass("package com.baomidou.mybatisplus.extension.spring; "
                + "import org.apache.ibatis.session.SqlSessionFactory; "
                + "import org.springframework.core.io.Resource; "
                + "public class MybatisSqlSessionFactoryBean { "
                + "  public void setTypeAliasesPackage(String pkg) {} "
                + "  public void setTypeAliasesSuperType(Class<?> superType) {} "
                + "  public void setTypeAliases(Class<?>... typeAliases) {} "
                + "  public void setMapperLocations(Resource... locations) {} "
                + "  public SqlSessionFactory getObject() { return null; } "
                + "}");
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

    private void commitEdit(PsiFile file, String newText) {
        PsiDocumentManager pdm = PsiDocumentManager.getInstance(getProject());
        Document doc = pdm.getDocument(file);
        assertNotNull(doc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            doc.setText(newText);
            pdm.commitDocument(doc);
        });
    }

    private Document editUncommitted(PsiFile file, String newText) {
        PsiDocumentManager pdm = PsiDocumentManager.getInstance(getProject());
        Document doc = pdm.getDocument(file);
        assertNotNull(doc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> doc.setText(newText));
        assertTrue("Expected document to remain uncommitted", pdm.isUncommited(doc));
        return doc;
    }

    public void testProgrammaticSqlSessionFactoryBeanAndMybatisPlusConfigWithConstants() {
        myFixture.addClass("package demo.domain; public class BaseEntity { public Long id; }");
        PsiClass userEntity = myFixture.addClass(
                "package demo.domain; public class UserEntity extends BaseEntity { public String name; }");
        myFixture.addClass("package demo.domain; public class NonEntityHelper {}");
        PsiClass orderVo = myFixture.addClass("package demo.order.vo; public class OrderVo extends demo.domain.BaseEntity {}");
        PsiClass explicitDto = myFixture.addClass("package demo.extra; public class ExtraDto {}");
        PsiClass aliasedDto = myFixture.addClass(
                "package demo.extra; import org.apache.ibatis.type.Alias; @Alias(\"vipDto\") public class AnnotatedDto {}");
        myFixture.addClass("package demo.mp; public class MpBase {}");
        PsiClass mpOrder = myFixture.addClass("package demo.mp; public class MpOrder extends MpBase {}");
        myFixture.addClass("package demo.mp; public class MpIgnored {}");
        PsiClass literalEntity = myFixture.addClass("package demo.lit; public class LitEntity {}");
        PsiClass mapperClass = myFixture.addClass("package demo; public interface DemoMapper { void find(); }");

        myFixture.addClass("package demo.constpkg;\n"
                + "public final class AliasConstants {\n"
                + "    public static final String ROOT = \"demo\";\n"
                + "    public static final String WILDCARD_VO = ROOT + \".*.vo\";\n"
                + "    public static final Class<?> SUPER = demo.domain.BaseEntity.class;\n"
                + "    public static final Class<?>[] EXTRA_ALIASES = {demo.extra.ExtraDto.class, demo.extra.AnnotatedDto.class};\n"
                + "}\n");

        PsiFile configJava = myFixture.addFileToProject("demo/MyBatisJavaConfig.java",
                "package demo;\n"
                        + "import demo.constpkg.AliasConstants;\n"
                        + "import demo.mp.MpBase;\n"
                        + "import org.apache.ibatis.session.SqlSessionFactory;\n"
                        + "import org.mybatis.spring.SqlSessionFactoryBean;\n"
                        + "import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "import org.springframework.core.io.support.PathMatchingResourcePatternResolver;\n"
                        + "@Configuration\n"
                        + "public class MyBatisJavaConfig {\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactory primaryFactory() throws Exception {\n"
                        + "        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();\n"
                        + "        String localPkg = AliasConstants.ROOT + \".domain, \" + AliasConstants.WILDCARD_VO;\n"
                        + "        factory.setTypeAliasesPackage(localPkg);\n"
                        + "        factory.setTypeAliasesSuperType(AliasConstants.SUPER);\n"
                        + "        factory.setTypeAliases(AliasConstants.EXTRA_ALIASES);\n"
                        + "        factory.setMapperLocations(\n"
                        + "                new PathMatchingResourcePatternResolver().getResources(\"classpath*:custom-xml/**/*.xml\"));\n"
                        + "        return factory.getObject();\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactory mpFactory() throws Exception {\n"
                        + "        MybatisSqlSessionFactoryBean mpBean = new MybatisSqlSessionFactoryBean();\n"
                        + "        mpBean.setTypeAliasesPackage(\"demo.mp\");\n"
                        + "        mpBean.setTypeAliasesSuperType(MpBase.class);\n"
                        + "        return mpBean.getObject();\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactoryBean literalFactory() {\n"
                        + "        SqlSessionFactoryBean lit = new SqlSessionFactoryBean();\n"
                        + "        lit.setTypeAliasesPackage(\"demo.lit\");\n"
                        + "        return lit;\n"
                        + "    }\n"
                        + "}\n");

        // Verify Java package literal reference on setTypeAliasesPackage("demo.lit")
        PsiElement litPkg = resolve(configJava, "\"demo.lit\"", 2);
        assertTrue("Expected PsiPackage reference in setTypeAliasesPackage literal", litPkg instanceof PsiPackage);
        assertEquals("demo.lit", ((PsiPackage) litPkg).getQualifiedName());

        // Verify mapperLocations feeds resolveConfiguredMapperSubDir
        assertEquals(Collections.singletonList("custom-xml"),
                SpringMapperModel.resolveConfiguredMapperSubDir(mapperClass));

        PsiFile xml = myFixture.addFileToProject("DemoMapper.xml",
                "<mapper namespace='demo.DemoMapper'>\n"
                        + "  <resultMap id='uMap' type='userEntity'>\n"
                        + "    <result property='name' column='name'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='s1' resultType='userEntity'>SELECT 1</select>\n"
                        + "  <select id='s2' resultType='nonEntityHelper'>SELECT 1</select>\n"
                        + "  <select id='s3' resultType='orderVo'>SELECT 1</select>\n"
                        + "  <select id='s4' resultType='extraDto'>SELECT 1</select>\n"
                        + "  <select id='s5' resultType='vipDto'>SELECT 1</select>\n"
                        + "  <select id='s6' resultType='mpOrder'>SELECT 1</select>\n"
                        + "  <select id='s7' resultType='mpIgnored'>SELECT 1</select>\n"
                        + "  <select id='s8' resultType='litEntity'>SELECT 1</select>\n"
                        + "</mapper>\n");

        assertEquals(userEntity, resolve(xml, "resultType='userEntity'", 12));
        assertNull("NonEntityHelper must be filtered by setTypeAliasesSuperType",
                resolve(xml, "resultType='nonEntityHelper'", 12));
        assertEquals(orderVo, resolve(xml, "resultType='orderVo'", 12));
        assertEquals(explicitDto, resolve(xml, "resultType='extraDto'", 12));
        assertEquals(aliasedDto, resolve(xml, "resultType='vipDto'", 12));
        assertEquals(mpOrder, resolve(xml, "resultType='mpOrder'", 12));
        assertNull("MpIgnored must be filtered by MybatisSqlSessionFactoryBean.setTypeAliasesSuperType",
                resolve(xml, "resultType='mpIgnored'", 12));
        assertEquals(literalEntity, resolve(xml, "resultType='litEntity'", 12));

        // Verify resultMap property resolution works via programmatic alias
        PsiElement propTarget = resolve(xml, "property='name'", 11);
        assertNotNull("ResultMap property must resolve through programmatic typeAlias", propTarget);
        assertTrue(propTarget instanceof PsiField);

        // Completion in resultType includes programmatic aliases and excludes supertype-filtered classes
        myFixture.configureByText("Comp.xml",
                "<mapper namespace='demo.DemoMapper'><select id='q' resultType='<caret>'/></mapper>");
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new LinkedHashSet<>();
        if (items != null) {
            for (LookupElement item : items) names.add(item.getLookupString());
        }
        assertTrue(names.contains("UserEntity"));
        assertTrue(names.contains("OrderVo"));
        assertTrue(names.contains("ExtraDto"));
        assertTrue(names.contains("vipDto"));
        assertTrue(names.contains("MpOrder"));
        assertTrue(names.contains("LitEntity"));
        assertFalse(names.contains("NonEntityHelper"));
        assertFalse(names.contains("MpIgnored"));
    }

    public void testNegativeDynamicConditionalProfileAndUnrelatedClassFailClosed() {
        myFixture.addClass("package demo.fake; public class FakeBean {}");
        myFixture.addClass("package demo.nonbean; public class NonBeanEntity {}");
        myFixture.addClass("package demo.testonly; public class TestOnlyEntity {}");
        myFixture.addClass("package demo.profilem; public class ProfileMethodEntity {}");
        myFixture.addClass("package demo.profilec; public class ProfileClassEntity {}");
        myFixture.addClass("package demo.devfile; public class DevFileEntity {}");
        myFixture.addClass("package demo.staging; public class StagingDocEntity {}");
        myFixture.addClass("package demo.qa; public class QaDocEntity {}");
        PsiClass baseDocEntity = myFixture.addClass("package demo.base; public class BaseDocEntity {}");
        myFixture.addClass("package demo.brancha; public class BranchAEntity {}");
        myFixture.addClass("package demo.branchb; public class BranchBEntity {}");
        myFixture.addClass("package demo.condover; public class CondOverEntity {}");
        myFixture.addClass("package demo.afterret; public class AfterRetEntity {}");
        myFixture.addClass("package demo.dynsuper; public class DynSuperEntity {}");
        myFixture.addClass("package demo.mutable; public class MutableFieldEntity {}");
        myFixture.addClass("package demo.reassigned; public class ReassignedLocalEntity {}");
        myFixture.addClass("package demo.valpkg; public class ValueFieldEntity {}");
        myFixture.addClass("package demo.oldseq; public class OldSeqEntity {}");
        PsiClass freshSeqEntity = myFixture.addClass("package demo.freshseq; public class FreshSeqEntity {}");
        myFixture.addClass("package demo; public interface DemoMapper { void find(); }");

        // Unrelated class with same method name
        myFixture.addClass("package demo.other; public class FakeFactory { public void setTypeAliasesPackage(String p) {} }");

        myFixture.addFileToProject("demo/NegativeConfig.java",
                "package demo;\n"
                        + "import demo.other.FakeFactory;\n"
                        + "import org.apache.ibatis.session.SqlSessionFactory;\n"
                        + "import org.junit.jupiter.api.Test;\n"
                        + "import org.mybatis.spring.SqlSessionFactoryBean;\n"
                        + "import org.springframework.beans.factory.annotation.Value;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "import org.springframework.context.annotation.Profile;\n"
                        + "@Configuration\n"
                        + "public class NegativeConfig {\n"
                        + "    private String mutablePkg = \"demo.mutable\";\n"
                        + "    @Value(\"${app.pkg}\") private final String valuePkg = \"demo.valpkg\";\n"
                        + "    @Bean\n"
                        + "    public Object unrelatedBean() {\n"
                        + "        FakeFactory fake = new FakeFactory();\n"
                        + "        fake.setTypeAliasesPackage(\"demo.fake\");\n"
                        + "        return fake;\n"
                        + "    }\n"
                        + "    public SqlSessionFactoryBean notABeanMethod() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        f.setTypeAliasesPackage(\"demo.nonbean\");\n"
                        + "        return f;\n"
                        + "    }\n"
                        + "    @Test @Bean\n"
                        + "    public void junitTestMethod() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        f.setTypeAliasesPackage(\"demo.testonly\");\n"
                        + "    }\n"
                        + "    @Bean @Profile(\"dev\")\n"
                        + "    public SqlSessionFactoryBean devOnlyBean() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        f.setTypeAliasesPackage(\"demo.profilem\");\n"
                        + "        return f;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactoryBean conditionalBeans(boolean flag, Class<?> dynSuper) {\n"
                        + "        SqlSessionFactoryBean f1 = new SqlSessionFactoryBean();\n"
                        + "        if (flag) { f1.setTypeAliasesPackage(\"demo.brancha\"); }\n"
                        + "        else { f1.setTypeAliasesPackage(\"demo.branchb\"); }\n"
                        + "        SqlSessionFactoryBean f2 = new SqlSessionFactoryBean();\n"
                        + "        f2.setTypeAliasesPackage(\"demo.condover\");\n"
                        + "        if (flag) { f2.setTypeAliasesPackage(\"demo.branchb\"); }\n"
                        + "        SqlSessionFactoryBean f3 = new SqlSessionFactoryBean();\n"
                        + "        f3.setTypeAliasesPackage(\"demo.dynsuper\");\n"
                        + "        f3.setTypeAliasesSuperType(dynSuper);\n"
                        + "        SqlSessionFactoryBean f4 = new SqlSessionFactoryBean();\n"
                        + "        f4.setTypeAliasesPackage(mutablePkg);\n"
                        + "        SqlSessionFactoryBean f5 = new SqlSessionFactoryBean();\n"
                        + "        String localRe = \"demo.reassigned\";\n"
                        + "        localRe = \"demo.brancha\";\n"
                        + "        f5.setTypeAliasesPackage(localRe);\n"
                        + "        SqlSessionFactoryBean f6 = new SqlSessionFactoryBean();\n"
                        + "        f6.setTypeAliasesPackage(valuePkg);\n"
                        + "        SqlSessionFactoryBean f7 = new SqlSessionFactoryBean();\n"
                        + "        f7.setTypeAliasesPackage(\"demo.oldseq\");\n"
                        + "        f7.setTypeAliasesPackage(\"demo.freshseq\");\n"
                        + "        if (flag) { return f1; }\n"
                        + "        SqlSessionFactoryBean f8 = new SqlSessionFactoryBean();\n"
                        + "        f8.setTypeAliasesPackage(\"demo.afterret\");\n"
                        + "        return f8;\n"
                        + "    }\n"
                        + "}\n");

        myFixture.addFileToProject("demo/ProdProfileConfig.java",
                "package demo;\n"
                        + "import org.mybatis.spring.SqlSessionFactoryBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "import org.springframework.context.annotation.Profile;\n"
                        + "@Configuration @Profile(\"prod\")\n"
                        + "public class ProdProfileConfig {\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactoryBean prodFactory() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        f.setTypeAliasesPackage(\"demo.profilec\");\n"
                        + "        return f;\n"
                        + "    }\n"
                        + "}\n");

        // Profile-specific files and multi-document profile sections must NOT be guessed active
        myFixture.addFileToProject("application-dev.yml",
                "mybatis:\n  type-aliases-package: demo.devfile\n");
        myFixture.addFileToProject("application.yml",
                "mybatis:\n"
                        + "  type-aliases-package: demo.base\n"
                        + "---\n"
                        + "spring:\n"
                        + "  config:\n"
                        + "    activate:\n"
                        + "      on-profile: staging\n"
                        + "mybatis:\n"
                        + "  type-aliases-package: demo.staging\n"
                        + "---\n"
                        + "spring:\n"
                        + "  profiles: qa\n"
                        + "mybatis:\n"
                        + "  type-aliases-package: demo.qa\n");

        PsiFile xml = myFixture.addFileToProject("NegMapper.xml",
                "<mapper namespace='demo.DemoMapper'>\n"
                        + "  <select id='a1' resultType='fakeBean'/>\n"
                        + "  <select id='a2' resultType='nonBeanEntity'/>\n"
                        + "  <select id='a3' resultType='testOnlyEntity'/>\n"
                        + "  <select id='a4' resultType='profileMethodEntity'/>\n"
                        + "  <select id='a5' resultType='profileClassEntity'/>\n"
                        + "  <select id='a6' resultType='devFileEntity'/>\n"
                        + "  <select id='a7' resultType='stagingDocEntity'/>\n"
                        + "  <select id='a8' resultType='qaDocEntity'/>\n"
                        + "  <select id='a9' resultType='baseDocEntity'/>\n"
                        + "  <select id='b1' resultType='branchAEntity'/>\n"
                        + "  <select id='b2' resultType='branchBEntity'/>\n"
                        + "  <select id='b3' resultType='condOverEntity'/>\n"
                        + "  <select id='b4' resultType='afterRetEntity'/>\n"
                        + "  <select id='b5' resultType='dynSuperEntity'/>\n"
                        + "  <select id='b6' resultType='mutableFieldEntity'/>\n"
                        + "  <select id='b7' resultType='reassignedLocalEntity'/>\n"
                        + "  <select id='b8' resultType='valueFieldEntity'/>\n"
                        + "  <select id='b9' resultType='oldSeqEntity'/>\n"
                        + "  <select id='c1' resultType='freshSeqEntity'/>\n"
                        + "</mapper>\n");

        assertNull("Unrelated class must be ignored", resolve(xml, "resultType='fakeBean'", 12));
        assertNull("Non-@Bean method must be ignored", resolve(xml, "resultType='nonBeanEntity'", 12));
        assertNull("JUnit @Test method must be ignored", resolve(xml, "resultType='testOnlyEntity'", 12));
        assertNull("@Profile method must not be guessed active", resolve(xml, "resultType='profileMethodEntity'", 12));
        assertNull("@Profile class must not be guessed active", resolve(xml, "resultType='profileClassEntity'", 12));
        assertNull("application-dev.yml must not be guessed active", resolve(xml, "resultType='devFileEntity'", 12));
        assertNull("YAML on-profile doc must not be guessed active", resolve(xml, "resultType='stagingDocEntity'", 12));
        assertNull("YAML spring.profiles doc must not be guessed active", resolve(xml, "resultType='qaDocEntity'", 12));
        assertEquals("Unconditional base YAML doc must resolve", baseDocEntity, resolve(xml, "resultType='baseDocEntity'", 12));
        assertNull("if/else branch A must fail closed", resolve(xml, "resultType='branchAEntity'", 12));
        assertNull("if/else branch B must fail closed", resolve(xml, "resultType='branchBEntity'", 12));
        assertNull("Conditional overwrite must fail closed", resolve(xml, "resultType='condOverEntity'", 12));
        assertNull("Call after conditional return must fail closed", resolve(xml, "resultType='afterRetEntity'", 12));
        assertNull("Dynamic superType must fail closed", resolve(xml, "resultType='dynSuperEntity'", 12));
        assertNull("Mutable non-final field must fail closed", resolve(xml, "resultType='mutableFieldEntity'", 12));
        assertNull("Reassigned local variable must fail closed", resolve(xml, "resultType='reassignedLocalEntity'", 12));
        assertNull("@Value field must fail closed", resolve(xml, "resultType='valueFieldEntity'", 12));
        assertNull("Overwritten earlier unconditional setter must not leak", resolve(xml, "resultType='oldSeqEntity'", 12));
        assertEquals("Last unconditional setter must win", freshSeqEntity, resolve(xml, "resultType='freshSeqEntity'", 12));
    }

    public void testConfigurationConflictsAndAmbiguityFailClosed() {
        // 1. Same alias name mapped to different classes across programmatic bean & application.yml
        PsiClass progAccount = myFixture.addClass("package demo.prog; public class Account { public Long id; }");
        PsiClass ymlAccount = myFixture.addClass("package demo.yml; public class Account { public Long id; }");

        // 2. Same package scanned with conflicting superType filters across configs
        myFixture.addClass("package demo.shared; public interface BaseA {}");
        myFixture.addClass("package demo.shared; public interface BaseB {}");
        myFixture.addClass("package demo.shared; public class OnlyA implements BaseA {}");
        myFixture.addClass("package demo.shared; public class PlainInShared {}");
        PsiClass bothEntity = myFixture.addClass("package demo.shared; public class BothEntity implements BaseA, BaseB {}");
        PsiClass mapperClass = myFixture.addClass("package demo; public interface ConflictMapper { void find(); }");

        myFixture.addFileToProject("application.yml",
                "mybatis:\n"
                        + "  type-aliases-package: demo.shared\n"
                        + "  type-aliases-super-type: demo.shared.BaseA\n"
                        + "  mapper-locations: classpath*:mapper-yml/**/*.xml\n");

        myFixture.addFileToProject("demo/ConflictConfig.java",
                "package demo;\n"
                        + "import demo.shared.BaseB;\n"
                        + "import org.mybatis.spring.SqlSessionFactoryBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "import org.springframework.core.io.support.PathMatchingResourcePatternResolver;\n"
                        + "@Configuration\n"
                        + "public class ConflictConfig {\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactoryBean progFactory() throws Exception {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        f.setTypeAliasesPackage(\"demo.prog\");\n"
                        + "        f.setMapperLocations(new PathMatchingResourcePatternResolver().getResources(\"classpath*:mapper-java/**/*.xml\"));\n"
                        + "        return f;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactoryBean sharedConflictFactory() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        f.setTypeAliasesPackage(\"demo.shared\");\n"
                        + "        f.setTypeAliasesSuperType(BaseB.class);\n"
                        + "        return f;\n"
                        + "    }\n"
                        + "}\n");

        // Conflicting mapper-locations must fail closed (null)
        assertNull("Conflicting mapper-locations must fail closed",
                SpringMapperModel.resolveConfiguredMapperSubDir(mapperClass));

        myFixture.addFileToProject("application.properties",
                "mybatis-plus.type-aliases-package=demo.yml\n");

        PsiFile xml = myFixture.addFileToProject("ConflictMapper.xml",
                "<mapper namespace='demo.ConflictMapper'>\n"
                        + "  <resultMap id='accMap' type='account'>\n"
                        + "    <result property='missingProp' column='x'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='s1' resultType='account'/>\n"
                        + "  <select id='s2' resultType='onlyA'/>\n"
                        + "  <select id='s3' resultType='plainInShared'/>\n"
                        + "  <select id='s4' resultType='bothEntity'/>\n"
                        + "</mapper>\n");

        // Ambiguous alias 'account': single resolve must be null, multiResolve must expose both classes
        assertNull("Ambiguous alias across Java config and Boot config must return null on resolve()",
                resolve(xml, "resultType='account'", 12));
        ResolveResult[] accountTargets = multiResolve(xml, "resultType='account'", 12);
        assertEquals(2, accountTargets.length);
        Set<PsiElement> resolvedSet = new LinkedHashSet<>();
        for (ResolveResult r : accountTargets) resolvedSet.add(r.getElement());
        assertTrue(resolvedSet.contains(progAccount));
        assertTrue(resolvedSet.contains(ymlAccount));

        // Conservative annotator stays silent on ambiguous alias resultMap
        myFixture.configureFromExistingVirtualFile(xml.getVirtualFile());
        List<HighlightInfo> highlights = myFixture.doHighlighting();
        assertTrue("ResultPropertyAnnotator must stay silent on ambiguous alias",
                highlights.stream().noneMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("missingProp")));

        // SuperType conflict on demo.shared: OnlyA & PlainInShared disagreed -> fail closed; BothEntity agreed -> resolves
        assertNull("Disagreed superType candidate OnlyA must fail closed", resolve(xml, "resultType='onlyA'", 12));
        assertNull("PlainInShared must not resolve", resolve(xml, "resultType='plainInShared'", 12));
        assertEquals("Agreed BothEntity must resolve", bothEntity, resolve(xml, "resultType='bothEntity'", 12));
    }

    public void testMapperScanConstantTrackingCastAndArrayMutationFailClosed() {
        myFixture.addClass("package java.lang.annotation; public interface Annotation {}");
        myFixture.addClass("package org.mybatis.spring.annotation; public @interface MapperScan {"
                + "  String[] value() default {};"
                + "  String[] basePackages() default {};"
                + "  Class<?>[] basePackageClasses() default {};"
                + "  Class<? extends java.lang.annotation.Annotation> annotationClass() default java.lang.annotation.Annotation.class;"
                + "  Class<?> markerInterface() default Class.class;"
                + "}");
        myFixture.addClass("package demo.ms.ann; public @interface MarkerAnn {}");
        myFixture.addClass("package demo.ms.marker; public class MarkerClass {}");
        PsiClass markerTarget = myFixture.addClass("package demo.ms.marker; import demo.ms.ann.MarkerAnn; "
                + "@MarkerAnn public interface MarkerTargetMapper { void run(); }");
        myFixture.addFileToProject("MarkerTargetMapper.xml",
                "<mapper namespace='demo.ms.marker.MarkerTargetMapper'><select id='run'>SELECT 1</select></mapper>");
        PsiClass markerPlain = myFixture.addClass("package demo.ms.marker; public interface PlainMarkerMapper { void run(); }");
        myFixture.addFileToProject("PlainMarkerMapper.xml",
                "<mapper namespace='demo.ms.marker.PlainMarkerMapper'><select id='run'>SELECT 1</select></mapper>");
        myFixture.addClass("package demo.ms.cast; public interface CastMapper { void run(); }");
        PsiClass scanTarget = myFixture.addClass("package demo.ms.sub; public interface ScanTargetMapper { void run(); }");
        myFixture.addFileToProject("ScanTargetMapper.xml",
                "<mapper namespace='demo.ms.sub.ScanTargetMapper'><select id='run'>SELECT 1</select></mapper>");
        PsiClass otherTarget = myFixture.addClass("package demo.ms.other; public interface OtherTargetMapper { void run(); }");
        myFixture.addFileToProject("OtherTargetMapper.xml",
                "<mapper namespace='demo.ms.other.OtherTargetMapper'><select id='run'>SELECT 1</select></mapper>");

        PsiFile constFile = myFixture.addFileToProject("demo/ms/ScanConstants.java",
                "package demo.ms;\n"
                        + "public final class ScanConstants {\n"
                        + "    public static final String ROOT = \"demo\";\n"
                        + "    public static final String PKG = ROOT + \".ms.sub\";\n"
                        + "}\n");
        myFixture.addFileToProject("demo/ms/ScanConstConfig.java",
                "package demo.ms;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "@MapperScan(ScanConstants.PKG)\n"
                        + "public class ScanConstConfig {}\n");
        myFixture.addFileToProject("demo/ms/MarkerPkgConfig.java",
                "package demo.ms;\n"
                        + "import demo.ms.ann.MarkerAnn;\n"
                        + "import demo.ms.marker.MarkerClass;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "@MapperScan(basePackageClasses = MarkerClass.class, annotationClass = MarkerAnn.class)\n"
                        + "public class MarkerPkgConfig {}\n");
        myFixture.addFileToProject("demo/ms/CastScanConfig.java",
                "package demo.ms;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "@MapperScan(ScanConstants.ROOT + \".ms.cast\")\n"
                        + "public class CastScanConfig {}\n");

        assertTrue(SpringMapperModel.isSpringManagedMapper(scanTarget));
        assertTrue("basePackageClasses/annotationClass class literals must register matching mapper",
                SpringMapperModel.isSpringManagedMapper(markerTarget));
        assertFalse("annotationClass filter must exclude unannotated mapper",
                SpringMapperModel.isSpringManagedMapper(markerPlain));
        assertTrue("Concatenated constant @MapperScan package must resolve",
                SpringMapperModel.isSpringManagedMapper(myFixture.findClass("demo.ms.cast.CastMapper")));

        // Uncommitted edit to the external constant file must fail closed immediately.
        Document constDoc = editUncommitted(constFile,
                "package demo.ms;\n"
                        + "public final class ScanConstants {\n"
                        + "    public static final String ROOT = \"demo\";\n"
                        + "    public static final String PKG = \"demo.ms.other\";\n"
                        + "}\n");
        assertFalse("Uncommitted constant edit must not serve stale @MapperScan package",
                SpringMapperModel.isSpringManagedMapper(scanTarget));
        assertFalse("Uncommitted constant edit must not claim the new package either",
                SpringMapperModel.isSpringManagedMapper(otherTarget));
        assertTrue("Uncommitted constant edit must activate fail-closed inspection guard",
                SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(scanTarget));

        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                PsiDocumentManager.getInstance(getProject()).commitDocument(constDoc));
        assertFalse(SpringMapperModel.isSpringManagedMapper(scanTarget));
        assertTrue("Committed constant edit must update @MapperScan package",
                SpringMapperModel.isSpringManagedMapper(otherTarget));

        // Array mutations and casts in programmatic SqlSessionFactoryBean configuration.
        myFixture.addClass("package demo.arr.cast; public class CastEntity {}");
        PsiClass localUnmutated = myFixture.addClass("package demo.arr.ok; public class LocalUnmutated {}");
        myFixture.addClass("package demo.arr.mut; public class MutatedA {}");
        myFixture.addClass("package demo.arr.mut; public class MutatedB {}");
        myFixture.addClass("package demo.arr.mut; public class MutatedC {}");
        myFixture.addClass("package demo.arr.mut; public class MutatedD {}");
        myFixture.addFileToProject("demo/arr/ArrConst.java",
                "package demo.arr;\n"
                        + "public final class ArrConst {\n"
                        + "    public static final String PKG = \"demo.arr.cast\";\n"
                        + "    public static final Class<?>[] MUTATED = {demo.arr.mut.MutatedC.class};\n"
                        + "    static { MUTATED[0] = demo.arr.mut.MutatedD.class; }\n"
                        + "}\n");
        myFixture.addFileToProject("demo/arr/ArrayConfig.java",
                "package demo.arr;\n"
                        + "import demo.arr.mut.*;\n"
                        + "import demo.arr.ok.LocalUnmutated;\n"
                        + "import org.apache.ibatis.session.SqlSessionFactory;\n"
                        + "import org.mybatis.spring.SqlSessionFactoryBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "@org.springframework.context.annotation.Configuration\n"
                        + "public class ArrayConfig {\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactory castFactory() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        String pkg = (String) ArrConst.PKG;\n"
                        + "        f.setTypeAliasesPackage(pkg);\n"
                        + "        return f.getObject();\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactory localMutatedFactory() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        Class<?>[] local = {MutatedA.class};\n"
                        + "        local[0] = MutatedB.class;\n"
                        + "        f.setTypeAliases(local);\n"
                        + "        return f.getObject();\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactory fieldMutatedFactory() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        f.setTypeAliases(ArrConst.MUTATED);\n"
                        + "        return f.getObject();\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactory okArrayFactory() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        Class<?>[] ok = {LocalUnmutated.class};\n"
                        + "        f.setTypeAliases(ok);\n"
                        + "        return f.getObject();\n"
                        + "    }\n"
                        + "}\n");
        PsiFile arrXml = myFixture.addFileToProject("ArrConfigMapper.xml",
                "<mapper namespace='demo.ArrConfigMapper'>\n"
                        + "  <select id='a1' resultType='castEntity'/>\n"
                        + "  <select id='a2' resultType='localUnmutated'/>\n"
                        + "  <select id='a3' resultType='mutatedA'/>\n"
                        + "  <select id='a4' resultType='mutatedB'/>\n"
                        + "  <select id='a5' resultType='mutatedC'/>\n"
                        + "  <select id='a6' resultType='mutatedD'/>\n"
                        + "</mapper>\n");
        assertEquals("Cast constant package must resolve",
                myFixture.findClass("demo.arr.cast.CastEntity"), resolve(arrXml, "resultType='castEntity'", 12));
        assertEquals(localUnmutated, resolve(arrXml, "resultType='localUnmutated'", 12));
        assertNull("Local array element reassignment must fail closed",
                resolve(arrXml, "resultType='mutatedA'", 12));
        assertNull("Local array element reassignment must not expose replacement",
                resolve(arrXml, "resultType='mutatedB'", 12));
        assertNull("Field array element mutation in static block must fail closed",
                resolve(arrXml, "resultType='mutatedC'", 12));
        assertNull("Field array element mutation in static block must not expose replacement",
                resolve(arrXml, "resultType='mutatedD'", 12));
    }

    public void testBootProfilesActiveAndUncertainSuperTypeConflictFailClosed() {
        myFixture.addClass("package demo.pabase; public class BaseProfileEntity {}");
        myFixture.addClass("package demo.paactive; public class ActiveProfileEntity {}");
        myFixture.addClass("package demo.pprofile; public class ProfilePropEntity {}");
        PsiClass xonly = myFixture.addClass("package demo.xonly; public class XOnlyEntity {}");
        myFixture.addClass("package demo.xc; public class Base {}");
        myFixture.addClass("package demo.xc; public class ConflictEntity extends Base {}");
        myFixture.addClass("package demo.xc; public class OtherEntity {}");
        myFixture.addClass("package demo.pdyn; public class ProgConflictEntity {}");
        myFixture.addClass("package demo.pdyn; public class ProgOther {}");
        myFixture.addClass("package demo; public interface ProfileConflictMapper { void find(); }");

        myFixture.addFileToProject("application.yml",
                "mybatis:\n"
                        + "  type-aliases-package: demo.pabase\n"
                        + "---\n"
                        + "spring:\n"
                        + "  profiles:\n"
                        + "    active: dev\n"
                        + "mybatis:\n"
                        + "  type-aliases-package: demo.paactive\n");
        myFixture.addFileToProject("application.properties",
                "spring.profiles.active=dev\n"
                        + "mybatis.type-aliases-package=demo.pprofile\n");
        myFixture.addFileToProject("bootstrap.yml",
                "mybatis:\n"
                        + "  type-aliases-package: demo.pdyn\n");
        myFixture.addFileToProject("dynSuperContext.xml",
                "<beans xmlns='http://www.springframework.org/schema/beans'>\n"
                        + "  <bean class='org.mybatis.spring.SqlSessionFactoryBean'>\n"
                        + "    <property name='typeAliasesPackage' value='demo.xc'/>\n"
                        + "    <property name='typeAliasesSuperType' value='${app.base}'/>\n"
                        + "  </bean>\n"
                        + "  <bean class='org.mybatis.spring.SqlSessionFactoryBean'>\n"
                        + "    <property name='typeAliasesPackage' value='demo.xc'/>\n"
                        + "    <property name='typeAliasesSuperType' value='demo.xc.Base'/>\n"
                        + "  </bean>\n"
                        + "  <bean class='org.mybatis.spring.SqlSessionFactoryBean'>\n"
                        + "    <property name='typeAliasesPackage' value='demo.xonly'/>\n"
                        + "  </bean>\n"
                        + "</beans>\n");
        myFixture.addFileToProject("demo/ProgDynSuperConfig.java",
                "package demo;\n"
                        + "import org.apache.ibatis.session.SqlSessionFactory;\n"
                        + "import org.mybatis.spring.SqlSessionFactoryBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "@org.springframework.context.annotation.Configuration\n"
                        + "public class ProgDynSuperConfig {\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactory dynFactory(Class<?> dynSuper) {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        f.setTypeAliasesPackage(\"demo.pdyn\");\n"
                        + "        f.setTypeAliasesSuperType(dynSuper);\n"
                        + "        return f.getObject();\n"
                        + "    }\n"
                        + "}\n");

        PsiFile xml = myFixture.addFileToProject("ProfileConflictMapper.xml",
                "<mapper namespace='demo.ProfileConflictMapper'>\n"
                        + "  <select id='s1' resultType='baseProfileEntity'/>\n"
                        + "  <select id='s2' resultType='activeProfileEntity'/>\n"
                        + "  <select id='s3' resultType='profilePropEntity'/>\n"
                        + "  <select id='s4' resultType='xOnlyEntity'/>\n"
                        + "  <select id='s5' resultType='conflictEntity'/>\n"
                        + "  <select id='s6' resultType='otherEntity'/>\n"
                        + "  <select id='s7' resultType='progConflictEntity'/>\n"
                        + "  <select id='s8' resultType='progOther'/>\n"
                        + "</mapper>\n");

        assertEquals(myFixture.findClass("demo.pabase.BaseProfileEntity"),
                resolve(xml, "resultType='baseProfileEntity'", 12));
        assertNull("YAML document with spring.profiles.active must fail closed",
                resolve(xml, "resultType='activeProfileEntity'", 12));
        assertNull("Properties section with spring.profiles.active must fail closed",
                resolve(xml, "resultType='profilePropEntity'", 12));
        assertEquals("Unrelated static package must still resolve", xonly,
                resolve(xml, "resultType='xOnlyEntity'", 12));
        assertNull("Dynamic superType in one XML config must conflict with static scan of same package",
                resolve(xml, "resultType='conflictEntity'", 12));
        assertNull("Conflict must reject every class in the shared package, not only subtype mismatches",
                resolve(xml, "resultType='otherEntity'", 12));
        assertNull("Dynamic programmatic superType must conflict with static Boot scan of same package",
                resolve(xml, "resultType='progConflictEntity'", 12));
        assertNull("Programmatic dynamic superType conflict must reject every class in the shared package",
                resolve(xml, "resultType='progOther'", 12));

        myFixture.configureByText("ConflictComp.xml",
                "<mapper namespace='demo.ProfileConflictMapper'><select id='q' resultType='<caret>'/></mapper>");
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new LinkedHashSet<>();
        if (items != null) {
            for (LookupElement item : items) names.add(item.getLookupString());
        }
        assertTrue(names.contains("BaseProfileEntity"));
        assertFalse(names.contains("ActiveProfileEntity"));
        assertFalse(names.contains("ProfilePropEntity"));
        assertFalse(names.contains("ConflictEntity"));
        assertFalse(names.contains("ProgConflictEntity"));
    }

    public void testUnsavedCommittedAndUncommittedEditsInvalidation() {
        PsiClass v1Class = myFixture.addClass("package demo.v1; public class Alpha {}");
        PsiClass v2Class = myFixture.addClass("package demo.v2; public class Beta {}");
        PsiClass v3Class = myFixture.addClass("package demo.v3; public class Gamma {}");
        myFixture.addClass("package demo; public interface LiveMapper { void find(); }");

        PsiFile constFile = myFixture.addFileToProject("demo/LiveConst.java",
                "package demo;\npublic final class LiveConst { public static final String PKG = \"demo.v1\"; }\n");
        PsiFile configFile = myFixture.addFileToProject("demo/LiveConfig.java",
                "package demo;\n"
                        + "import org.mybatis.spring.SqlSessionFactoryBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@Configuration\n"
                        + "public class LiveConfig {\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactoryBean factory() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        f.setTypeAliasesPackage(LiveConst.PKG);\n"
                        + "        return f;\n"
                        + "    }\n"
                        + "}\n");
        PsiFile xml = myFixture.addFileToProject("LiveMapper.xml",
                "<mapper namespace='demo.LiveMapper'>\n"
                        + "  <select id='s1' resultType='alpha'/>\n"
                        + "  <select id='s2' resultType='beta'/>\n"
                        + "  <select id='s3' resultType='gamma'/>\n"
                        + "</mapper>\n");

        // Initial: demo.v1 -> Alpha resolves
        assertEquals(v1Class, resolve(xml, "resultType='alpha'", 12));
        assertNull(resolve(xml, "resultType='beta'", 12));

        // 1. Uncommitted edit to LiveConst.java -> fail closed immediately (must not serve stale Alpha)
        Document constDoc = editUncommitted(constFile,
                "package demo;\npublic final class LiveConst { public static final String PKG = \"demo.v2\"; }\n");
        assertNull("Uncommitted edit to constant file must fail closed instead of serving stale alias",
                resolve(xml, "resultType='alpha'", 12));

        // 2. Commit LiveConst.java (still unsaved on disk) -> Beta resolves immediately, Alpha gone
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                PsiDocumentManager.getInstance(getProject()).commitDocument(constDoc));
        assertNull(resolve(xml, "resultType='alpha'", 12));
        assertEquals(v2Class, resolve(xml, "resultType='beta'", 12));

        // 3. Uncommitted edit to LiveConfig.java -> fail closed immediately
        Document cfgDoc = editUncommitted(configFile,
                "package demo;\n"
                        + "import org.mybatis.spring.SqlSessionFactoryBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@Configuration\n"
                        + "public class LiveConfig {\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactoryBean factory() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        f.setTypeAliasesPackage(\"demo.v3\");\n"
                        + "        return f;\n"
                        + "    }\n"
                        + "}\n");
        assertNull("Uncommitted edit to config class must fail closed",
                resolve(xml, "resultType='beta'", 12));

        // 4. Commit LiveConfig.java (unsaved) -> Gamma resolves immediately
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                PsiDocumentManager.getInstance(getProject()).commitDocument(cfgDoc));
        assertNull(resolve(xml, "resultType='beta'", 12));
        assertEquals(v3Class, resolve(xml, "resultType='gamma'", 12));

        // 5. Committed-unsaved edit switching back to demo.v1 -> Alpha resolves again
        commitEdit(configFile,
                "package demo;\n"
                        + "import org.mybatis.spring.SqlSessionFactoryBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@Configuration\n"
                        + "public class LiveConfig {\n"
                        + "    @Bean\n"
                        + "    public SqlSessionFactoryBean factory() {\n"
                        + "        SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "        f.setTypeAliasesPackage(\"demo.v1\");\n"
                        + "        return f;\n"
                        + "    }\n"
                        + "}\n");
        assertEquals(v1Class, resolve(xml, "resultType='alpha'", 12));
        assertNull(resolve(xml, "resultType='gamma'", 12));
    }
}
