package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.Presentation;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.psi.PsiClass;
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
import java.util.stream.Collectors;

/**
 * IDEA 2021.1 fixture regression tests for:
 * <ul>
 *   <li>Conservative, semantic-preserving COUNT SQL generation (DISTINCT, GROUP BY, HAVING, UNION,
 *       subqueries, CTE WITH, ORDER BY, #{...}/${...} placeholders, dynamic XML)</li>
 *   <li>Optional PageHelper pagination mode (dependency-gated, untouched original method/XML, _COUNT protection)</li>
 *   <li>Optional MyBatis-Plus {@code Page<T>} pagination mode (dependency-gated, simple vs complex SQL count)</li>
 *   <li>Committed unsaved edits &amp; uncommitted dirty-document fail-closed behavior</li>
 * </ul>
 */
public class PaginationEnhancementTest extends LightJavaCodeInsightFixtureTestCase {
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
        myFixture.addClass("package java.util; public interface Set<E> extends Collection<E> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Select { String[] value(); }");
        myFixture.addClass("package org.apache.ibatis.session; public class RowBounds {}");
        myFixture.addClass("package demo; public class User { private Long id; private String name; }");
        myFixture.addClass("package demo; public class UserQuery { private String status; }");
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

    public void testConservativeCountGenerationForComplexSqlConstructs() {
        // 1. Simple static query -> direct SELECT COUNT(1) FROM ... with trailing ORDER BY stripped
        CountSqlBuilder.CountResult simple = CountSqlBuilder.build(
                "SELECT u.id, u.name FROM users u WHERE u.status = #{status} ORDER BY u.id DESC");
        assertEquals(CountSqlBuilder.Strategy.DIRECT_COUNT, simple.strategy);
        assertTrue(simple.strippedOrderBy);
        assertFalse(simple.complexQuery);
        assertEquals("SELECT COUNT(1) FROM users u WHERE u.status = #{status}", simple.sql);

        // 2. Derived table in FROM + EXISTS subquery with inner LIMIT -> direct COUNT preserves subqueries and is NOT rejected as existing pagination!
        String subFromSql = "SELECT d.user_id, d.total FROM (SELECT user_id, SUM(amount) AS total FROM orders GROUP BY user_id) d "
                + "WHERE d.total > #{minTotal} AND EXISTS (SELECT 1 FROM audit a WHERE a.uid = d.user_id ORDER BY a.id DESC LIMIT 5) "
                + "ORDER BY d.total DESC";
        assertFalse("Subquery LIMIT must not be misdetected as top-level pagination",
                CountSqlBuilder.containsTopLevelPagination(subFromSql));
        CountSqlBuilder.CountResult subFrom = CountSqlBuilder.build(subFromSql);
        assertEquals(CountSqlBuilder.Strategy.DIRECT_COUNT, subFrom.strategy);
        assertTrue(subFrom.strippedOrderBy);
        assertTrue(subFrom.sql.startsWith("SELECT COUNT(1) FROM (SELECT user_id, SUM(amount) AS total FROM orders GROUP BY user_id) d"));
        assertTrue("Inner subquery ORDER BY and LIMIT must remain intact", subFrom.sql.contains("ORDER BY a.id DESC LIMIT 5"));
        assertFalse("Outer ORDER BY must be stripped", subFrom.sql.contains("ORDER BY d.total"));

        // 3. SELECT DISTINCT -> MUST wrap to preserve distinct semantics, still strips safe trailing ORDER BY
        CountSqlBuilder.CountResult distinct = CountSqlBuilder.build(
                "SELECT DISTINCT status, region FROM users WHERE active = #{active} ORDER BY status ASC");
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, distinct.strategy);
        assertTrue(distinct.complexQuery);
        assertTrue(distinct.strippedOrderBy);
        assertTrue(distinct.sql.contains("SELECT COUNT(1) FROM ("));
        assertTrue(distinct.sql.contains("SELECT DISTINCT status, region FROM users WHERE active = #{active}"));
        assertFalse(distinct.sql.contains("ORDER BY"));

