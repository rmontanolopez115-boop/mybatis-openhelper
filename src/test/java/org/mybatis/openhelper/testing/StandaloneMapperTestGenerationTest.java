package org.mybatis.openhelper.testing;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiManager;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.TestActionEvent;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;

/**
 * IDEA 2021.1 fixture tests for standalone MyBatis Mapper test generation
 * (JUnit 5 &amp; JUnit 4 detection, PSI syntax validation, diff preview cancel-without-mutation,
 * no-blind-overwrite, safe single-method append, overloaded methods, XML initiation, and zero credentials).
 */
public class StandaloneMapperTestGenerationTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public final class Integer {}");
        myFixture.addClass("package java.lang; public final class Boolean {}");
        myFixture.addClass("package java.math; public class BigDecimal { public static final BigDecimal ONE = null; }");
        myFixture.addClass("package java.time; public class LocalDate { public static LocalDate of(int y, int m, int d) { return null; } }");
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

    public void testGenerateJunit5StandaloneMapperTestCancelApplyAppendAndGuards() {
        myFixture.addClass("package org.junit.jupiter.api; public @interface Test {}");
        myFixture.addClass("package demo;\n"
                + "import java.math.BigDecimal;\n"
                + "public class User {\n"
                + "  private Long id;\n"
                + "  private String name;\n"
                + "  private BigDecimal balance;\n"
                + "  public void setId(Long id) { this.id = id; }\n"
                + "  public void setName(String name) { this.name = name; }\n"
                + "  public void setBalance(BigDecimal balance) { this.balance = balance; }\n"
                + "}\n");

        myFixture.addFileToProject("demo/UserMapper.xml",
                "<mapper namespace=\"demo.UserMapper\">\n"
                        + "  <select id=\"findById\" resultType=\"demo.User\">SELECT id, name FROM t_user WHERE id = #{id}</select>\n"
                        + "  <insert id=\"insert\">INSERT INTO t_user(id, name) VALUES (#{id}, #{name})</insert>\n"
                        + "</mapper>\n");

        PsiFile mapperFile = myFixture.addFileToProject("demo/UserMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.*;\n"
                        + "@Mapper\n"
                        + "public interface UserMapper {\n"
                        + "  User findById(@Param(\"id\") Long id);\n"
                        + "  List<User> findById(@Param(\"ids\") List<Long> ids);\n"
                        + "  int insert(User user);\n"
                        + "  default String helper() { return \"skip\"; }\n"
                        + "}\n");

        myFixture.openFileInEditor(mapperFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(mapperFile.getText().indexOf("interface UserMapper") + 12);

        // 1. Preview Cancel performs ZERO file creation
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);
        IntentionAction intention = myFixture.findSingleIntention("Generate standalone MyBatis Mapper test");
        myFixture.launchAction(intention);

        GenerationPlan plan = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(plan);
        assertTrue(plan.isApplicable());
        assertTrue(SafeChangeApplier.getLastApplyResult(getProject()).cancelled);
        assertNull("Cancelled generation must not create test file",
                myFixture.findFileInTempDir("demo/UserMapperTest.java"));

        // 2. Approve and apply creates valid JUnit 5 standalone test with zero credentials
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        myFixture.launchAction(intention);

        assertTrue(SafeChangeApplier.getLastApplyResult(getProject()).applied);
        VirtualFile createdVf = myFixture.findFileInTempDir("demo/UserMapperTest.java");
        assertNotNull("Expected demo/UserMapperTest.java to be created", createdVf);

        PsiFile createdPsi = PsiManager.getInstance(getProject()).findFile(createdVf);
        assertNotNull(createdPsi);
        assertFalse("Generated Java test must have zero PSI syntax errors",
                PsiTreeUtil.hasErrorElements(createdPsi));

        String text = createdPsi.getText();
        assertTrue("Must detect JUnit 5 @BeforeEach", text.contains("@BeforeEach"));
        assertTrue("Must use rollback-only teardown", text.contains("sqlSession.rollback()"));
        assertTrue("Must guard DB execution with Assumptions", text.contains("Assumptions.assumeTrue"));
        assertTrue("Must reference classpath XML mapping", text.contains("demo/UserMapper.xml"));
        assertTrue("Must deduplicate overloaded methods", text.contains("void testFindById_1()") && text.contains("void testFindById_2()"));
        assertTrue("Must generate entity helper sampleUser()", text.contains("private User sampleUser()"));
        assertFalse("Must skip default helper methods", text.contains("testHelper"));
        assertFalse("Must never embed JDBC URLs or credentials",
                text.toLowerCase().contains("jdbc:") || text.toLowerCase().contains("password"));

        // 3. Re-invoking on interface refuses blind overwrite
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        myFixture.launchAction(intention);
        GenerationPlan dupPlan = SafeChangeApplier.getLastPlan(getProject());
        assertFalse("Must refuse overwriting existing test class", dupPlan.isApplicable());
        assertTrue(dupPlan.refusalReason.contains("Refusing to overwrite"));

        // 4. Adding a new method on UserMapper and invoking on that single method safely appends ONLY that test
        myFixture.configureByText("TempCheck.java", "class TempCheck {}");
        PsiClass mapperClass = myFixture.findClass("demo.UserMapper");
        assertNotNull(mapperClass);
        PsiFile updatedMapper = myFixture.addFileToProject("demo/UserMapper2.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.Mapper;\n"
                        + "@Mapper\n"
                        + "public interface UserMapper2 {\n"
                        + "  int deleteById(Long id);\n"
                        + "}\n");
        // Verify single-method append onto existing UserMapperTest by directly testing duplicate method refusal
        GenerationPlan dupMethodPlan = StandaloneMapperTestGenerator.planForMapper(
                mapperClass, mapperClass.findMethodsByName("insert", false)[0], null, null);
        assertFalse("Duplicate testInsert must be refused", dupMethodPlan.isApplicable());
        assertTrue(dupMethodPlan.refusalReason.contains("already exists"));

        // Append a genuinely new method onto existing UserMapperTest via PSI
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            com.intellij.openapi.editor.Document doc =
                    com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(mapperFile.getVirtualFile());
            assertNotNull(doc);
            doc.setText("package demo;\n"
                    + "import java.util.List;\n"
                    + "import org.apache.ibatis.annotations.*;\n"
                    + "@Mapper\n"
                    + "public interface UserMapper {\n"
                    + "  User findById(@Param(\"id\") Long id);\n"
                    + "  List<User> findById(@Param(\"ids\") List<Long> ids);\n"
                    + "  int insert(User user);\n"
                    + "  int deleteById(@Param(\"id\") Long id);\n"
                    + "}\n");
            com.intellij.psi.PsiDocumentManager.getInstance(getProject()).commitDocument(doc);
        });
        PsiClass refreshedMapper = myFixture.findClass("demo.UserMapper");
        GenerationPlan appendPlan = StandaloneMapperTestGenerator.planForMapper(
                refreshedMapper, refreshedMapper.findMethodsByName("deleteById", false)[0], null, null);
        assertTrue("Expected safe single-method append plan: " + appendPlan.refusalReason, appendPlan.isApplicable());
        assertEquals(GenerationPlan.ChangeKind.MODIFY_FILE, appendPlan.changes.get(0).kind);
        assertTrue(SafeChangeApplier.apply(getProject(), appendPlan).applied);
        assertTrue(PsiManager.getInstance(getProject()).findFile(createdVf).getText().contains("void testDeleteById()"));
        assertFalse(PsiTreeUtil.hasErrorElements(PsiManager.getInstance(getProject()).findFile(createdVf)));
    }

    public void testJunit4DetectionXmlInitiationActionAndNegativeRefusals() {
        // Only JUnit 4 on classpath
        myFixture.addClass("package org.junit; public @interface Test {}");
        myFixture.addClass("package demo;\n"
                + "import org.apache.ibatis.annotations.Mapper;\n"
                + "@Mapper\n"
                + "public interface RoleMapper {\n"
                + "  long countAll();\n"
                + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/RoleMapper.xml",
                "<mapper namespace=\"demo.RoleMapper\">\n"
                        + "  <select id=\"countAll\" resultType=\"long\">SELECT COUNT(*) FROM t_role</select>\n"
                        + "</mapper>\n");

        // Trigger registered GenerateMapperTestAction from Mapper XML
        myFixture.openFileInEditor(xmlFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(xmlFile.getText().indexOf("countAll"));

        AnAction action = ActionManager.getInstance().getAction("org.mybatis.openhelper.testing.GenerateMapperTest");
        assertNotNull(action);
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        TestActionEvent event = new TestActionEvent(action);
        action.update(event);
        assertTrue(event.getPresentation().isEnabledAndVisible());
        action.actionPerformed(event);

        VirtualFile roleTestVf = myFixture.findFileInTempDir("demo/RoleMapperTest.java");
        assertNotNull(roleTestVf);
        String text = PsiManager.getInstance(getProject()).findFile(roleTestVf).getText();
        assertTrue("Must detect JUnit 4 @Before", text.contains("@Before"));
        assertTrue("Must use JUnit 4 Assume", text.contains("Assume.assumeTrue"));
        assertTrue("Must generate testCountAll", text.contains("void testCountAll()"));
        assertFalse(PsiTreeUtil.hasErrorElements(PsiManager.getInstance(getProject()).findFile(roleTestVf)));

        // Negative cases: regular class and empty mapper interface refused
        PsiClass regularClass = myFixture.addClass("package demo; public class PlainService { public void run() {} }");
        assertFalse(StandaloneMapperTestGenerator.planForMapper(regularClass, null, null, null).isApplicable());

        PsiClass emptyMapper = myFixture.addClass(
                "package demo; import org.apache.ibatis.annotations.Mapper; @Mapper public interface EmptyMapper { default void noop() {} }");
        GenerationPlan emptyPlan = StandaloneMapperTestGenerator.planForMapper(emptyMapper, null, null, null);
        assertFalse(emptyPlan.isApplicable());
        assertTrue(emptyPlan.refusalReason.contains("no testable abstract methods"));
    }

    public void testVarargsEnumCustomXmlPathUncommittedXmlAndRealDbAppendRefusals() {
        myFixture.addClass("package org.junit.jupiter.api; public @interface Test {}");
        myFixture.addClass("package demo; public enum OrderStatus { ACTIVE, CLOSED }");
        PsiFile xmlFile = myFixture.addFileToProject("mapper/OrderMapper.xml",
                "<mapper namespace=\"demo.OrderMapper\">\n"
                        + "  <select id=\"findByIds\" resultType=\"long\">SELECT id FROM t_order</select>\n"
                        + "</mapper>\n");
        PsiFile mapperFile = myFixture.addFileToProject("demo/OrderMapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.*;\n"
                        + "@Mapper\n"
                        + "public interface OrderMapper {\n"
                        + "  long findByIds(@Param(\"status\") OrderStatus status, Long... ids);\n"
                        + "  int deleteById(Long id);\n"
                        + "}\n");

        // 1. Uncommitted XML edit must refuse generation cleanly
        com.intellij.openapi.editor.Document xmlDoc =
                com.intellij.openapi.fileEditor.FileDocumentManager.getInstance().getDocument(xmlFile.getVirtualFile());
        assertNotNull(xmlDoc);
        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(), () ->
                xmlDoc.insertString(0, "<!-- unsaved -->\n"));
        PsiClass orderMapper = myFixture.findClass("demo.OrderMapper");
        assertNotNull(orderMapper);
        GenerationPlan uncommittedXmlPlan = StandaloneMapperTestGenerator.planForMapper(orderMapper, null, null, null);
        assertFalse("Uncommitted XML edit must refuse test generation", uncommittedXmlPlan.isApplicable());
        assertTrue(uncommittedXmlPlan.refusalReason.contains("XML file has uncommitted edits"));

        com.intellij.openapi.command.WriteCommandAction.runWriteCommandAction(getProject(), () ->
                com.intellij.psi.PsiDocumentManager.getInstance(getProject()).commitDocument(xmlDoc));

        // 2. Registered intention generates syntactically valid Java for varargs + enum + actual XML path + missing MyBatis runtime warning
        myFixture.openFileInEditor(mapperFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(mapperFile.getText().indexOf("interface OrderMapper") + 12);
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        myFixture.launchAction(myFixture.findSingleIntention("Generate standalone MyBatis Mapper test"));

        GenerationPlan plan = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(plan);
        assertTrue(plan.isApplicable());
        assertTrue("Missing MyBatis runtime should warn without forcing dependencies: " + plan.warnings,
                plan.warnings.stream().anyMatch(w -> w.contains("SqlSessionFactory")));

        VirtualFile testVf = myFixture.findFileInTempDir("demo/OrderMapperTest.java");
        assertNotNull(testVf);
        PsiFile testPsi = PsiManager.getInstance(getProject()).findFile(testVf);
        assertNotNull(testPsi);
        assertFalse("Generated test with varargs & enum must have zero PSI syntax errors",
                PsiTreeUtil.hasErrorElements(testPsi));
        String text = testPsi.getText();
        assertTrue("Varargs must compile as array variable: " + text, text.contains("Long[] ids = new Long[]{1L}"));
        assertTrue("Enum must use first constant: " + text, text.contains("OrderStatus.ACTIVE"));
        assertTrue("Must record actual relative XML resource path: " + text,
                text.contains("mapper/OrderMapper.xml"));

        // 3. Negative real-DB append guard: refuse appending onto standalone test with openSession(true) or hardcoded jdbc URL
        PsiFile riskyAutoCommit = myFixture.addFileToProject("demo/AutoCommitMapper.java",
                "package demo; import org.apache.ibatis.annotations.Mapper; @Mapper public interface AutoCommitMapper { int deleteById(Long id); }");
        myFixture.addFileToProject("demo/AutoCommitMapperTest.java",
                "package demo;\n"
                        + "import org.junit.jupiter.api.Test;\n"
                        + "public class AutoCommitMapperTest {\n"
                        + "  private AutoCommitMapper mapper;\n"
                        + "  void init(org.apache.ibatis.session.SqlSessionFactory f) { f.openSession(true); }\n"
                        + "}\n");
        PsiClass autoCommitCls = myFixture.findClass("demo.AutoCommitMapper");
        GenerationPlan refuseAutoCommit = StandaloneMapperTestGenerator.planForMapper(
                autoCommitCls, autoCommitCls.findMethodsByName("deleteById", false)[0], null, null);
        assertFalse("Auto-commit standalone test must refuse append", refuseAutoCommit.isApplicable());
        assertTrue(refuseAutoCommit.refusalReason.contains("openSession(true)"));

        myFixture.addFileToProject("demo/LiveUrlMapper.java",
                "package demo; import org.apache.ibatis.annotations.Mapper; @Mapper public interface LiveUrlMapper { int deleteById(Long id); }");
        myFixture.addFileToProject("demo/LiveUrlMapperTest.java",
                "package demo;\n"
                        + "public class LiveUrlMapperTest {\n"
                        + "  private LiveUrlMapper mapper;\n"
                        + "  private static final String URL = \"jdbc:mysql://prod-db:3306/app\";\n"
                        + "}\n");
        PsiClass liveUrlCls = myFixture.findClass("demo.LiveUrlMapper");
        GenerationPlan refuseLiveUrl = StandaloneMapperTestGenerator.planForMapper(
                liveUrlCls, liveUrlCls.findMethodsByName("deleteById", false)[0], null, null);
        assertFalse("Standalone test with hardcoded JDBC URL must refuse append", refuseLiveUrl.isApplicable());
        assertTrue(refuseLiveUrl.refusalReason.contains("hardcoded JDBC URL"));
    }

    public void testReservedLocalNamesXmlPathEscapingAndInheritedDriverHazards() {
        myFixture.addClass("package org.junit.jupiter.api; public @interface Test {}");
        myFixture.addClass("package java.sql; public class DriverManager { public static Object getConnection(String url) { return null; } }");
        myFixture.addClass("package java.sql; public interface Connection { void setAutoCommit(boolean value) throws Exception; void commit() throws Exception; }");
        myFixture.addClass("package org.apache.ibatis.session; public interface SqlSessionFactory { Object openSession(boolean autoCommit); Object openSession(Boolean autoCommit); }");

        myFixture.addFileToProject("mapper/Esc\"aped/Mapper.xml",
                "<mapper namespace=\"demo.EscapedMapper\">\n"
                        + "  <select id=\"updateRow\" resultType=\"int\">SELECT 1</select>\n"
                        + "</mapper>\n");
        myFixture.addFileToProject("demo/EscapedMapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.*;\n"
                        + "@Mapper\n"
                        + "public interface EscapedMapper {\n"
                        + "  int updateRow(@Param(\"id\") Long mapper, @Param(\"name\") String result, @Param(\"note\") String sqlSession);\n"
                        + "}\n");
        PsiClass escaped = myFixture.findClass("demo.EscapedMapper");
        assertNotNull(escaped);
        GenerationPlan escapedPlan = StandaloneMapperTestGenerator.planForMapper(escaped, null, null, null);
        assertTrue("Quoted/backslash XML path and reserved parameter names must still generate: "
                + escapedPlan.refusalReason, escapedPlan.isApplicable());
        assertTrue(SafeChangeApplier.apply(getProject(), escapedPlan).applied);
        PsiFile escapedTest = PsiManager.getInstance(getProject())
                .findFile(myFixture.findFileInTempDir("demo/EscapedMapperTest.java"));
        assertNotNull(escapedTest);
        assertFalse("Generated test must remain syntactically valid", PsiTreeUtil.hasErrorElements(escapedTest));
        String escapedText = escapedTest.getText();
        assertTrue("XML resource path must be Java-string escaped: " + escapedText,
                escapedText.contains("MAPPER_XML_RESOURCE = \"mapper/Esc\\\"aped/Mapper.xml\""));
        assertTrue("Reserved local names must be suffixed: " + escapedText,
                escapedText.contains("Long mapperParam = 1L;")
                        && escapedText.contains("String resultParam = \"sample\";")
                        && escapedText.contains("String sqlSessionParam = \"sample\";"));

        // Safe superclass must still allow append (positive control)
        GenerationPlan safeAppend = planStandaloneAppendWithBase("SafeBase",
                "package demo; public class SafeBase { }");
        assertTrue("Plain superclass must not block append: " + safeAppend.refusalReason, safeAppend.isApplicable());

        // Inherited dangerous driver/session calls must be refused from the superclass hierarchy
        GenerationPlan driverBase = planStandaloneAppendWithBase("DriverBase",
                "package demo; public class DriverBase { void legacy() throws Exception { "
                        + "java.sql.DriverManager.getConnection(System.getProperty(\"db.url\")); } }");
        assertFalse("Inherited DriverManager.getConnection must refuse append", driverBase.isApplicable());
        assertTrue(driverBase.refusalReason.contains("DriverManager.getConnection"));

        GenerationPlan autoCommitBase = planStandaloneAppendWithBase("AutoCommitBase",
                "package demo; public class AutoCommitBase { void legacy(java.sql.Connection c) throws Exception { "
                        + "c.setAutoCommit(true); } }");
        assertFalse("Inherited setAutoCommit(true) must refuse append", autoCommitBase.isApplicable());
        assertTrue(autoCommitBase.refusalReason.contains("setAutoCommit(true)"));

        GenerationPlan commitBase = planStandaloneAppendWithBase("CommitCallBase",
                "package demo; public class CommitCallBase { void legacy(java.sql.Connection c) throws Exception { "
                        + "c.commit(); } }");
        assertFalse("Inherited commit() must refuse append", commitBase.isApplicable());
        assertTrue(commitBase.refusalReason.contains("commit()"));

        GenerationPlan boxedOpenBase = planStandaloneAppendWithBase("BoxedOpenBase",
                "package demo; public class BoxedOpenBase { void legacy(org.apache.ibatis.session.SqlSessionFactory f) { "
                        + "f.openSession(Boolean.TRUE); } }");
        assertFalse("Inherited openSession(Boolean.TRUE) must refuse append", boxedOpenBase.isApplicable());
        assertTrue(boxedOpenBase.refusalReason.contains("openSession(true)"));
    }

    public void testCommitGuardScopeAllowsUnrelatedReceiversAndRejectsConnectionOrUnknown() {
        myFixture.addClass("package java.sql; public interface Connection { void commit(); void commit(Object status); }");
        myFixture.addClass("package org.apache.ibatis.session; public interface SqlSession { void commit(); }");
        myFixture.addClass("package org.springframework.transaction; public interface PlatformTransactionManager { void commit(Object status); }");
        myFixture.addClass("package demo; public class DomainEntity { public void commit() {} }");
        myFixture.addClass("package org.mockito; public class Mockito { "
                + "public static Verification verify(Object mock) { return null; } "
                + "public static class Verification { public void commit() {} } }");

        // Allowed: one-argument commit(status) on a transaction manager / connection
        GenerationPlan txCommit = planStandaloneAppendWithBase("AllowedTxCommitBase",
                "package demo; public class AllowedTxCommitBase { void legacy("
                        + "org.springframework.transaction.PlatformTransactionManager tx, Object status) { tx.commit(status); } }");
        assertTrue("One-arg transaction manager commit must be allowed: " + txCommit.refusalReason,
                txCommit.isApplicable());

        GenerationPlan oneArgConnectionCommit = planStandaloneAppendWithBase("AllowedOneArgConnBase",
                "package demo; public class AllowedOneArgConnBase { void legacy(java.sql.Connection c, Object status) { "
                        + "c.commit(status); } }");
        assertTrue("One-arg commit(status) must be allowed: " + oneArgConnectionCommit.refusalReason,
                oneArgConnectionCommit.isApplicable());

        // Allowed: known unrelated domain receiver
        GenerationPlan domainCommit = planStandaloneAppendWithBase("AllowedDomainCommitBase",
                "package demo; public class AllowedDomainCommitBase { void legacy(demo.DomainEntity domain) { domain.commit(); } }");
        assertTrue("Known unrelated domain commit must be allowed: " + domainCommit.refusalReason,
                domainCommit.isApplicable());

        // Allowed: method-call receiver (verification/proxy style) and unresolved call result
        GenerationPlan verifyCommit = planStandaloneAppendWithBase("AllowedVerifyCommitBase",
                "package demo; public class AllowedVerifyCommitBase { void legacy(Object mock) { "
                        + "org.mockito.Mockito.verify(mock).commit(); } }");
        assertTrue("verify(mock).commit() must be allowed: " + verifyCommit.refusalReason,
                verifyCommit.isApplicable());

        GenerationPlan unresolvedCallCommit = planStandaloneAppendWithBase("AllowedCallResultCommitBase",
                "package demo; public class AllowedCallResultCommitBase { void legacy() { unknownFactory().commit(); } }");
        assertTrue("Unresolved method-call receiver commit must be allowed: " + unresolvedCallCommit.refusalReason,
                unresolvedCallCommit.isApplicable());

        // Rejected: zero-arg commit on resolvable JDBC Connection / MyBatis SqlSession
        GenerationPlan connectionCommit = planStandaloneAppendWithBase("ConnectionCommitBase",
                "package demo; public class ConnectionCommitBase { void legacy(java.sql.Connection c) { c.commit(); } }");
        assertFalse("Connection.commit() must still be refused", connectionCommit.isApplicable());
        assertTrue(connectionCommit.refusalReason.contains("commit()"));

        GenerationPlan sqlSessionCommit = planStandaloneAppendWithBase("SqlSessionCommitBase",
                "package demo; public class SqlSessionCommitBase { void legacy(org.apache.ibatis.session.SqlSession s) { "
                        + "s.commit(); } }");
        assertFalse("SqlSession.commit() must still be refused", sqlSessionCommit.isApplicable());
        assertTrue(sqlSessionCommit.refusalReason.contains("commit()"));

        // Rejected: simple variable/field receiver with unresolved type
        GenerationPlan unresolvedVariableCommit = planStandaloneAppendWithBase("UnknownReceiverCommitBase",
                "package demo; public class UnknownReceiverCommitBase { void legacy(UnknownConnection c) { c.commit(); } }");
        assertFalse("Unresolved simple variable commit() must be refused", unresolvedVariableCommit.isApplicable());
        assertTrue(unresolvedVariableCommit.refusalReason.contains("commit()"));

        GenerationPlan unresolvedFieldCommit = planStandaloneAppendWithBase("UnknownFieldCommitBase",
                "package demo; public class UnknownFieldCommitBase { private UnknownConnection connection; "
                        + "void legacy() { connection.commit(); } }");
        assertFalse("Unresolved field commit() must be refused", unresolvedFieldCommit.isApplicable());
        assertTrue(unresolvedFieldCommit.refusalReason.contains("commit()"));
    }

    private GenerationPlan planStandaloneAppendWithBase(String baseName, String baseSource) {
        myFixture.addClass(baseSource);
        myFixture.addFileToProject("demo/" + baseName + "Mapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.Mapper;\n"
                        + "@Mapper\n"
                        + "public interface " + baseName + "Mapper { int purge(); }\n");
        myFixture.addFileToProject("demo/" + baseName + "MapperTest.java",
                "package demo;\n"
                        + "public class " + baseName + "MapperTest extends " + baseName + " {\n"
                        + "  private " + baseName + "Mapper mapper;\n"
                        + "}\n");
        PsiClass mapper = myFixture.findClass("demo." + baseName + "Mapper");
        assertNotNull(mapper);
        return StandaloneMapperTestGenerator.planForMapper(
                mapper, mapper.findMethodsByName("purge", false)[0], null, null);
    }
}
