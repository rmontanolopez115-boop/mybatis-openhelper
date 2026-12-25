package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.psi.JavaPsiFacade;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.codeStyle.CodeStyleManager;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.codegen.CodegenSupport;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;
import org.mybatis.openhelper.settings.MyBatisSettingsState;

import java.util.List;

/**
 * Regression tests: no formatting / generation / preview path may alter consecutive spaces inside
 * SQL quotes, comments or placeholders of pre-existing mapper content, and unsafe SQL is left untouched.
 */
public class SqlSpacePreservationTest extends LightJavaCodeInsightFixtureTestCase {
    private static final String SINGLE = "'a  b   c'";
    private static final String DOUBLE = "\"d   e\"";
    private static final String BACKTICK = "`f  g`";
    private static final String PLACEHOLDER = "#{v,   jdbcType=VARCHAR}";
    private static final String LINE_COMMENT = "-- note  two   spaces";
    private static final String BLOCK_COMMENT = "/* blk   comment */";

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
        myFixture.addClass("package demo; public class User { private Long id; private String name; }");
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            SafeChangeApplier.setTestDecision(getProject(), null);
            MyBatisSettingsState state = MyBatisSettingsState.getInstance();
            state.formatSqlInMapperXml = true;
            state.paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
        } finally {
            super.tearDown();
        }
    }

    private static String statementBody() {
        return "SELECT   id,   name FROM users WHERE a = " + SINGLE + " AND b = " + DOUBLE
                + " AND " + BACKTICK + " = 1 AND c = " + PLACEHOLDER + " " + BLOCK_COMMENT + "\n"
                + "  " + LINE_COMMENT + "\n"
                + "  AND z = 1";
    }

    private static String mapperXml(String ns) {
        return "<mapper namespace=\"" + ns + "\">\n"
                + "<select id=\"plain\" resultType=\"demo.User\">\n" + statementBody() + "\n</select>\n"
                + "<select id=\"dyn\" resultType=\"demo.User\">\n"
                + "SELECT * FROM t WHERE 1 = 1\n"
                + "<if test=\"x != null\">AND p = 'in  if'</if>\n"
                + "<foreach collection=\"ids\" item=\"i\" open=\"(\" close=\")\" separator=\",\">'f  e' || #{i}</foreach>\n"
                + "</select>\n"
                + "<sql id=\"frag\">name = 'frag   lit'</sql>\n"
                + "</mapper>\n";
    }

    private static void assertAllProtectedPresent(String text) {
        for (String token : List.of(SINGLE, DOUBLE, BACKTICK, PLACEHOLDER, LINE_COMMENT, BLOCK_COMMENT,
                "'in  if'", "'f  e'", "'frag   lit'")) {
            assertTrue("Lost exact token <" + token + "> in:\n" + text, text.contains(token));
        }
    }

    private void reformat(PsiFile file) {
        WriteCommandAction.runWriteCommandAction(getProject(), (Runnable) () ->
                CodeStyleManager.getInstance(getProject()).reformat(file));
    }

    public void testReformatFileKeepsEveryQuoteCommentAndPlaceholderVerbatimWithAndWithoutSqlFormatting() {
        int n = 0;
        for (boolean formatSql : new boolean[]{true, false}) {
            MyBatisSettingsState.getInstance().formatSqlInMapperXml = formatSql;
            PsiFile file = myFixture.addFileToProject("Sp" + (n++) + "Mapper.xml", mapperXml("demo.Sp" + n));
            reformat(file);
            assertAllProtectedPresent(file.getText());
            // Idempotent: second reformat is a fixpoint and still preserves all tokens.
            String once = file.getText();
            reformat(file);
            assertEquals(once, file.getText());
            assertAllProtectedPresent(file.getText());
        }
    }

    public void testReformatTextRangeOnlyTouchesRequestedStatement() {
        PsiFile file = myFixture.addFileToProject("RangeMapper.xml", mapperXml("demo.RangeMapper"));
        String before = file.getText();
        int dynStart = before.indexOf("<select id=\"dyn\"");
        int dynEnd = before.indexOf("</select>", dynStart) + "</select>".length();
        String plainBefore = before.substring(before.indexOf("<select id=\"plain\""),
                before.indexOf("</select>") + "</select>".length());

        WriteCommandAction.runWriteCommandAction(getProject(),
                () -> CodeStyleManager.getInstance(getProject()).reformatText(file, dynStart, dynEnd));
        String after = file.getText();
        assertTrue(after, after.contains(plainBefore));
        assertAllProtectedPresent(after);
        assertTrue(after, after.contains("<sql id=\"frag\">name = 'frag   lit'</sql>"));
    }

    public void testUnsafeSqlIsLeftExactlyAsWrittenIncludingDoubleSpaces() {
        MyBatisSettingsState.getInstance().formatSqlInMapperXml = true;
        String unterminated = "SELECT   'un  terminated   FROM t WHERE a = 1";
        String escapedQuotes = "SELECT   &apos;esc  aped&apos;   FROM t";
        String unclosedComment = "SELECT   1 /* open  comment   FROM t";
        String badPlaceholder = "SELECT   #{unclosed  ,   x FROM t";
        PsiFile file = myFixture.addFileToProject("UnsafeMapper.xml",
                "<mapper namespace=\"demo.UnsafeMapper\">\n"
                        + "<select id=\"q1\">" + unterminated + "</select>\n"
                        + "<select id=\"q2\">" + escapedQuotes + "</select>\n"
                        + "<select id=\"q3\">" + unclosedComment + "</select>\n"
                        + "<select id=\"q4\">" + badPlaceholder + "</select>\n"
                        + "</mapper>\n");
        reformat(file);
        String after = file.getText();
        for (String raw : List.of(unterminated, escapedQuotes, unclosedComment, badPlaceholder)) {
            assertTrue("Unsafe SQL was altered; missing <" + raw + "> in:\n" + after, after.contains(raw));
        }
    }

    public void testNonMapperAndSyntaxBrokenXmlAreNotSqlReformatted() {
        PsiFile plain = myFixture.addFileToProject("Plain.xml",
                "<root>\n<select>SELECT   a   FROM b WHERE c = 'x  y'</select>\n</root>\n");
        reformat(plain);
        // Generic (non-MyBatis) XML is outside our scope: IDEA's own XML formatter may normalise text
        // whitespace there, but our MyBatis SQL clause splitting must never run.
        assertTrue(plain.getText(), plain.getText().matches("(?s).*<select>SELECT\\s+a\\s+FROM b WHERE c = 'x\\s+y'</select>.*"));

        PsiFile broken = myFixture.addFileToProject("BrokenMapper.xml",
                "<mapper namespace=\"demo.B\">\n<select id=\"q\">SELECT   'a  b' FROM t</select>\n<select id=\"r\">\n</mapper>\n");
        reformat(broken);
        assertTrue(broken.getText(), broken.getText().contains("'a  b'"));
    }

    public void testSafeReformatXmlTagKeepsLiteralsAndLeavesSiblingsUntouched() {
        PsiFile file = myFixture.addFileToProject("TagMapper.xml", mapperXml("demo.TagMapper"));
        XmlTag root = ((XmlFile) file).getRootTag();
        assertNotNull(root);
        String siblingBefore = root.findSubTags("sql")[0].getText();
        String plainBefore = root.findSubTags("select")[0].getText();
        XmlTag[] added = new XmlTag[1];
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            XmlTag raw = com.intellij.psi.XmlElementFactory.getInstance(getProject()).createTagFromText(
                    "<select id=\"added\" resultType=\"demo.User\">\n" + statementBody() + "\n</select>",
                    com.intellij.lang.xml.XMLLanguage.INSTANCE);
            XmlTag tag = (XmlTag) root.addSubTag(raw, false);
            added[0] = MapperXmlSupport.safeReformatXmlTag(getProject(), tag);
        });
        assertNotNull(added[0]);
        String addedText = added[0].getText();
        for (String token : List.of(SINGLE, DOUBLE, BACKTICK, PLACEHOLDER, LINE_COMMENT, BLOCK_COMMENT)) {
            assertTrue(token + " lost in:\n" + addedText, addedText.contains(token));
        }
        assertEquals(siblingBefore, root.findSubTags("sql")[0].getText());
        assertEquals(plainBefore, root.findSubTags("select")[0].getText());
    }

    public void testGeneratedXmlAppendPreviewKeepsExistingAndNewLiterals() {
        PsiFile file = myFixture.addFileToProject("AppendMapper.xml", mapperXml("demo.AppendMapper"));
        XmlTag root = ((XmlFile) file).getRootTag();
        assertNotNull(root);
        String preview = CodegenSupport.previewXmlAppendTags(root, List.of(
                "<select id=\"gen\" resultType=\"demo.User\">\n" + statementBody() + "\n</select>"));
        assertNotNull(preview);
        // Pre-existing text is a verbatim prefix part of the preview.
        String original = file.getText();
        assertTrue(preview, preview.contains(original.substring(0, original.indexOf("</mapper>"))));
        int genIdx = preview.indexOf("id=\"gen\"");
        assertTrue(preview, genIdx > 0);
        String generated = preview.substring(genIdx);
        for (String token : List.of(SINGLE, DOUBLE, BACKTICK, PLACEHOLDER, LINE_COMMENT, BLOCK_COMMENT)) {
            assertTrue(token + " lost in generated tag:\n" + generated, generated.contains(token));
        }
        // The real file is not mutated by a preview.
        assertEquals(original, file.getText());
    }

    public void testPaginationPlanAndApplyKeepExistingAndCopiedLiteralsInXmlAndJavaAnnotations() {
        PsiFile javaFile = myFixture.addFileToProject("demo/SpaceMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "import org.apache.ibatis.annotations.Select;\n"
                        + "public interface SpaceMapper {\n"
                        + "  List<User> findByName(@Param(\"name\") String name);\n"
                        + "  @Select(\"SELECT  id   FROM  users WHERE n = 'q  q'\")\n"
                        + "  List<User> annotated();\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/SpaceMapper.xml",
                "<mapper namespace=\"demo.SpaceMapper\">\n"
                        + "  <select id=\"findByName\" resultType=\"demo.User\">\n"
                        + "    SELECT   id, name FROM users WHERE name = " + SINGLE + " AND x = " + DOUBLE
                        + " AND y = #{name}   " + BLOCK_COMMENT + "\n"
                        + "  </select>\n"
                        + "  <select id=\"other\" resultType=\"demo.User\">SELECT   1   FROM   dual WHERE a = 'k   k'</select>\n"
                        + "</mapper>\n");
        String xmlBefore = xmlFile.getText();
        String javaBefore = javaFile.getText();

        for (MyBatisSettingsState.PaginationDialect dialect : MyBatisSettingsState.PaginationDialect.values()) {
            MyBatisSettingsState.getInstance().paginationDialect = dialect;
            PsiClass mapper = JavaPsiFacade.getInstance(getProject())
                    .findClass("demo.SpaceMapper", GlobalSearchScope.projectScope(getProject()));
            assertNotNull(mapper);
            PsiMethod method = mapper.findMethodsByName("findByName", false)[0];
            GenerationPlan plan = PaginationGenerator.planFromMethod(method);
            assertNotNull(plan);
            assertTrue(dialect + ": " + plan.refusalReason, plan.isApplicable());
            boolean sawXml = false;
            boolean sawJava = false;
            for (GenerationPlan.FileChange change : plan.changes) {
                String after = change.afterContent;
                if (change.displayPath.endsWith(".xml")) {
                    sawXml = true;
                    // Original statement preserved verbatim.
                    assertTrue(dialect + "\n" + after, after.contains(xmlBefore.substring(
                            xmlBefore.indexOf("<select id=\"findByName\""), xmlBefore.indexOf("</select>") + 9)));
                    assertTrue(after, after.contains("SELECT   1   FROM   dual WHERE a = 'k   k'"));
                    // Copied SQL inside the generated page/count statements keeps exact literals as well.
                    int pageIdx = after.indexOf("id=\"findByNamePage\"");
                    assertTrue(dialect + "\n" + after, pageIdx > 0);
                    String generated = after.substring(pageIdx);
                    for (String token : List.of(SINGLE, DOUBLE, BLOCK_COMMENT)) {
                        assertTrue(dialect + " lost " + token + " in generated:\n" + generated,
                                generated.contains(token));
                    }
                    int countIdx = after.indexOf("id=\"countFindByName\"");
                    assertTrue(dialect + "\n" + after, countIdx > 0);
                    String countTag = after.substring(countIdx);
                    assertTrue(countTag, countTag.contains(SINGLE) && countTag.contains(DOUBLE));
                } else {
                    sawJava = true;
                    assertTrue(after, after.contains("@Select(\"SELECT  id   FROM  users WHERE n = 'q  q'\")"));
                }
            }
            assertTrue(sawXml && sawJava);
        }

        // Real apply: existing literals survive on disk, and previews alone never mutate files.
        assertEquals(xmlBefore, xmlFile.getText());
        assertEquals(javaBefore, javaFile.getText());
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
        myFixture.openFileInEditor(javaFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(javaFile.getText().indexOf("findByName") + 2);
        IntentionAction action = myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT);
        myFixture.launchAction(action);
        String xmlAfter = xmlFile.getText();
        assertTrue(xmlAfter, xmlAfter.contains("id=\"findByNamePage\""));
        assertTrue(xmlAfter, xmlAfter.contains("SELECT   1   FROM   dual WHERE a = 'k   k'"));
        int orig = xmlAfter.indexOf("<select id=\"findByName\"");
        String origTag = xmlAfter.substring(orig, xmlAfter.indexOf("</select>", orig) + 9);
        assertEquals(xmlBefore.substring(xmlBefore.indexOf("<select id=\"findByName\""),
                xmlBefore.indexOf("</select>") + 9), origTag);
        assertTrue(javaFile.getText(), javaFile.getText()
                .contains("@Select(\"SELECT  id   FROM  users WHERE n = 'q  q'\")"));
    }

    public void testCreateMissingStatementDoesNotReformatOrAlterExistingSql() {
        PsiFile javaFile = myFixture.addFileToProject("demo/CovMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "public interface CovMapper {\n"
                        + "  List<User> existing();\n"
                        + "  List<User> brandNew();\n"
                        + "}\n");
        PsiFile xml = myFixture.addFileToProject("demo/CovMapper.xml",
                "<mapper namespace=\"demo.CovMapper\">\n"
                        + "<select id=\"existing\" resultType=\"demo.User\">\n" + statementBody() + "\n</select>\n"
                        + "</mapper>\n");
        String before = xml.getText();
        PsiClass cls = JavaPsiFacade.getInstance(getProject())
                .findClass("demo.CovMapper", GlobalSearchScope.projectScope(getProject()));
        assertNotNull(cls);
        PsiMethod method = cls.findMethodsByName("brandNew", false)[0];
        XmlTag[] created = new XmlTag[1];
        WriteCommandAction.runWriteCommandAction(getProject(), (Runnable) () -> {
            created[0] = MapperCoverage.createStatement(method);
        });
        assertNotNull(created[0]);
        String after = xml.getText();
        assertTrue(after, after.contains("id=\"brandNew\""));
        assertTrue(after, after.contains(before.substring(before.indexOf("<select id=\"existing\""),
                before.indexOf("</select>") + 9)));
        assertNotNull(javaFile);
    }

    public void testResultMapPropertyInsertionLeavesSiblingStatementSqlUntouched() {
        myFixture.addClass("package demo; public class Wide { private Long id; private String label; private String extra; }");
        PsiFile xml = myFixture.addFileToProject("WideMapper.xml",
                "<mapper namespace=\"demo.WideMapper\">\n"
                        + "<resultMap id=\"wideMap\" type=\"demo.Wide\">\n"
                        + "<id property=\"id\" column=\"id\"/>\n"
                        + "</resultMap>\n"
                        + "<select id=\"q\" resultMap=\"wideMap\">\n" + statementBody() + "\n</select>\n"
                        + "</mapper>\n");
        String before = xml.getText();
        String selectBefore = before.substring(before.indexOf("<select id=\"q\""),
                before.indexOf("</select>") + 9);
        myFixture.openFileInEditor(xml.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(before.indexOf("<resultMap id") + 3);
        myFixture.launchAction(myFixture.findSingleIntention(GenerateResultMapPropertiesIntention.TEXT));
        String after = xml.getText();
        assertTrue(after, after.contains("property=\"label\""));
        assertTrue(after, after.contains(selectBefore));
    }
}
