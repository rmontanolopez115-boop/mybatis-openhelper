package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.List;
import java.util.stream.Collectors;

public class UnusedMapperElementTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface ResultMap { String[] value(); }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Select { String[] value(); }");
        myFixture.addClass("package demo; public class User { private Long id; }");
        myFixture.enableInspections(new UnusedMapperElementInspection());
    }

    private List<String> unusedWarnings(PsiFile file) {
        myFixture.openFileInEditor(file.getVirtualFile());
        return myFixture.doHighlighting().stream()
                .filter(h -> h.getDescription() != null && h.getDescription().startsWith("Unused MyBatis "))
                .map(HighlightInfo::getDescription)
                .collect(Collectors.toList());
    }

    private void openAt(PsiFile file, String token, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + delta);
    }

    public void testDetectsAndSafelyDeletesUnusedStatementResultMapAndSql() {
        myFixture.addClass("package demo; public interface BaseMapper { User inheritedFind(); }");
        myFixture.addClass("package demo; public interface UserMapper extends BaseMapper {\n"
                + "  User findById(long id);\n"
                + "  User overloaded(int a);\n"
                + "  User overloaded(String b);\n"
                + "}\n");

        myFixture.addFileToProject("CommonSql.xml",
                "<mapper namespace='common.Sql'>\n"
                        + "  <sql id='sharedCols'>id, name</sql>\n"
                        + "  <sql id='orphanCommonSql'>unused</sql>\n"
                        + "</mapper>\n");

        PsiFile xml = myFixture.addFileToProject("UserMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <!-- keep comment -->\n"
                        + "  <resultMap id='baseMap' type='demo.User'/>\n"
                        + "  <resultMap id='usedMap' type='demo.User' extends='baseMap'/>\n"
                        + "  <resultMap id='nestedTarget' type='demo.User'/>\n"
                        + "  <resultMap id='commaMap' type='demo.User'>\n"
                        + "    <association property='id' resultMap='nestedTarget'/>\n"
                        + "  </resultMap>\n"
                        + "  <resultMap id='unusedMap' type='demo.User'/>\n"
                        + "  <sql id='usedSql'>id</sql>\n"
                        + "  <sql id='unusedSql'>unused_col</sql>\n"
                        + "  <select id='findById' resultMap='usedMap, commaMap'>\n"
                        + "    SELECT <include refid='usedSql'/>, <include refid='common.Sql.sharedCols'/> FROM users\n"
                        + "  </select>\n"
                        + "  <select id='inheritedFind'>SELECT 1</select>\n"
                        + "  <select id='overloaded'>SELECT 2</select>\n"
                        + "  <select id='orphanSelect'>SELECT 999</select>\n"
                        + "  <delete id='orphanDelete'>DELETE FROM users WHERE 1=0</delete>\n"
                        + "</mapper>\n");

        List<String> warnings = unusedWarnings(xml);
        assertEquals(4, warnings.size());
        assertTrue(warnings.contains("Unused MyBatis resultMap 'unusedMap'"));
        assertTrue(warnings.contains("Unused MyBatis sql fragment 'unusedSql'"));
        assertTrue(warnings.contains("Unused MyBatis statement 'orphanSelect'"));
        assertTrue(warnings.contains("Unused MyBatis statement 'orphanDelete'"));

        // Safe delete each unused element via registered quick fix.
        openAt(xml, "id='unusedMap'", 5);
        IntentionAction delMap = myFixture.findSingleIntention("Delete unused MyBatis resultMap");
        myFixture.launchAction(delMap);

        openAt(xml, "id='unusedSql'", 5);
        IntentionAction delSql = myFixture.findSingleIntention("Delete unused MyBatis sql fragment");
        myFixture.launchAction(delSql);

        openAt(xml, "id='orphanSelect'", 5);
        IntentionAction delStmt = myFixture.findSingleIntention("Delete unused MyBatis statement");
        myFixture.launchAction(delStmt);

        openAt(xml, "id='orphanDelete'", 5);
        myFixture.launchAction(myFixture.findSingleIntention("Delete unused MyBatis statement"));

        String after = xml.getText();
        assertFalse(after, after.contains("unusedMap"));
        assertFalse(after, after.contains("unusedSql"));
        assertFalse(after, after.contains("orphanSelect"));
        assertFalse(after, after.contains("orphanDelete"));
        // All used elements and comments remain untouched.
        assertTrue(after, after.contains("<!-- keep comment -->"));
        assertTrue(after, after.contains("id='baseMap'"));
        assertTrue(after, after.contains("id='usedMap'"));
        assertTrue(after, after.contains("id='findById'"));
        assertTrue(after, after.contains("id='inheritedFind'"));
        assertTrue(after, after.contains("id='overloaded'"));
        assertEmpty(unusedWarnings(xml));

        // CommonSql.xml: sharedCols is used cross-namespace, orphanCommonSql is flagged.
        PsiFile commonXml = myFixture.findFileInTempDir("CommonSql.xml") != null
                ? getPsiManager().findFile(myFixture.findFileInTempDir("CommonSql.xml")) : null;
        assertNotNull(commonXml);
        List<String> commonWarnings = unusedWarnings(commonXml);
        assertEquals(List.of("Unused MyBatis sql fragment 'orphanCommonSql'"), commonWarnings);
    }

    public void testProtectsJavaResultMapAnnotationSqlSessionStringAndDuplicateIds() {
        myFixture.addClass("package demo;\n"
                + "import org.apache.ibatis.annotations.ResultMap;\n"
                + "import org.apache.ibatis.annotations.Select;\n"
                + "public interface BaseAnnoMapper {\n"
                + "  @Select(\"SELECT * FROM u\")\n"
                + "  @ResultMap(\"inheritedAnnoMap\")\n"
                + "  User fromBase();\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "import org.apache.ibatis.annotations.ResultMap;\n"
                + "import org.apache.ibatis.annotations.Select;\n"
                + "public interface AnnoMapper extends BaseAnnoMapper {\n"
                + "  @Select(\"SELECT * FROM u\")\n"
                + "  @ResultMap({\"directAnnoMap\", \"other.Ns.qualifiedAnnoMap\"})\n"
                + "  User fromChild();\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "public class LegacyDao {\n"
                + "  public void run(Object sqlSession) {\n"
                + "    String stmt = \"demo.AnnoMapper.calledByString\";\n"
                + "  }\n"
                + "}\n");

        PsiFile xmlA = myFixture.addFileToProject("AnnoA.xml",
                "<mapper namespace='demo.AnnoMapper'>\n"
                        + "  <resultMap id='directAnnoMap' type='demo.User'/>\n"
                        + "  <resultMap id='inheritedAnnoMap' type='demo.User'/>\n"
                        + "  <resultMap id='dupMap' type='demo.User'/>\n"
                        + "  <sql id='dupSql'>id</sql>\n"
                        + "  <select id='calledByString' resultMap='dupMap'><include refid='dupSql'/></select>\n"
                        + "</mapper>\n");
        PsiFile xmlB = myFixture.addFileToProject("AnnoB.xml",
                "<mapper namespace='demo.AnnoMapper'>\n"
                        + "  <resultMap id='dupMap' type='demo.User'/>\n"
                        + "  <sql id='dupSql'>name</sql>\n"
                        + "</mapper>\n");
        PsiFile otherNs = myFixture.addFileToProject("OtherNs.xml",
                "<mapper namespace='other.Ns'>\n"
                        + "  <resultMap id='qualifiedAnnoMap' type='demo.User'/>\n"
                        + "  <select id='unknownInterfaceStmt'>SELECT 1</select>\n"
                        + "</mapper>\n");

        assertEmpty(unusedWarnings(xmlA));
        assertEmpty(unusedWarnings(xmlB));
        // Unresolved namespace 'other.Ns' fails closed for statement, and qualifiedAnnoMap is used by Java @ResultMap.
        assertEmpty(unusedWarnings(otherNs));
    }

    public void testFailsClosedOnDynamicIncludeDynamicResultMapAndCycles() {
        myFixture.addClass("package demo; public interface DynMapper { User find(); }");
        PsiFile xml = myFixture.addFileToProject("DynMapper.xml",
                "<mapper namespace='demo.DynMapper'>\n"
                        + "  <resultMap id='cycA' type='demo.User' extends='cycB'/>\n"
                        + "  <resultMap id='cycB' type='demo.User' extends='cycA'/>\n"
                        + "  <resultMap id='maybeUsedMap' type='demo.User'/>\n"
                        + "  <sql id='maybeUsedSql'>id</sql>\n"
                        + "  <select id='find' resultMap='${dynamicMap}'>\n"
                        + "    SELECT <include refid='${dynamicSql}'/> FROM users\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // Dynamic resultMap & dynamic include force conservative silence (no false unused warnings!).
        assertEmpty(unusedWarnings(xml));
    }
}
