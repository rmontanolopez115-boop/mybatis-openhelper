package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.codeInsight.template.TemplateActionContext;
import com.intellij.codeInsight.template.TemplateManager;
import com.intellij.codeInsight.template.impl.TemplateImpl;
import com.intellij.codeInsight.template.impl.TemplateSettings;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.psi.PsiFile;
import com.intellij.psi.codeStyle.CodeStyleManager;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.settings.MyBatisSettingsState;

public class TemplatesPaginationFormattingTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends java.lang.Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Select { String[] value(); }");
        myFixture.addClass("package org.apache.ibatis.session; public class RowBounds {}");
        myFixture.addClass("package demo; public class User { private Long id; private String name; }");
        myFixture.addClass("package demo; public class UserQuery { private String status; }");
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            MyBatisSettingsState state = MyBatisSettingsState.getInstance();
            state.paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
            state.formatSqlInMapperXml = true;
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

    public void testRegisteredLiveTemplatesContextAndExpansion() {
        TemplateSettings settings = TemplateSettings.getInstance();
        TemplateImpl cdata = settings.getTemplate("cdata", "MyBatis OpenHelper");
        TemplateImpl foreach = settings.getTemplate("foreach", "MyBatis OpenHelper");
        TemplateImpl inTpl = settings.getTemplate("in", "MyBatis OpenHelper");
        TemplateImpl collection = settings.getTemplate("collection", "MyBatis OpenHelper");
        assertNotNull("cdata template should be registered", cdata);
        assertNotNull("foreach template should be registered", foreach);
        assertNotNull("in template should be registered", inTpl);
        assertNotNull("collection template should be registered", collection);

        PsiFile mapperXml = myFixture.addFileToProject("TplMapper.xml",
                "<mapper namespace='demo.TplMapper'>\n"
                        + "  <resultMap id='rm' type='demo.User'>\n"
                        + "    \n"
                        + "  </resultMap>\n"
                        + "  <select id='find'>\n"
                        + "    SELECT * FROM users WHERE age <![CDATA[< 18]]> AND id \n"
                        + "  </select>\n"
                        + "</mapper>\n");
        PsiFile plainXml = myFixture.addFileToProject("Plain.xml",
                "<root><select id='x'>SELECT 1</select></root>");

        MyBatisTemplateContexts.SqlContext sqlCtx = new MyBatisTemplateContexts.SqlContext();
        MyBatisTemplateContexts.ResultMapContext rmCtx = new MyBatisTemplateContexts.ResultMapContext();

        int inSelectOffset = mapperXml.getText().indexOf("AND id ") + 7;
        int inCdataOffset = mapperXml.getText().indexOf("< 18") + 1;
        int inAttrOffset = mapperXml.getText().indexOf("id='find'") + 5;
        int inRmOffset = mapperXml.getText().indexOf("<resultMap id='rm' type='demo.User'>\n    ") + 41;
        int inPlainOffset = plainXml.getText().indexOf("SELECT 1") + 2;

        assertTrue(sqlCtx.isInContext(TemplateActionContext.expanding(mapperXml, inSelectOffset)));
        assertFalse(sqlCtx.isInContext(TemplateActionContext.expanding(mapperXml, inCdataOffset)));
        assertFalse(sqlCtx.isInContext(TemplateActionContext.expanding(mapperXml, inAttrOffset)));
        assertFalse(sqlCtx.isInContext(TemplateActionContext.expanding(mapperXml, inRmOffset)));
        assertFalse(sqlCtx.isInContext(TemplateActionContext.expanding(plainXml, inPlainOffset)));

        assertTrue(rmCtx.isInContext(TemplateActionContext.expanding(mapperXml, inRmOffset)));
        assertFalse(rmCtx.isInContext(TemplateActionContext.expanding(mapperXml, inSelectOffset)));
        assertFalse(rmCtx.isInContext(TemplateActionContext.expanding(plainXml, inPlainOffset)));

        // Expand 'foreach' template in editor via IDEA TemplateManager.
        myFixture.openFileInEditor(mapperXml.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(inSelectOffset);
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                TemplateManager.getInstance(getProject()).startTemplate(myFixture.getEditor(), foreach));
        String expanded = mapperXml.getText();
        assertTrue(expanded, expanded.contains("<foreach collection=\"list\" item=\"item\" open=\"(\" separator=\",\" close=\")\">"));
        assertTrue(expanded, expanded.contains("#{item}"));
    }

    public void testWrapWithCdataIntentionPositiveAndSafetyNegativeCases() {
        PsiFile xml = myFixture.addFileToProject("CdataMapper.xml",
                "<mapper namespace='demo.CdataMapper'>\n"
                        + "  <select id='q1'>\n"
                        + "    SELECT * FROM t WHERE a &lt; b AND c &gt; d\n"
                        + "  </select>\n"
                        + "  <select id='q2'>\n"
                        + "    SELECT * FROM t WHERE <![CDATA[x < 1]]>\n"
                        + "  </select>\n"
                        + "  <select id='q3'>\n"
                        + "    SELECT * FROM t WHERE a <if test='x != null'>AND b = 1</if>\n"
                        + "  </select>\n"
                        + "  <select id='q4'>SELECT ']]>' FROM dual</select>\n"
                        + "</mapper>\n");
        PsiFile plain = myFixture.addFileToProject("NotMapper.xml",
                "<project><select>a &lt; b</select></project>");

        // 1. Selection wrapping decodes &lt; and &gt; cleanly inside CDATA.
        myFixture.openFileInEditor(xml.getVirtualFile());
        int selStart = xml.getText().indexOf("a &lt; b");
        int selEnd = selStart + "a &lt; b AND c &gt; d".length();
        myFixture.getEditor().getSelectionModel().setSelection(selStart, selEnd);
        myFixture.getEditor().getCaretModel().moveToOffset(selStart + 2);
        IntentionAction wrapAction = myFixture.findSingleIntention(WrapWithCdataIntention.TEXT);
        myFixture.launchAction(wrapAction);
        assertTrue(xml.getText(), xml.getText().contains("<![CDATA[a < b AND c > d]]>"));

        // 2. Refuse when already inside CDATA.
        myFixture.getEditor().getSelectionModel().removeSelection();
        openAt(xml, "x < 1", 2);
        assertEmpty(myFixture.filterAvailableIntentions(WrapWithCdataIntention.TEXT));

        // 3. Refuse when selection crosses XML tag boundary (<if>).
        int crossStart = xml.getText().indexOf("WHERE a ");
        int crossEnd = xml.getText().indexOf("</if>") + 5;
        myFixture.getEditor().getSelectionModel().setSelection(crossStart, crossEnd);
        myFixture.getEditor().getCaretModel().moveToOffset(crossStart + 2);
        assertEmpty(myFixture.filterAvailableIntentions(WrapWithCdataIntention.TEXT));

        // 4. Refuse when text contains ']]>'.
        myFixture.getEditor().getSelectionModel().removeSelection();
        openAt(xml, "SELECT ']]>'", 2);
        assertEmpty(myFixture.filterAvailableIntentions(WrapWithCdataIntention.TEXT));

        // 5. Refuse in non-MyBatis XML.
        openAt(plain, "a &lt; b", 2);
        assertEmpty(myFixture.filterAvailableIntentions(WrapWithCdataIntention.TEXT));
    }

    public void testPaginationGenerationDialectsDynamicSqlAndCollisionAvoidance() {
        PsiFile javaFile = myFixture.addFileToProject("demo/PageMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface PageMapper {\n"
                        + "  List<User> findByStatus(@Param(\"status\") String status);\n"
                        + "  List<User> findWithOffset(@Param(\"offset\") int offset);\n"
                        + "  List<User> findStandard();\n"
                        + "  List<User> findAllOracle();\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/PageMapper.xml",
                "<mapper namespace='demo.PageMapper'>\n"
                        + "  <select id='findByStatus' resultType='demo.User'>\n"
                        + "    SELECT id, name FROM users\n"
                        + "    <where>\n"
                        + "      <if test='status != null'>AND status = #{status}</if>\n"
                        + "      AND age <![CDATA[>= 18]]>\n"
                        + "    </where>\n"
                        + "  </select>\n"
                        + "  <select id='findWithOffset' resultType='demo.User'>\n"
                        + "    SELECT id FROM users WHERE rank &gt; #{offset}\n"
                        + "  </select>\n"
                        + "  <select id='findStandard' resultType='demo.User'>\n"
                        + "    SELECT id FROM users ORDER BY id\n"
                        + "  </select>\n"
                        + "  <select id='findAllOracle' resultType='demo.User'>\n"
                        + "    SELECT id, name FROM users;\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // 1. MYSQL dialect from Java method.
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
        openAt(javaFile, "findByStatus", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));

        String javaAfter1 = javaFile.getText();
        assertTrue(javaAfter1, javaAfter1.contains("List<User> findByStatus(@Param(\"status\") String status);"));
        assertTrue(javaAfter1, javaAfter1.contains("List<User> findByStatusPage(@Param(\"status\") String status, @Param(\"offset\") long offset, @Param(\"limit\") int limit);"));
        assertTrue(javaAfter1, javaAfter1.contains("long countFindByStatus(@Param(\"status\") String status);"));

        String xmlAfter1 = xmlFile.getText();
        assertTrue(xmlAfter1, xmlAfter1.contains("id=\"findByStatusPage\""));
        assertTrue(xmlAfter1, xmlAfter1.contains("resultType=\"demo.User\""));
        assertTrue(xmlAfter1, xmlAfter1.contains("LIMIT #{offset}, #{limit}"));
        assertTrue(xmlAfter1, xmlAfter1.contains("<if test='status != null'>"));
        assertTrue(xmlAfter1, xmlAfter1.contains("<![CDATA[>= 18]]>"));
        assertTrue(xmlAfter1, xmlAfter1.contains("id=\"countFindByStatus\""));
        assertTrue(xmlAfter1, xmlAfter1.contains("resultType=\"java.lang.Long\""));
        assertTrue(xmlAfter1, xmlAfter1.contains("SELECT COUNT(1)"));
        assertTrue(xmlAfter1, xmlAfter1.contains("        ) tmp_count_"));

        // Second invocation declined because findByStatusPage / countFindByStatus now exist.
        openAt(javaFile, "findByStatus(", 2);
        assertEmpty(myFixture.filterAvailableIntentions(GeneratePaginationJavaIntention.TEXT));

        // 2. POSTGRESQL dialect from XML <select>, with existing @Param("offset") -> avoids collision via pageOffset/pageLimit!
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.POSTGRESQL;
        openAt(xmlFile, "id='findWithOffset'", 5);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationXmlIntention.TEXT));
        assertTrue(javaFile.getText(), javaFile.getText().contains("@Param(\"pageOffset\") long pageOffset, @Param(\"pageLimit\") int pageLimit"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("LIMIT #{pageLimit}\n        OFFSET #{pageOffset}"));

        // 3. SQL_STANDARD dialect.
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.SQL_STANDARD;
        openAt(javaFile, "findStandard", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("OFFSET #{offset} ROWS"));
        assertTrue(xmlFile.getText(), xmlFile.getText().contains("FETCH NEXT #{limit} ROWS ONLY"));

        // 4. ORACLE dialect strips trailing semicolon and emits valid escaped XML (&lt;=, &gt;).
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.ORACLE;
        openAt(javaFile, "findAllOracle", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        String oracleXml = xmlFile.getText();
        assertTrue(oracleXml, oracleXml.contains("ROWNUM &lt;= #{offset} + #{limit}"));
        assertTrue(oracleXml, oracleXml.contains("row_id_ &gt; #{offset}"));
        assertFalse(oracleXml, oracleXml.contains("FROM users;\n) tmp_page_"));
    }

    public void testPaginationRefusesUnsafeOrAmbiguousCases() {
        PsiFile base = myFixture.addFileToProject("demo/BasePageMapper.java",
                "package demo; import java.util.List; public interface BasePageMapper { List<User> inheritedList(); }");
        PsiFile mapper = myFixture.addFileToProject("demo/UnsafePageMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Select;\n"
                        + "import org.apache.ibatis.session.RowBounds;\n"
                        + "public interface UnsafePageMapper extends BasePageMapper {\n"
                        + "  List<User> singleUnannotated(UserQuery q);\n"
                        + "  User singleObjectReturn();\n"
                        + "  List<User> alreadyLimited();\n"
                        + "  List<User> withRowBounds(RowBounds rb);\n"
                        + "  @Select(\"SELECT * FROM users\") List<User> annotated();\n"
                        + "}\n");
        PsiFile xml = myFixture.addFileToProject("demo/UnsafePageMapper.xml",
                "<mapper namespace='demo.UnsafePageMapper'>\n"
                        + "  <select id='singleUnannotated' resultType='demo.User'>SELECT * FROM u WHERE status = #{status}</select>\n"
                        + "  <select id='singleObjectReturn' resultType='demo.User'>SELECT * FROM u</select>\n"
                        + "  <select id='alreadyLimited' resultType='demo.User'>SELECT * FROM u LIMIT 10</select>\n"
                        + "  <select id='withRowBounds' resultType='demo.User'>SELECT * FROM u</select>\n"
                        + "  <select id='inheritedList' resultType='demo.User'>SELECT * FROM u</select>\n"
                        + "</mapper>\n");

        for (String name : new String[]{"singleUnannotated", "singleObjectReturn", "alreadyLimited", "withRowBounds", "annotated"}) {
            openAt(mapper, name, 2);
            assertEmpty("Should decline pagination for " + name,
                    myFixture.filterAvailableIntentions(GeneratePaginationJavaIntention.TEXT));
        }
        // Inherited method invoked from child XML must not mutate BasePageMapper.
        openAt(xml, "id='inheritedList'", 5);
        assertEmpty(myFixture.filterAvailableIntentions(GeneratePaginationXmlIntention.TEXT));
        assertNotNull(base);
    }

    public void testMyBatisXmlFormattingPreservesLiteralsCdataDynamicSqlAndIsIdempotent() {
        PsiFile mapperXml = myFixture.addFileToProject("FormatMapper.xml",
                "<mapper namespace=\"demo.FormatMapper\">\n"
                        + "<resultMap id=\"userMap\" type=\"demo.User\">\n"
                        + "<id property=\"id\" column=\"id\"/>\n"
                        + "</resultMap>\n"
                        + "<!-- query users -->\n"
                        + "<select id=\"findUsers\" resultMap=\"userMap\">\n"
                        + "SELECT   u.id, u.name, 'SELECT   FROM   WHERE' AS literal_col FROM users u LEFT JOIN orders o ON u.id = o.user_id WHERE u.status = #{user.status, jdbcType=VARCHAR} AND u.age &lt; 30\n"
                        + "<if test=\"name != null\">AND u.name = #{name} /* keep   block   comment */</if>\n"
                        + "<![CDATA[  AND u.score >= 10   AND   u.score <= 99  ]]>\n"
                        + "ORDER BY ${orderCol} LIMIT 20\n"
                        + "</select>\n"
                        + "<sql id=\"cols\">SELECT id, name FROM users</sql>\n"
                        + "</mapper>\n");

        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            CodeStyleManager.getInstance(getProject()).reformat(mapperXml);
        });

        String formattedOnce = mapperXml.getText();
        // Top-level elements separated by blank line, while leading comment stays attached to <select>.
        assertTrue(formattedOnce, formattedOnce.contains("</resultMap>\n\n    <!-- query users -->\n    <select"));
        assertTrue(formattedOnce, formattedOnce.contains("</select>\n\n    <sql id=\"cols\">"));
        // SQL clauses broken cleanly onto separate indented lines.
        assertTrue(formattedOnce, formattedOnce.contains("\n        FROM users u\n        LEFT JOIN orders o"));
        assertTrue(formattedOnce, formattedOnce.contains("\n        WHERE u.status = #{user.status, jdbcType=VARCHAR} AND u.age &lt; 30"));
        assertTrue(formattedOnce, formattedOnce.contains("\n        ORDER BY ${orderCol}\n        LIMIT 20"));
        // Literals (not split across clauses), block comments, placeholders, entities, and CDATA preserved intact!
        assertTrue(formattedOnce, formattedOnce.contains("'SELECT   FROM   WHERE'"));
        assertTrue(formattedOnce, formattedOnce.contains("/* keep   block   comment */"));
        assertTrue(formattedOnce, formattedOnce.contains("<![CDATA[  AND u.score >= 10   AND   u.score <= 99  ]]>"));

        // Idempotent: second reformat produces identical output.
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            CodeStyleManager.getInstance(getProject()).reformat(mapperXml);
        });
        assertEquals(formattedOnce, mapperXml.getText());

        // Non-MyBatis XML is NOT SQL-reformatted.
        PsiFile nonMapper = myFixture.addFileToProject("NonMapper.xml",
                "<root>\n    <select>SELECT a FROM b WHERE c = 1</select>\n</root>\n");
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            CodeStyleManager.getInstance(getProject()).reformat(nonMapper);
        });
        assertTrue(nonMapper.getText(), nonMapper.getText().contains("SELECT a FROM b WHERE c = 1"));

        // Unbalanced quote in SQL fails closed without corrupting content.
        PsiFile brokenSql = myFixture.addFileToProject("BrokenSql.xml",
                "<mapper namespace=\"demo.Broken\">\n    <select id=\"q\">SELECT 'unterminated FROM t WHERE a = 1</select>\n</mapper>\n");
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            CodeStyleManager.getInstance(getProject()).reformat(brokenSql);
        });
        assertTrue(brokenSql.getText(), brokenSql.getText().contains("SELECT 'unterminated FROM t WHERE a = 1"));

        // Disabling formatSqlInMapperXml skips SQL clause splitting.
        MyBatisSettingsState.getInstance().formatSqlInMapperXml = false;
        PsiFile noSqlFmt = myFixture.addFileToProject("NoSqlFmt.xml",
                "<mapper namespace=\"demo.NoSqlFmt\">\n    <select id=\"q\">SELECT a FROM b WHERE c = 1</select>\n</mapper>\n");
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            CodeStyleManager.getInstance(getProject()).reformat(noSqlFmt);
        });
        assertTrue(noSqlFmt.getText(), noSqlFmt.getText().contains("SELECT a FROM b WHERE c = 1"));
    }
}
