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
 * IDEA 2021.1 fixture regression tests for optional Spring Boot {@code @MybatisTest} Mapper test
 * generation: verified dependency gating (JUnit 5 &amp; JUnit 4 + SpringRunner), standalone preservation,
 * diff preview cancel/apply, single-method append, mixed-mode and uncommitted-edit refusals,
 * XML initiation, and strict zero-DB / zero-credentials / zero-forced-dependency guarantees.
 */
public class SpringBootMybatisTestGenerationTest extends LightJavaCodeInsightFixtureTestCase {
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
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            SafeChangeApplier.setTestDecision(getProject(), null);
        } finally {
            super.tearDown();
        }
    }

    public void testUnavailableWithoutConfirmedDependenciesAndStandaloneRemainsAvailable() {
        // Only JUnit 5 on classpath (NO @MybatisTest, NO @Autowired)
        myFixture.addClass("package org.junit.jupiter.api; public @interface Test {}");
        PsiFile mapperFile = myFixture.addFileToProject("demo/PlainMapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.Mapper;\n"
                        + "@Mapper\n"
                        + "public interface PlainMapper {\n"
                        + "  long countAll();\n"
                        + "}\n");
        PsiClass mapperClass = myFixture.findClass("demo.PlainMapper");
        assertNotNull(mapperClass);

        // @MybatisTest mode must NOT be available or offered
        assertFalse(StandaloneMapperTestGenerator.isSpringBootMybatisTestAvailable(mapperClass));
        GenerationPlan refusedNoMybatisTest = StandaloneMapperTestGenerator.planForMapper(
                mapperClass, null, StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null);
        assertFalse(refusedNoMybatisTest.isApplicable());
        assertTrue(refusedNoMybatisTest.refusalReason.contains("@MybatisTest"));

        myFixture.openFileInEditor(mapperFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(mapperFile.getText().indexOf("PlainMapper") + 2);

        List<IntentionAction> springIntentions = myFixture.filterAvailableIntentions(
                "Generate Spring Boot @MybatisTest Mapper test");
        assertTrue("@MybatisTest intention must stay hidden when dependencies are missing",
                springIntentions.isEmpty());

        // Standalone intention MUST still be available
        assertNotNull("Standalone intention must remain available",
                myFixture.findSingleIntention("Generate standalone MyBatis Mapper test"));

        // Registered action must stay disabled/hidden when dependencies are missing
        AnAction action = ActionManager.getInstance().getAction("org.mybatis.openhelper.testing.GenerateSpringBootMapperTest");
        assertNotNull(action);
        TestActionEvent ev = new TestActionEvent(action);
        action.update(ev);
        assertFalse(ev.getPresentation().isEnabledAndVisible());

        // Adding @MybatisTest WITHOUT @Autowired must still refuse
        myFixture.addClass("package org.mybatis.spring.boot.test.autoconfigure; public @interface MybatisTest {}");
        assertFalse(StandaloneMapperTestGenerator.isSpringBootMybatisTestAvailable(mapperClass));
        GenerationPlan refusedNoAutowired = StandaloneMapperTestGenerator.planForMapper(
                mapperClass, null, StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null);
        assertFalse(refusedNoAutowired.isApplicable());
        assertTrue(refusedNoAutowired.refusalReason.contains("@Autowired"));
    }

    public void testGenerateSpringBootMybatisTestJunit5CancelApplyAppendAndSafetyGuards() {
        myFixture.addClass("package org.junit.jupiter.api; public @interface Test {}");
        myFixture.addClass("package org.mybatis.spring.boot.test.autoconfigure; public @interface MybatisTest {}");
        myFixture.addClass("package org.springframework.beans.factory.annotation; public @interface Autowired {}");
        myFixture.addClass("package org.springframework.boot.autoconfigure; public @interface SpringBootApplication {}");
        myFixture.addClass("package demo; import org.springframework.boot.autoconfigure.SpringBootApplication; "
                + "@SpringBootApplication public class DemoApp {}");

        myFixture.addClass("package demo;\n"
                + "public class Account {\n"
                + "  private Long id;\n"
                + "  private String email;\n"
                + "  public void setId(Long id) { this.id = id; }\n"
                + "  public void setEmail(String email) { this.email = email; }\n"
                + "}\n");

        myFixture.addFileToProject("demo/AccountMapper.xml",
                "<mapper namespace=\"demo.AccountMapper\">\n"
                        + "  <select id=\"findById\" resultType=\"demo.Account\">SELECT id, email FROM t_account WHERE id = #{id}</select>\n"
                        + "  <insert id=\"insert\">INSERT INTO t_account(id, email) VALUES (#{id}, #{email})</insert>\n"
                        + "</mapper>\n");

        PsiFile mapperFile = myFixture.addFileToProject("demo/AccountMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.*;\n"
                        + "@Mapper\n"
                        + "public interface AccountMapper {\n"
                        + "  Account findById(@Param(\"id\") Long id);\n"
                        + "  List<Account> findById(@Param(\"ids\") List<Long> ids);\n"
                        + "  int insert(Account account);\n"
                        + "  default String helper() { return \"skip\"; }\n"
                        + "}\n");

        myFixture.openFileInEditor(mapperFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(mapperFile.getText().indexOf("interface AccountMapper") + 12);

        // Both standalone and @MybatisTest intentions are offered when dependencies are confirmed
        assertNotNull(myFixture.findSingleIntention("Generate standalone MyBatis Mapper test"));
        IntentionAction bootIntention = myFixture.findSingleIntention("Generate Spring Boot @MybatisTest Mapper test");
        assertNotNull(bootIntention);

        // 1. Preview Cancel performs ZERO writes
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);
        myFixture.launchAction(bootIntention);
        assertTrue(SafeChangeApplier.getLastApplyResult(getProject()).cancelled);
        assertNull("Cancelled preview must not create test file",
                myFixture.findFileInTempDir("demo/AccountMapperTest.java"));

        // 2. Preview Approve generates clean JUnit 5 @MybatisTest class without credentials or DB URLs
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        myFixture.launchAction(bootIntention);
        assertTrue(SafeChangeApplier.getLastApplyResult(getProject()).applied);

        VirtualFile createdVf = myFixture.findFileInTempDir("demo/AccountMapperTest.java");
        assertNotNull(createdVf);
        PsiFile createdPsi = PsiManager.getInstance(getProject()).findFile(createdVf);
        assertNotNull(createdPsi);
        assertFalse("Generated @MybatisTest class must have zero PSI syntax errors",
                PsiTreeUtil.hasErrorElements(createdPsi));

        String text = createdPsi.getText();
        assertTrue("Must annotate with @MybatisTest", text.contains("@MybatisTest"));
        assertTrue("Must inject mapper via @Autowired", text.contains("@Autowired") && text.contains("private AccountMapper mapper;"));
        assertFalse("JUnit 5 @MybatisTest must not use @RunWith", text.contains("@RunWith"));
        assertTrue("Must include offline Assumptions guard", text.contains("Assumptions.assumeTrue"));
        assertTrue("Must deduplicate overloaded methods",
                text.contains("void testFindById_1()") && text.contains("void testFindById_2()"));
        assertTrue("Must generate entity helper sampleAccount()", text.contains("private Account sampleAccount()"));
        assertFalse("Must skip default helper methods", text.contains("testHelper"));
        assertFalse("Must never embed JDBC URLs, credentials, or Replace.NONE",
                text.toLowerCase().contains("jdbc:")
                        || text.toLowerCase().contains("password")
                        || text.contains("Replace.NONE"));

        // 3. Re-invoking on interface refuses blind overwrite
        myFixture.launchAction(bootIntention);
        GenerationPlan dupPlan = SafeChangeApplier.getLastPlan(getProject());
        assertFalse(dupPlan.isApplicable());
        assertTrue(dupPlan.refusalReason.contains("Refusing to overwrite"));

        // 4. Uncommitted edit on mapper file must refuse generation/append
        Document mapperDoc = FileDocumentManager.getInstance().getDocument(mapperFile.getVirtualFile());
        assertNotNull(mapperDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> mapperDoc.setText(
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.*;\n"
                        + "@Mapper\n"
                        + "public interface AccountMapper {\n"
                        + "  Account findById(@Param(\"id\") Long id);\n"
                        + "  List<Account> findById(@Param(\"ids\") List<Long> ids);\n"
                        + "  int insert(Account account);\n"
                        + "  int deleteById(@Param(\"id\") Long id);\n"
                        + "}\n"));
        PsiClass staleMapper = myFixture.findClass("demo.AccountMapper");
        GenerationPlan uncommittedPlan = StandaloneMapperTestGenerator.planForMapper(
                staleMapper, staleMapper.findMethodsByName("insert", false)[0],
                StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null);
        assertFalse("Uncommitted mapper file must be refused", uncommittedPlan.isApplicable());
        assertTrue(uncommittedPlan.refusalReason.contains("uncommitted edits"));

        // Commit mapper edit
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                PsiDocumentManager.getInstance(getProject()).commitDocument(mapperDoc));
        PsiClass refreshedMapper = myFixture.findClass("demo.AccountMapper");
        assertNotNull(refreshedMapper);

        // 5. Mixed-mode append guard: standalone append on @MybatisTest class must be refused
        GenerationPlan mixedModePlan = StandaloneMapperTestGenerator.planForMapper(
                refreshedMapper, refreshedMapper.findMethodsByName("deleteById", false)[0],
                StandaloneMapperTestGenerator.TestMode.STANDALONE, null, null);
        assertFalse("Standalone append on @MybatisTest file must be refused", mixedModePlan.isApplicable());
        assertTrue(mixedModePlan.refusalReason.contains("@MybatisTest"));

        // 6. Matching-mode single-method append succeeds cleanly
        GenerationPlan appendPlan = StandaloneMapperTestGenerator.planForMapper(
                refreshedMapper, refreshedMapper.findMethodsByName("deleteById", false)[0],
                StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null);
        assertTrue("Expected safe @MybatisTest single-method append: " + appendPlan.refusalReason,
                appendPlan.isApplicable());
        assertEquals(GenerationPlan.ChangeKind.MODIFY_FILE, appendPlan.changes.get(0).kind);
        assertTrue(SafeChangeApplier.apply(getProject(), appendPlan).applied);

        String afterAppend = PsiManager.getInstance(getProject()).findFile(createdVf).getText();
        assertTrue(afterAppend.contains("void testDeleteById()"));
        assertFalse(PsiTreeUtil.hasErrorElements(PsiManager.getInstance(getProject()).findFile(createdVf)));
    }

    public void testJunit4RequiresSpringRunnerXmlActionAndReverseMixedModeRefusal() {
        // JUnit 4 WITHOUT SpringRunner -> @MybatisTest must NOT be available
        myFixture.addClass("package org.junit; public @interface Test {}");
        myFixture.addClass("package org.mybatis.spring.boot.test.autoconfigure; public @interface MybatisTest {}");
        myFixture.addClass("package org.springframework.beans.factory.annotation; public @interface Autowired {}");

        myFixture.addClass("package demo;\n"
                + "import org.apache.ibatis.annotations.Mapper;\n"
                + "@Mapper\n"
                + "public interface OrderMapper {\n"
                + "  long countAll();\n"
                + "  int deleteAll();\n"
                + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/OrderMapper.xml",
                "<mapper namespace=\"demo.OrderMapper\">\n"
                        + "  <select id=\"countAll\" resultType=\"long\">SELECT COUNT(*) FROM t_order</select>\n"
                        + "</mapper>\n");

        PsiClass orderMapper = myFixture.findClass("demo.OrderMapper");
        assertNotNull(orderMapper);
        assertFalse("JUnit 4 without SpringRunner/@RunWith must not advertise @MybatisTest",
                StandaloneMapperTestGenerator.isSpringBootMybatisTestAvailable(orderMapper));

        // Now add @RunWith + SpringRunner -> confirmed available for JUnit 4!
        myFixture.addClass("package org.junit.runner; public @interface RunWith { Class<?> value(); }");
        myFixture.addClass("package org.springframework.test.context.junit4; public class SpringRunner {}");
        assertTrue(StandaloneMapperTestGenerator.isSpringBootMybatisTestAvailable(orderMapper));

        // Trigger registered GenerateSpringBootMapperTestAction from Mapper XML
        myFixture.openFileInEditor(xmlFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(xmlFile.getText().indexOf("countAll"));

        AnAction action = ActionManager.getInstance().getAction("org.mybatis.openhelper.testing.GenerateSpringBootMapperTest");
        assertNotNull(action);
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        TestActionEvent event = new TestActionEvent(action);
        action.update(event);
        assertTrue(event.getPresentation().isEnabledAndVisible());
        action.actionPerformed(event);

        VirtualFile testVf = myFixture.findFileInTempDir("demo/OrderMapperTest.java");
        assertNotNull(testVf);
        PsiFile testPsi = PsiManager.getInstance(getProject()).findFile(testVf);
        assertNotNull(testPsi);
        assertFalse(PsiTreeUtil.hasErrorElements(testPsi));

        String text = testPsi.getText();
        assertTrue("JUnit 4 @MybatisTest must emit @RunWith(SpringRunner.class)",
                text.contains("@RunWith(SpringRunner.class)"));
        assertTrue("Must emit @MybatisTest", text.contains("@MybatisTest"));
        assertTrue("Must emit @Autowired", text.contains("@Autowired"));
        assertTrue("Must use JUnit 4 Assume", text.contains("Assume.assumeTrue"));
        assertTrue("Must generate testCountAll", text.contains("void testCountAll()"));
        assertFalse("Must not import JUnit 5", text.contains("org.junit.jupiter"));

        // Reverse mixed-mode guard: standalone class cannot be appended in @MybatisTest mode
        myFixture.addClass("package demo;\n"
                + "import org.apache.ibatis.annotations.Mapper;\n"
                + "@Mapper\n"
                + "public interface StandaloneOnlyMapper {\n"
                + "  long countAll();\n"
                + "  int deleteAll();\n"
                + "}\n");
        PsiClass standaloneMapper = myFixture.findClass("demo.StandaloneOnlyMapper");
        assertNotNull(standaloneMapper);
        GenerationPlan createStandalone = StandaloneMapperTestGenerator.planForMapper(
                standaloneMapper, standaloneMapper.findMethodsByName("countAll", false)[0],
                StandaloneMapperTestGenerator.TestMode.STANDALONE, null, null);
        assertTrue(createStandalone.isApplicable());
        assertTrue(SafeChangeApplier.apply(getProject(), createStandalone).applied);

        GenerationPlan wrongModeAppend = StandaloneMapperTestGenerator.planForMapper(
                standaloneMapper, standaloneMapper.findMethodsByName("deleteAll", false)[0],
                StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null);
        assertFalse("Refusing @MybatisTest append onto standalone test class", wrongModeAppend.isApplicable());
        assertTrue(wrongModeAppend.refusalReason.contains("not annotated with @MybatisTest"));
    }

    public void testAutoConfigureReplaceAnyRealDbConfigWarningsAndUnsafeAppendRefusals() {
        myFixture.addClass("package org.junit.jupiter.api; public @interface Test {}");
        myFixture.addClass("package org.mybatis.spring.boot.test.autoconfigure; public @interface MybatisTest {}");
        myFixture.addClass("package org.springframework.beans.factory.annotation; public @interface Autowired {}");
        myFixture.addClass("package org.springframework.boot.test.autoconfigure.jdbc;\n"
                + "public @interface AutoConfigureTestDatabase {\n"
                + "  enum Replace { ANY, AUTO_CONFIGURED, NONE }\n"
                + "  Replace replace() default Replace.ANY;\n"
                + "}\n");
        myFixture.addClass("package org.springframework.test.annotation; public @interface Commit {}");
        myFixture.addClass("package org.springframework.test.annotation; public @interface Rollback { boolean value() default true; }");

        // Module config containing real-DB datasource and replace=none
        myFixture.addFileToProject("application-test.properties",
                "spring.test.database.replace=none\n"
                        + "spring.datasource.url=jdbc:mysql://prod-host:3306/app\n");

        PsiFile mapperFile = myFixture.addFileToProject("demo/PaymentMapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.Mapper;\n"
                        + "@Mapper\n"
                        + "public interface PaymentMapper {\n"
                        + "  int deleteById(Long id);\n"
                        + "}\n");

        myFixture.openFileInEditor(mapperFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(mapperFile.getText().indexOf("PaymentMapper") + 2);
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        myFixture.launchAction(myFixture.findSingleIntention("Generate Spring Boot @MybatisTest Mapper test"));

        GenerationPlan plan = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(plan);
        assertTrue(plan.isApplicable());
        assertTrue("Missing embedded DB driver must warn without forcing dependencies: " + plan.warnings,
                plan.warnings.stream().anyMatch(w -> w.contains("No embedded test database driver")));
        assertTrue("replace=none in config must emit warning: " + plan.warnings,
                plan.warnings.stream().anyMatch(w -> w.contains("spring.test.database.replace=none")));
        assertTrue("Non-embedded datasource URL in config must emit warning: " + plan.warnings,
                plan.warnings.stream().anyMatch(w -> w.contains("non-embedded datasource URL")));

        VirtualFile testVf = myFixture.findFileInTempDir("demo/PaymentMapperTest.java");
        assertNotNull(testVf);
        PsiFile testPsi = PsiManager.getInstance(getProject()).findFile(testVf);
        assertNotNull(testPsi);
        assertFalse(PsiTreeUtil.hasErrorElements(testPsi));
        String generated = testPsi.getText();
        assertTrue("When AutoConfigureTestDatabase is on classpath, must force Replace.ANY: " + generated,
                generated.contains("@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.ANY)"));
        assertFalse("Must never emit Replace.NONE or jdbc URL",
                generated.contains("Replace.NONE") || generated.toLowerCase().contains("jdbc:"));

        // Negative real-DB append refusals: Replace.NONE, @Commit, @Rollback(false)
        myFixture.addFileToProject("demo/ReplaceNoneMapper.java",
                "package demo; import org.apache.ibatis.annotations.Mapper; @Mapper public interface ReplaceNoneMapper { int deleteAll(); }");
        myFixture.addFileToProject("demo/ReplaceNoneMapperTest.java",
                "package demo;\n"
                        + "import org.mybatis.spring.boot.test.autoconfigure.MybatisTest;\n"
                        + "import org.springframework.boot.test.autoconfigure.jdbc.AutoConfigureTestDatabase;\n"
                        + "@MybatisTest\n"
                        + "@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)\n"
                        + "public class ReplaceNoneMapperTest { private ReplaceNoneMapper mapper; }\n");
        PsiClass rnCls = myFixture.findClass("demo.ReplaceNoneMapper");
        GenerationPlan rnRefuse = StandaloneMapperTestGenerator.planForMapper(
                rnCls, rnCls.findMethodsByName("deleteAll", false)[0],
                StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null);
        assertFalse("Append onto Replace.NONE slice test must be refused", rnRefuse.isApplicable());
        assertTrue(rnRefuse.refusalReason.contains("Replace.NONE"));

        myFixture.addFileToProject("demo/CommitMapper.java",
                "package demo; import org.apache.ibatis.annotations.Mapper; @Mapper public interface CommitMapper { int deleteAll(); }");
        myFixture.addFileToProject("demo/CommitMapperTest.java",
                "package demo;\n"
                        + "import org.mybatis.spring.boot.test.autoconfigure.MybatisTest;\n"
                        + "import org.springframework.test.annotation.Commit;\n"
                        + "@MybatisTest\n"
                        + "@Commit\n"
                        + "public class CommitMapperTest { private CommitMapper mapper; }\n");
        PsiClass commitCls = myFixture.findClass("demo.CommitMapper");
        GenerationPlan commitRefuse = StandaloneMapperTestGenerator.planForMapper(
                commitCls, commitCls.findMethodsByName("deleteAll", false)[0],
                StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null);
        assertFalse("Append onto @Commit slice test must be refused", commitRefuse.isApplicable());
        assertTrue(commitRefuse.refusalReason.contains("@Commit"));

        myFixture.addFileToProject("demo/NoRollbackMapper.java",
                "package demo; import org.apache.ibatis.annotations.Mapper; @Mapper public interface NoRollbackMapper { int deleteAll(); }");
        myFixture.addFileToProject("demo/NoRollbackMapperTest.java",
                "package demo;\n"
                        + "import org.mybatis.spring.boot.test.autoconfigure.MybatisTest;\n"
                        + "import org.springframework.test.annotation.Rollback;\n"
                        + "@MybatisTest\n"
                        + "@Rollback(false)\n"
                        + "public class NoRollbackMapperTest { private NoRollbackMapper mapper; }\n");
        PsiClass rbCls = myFixture.findClass("demo.NoRollbackMapper");
        GenerationPlan rbRefuse = StandaloneMapperTestGenerator.planForMapper(
                rbCls, rbCls.findMethodsByName("deleteAll", false)[0],
                StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null);
        assertFalse("Append onto @Rollback(false) slice test must be refused", rbRefuse.isApplicable());
        assertTrue(rbRefuse.refusalReason.contains("@Rollback(false)"));
    }

    public void testInheritedRealDbAnnotationsDriverCallsAndConfigBoundaryWarnings() {
        myFixture.addClass("package org.junit.jupiter.api; public @interface Test {}");
        myFixture.addClass("package org.mybatis.spring.boot.test.autoconfigure; public @interface MybatisTest {}");
        myFixture.addClass("package org.springframework.beans.factory.annotation; public @interface Autowired {}");
        myFixture.addClass("package org.springframework.test.annotation; public @interface Commit {}");
        myFixture.addClass("package org.springframework.test.annotation; public @interface Rollback { boolean value() default true; }");
        myFixture.addClass("package org.springframework.transaction.annotation; public enum Propagation { REQUIRED, NOT_SUPPORTED, NEVER }");
        myFixture.addClass("package org.springframework.transaction.annotation; public @interface Transactional { Propagation propagation() default Propagation.REQUIRED; }");
        myFixture.addClass("package org.springframework.test.context; public @interface TestPropertySource { String[] properties() default {}; }");
        myFixture.addClass("package java.sql; public class DriverManager { public static Object getConnection(String url) { return null; } }");
        myFixture.addClass("package java.sql; public interface Connection { void setAutoCommit(boolean value) throws Exception; void commit() throws Exception; }");

        // Positive control: plain unannotated superclass still allows append
        GenerationPlan safePlan = planSpringAppendWithBase("SpringSafeBase",
                "package demo; public class SpringSafeBase { }");
        assertTrue("Plain superclass must allow @MybatisTest append: " + safePlan.refusalReason, safePlan.isApplicable());

        GenerationPlan commitBase = planSpringAppendWithBase("CommitBase",
                "package demo; @org.springframework.test.annotation.Commit public class CommitBase { }");
        assertFalse("Inherited @Commit must refuse append", commitBase.isApplicable());
        assertTrue(commitBase.refusalReason.contains("@Commit"));

        GenerationPlan rollbackMethodBase = planSpringAppendWithBase("RollbackMethodBase",
                "package demo; public class RollbackMethodBase { "
                        + "@org.springframework.test.annotation.Rollback(false) public void legacy() {} }");
        assertFalse("Inherited @Rollback(false) method must refuse append", rollbackMethodBase.isApplicable());
        assertTrue(rollbackMethodBase.refusalReason.contains("@Rollback(false)"));

        GenerationPlan txBase = planSpringAppendWithBase("NoTxBase",
                "package demo; @org.springframework.transaction.annotation.Transactional("
                        + "propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED) "
                        + "public class NoTxBase { }");
        assertFalse("Inherited @Transactional(NOT_SUPPORTED) must refuse append", txBase.isApplicable());
        assertTrue(txBase.refusalReason.contains("@Transactional"));

        GenerationPlan replaceNoneBase = planSpringAppendWithBase("PropertyReplaceNoneBase",
                "package demo; @org.springframework.test.context.TestPropertySource("
                        + "properties = {\"spring.test.database.replace=none\"}) public class PropertyReplaceNoneBase { }");
        assertFalse("Inherited replace=none property must refuse append", replaceNoneBase.isApplicable());
        assertTrue(replaceNoneBase.refusalReason.contains("replace=none"));

        GenerationPlan urlBase = planSpringAppendWithBase("PropertyUrlBase",
                "package demo; @org.springframework.test.context.TestPropertySource("
                        + "properties = {\"spring.datasource.url=jdbc:mysql://prod-host/app\"}) public class PropertyUrlBase { }");
        assertFalse("Inherited non-embedded JDBC URL annotation must refuse append", urlBase.isApplicable());
        assertTrue(urlBase.refusalReason.contains("non-embedded JDBC URL in annotations"));

        GenerationPlan driverBase = planSpringAppendWithBase("SliceDriverBase",
                "package demo; public class SliceDriverBase { void legacy() throws Exception { "
                        + "java.sql.DriverManager.getConnection(System.getProperty(\"db.url\")); } }");
        assertFalse("Inherited DriverManager.getConnection must refuse slice append", driverBase.isApplicable());
        assertTrue(driverBase.refusalReason.contains("DriverManager.getConnection"));

        GenerationPlan autoCommitBase = planSpringAppendWithBase("SliceAutoCommitBase",
                "package demo; public class SliceAutoCommitBase { void legacy(java.sql.Connection c) throws Exception { "
                        + "c.setAutoCommit(true); } }");
        assertFalse("Inherited setAutoCommit(true) must refuse slice append", autoCommitBase.isApplicable());
        assertTrue(autoCommitBase.refusalReason.contains("setAutoCommit(true)"));

        GenerationPlan commitCallBase = planSpringAppendWithBase("SliceCommitCallBase",
                "package demo; public class SliceCommitCallBase { void legacy(java.sql.Connection c) throws Exception { "
                        + "c.commit(); } }");
        assertFalse("Inherited commit() must refuse slice append", commitCallBase.isApplicable());
        assertTrue(commitCallBase.refusalReason.contains("commit()"));

        // Config boundary warnings: config/ subdir + bootstrap file + commented real URL must not hide active remote H2 URL
        myFixture.addFileToProject("config/application.yml",
                "# spring.datasource.url=jdbc:mysql://prod-host/commented\n"
                        + "spring:\n"
                        + "  test:\n"
                        + "    database:\n"
                        + "      replace: none\n");
        myFixture.addFileToProject("bootstrap.properties",
                "spring.datasource.url=jdbc:h2:tcp://remote-host/db\n");
        myFixture.addFileToProject("demo/ConfigWarnMapper.java",
                "package demo; import org.apache.ibatis.annotations.Mapper; @Mapper public interface ConfigWarnMapper { int purge(); }");
        PsiClass configMapper = myFixture.findClass("demo.ConfigWarnMapper");
        assertNotNull(configMapper);
        GenerationPlan configPlan = StandaloneMapperTestGenerator.planForMapper(
                configMapper, null, StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null);
        assertTrue("Config warnings must not block generation: " + configPlan.refusalReason, configPlan.isApplicable());
        assertTrue("Expected replace=none warning from config/application.yml: " + configPlan.warnings,
                configPlan.warnings.stream().anyMatch(w -> w.contains("spring.test.database.replace=none")
                        && w.contains("application.yml")));
        assertTrue("Expected remote H2 URL warning from bootstrap.properties: " + configPlan.warnings,
                configPlan.warnings.stream().anyMatch(w -> w.contains("non-embedded datasource URL")
                        && w.contains("bootstrap.properties")));
    }

    private GenerationPlan planSpringAppendWithBase(String baseName, String baseSource) {
        myFixture.addClass(baseSource);
        myFixture.addFileToProject("demo/" + baseName + "Mapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.Mapper;\n"
                        + "@Mapper\n"
                        + "public interface " + baseName + "Mapper { int purge(); }\n");
        myFixture.addFileToProject("demo/" + baseName + "MapperTest.java",
                "package demo;\n"
                        + "import org.mybatis.spring.boot.test.autoconfigure.MybatisTest;\n"
                        + "@MybatisTest\n"
                        + "public class " + baseName + "MapperTest extends " + baseName + " {\n"
                        + "  private " + baseName + "Mapper mapper;\n"
                        + "}\n");
        PsiClass mapper = myFixture.findClass("demo." + baseName + "Mapper");
        assertNotNull(mapper);
        return StandaloneMapperTestGenerator.planForMapper(
                mapper, mapper.findMethodsByName("purge", false)[0],
                StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null);
    }
}
