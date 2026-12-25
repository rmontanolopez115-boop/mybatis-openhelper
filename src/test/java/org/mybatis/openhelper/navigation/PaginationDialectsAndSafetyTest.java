package org.mybatis.openhelper.navigation;

import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.Presentation;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.codegen.SafeChangeApplier;
import org.mybatis.openhelper.settings.MyBatisSettingsState;

/**
 * Fixture regression tests via registered pagination intentions and actions covering:
 * <ul>
 *   <li>Trailing SQL line/block comments, XML comments, XML entities ({@code &apos;}, {@code &#39;}),
 *       and trailing semicolons before comments</li>
 *   <li>Row-locking clauses across dialects ({@code FOR UPDATE}, {@code FOR NO KEY UPDATE SKIP LOCKED},
 *       {@code LOCK IN SHARE MODE}), trailing XML comments after locks, Oracle lock refusal, and
 *       dynamic/CDATA lock fail-closed refusal</li>
 *   <li>Complex SQL dialects (dynamic XML inside {@code WITH} CTEs, {@code JSONB_AGG}, {@code PIVOT},
 *       columns/aliases named {@code limit}/{@code offset}, {@code databaseId} propagation)</li>
 *   <li>Java parameter-name vs {@code @Param} alias collisions and negative non-paginatable SQL refusals</li>
 * </ul>
 */
public class PaginationDialectsAndSafetyTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public final class Integer {}");
        myFixture.addClass("package java.io; public class IOException extends Exception {}");
        myFixture.addClass("package java.lang; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends java.lang.Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package demo; public class User { private Long id; private String name; }");
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            SafeChangeApplier.setTestDecision(getProject(), null);
            MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
            MyBatisSettingsState.getInstance().formatSqlInMapperXml = true;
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

    public void testTrailingCommentsXmlEntitiesAndSemicolonHandlingThroughRegisteredIntentions() {
        PsiFile javaFile = myFixture.addFileToProject("demo/CommentEntityMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface CommentEntityMapper {\n"
                        + "  List<User> findQuotedEntity();\n"
                        + "  List<User> findLineCommentAfterSemi(@Param(\"status\") String status);\n"
                        + "  List<User> findXmlCommentAfterSemi(@Param(\"status\") String status);\n"
                        + "  List<User> findOracleBlockComment(@Param(\"status\") String status);\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/CommentEntityMapper.xml",
                "<mapper namespace=\"demo.CommentEntityMapper\">\n"
                        + "  <select id=\"findQuotedEntity\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE status = &apos;ACTIVE&apos;\n"
                        + "  </select>\n"
                        + "  <select id=\"findLineCommentAfterSemi\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE status = #{status}; -- active rows only\n"
                        + "  </select>\n"
                        + "  <select id=\"findXmlCommentAfterSemi\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE status = #{status}; <!-- trailing xml comment -->\n"
                        + "  </select>\n"
                        + "  <select id=\"findOracleBlockComment\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE status = #{status}; /* keep note */\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);

        // 1. Trailing &apos; entity must NOT have its ';' stripped (would break XML!)
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
        openAt(javaFile, "findQuotedEntity", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        String xmlAfter1 = xmlFile.getText();
        assertFalse("Generated XML must have zero syntax errors: " + xmlAfter1, PsiTreeUtil.hasErrorElements(xmlFile));
        assertTrue("Trailing &apos; must remain intact: " + xmlAfter1,
                xmlAfter1.contains("id=\"findQuotedEntityPage\"") && xmlAfter1.contains("&apos;ACTIVE&apos;"));
        assertFalse("Must never produce broken &apos without semicolon", xmlAfter1.contains("&apos\n"));

        // 2. Trailing semicolon before '-- active rows only' must be stripped and LIMIT must be on a new line after comment
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.POSTGRESQL;
        openAt(xmlFile, "id=\"findLineCommentAfterSemi\"", 5);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationXmlIntention.TEXT));
        String xmlAfter2 = xmlFile.getText();
        int p2 = xmlAfter2.indexOf("id=\"findLineCommentAfterSemiPage\"");
        int c2 = xmlAfter2.indexOf("id=\"countFindLineCommentAfterSemi\"");
        String pageBlock2 = xmlAfter2.substring(p2, c2);
        assertFalse("Semicolon before trailing comment must be removed: " + pageBlock2, pageBlock2.contains("#{status};"));
        assertTrue("Trailing line comment must be preserved before newline + LIMIT: " + pageBlock2,
                pageBlock2.contains("-- active rows only\n") && pageBlock2.contains("LIMIT #{limit}"));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));

        // 3. Trailing semicolon before XML comment <!-- trailing xml comment -->
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.SQL_STANDARD;
        openAt(javaFile, "findXmlCommentAfterSemi", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        String xmlAfter3 = xmlFile.getText();
        int p3 = xmlAfter3.indexOf("id=\"findXmlCommentAfterSemiPage\"");
        int c3 = xmlAfter3.indexOf("id=\"countFindXmlCommentAfterSemi\"");
        String pageBlock3 = xmlAfter3.substring(p3, c3);
        assertFalse("Semicolon before XML comment must be removed: " + pageBlock3, pageBlock3.contains("#{status};"));
        assertTrue(pageBlock3, pageBlock3.contains("<!-- trailing xml comment -->") && pageBlock3.contains("FETCH NEXT #{limit} ROWS ONLY"));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));

        // 4. Oracle with trailing semicolon before block comment
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.ORACLE;
        openAt(javaFile, "findOracleBlockComment", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        String xmlAfter4 = xmlFile.getText();
        int p4 = xmlAfter4.indexOf("id=\"findOracleBlockCommentPage\"");
        String oracleBlock = xmlAfter4.substring(p4);
        assertFalse("Semicolon inside Oracle subquery must be removed: " + oracleBlock, oracleBlock.contains("#{status};"));
        assertTrue(oracleBlock, oracleBlock.contains("/* keep note */") && oracleBlock.contains("ROWNUM &lt;= #{offset} + #{limit}"));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));

        // 5. Entity-quoted SQL keywords (&apos;GROUP BY&apos;, &#39;ORDER BY&#39;) are not misclassified as clauses
        CountSqlBuilder.CountResult entityLit = CountSqlBuilder.build(
                "SELECT id, name FROM users WHERE label = &apos;GROUP BY&apos; AND tag = &#39;LIMIT 5&#39; ORDER BY id DESC");
        assertEquals(CountSqlBuilder.Strategy.DIRECT_COUNT, entityLit.strategy);
        assertTrue(entityLit.strippedOrderBy);
        assertTrue(entityLit.sql, entityLit.sql.contains("&apos;GROUP BY&apos;") && entityLit.sql.contains("&#39;LIMIT 5&#39;"));
        assertFalse(entityLit.sql.contains("ORDER BY"));
    }

    public void testLockingClausesWithCommentsAcrossDialectsAndDynamicLockRefusals() {
        PsiFile javaFile = myFixture.addFileToProject("demo/LockingMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface LockingMapper {\n"
                        + "  List<User> findForUpdateXmlComment(@Param(\"status\") String status);\n"
                        + "  List<User> findMysqlShareLock(@Param(\"status\") String status);\n"
                        + "  List<User> findPgNoKeyUpdate(@Param(\"status\") String status);\n"
                        + "  List<User> findDynamicLock(@Param(\"lock\") boolean lock);\n"
                        + "  List<User> findCdataLock();\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/LockingMapper.xml",
                "<mapper namespace=\"demo.LockingMapper\">\n"
                        + "  <select id=\"findForUpdateXmlComment\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE status = #{status} ORDER BY id FOR UPDATE <!-- lock rows -->\n"
                        + "  </select>\n"
                        + "  <select id=\"findMysqlShareLock\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE status = #{status} LOCK IN SHARE MODE -- mysql share lock\n"
                        + "  </select>\n"
                        + "  <select id=\"findPgNoKeyUpdate\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE status = #{status} FOR NO KEY UPDATE SKIP LOCKED\n"
                        + "  </select>\n"
                        + "  <select id=\"findDynamicLock\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE 1 = 1 <if test=\"lock\">FOR UPDATE</if>\n"
                        + "  </select>\n"
                        + "  <select id=\"findCdataLock\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE id <![CDATA[> 0 FOR UPDATE]]>\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);

        // 1. Oracle MUST refuse FOR UPDATE even when followed by an XML comment!
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.ORACLE;
        openAt(xmlFile, "id=\"findForUpdateXmlComment\"", 5);
        assertEmpty("Oracle must refuse FOR UPDATE followed by XML comment",
                myFixture.filterAvailableIntentions(GeneratePaginationXmlIntention.TEXT));

        // 2. SQL_STANDARD via registered Action places OFFSET ... FETCH NEXT BEFORE FOR UPDATE <!-- lock rows -->
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.SQL_STANDARD;
        AnAction stdAction = ActionManager.getInstance().getAction("org.mybatis.openhelper.codegen.GeneratePaginationPreview");
        assertNotNull(stdAction);
        openAt(xmlFile, "id=\"findForUpdateXmlComment\"", 5);
        Presentation pres = myFixture.testAction(stdAction);
        assertTrue(pres.isEnabledAndVisible());
        String norm1 = xmlFile.getText().replaceAll("\\s+", " ");
        assertTrue("SQL_STANDARD FETCH must precede FOR UPDATE <!-- lock rows -->: " + norm1,
                norm1.contains("OFFSET #{offset} ROWS FETCH NEXT #{limit} ROWS ONLY FOR UPDATE <!-- lock rows -->"));

        // 3. MySQL LOCK IN SHARE MODE -- mysql share lock
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
        openAt(javaFile, "findMysqlShareLock", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        String norm2 = xmlFile.getText().replaceAll("\\s+", " ");
        assertTrue("MySQL LIMIT must precede LOCK IN SHARE MODE: " + norm2,
                norm2.contains("LIMIT #{offset}, #{limit} LOCK IN SHARE MODE -- mysql share lock"));

        // 4. PostgreSQL FOR NO KEY UPDATE SKIP LOCKED
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.POSTGRESQL;
        openAt(javaFile, "findPgNoKeyUpdate", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        String norm3 = xmlFile.getText().replaceAll("\\s+", " ");
        assertTrue("PostgreSQL LIMIT/OFFSET must precede FOR NO KEY UPDATE SKIP LOCKED: " + norm3,
                norm3.contains("LIMIT #{limit} OFFSET #{offset} FOR NO KEY UPDATE SKIP LOCKED"));

        // 5. Negative: dynamic <if> FOR UPDATE and CDATA FOR UPDATE must fail closed across all SQL dialects
        for (MyBatisSettingsState.PaginationDialect d : MyBatisSettingsState.PaginationDialect.values()) {
            MyBatisSettingsState.getInstance().paginationDialect = d;
            openAt(javaFile, "findDynamicLock", 2);
            assertEmpty("Dynamic <if> FOR UPDATE must fail closed on " + d,
                    myFixture.filterAvailableIntentions(GeneratePaginationJavaIntention.TEXT));
            openAt(xmlFile, "id=\"findCdataLock\"", 5);
            assertEmpty("CDATA FOR UPDATE must fail closed on " + d,
                    myFixture.filterAvailableIntentions(GeneratePaginationXmlIntention.TEXT));
        }
        assertFalse(PsiTreeUtil.hasErrorElements(javaFile));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));
    }

    public void testDynamicCteLimitColumnNamesParamNameCollisionAndNegativeRefusals() {
        PsiFile javaFile = myFixture.addFileToProject("demo/DialectEdgeMapper.java",
                "package demo;\n"
                        + "import java.io.IOException;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface DialectEdgeMapper {\n"
                        + "  List<User> findDynamicCte(@Param(\"status\") String status);\n"
                        + "  List<User> findQuotaLimits(@Param(\"minLimit\") int minLimit);\n"
                        + "  List<User> findJavaParamNameOffset(@Param(\"startRank\") int offset);\n"
                        + "  List<User> findPgTagged(@Param(\"status\") String status);\n"
                        + "  List<User> callProc(@Param(\"status\") String status);\n"
                        + "  List<User> selectIntoOutfile();\n"
                        + "  List<User> selectWithOption();\n"
                        + "  List<User> selectForJson();\n"
                        + "  List<User> selectDoubleSemi();\n"
                        + "  List<User> selectUnhoistableWith(@Param(\"flag\") boolean flag);\n"
                        + "  List<User> throwsChecked() throws IOException;\n"
                        + "  <T> List<T> genericMethod();\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/DialectEdgeMapper.xml",
                "<mapper namespace=\"demo.DialectEdgeMapper\">\n"
                        + "  <select id=\"findDynamicCte\" resultType=\"demo.User\">\n"
                        + "    WITH recent AS (\n"
                        + "      SELECT id, name FROM users\n"
                        + "      <where>\n"
                        + "        <if test=\"status != null\">AND status = #{status}</if>\n"
                        + "      </where>\n"
                        + "    )\n"
                        + "    SELECT id, name FROM recent ORDER BY id DESC\n"
                        + "  </select>\n"
                        + "  <select id=\"findQuotaLimits\" resultType=\"demo.User\">\n"
                        + "    SELECT id, limit, offset, max_rows AS limit FROM quotas WHERE limit &gt; #{minLimit} ORDER BY id\n"
                        + "  </select>\n"
                        + "  <select id=\"findJavaParamNameOffset\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users WHERE rank &gt; #{startRank}\n"
                        + "  </select>\n"
                        + "  <select id=\"findPgTagged\" resultType=\"demo.User\" databaseId=\"postgresql\">\n"
                        + "    SELECT id, name FROM users WHERE status = #{status}\n"
                        + "  </select>\n"
                        + "  <select id=\"callProc\" resultType=\"demo.User\" statementType=\"CALLABLE\">\n"
                        + "    {call get_users(#{status})}\n"
                        + "  </select>\n"
                        + "  <select id=\"selectIntoOutfile\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name INTO OUTFILE '/tmp/out.csv' FROM users\n"
                        + "  </select>\n"
                        + "  <select id=\"selectWithOption\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users OPTION (RECOMPILE)\n"
                        + "  </select>\n"
                        + "  <select id=\"selectForJson\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users FOR JSON PATH\n"
                        + "  </select>\n"
                        + "  <select id=\"selectDoubleSemi\" resultType=\"demo.User\">\n"
                        + "    SELECT id, name FROM users;;\n"
                        + "  </select>\n"
                        + "  <select id=\"selectUnhoistableWith\" resultType=\"demo.User\">\n"
                        + "    <if test=\"flag\">WITH c AS (SELECT id FROM users) SELECT id FROM c</if>\n"
                        + "  </select>\n"
                        + "  <select id=\"throwsChecked\" resultType=\"demo.User\">SELECT id FROM users</select>\n"
                        + "  <select id=\"genericMethod\" resultType=\"demo.User\">SELECT id FROM users</select>\n"
                        + "</mapper>\n");

        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);

        // 1. Dynamic XML inside WITH CTE on Oracle -> WITH hoisted cleanly outside ROWNUM wrapper AND outside COUNT(1)
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.ORACLE;
        openAt(javaFile, "findDynamicCte", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        String xml1 = xmlFile.getText();
        int ctePageStart = xml1.indexOf("id=\"findDynamicCtePage\"");
        int cteCountStart = xml1.indexOf("id=\"countFindDynamicCte\"");
        String ctePage = xml1.substring(ctePageStart, cteCountStart);
        String cteCount = xml1.substring(cteCountStart, xml1.indexOf("</select>", cteCountStart));
        String ctePageNorm = ctePage.replaceAll("\\s+", " ");
        int withIdx = ctePageNorm.indexOf("WITH recent AS");
        int oracleIdx = ctePageNorm.indexOf("SELECT * FROM (SELECT tmp_page_.*");
        assertTrue("Oracle CTE must stay outside ROWNUM wrapper: " + ctePage,
                withIdx >= 0 && oracleIdx > withIdx);
        assertTrue("Dynamic <if> inside CTE must be preserved: " + ctePage,
                ctePage.contains("<if test=\"status != null\">"));
        int cntWithIdx = cteCount.indexOf("WITH recent AS");
        int cntSelIdx = cteCount.indexOf("SELECT COUNT(1)");
        assertTrue("Count CTE must stay outside COUNT(1) wrapper: " + cteCount,
                cntWithIdx >= 0 && cntSelIdx > cntWithIdx);
        assertFalse("Outer ORDER BY should be stripped in dynamic CTE count: " + cteCount,
                cteCount.contains("ORDER BY"));

        // 2. Unqualified columns/aliases named limit/offset must NOT be falsely rejected as existing pagination
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
        openAt(javaFile, "findQuotaLimits", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("id=\"findQuotaLimitsPage\""));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("id=\"countFindQuotaLimits\""));

        // 3. Java parameter named 'offset' with @Param("startRank") must avoid duplicate Java parameter name via pageOffset/pageLimit
        openAt(javaFile, "findJavaParamNameOffset", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        String javaAfter = javaFile.getText();
        assertTrue("Must avoid duplicate Java parameter name 'offset': " + javaAfter,
                javaAfter.contains("findJavaParamNameOffsetPage(@Param(\"startRank\") int offset, @Param(\"pageOffset\") long pageOffset, @Param(\"pageLimit\") int pageLimit);"));
        assertFalse("Generated Java file must have zero syntax errors", PsiTreeUtil.hasErrorElements(javaFile));

        // 4. databaseId attribute propagated to generated page and count statements
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.POSTGRESQL;
        openAt(xmlFile, "id=\"findPgTagged\"", 5);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationXmlIntention.TEXT));
        String xmlAfterPg = xmlFile.getText();
        assertTrue(xmlAfterPg, xmlAfterPg.contains("id=\"findPgTaggedPage\" resultType=\"demo.User\" databaseId=\"postgresql\""));
        assertTrue(xmlAfterPg, xmlAfterPg.contains("id=\"countFindPgTagged\" resultType=\"java.lang.Long\" databaseId=\"postgresql\""));

        // 5. Complex dialect aggregates (JSONB_AGG) and PIVOT wrap safely in CountSqlBuilder
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT,
                CountSqlBuilder.build("SELECT jsonb_agg(name) FROM users").strategy);
        assertEquals(CountSqlBuilder.Strategy.WRAPPED_COUNT,
                CountSqlBuilder.build("SELECT * FROM sales PIVOT (SUM(amount) FOR qtr IN ('Q1', 'Q2'))").strategy);

        // 6. Negative cases: all unsafe/non-paginatable statements and method signatures must fail closed
        for (String badMethod : new String[]{
                "callProc", "selectIntoOutfile", "selectWithOption", "selectForJson",
                "selectDoubleSemi", "throwsChecked", "genericMethod"}) {
            openAt(javaFile, badMethod, 2);
            assertEmpty("Pagination must fail closed for " + badMethod,
                    myFixture.filterAvailableIntentions(GeneratePaginationJavaIntention.TEXT));
        }

        // Unhoistable <if>WITH ... SELECT ...</if> must fail closed on Oracle
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.ORACLE;
        openAt(javaFile, "selectUnhoistableWith", 2);
        assertEmpty("Oracle must refuse unhoistable WITH inside <if>",
                myFixture.filterAvailableIntentions(GeneratePaginationJavaIntention.TEXT));

        assertFalse(PsiTreeUtil.hasErrorElements(javaFile));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));
    }
}
