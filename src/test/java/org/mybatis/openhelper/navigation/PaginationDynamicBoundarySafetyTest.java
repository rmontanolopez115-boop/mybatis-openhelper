package org.mybatis.openhelper.navigation;

import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiJavaFile;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;
import org.mybatis.openhelper.settings.MyBatisSettingsState;

import java.util.List;

/**
 * Fixture + unit regression tests for conservative pagination/COUNT boundaries:
 * <ul>
 *   <li>Dynamic {@code <if>/<where>/<choose>/<foreach>} and conditional CTE hoisting safety</li>
 *   <li>UNION/placeholder crossing rules and unbalanced SQL fail-closed behavior</li>
 *   <li>Dynamic tag SQL attributes, raw {@code ${...}}, WITH-DML, locking + UNION refusal</li>
 *   <li>Static {@code <include>} alias/placeholder collision collection and unsafe fragment refusal</li>
 *   <li>Cancel zero-mutation, drift abort and name-conflict refusal for dynamic pagination</li>
 * </ul>
 */
public class PaginationDynamicBoundarySafetyTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public final class Integer {}");
        myFixture.addClass("package java.lang; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends java.lang.Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package demo; public class User { private Long id; private String name; }");
        myFixture.addClass("package demo; public class Query { private String status; }");
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            SafeChangeApplier.setTestDecision(getProject(), null);
            MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
        } finally {
            super.tearDown();
        }
    }

    private void openAt(PsiFile file, String token, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + delta);
    }

    public void testCountBuilderDynamicChooseForeachConditionalCteUnionAndPlaceholders() {
        // 1. Conditional WITH inside <if> must NOT be hoisted outside the wrapped COUNT derived table.
        String conditionalCte = "<if test=\"useCte\">WITH c AS (SELECT id FROM a) </if>\n"
                + "SELECT id FROM c ORDER BY id";
        CountSqlBuilder.CountResult conditional = CountSqlBuilder.build(conditionalCte);
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, conditional.strategy);
        assertTrue(conditional.strippedOrderBy);
        assertTrue("Conditional WITH must stay inside wrapper: " + conditional.sql,
                conditional.sql.startsWith("SELECT COUNT(1) FROM (")
                        && conditional.sql.indexOf("WITH c AS") > conditional.sql.indexOf("SELECT COUNT(1)"));
        assertTrue(conditional.sql.contains("<if test=\"useCte\">"));
        assertFalse(conditional.sql.contains("ORDER BY"));

        // 2. Static WITH containing dynamic <choose>/<where> inside its CTE body is still safely hoisted.
        String dynamicCte = "WITH recent AS (\n"
                + "  SELECT id FROM users\n"
                + "  <where><choose><when test=\"q != null\">AND name = #{q}</when>"
                + "<otherwise>AND active = 1</otherwise></choose></where>\n"
                + ")\nSELECT id FROM recent ORDER BY id";
        CountSqlBuilder.CountResult hoisted = CountSqlBuilder.build(dynamicCte);
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, hoisted.strategy);
        assertTrue(hoisted.strippedOrderBy);
        assertTrue("Dynamic CTE must stay hoisted before wrapper: " + hoisted.sql,
                hoisted.sql.startsWith("WITH recent AS") && hoisted.sql.contains("SELECT COUNT(1) FROM ("));
        assertTrue(hoisted.sql.contains("<choose>") && hoisted.sql.contains("<when test=\"q != null\">")
                && hoisted.sql.contains("<otherwise>AND active = 1</otherwise>"));
        assertFalse(hoisted.sql.contains("ORDER BY"));

        // 3. ORDER BY inside <choose> branch must never be stripped.
        String chooseOrder = "SELECT id FROM users\n"
                + "<choose><when test=\"sort != null\">ORDER BY name DESC</when>"
                + "<otherwise>ORDER BY id</otherwise></choose>";
        CountSqlBuilder.CountResult chooseOrderResult = CountSqlBuilder.build(chooseOrder);
        assertFalse(chooseOrderResult.strippedOrderBy);
        assertTrue(chooseOrderResult.sql.contains("ORDER BY name DESC"));
        assertTrue(chooseOrderResult.sql.contains("ORDER BY id"));
        assertTrue(chooseOrderResult.sql.contains("<otherwise>ORDER BY id</otherwise>"));

        // 4. Dynamic <foreach> + static trailing ORDER BY: outer order stripped, foreach kept intact.
        String foreachSql = "SELECT id FROM users WHERE id IN "
                + "<foreach collection=\"ids\" item=\"id\" open=\"(\" close=\")\" separator=\",\">#{id}</foreach>"
                + " ORDER BY id DESC";
        CountSqlBuilder.CountResult foreachResult = CountSqlBuilder.build(foreachSql);
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, foreachResult.strategy);
        assertTrue(foreachResult.strippedOrderBy);
        assertTrue(foreachResult.sql.contains("<foreach collection=\"ids\" item=\"id\""));
        assertTrue(foreachResult.sql.contains("#{id}"));
        assertFalse(foreachResult.sql.contains("ORDER BY"));

        // 5. UNION + dynamic <if> + placeholder-bearing ORDER BY -> wrapped, ORDER BY retained, both placeholders preserved.
        String unionPlaceholderOrder = "SELECT id FROM a <if test=\"hasStatus\">AND status = #{s}</if>\n"
                + "UNION ALL\n"
                + "SELECT id FROM b ORDER BY CASE WHEN id = #{p} THEN 0 ELSE 1 END";
        CountSqlBuilder.CountResult unionResult = CountSqlBuilder.build(unionPlaceholderOrder);
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, unionResult.strategy);
        assertFalse(unionResult.strippedOrderBy);
        assertTrue(unionResult.sql.contains("UNION ALL"));
        assertTrue(unionResult.sql.contains("<if test=\"hasStatus\">"));
        assertTrue(unionResult.sql.contains("#{s}") && unionResult.sql.contains("#{p}"));
        assertTrue(unionResult.sql.contains("ORDER BY CASE WHEN id = #{p}"));

        // 6. Raw ${...} before a static trailing ORDER BY -> ORDER BY must not be stripped.
        String dollarBeforeOrder = "SELECT id FROM users\n"
                + "<if test=\"flag\">AND active = 1</if>\n"
                + "${ew.customSqlSegment}\nORDER BY id DESC";
        CountSqlBuilder.CountResult dollarResult = CountSqlBuilder.build(dollarBeforeOrder);
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, dollarResult.strategy);
        assertFalse(dollarResult.strippedOrderBy);
        assertTrue(dollarResult.sql.contains("${ew.customSqlSegment}"));
        assertTrue(dollarResult.sql.contains("ORDER BY id DESC"));

        // 7. UNION + trailing ${...} placeholder in ORDER BY -> preserved.
        CountSqlBuilder.CountResult dollarOrder = CountSqlBuilder.build(
                "SELECT id FROM a UNION SELECT id FROM b ORDER BY ${order}");
        assertFalse(dollarOrder.strippedOrderBy);
        assertTrue(dollarOrder.sql.contains("ORDER BY ${order}"));

        // 8. Unbalanced parentheses fail closed (no direct COUNT rewrite, no ORDER strip).
        CountSqlBuilder.CountResult unbalanced = CountSqlBuilder.build(
                "SELECT id FROM users WHERE (id = #{id} ORDER BY id DESC");
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, unbalanced.strategy);
        assertTrue(unbalanced.complexQuery);
        assertTrue(unbalanced.sql.contains("WHERE (id = #{id} ORDER BY id DESC"));

        // 9. Pagination structural gate: WITH followed by DML/update, conditional WITH, unbalanced parens fail closed.
        assertTrue(CountSqlBuilder.hasNonPaginatableTopLevelStructure(
                "WITH c AS (SELECT id FROM a) UPDATE t SET x = 1 WHERE id IN (SELECT id FROM c)"));
        assertTrue(CountSqlBuilder.hasNonPaginatableTopLevelStructure(
                "WITH c AS (SELECT id FROM a) DELETE FROM t WHERE id IN (SELECT id FROM c)"));
        assertTrue(CountSqlBuilder.hasNonPaginatableTopLevelStructure(
                "<if test=\"useCte\">WITH c AS (SELECT id FROM a)</if> SELECT id FROM c"));
        assertTrue(CountSqlBuilder.hasNonPaginatableTopLevelStructure("SELECT id FROM users WHERE (id = 1"));
        assertTrue(CountSqlBuilder.hasNonPaginatableTopLevelStructure("SELECT id FROM users WHERE id = 1)"));
        assertFalse(CountSqlBuilder.hasNonPaginatableTopLevelStructure("WITH c AS (SELECT id FROM a) SELECT id FROM c"));
        assertFalse(CountSqlBuilder.hasNonPaginatableTopLevelStructure("SELECT id FROM users WHERE id = #{id}"));

        // 10. Top-level set operation detector ignores subqueries/dotted identifiers.
        assertTrue(CountSqlBuilder.containsTopLevelSetOperation("SELECT id FROM a UNION SELECT id FROM b"));
        assertTrue(CountSqlBuilder.containsTopLevelSetOperation("SELECT id FROM a EXCEPT SELECT id FROM b"));
        assertFalse(CountSqlBuilder.containsTopLevelSetOperation(
                "SELECT id FROM users WHERE id IN (SELECT id FROM a UNION SELECT id FROM b)"));
        assertFalse(CountSqlBuilder.containsTopLevelSetOperation("SELECT t.union FROM t"));
    }

    public void testDynamicUnsafeBoundariesFailClosedWhileSafeChooseForeachIncludeGenerate() {
        PsiFile javaFile = myFixture.addFileToProject("demo/BoundaryMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface BoundaryMapper {\n"
                        + "  List<User> findDynSafe(@Param(\"ids\") List<Long> ids, @Param(\"status\") String status, @Param(\"sort\") String sort);\n"
                        + "  List<User> findIncludeAlias(@Param(\"ids\") List<Long> ids);\n"
                        + "  List<User> findIncludeLock();\n"
                        + "  List<User> findDynamicLockAttr();\n"
                        + "  List<User> findDynamicLimitAttr();\n"
                        + "  List<User> findSemicolonAttr(@Param(\"ids\") List<Long> ids);\n"
                        + "  List<User> findDollar(@Param(\"sort\") String sort);\n"
                        + "  List<User> findDynamicInclude();\n"
                        + "  List<User> findWithDml();\n"
                        + "  List<User> findLockUnion();\n"
                        + "  List<User> findConditionalCte(@Param(\"useCte\") boolean useCte);\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/BoundaryMapper.xml",
                "<mapper namespace=\"demo.BoundaryMapper\">\n"
                        + "  <select id=\"findDynSafe\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users\n"
                        + "    <where>\n"
                        + "      <if test=\"status != null\">AND status = #{status}</if>\n"
                        + "      AND id IN\n"
                        + "      <foreach collection=\"ids\" item=\"id\" open=\"(\" close=\")\" separator=\",\">#{id}</foreach>\n"
                        + "    </where>\n"
                        + "    <choose>\n"
                        + "      <when test=\"sort != null\">ORDER BY name ASC</when>\n"
                        + "      <otherwise>ORDER BY id DESC</otherwise>\n"
                        + "    </choose>\n"
                        + "  </select>\n"
                        + "  <sql id=\"id_list\">\n"
                        + "    <foreach collection=\"ids\" item=\"offset\" separator=\",\">#{offset}</foreach>\n"
                        + "  </sql>\n"
                        + "  <select id=\"findIncludeAlias\" resultType=\"demo.User\">\n"
                        + "    SELECT id FROM users WHERE id IN (<include refid=\"id_list\"/>) ORDER BY id\n"
                        + "  </select>\n"
                        + "  <sql id=\"lock_frag\">FOR UPDATE</sql>\n"
                        + "  <select id=\"findIncludeLock\" resultType=\"demo.User\">\n"
                        + "    SELECT id FROM users <include refid=\"lock_frag\"/>\n"
                        + "  </select>\n"
                        + "  <select id=\"findDynamicLockAttr\" resultType=\"demo.User\">\n"
                        + "    SELECT id FROM users <trim prefix=\"FOR UPDATE\"> </trim>\n"
                        + "  </select>\n"
                        + "  <select id=\"findDynamicLimitAttr\" resultType=\"demo.User\">\n"
                        + "    SELECT id FROM users <trim suffix=\"LIMIT 10\">id</trim>\n"
                        + "  </select>\n"
                        + "  <select id=\"findSemicolonAttr\" resultType=\"demo.User\">\n"
                        + "    SELECT id FROM users WHERE id IN <foreach collection=\"ids\" item=\"id\" open=\"(\" close=\")\" separator=\"); DELETE FROM users; --\">#{id}</foreach>\n"
                        + "  </select>\n"
                        + "  <select id=\"findDollar\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users ORDER BY ${sort}\n"
                        + "  </select>\n"
                        + "  <select id=\"findDynamicInclude\" resultType=\"demo.User\">\n"
                        + "    SELECT id FROM users WHERE id IN (<include refid=\"${frag}\"/>)\n"
                        + "  </select>\n"
                        + "  <select id=\"findWithDml\" resultType=\"demo.User\">\n"
                        + "    WITH c AS (SELECT id FROM users) UPDATE users SET name = 'x' WHERE id IN (SELECT id FROM c)\n"
                        + "  </select>\n"
                        + "  <select id=\"findLockUnion\" resultType=\"demo.User\">\n"
                        + "    SELECT id FROM a UNION SELECT id FROM b FOR UPDATE\n"
                        + "  </select>\n"
                        + "  <select id=\"findConditionalCte\" resultType=\"demo.User\">\n"
                        + "    <if test=\"useCte\">WITH c AS (SELECT id FROM users)</if> SELECT id FROM c\n"
                        + "  </select>\n"
                        + "</mapper>\n");
        assertFalse(PsiTreeUtil.hasErrorElements(javaFile));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));

        // Negative: every unsafe dynamic boundary must be declined for every dialect in standard SQL mode.
        for (MyBatisSettingsState.PaginationDialect dialect : MyBatisSettingsState.PaginationDialect.values()) {
            MyBatisSettingsState.getInstance().paginationDialect = dialect;
            for (String method : new String[]{
                    "findDynamicLockAttr", "findDynamicLimitAttr", "findSemicolonAttr", "findDollar",
                    "findDynamicInclude", "findWithDml", "findLockUnion", "findConditionalCte", "findIncludeLock"}) {
                openAt(javaFile, method, 2);
                assertEmpty("Pagination must fail closed for " + method + " on " + dialect,
                        myFixture.filterAvailableIntentions(GeneratePaginationJavaIntention.TEXT));
                PsiMethod psiMethod = ((PsiJavaFile) javaFile).getClasses()[0].findMethodsByName(method, false)[0];
                GenerationPlan refused = PaginationGenerator.planFromMethod(psiMethod);
                assertFalse("Direct plan must refuse " + method + " on " + dialect, refused.isApplicable());
            }
        }

        // Positive 1: dynamic <if>/<where>/<foreach>/<choose> query generates safely with wrapped count.
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
        String javaBefore = javaFile.getText();
        String xmlBefore = xmlFile.getText();
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);
        openAt(javaFile, "findDynSafe", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        assertEquals("Cancelled pagination must not modify Java", javaBefore, javaFile.getText());
        assertEquals("Cancelled pagination must not modify XML", xmlBefore, xmlFile.getText());

        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        openAt(javaFile, "findDynSafe", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        String javaAfter = javaFile.getText();
        String xmlAfter = xmlFile.getText();
        assertFalse(PsiTreeUtil.hasErrorElements(javaFile));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));
        assertTrue(javaAfter, javaAfter.contains("List<User> findDynSafePage(@Param(\"ids\") List<Long> ids, @Param(\"status\") String status, @Param(\"sort\") String sort, @Param(\"offset\") long offset, @Param(\"limit\") int limit);"));
        int pageStart = xmlAfter.indexOf("id=\"findDynSafePage\"");
        int countStart = xmlAfter.indexOf("id=\"countFindDynSafe\"");
        assertTrue(pageStart >= 0 && countStart > pageStart);
        String pageBlock = xmlAfter.substring(pageStart, countStart);
        String countBlock = xmlAfter.substring(countStart, xmlAfter.indexOf("</select>", countStart));
        String pageCompact = pageBlock.replaceAll("\\s+", " ");
        String countCompact = countBlock.replaceAll("\\s+", " ");
        assertTrue("Page select must keep dynamic choose and append LIMIT after it: " + pageBlock,
                pageCompact.contains("<choose>") && pageCompact.contains("<when test=\"sort != null\"> ORDER BY name ASC </when>")
                        && pageCompact.contains("</choose>") && pageCompact.contains("LIMIT #{offset}, #{limit}"));
        assertTrue("Page LIMIT must appear after closing choose: " + pageBlock,
                pageBlock.indexOf("</choose>") < pageBlock.indexOf("LIMIT #{offset}, #{limit}"));
        assertTrue("Count must wrap dynamic SQL: " + countBlock,
                countCompact.contains("SELECT COUNT(1) FROM (") && countCompact.contains("<choose>")
                        && countCompact.contains("<when test=\"sort != null\"> ORDER BY name ASC </when>")
                        && countCompact.contains("<otherwise> ORDER BY id DESC </otherwise>"));
        assertTrue("Count must not strip ORDER BY inside dynamic choose branch", countCompact.contains("ORDER BY name ASC"));
        assertTrue("Original select must remain untouched", xmlAfter.contains("id=\"findDynSafe\" resultType=\"demo.User\""));

        // Positive 2: static <include> fragment local alias/placeholder 'offset' forces pageOffset/pageLimit names.
        openAt(javaFile, "findIncludeAlias", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        String javaAfterInclude = javaFile.getText();
        String xmlAfterInclude = xmlFile.getText();
        assertTrue("Include fragment alias/placeholder 'offset' must force pageOffset/pageLimit: " + javaAfterInclude,
                javaAfterInclude.contains("List<User> findIncludeAliasPage(@Param(\"ids\") List<Long> ids, @Param(\"pageOffset\") long pageOffset, @Param(\"pageLimit\") int pageLimit);"));
        String includeCompact = xmlAfterInclude.replaceAll("\\s+", " ");
        assertTrue("Count for include query must keep include and wrap: " + xmlAfterInclude,
                includeCompact.contains("id=\"countFindIncludeAlias\"")
                        && includeCompact.contains("SELECT COUNT(1) FROM ( SELECT id FROM users WHERE id IN (")
                        && includeCompact.contains("<include refid=\"id_list\"/>"));
        assertTrue("Generated page must use pageOffset/pageLimit: " + xmlAfterInclude,
                includeCompact.contains("LIMIT #{pageOffset}, #{pageLimit}"));
        assertFalse(PsiTreeUtil.hasErrorElements(javaFile));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));
    }

    public void testPaginationDriftAbortAndExistingNameConflictRefusal() {
        PsiFile javaFile = myFixture.addFileToProject("demo/ConflictMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface ConflictMapper {\n"
                        + "  List<User> findLive(@Param(\"status\") String status);\n"
                        + "  List<User> findTaken(@Param(\"status\") String status);\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/ConflictMapper.xml",
                "<mapper namespace=\"demo.ConflictMapper\">\n"
                        + "  <select id=\"findLive\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users\n"
                        + "    <where><if test=\"status != null\">AND status = #{status}</if></where>\n"
                        + "  </select>\n"
                        + "  <select id=\"findTaken\" resultType=\"demo.User\">\n"
                        + "    SELECT id FROM users <where><if test=\"status != null\">AND status = #{status}</if></where>\n"
                        + "  </select>\n"
                        + "  <select id=\"countFindTaken\" resultType=\"java.lang.Long\">SELECT COUNT(1) FROM users</select>\n"
                        + "</mapper>\n");

        PsiJavaFile javaPsi = (PsiJavaFile) javaFile;
        PsiMethod method = javaPsi.getClasses()[0].findMethodsByName("findLive", false)[0];
        GenerationPlan plan = PaginationGenerator.planFromMethod(method);
        assertTrue("Dynamic live plan must be applicable: " + plan.refusalReason, plan.isApplicable());
        VirtualFile xmlVf = xmlFile.getVirtualFile();
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            Document doc = FileDocumentManager.getInstance().getDocument(xmlVf);
            assertNotNull(doc);
            doc.insertString(doc.getText().lastIndexOf("</mapper>"), "<!-- concurrent pagination edit -->\n");
            PsiDocumentManager.getInstance(getProject()).commitDocument(doc);
        });
        SafeChangeApplier.ApplyResult drift = SafeChangeApplier.apply(getProject(), plan);
        assertFalse("Pagination apply must abort when XML changed after preview", drift.applied);
        assertTrue(drift.error, drift.error.contains("changed since preview"));

        // Existing generated count statement name must block pagination (name conflict refusal).
        openAt(javaFile, "findTaken", 2);
        assertEmpty("Existing countFindTaken must refuse generatePagination",
                myFixture.filterAvailableIntentions(GeneratePaginationJavaIntention.TEXT));
        PsiMethod taken = javaPsi.getClasses()[0].findMethodsByName("findTaken", false)[0];
        assertFalse(PaginationGenerator.canPaginateMethod(taken));

        // Action also disabled for conflicted method.
        AnAction action = ActionManager.getInstance().getAction("org.mybatis.openhelper.codegen.GeneratePaginationPreview");
        assertNotNull(action);
        openAt(javaFile, "findTaken", 2);
        assertFalse(myFixture.testAction(action).isEnabledAndVisible());
    }
}