        // 4. GROUP BY + HAVING -> MUST wrap to count groups (not raw rows), strips safe trailing ORDER BY
        CountSqlBuilder.CountResult groupBy = CountSqlBuilder.build(
                "SELECT dept_id, COUNT(*) AS cnt FROM emp WHERE tenant_id = #{tid} GROUP BY dept_id HAVING COUNT(*) > #{minCnt} ORDER BY cnt DESC");
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, groupBy.strategy);
        assertTrue(groupBy.complexQuery);
        assertTrue(groupBy.strippedOrderBy);
        assertTrue(groupBy.sql.contains("GROUP BY dept_id HAVING COUNT(*) > #{minCnt}"));
        assertFalse(groupBy.sql.contains("ORDER BY"));

        // 5. UNION ALL + trailing ORDER BY -> MUST wrap, strips trailing ORDER BY
        CountSqlBuilder.CountResult union = CountSqlBuilder.build(
                "SELECT id, name FROM users WHERE status = #{s1}\nUNION ALL\nSELECT id, name FROM archive_users WHERE status = #{s2}\nORDER BY id DESC");
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, union.strategy);
        assertTrue(union.strippedOrderBy);
        assertTrue(union.sql.contains("UNION ALL"));
        assertFalse(union.sql.contains("ORDER BY"));

        // 6. Parenthesized UNION with inner ORDER BY / LIMIT -> NOT rejected as top-level pagination, wrapped intact
        String parenUnionSql = "(SELECT id FROM a ORDER BY id LIMIT 5) UNION (SELECT id FROM b ORDER BY id LIMIT 5)";
        assertFalse(CountSqlBuilder.containsTopLevelPagination(parenUnionSql));
        CountSqlBuilder.CountResult parenUnion = CountSqlBuilder.build(parenUnionSql);
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, parenUnion.strategy);
        assertFalse(parenUnion.strippedOrderBy);
        assertTrue(parenUnion.sql.contains("(SELECT id FROM a ORDER BY id LIMIT 5) UNION (SELECT id FROM b ORDER BY id LIMIT 5)"));

        // 7. Scalar subquery with #{...} in SELECT projection list -> MUST wrap to preserve placeholder & semantics
        CountSqlBuilder.CountResult scalarSub = CountSqlBuilder.build(
                "SELECT u.id, (SELECT COUNT(*) FROM orders o WHERE o.user_id = u.id AND o.status = #{orderStatus}) AS cnt FROM users u WHERE u.tenant_id = #{tid} ORDER BY u.id");
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, scalarSub.strategy);
        assertTrue("Placeholder in SELECT subquery must be preserved", scalarSub.sql.contains("#{orderStatus}"));
        assertFalse(scalarSub.sql.contains("ORDER BY"));

        // 8. Placeholder in ORDER BY -> MUST NOT strip ORDER BY, and MUST wrap to avoid aggregate ORDER BY errors
        CountSqlBuilder.CountResult orderPlaceholder = CountSqlBuilder.build(
                "SELECT id, name FROM users WHERE active = #{active} ORDER BY CASE WHEN role = #{priority} THEN 0 ELSE 1 END, id DESC");
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, orderPlaceholder.strategy);
        assertFalse(orderPlaceholder.strippedOrderBy);
        assertTrue(orderPlaceholder.sql.contains("ORDER BY CASE WHEN role = #{priority}"));

        // 9. Raw ${...} interpolation -> MUST wrap and keep ${...} intact
        CountSqlBuilder.CountResult dollarSql = CountSqlBuilder.build(
                "SELECT id, name FROM users ${ew.customSqlSegment}");
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, dollarSql.strategy);
        assertTrue(dollarSql.sql.contains("${ew.customSqlSegment}"));

        // 10. Top-level aggregate without GROUP BY -> MUST wrap (returns 1 row, not N)
        CountSqlBuilder.CountResult agg = CountSqlBuilder.build("SELECT MAX(id) FROM users");
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, agg.strategy);

        // 11. WITH CTE (both simple main SELECT and GROUP BY main SELECT) keeps WITH outside COUNT(1)
        CountSqlBuilder.CountResult cteSimple = CountSqlBuilder.build(
                "WITH recent AS (SELECT id, name FROM users WHERE active = #{active})\nSELECT id, name FROM recent ORDER BY id DESC");
        assertEquals(CountSqlBuilder.Strategy.DIRECT_COUNT, cteSimple.strategy);
        assertTrue(cteSimple.sql.startsWith("WITH recent AS (SELECT id, name FROM users WHERE active = #{active})\nSELECT COUNT(1) FROM recent"));
        assertFalse(cteSimple.sql.contains("ORDER BY"));

        CountSqlBuilder.CountResult cteGroup = CountSqlBuilder.build(
                "WITH recent AS (SELECT id, dept_id FROM users WHERE active = #{active})\nSELECT dept_id, COUNT(*) AS c FROM recent GROUP BY dept_id ORDER BY c DESC");
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, cteGroup.strategy);
        assertTrue(cteGroup.sql.startsWith("WITH recent AS (SELECT id, dept_id FROM users WHERE active = #{active})\nSELECT COUNT(1) FROM ("));
        assertFalse(cteGroup.sql.contains("ORDER BY"));

        // 12. Dynamic XML with trailing static ORDER BY strips only outer static ORDER BY; dynamic <if> ORDER BY is kept
        CountSqlBuilder.CountResult dynTrailingOrder = CountSqlBuilder.build(
                "SELECT id FROM users\n<where>\n  <if test=\"status != null\">AND status = #{status}</if>\n</where>\nORDER BY id DESC");
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, dynTrailingOrder.strategy);
        assertTrue(dynTrailingOrder.strippedOrderBy);
        assertFalse(dynTrailingOrder.sql.contains("ORDER BY"));
        assertTrue(dynTrailingOrder.sql.contains("<if test=\"status != null\">"));

        CountSqlBuilder.CountResult dynIfOrder = CountSqlBuilder.build(
                "SELECT id FROM users WHERE active = 1\n<if test=\"sortById\">ORDER BY id DESC</if>");
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, dynIfOrder.strategy);
        assertFalse(dynIfOrder.strippedOrderBy);
        assertTrue(dynIfOrder.sql.contains("<if test=\"sortById\">ORDER BY id DESC</if>"));

        // 13. FOR UPDATE locking clause -> wrapped conservatively without stripping
        CountSqlBuilder.CountResult forUpdate = CountSqlBuilder.build(
                "SELECT id FROM users WHERE id = #{id} ORDER BY id FOR UPDATE");
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT, forUpdate.strategy);
        assertFalse(forUpdate.strippedOrderBy);
        assertTrue(forUpdate.sql.contains("FOR UPDATE"));

        // 14. Top-level pagination detector distinguishes u.limit vs top-level LIMIT / FETCH / ROWNUM
        assertFalse(CountSqlBuilder.containsTopLevelPagination("SELECT u.id, u.limit FROM users u WHERE u.limit > 0"));
        assertTrue(CountSqlBuilder.containsTopLevelPagination("SELECT id FROM users LIMIT 10"));
        assertTrue(CountSqlBuilder.containsTopLevelPagination("SELECT id FROM users FETCH NEXT 10 ROWS ONLY"));
        assertTrue(CountSqlBuilder.containsTopLevelPagination("SELECT * FROM (SELECT t.*, ROWNUM rn FROM users t) WHERE rn <= 10"));
    }

    public void testPageHelperPaginationDependencyGuardGenerationAndUnusedProtection() {
        myFixture.enableInspections(new UnusedMapperElementInspection());

        PsiFile javaFile = myFixture.addFileToProject("demo/ReportMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import java.util.Set;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface ReportMapper {\n"
                        + "  List<User> findGrouped(@Param(\"tenantId\") Long tenantId);\n"
                        + "  List<User> findByQuery(UserQuery query);\n"
                        + "  List<User> findWithCollision(@Param(\"pageNum\") int pageNum);\n"
                        + "  Set<User> findAsSet();\n"
                        + "  List findRaw();\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/ReportMapper.xml",
                "<mapper namespace=\"demo.ReportMapper\">\n"
                        + "  <select id=\"findGrouped\" resultType=\"demo.User\">\n"
                        + "    SELECT dept_id, COUNT(*) AS cnt FROM users WHERE tenant_id = #{tenantId} GROUP BY dept_id ORDER BY cnt DESC\n"
                        + "  </select>\n"
                        + "  <select id=\"findByQuery\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE status = #{status}\n"
                        + "  </select>\n"
                        + "  <select id=\"findWithCollision\" resultType=\"demo.User\">\n"
                        + "    SELECT id FROM users WHERE rank = #{pageNum}\n"
                        + "  </select>\n"
                        + "  <select id=\"findAsSet\" resultType=\"demo.User\">SELECT id FROM users</select>\n"
                        + "  <select id=\"findRaw\" resultType=\"demo.User\">SELECT id FROM users</select>\n"
                        + "  <select id=\"ghost_COUNT\" resultType=\"java.lang.Long\">SELECT COUNT(1) FROM users</select>\n"
                        + "</mapper>\n");

        // 1. Without PageHelper dependency -> intentions & action MUST be hidden/disabled and plan refused!
        openAt(javaFile, "findGrouped", 2);
        assertEmpty("PageHelper intention must be hidden without PageHelper dependency",
                myFixture.filterAvailableIntentions(GeneratePageHelperPaginationJavaIntention.TEXT));
        openAt(xmlFile, "id=\"findGrouped\"", 5);
        assertEmpty("PageHelper XML intention must be hidden without PageHelper dependency",
                myFixture.filterAvailableIntentions(GeneratePageHelperPaginationXmlIntention.TEXT));

        AnAction phAction = ActionManager.getInstance().getAction("org.mybatis.openhelper.codegen.GeneratePageHelperPagination");
        assertNotNull(phAction);
        openAt(javaFile, "findGrouped", 2);
        assertFalse(myFixture.testAction(phAction).isEnabledAndVisible());

        // 2. Add explicit PageHelper + PageInfo dependencies
        myFixture.addClass("package com.github.pagehelper; public class PageHelper { public static void startPage(int pageNum, int pageSize) {} public static void clearPage() {} }");
        myFixture.addClass("package com.github.pagehelper; import java.util.List; public class PageInfo<T> { public PageInfo(List<T> list) {} }");

        // Cancel diff preview -> zero edits!
        String javaBefore = javaFile.getText();
        String xmlBefore = xmlFile.getText();
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);
        openAt(javaFile, "findGrouped", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePageHelperPaginationJavaIntention.TEXT));
        assertEquals(javaBefore, javaFile.getText());
        assertEquals(xmlBefore, xmlFile.getText());

        // Approve diff preview on complex GROUP BY query -> companion default PageInfo method + findGrouped_COUNT XML!
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        openAt(javaFile, "findGrouped", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePageHelperPaginationJavaIntention.TEXT));

        String javaAfter = javaFile.getText();
        String xmlAfter = xmlFile.getText();
        assertTrue("Original method must remain untouched: " + javaAfter,
                javaAfter.contains("List<User> findGrouped(@Param(\"tenantId\") Long tenantId);"));
        assertTrue("Expected default PageInfo<User> method: " + javaAfter,
                javaAfter.contains("default PageInfo<User> findGroupedPage(Long tenantId, int pageNum, int pageSize)"));
        assertTrue("Expected PageHelper.startPage & clearPage: " + javaAfter,
                javaAfter.contains("PageHelper.startPage(pageNum, pageSize)")
                        && javaAfter.contains("PageHelper.clearPage()")
                        && javaAfter.contains("new PageInfo<>(findGrouped(tenantId))"));
        assertFalse(PsiTreeUtil.hasErrorElements(javaFile));

        assertTrue("Original XML select must remain untouched", xmlAfter.contains("id=\"findGrouped\""));
        assertTrue("Expected PageHelper custom count id=\"findGrouped_COUNT\": " + xmlAfter,
                xmlAfter.contains("id=\"findGrouped_COUNT\""));
        int countStart = xmlAfter.indexOf("id=\"findGrouped_COUNT\"");
        String countBlock = xmlAfter.substring(countStart, xmlAfter.indexOf("</select>", countStart));
        assertTrue("GROUP BY count must use wrapped SELECT COUNT(1) FROM (...): " + countBlock,
                countBlock.contains("SELECT COUNT(1)") && countBlock.contains("GROUP BY dept_id") && countBlock.contains("tmp_count_"));
        assertFalse("Redundant trailing ORDER BY stripped in _COUNT: " + countBlock, countBlock.contains("ORDER BY"));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));

        // Re-invoking on findGrouped is declined because findGroupedPage and findGrouped_COUNT already exist
        openAt(javaFile, "findGrouped(", 2);
        assertEmpty(myFixture.filterAvailableIntentions(GeneratePageHelperPaginationJavaIntention.TEXT));

        // 3. Single unannotated parameter works cleanly in PageHelper mode via XML intention!
        openAt(xmlFile, "id=\"findByQuery\"", 5);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePageHelperPaginationXmlIntention.TEXT));
        assertTrue(javaFile.getText(), javaFile.getText().contains("default PageInfo<User> findByQueryPage(UserQuery query, int pageNum, int pageSize)"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("id=\"findByQuery_COUNT\""));
        assertTrue("Simple static query _COUNT uses direct SELECT COUNT(1) FROM users",
                xmlFile.getText().contains("SELECT COUNT(1) FROM users WHERE status = #{status}")
                        || xmlFile.getText().contains("SELECT COUNT(1)\n        FROM users"));

        // 4. Parameter name collision avoidance (pageNum -> pageNumber/pageLimit) via registered Action
        openAt(javaFile, "findWithCollision", 2);
        Presentation pres = myFixture.testAction(phAction);
        assertTrue(pres.isEnabledAndVisible());
        assertTrue(javaFile.getText(), javaFile.getText().contains("int pageNumber, int pageLimit"));

        // 5. Negative: Set<User> and raw List declined for PageHelper PageInfo<T>
        openAt(javaFile, "findAsSet", 2);
        assertEmpty(myFixture.filterAvailableIntentions(GeneratePageHelperPaginationJavaIntention.TEXT));
        openAt(javaFile, "findRaw", 2);
        assertEmpty(myFixture.filterAvailableIntentions(GeneratePageHelperPaginationJavaIntention.TEXT));

        // 6. UnusedMapperElementInspection protects findGrouped_COUNT (mapped base + PageHelper present),
        //    while still flagging orphan ghost_COUNT!
        myFixture.openFileInEditor(xmlFile.getVirtualFile());
        List<String> unusedWarnings = myFixture.doHighlighting().stream()
                .map(HighlightInfo::getDescription)
                .filter(d -> d != null && d.contains("Unused"))
                .collect(Collectors.toList());
        assertTrue("PageHelper findGrouped_COUNT must NOT be flagged as unused: " + unusedWarnings,
                unusedWarnings.stream().noneMatch(w -> w.contains("findGrouped_COUNT")));
        assertTrue("Orphan ghost_COUNT without base method MUST still be flagged as unused: " + unusedWarnings,
                unusedWarnings.stream().anyMatch(w -> w.contains("ghost_COUNT")));
    }

    public void testMyBatisPlusPagePaginationDependencyGuardSimpleAndComplexSql() {
        PsiFile javaFile = myFixture.addFileToProject("demo/MpOrderMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface MpOrderMapper {\n"
                        + "  List<User> findSimple(@Param(\"status\") String status);\n"
                        + "  List<User> findComplexDistinct(@Param(\"status\") String status);\n"
                        + "  List<User> findWithPageParam(@Param(\"page\") int page);\n"
                        + "  List<User> findSingleUnannotated(UserQuery q);\n"
                        + "  List findRawList();\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/MpOrderMapper.xml",
                "<mapper namespace=\"demo.MpOrderMapper\">\n"
                        + "  <select id=\"findSimple\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE status = #{status} ORDER BY id DESC\n"
                        + "  </select>\n"
                        + "  <select id=\"findComplexDistinct\" resultType=\"demo.User\">\n"
                        + "    SELECT DISTINCT id, name FROM users WHERE status = #{status} ORDER BY id DESC\n"
                        + "  </select>\n"
                        + "  <select id=\"findWithPageParam\" resultType=\"demo.User\">\n"
                        + "    SELECT id FROM users WHERE rank = #{page}\n"
                        + "  </select>\n"
                        + "  <select id=\"findSingleUnannotated\" resultType=\"demo.User\">SELECT id FROM users WHERE status = #{status}</select>\n"
                        + "  <select id=\"findRawList\" resultType=\"demo.User\">SELECT id FROM users</select>\n"
                        + "</mapper>\n");

        // 1. Without MyBatis-Plus Page dependency -> hidden/disabled & refused!
        openAt(javaFile, "findSimple", 2);
        assertEmpty("MyBatis-Plus pagination intention must be hidden without Page dependency",
                myFixture.filterAvailableIntentions(GenerateMyBatisPlusPaginationJavaIntention.TEXT));
        AnAction mpAction = ActionManager.getInstance().getAction("org.mybatis.openhelper.codegen.GenerateMyBatisPlusPagination");
        assertNotNull(mpAction);
        assertFalse(myFixture.testAction(mpAction).isEnabledAndVisible());

        // 2. Add MyBatis-Plus IPage & Page<T> dependencies
        myFixture.addClass("package com.baomidou.mybatisplus.core.metadata; public interface IPage<T> {}");
        myFixture.addClass("package com.baomidou.mybatisplus.extension.plugins.pagination; "
                + "import com.baomidou.mybatisplus.core.metadata.IPage; public class Page<T> implements IPage<T> {}");

        // Simple SQL -> generates Page<User> findSimplePage(Page<User> page, @Param("status") String status)
        // + <select id="findSimplePage"> WITHOUT manual LIMIT and WITHOUT unnecessary countFindSimple!
        openAt(javaFile, "findSimple", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GenerateMyBatisPlusPaginationJavaIntention.TEXT));
        String javaAfterSimple = javaFile.getText();
        String xmlAfterSimple = xmlFile.getText();
        assertTrue("Original method untouched: " + javaAfterSimple,
                javaAfterSimple.contains("List<User> findSimple(@Param(\"status\") String status);"));
        assertTrue("Expected Page<User> companion method: " + javaAfterSimple,
                javaAfterSimple.contains("Page<User> findSimplePage(Page<User> page, @Param(\"status\") String status);"));
        assertFalse("Simple MP query should not add redundant countFindSimple",
                javaAfterSimple.contains("countFindSimple"));
        assertTrue(xmlAfterSimple.contains("id=\"findSimplePage\""));
        assertFalse("MP Page<T> select must not emit manual LIMIT", xmlAfterSimple.contains("LIMIT"));
        assertFalse(PsiTreeUtil.hasErrorElements(javaFile));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));

        // Complex DISTINCT SQL -> generates Page<User> findComplexDistinctPage + companion conservative countFindComplexDistinct!
        openAt(xmlFile, "id=\"findComplexDistinct\"", 5);
        myFixture.launchAction(myFixture.findSingleIntention(GenerateMyBatisPlusPaginationXmlIntention.TEXT));
        GenerationPlan complexPlan = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(complexPlan);
        assertTrue("Expected setCountId guidance warning: " + complexPlan.warnings,
                complexPlan.warnings.stream().anyMatch(w -> w.contains("setCountId")));
        assertTrue(javaFile.getText(), javaFile.getText().contains("Page<User> findComplexDistinctPage(Page<User> page, @Param(\"status\") String status);"));
        assertTrue(javaFile.getText(), javaFile.getText().contains("long countFindComplexDistinct(@Param(\"status\") String status);"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("id=\"findComplexDistinctPage\""));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("id=\"countFindComplexDistinct\""));
        int cntIdx = xmlFile.getText().indexOf("id=\"countFindComplexDistinct\"");
        String cntBlock = xmlFile.getText().substring(cntIdx, xmlFile.getText().indexOf("</select>", cntIdx));
        assertTrue("Complex DISTINCT count must use wrapped COUNT(1): " + cntBlock,
                cntBlock.contains("SELECT COUNT(1)") && cntBlock.contains("SELECT DISTINCT") && cntBlock.contains("tmp_count_"));
        assertFalse(cntBlock.contains("ORDER BY"));

        // Collision avoidance: @Param("page") -> mpPage parameter name via registered Action
        openAt(javaFile, "findWithPageParam", 2);
        assertTrue(myFixture.testAction(mpAction).isEnabledAndVisible());
        assertTrue(javaFile.getText(), javaFile.getText().contains("Page<User> mpPage, @Param(\"page\") int page"));

        // Negative cases: single unannotated param and raw List declined
        openAt(javaFile, "findSingleUnannotated", 2);
        assertEmpty(myFixture.filterAvailableIntentions(GenerateMyBatisPlusPaginationJavaIntention.TEXT));
        openAt(javaFile, "findRawList", 2);
        assertEmpty(myFixture.filterAvailableIntentions(GenerateMyBatisPlusPaginationJavaIntention.TEXT));
    }

    public void testPaginationUnsavedCommittedEditsAndUncommittedEditFailClosed() {
        myFixture.addClass("package com.github.pagehelper; public class PageHelper { public static void startPage(int a, int b) {} }");
        myFixture.addClass("package com.github.pagehelper; import java.util.List; public class PageInfo<T> { public PageInfo(List<T> list) {} }");
        myFixture.addClass("package com.baomidou.mybatisplus.core.metadata; public interface IPage<T> {}");
        myFixture.addClass("package com.baomidou.mybatisplus.extension.plugins.pagination; "
                + "import com.baomidou.mybatisplus.core.metadata.IPage; public class Page<T> implements IPage<T> {}");

        PsiFile javaFile = myFixture.addFileToProject("demo/LiveEditMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface LiveEditMapper {\n"
                        + "  List<User> findLive(@Param(\"status\") String status);\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/LiveEditMapper.xml",
                "<mapper namespace=\"demo.LiveEditMapper\">\n"
                        + "  <select id=\"findLive\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE status = #{status}\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        PsiClass mapperCls = ((PsiJavaFile) javaFile).getClasses()[0];
        PsiMethod method = mapperCls.findMethodsByName("findLive", false)[0];

        // Initially simple -> DIRECT_COUNT
        GenerationPlan planBefore = PaginationGenerator.planFromMethod(method, PaginationGenerator.PaginationMode.STANDARD_SQL);
        assertTrue(planBefore.isApplicable());
        assertTrue(planBefore.summary.contains("DIRECT_COUNT"));

        // 1. Committed unsaved edit changing XML to SELECT DISTINCT -> immediately switches to WRAPPED_COUNT!
        Document xmlDoc = FileDocumentManager.getInstance().getDocument(xmlFile.getVirtualFile());
        assertNotNull(xmlDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            xmlDoc.setText("<mapper namespace=\"demo.LiveEditMapper\">\n"
                    + "  <select id=\"findLive\" resultType=\"demo.User\">\n"
                    + "    SELECT DISTINCT id, name FROM users WHERE status = #{status} ORDER BY id DESC\n"
                    + "  </select>\n"
                    + "</mapper>\n");
            PsiDocumentManager.getInstance(getProject()).commitDocument(xmlDoc);
        });
        assertTrue("Document should be unsaved in editor", FileDocumentManager.getInstance().isDocumentUnsaved(xmlDoc));

        GenerationPlan planAfterUnsaved = PaginationGenerator.planFromMethod(method, PaginationGenerator.PaginationMode.STANDARD_SQL);
        assertTrue(planAfterUnsaved.isApplicable());
        assertTrue("Committed unsaved DISTINCT edit must switch to WRAPPED_COUNT: " + planAfterUnsaved.summary,
                planAfterUnsaved.summary.contains("WRAPPED_COUNT"));

        // 2. Uncommitted dirty edit in XML document -> ALL 3 pagination modes MUST fail closed!
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            xmlDoc.insertString(xmlDoc.getText().indexOf("WHERE"), "/* dirty */ ");
            // Intentionally do NOT commit xmlDoc!
        });
        assertTrue(PsiDocumentManager.getInstance(getProject()).isUncommited(xmlDoc));
        assertFalse("Standard pagination must fail closed on uncommitted XML edit",
                PaginationGenerator.canPaginateMethod(method, PaginationGenerator.PaginationMode.STANDARD_SQL));
        assertFalse("PageHelper pagination must fail closed on uncommitted XML edit",
                PaginationGenerator.canPaginateMethod(method, PaginationGenerator.PaginationMode.PAGE_HELPER));
        assertFalse("MyBatis-Plus pagination must fail closed on uncommitted XML edit",
                PaginationGenerator.canPaginateMethod(method, PaginationGenerator.PaginationMode.MYBATIS_PLUS_PAGE));

        // Commit again -> pagination becomes available cleanly
        PsiDocumentManager.getInstance(getProject()).commitAllDocuments();
        assertTrue(PaginationGenerator.canPaginateMethod(method, PaginationGenerator.PaginationMode.STANDARD_SQL));
        assertTrue(PaginationGenerator.canPaginateMethod(method, PaginationGenerator.PaginationMode.PAGE_HELPER));
        assertTrue(PaginationGenerator.canPaginateMethod(method, PaginationGenerator.PaginationMode.MYBATIS_PLUS_PAGE));
    }

    public void testLockedPageAndMultipleStatementsAtXmlEntryPoint() {
        myFixture.addFileToProject("demo/Locked.java", "package demo; public interface Locked { "
                + "java.util.List<User> findRows(); java.util.List<User> dangerous(); }");
        String original = "SELECT id FROM users WHERE id &gt; 0 ORDER BY id FOR UPDATE";
        PsiFile xml = myFixture.addFileToProject("demo/Locked.xml", "<mapper namespace='demo.Locked'>"
                + "<select id='findRows' resultType='demo.User'>" + original + "</select>"
                + "<select id='dangerous' resultType='demo.User'>SELECT id FROM users; DELETE FROM users</select></mapper>");
        openAt(xml, "dangerous", 2);
        assertEmpty(myFixture.filterAvailableIntentions("Generate MyBatis pagination query"));
        openAt(xml, "findRows", 2);
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.ORACLE;
        assertEmpty(myFixture.filterAvailableIntentions("Generate MyBatis pagination query"));
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.POSTGRESQL;
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        myFixture.launchAction(myFixture.findSingleIntention("Generate MyBatis pagination query"));
        String result = xml.getText().replaceAll("\\s+", " ");
        assertTrue(result, result.contains(original));
        assertTrue(result, result.contains("LIMIT #{limit} OFFSET #{offset} FOR UPDATE"));
    }
}
