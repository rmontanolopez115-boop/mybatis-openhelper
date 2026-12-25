package org.mybatis.openhelper.testing;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.TestActionEvent;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;

import java.util.List;

/**
 * IDEA 2021.1 fixture tests for optional MyBatis-Plus {@code @MybatisPlusTest} Mapper test
 * generation: verified dependency gating (JUnit 5 &amp; JUnit 4 + SpringRunner), standalone and
 * {@code @MybatisTest} isolation, {@code BaseMapper<T>} discovery, diff preview cancel/apply,
 * single-method append, cross-mode &amp; uncommitted-edit refusals, XML action initiation, and
 * strict zero-DB / zero-credentials / zero-forced-dependency guarantees.
 */
public class MybatisPlusTestGenerationTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public final class Integer {}");
        myFixture.addClass("package java.lang; public final class Boolean {}");
        myFixture.addClass("package java.util; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package java.util; public class Collections { public static <T> List<T> singletonList(T o) { return null; } }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Mapper {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package com.baomidou.mybatisplus.core.mapper; public interface BaseMapper<T> {}");
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            SafeChangeApplier.setTestDecision(getProject(), null);
        } finally {
            super.tearDown();
        }
    }

    public void testUnavailableWithoutConfirmedDependenciesAndDoesNotAffectOtherModes() {
        myFixture.addClass("package org.junit.jupiter.api; public @interface Test {}");
        myFixture.addClass("package org.mybatis.spring.boot.test.autoconfigure; public @interface MybatisTest {}");
        myFixture.addClass("package org.springframework.beans.factory.annotation; public @interface Autowired {}");
        myFixture.addClass("package demo; public class Product { private Long id; }");
        PsiFile mapperFile = myFixture.addFileToProject("demo/ProductMapper.java",
                "package demo;\n"
                        + "import com.baomidou.mybatisplus.core.mapper.BaseMapper;\n"
                        + "public interface ProductMapper extends BaseMapper<Product> {\n"
                        + "  Product findByCode(String code);\n"
                        + "}\n");
        PsiClass mapperClass = myFixture.findClass("demo.ProductMapper");
        assertNotNull(mapperClass);

        // Without @MybatisPlusTest on classpath: refused & hidden, while standalone & @MybatisTest remain available
        assertFalse(StandaloneMapperTestGenerator.isMybatisPlusTestAvailable(mapperClass));
        assertTrue(StandaloneMapperTestGenerator.isSpringBootMybatisTestAvailable(mapperClass));

        GenerationPlan refused = StandaloneMapperTestGenerator.planForMapper(
                mapperClass, null, StandaloneMapperTestGenerator.TestMode.MYBATIS_PLUS_TEST, null, null);
        assertFalse(refused.isApplicable());
        assertTrue(refused.refusalReason.contains("@MybatisPlusTest"));

        myFixture.openFileInEditor(mapperFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(mapperFile.getText().indexOf("ProductMapper") + 2);

        List<IntentionAction> mpIntentions = myFixture.filterAvailableIntentions(
                "Generate MyBatis-Plus @MybatisPlusTest Mapper test");
        assertTrue("@MybatisPlusTest intention must stay hidden when dependency is missing", mpIntentions.isEmpty());
        assertNotNull("Standalone intention must stay available",
                myFixture.findSingleIntention("Generate standalone MyBatis Mapper test"));

        AnAction mpAction = ActionManager.getInstance()
                .getAction("org.mybatis.openhelper.testing.GenerateMybatisPlusMapperTest");
        assertNotNull("GenerateMybatisPlusMapperTestAction must be registered in plugin.xml", mpAction);
        TestActionEvent ev = new TestActionEvent(mpAction);
        mpAction.update(ev);
        assertFalse("Action must stay disabled/hidden without @MybatisPlusTest",
                ev.getPresentation().isEnabledAndVisible());
    }

    public void testGenerateMybatisPlusTestJunit5CancelApplyAppendAndMixedModeRefusals() {
        myFixture.addClass("package org.junit.jupiter.api; public @interface Test {}");
        myFixture.addClass("package com.baomidou.mybatisplus.test.autoconfigure; public @interface MybatisPlusTest {}");
        myFixture.addClass("package org.mybatis.spring.boot.test.autoconfigure; public @interface MybatisTest {}");
        myFixture.addClass("package org.springframework.beans.factory.annotation; public @interface Autowired {}");

        myFixture.addClass("package demo;\n"
                + "public class Product {\n"
                + "  private Long id;\n"
                + "  private String sku;\n"
                + "  public void setId(Long id) { this.id = id; }\n"
                + "  public void setSku(String sku) { this.sku = sku; }\n"
                + "}\n");

        myFixture.addFileToProject("demo/ProductMapper.xml",
                "<mapper namespace=\"demo.ProductMapper\">\n"
                        + "  <select id=\"findBySku\" resultType=\"demo.Product\">SELECT id, sku FROM t_product WHERE sku = #{sku}</select>\n"
                        + "  <insert id=\"insertProduct\">INSERT INTO t_product(id, sku) VALUES (#{id}, #{sku})</insert>\n"
                        + "</mapper>\n");

        PsiFile mapperFile = myFixture.addFileToProject("demo/ProductMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import com.baomidou.mybatisplus.core.mapper.BaseMapper;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface ProductMapper extends BaseMapper<Product> {\n"
                        + "  Product findBySku(@Param(\"sku\") String sku);\n"
                        + "  List<Product> findBySku(@Param(\"skus\") List<String> skus);\n"
                        + "  int insertProduct(Product product);\n"
                        + "  default String helper() { return \"skip\"; }\n"
                        + "}\n");

        myFixture.openFileInEditor(mapperFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(mapperFile.getText().indexOf("interface ProductMapper") + 12);

        IntentionAction mpIntention = myFixture.findSingleIntention(
                "Generate MyBatis-Plus @MybatisPlusTest Mapper test");
        assertNotNull(mpIntention);

        // 1. Preview CANCEL creates ZERO files
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);
        myFixture.launchAction(mpIntention);
        assertTrue(SafeChangeApplier.getLastApplyResult(getProject()).cancelled);
        assertNull("Cancelled preview must not create test file",
                myFixture.findFileInTempDir("demo/ProductMapperTest.java"));

        // 2. Preview APPROVE generates valid JUnit 5 @MybatisPlusTest slice without credentials
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        myFixture.launchAction(mpIntention);
        assertTrue(SafeChangeApplier.getLastApplyResult(getProject()).applied);

        GenerationPlan appliedPlan = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(appliedPlan);
        assertTrue("Missing @SpringBootApplication should emit guidance warning: " + appliedPlan.warnings,
                appliedPlan.warnings.stream().anyMatch(w -> w.contains("@SpringBootApplication")));

        VirtualFile createdVf = myFixture.findFileInTempDir("demo/ProductMapperTest.java");
        assertNotNull(createdVf);
        PsiFile createdPsi = PsiManager.getInstance(getProject()).findFile(createdVf);
        assertNotNull(createdPsi);
        assertFalse("Generated @MybatisPlusTest class must have zero PSI syntax errors",
                PsiTreeUtil.hasErrorElements(createdPsi));

        String text = createdPsi.getText();
        assertTrue("Must import @MybatisPlusTest",
                text.contains("import com.baomidou.mybatisplus.test.autoconfigure.MybatisPlusTest;"));
        assertTrue("Must annotate with @MybatisPlusTest", text.contains("@MybatisPlusTest"));
        assertFalse("Must NOT annotate with @MybatisTest", text.contains("@MybatisTest"));
        assertTrue("Must inject mapper via @Autowired",
                text.contains("@Autowired") && text.contains("private ProductMapper mapper;"));
        assertFalse("JUnit 5 @MybatisPlusTest must not use @RunWith", text.contains("@RunWith"));
        assertTrue("Must include offline Assumptions guard", text.contains("Assumptions.assumeTrue"));
        assertTrue("Must deduplicate overloaded methods",
                text.contains("void testFindBySku_1()") && text.contains("void testFindBySku_2()"));
        assertTrue("Must generate entity helper sampleProduct()", text.contains("private Product sampleProduct()"));
        assertFalse("Must skip default helper methods", text.contains("testHelper"));
        assertFalse("Must never embed JDBC URLs, credentials, or Replace.NONE",
                text.toLowerCase().contains("jdbc:")
                        || text.toLowerCase().contains("password")
                        || text.contains("Replace.NONE"));

        // 3. Re-invoking on interface refuses blind overwrite
        myFixture.launchAction(mpIntention);
        GenerationPlan dupPlan = SafeChangeApplier.getLastPlan(getProject());
        assertFalse(dupPlan.isApplicable());
        assertTrue(dupPlan.refusalReason.contains("Refusing to overwrite"));

        // 4. Uncommitted edit on mapper file refuses generation/append
        Document mapperDoc = FileDocumentManager.getInstance().getDocument(mapperFile.getVirtualFile());
        assertNotNull(mapperDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> mapperDoc.setText(
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import com.baomidou.mybatisplus.core.mapper.BaseMapper;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface ProductMapper extends BaseMapper<Product> {\n"
                        + "  Product findBySku(@Param(\"sku\") String sku);\n"
                        + "  List<Product> findBySku(@Param(\"skus\") List<String> skus);\n"
                        + "  int insertProduct(Product product);\n"
                        + "  int deleteBySku(@Param(\"sku\") String sku);\n"
                        + "}\n"));
        PsiClass staleMapper = myFixture.findClass("demo.ProductMapper");
        GenerationPlan uncommittedPlan = StandaloneMapperTestGenerator.planForMapper(
                staleMapper, staleMapper.findMethodsByName("insertProduct", false)[0],
                StandaloneMapperTestGenerator.TestMode.MYBATIS_PLUS_TEST, null, null);
        assertFalse("Uncommitted mapper file must be refused", uncommittedPlan.isApplicable());
        assertTrue(uncommittedPlan.refusalReason.contains("uncommitted edits"));

        // Commit edit
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                PsiDocumentManager.getInstance(getProject()).commitDocument(mapperDoc));
        PsiClass refreshedMapper = myFixture.findClass("demo.ProductMapper");
        assertNotNull(refreshedMapper);

        // 5. Cross-mode append refusals: standalone & @MybatisTest cannot append onto @MybatisPlusTest
        GenerationPlan standaloneMixed = StandaloneMapperTestGenerator.planForMapper(
                refreshedMapper, refreshedMapper.findMethodsByName("deleteBySku", false)[0],
                StandaloneMapperTestGenerator.TestMode.STANDALONE, null, null);
        assertFalse("Standalone append onto @MybatisPlusTest must be refused", standaloneMixed.isApplicable());
        assertTrue(standaloneMixed.refusalReason.contains("@MybatisPlusTest"));

        GenerationPlan bootMixed = StandaloneMapperTestGenerator.planForMapper(
                refreshedMapper, refreshedMapper.findMethodsByName("deleteBySku", false)[0],
                StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null);
        assertFalse("@MybatisTest append onto @MybatisPlusTest must be refused", bootMixed.isApplicable());
        assertTrue(bootMixed.refusalReason.contains("not annotated with @MybatisTest"));

        // 6. Matching-mode single-method append succeeds cleanly
        GenerationPlan appendPlan = StandaloneMapperTestGenerator.planForMapper(
                refreshedMapper, refreshedMapper.findMethodsByName("deleteBySku", false)[0],
                StandaloneMapperTestGenerator.TestMode.MYBATIS_PLUS_TEST, null, null);
        assertTrue("Expected safe @MybatisPlusTest single-method append: " + appendPlan.refusalReason,
                appendPlan.isApplicable());
        assertEquals(GenerationPlan.ChangeKind.MODIFY_FILE, appendPlan.changes.get(0).kind);
        assertTrue(SafeChangeApplier.apply(getProject(), appendPlan).applied);
        PsiFile afterPsi = PsiManager.getInstance(getProject()).findFile(createdVf);
        assertTrue(afterPsi.getText().contains("void testDeleteBySku()"));
        assertFalse(PsiTreeUtil.hasErrorElements(afterPsi));
    }

    public void testJunit4RequiresSpringRunnerXmlActionAndReverseCrossModeRefusal() {
        // JUnit 4 WITHOUT SpringRunner -> @MybatisPlusTest must stay unavailable
        myFixture.addClass("package org.junit; public @interface Test {}");
        myFixture.addClass("package com.baomidou.mybatisplus.test.autoconfigure; public @interface MybatisPlusTest {}");
        myFixture.addClass("package org.mybatis.spring.boot.test.autoconfigure; public @interface MybatisTest {}");
        myFixture.addClass("package org.springframework.beans.factory.annotation; public @interface Autowired {}");

        myFixture.addClass("package demo;\n"
                + "import org.apache.ibatis.annotations.Mapper;\n"
                + "@Mapper\n"
                + "public interface StockMapper {\n"
                + "  long countAvailable();\n"
                + "  int resetAll();\n"
                + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/StockMapper.xml",
                "<mapper namespace=\"demo.StockMapper\">\n"
                        + "  <select id=\"countAvailable\" resultType=\"long\">SELECT COUNT(*) FROM t_stock</select>\n"
                        + "</mapper>\n");

        PsiClass stockMapper = myFixture.findClass("demo.StockMapper");
        assertNotNull(stockMapper);
        assertFalse("JUnit 4 without SpringRunner/@RunWith must not advertise @MybatisPlusTest",
                StandaloneMapperTestGenerator.isMybatisPlusTestAvailable(stockMapper));

        // Add @RunWith + SpringRunner -> confirmed available
        myFixture.addClass("package org.junit.runner; public @interface RunWith { Class<?> value(); }");
        myFixture.addClass("package org.springframework.test.context.junit4; public class SpringRunner {}");
        assertTrue(StandaloneMapperTestGenerator.isMybatisPlusTestAvailable(stockMapper));

        // Invoke registered GenerateMybatisPlusMapperTestAction from Mapper XML
        myFixture.openFileInEditor(xmlFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(xmlFile.getText().indexOf("countAvailable"));

        AnAction action = ActionManager.getInstance()
                .getAction("org.mybatis.openhelper.testing.GenerateMybatisPlusMapperTest");
        assertNotNull(action);
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        TestActionEvent event = new TestActionEvent(action);
        action.update(event);
        assertTrue(event.getPresentation().isEnabledAndVisible());
        action.actionPerformed(event);

        VirtualFile testVf = myFixture.findFileInTempDir("demo/StockMapperTest.java");
        assertNotNull(testVf);
        PsiFile testPsi = PsiManager.getInstance(getProject()).findFile(testVf);
        assertNotNull(testPsi);
        assertFalse(PsiTreeUtil.hasErrorElements(testPsi));

        String text = testPsi.getText();
        assertTrue("JUnit 4 @MybatisPlusTest must emit @RunWith(SpringRunner.class)",
                text.contains("@RunWith(SpringRunner.class)"));
        assertTrue("Must emit @MybatisPlusTest", text.contains("@MybatisPlusTest"));
        assertTrue("Must emit @Autowired", text.contains("@Autowired"));
        assertTrue("Must use JUnit 4 Assume", text.contains("Assume.assumeTrue"));
        assertTrue("Must generate testCountAvailable", text.contains("void testCountAvailable()"));
        assertFalse("Must not import JUnit 5", text.contains("org.junit.jupiter"));

        // Reverse cross-mode refusal: @MybatisPlusTest cannot append onto an existing @MybatisTest class
        myFixture.addClass("package demo;\n"
                + "import org.apache.ibatis.annotations.Mapper;\n"
                + "@Mapper\n"
                + "public interface BootSliceMapper {\n"
                + "  long countAll();\n"
                + "  int deleteAll();\n"
                + "}\n");
        PsiClass bootMapper = myFixture.findClass("demo.BootSliceMapper");
        assertNotNull(bootMapper);
        GenerationPlan createBoot = StandaloneMapperTestGenerator.planForMapper(
                bootMapper, bootMapper.findMethodsByName("countAll", false)[0],
                StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null);
        assertTrue(createBoot.isApplicable());
        assertTrue(SafeChangeApplier.apply(getProject(), createBoot).applied);

        GenerationPlan wrongModeAppend = StandaloneMapperTestGenerator.planForMapper(
                bootMapper, bootMapper.findMethodsByName("deleteAll", false)[0],
                StandaloneMapperTestGenerator.TestMode.MYBATIS_PLUS_TEST, null, null);
        assertFalse("Refusing @MybatisPlusTest append onto @MybatisTest class", wrongModeAppend.isApplicable());
        assertTrue(wrongModeAppend.refusalReason.contains("not annotated with @MybatisPlusTest"));
    }

    public void testAutoConfigureReplaceAnyAndRealDbHazardAppendRefusal() {
        myFixture.addClass("package org.junit.jupiter.api; public @interface Test {}");
        myFixture.addClass("package com.baomidou.mybatisplus.test.autoconfigure; public @interface MybatisPlusTest {}");
        myFixture.addClass("package org.springframework.beans.factory.annotation; public @interface Autowired {}");
        myFixture.addClass("package org.springframework.boot.test.autoconfigure.jdbc;\n"
                + "public @interface AutoConfigureTestDatabase {\n"
                + "  enum Replace { ANY, AUTO_CONFIGURED, NONE }\n"
                + "  Replace replace() default Replace.ANY;\n"
                + "}\n");
        myFixture.addClass("package org.h2; public class Driver {}");

        PsiFile mapperFile = myFixture.addFileToProject("demo/LedgerMapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.Mapper;\n"
                        + "@Mapper\n"
                        + "public interface LedgerMapper {\n"
                        + "  long countEntries();\n"
                        + "  int purge();\n"
                        + "}\n");
        myFixture.openFileInEditor(mapperFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(mapperFile.getText().indexOf("LedgerMapper") + 2);
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        myFixture.launchAction(myFixture.findSingleIntention("Generate MyBatis-Plus @MybatisPlusTest Mapper test"));

        GenerationPlan plan = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(plan);
        assertTrue(plan.isApplicable());
        assertFalse("With H2 on classpath, missing-embedded-DB warning should not appear: " + plan.warnings,
                plan.warnings.stream().anyMatch(w -> w.contains("No embedded test database driver")));

        VirtualFile vf = myFixture.findFileInTempDir("demo/LedgerMapperTest.java");
        assertNotNull(vf);
        PsiFile psi = PsiManager.getInstance(getProject()).findFile(vf);
        assertFalse(PsiTreeUtil.hasErrorElements(psi));
        assertTrue(psi.getText().contains("@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY)"));

        // Negative: existing @MybatisPlusTest with Replace.NONE refuses append
        myFixture.addFileToProject("demo/UnsafeMpMapper.java",
                "package demo; import org.apache.ibatis.annotations.Mapper; @Mapper public interface UnsafeMpMapper { int purge(); }");
        myFixture.addFileToProject("demo/UnsafeMpMapperTest.java",
                "package demo;\n"
                        + "import com.baomidou.mybatisplus.test.autoconfigure.MybatisPlusTest;\n"
                        + "import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;\n"
                        + "@MybatisPlusTest\n"
                        + "@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)\n"
                        + "public class UnsafeMpMapperTest { private UnsafeMpMapper mapper; }\n");
        PsiClass unsafeCls = myFixture.findClass("demo.UnsafeMpMapper");
        GenerationPlan refused = StandaloneMapperTestGenerator.planForMapper(
                unsafeCls, unsafeCls.findMethodsByName("purge", false)[0],
                StandaloneMapperTestGenerator.TestMode.MYBATIS_PLUS_TEST, null, null);
        assertFalse("Refusing @MybatisPlusTest append onto Replace.NONE test", refused.isApplicable());
        assertTrue(refused.refusalReason.contains("Replace.NONE"));
    }
}
