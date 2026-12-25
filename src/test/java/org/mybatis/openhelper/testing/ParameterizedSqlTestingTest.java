package org.mybatis.openhelper.testing;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.psi.PsiFile;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import com.intellij.testFramework.TestActionEvent;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.db.DataSourceRegistry;
import org.mybatis.openhelper.sql.SqlAnalyzer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * IDEA 2021.1 fixture tests for offline parameterized SQL testing, dynamic OGNL branch evaluation,
 * safe read-only preview guards, registered {@link TestParameterizedSqlIntention}, and registered
 * {@link MyBatisTestingActions.TestParameterizedSqlAction}.
 */
public class ParameterizedSqlTestingTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public final class Integer {}");
        myFixture.addClass("package java.util; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Mapper {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package org.apache.ibatis.session; public class RowBounds {}");
        myFixture.addClass("package org.apache.ibatis.session; public interface ResultHandler<T> {}");
        myFixture.addClass("package com.baomidou.mybatisplus.core.metadata; public interface IPage<T> {}");
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            TestParameterizedSqlIntention.setTestBindingsOverride(getProject(), null);
            DataSourceRegistry.getInstance(getProject()).clearAllCustomAndMockDataSources();
        } finally {
            super.tearDown();
        }
    }

    public void testDynamicTagEvaluationForeachBindChooseAndEscaping() {
        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE t_user (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  name VARCHAR(64) NOT NULL,\n"
                        + "  status VARCHAR(16),\n"
                        + "  tier INT\n"
                        + ");\n");
        myFixture.addClass("package demo;\n"
                + "import java.util.List;\n"
                + "import org.apache.ibatis.annotations.*;\n"
                + "@Mapper\n"
                + "public interface UserMapper {\n"
                + "  List<String> search(@Param(\"status\") String status, @Param(\"keyword\") String keyword,\n"
                + "                      @Param(\"ids\") List<Long> ids, @Param(\"sortMode\") String sortMode);\n"
                + "}\n");

        XmlFile xml = (XmlFile) myFixture.addFileToProject("demo/UserMapper.xml",
                "<mapper namespace=\"demo.UserMapper\">\n"
                        + "  <sql id=\"baseCols\">id, name</sql>\n"
                        + "  <select id=\"search\" resultType=\"string\">\n"
                        + "    <bind name=\"namePattern\" value=\"'%' + keyword + '%'\"/>\n"
                        + "    SELECT <include refid=\"baseCols\"/> FROM t_user\n"
                        + "    <where>\n"
                        + "      <if test=\"status != null and status != ''\">\n"
                        + "        AND status = #{status, jdbcType=VARCHAR}\n"
                        + "      </if>\n"
                        + "      <if test=\"keyword != null and keyword != ''\">\n"
                        + "        AND name LIKE #{namePattern}\n"
                        + "      </if>\n"
                        + "      <if test=\"ids != null and !ids.isEmpty()\">\n"
                        + "        AND id IN\n"
                        + "        <foreach collection=\"ids\" item=\"uid\" open=\"(\" separator=\", \" close=\")\">\n"
                        + "          #{uid}\n"
                        + "        </foreach>\n"
                        + "      </if>\n"
                        + "    </where>\n"
                        + "    <choose>\n"
                        + "      <when test=\"sortMode == 'name'\">ORDER BY name ASC</when>\n"
                        + "      <otherwise>ORDER BY id DESC</otherwise>\n"
                        + "    </choose>\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        XmlTag selectTag = xml.getRootTag().findFirstSubTag("select");
        assertNotNull(selectTag);

        // 1. Parameter extraction excludes local bind/foreach variables
        List<ParameterizedSqlTester.ParameterSpec> specs = ParameterizedSqlTester.extractParameters(selectTag);
        assertTrue(specs.stream().anyMatch(s -> "status".equals(s.name)));
        assertTrue(specs.stream().anyMatch(s -> "ids".equals(s.name) && s.collection));
        assertFalse("Local <bind> variable must not be treated as top-level parameter",
                specs.stream().anyMatch(s -> "namePattern".equals(s.name)));
        assertFalse("Local <foreach item> must not be treated as top-level parameter",
                specs.stream().anyMatch(s -> "uid".equals(s.name)));

        // 2. Active branch evaluation with escaping & foreach expansion
        Map<String, Object> bindings = new LinkedHashMap<>();
        bindings.put("status", "ACTIVE");
        bindings.put("keyword", "O'Neil");
        bindings.put("ids", List.of(10L, 20L, 30L));
        bindings.put("sortMode", "name");

        ParameterizedSqlTester.TestPreviewResult res = ParameterizedSqlTester.evaluateAndRender(selectTag, bindings);
        assertFalse("Must never execute against a real database", res.executedAgainstDatabase);
        assertTrue("Single SELECT must be readOnlySafe", res.readOnlySafe);
        assertEquals(SqlAnalyzer.StatementKind.SELECT, res.statementKind);
        assertEquals(5, res.boundParameters.size());
        assertEquals("VARCHAR", res.boundParameters.get(0).jdbcType);
        assertEquals("SELECT id, name FROM t_user WHERE status = ? AND name LIKE ? AND id IN (?, ?, ?) ORDER BY name ASC",
                res.preparedSql);
        assertEquals("SELECT id, name FROM t_user WHERE status = 'ACTIVE' AND name LIKE '%O''Neil%' AND id IN (10, 20, 30) ORDER BY name ASC",
                res.renderedSql);
        assertTrue("Valid table should produce zero schema diagnostics: " + res.schemaDiagnostics,
                res.schemaDiagnostics.isEmpty());

        // 3. Empty/null bindings omit <where> and pick <otherwise>
        Map<String, Object> emptyBindings = new LinkedHashMap<>();
        emptyBindings.put("status", null);
        emptyBindings.put("keyword", "");
        emptyBindings.put("ids", Collections.emptyList());
        emptyBindings.put("sortMode", "other");
        ParameterizedSqlTester.TestPreviewResult emptyRes = ParameterizedSqlTester.evaluateAndRender(selectTag, emptyBindings);
        assertEquals("SELECT id, name FROM t_user ORDER BY id DESC", emptyRes.renderedSql);
        assertTrue(emptyRes.boundParameters.isEmpty());
    }

    public void testSafetyGuardsUnsafeOgnlDollarInjectionAndWriteStatement() {
        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE t_user (id BIGINT PRIMARY KEY, name VARCHAR(64));\n");

        XmlFile xml = (XmlFile) myFixture.addFileToProject("demo/UnsafeMapper.xml",
                "<mapper namespace=\"demo.UnsafeMapper\">\n"
                        + "  <select id=\"unsafeOgnl\" resultType=\"long\">\n"
                        + "    SELECT id FROM unknown_table\n"
                        + "    <where>\n"
                        + "      <if test=\"@java.lang.Runtime@getRuntime() != null\">AND id = 1</if>\n"
                        + "      <if test=\"new java.lang.Object() != null\">AND id = 2</if>\n"
                        + "    </where>\n"
                        + "    ORDER BY ${orderCol}\n"
                        + "  </select>\n"
                        + "  <update id=\"updateName\">\n"
                        + "    UPDATE t_user\n"
                        + "    <set>\n"
                        + "      <if test=\"name != null\">name = #{name},</if>\n"
                        + "    </set>\n"
                        + "    <where>\n"
                        + "      <if test=\"id != null\">id = #{id}</if>\n"
                        + "    </where>\n"
                        + "  </update>\n"
                        + "</mapper>\n");

        XmlTag[] subs = xml.getRootTag().getSubTags();
        // 1. Unsafe OGNL declined conservatively, ${...} injection flagged, unknown table caught
        Map<String, Object> evil = Map.of("orderCol", "id; DROP TABLE t_user --");
        ParameterizedSqlTester.TestPreviewResult unsafeRes = ParameterizedSqlTester.evaluateAndRender(subs[0], evil);
        assertFalse(unsafeRes.executedAgainstDatabase);
        assertFalse("Multi-statement via ${...} must fail readOnlySafe", unsafeRes.readOnlySafe);
        assertTrue("Expected unsafe OGNL warning: " + unsafeRes.warnings,
                unsafeRes.warnings.stream().anyMatch(w -> w.contains("Unsupported/unsafe OGNL")));
        assertTrue("Expected 'new' OGNL refusal warning: " + unsafeRes.warnings,
                unsafeRes.warnings.stream().anyMatch(w -> w.contains("forbidden")));
        assertTrue("Expected SQL injection warning on ${orderCol}: " + unsafeRes.warnings,
                unsafeRes.warnings.stream().anyMatch(w -> w.contains("SQL control characters")));
        assertTrue("Expected offline schema warning for unknown_table: " + unsafeRes.schemaDiagnostics,
                unsafeRes.schemaDiagnostics.stream().anyMatch(d -> d.contains("unknown_table")));

        // 2. UPDATE without WHERE when id == null must flag read-only guard and missing WHERE
        Map<String, Object> updBindings = new LinkedHashMap<>();
        updBindings.put("name", "Bob");
        updBindings.put("id", null);
        ParameterizedSqlTester.TestPreviewResult updRes = ParameterizedSqlTester.evaluateAndRender(subs[1], updBindings);
        assertFalse(updRes.executedAgainstDatabase);
        assertFalse("UPDATE must never be readOnlySafe", updRes.readOnlySafe);
        assertEquals("UPDATE t_user SET name = 'Bob'", updRes.renderedSql);
        assertTrue("Missing WHERE on rendered UPDATE must warn: " + updRes.warnings,
                updRes.warnings.stream().anyMatch(w -> w.contains("without WHERE")));
    }

    public void testRegisteredIntentionActionAndUserBindingsRoundTrip() {
        myFixture.addClass("package demo;\n"
                + "import org.apache.ibatis.annotations.*;\n"
                + "@Mapper\n"
                + "public interface AccountMapper {\n"
                + "  String findCode(@Param(\"id\") Long id);\n"
                + "}\n");
        PsiFile xmlFile = myFixture.configureByText("AccountMapper.xml",
                "<mapper namespace=\"demo.AccountMapper\">\n"
                        + "  <select id=\"findCode\" resultType=\"string\">\n"
                        + "    SELECT code FROM t_account WHERE id = <caret>#{id}\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // User bindings parser round-trip
        Map<String, Object> parsed = ParameterizedSqlTester.parseUserBindings(
                "id = 77\nfilter.status = 'OPEN'\nids = [1, 2, 3]\nflag = true\nempty = null");
        assertEquals(77L, parsed.get("id"));
        assertEquals(Boolean.TRUE, parsed.get("flag"));
        assertNull(parsed.get("empty"));
        assertEquals(List.of(1L, 2L, 3L), parsed.get("ids"));
        assertTrue(ParameterizedSqlTester.formatBindingsForEditor(parsed).contains("filter.status = 'OPEN'"));

        // Invoke registered intention
        TestParameterizedSqlIntention.setTestBindingsOverride(getProject(), Map.of("id", 55L));
        IntentionAction intention = myFixture.findSingleIntention("Test / preview parameterized MyBatis SQL (offline)");
        myFixture.launchAction(intention);

        ParameterizedSqlTester.TestPreviewResult fromIntention = TestParameterizedSqlIntention.getLastResult(getProject());
        assertNotNull(fromIntention);
        assertEquals("SELECT code FROM t_account WHERE id = 55", fromIntention.renderedSql);
        assertFalse(fromIntention.executedAgainstDatabase);

        // Invoke registered Action
        AnAction action = ActionManager.getInstance().getAction("org.mybatis.openhelper.testing.TestParameterizedSql");
        assertNotNull(action);
        TestParameterizedSqlIntention.setTestBindingsOverride(getProject(), Map.of("id", 88L));
        TestActionEvent event = new TestActionEvent(action);
        action.update(event);
        assertTrue(event.getPresentation().isEnabledAndVisible());
        action.actionPerformed(event);
        assertEquals("SELECT code FROM t_account WHERE id = 88",
                TestParameterizedSqlIntention.getLastResult(getProject()).renderedSql);

        // Non-mapper XML must NOT offer intention
        myFixture.configureByText("plain.xml", "<root><select id=\"x\">SELECT <caret>1</select></root>");
        assertTrue(myFixture.filterAvailableIntentions("Test / preview parameterized MyBatis SQL (offline)").isEmpty());
    }

    public void testParamNAliasForwardReverseMixedSpecialParamsSingleRootConflictsAndForeachShadowing() {
        myFixture.addClass("package demo; public class User { private Long id; private String name; }");
        String javaSrc = "package demo;\n"
                + "import java.util.List;\n"
                + "import org.apache.ibatis.annotations.*;\n"
                + "import org.apache.ibatis.session.RowBounds;\n"
                + "import org.apache.ibatis.session.ResultHandler;\n"
                + "import com.baomidou.mybatisplus.core.metadata.IPage;\n"
                + "@Mapper\n"
                + "public interface AliasMapper {\n"
                + "  int lookupUser(@Param(\"id\") int id, @Param(\"status\") int status);\n"
                + "  int lookupExplicitSql(@Param(\"id\") int id, @Param(\"status\") int status);\n"
                + "  int singleAnnotated(@Param(\"id\") int id);\n"
                + "  int byBean(@Param(\"user\") User user, @Param(\"status\") int status);\n"
                + "  int mixedUnannotated(int id, @Param(\"status\") int status);\n"
                + "  int bothUnannotated(int id, int status);\n"
                + "  int withSpecials(RowBounds rb, @Param(\"id\") int id, ResultHandler<Object> rh, @Param(\"status\") int status);\n"
                + "  int withIPage(IPage<Object> page, @Param(\"status\") int status);\n"
                + "  int singleScalar(int id);\n"
                + "  int singleEntityWithRb(User user, RowBounds rb);\n"
                + "  int singleList(List<Long> ids);\n"
                + "  int explicitParam2Conflict(@Param(\"param2\") String first, @Param(\"status\") int status);\n"
                + "  int unannotatedCollidesExplicit(int status, @Param(\"status\") String label);\n"
                + "  int unannotatedCollidesParam2(String param2, @Param(\"status\") int status);\n"
                + "  int duplicateParam(@Param(\"id\") int first, @Param(\"id\") int second);\n"
                + "  int foreachAndBindShadowing(@Param(\"id\") int id, @Param(\"ids\") List<Long> ids);\n"
                + "}\n";
        PsiFile javaFile = myFixture.addFileToProject("demo/AliasMapper.java", javaSrc);

        String xmlSrc = "<mapper namespace=\"demo.AliasMapper\">\n"
                + "  <sql id=\"columns\">id, status</sql>\n"
                + "  <select id=\"lookupUser\" resultType=\"int\">SELECT <include refid=\"columns\"/> FROM users WHERE id = #{param1} AND status = #{param2}</select>\n"
                + "  <select id=\"lookupExplicitSql\" resultType=\"int\">SELECT id FROM users WHERE id = #{id} AND status = #{status}</select>\n"
                + "  <select id=\"singleAnnotated\" resultType=\"int\">SELECT id FROM users WHERE id = #{param1}</select>\n"
                + "  <select id=\"byBean\" resultType=\"int\">SELECT id FROM users WHERE id = #{param1.id} AND name = #{user.name} AND status = #{param2}</select>\n"
                + "  <select id=\"mixedUnannotated\" resultType=\"int\">SELECT id FROM users WHERE id = #{param1} AND status = #{param2}</select>\n"
                + "  <select id=\"bothUnannotated\" resultType=\"int\">SELECT id FROM users WHERE id = #{param1} AND status = #{param2}</select>\n"
                + "  <select id=\"withSpecials\" resultType=\"int\">SELECT id FROM users WHERE id = #{param1} AND status = #{param2}</select>\n"
                + "  <select id=\"withIPage\" resultType=\"int\">SELECT id FROM users WHERE status = #{param1}</select>\n"
                + "  <select id=\"singleScalar\" resultType=\"int\">SELECT id FROM users WHERE id = #{param1}</select>\n"
                + "  <select id=\"singleEntityWithRb\" resultType=\"int\">SELECT id FROM users WHERE id = #{id} AND extra = #{param1}</select>\n"
                + "  <select id=\"singleList\" resultType=\"int\">SELECT id FROM users WHERE id IN <foreach collection=\"collection\" item=\"x\" open=\"(\" separator=\", \" close=\")\">#{x}</foreach></select>\n"
                + "  <select id=\"explicitParam2Conflict\" resultType=\"int\">SELECT id FROM users WHERE a = #{param1} AND b = #{param2} AND c = #{status}</select>\n"
                + "  <select id=\"unannotatedCollidesExplicit\" resultType=\"int\">SELECT id FROM users WHERE a = #{param1} AND b = #{status} AND c = #{param2}</select>\n"
                + "  <select id=\"unannotatedCollidesParam2\" resultType=\"int\">SELECT id FROM users WHERE a = #{param1} AND b = #{param2} AND c = #{status}</select>\n"
                + "  <select id=\"duplicateParam\" resultType=\"int\">SELECT id FROM users WHERE a = #{id} AND b = #{param2}</select>\n"
                + "  <select id=\"foreachAndBindShadowing\" resultType=\"int\">\n"
                + "    SELECT id FROM users WHERE id = #{param1}\n"
                + "    AND sub_id IN <foreach collection=\"param2\" item=\"param1\" open=\"(\" separator=\", \" close=\")\">#{param1}</foreach>\n"
                + "    AND pair_val IN <foreach collection=\"ids\" item=\"id\" index=\"param1\" open=\"(\" separator=\", \" close=\")\">#{id} + #{param1}</foreach>\n"
                + "    AND after_loop = #{param1}\n"
                + "    <bind name=\"param1\" value=\"id + 1000\"/>\n"
                + "    AND after_bind = #{param1} AND orig_id = #{id}\n"
                + "  </select>\n"
                + "</mapper>\n";
        XmlFile xml = (XmlFile) myFixture.addFileToProject("demo/AliasMapper.xml", xmlSrc);
        Map<String, XmlTag> byId = new LinkedHashMap<>();
        for (XmlTag sub : xml.getRootTag().findSubTags("select")) {
            byId.put(sub.getAttributeValue("id"), sub);
        }

        // 1. Exact reproduction: @Param("id") int, @Param("status") int with #{param1}, #{param2}
        XmlTag lookupUser = byId.get("lookupUser");
        List<ParameterizedSqlTester.ParameterSpec> lookupSpecs = ParameterizedSqlTester.extractParameters(lookupUser);
        assertEquals("Must produce exactly 2 unified parameters, not 4", 2, lookupSpecs.size());
        assertEquals("id", lookupSpecs.get(0).name);
        assertEquals("int", lookupSpecs.get(0).javaTypeName);
        assertEquals(List.of("param1"), lookupSpecs.get(0).aliases);
        assertEquals("status", lookupSpecs.get(1).name);
        assertEquals("int", lookupSpecs.get(1).javaTypeName);
        assertEquals(List.of("param2"), lookupSpecs.get(1).aliases);

        ParameterizedSqlTester.TestPreviewResult lookupDefault = ParameterizedSqlTester.evaluateAndRender(lookupUser, null);
        assertFalse(lookupDefault.executedAgainstDatabase);
        assertEquals("SELECT id, status FROM users WHERE id = 1 AND status = 1", lookupDefault.renderedSql);
        assertTrue("Expected zero warnings: " + lookupDefault.warnings, lookupDefault.warnings.isEmpty());

        ParameterizedSqlTester.TestPreviewResult lookupForward = ParameterizedSqlTester.evaluateAndRender(
                lookupUser, Map.of("id", 42, "status", 7));
        assertEquals("SELECT id, status FROM users WHERE id = 42 AND status = 7", lookupForward.renderedSql);

        ParameterizedSqlTester.TestPreviewResult lookupReverse = ParameterizedSqlTester.evaluateAndRender(
                lookupUser, Map.of("param1", 42, "param2", 7));
        assertEquals("SELECT id, status FROM users WHERE id = 42 AND status = 7", lookupReverse.renderedSql);

        // Reverse direction when XML uses explicit #{id} and #{status}
        ParameterizedSqlTester.TestPreviewResult explicitReverse = ParameterizedSqlTester.evaluateAndRender(
                byId.get("lookupExplicitSql"), Map.of("param1", 42, "param2", 7));
        assertEquals("SELECT id FROM users WHERE id = 42 AND status = 7", explicitReverse.renderedSql);

        // Runtime conflict: both id and param1 supplied with different values -> single canonical value + warning
        Map<String, Object> runtimeConflict = new LinkedHashMap<>();
        runtimeConflict.put("id", 42);
        runtimeConflict.put("param1", 99);
        runtimeConflict.put("status", 7);
        ParameterizedSqlTester.TestPreviewResult conflictRes = ParameterizedSqlTester.evaluateAndRender(lookupUser, runtimeConflict);
        assertEquals("SELECT id, status FROM users WHERE id = 42 AND status = 7", conflictRes.renderedSql);
        assertTrue("Conflicting id/param1 values must emit warning: " + conflictRes.warnings,
                conflictRes.warnings.stream().anyMatch(w -> w.contains("Conflicting bindings")));

        // Single annotated parameter still supports param1
        XmlTag singleAnnotated = byId.get("singleAnnotated");
        assertEquals(1, ParameterizedSqlTester.extractParameters(singleAnnotated).size());
        assertEquals("SELECT id FROM users WHERE id = 42",
                ParameterizedSqlTester.evaluateAndRender(singleAnnotated, Map.of("id", 42)).renderedSql);
        assertEquals("SELECT id FROM users WHERE id = 42",
                ParameterizedSqlTester.evaluateAndRender(singleAnnotated, Map.of("param1", 42)).renderedSql);

        // Bean parameter with nested param1.id & user.name
        XmlTag byBean = byId.get("byBean");
        assertEquals(2, ParameterizedSqlTester.extractParameters(byBean).size());
        ParameterizedSqlTester.TestPreviewResult beanForward = ParameterizedSqlTester.evaluateAndRender(
                byBean, Map.of("user", Map.of("id", 42L, "name", "Alice"), "status", 7));
        assertEquals("SELECT id FROM users WHERE id = 42 AND name = 'Alice' AND status = 7", beanForward.renderedSql);
        ParameterizedSqlTester.TestPreviewResult beanReverse = ParameterizedSqlTester.evaluateAndRender(
                byBean, Map.of("param1", Map.of("id", 42L, "name", "Alice"), "param2", 7));
        assertEquals("SELECT id FROM users WHERE id = 42 AND name = 'Alice' AND status = 7", beanReverse.renderedSql);

        // 2. Mixed unannotated & all unannotated multi-param methods
        for (String id : List.of("mixedUnannotated", "bothUnannotated")) {
            XmlTag t = byId.get(id);
            List<ParameterizedSqlTester.ParameterSpec> s = ParameterizedSqlTester.extractParameters(t);
            assertEquals("Expected 2 unified params for " + id, 2, s.size());
            assertEquals("SELECT id FROM users WHERE id = 1 AND status = 1",
                    ParameterizedSqlTester.evaluateAndRender(t, null).renderedSql);
            assertEquals("SELECT id FROM users WHERE id = 42 AND status = 7",
                    ParameterizedSqlTester.evaluateAndRender(t, Map.of("id", 42, "status", 7)).renderedSql);
            assertEquals("SELECT id FROM users WHERE id = 42 AND status = 7",
                    ParameterizedSqlTester.evaluateAndRender(t, Map.of("param1", 42, "param2", 7)).renderedSql);
        }

        // 3. Special parameters (RowBounds, ResultHandler, unannotated IPage) skipped from paramN numbering
        XmlTag withSpecials = byId.get("withSpecials");
        assertEquals(2, ParameterizedSqlTester.extractParameters(withSpecials).size());
        assertEquals("SELECT id FROM users WHERE id = 42 AND status = 7",
                ParameterizedSqlTester.evaluateAndRender(withSpecials, Map.of("id", 42, "status", 7)).renderedSql);

        XmlTag withIPage = byId.get("withIPage");
        assertEquals(1, ParameterizedSqlTester.extractParameters(withIPage).size());
        assertEquals("SELECT id FROM users WHERE status = 7",
                ParameterizedSqlTester.evaluateAndRender(withIPage, Map.of("status", 7)).renderedSql);

        // 4. Single unannotated parameter roots must NOT bind param1
        XmlTag singleScalar = byId.get("singleScalar");
        ParameterizedSqlTester.TestPreviewResult singleScalarRes =
                ParameterizedSqlTester.evaluateAndRender(singleScalar, Map.of("id", 42));
        assertEquals("Single unannotated scalar must NOT bind #{param1} to id",
                "SELECT id FROM users WHERE id = NULL", singleScalarRes.renderedSql);
        assertTrue(singleScalarRes.warnings.stream().anyMatch(w -> w.contains("Unbound parameter '#{param1}'")));

        XmlTag singleEntity = byId.get("singleEntityWithRb");
        ParameterizedSqlTester.TestPreviewResult singleEntityRes =
                ParameterizedSqlTester.evaluateAndRender(singleEntity, Map.of("id", 42L));
        assertEquals("SELECT id FROM users WHERE id = 42 AND extra = NULL", singleEntityRes.renderedSql);

        XmlTag singleList = byId.get("singleList");
        assertEquals("Single List parameter should unify list/collection without duplicate",
                1, ParameterizedSqlTester.extractParameters(singleList).size());
        assertEquals("SELECT id FROM users WHERE id IN (10, 20)",
                ParameterizedSqlTester.evaluateAndRender(singleList, Map.of("list", List.of(10L, 20L))).renderedSql);

        // 5. Signature conflicts: explicit @Param("param2"), unannotated collisions, duplicate @Param
        XmlTag explicitParam2 = byId.get("explicitParam2Conflict");
        List<ParameterizedSqlTester.ParameterSpec> exp2Specs = ParameterizedSqlTester.extractParameters(explicitParam2);
        assertEquals(2, exp2Specs.size());
        assertEquals("param2", exp2Specs.get(0).name);
        assertEquals("String", exp2Specs.get(0).javaTypeName);
        assertEquals(List.of("param1"), exp2Specs.get(0).aliases);
        assertEquals("status", exp2Specs.get(1).name);
        assertEquals("int", exp2Specs.get(1).javaTypeName);
        assertTrue("status must NOT steal explicit @Param(\"param2\")", exp2Specs.get(1).aliases.isEmpty());
        assertEquals("SELECT id FROM users WHERE a = 'abc' AND b = 'abc' AND c = 7",
                ParameterizedSqlTester.evaluateAndRender(explicitParam2, Map.of("param2", "abc", "status", 7)).renderedSql);

        XmlTag collidesExplicit = byId.get("unannotatedCollidesExplicit");
        ParameterizedSqlTester.TestPreviewResult collidesExpRes =
                ParameterizedSqlTester.evaluateAndRender(collidesExplicit, null);
        assertEquals("SELECT id FROM users WHERE a = 1 AND b = 'sample' AND c = 'sample'", collidesExpRes.renderedSql);

        XmlTag collidesParam2 = byId.get("unannotatedCollidesParam2");
        ParameterizedSqlTester.TestPreviewResult collidesP2Res =
                ParameterizedSqlTester.evaluateAndRender(collidesParam2, Map.of("param1", "hello", "status", 7));
        assertEquals("Conflicted unannotated param2 must NOT misbind to status",
                "SELECT id FROM users WHERE a = 'hello' AND b = NULL AND c = 7", collidesP2Res.renderedSql);
        assertTrue("Expected signature conflict warning: " + collidesP2Res.warnings,
                collidesP2Res.warnings.stream().anyMatch(w -> w.contains("conflicts with MyBatis generic alias 'param2'")));

        XmlTag dupParam = byId.get("duplicateParam");
        ParameterizedSqlTester.TestPreviewResult dupRes =
                ParameterizedSqlTester.evaluateAndRender(dupParam, Map.of("id", 11, "param2", 22));
        assertEquals("SELECT id FROM users WHERE a = 11 AND b = 22", dupRes.renderedSql);
        assertTrue("Expected duplicate @Param warning: " + dupRes.warnings,
                dupRes.warnings.stream().anyMatch(w -> w.contains("Duplicate @Param(\"id\")")));

        // 6. <foreach> item/index and <bind> shadowing must NOT misbind outer param1/id
        XmlTag shadow = byId.get("foreachAndBindShadowing");
        assertEquals("Shadowed foreach/bind locals must not duplicate top-level params",
                2, ParameterizedSqlTester.extractParameters(shadow).size());
        ParameterizedSqlTester.TestPreviewResult shadowRes = ParameterizedSqlTester.evaluateAndRender(
                shadow, Map.of("id", 42, "ids", List.of(100L, 200L)));
        assertFalse(shadowRes.executedAgainstDatabase);
        assertEquals("SELECT id FROM users WHERE id = 42 AND sub_id IN (100, 200) "
                        + "AND pair_val IN (100 + 0, 200 + 1) AND after_loop = 42 "
                        + "AND after_bind = 1042 AND orig_id = 42",
                shadowRes.renderedSql);

        // Strictly read-only: Java & XML declarations must remain completely untouched
        assertEquals(javaSrc, javaFile.getText());
        assertEquals(xmlSrc, xml.getText());
    }

    public void testPracticalDynamicOgnlExpressionsAndSafetyGuards() {
        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE t_order (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  status VARCHAR(16),\n"
                        + "  tag VARCHAR(32),\n"
                        + "  code VARCHAR(64)\n"
                        + ");\n");
        myFixture.addClass("package demo;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "import org.apache.ibatis.annotations.*;\n"
                + "@Mapper\n"
                + "public interface DynamicExprMapper {\n"
                + "  List<Long> queryOrders(@Param(\"status\") String status, @Param(\"code\") String code,\n"
                + "                         @Param(\"tags\") List<String> tags, @Param(\"filter\") Map<String, Object> filter,\n"
                + "                         @Param(\"pageNo\") int pageNo, @Param(\"pageSize\") Integer pageSize);\n"
                + "}\n");

        XmlFile xml = (XmlFile) myFixture.addFileToProject("demo/DynamicExprMapper.xml",
                "<mapper namespace=\"demo.DynamicExprMapper\">\n"
                        + "  <select id=\"queryOrders\" resultType=\"long\">\n"
                        + "    <bind name=\"effSize\" value=\"pageSize != null and pageSize &gt; 0 ? pageSize : 20\"/>\n"
                        + "    <bind name=\"offset\" value=\"(pageNo - 1) * effSize\"/>\n"
                        + "    <bind name=\"normCode\" value=\"code != null ? code.trim().toUpperCase() : ''\"/>\n"
                        + "    SELECT id FROM t_order\n"
                        + "    <where>\n"
                        + "      <if test=\"_parameter != null and status in {'ACTIVE', 'PENDING'}\">\n"
                        + "        AND status = #{status}\n"
                        + "      </if>\n"
                        + "      <if test=\"status not in {'DELETED', 'ARCHIVED'} and !normCode.isBlank()\">\n"
                        + "        AND code = #{normCode}\n"
                        + "      </if>\n"
                        + "      <if test=\"tags != null and tags.size &gt; 0 and tags[0].startsWith('vip')\">\n"
                        + "        AND tag = #{tags[0]}\n"
                        + "      </if>\n"
                        + "      <if test=\"filter != null and filter.containsKey('minId') and filter['minId'] &gt; 0\">\n"
                        + "        AND id &gt;= #{filter['minId']}\n"
                        + "      </if>\n"
                        + "      <if test=\"pageNo % 2 == 1\">\n"
                        + "        AND id &gt; 0\n"
                        + "      </if>\n"
                        + "    </where>\n"
                        + "    <choose>\n"
                        + "      <when test=\"_databaseId == 'postgresql'\">LIMIT #{effSize} OFFSET #{offset}</when>\n"
                        + "      <otherwise>LIMIT #{offset}, #{effSize}</otherwise>\n"
                        + "    </choose>\n"
                        + "  </select>\n"
                        + "  <select id=\"negativeExprs\" resultType=\"long\">\n"
                        + "    SELECT id FROM t_order\n"
                        + "    <where>\n"
                        + "      <if test=\"divisor != 0 and 100 / divisor &gt; 5\">AND id = 1</if>\n"
                        + "      <if test=\"100 / zeroDiv &gt; 1\">AND id = 2</if>\n"
                        + "      <if test=\"name.getClass() != null\">AND id = 3</if>\n"
                        + "      <if test=\"status ? 'A'\">AND id = 4</if>\n"
                        + "    </where>\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        XmlTag queryTag = xml.getRootTag().getSubTags()[0];
        // Verify parameter extraction discovers _databaseId and does NOT create bogus tags.size or child properties
        List<ParameterizedSqlTester.ParameterSpec> specs = ParameterizedSqlTester.extractParameters(queryTag);
        assertTrue("Expected _databaseId discovered from XML <when>: " + specs,
                specs.stream().anyMatch(s -> "_databaseId".equals(s.name)));
        assertFalse("Intrinsic .size property must not be registered as separate parameter",
                specs.stream().anyMatch(s -> s.name.endsWith(".size")));

        // 1. Positive evaluation with MySQL default _databaseId, ternary fallback, arithmetic, in/not in, bracket index, string helpers
        Map<String, Object> bindings = new LinkedHashMap<>();
        bindings.put("status", "PENDING");
        bindings.put("code", "  ab-12  ");
        bindings.put("tags", List.of("vip-gold", "beta"));
        bindings.put("filter", Map.of("minId", 500L));
        bindings.put("pageNo", 3);
        bindings.put("pageSize", null);

        ParameterizedSqlTester.TestPreviewResult mysqlRes = ParameterizedSqlTester.evaluateAndRender(queryTag, bindings);
        assertFalse(mysqlRes.executedAgainstDatabase);
        assertTrue(mysqlRes.readOnlySafe);
        assertTrue("Expected zero warnings for valid practical OGNL: " + mysqlRes.warnings, mysqlRes.warnings.isEmpty());
        assertEquals(
                "SELECT id FROM t_order WHERE status = 'PENDING' AND code = 'AB-12' "
                        + "AND tag = 'vip-gold' AND id >= 500 AND id > 0 LIMIT 40, 20",
                mysqlRes.renderedSql);

        // 2. Switch _databaseId to 'postgresql', even pageNo, explicit pageSize, status excluded by 'not in'
        Map<String, Object> pgBindings = new LinkedHashMap<>();
        pgBindings.put("status", "DELETED");
        pgBindings.put("code", "  ab-12  ");
        pgBindings.put("tags", List.of("std"));
        pgBindings.put("filter", Map.of("other", 1L));
        pgBindings.put("pageNo", 2);
        pgBindings.put("pageSize", 15);
        pgBindings.put("_databaseId", "postgresql");

        ParameterizedSqlTester.TestPreviewResult pgRes = ParameterizedSqlTester.evaluateAndRender(queryTag, pgBindings);
        assertEquals("SELECT id FROM t_order LIMIT 15 OFFSET 15", pgRes.renderedSql);

        // 3. Negative & safety cases: short-circuit avoids div-by-zero; real div-by-zero warns; forbidden method & malformed ternary declined
        XmlTag negTag = xml.getRootTag().getSubTags()[1];
        Map<String, Object> negBindings = new LinkedHashMap<>();
        negBindings.put("divisor", 0);
        negBindings.put("zeroDiv", 0);
        negBindings.put("name", "alice");
        negBindings.put("status", true);
        ParameterizedSqlTester.TestPreviewResult negRes = ParameterizedSqlTester.evaluateAndRender(negTag, negBindings);
        assertEquals("Short-circuited & unsafe branches must all be omitted safely",
                "SELECT id FROM t_order", negRes.renderedSql);
        assertTrue("Expected division by zero warning: " + negRes.warnings,
                negRes.warnings.stream().anyMatch(w -> w.contains("Division/modulo by zero")));
        assertTrue("Expected forbidden .getClass() warning: " + negRes.warnings,
                negRes.warnings.stream().anyMatch(w -> w.contains("not in the safe offline OGNL allowlist")));
        assertTrue("Expected malformed ternary warning: " + negRes.warnings,
                negRes.warnings.stream().anyMatch(w -> w.contains("Missing ':' in ternary")));
    }

    public void testEntityListMapDefaultsArgNAliasesTrimMultilineAndPlaceholderSafety() {
        myFixture.addClass("package java.util; public interface Map<K, V> {}");
        myFixture.addClass("package demo;\n"
                + "public class LineItem {\n"
                + "  private Long itemId;\n"
                + "  private String sku;\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "import java.util.List;\n"
                + "import java.util.Map;\n"
                + "import org.apache.ibatis.annotations.*;\n"
                + "@Mapper\n"
                + "public interface AdvancedBindMapper {\n"
                + "  int batchInsert(@Param(\"items\") List<LineItem> items);\n"
                + "  List<Long> filterByMap(@Param(\"filter\") Map<String, Object> filter);\n"
                + "  int byUnannotatedArgs(Long firstId, String status);\n"
                + "  int boundsArgs(org.apache.ibatis.session.RowBounds rb, int a, org.apache.ibatis.session.ResultHandler<Object> rh, int b);\n"
                + "  int byConflictingArg1(String arg1, int status);\n"
                + "}\n");

        XmlFile xml = (XmlFile) myFixture.addFileToProject("demo/AdvancedBindMapper.xml",
                "<mapper namespace=\"demo.AdvancedBindMapper\">\n"
                        + "  <insert id=\"batchInsert\">\n"
                        + "    INSERT INTO t_line (item_id, sku) VALUES\n"
                        + "    <foreach collection=\"items\" item=\"it\" separator=\", \">\n"
                        + "      (#{it.itemId}, #{it.sku})\n"
                        + "    </foreach>\n"
                        + "  </insert>\n"
                        + "  <select id=\"filterByMap\" resultType=\"long\">\n"
                        + "    SELECT id FROM t_line\n"
                        + "    <trim prefix=\"WHERE\" prefixOverrides=\"AND |OR \">\n"
                        + "      <if test=\"filter.minId != null and filter.minId &gt; 0L\">\n"
                        + "        AND\n"
                        + "          item_id &gt;= #{filter.minId}\n"
                        + "      </if>\n"
                        + "      <if test=\"filter.ids != null and !filter.ids.isEmpty()\">\n"
                        + "        AND item_id IN\n"
                        + "        <foreach collection=\"filter.ids\" item=\"fid\" open=\"(\" separator=\", \" close=\")\">#{fid}</foreach>\n"
                        + "      </if>\n"
                        + "    </trim>\n"
                        + "  </select>\n"
                        + "  <select id=\"byUnannotatedArgs\" resultType=\"int\">\n"
                        + "    SELECT id FROM t_line WHERE item_id = #{arg0} AND sku = #{arg1}\n"
                        + "  </select>\n"
                        + "  <select id=\"boundsArgs\">SELECT #{arg1}, #{arg3}, #{param1}, #{param2}</select>\n"
                        + "  <select id=\"byConflictingArg1\" resultType=\"int\">\n"
                        + "    SELECT id FROM t_line WHERE a = #{param1} AND b = #{arg1} AND c = #{status}\n"
                        + "  </select>\n"
                        + "  <select id=\"unsafeAndEdgeCases\" resultType=\"long\">\n"
                        + "    SELECT id FROM t_line\n"
                        + "    <where>\n"
                        + "      <if test=\"mode == 1\">\n"
                        + "        <bind name=\"scopedOnly\" value=\"'A'\"/>\n"
                        + "        AND sku = #{scopedOnly}\n"
                        + "      </if>\n"
                        + "      <if test=\"mode == 2\">\n"
                        + "        AND sku = #{scopedOnly}\n"
                        + "      </if>\n"
                        + "      <foreach collection=\"scalarNotList\" item=\"x\">AND item_id = #{x}</foreach>\n"
                        + "      AND x = #{ @java.lang.Runtime@getRuntime() }\n"
                        + "    </where>\n"
                        + "    ORDER BY ${@java.lang.Runtime@getRuntime()} ${name.getClass()} ${sortCol}\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        Map<String, XmlTag> byId = new LinkedHashMap<>();
        for (XmlTag sub : xml.getRootTag().getSubTags()) {
            byId.put(sub.getAttributeValue("id"), sub);
        }

        // 1. List<LineItem> defaults populate entity fields & round-trip cleanly through editor format/parse
        XmlTag batchTag = byId.get("batchInsert");
        Map<String, Object> batchDefaults = ParameterizedSqlTester.buildDefaultBindings(batchTag);
        String formattedBatch = ParameterizedSqlTester.formatBindingsForEditor(batchDefaults);
        assertTrue("List<Entity> must format as map literal inside list: " + formattedBatch,
                formattedBatch.contains("items = [{itemId: 1, sku: 'sample'}]"));
        Map<String, Object> reparsedBatch = ParameterizedSqlTester.parseUserBindings(formattedBatch);
        ParameterizedSqlTester.TestPreviewResult batchRes = ParameterizedSqlTester.evaluateAndRender(batchTag, reparsedBatch);
        assertEquals("INSERT INTO t_line (item_id, sku) VALUES (1, 'sample')", batchRes.renderedSql);
        assertFalse("INSERT must never be readOnlySafe", batchRes.readOnlySafe);

        // 2. Map<String, Object> defaults discover nested filter.minId & filter.ids, 0L long literal & multiline <trim> work
        XmlTag mapTag = byId.get("filterByMap");
        ParameterizedSqlTester.TestPreviewResult mapRes = ParameterizedSqlTester.evaluateAndRender(mapTag, null);
        assertTrue("Expected clean evaluation of Map defaults + 0L + multiline <trim>: " + mapRes.warnings,
                mapRes.warnings.isEmpty());
        assertEquals("SELECT id FROM t_line WHERE item_id >= 1 AND item_id IN (1, 2)", mapRes.renderedSql);

        // 3. Unannotated multi-param arg0/arg1 aliases work cleanly, while conflicting parameter named 'arg1' is NOT misbound
        XmlTag argTag = byId.get("byUnannotatedArgs");
        ParameterizedSqlTester.TestPreviewResult argRes = ParameterizedSqlTester.evaluateAndRender(
                argTag, Map.of("firstId", 77L, "status", "OK"));
        assertEquals("SELECT id FROM t_line WHERE item_id = 77 AND sku = 'OK'", argRes.renderedSql);
        assertTrue(argRes.warnings.stream().anyMatch(w -> w.contains("useActualParamName")));

        // Reflection names use raw signature positions. MyBatis paramN skips special arguments.
        ParameterizedSqlTester.TestPreviewResult bounds = ParameterizedSqlTester.evaluateAndRender(
                byId.get("boundsArgs"), Map.of("a", 17, "b", 23));
        assertEquals("SELECT 17, 23, 17, 23", bounds.renderedSql);
        assertTrue(bounds.warnings.stream().anyMatch(w -> w.contains("useActualParamName")));

        XmlTag conflictArgTag = byId.get("byConflictingArg1");
        ParameterizedSqlTester.TestPreviewResult conflictArgRes = ParameterizedSqlTester.evaluateAndRender(
                conflictArgTag, Map.of("param1", "hello", "status", 9));
        assertEquals("Conflicted unannotated arg1 must NOT misbind to status",
                "SELECT id FROM t_line WHERE a = 'hello' AND b = NULL AND c = 9", conflictArgRes.renderedSql);
        assertTrue(conflictArgRes.warnings.stream().anyMatch(w -> w.contains("conflicts with MyBatis generic alias 'arg1'")));

        // 4. Negative & safety guards: <bind> inside <if> does not leak out of branch in extraction;
        //    non-iterable <foreach> warns; unsafe OGNL in #{...}/${...} declined; UNION SELECT SQLi flagged
        XmlTag edgeTag = byId.get("unsafeAndEdgeCases");
        List<ParameterizedSqlTester.ParameterSpec> edgeSpecs = ParameterizedSqlTester.extractParameters(edgeTag);
        assertTrue("scopedOnly used outside its <if> branch must not be hidden by branch-local <bind>",
                edgeSpecs.stream().anyMatch(s -> "scopedOnly".equals(s.name)));

        Map<String, Object> edgeBindings = new LinkedHashMap<>();
        edgeBindings.put("mode", 2);
        edgeBindings.put("scalarNotList", "not_a_list");
        edgeBindings.put("name", "alice");
        edgeBindings.put("sortCol", "id UNION SELECT password FROM admin");
        ParameterizedSqlTester.TestPreviewResult edgeRes = ParameterizedSqlTester.evaluateAndRender(edgeTag, edgeBindings);
        assertFalse(edgeRes.executedAgainstDatabase);
        assertTrue("Expected non-iterable foreach warning: " + edgeRes.warnings,
                edgeRes.warnings.stream().anyMatch(w -> w.contains("non-iterable value")));
        assertTrue("Expected unsafe #{...} warning: " + edgeRes.warnings,
                edgeRes.warnings.stream().anyMatch(w -> w.contains("Unsafe/unsupported OGNL expression in '#{")));
        assertTrue("Expected unsafe ${...} @Runtime warning: " + edgeRes.warnings,
                edgeRes.warnings.stream().anyMatch(w -> w.contains("Unsafe/unsupported OGNL expression in '${")));
        assertTrue("Expected disallowed .getClass() in ${...} warning: " + edgeRes.warnings,
                edgeRes.warnings.stream().anyMatch(w -> w.contains("not in the safe offline OGNL allowlist")));
        assertTrue("Expected UNION SELECT SQLi warning: " + edgeRes.warnings,
                edgeRes.warnings.stream().anyMatch(w -> w.contains("SQL control characters")));
    }

    public void testOgnlQuotedMarkersUnaryDepthAndLosslessBindingEscapes() {
        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE t_account (id BIGINT PRIMARY KEY, email VARCHAR(64), tag VARCHAR(32), note VARCHAR(255));\n");
        myFixture.addClass("package demo;\n"
                + "import java.util.List;\n"
                + "import org.apache.ibatis.annotations.*;\n"
                + "@Mapper\n"
                + "public interface EscOgnlMapper {\n"
                + "  List<String> find(@Param(\"email\") String email, @Param(\"tag\") String tag, @Param(\"note\") String note);\n"
                + "}\n");
        XmlFile xml = (XmlFile) myFixture.addFileToProject("demo/EscOgnlMapper.xml",
                "<mapper namespace=\"demo.EscOgnlMapper\">\n"
                        + "  <select id=\"find\" resultType=\"string\">\n"
                        + "    <bind name=\"label\" value=\"'@' + email + '#' + tag\"/>\n"
                        + "    SELECT id FROM t_account\n"
                        + "    <where>\n"
                        + "      <if test=\"email != null and email != 'a@b.com'\">AND email = #{email}</if>\n"
                        + "      <if test=\"tag == '#vip'\">AND tag = #{tag}</if>\n"
                        + "      <if test=\"note != null and note != 'new @home#1'\">AND note = #{label}</if>\n"
                        + "    </where>\n"
                        + "  </select>\n"
                        + "  <select id=\"deep\" resultType=\"long\">\n"
                        + "    SELECT id FROM t_account\n"
                        + "    <where><if test=\"" + "!".repeat(200) + "true\">AND id = 1</if></where>\n"
                        + "  </select>\n"
                        + "  <select id=\"evil\" resultType=\"long\">\n"
                        + "    SELECT id FROM t_account\n"
                        + "    <where>\n"
                        + "      <if test=\"@java.lang.Runtime@getRuntime() != null\">AND id = 1</if>\n"
                        + "      <if test=\"'new' != null\">AND id = 2</if>\n"
                        + "    </where>\n"
                        + "  </select>\n"
                        + "</mapper>\n");
        Map<String, XmlTag> byId = new LinkedHashMap<>();
        for (XmlTag sub : xml.getRootTag().getSubTags()) {
            byId.put(sub.getAttributeValue("id"), sub);
        }

        // 1. String literals containing @ / # / 'new' are safe data, not unsafe OGNL markers
        XmlTag findTag = byId.get("find");
        List<ParameterizedSqlTester.ParameterSpec> specs = ParameterizedSqlTester.extractParameters(findTag);
        assertTrue("email must be discovered from quoted-@ comparison: " + specs,
                specs.stream().anyMatch(s -> "email".equals(s.name)));
        assertTrue("tag must be discovered from quoted-# comparison: " + specs,
                specs.stream().anyMatch(s -> "tag".equals(s.name)));
        Map<String, Object> bindings = new LinkedHashMap<>();
        bindings.put("email", "x@y.com");
        bindings.put("tag", "#vip");
        bindings.put("note", "hello");
        ParameterizedSqlTester.TestPreviewResult findRes =
                ParameterizedSqlTester.evaluateAndRender(findTag, bindings);
        assertTrue("Quoted markers must not create warnings: " + findRes.warnings, findRes.warnings.isEmpty());
        assertEquals("SELECT id FROM t_account WHERE email = 'x@y.com' AND tag = '#vip' "
                + "AND note = '@x@y.com##vip'", findRes.renderedSql);

        // 2. Excessive unary nesting fails closed with a warning instead of stack overflow
        XmlTag deepTag = byId.get("deep");
        ParameterizedSqlTester.TestPreviewResult deepRes = ParameterizedSqlTester.evaluateAndRender(deepTag, null);
        assertEquals("SELECT id FROM t_account", deepRes.renderedSql);
        assertTrue("Expected unary depth warning: " + deepRes.warnings,
                deepRes.warnings.stream().anyMatch(w -> w.contains("unary operator nesting depth")));

        // 3. Real unsafe @ OGNL outside strings is still rejected while quoted 'new' literal evaluates normally
        XmlTag evilTag = byId.get("evil");
        ParameterizedSqlTester.TestPreviewResult evilRes =
                ParameterizedSqlTester.evaluateAndRender(evilTag, Map.of("note", "x"));
        assertEquals("SELECT id FROM t_account WHERE id = 2", evilRes.renderedSql);
        assertTrue("Unsafe static @ call must still be rejected: " + evilRes.warnings,
                evilRes.warnings.stream().anyMatch(w -> w.contains("Unsupported/unsafe OGNL")));
        assertFalse("Quoted 'new' string literal must not be flagged as injection",
                evilRes.warnings.stream().anyMatch(w -> w.contains("'new'")));

        // 4. Editor bindings round-trip newlines/tabs/backslashes/quotes/control chars/map keys losslessly
        Map<String, Object> original = new LinkedHashMap<>();
        original.put("note", "line1\nline2\tend\\path'quote\u0001");
        Map<String, Object> nested = new LinkedHashMap<>();
        nested.put("a,b", "x,y:z");
        nested.put("weird key", List.of("one", "two,three", "it's"));
        original.put("filter", nested);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("a,b", "x,y:z");
        item.put("weird key", List.of("two,three", "it's"));
        original.put("items", List.of(item));
        String formatted = ParameterizedSqlTester.formatBindingsForEditor(original);
        assertFalse("Formatted bindings must not embed raw newlines inside a value: " + formatted,
                formatted.contains("line1\nline2"));
        assertTrue("Newline must be encoded as unicode escape: " + formatted, formatted.contains("\\u000A"));
        assertTrue("Unsafe map key must be quoted: " + formatted, formatted.contains("'a,b'"));
        Map<String, Object> reparsed = ParameterizedSqlTester.parseUserBindings(formatted);
        assertEquals("Formatted bindings must round-trip losslessly", original, reparsed);

        // Double-quoted input escapes and malformed quoted inputs fail closed with warnings
        assertEquals("C:\\temp\"x",
                ParameterizedSqlTester.parseUserBindings("p = \"C:\\\\temp\\\"x\"").get("p"));
        List<String> malformedWarnings = new ArrayList<>();
        Map<String, Object> malformed =
                ParameterizedSqlTester.parseUserBindingsWithWarnings("p = 'a' junk", malformedWarnings);
        assertFalse("Malformed trailing content must warn: " + malformedWarnings, malformedWarnings.isEmpty());
        assertEquals("Malformed quoted input must stay literal, not silently truncated",
                "'a' junk", malformed.get("p"));
    }

    public void testSingleQuotedBindingEscapedQuoteAndUnclosedBackslashWarnings() {
        Map<String, Object> escaped = ParameterizedSqlTester.parseUserBindings("p = 'a\\'b'");
        assertEquals("Escaped single quote must not close the literal early", "a'b", escaped.get("p"));
        String formatted = ParameterizedSqlTester.formatBindingsForEditor(escaped);
        assertEquals("Escaped quote value must round-trip through editor format",
                "a'b", ParameterizedSqlTester.parseUserBindings(formatted).get("p"));

        assertEquals("Unknown backslash escape matches OGNL literal semantics",
                "aqb", ParameterizedSqlTester.parseUserBindings("p = 'a\\qb'").get("p"));

        List<String> warnings = new ArrayList<>();
        Map<String, Object> unclosed =
                ParameterizedSqlTester.parseUserBindingsWithWarnings("p = 'a\\'", warnings);
        assertTrue("Escaped trailing quote leaves the literal unclosed: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unclosed single-quoted value")));
        assertEquals("Unclosed quoted input must remain literal", "'a\\'", unclosed.get("p"));
    }
}
