package org.mybatis.openhelper.sql;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.documentation.DocumentationManager;
import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.codeInspection.LocalInspectionEP;
import com.intellij.lang.documentation.DocumentationProvider;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.List;
import java.util.stream.Collectors;

/**
 * End-to-end IDEA 2021.1 fixture tests for independent SQL analysis, dynamic SQL expansion
 * ({@code <include>}, {@code <where>}, {@code <set>}, {@code <trim>}, {@code <if>},
 * {@code <choose>}, {@code <foreach>}, {@code <bind>}), preview intention &amp; quick docs,
 * and dangerous SQL checks.
 */
public class SqlAnalysisAndDynamicPreviewTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package demo; public class User { public Long id; public String userName; }");
        myFixture.addClass("package demo; public interface UserMapper {}");
        myFixture.enableInspections(new MyBatisSqlInspection());
    }

    private List<String> sqlWarnings(PsiFile file) {
        myFixture.openFileInEditor(file.getVirtualFile());
        return myFixture.doHighlighting().stream()
                .map(HighlightInfo::getDescription)
                .filter(d -> d != null && !d.isEmpty())
                .collect(Collectors.toList());
    }

    private void openAt(PsiFile file, String token, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + delta);
    }

    public void testRegisteredExtensionAndDynamicSqlPreviewIntentionAndQuickDoc() {
        boolean registered = LocalInspectionEP.LOCAL_INSPECTION.getExtensionList().stream()
                .anyMatch(ep -> MyBatisSqlInspection.SHORT_NAME.equals(ep.shortName));
        assertTrue("MyBatisSqlInspection must be registered in plugin.xml", registered);

        myFixture.addFileToProject("CommonSql.xml",
                "<mapper namespace='common.Sql'>\n"
                        + "  <sql id='baseCols'>${alias}.id, ${alias}.user_name</sql>\n"
                        + "</mapper>\n");

        PsiFile xml = myFixture.addFileToProject("UserMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <sql id='tenantFilter'>AND u.tenant_id = #{tenantId}</sql>\n"
                        + "  <select id='searchUsers' resultType='demo.User'>\n"
                        + "    SELECT <include refid='common.Sql.baseCols'><property name='alias' value='u'/></include>\n"
                        + "    FROM users u\n"
                        + "    <where>\n"
                        + "      <include refid='tenantFilter'/>\n"
                        + "      <if test='name != null'>AND u.user_name = #{name}</if>\n"
                        + "      <if test='minAge != null'><![CDATA[AND u.age >= #{minAge}]]></if>\n"
                        + "      <if test='maxAge != null'>AND u.age &lt;= #{maxAge}</if>\n"
                        + "      <if test='ids != null'>AND u.id IN <foreach collection='ids' item='id' open='(' close=')' separator=','>#{id}</foreach></if>\n"
                        + "    </where>\n"
                        + "  </select>\n"
                        + "  <update id='patchUser'>\n"
                        + "    UPDATE users\n"
                        + "    <set>\n"
                        + "      <if test='name != null'>user_name = #{name},</if>\n"
                        + "      updated_at = NOW(),\n"
                        + "    </set>\n"
                        + "    <trim prefix='WHERE' prefixOverrides='AND |OR '>\n"
                        + "      AND id = #{id}\n"
                        + "    </trim>\n"
                        + "  </update>\n"
                        + "</mapper>\n");

        // No false positives on valid dynamic SQL
        assertEmpty(sqlWarnings(xml));

        // 1. Trigger registered Preview Intention on <select>
        openAt(xml, "id='searchUsers'", 5);
        IntentionAction previewAction = myFixture.findSingleIntention("Preview expanded MyBatis SQL");
        myFixture.launchAction(previewAction);
        String preview = MyBatisSqlPreviewIntention.getLastPreview(getProject());
        assertNotNull(preview);
        assertTrue(preview, preview.contains("u.id, u.user_name"));
        assertTrue(preview, preview.contains("WHERE u.tenant_id = #{tenantId}"));
        assertFalse("Leading AND inside <where> must be stripped: " + preview, preview.contains("WHERE AND"));
        assertTrue(preview, preview.contains("u.age >= #{minAge}"));
        assertTrue(preview, preview.contains("u.age <= #{maxAge}"));
        assertTrue(preview, preview.contains("(#{id})"));
        assertTrue(preview, preview.contains("Expanded 2 <include> fragment(s)"));

        // 2. Trigger Preview Intention on <update> with <set> + <trim>
        openAt(xml, "id='patchUser'", 5);
        myFixture.launchAction(myFixture.findSingleIntention("Preview expanded MyBatis SQL"));
        String updatePreview = MyBatisSqlPreviewIntention.getLastPreview(getProject());
        assertNotNull(updatePreview);
        assertTrue(updatePreview, updatePreview.contains("SET user_name = #{name},"));
        assertTrue(updatePreview, updatePreview.contains("updated_at = NOW()"));
        assertFalse("Trailing comma in <set> must be stripped: " + updatePreview,
                updatePreview.contains("NOW(),"));
        assertTrue(updatePreview, updatePreview.contains("WHERE id = #{id}"));

        // 3. Quick Documentation provider on statement id
        openAt(xml, "id='searchUsers'", 5);
        DocumentationManager docManager = DocumentationManager.getInstance(getProject());
        PsiElement target = docManager.findTargetElement(myFixture.getEditor(), xml);
        assertNotNull(target);
        DocumentationProvider provider = DocumentationManager.getProviderFromElement(target);
        String html = provider.generateDoc(target, xml.findElementAt(myFixture.getCaretOffset()));
        assertNotNull("Expected Quick Documentation HTML for MyBatis statement", html);
        assertTrue(html, html.contains("Expanded SQL Preview"));
        assertTrue(html, html.contains("u.id, u.user_name"));
        assertTrue(html, html.contains("users"));

        // 4. Preview intention must NOT be available in non-mapper XML
        PsiFile nonMapper = myFixture.addFileToProject("beans.xml",
                "<beans><bean id='x'>SELECT 1</bean></beans>");
        openAt(nonMapper, "SELECT 1", 2);
        List<IntentionAction> nonMapperActions = myFixture.filterAvailableIntentions("Preview expanded MyBatis SQL");
        assertEmpty(nonMapperActions);
    }

    public void testDynamicSqlStructuralAndPostExpansionChecks() {
        PsiFile xml = myFixture.addFileToProject("BrokenDynamicMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <sql id='cycleA'><include refid='cycleB'/></sql>\n"
                        + "  <sql id='cycleB'><include refid='cycleA'/></sql>\n"
                        + "  <select id='brokenIncludes'>\n"
                        + "    SELECT <include refid='doesNotExist'/> FROM users\n"
                        + "  </select>\n"
                        + "  <select id='cyclicSelect'>\n"
                        + "    SELECT <include refid='cycleA'/> FROM users\n"
                        + "  </select>\n"
                        + "  <select id='badDynamicTags'>\n"
                        + "    SELECT id, FROM users\n"
                        + "    <where>\n"
                        + "      WHERE id = #{id}\n"
                        + "      <if>AND status = 1</if>\n"
                        + "      <choose><otherwise>AND a = 1</otherwise><otherwise>AND b = 2</otherwise></choose>\n"
                        + "      <foreach item='x'>#{x}</foreach>\n"
                        + "      <bind value='1'/>\n"
                        + "    </where>\n"
                        + "  </select>\n"
                        + "  <update id='redundantSet'>\n"
                        + "    UPDATE users <set>SET user_name = #{name}</set> WHERE id = #{id}\n"
                        + "  </update>\n"
                        + "  <select id='wrongVerb'>\n"
                        + "    DELETE FROM users WHERE id = #{id}\n"
                        + "  </select>\n"
                        + "  <select id='whereAndBug'>\n"
                        + "    SELECT id FROM users WHERE <if test='ok'>AND id = #{id}</if>\n"
                        + "  </select>\n"
                        + "  <select id='unclosedQuote'>\n"
                        + "    SELECT 'oops FROM users\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        List<String> warnings = sqlWarnings(xml);
        assertTrue("Missing unresolved include: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unresolved <include> fragment 'doesNotExist'")));
        assertTrue("Missing cyclic include: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Cyclic <include> reference")));
        assertTrue("Missing trailing comma: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Trailing comma before 'FROM'")));
        assertTrue("Missing redundant WHERE: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Redundant 'WHERE' keyword inside <where>")));
        assertTrue("Missing <if> test attr: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("<if> is missing required attribute 'test'")));
        assertTrue("Missing <choose> when: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("<choose> must contain at least one <when>")));
        assertTrue("Missing duplicate <otherwise>: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Duplicate <otherwise> branch")));
        assertTrue("Missing <foreach> collection: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("<foreach> is missing required attribute 'collection'")));
        assertTrue("Missing <bind> name: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("<bind> is missing required attribute 'name'")));
        assertTrue("Missing redundant SET: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Redundant 'SET' keyword inside <set>")));
        assertTrue("Missing verb mismatch: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("SQL statement starts with DELETE inside <select>")));
        assertTrue("Missing WHERE AND check: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Leading 'AND' directly after WHERE")));
        assertTrue("Missing unclosed quote check: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unclosed SQL string literal")));
    }

    public void testDangerousSqlDetectionPositiveAndNegativeCases() {
        PsiFile xml = myFixture.addFileToProject("DangerMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <sql id='byIdWhere'>WHERE id = #{id}</sql>\n"
                        + "  <!-- Dangerous cases -->\n"
                        + "  <update id='updateAll'>UPDATE users SET user_name = #{name}</update>\n"
                        + "  <delete id='deleteAll'>DELETE FROM users</delete>\n"
                        + "  <update id='updateDynamicEmptyWhere'>\n"
                        + "    UPDATE users\n"
                        + "    <set><if test='name != null'>user_name = #{name},</if></set>\n"
                        + "    <where><if test='id != null'>AND id = #{id}</if></where>\n"
                        + "  </update>\n"
                        + "  <delete id='deleteTrimEmptyWhere'>\n"
                        + "    DELETE FROM users\n"
                        + "    <trim prefix='WHERE' prefixOverrides='AND |OR '>\n"
                        + "      <if test='id != null'>AND id = #{id}</if>\n"
                        + "    </trim>\n"
                        + "  </delete>\n"
                        + "  <delete id='deleteTautology'>DELETE FROM users WHERE 1 = 1</delete>\n"
                        + "  <update id='updateTautologyTrue'>UPDATE users SET status = 0 WHERE true</update>\n"
                        + "  <select id='sqlInjectionWhere'>SELECT id FROM users WHERE user_name = ${name}</select>\n"
                        + "  <select id='rawOrderBy'>SELECT id FROM users ORDER BY ${sortCol}</select>\n"
                        + "  <!-- Safe cases (must NOT warn) -->\n"
                        + "  <update id='safeUpdate'>UPDATE users SET user_name = #{name} WHERE id = #{id}</update>\n"
                        + "  <update id='safeUpdateViaInclude'>UPDATE users SET user_name = #{name} <include refid='byIdWhere'/></update>\n"
                        + "  <update id='safeUpdateOneEqOneAnd'>UPDATE users SET user_name = #{name} WHERE 1 = 1 AND id = #{id}</update>\n"
                        + "  <delete id='safeDeleteGuaranteedWhere'>\n"
                        + "    DELETE FROM users\n"
                        + "    <where>\n"
                        + "      tenant_id = #{tenantId}\n"
                        + "      <if test='id != null'>AND id = #{id}</if>\n"
                        + "    </where>\n"
                        + "  </delete>\n"
                        + "  <delete id='safeDeleteChooseOtherwise'>\n"
                        + "    DELETE FROM users\n"
                        + "    <where>\n"
                        + "      <choose>\n"
                        + "        <when test='id != null'>id = #{id}</when>\n"
                        + "        <otherwise>status = 'EXPIRED'</otherwise>\n"
                        + "      </choose>\n"
                        + "    </where>\n"
                        + "  </delete>\n"
                        + "</mapper>\n");

        List<String> warnings = sqlWarnings(xml);
        assertEquals("Unexpected warning list: " + warnings, 9, warnings.size());
        assertTrue(warnings.contains("Dangerous UPDATE without WHERE clause affects all rows"));
        assertTrue(warnings.contains("Dangerous DELETE without WHERE clause affects all rows"));
        assertTrue(warnings.contains("Dynamic WHERE in UPDATE may become empty at runtime and affect all rows"));
        assertTrue(warnings.contains("Dynamic SET clause in UPDATE may become empty at runtime"));
        assertTrue(warnings.contains("Dynamic WHERE in DELETE may become empty at runtime and affect all rows"));
        assertTrue(warnings.contains("Dangerous tautological WHERE clause in DELETE may affect all rows"));
        assertTrue(warnings.contains("Dangerous tautological WHERE clause in UPDATE may affect all rows"));
        assertTrue(warnings.contains("Potential SQL injection risk: '${name}' interpolates raw text; prefer '#{...}'"));
        assertTrue(warnings.contains("Raw SQL interpolation '${sortCol}' requires strict allowlist validation"));
    }
}
