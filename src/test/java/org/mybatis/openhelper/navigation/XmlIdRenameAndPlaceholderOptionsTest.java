package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.psi.PsiFile;
import com.intellij.refactoring.BaseRefactoringProcessor;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.*;

public class XmlIdRenameAndPlaceholderOptionsTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface ResultMap { String[] value(); }");
        myFixture.addClass("package demo; public class User { public Long id; public String name; }");
    }

    private void renameAt(PsiFile file, String marker, int delta, String newName) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(marker);
        assertTrue("Marker not found: " + marker, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + delta);
        myFixture.renameElementAtCaret(newName);
    }

    public void testResultMapAndSqlIdRenameAcrossFilesNestedCommaListAndJavaAnnotation() {
        PsiFile userMapperJava = myFixture.addFileToProject("demo/UserMapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.ResultMap;\n"
                        + "public interface UserMapper {\n"
                        + "    @ResultMap(\"BaseMap\")\n"
                        + "    User findOne();\n"
                        + "    @ResultMap({\"demo.UserMapper.BaseMap\", \"ExtraMap\"})\n"
                        + "    User findTwo();\n"
                        + "}\n");
        myFixture.addClass("package demo; public interface OrderMapper { void list(); }");

        PsiFile userXml = myFixture.addFileToProject("UserMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <sql id='BaseCols'>id, name</sql>\n"
                        + "  <resultMap id='BaseMap' type='demo.User'><id property='id' column='id'/></resultMap>\n"
                        + "  <resultMap id='ExtraMap' type='demo.User'/>\n"
                        + "  <resultMap id='DetailMap' type='demo.User' extends='BaseMap'>\n"
                        + "    <association property='parent' resultMap='BaseMap'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='findOne' resultMap='BaseMap, ExtraMap'>SELECT <include refid='BaseCols'/> FROM users</select>\n"
                        + "</mapper>\n");

        PsiFile orderXml = myFixture.addFileToProject("OrderMapper.xml",
                "<mapper namespace='demo.OrderMapper'>\n"
                        + "  <select id='list' resultMap='demo.UserMapper.BaseMap'>SELECT <include refid='demo.UserMapper.BaseCols'/> FROM orders</select>\n"
                        + "</mapper>\n");

        // Rename <resultMap id='BaseMap'> -> UserSummaryMap
        renameAt(userXml, "id='BaseMap'", 5, "UserSummaryMap");

        String uText = userXml.getText();
        assertTrue(uText.contains("<resultMap id='UserSummaryMap'"));
        assertTrue(uText.contains("extends='UserSummaryMap'"));
        assertTrue(uText.contains("association property='parent' resultMap='UserSummaryMap'"));
        assertTrue(uText.contains("resultMap='UserSummaryMap, ExtraMap'"));
        assertTrue("Cross-namespace resultMap reference must keep namespace prefix",
                orderXml.getText().contains("resultMap='demo.UserMapper.UserSummaryMap'"));
        assertTrue("Java @ResultMap unqualified literal must update",
                userMapperJava.getText().contains("@ResultMap(\"UserSummaryMap\")"));
        assertTrue("Java @ResultMap qualified literal must update",
                userMapperJava.getText().contains("\"demo.UserMapper.UserSummaryMap\""));

        // Rename <sql id='BaseCols'> -> UserColumns (initiated from reference!)
        renameAt(userXml, "refid='BaseCols'", 8, "UserColumns");
        assertTrue(userXml.getText().contains("<sql id='UserColumns'>"));
        assertTrue(userXml.getText().contains("<include refid='UserColumns'/>"));
        assertTrue(orderXml.getText().contains("<include refid='demo.UserMapper.UserColumns'/>"));
    }

    public void testXmlIdRenameRefusesCollisionDuplicateAndDynamicRefs() {
        myFixture.addClass("package demo; public interface SafeMapper { void find(); }");

        // 1. Destination name collision
        PsiFile collisionXml = myFixture.addFileToProject("CollisionMapper.xml",
                "<mapper namespace='demo.SafeMapper'>\n"
                        + "  <resultMap id='MapA' type='demo.User'/>\n"
                        + "  <resultMap id='MapB' type='demo.User'/>\n"
                        + "</mapper>\n");
        try {
            renameAt(collisionXml, "id='MapA'", 5, "MapB");
            fail("Expected conflict when renaming to existing resultMap id");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException expected) {
            assertTrue(expected.getMessage().contains("already defines"));
        }
        assertTrue(collisionXml.getText().contains("id='MapA'"));

        // 2. Duplicate definitions -> fail closed
        PsiFile dupXml = myFixture.addFileToProject("DupMapper.xml",
                "<mapper namespace='demo.DupMapper'>\n"
                        + "  <sql id='DupCols'>a</sql>\n"
                        + "  <sql id='DupCols'>b</sql>\n"
                        + "</mapper>\n");
        try {
            renameAt(dupXml, "id='DupCols'", 5, "RenamedCols");
            fail("Expected conflict when duplicate definitions exist");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException expected) {
            assertTrue(expected.getMessage().contains("duplicate"));
        }

        // 3. Dynamic ${...} ref in same namespace -> fail closed
        PsiFile dynXml = myFixture.addFileToProject("DynMapper.xml",
                "<mapper namespace='demo.DynMapper'>\n"
                        + "  <sql id='StaticCols'>a</sql>\n"
                        + "  <select id='s'>SELECT <include refid='${dynamicRef}'/> FROM t</select>\n"
                        + "</mapper>\n");
        try {
            renameAt(dynXml, "id='StaticCols'", 5, "NewCols");
            fail("Expected conflict when dynamic ${...} references exist in namespace");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException expected) {
            assertTrue(expected.getMessage().contains("dynamic"));
        }
    }

    public void testPlaceholderOptionAttributesAndJdbcTypeCompletion() {
        myFixture.addClass("package demo; import org.apache.ibatis.annotations.Param; "
                + "public interface OptMapper { void find(@Param(\"id\") Long id); }");

        // 1. Option keys after comma
        Set<String> keys = complete("Opt1.xml",
                "<mapper namespace='demo.OptMapper'><select id='find'>SELECT * FROM t WHERE id = #{id, <caret>}</select></mapper>");
        assertTrue(keys.contains("jdbcType="));
        assertTrue(keys.contains("javaType="));
        assertTrue(keys.contains("typeHandler="));
        assertTrue(keys.contains("mode="));
        assertTrue(keys.contains("numericScale="));

        // 2. Already-used option key excluded
        Set<String> remaining = complete("Opt2.xml",
                "<mapper namespace='demo.OptMapper'><select id='find'>SELECT * FROM t WHERE id = #{id, jdbcType=BIGINT, <caret>}</select></mapper>");
        assertFalse("Used option jdbcType should not be duplicated", remaining.contains("jdbcType="));
        assertTrue(remaining.contains("typeHandler="));

        // 3. JdbcType values after jdbcType=
        Set<String> jdbcTypes = complete("Opt3.xml",
                "<mapper namespace='demo.OptMapper'><select id='find'>SELECT * FROM t WHERE id = #{id, jdbcType=<caret>}</select></mapper>");
        assertTrue(jdbcTypes.contains("VARCHAR"));
        assertTrue(jdbcTypes.contains("BIGINT"));
        assertTrue(jdbcTypes.contains("TIMESTAMP"));

        // 4. Mode values after mode=
        Set<String> modes = complete("Opt4.xml",
                "<mapper namespace='demo.OptMapper'><select id='find'>SELECT * FROM t WHERE id = #{id, mode=<caret>}</select></mapper>");
        assertTrue(modes.contains("IN"));
        assertTrue(modes.contains("OUT"));
        assertTrue(modes.contains("INOUT"));

        // 5. Non-mapper XML stays silent
        Set<String> nonMapper = complete("Other.xml",
                "<other><select id='find'>#{id, jdbcType=<caret>}</select></other>");
        assertFalse(nonMapper.contains("VARCHAR"));
    }

    private Set<String> complete(String fileName, String content) {
        myFixture.configureByText(fileName, content);
        LookupElement[] items = myFixture.completeBasic();
        Set<String> out = new LinkedHashSet<>();
        if (items != null) {
            for (LookupElement item : items) out.add(item.getLookupString());
        }
        return out;
    }
}
