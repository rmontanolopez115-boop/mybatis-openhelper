package org.mybatis.openhelper.sql;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.documentation.DocumentationManager;
import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.lang.documentation.DocumentationProvider;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiPolyVariantReference;
import com.intellij.psi.PsiReference;
import com.intellij.psi.ResolveResult;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.db.CrudCodeGenerator;
import org.mybatis.openhelper.db.CrudGenerationConfig;
import org.mybatis.openhelper.db.DatabaseMetadataModel;
import org.mybatis.openhelper.db.GenerateCrudFromDdlIntention;
import org.mybatis.openhelper.settings.MyBatisSettingsState;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * End-to-end IDEA 2021.1 fixture tests for deterministic simple static {@code CREATE VIEW}
 * support across SQL completion, static checks, DDL navigation/quick docs, and
 * {@code <resultMap>} column suggestion/validation, including multi-file resolution,
 * live edit invalidation, table/view name collisions, duplicates, cycles, ambiguities,
 * unknown-source silence, and CRUD non-writability protection.
 */
public class CreateViewSqlAndResultColumnTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public final class Integer {}");
        myFixture.addClass("package java.math; public class BigDecimal {}");
        myFixture.addClass("package javax.persistence; public @interface Table { String name() default \"\"; }");
        myFixture.addClass("package com.baomidou.mybatisplus.annotation; public @interface TableName { String value() default \"\"; }");
        myFixture.addClass("package demo;\n"
                + "public class Address {\n"
                + "  private String city;\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "import java.math.BigDecimal;\n"
                + "public class ActiveUserSummary {\n"
                + "  private Long id;\n"
                + "  private String userName;\n"
                + "  private String email;\n"
                + "  private BigDecimal totalAmt;\n"
                + "  private Integer orderCnt;\n"
                + "  private Address address;\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "import javax.persistence.Table;\n"
                + "@Table(name = \"v_active_users\")\n"
                + "public class AnnotatedViewDto {\n"
                + "  private Long id;\n"
                + "  private String displayName;\n"
                + "  private String email;\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "public class VActiveUsers {\n"
                + "  private Long id;\n"
                + "  private String displayName;\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "import com.baomidou.mybatisplus.annotation.TableName;\n"
                + "@TableName(\"report_data\")\n"
                + "public class ReportDataDto {\n"
                + "  private Long id;\n"
                + "  private String label;\n"
                + "}\n");
        myFixture.addClass("package demo; public interface UserMapper {}");
        myFixture.enableInspections(new MyBatisSqlInspection());
    }

    private void addBaseTables() {
        myFixture.addFileToProject("db/02_tables.sql",
                "CREATE TABLE users (\n"
                        + "  id BIGINT AUTO_INCREMENT PRIMARY KEY,\n"
                        + "  user_name VARCHAR(64) NOT NULL,\n"
                        + "  email VARCHAR(128),\n"
                        + "  status INT NOT NULL DEFAULT 1\n"
                        + ");\n"
                        + "CREATE TABLE user_order (\n"
                        + "  id BIGINT AUTO_INCREMENT PRIMARY KEY,\n"
                        + "  user_id BIGINT NOT NULL,\n"
                        + "  amount DECIMAL(10, 2) NOT NULL,\n"
                        + "  ship_city VARCHAR(64)\n"
                        + ");\n");
    }

    private List<String> lookupAt(PsiFile file, String snippet, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(snippet);
        assertTrue("Snippet not found: " + snippet, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + delta);
        LookupElement[] items = myFixture.completeBasic();
        if (items == null) return Collections.emptyList();
        return Arrays.stream(items).map(LookupElement::getLookupString).collect(Collectors.toList());
    }

    private List<String> lookupStrings(PsiFile file, String marker) {
        return lookupAt(file, marker, marker.length());
    }

    private List<String> sqlWarnings(PsiFile file) {
        myFixture.openFileInEditor(file.getVirtualFile());
        return myFixture.doHighlighting().stream()
                .map(HighlightInfo::getDescription)
                .filter(d -> d != null && !d.isEmpty())
                .collect(Collectors.toList());
    }

    private PsiReference referenceAt(PsiFile file, String snippet, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(snippet);
        assertTrue("Snippet not found: " + snippet, pos >= 0);
        return file.findReferenceAt(pos + delta);
    }

    private PsiElement resolveAt(PsiFile file, String snippet, int delta) {
        PsiReference ref = referenceAt(file, snippet, delta);
        return ref == null ? null : ref.resolve();
    }

    private String sliceResolvedText(PsiElement resolved) {
        assertNotNull(resolved);
        return resolved.getContainingFile().getText().substring(
                resolved.getTextRange().getStartOffset(), resolved.getTextRange().getEndOffset());
    }

    public void testCreateViewSqlCompletionChecksNavigationDocsAndResultColumns() {
        addBaseTables();
        myFixture.addFileToProject("db/03_views.sql",
                "CREATE OR REPLACE VIEW v_active_users AS\n"
                        + "  SELECT u.id AS uid, u.user_name AS display_name, u.email\n"
                        + "  FROM users u\n"
                        + "  WHERE u.status = 1\n"
                        + "  WITH LOCAL CHECK OPTION;\n"
                        + "\n"
                        + "CREATE ALGORITHM=MERGE DEFINER='root'@'localhost' SQL SECURITY INVOKER\n"
                        + "VIEW v_user_order_stats (user_pk, display_name, order_cnt, total_amt, addr_city) AS\n"
                        + "  SELECT u.id, u.user_name, COUNT(o.id), SUM(o.amount), o.ship_city\n"
                        + "  FROM users u\n"
                        + "  LEFT JOIN user_order o ON o.user_id = u.id\n"
                        + "  GROUP BY u.id, u.user_name, o.ship_city;\n"
                        + "\n"
                        + "CREATE VIEW v_chained_users AS\n"
                        + "  SELECT v.uid, v.display_name AS final_name\n"
                        + "  FROM v_active_users v;\n"
                        + "\n"
                        + "CREATE VIEW v_pair (user_pk, order_pk) AS\n"
                        + "  SELECT u.id, o.id FROM users u JOIN user_order o ON o.user_id = u.id;\n");

        PsiFile xml = myFixture.addFileToProject("ViewMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <sql id='viewFrag'>v_active_users.display_name</sql>\n"
                        + "  <sql id='viewFragComplete'>v_active_users.</sql>\n"
                        + "\n"
                        + "  <!-- 1. ResultMap backed by SELECT from view (with expression + columnPrefix) -->\n"
                        + "  <resultMap id='statsMap' type='demo.ActiveUserSummary'>\n"
                        + "    <id property='id' column='user_pk'/>\n"
                        + "    <result property='userName' column='display_name'/>\n"
                        + "    <result property='orderCnt' column='order_cnt'/>\n"
                        + "    <association property='address' javaType='demo.Address' columnPrefix='addr_'>\n"
                        + "      <result property='city' column='city'/>\n"
                        + "      <result property='city' column='missing_prefixed_view_col'/>\n"
                        + "    </association>\n"
                        + "  </resultMap>\n"
                        + "  <select id='selectStats' resultMap='statsMap'>\n"
                        + "    SELECT * FROM v_user_order_stats\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 2. Cross-layer <id> non-PK and Java/SQL type mismatch through chained view -->\n"
                        + "  <resultMap id='badChainedMap' type='demo.ActiveUserSummary'>\n"
                        + "    <id property='userName' column='final_name'/>\n"
                        + "    <result property='id' column='final_name'/>\n"
                        + "    <result property='email' column='not_in_chained_view'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='selectChained' resultMap='badChainedMap'>\n"
                        + "    SELECT c.uid, c.final_name FROM v_chained_users c\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 3. Local DDL direct view association via @Table and snake_case (no linked <select>) -->\n"
                        + "  <resultMap id='annotatedViewMap' type='demo.AnnotatedViewDto'>\n"
                        + "    <id property='id' column='uid'/>\n"
                        + "    <result property='displayName' column='display_name'/>\n"
                        + "    <result property='email' column='missing_direct_view_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <resultMap id='snakeViewMap' type='demo.VActiveUsers'>\n"
                        + "    <id property='id' column='uid'/>\n"
                        + "    <result property='displayName' column='user_name'/>\n"
                        + "  </resultMap>\n"
                        + "\n"
                        + "  <!-- 4. Valid & invalid SQL queries on views -->\n"
                        + "  <select id='validViewQuery'>\n"
                        + "    SELECT v.uid, v.display_name, p.user_pk, p.order_pk\n"
                        + "    FROM v_active_users v\n"
                        + "    JOIN v_pair p ON p.user_pk = v.uid\n"
                        + "    WHERE v.email = #{email}\n"
                        + "  </select>\n"
                        + "  <select id='invalidViewCols'>\n"
                        + "    SELECT v.user_name, v.ghost_view_col FROM v_active_users v\n"
                        + "  </select>\n"
                        + "  <select id='invalidUnqualViewCol'>\n"
                        + "    SELECT ghost_unqual FROM v_active_users\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 5. Completion probes -->\n"
                        + "  <select id='fromComplete'>SELECT * FROM </select>\n"
                        + "  <select id='joinComplete'>SELECT * FROM users u JOIN </select>\n"
                        + "  <insert id='insertIntoComplete'>INSERT INTO </insert>\n"
                        + "  <update id='updateComplete'>UPDATE  WHERE id = #{id}</update>\n"
                        + "  <select id='qualViewComplete'>SELECT v. FROM v_active_users v</select>\n"
                        + "  <select id='unqualViewComplete'>SELECT  FROM v_active_users</select>\n"
                        + "  <resultMap id='completeDirectViewRm' type='demo.AnnotatedViewDto'>\n"
                        + "    <result property='displayName' column=''/>\n"
                        + "  </resultMap>\n"
                        + "</mapper>\n");

        // 1. FROM / JOIN completion includes views; INSERT INTO / UPDATE excludes views
        List<String> fromItems = lookupStrings(xml, "SELECT * FROM ");
        assertTrue("Expected users table: " + fromItems, fromItems.contains("users"));
        assertTrue("Expected v_active_users view: " + fromItems, fromItems.contains("v_active_users"));
        assertTrue("Expected v_chained_users view: " + fromItems, fromItems.contains("v_chained_users"));

        List<String> joinItems = lookupStrings(xml, "FROM users u JOIN ");
        assertTrue("Expected v_pair view in JOIN: " + joinItems, joinItems.contains("v_pair"));

        List<String> insertItems = lookupStrings(xml, "INSERT INTO ");
        assertTrue("Expected users table in INSERT INTO: " + insertItems, insertItems.contains("users"));
        assertFalse("Views must not be suggested in INSERT INTO: " + insertItems,
                insertItems.contains("v_active_users"));

        List<String> updateItems = lookupStrings(xml, "UPDATE ");
        assertTrue("Expected users table in UPDATE: " + updateItems, updateItems.contains("users"));
        assertFalse("Views must not be suggested in UPDATE: " + updateItems,
                updateItems.contains("v_active_users"));

        // 2. Qualified & unqualified view column completion + standalone <sql> + direct <resultMap> completion
        List<String> qualCols = lookupStrings(xml, "SELECT v.");
        assertTrue("Expected uid: " + qualCols, qualCols.contains("uid"));
        assertTrue("Expected display_name: " + qualCols, qualCols.contains("display_name"));
        assertTrue("Expected email: " + qualCols, qualCols.contains("email"));
        assertFalse("Renamed base column user_name must not leak: " + qualCols, qualCols.contains("user_name"));
        assertFalse("Unprojected status must not leak: " + qualCols, qualCols.contains("status"));

        List<String> unqualCols = lookupAt(xml, "SELECT  FROM v_active_users", "SELECT ".length());
        assertTrue("Expected display_name: " + unqualCols, unqualCols.contains("display_name"));
        assertFalse("Renamed base column user_name must not leak: " + unqualCols, unqualCols.contains("user_name"));

        List<String> fragCols = lookupStrings(xml, "v_active_users.</sql>".substring(0, "v_active_users.".length()));
        assertTrue("Expected display_name in standalone <sql>: " + fragCols, fragCols.contains("display_name"));

        List<String> rmCols = lookupStrings(xml, "<result property='displayName' column='");
        assertTrue("Expected uid in @Table view resultMap: " + rmCols, rmCols.contains("uid"));
        assertTrue("Expected display_name in @Table view resultMap: " + rmCols, rmCols.contains("display_name"));
        assertFalse("Base column user_name must not leak into view resultMap: " + rmCols, rmCols.contains("user_name"));

        // 3. Navigation & Quick Documentation
        PsiElement resolvedView = resolveAt(xml, "FROM v_active_users v\n", 8);
        assertTrue(resolvedView instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("03_views.sql", resolvedView.getContainingFile().getName());
        assertEquals("v_active_users", sliceResolvedText(resolvedView));
        DocumentationProvider viewDocProvider = DocumentationManager.getProviderFromElement(resolvedView);
        String viewDoc = viewDocProvider.generateDoc(resolvedView, null);
        assertNotNull(viewDoc);
        assertTrue(viewDoc, viewDoc.contains("Local DDL View: v_active_users"));
        assertTrue(viewDoc, viewDoc.contains("display_name"));
        assertTrue(viewDoc, viewDoc.contains("users.user_name"));

        // Chained view column jumps to base DDL column users.user_name
        PsiElement resolvedChained = resolveAt(xml, "c.final_name", 4);
        assertTrue(resolvedChained instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("02_tables.sql", resolvedChained.getContainingFile().getName());
        assertEquals("user_name", sliceResolvedText(resolvedChained));
        String colDoc = DocumentationManager.getProviderFromElement(resolvedChained).generateDoc(resolvedChained, null);
        assertNotNull(colDoc);
        assertTrue(colDoc, colDoc.contains("Local DDL Column: users.user_name"));

        // Positional view column list disambiguates u.id vs o.id
        PsiElement userPk = resolveAt(xml, "p.user_pk", 4);
        PsiElement orderPk = resolveAt(xml, "p.order_pk", 4);
        assertEquals("id", sliceResolvedText(userPk));
        assertEquals("id", sliceResolvedText(orderPk));
        assertFalse("p.user_pk and p.order_pk must resolve to distinct DDL id declarations",
                userPk.getTextRange().equals(orderPk.getTextRange()));

        // Standalone <sql> view column jumps to users.user_name
        assertEquals("user_name", sliceResolvedText(resolveAt(xml, "v_active_users.display_name", 18)));

        // ResultMap column on direct @Table view and on SELECT-backed view jumps to base DDL column
        assertEquals("user_name", sliceResolvedText(resolveAt(xml, "property='displayName' column='display_name'", 34)));
        assertEquals("ship_city", sliceResolvedText(resolveAt(xml, "property='city' column='city'", 25)));
        // Expression column order_cnt has no single base DDL column -> stays silent (no bogus jump)
        assertNull("Expression view column order_cnt must not jump to a base DDL column",
                resolveAt(xml, "column='order_cnt'", 10));

        // 4. Static checks (positive & negative)
        List<String> warnings = sqlWarnings(xml);
        assertFalse("Views must not trigger Table not found: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("not found in local schema")));
        assertTrue("Expected v.user_name warning on view: " + warnings,
                warnings.contains("Column 'user_name' not found in view 'v_active_users'"));
        assertTrue("Expected v.ghost_view_col warning on view: " + warnings,
                warnings.contains("Column 'ghost_view_col' not found in view 'v_active_users'"));
        assertTrue("Expected unqualified ghost_unqual warning on view: " + warnings,
                warnings.contains("Column 'ghost_unqual' not found in view 'v_active_users'"));
        assertTrue("Expected missing_prefixed_view_col warning: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'missing_prefixed_view_col'")));
        assertTrue("Expected not_in_chained_view warning: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'not_in_chained_view'")));
        assertTrue("Expected cross-layer <id> non-PK warning through chained view: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("<id> column 'user_name' is not a PRIMARY KEY in table 'users'")));
        assertTrue("Expected cross-layer Long vs VARCHAR type warning through chained view: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("incompatible with column 'user_name'")));
        assertTrue("Expected missing_direct_view_col warning on @Table view: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'missing_direct_view_col'")));
        assertTrue("Expected user_name warning on snake_case VActiveUsers view: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'user_name'")));
        assertEquals("Unexpected extra warnings: " + warnings, 9, warnings.size());
    }

    public void testMultiFileOrderIndependenceAndLiveUnsavedEditInvalidation() {
        // Alphabetically BEFORE 02_tables.sql and 03_alter.sql!
        PsiFile viewsFile = myFixture.addFileToProject("db/01_views.sql",
                "CREATE VIEW v_tier2 AS SELECT t.uid, t.phone_no FROM v_tier1 t;\n"
                        + "CREATE VIEW v_tier1 AS SELECT u.id AS uid, u.phone AS phone_no FROM users u;\n"
                        + "CREATE VIEW v_star_users AS SELECT * FROM users;\n");
        addBaseTables();
        PsiFile alterFile = myFixture.addFileToProject("db/03_alter.sql",
                "ALTER TABLE users ADD COLUMN phone VARCHAR(32);\n");

        PsiFile xml = myFixture.addFileToProject("MultiFileViewMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <resultMap id='tier2Map' type='demo.ActiveUserSummary'>\n"
                        + "    <id property='id' column='uid'/>\n"
                        + "    <result property='userName' column='phone_no'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='queryTier2' resultMap='tier2Map'>\n"
                        + "    SELECT * FROM v_tier2\n"
                        + "  </select>\n"
                        + "  <select id='queryTier2Explicit'>\n"
                        + "    SELECT v.uid, v.phone_no FROM v_tier2 v\n"
                        + "  </select>\n"
                        + "  <select id='queryStar'>\n"
                        + "    SELECT s.phone FROM v_star_users s\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // Order-independent resolution across 3 files: zero warnings, phone_no traces to ALTER TABLE users.phone
        assertEmpty("Cross-file views defined before tables/alters must resolve cleanly", sqlWarnings(xml));
        PsiElement resolvedPhone = resolveAt(xml, "v.phone_no", 4);
        assertEquals("03_alter.sql", resolvedPhone.getContainingFile().getName());
        assertEquals("phone", sliceResolvedText(resolvedPhone));
        assertEquals("phone", sliceResolvedText(resolveAt(xml, "column='phone_no'", 10)));

        // 1. Live unsaved edit in 01_views.sql renames alias phone_no -> contact_phone
        Document viewDoc = FileDocumentManager.getInstance().getDocument(viewsFile.getVirtualFile());
        assertNotNull(viewDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                viewDoc.setText(viewDoc.getText()
                        .replace("SELECT t.uid, t.phone_no FROM v_tier1 t",
                                "SELECT t.uid, t.contact_phone FROM v_tier1 t")
                        .replace("u.phone AS phone_no", "u.phone AS contact_phone")));
        PsiDocumentManager.getInstance(getProject()).commitDocument(viewDoc);

        List<String> afterViewEdit = sqlWarnings(xml);
        assertTrue("Unsaved view edit must invalidate SQL checks: " + afterViewEdit,
                afterViewEdit.contains("Column 'phone_no' not found in view 'v_tier2'"));
        assertTrue("Unsaved view edit must invalidate <resultMap> checks: " + afterViewEdit,
                afterViewEdit.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'phone_no'")));

        // 2. Live unsaved edit in 03_alter.sql drops 'phone' -> SELECT * view must immediately drop 'phone'
        Document alterDoc = FileDocumentManager.getInstance().getDocument(alterFile.getVirtualFile());
        assertNotNull(alterDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                alterDoc.setText(alterDoc.getText() + "\nALTER TABLE users DROP COLUMN phone;\n"));
        PsiDocumentManager.getInstance(getProject()).commitDocument(alterDoc);

        List<String> afterAlterEdit = sqlWarnings(xml);
        assertTrue("Unsaved ALTER DROP COLUMN must invalidate SELECT * view: " + afterAlterEdit,
                afterAlterEdit.contains("Column 'phone' not found in view 'v_star_users'"));
    }

    public void testTableViewNameConflictDuplicateViewsAndSchemaQualification() {
        addBaseTables();
        myFixture.addFileToProject("db/conflict_a.sql",
                "CREATE TABLE report_data (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  table_only VARCHAR(32)\n"
                        + ");\n"
                        + "CREATE VIEW v_dup AS SELECT u.id, u.user_name FROM users u;\n"
                        + "CREATE TABLE s1.scoped_rel (id BIGINT PRIMARY KEY, s1_col VARCHAR(32));\n");
        myFixture.addFileToProject("db/conflict_b.sql",
                "CREATE VIEW report_data AS SELECT u.id, u.email AS view_only FROM users u;\n"
                        + "CREATE VIEW v_dup AS SELECT o.id, o.ship_city FROM user_order o;\n"
                        + "CREATE VIEW s2.scoped_rel AS SELECT u.id, u.user_name AS s2_col FROM users u;\n");

        PsiFile xml = myFixture.addFileToProject("ConflictMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <!-- 1. Table/view same-name conflict fails closed silently -->\n"
                        + "  <resultMap id='conflictSelectMap' type='demo.ReportDataDto'>\n"
                        + "    <result property='label' column='any_conflict_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='queryConflict' resultMap='conflictSelectMap'>\n"
                        + "    SELECT r.id, r.table_only, r.view_only, r.anything FROM report_data r\n"
                        + "  </select>\n"
                        + "  <resultMap id='conflictDirectMap' type='demo.ReportDataDto'>\n"
                        + "    <result property='label' column='anything_direct'/>\n"
                        + "  </resultMap>\n"
                        + "  <insert id='insertConflict'>\n"
                        + "    INSERT INTO report_data (any_col) VALUES (#{v})\n"
                        + "  </insert>\n"
                        + "  <select id='completeConflict'>SELECT r. FROM report_data r</select>\n"
                        + "\n"
                        + "  <!-- 2. Duplicate view across two files fails closed silently -->\n"
                        + "  <resultMap id='dupViewMap' type='demo.ActiveUserSummary'>\n"
                        + "    <result property='userName' column='any_dup_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='queryDupView' resultMap='dupViewMap'>\n"
                        + "    SELECT d.anything FROM v_dup d\n"
                        + "  </select>\n"
                        + "  <select id='completeDupView'>SELECT d. FROM v_dup d</select>\n"
                        + "\n"
                        + "  <!-- 3. Schema-qualified disambiguation vs unqualified conflict -->\n"
                        + "  <select id='unqualScopedConflict'>SELECT x.anything FROM scoped_rel x</select>\n"
                        + "  <select id='qualTableOk'>SELECT t.s1_col, t.bad_s1 FROM s1.scoped_rel t</select>\n"
                        + "  <select id='qualViewOk'>SELECT v.s2_col, v.bad_s2 FROM s2.scoped_rel v</select>\n"
                        + "</mapper>\n");

        // 1. Completion shielded on table/view conflict & duplicate view
        assertEmpty("Table/view conflict must shield column completion",
                lookupStrings(xml, "SELECT r."));
        assertEmpty("Duplicate view must shield column completion",
                lookupStrings(xml, "SELECT d."));

        // 2. Navigation on conflicting/duplicate relation is poly-variant (resolve() == null, 2 targets);
        //    column navigation is silenced
        PsiReference conflictRelRef = referenceAt(xml, "FROM report_data r", 6);
        assertNotNull(conflictRelRef);
        assertNull("Ambiguous table/view conflict must return null from resolve()", conflictRelRef.resolve());
        assertEquals(2, ((PsiPolyVariantReference) conflictRelRef).multiResolve(false).length);
        assertNull("Column on conflicting table/view must not resolve", resolveAt(xml, "r.table_only", 4));

        PsiReference dupViewRef = referenceAt(xml, "FROM v_dup d", 6);
        assertNotNull(dupViewRef);
        assertNull("Duplicate view must return null from resolve()", dupViewRef.resolve());
        assertEquals(2, ((PsiPolyVariantReference) dupViewRef).multiResolve(false).length);

        // Schema-qualified s2.scoped_rel resolves uniquely to view column users.user_name
        assertEquals("user_name", sliceResolvedText(resolveAt(xml, "v.s2_col", 4)));
        assertEquals("s1_col", sliceResolvedText(resolveAt(xml, "t.s1_col", 4)));

        // 3. Inspections: ONLY bad_s1 and bad_s2 should warn; all conflicts & duplicates stay silent!
        List<String> warnings = sqlWarnings(xml);
        assertTrue("Expected bad_s1 on qualified table: " + warnings,
                warnings.contains("Column 'bad_s1' not found in table 'scoped_rel'"));
        assertTrue("Expected bad_s2 on qualified view: " + warnings,
                warnings.contains("Column 'bad_s2' not found in view 'scoped_rel'"));
        assertEquals("All table/view conflicts and duplicate views must remain silent: " + warnings,
                2, warnings.size());
    }

    public void testCyclesAmbiguitiesUnknownSourcesAndFailClosedViews() {
        addBaseTables();
        StringBuilder deepViews = new StringBuilder();
        deepViews.append("CREATE VIEW v_depth_0 AS SELECT id FROM users;\n");
        for (int i = 1; i <= 18; i++) {
            deepViews.append("CREATE VIEW v_depth_").append(i)
                    .append(" AS SELECT id FROM v_depth_").append(i - 1).append(";\n");
        }
        myFixture.addFileToProject("db/edge_views_a.sql",
                "CREATE VIEW v_self AS SELECT id FROM v_self;\n"
                        + "CREATE VIEW v_cycle_a AS SELECT id FROM v_cycle_b;\n"
                        + "CREATE VIEW v_uses_cycle AS SELECT id FROM v_cycle_a;\n"
                        + "CREATE VIEW v_dup_cols AS SELECT u.id, o.id, u.user_name FROM users u JOIN user_order o ON o.user_id = u.id;\n"
                        + "CREATE VIEW v_dup_explicit (x, x, uname) AS SELECT u.id, u.email, u.user_name FROM users u;\n"
                        + "CREATE VIEW v_unknown_tbl AS SELECT id, name FROM nonexistent_table;\n"
                        + "CREATE VIEW v_partial_unknown AS SELECT u.id, g.val FROM users u JOIN nonexistent_table g ON g.id = u.id;\n"
                        + "CREATE VIEW v_union_mixed AS SELECT u.id, u.user_name AS label FROM users u UNION ALL SELECT o.id, o.ship_city AS label FROM user_order o;\n"
                        + "CREATE VIEW v_union_mismatch AS SELECT id, user_name FROM users UNION ALL SELECT id FROM user_order;\n"
                        + "CREATE VIEW v_col_mismatch (a, b, c) AS SELECT id, user_name FROM users;\n"
                        + "CREATE VIEW v_templated AS SELECT id FROM ${schema_var}.users;\n"
                        + "CREATE MATERIALIZED VIEW mv_ignored AS SELECT id FROM users;\n"
                        + deepViews);
        myFixture.addFileToProject("db/edge_views_b.sql",
                "CREATE VIEW v_cycle_b AS SELECT id FROM v_cycle_a;\n");

        PsiFile xml = myFixture.addFileToProject("EdgeViewMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <!-- Cycles & deep chain: silent -->\n"
                        + "  <resultMap id='cycleRm' type='demo.ActiveUserSummary'>\n"
                        + "    <result property='userName' column='any_cycle_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='qSelf' resultMap='cycleRm'>SELECT s.id, s.anything FROM v_self s</select>\n"
                        + "  <select id='qMutual'>SELECT a.anything FROM v_cycle_a a</select>\n"
                        + "  <select id='qUsesCycle'>SELECT c.anything FROM v_uses_cycle c</select>\n"
                        + "  <select id='qDeep'>SELECT d.id, d.anything FROM v_depth_18 d</select>\n"
                        + "  <select id='completeCycle'>SELECT a. FROM v_cycle_a a</select>\n"
                        + "\n"
                        + "  <!-- Ambiguous/duplicate columns in view: ambiguous column silent & shielded, unique column works -->\n"
                        + "  <resultMap id='dupColRm' type='demo.ActiveUserSummary'>\n"
                        + "    <id property='id' column='id'/>\n"
                        + "    <result property='userName' column='user_name'/>\n"
                        + "    <result property='email' column='missing_in_dup_view'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='qDupCols' resultMap='dupColRm'>\n"
                        + "    SELECT v.id, v.user_name, v.ghost_dup_col FROM v_dup_cols v\n"
                        + "  </select>\n"
                        + "  <select id='completeDupCols'>SELECT v. FROM v_dup_cols v</select>\n"
                        + "  <select id='qDupExplicit'>SELECT e.x, e.uname FROM v_dup_explicit e</select>\n"
                        + "\n"
                        + "  <!-- Unknown sources, arity mismatches, templated view: fail-closed silent -->\n"
                        + "  <resultMap id='unknownRm' type='demo.ActiveUserSummary'>\n"
                        + "    <result property='userName' column='any_unknown_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='qUnknownTbl' resultMap='unknownRm'>SELECT u.id, u.anything FROM v_unknown_tbl u</select>\n"
                        + "  <select id='qPartialUnknown'>SELECT p.anything FROM v_partial_unknown p</select>\n"
                        + "  <select id='qUnionMismatch'>SELECT m.anything FROM v_union_mismatch m</select>\n"
                        + "  <select id='qColMismatch'>SELECT c.anything FROM v_col_mismatch c</select>\n"
                        + "  <select id='qTemplated'>SELECT t.anything FROM v_templated t</select>\n"
                        + "  <select id='completeUnknown'>SELECT u. FROM v_unknown_tbl u</select>\n"
                        + "\n"
                        + "  <!-- Mixed-source UNION view: exposed labels valid, lineage cleared (no fake nav or PK/type warning) -->\n"
                        + "  <resultMap id='unionMixedRm' type='demo.ActiveUserSummary'>\n"
                        + "    <id property='id' column='label'/>\n"
                        + "    <result property='userName' column='label'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='qUnionMixed' resultMap='unionMixedRm'>\n"
                        + "    SELECT um.id, um.label FROM v_union_mixed um\n"
                        + "  </select>\n"
                        + "  <select id='completeUnionMixed'>SELECT um. FROM v_union_mixed um</select>\n"
                        + "</mapper>\n");

        // Completion checks
        assertEmpty("Cyclic view must not suggest columns", lookupStrings(xml, "SELECT a."));
        assertEmpty("Unknown-source view must not suggest speculative columns", lookupStrings(xml, "SELECT u."));

        List<String> dupCols = lookupStrings(xml, "SELECT v.");
        assertTrue("Unambiguous user_name must still be suggested: " + dupCols, dupCols.contains("user_name"));
        assertFalse("Duplicate id must be shielded from view completion: " + dupCols, dupCols.contains("id"));

        List<String> unionCols = lookupStrings(xml, "SELECT um.");
        assertTrue("Expected id from UNION view: " + unionCols, unionCols.contains("id"));
        assertTrue("Expected label from UNION view: " + unionCols, unionCols.contains("label"));

        // Navigation checks
        assertNull("Duplicate view column v.id must not jump to one DDL column",
                resolveAt(xml, "SELECT v.id, v.user_name", 9));
        assertEquals("Unambiguous v.user_name must jump to users.user_name",
                "user_name", sliceResolvedText(resolveAt(xml, "SELECT v.id, v.user_name", 16)));
        assertNull("Duplicate explicit view column e.x must not resolve",
                resolveAt(xml, "SELECT e.x, e.uname", 9));
        assertEquals("Unambiguous e.uname must jump to users.user_name",
                "user_name", sliceResolvedText(resolveAt(xml, "SELECT e.x, e.uname", 14)));
        assertNull("Mixed-source UNION view column um.label must not jump to one DDL column",
                resolveAt(xml, "SELECT um.id, um.label", 18));
        assertNull("MATERIALIZED VIEW must not be parsed as a simple static view",
                LocalSchemaIndex.getSchema(getProject()).findView("mv_ignored"));

        // Inspection checks: ONLY ghost_dup_col and missing_in_dup_view should warn!
        List<String> warnings = sqlWarnings(xml);
        assertTrue("Expected ghost_dup_col warning on v_dup_cols: " + warnings,
                warnings.contains("Column 'ghost_dup_col' not found in view 'v_dup_cols'"));
        assertTrue("Expected missing_in_dup_view warning on dupColRm: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'missing_in_dup_view'")));
        assertEquals("Cycles, deep chains, unknown sources, mismatches, templates, and mixed UNION lineage must stay silent: "
                + warnings, 2, warnings.size());
    }

    public void testViewsAreNeverTreatedAsWritableTablesForCrudGeneration() {
        PsiFile viewOnlyDdl = myFixture.addFileToProject("db/view_only.sql",
                "CREATE VIEW v_only_users AS SELECT id, user_name FROM users;\n");
        PsiFile mixedDdl = myFixture.addFileToProject("db/mixed_schema.sql",
                "CREATE TABLE users (\n"
                        + "  id BIGINT AUTO_INCREMENT PRIMARY KEY,\n"
                        + "  user_name VARCHAR(64) NOT NULL\n"
                        + ");\n"
                        + "CREATE VIEW v_active_users AS SELECT id, user_name FROM users;\n");

        // 1. LocalSchema.allTables() and findTable() never include views
        LocalSchemaModel.LocalSchema schema = LocalSchemaIndex.getSchema(getProject());
        assertNotNull(schema.findTable("users"));
        assertNull("View must not appear in findTable()", schema.findTable("v_active_users"));
        assertNull("View-only DDL must not appear in findTable()", schema.findTable("v_only_users"));
        assertTrue("allTables() must contain only real CREATE TABLEs",
                schema.allTables().stream().noneMatch(t -> t.name.startsWith("v_")));
        assertNotNull("Views are still indexed separately via findView()", schema.findView("v_active_users"));

        // 2. View-only DDL file: GenerateCrudFromDdlIntention unavailable & planFromDdlAtOffset refuses
        myFixture.openFileInEditor(viewOnlyDdl.getVirtualFile());
        int viewPos = viewOnlyDdl.getText().indexOf("v_only_users");
        myFixture.getEditor().getCaretModel().moveToOffset(viewPos + 2);
        List<IntentionAction> intentions = myFixture.filterAvailableIntentions(GenerateCrudFromDdlIntention.TEXT);
        assertEmpty("Generate CRUD intention must NOT be available on view-only DDL", intentions);
        assertNull(CrudCodeGenerator.findDdlTableNameAtOffset(viewOnlyDdl, viewPos));
        GenerationPlan viewOnlyPlan = CrudCodeGenerator.planFromDdlAtOffset(viewOnlyDdl, viewPos);
        assertFalse("CRUD plan on view-only DDL must be refused", viewOnlyPlan.isApplicable());
        assertNotNull(viewOnlyPlan.refusalReason);

        // 3. Mixed DDL file: SchemaCatalog only contains real tables; planCrudForTable refuses views
        LocalSchemaModel.LocalSchema mixedSchema = LocalSchemaModel.parseSingleDdl(
                mixedDdl.getVirtualFile(), mixedDdl.getText());
        DatabaseMetadataModel.DataSourceDescriptor desc = new DatabaseMetadataModel.DataSourceDescriptor(
                "local", "local", DatabaseMetadataModel.DataSourceKind.LOCAL_DDL,
                MyBatisSettingsState.PaginationDialect.MYSQL, null, Collections.emptyList(), Collections.emptyList(), true);
        DatabaseMetadataModel.SchemaCatalog catalog = DatabaseMetadataModel.SchemaCatalog.fromLocalSchema(desc, mixedSchema);
        assertNotNull(catalog.findTable("users"));
        assertNull("View must never enter CRUD SchemaCatalog", catalog.findTable("v_active_users"));

        CrudGenerationConfig cfg = CrudGenerationConfig.builder("demo.entity", "demo.mapper").build();
        GenerationPlan viewCrudPlan = CrudCodeGenerator.planCrudForTable(getProject(), catalog, "v_active_users", cfg);
        assertFalse("CRUD generation targeting a view must be refused", viewCrudPlan.isApplicable());
        assertNotNull(viewCrudPlan.refusalReason);

        // 4. INSERT into a view does not emit base-table NOT NULL or useGeneratedKeys warnings
        PsiFile insertViewXml = myFixture.addFileToProject("InsertViewMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <insert id='insView' useGeneratedKeys='true' keyColumn='id'>\n"
                        + "    INSERT INTO v_active_users (id) VALUES (#{id})\n"
                        + "  </insert>\n"
                        + "  <insert id='insViewBadCol'>\n"
                        + "    INSERT INTO v_active_users (ghost_col) VALUES (#{x})\n"
                        + "  </insert>\n"
                        + "</mapper>\n");
        List<String> warnings = sqlWarnings(insertViewXml);
        assertEquals("Only ghost_col should warn on view INSERT (no NOT NULL / generated-key false positives): "
                + warnings, 1, warnings.size());
        assertEquals("Column 'ghost_col' not found in view 'v_active_users'", warnings.get(0));
    }

    public void testCteWildcardAliasAndUnknownSourceViewsStayConsistent() {
        addBaseTables();
        myFixture.addFileToProject("db/nested_views.sql",
                "CREATE VIEW v_star_alias (star_id, star_name, star_email, star_status) AS\n"
                        + "  SELECT * FROM users;\n"
                        + "CREATE VIEW v_cte_chain (cid, cname, cemail) AS\n"
                        + "  WITH active AS (\n"
                        + "    SELECT u.id, u.user_name, u.email FROM users u WHERE u.status = 1\n"
                        + "  )\n"
                        + "  SELECT a.id, a.user_name AS display_name, a.email FROM active a;\n"
                        + "CREATE VIEW v_on_cte AS\n"
                        + "  SELECT c.cid, c.cname, c.cemail FROM v_cte_chain c;\n"
                        + "CREATE VIEW v_wild_on_view AS\n"
                        + "  SELECT * FROM v_on_cte;\n"
                        + "CREATE VIEW v_bad_col AS\n"
                        + "  SELECT u.id, u.ghost_col AS ghost_alias FROM users u;\n"
                        + "CREATE VIEW v_bad_col_explicit (x, y) AS\n"
                        + "  SELECT u.id, u.ghost_other FROM users u;\n"
                        + "CREATE VIEW v_bad_col_in_cte AS\n"
                        + "  WITH bad(x, y) AS (SELECT u.id, u.ghost_cte FROM users u)\n"
                        + "  SELECT b.x, b.y FROM bad b;\n"
                        + "CREATE VIEW v_bad_alias_qual AS\n"
                        + "  SELECT unknown_alias.id FROM users u;\n"
                        + "CREATE VIEW v_set_bad AS\n"
                        + "  SELECT u.id, u.user_name FROM users u\n"
                        + "  UNION ALL SELECT o.id, o.ghost_union FROM user_order o;\n");

        PsiFile xml = myFixture.addFileToProject("NestedViewMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <resultMap id='starMap' type='demo.ActiveUserSummary'>\n"
                        + "    <id property='id' column='star_id'/>\n"
                        + "    <result property='userName' column='star_name'/>\n"
                        + "    <result property='email' column='star_email'/>\n"
                        + "    <result property='totalAmt' column='missing_star_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='qStarMap' resultMap='starMap'>SELECT * FROM v_star_alias</select>\n"
                        + "  <resultMap id='completeStarRm' type='demo.ActiveUserSummary'>\n"
                        + "    <result property='userName' column=''/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='qCompleteStarRm' resultMap='completeStarRm'>SELECT * FROM v_star_alias</select>\n"
                        + "\n"
                        + "  <resultMap id='cteMap' type='demo.ActiveUserSummary'>\n"
                        + "    <id property='id' column='cid'/>\n"
                        + "    <result property='userName' column='cname'/>\n"
                        + "    <result property='email' column='cemail'/>\n"
                        + "    <result property='totalAmt' column='missing_cte_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='qCteMap' resultMap='cteMap'>SELECT * FROM v_cte_chain</select>\n"
                        + "\n"
                        + "  <resultMap id='badViewMap' type='demo.ActiveUserSummary'>\n"
                        + "    <result property='userName' column='ghost_alias'/>\n"
                        + "    <result property='email' column='missing_bad_view_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='qBadViewMap' resultMap='badViewMap'>SELECT * FROM v_bad_col</select>\n"
                        + "\n"
                        + "  <select id='qStarAlias'>SELECT saw.star_id, saw.star_name FROM v_star_alias saw</select>\n"
                        + "  <select id='qCteChain'>SELECT cc.cname FROM v_cte_chain cc</select>\n"
                        + "  <select id='qOnCte'>SELECT oc.cemail FROM v_on_cte oc</select>\n"
                        + "  <select id='qWildOnView'>SELECT wv.cid, wv.cname FROM v_wild_on_view wv</select>\n"
                        + "  <select id='qBadCol'>SELECT b.ghost_alias FROM v_bad_col b</select>\n"
                        + "  <select id='qBadExplicit'>SELECT b.x, b.y FROM v_bad_col_explicit b</select>\n"
                        + "  <select id='qBadCte'>SELECT b.x FROM v_bad_col_in_cte b</select>\n"
                        + "  <select id='qBadAlias'>SELECT b.id FROM v_bad_alias_qual b</select>\n"
                        + "  <select id='qBadSet'>SELECT b.id FROM v_set_bad b</select>\n"
                        + "\n"
                        + "  <select id='completeStar'>SELECT saw. FROM v_star_alias saw</select>\n"
                        + "  <select id='completeCte'>SELECT cc. FROM v_cte_chain cc</select>\n"
                        + "  <select id='completeWild'>SELECT wv. FROM v_wild_on_view wv</select>\n"
                        + "  <select id='completeBad1'>SELECT b. FROM v_bad_col b</select>\n"
                        + "  <select id='completeBad2'>SELECT b. FROM v_bad_col_explicit b</select>\n"
                        + "  <select id='completeBad3'>SELECT b. FROM v_bad_col_in_cte b</select>\n"
                        + "  <select id='completeBad4'>SELECT b. FROM v_bad_alias_qual b</select>\n"
                        + "  <select id='completeBad5'>SELECT b. FROM v_set_bad b</select>\n"
                        + "</mapper>\n");

        List<String> starCols = lookupAt(xml, "SELECT saw. FROM v_star_alias saw", "SELECT saw.".length());
        assertTrue("Expected star view columns: " + starCols,
                starCols.containsAll(Arrays.asList("star_id", "star_name", "star_email")));
        assertFalse("Renamed base columns must not leak: " + starCols,
                starCols.contains("id") || starCols.contains("user_name") || starCols.contains("email"));

        List<String> cteCols = lookupAt(xml, "SELECT cc. FROM v_cte_chain cc", "SELECT cc.".length());
        assertTrue("Expected CTE-backed view columns: " + cteCols,
                cteCols.containsAll(Arrays.asList("cid", "cname", "cemail")));
        assertFalse("Renamed CTE-backed base column must not leak: " + cteCols, cteCols.contains("user_name"));

        List<String> wildCols = lookupAt(xml, "SELECT wv. FROM v_wild_on_view wv", "SELECT wv.".length());
        assertTrue("SELECT * over a view chain must expose view outputs: " + wildCols,
                wildCols.containsAll(Arrays.asList("cid", "cname", "cemail")));

        List<String> rmCols = lookupStrings(xml, "<result property='userName' column='");
        assertTrue("ResultMap column completion through view: " + rmCols,
                rmCols.containsAll(Arrays.asList("star_id", "star_name", "star_email")));
        assertFalse("ResultMap completion must not leak base column: " + rmCols, rmCols.contains("user_name"));

        for (String marker : Arrays.asList("SELECT b. FROM v_bad_col b",
                "SELECT b. FROM v_bad_col_explicit b", "SELECT b. FROM v_bad_col_in_cte b",
                "SELECT b. FROM v_bad_alias_qual b", "SELECT b. FROM v_set_bad b")) {
            int pos = xml.getText().indexOf(marker);
            assertTrue("Marker not found: " + marker, pos >= 0);
            assertEmpty("Unverifiable view must not complete columns: " + marker,
                    lookupAt(xml, marker, "SELECT b.".length()));
        }

        assertEquals("user_name", sliceResolvedText(resolveAt(xml, "saw.star_name", 4)));
        assertEquals("id", sliceResolvedText(resolveAt(xml, "saw.star_id", 4)));
        assertEquals("user_name", sliceResolvedText(resolveAt(xml, "cc.cname", 3)));
        assertEquals("email", sliceResolvedText(resolveAt(xml, "oc.cemail", 3)));
        assertEquals("id", sliceResolvedText(resolveAt(xml, "wv.cid", 3)));
        assertEquals("user_name", sliceResolvedText(resolveAt(xml, "column='star_name'", 10)));
        assertNull("Unknown base column in view must not expose lineage",
                resolveAt(xml, "b.ghost_alias FROM v_bad_col", 4));
        assertNull(resolveAt(xml, "b.x, b.y FROM v_bad_col_explicit", 2));
        assertNull(resolveAt(xml, "b.x FROM v_bad_col_in_cte", 2));
        assertNull(resolveAt(xml, "b.id FROM v_bad_alias_qual", 2));
        assertNull(resolveAt(xml, "b.id FROM v_set_bad", 2));

        List<String> warnings = sqlWarnings(xml);
        assertTrue("Expected missing star resultMap column: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'missing_star_col'")));
        assertTrue("Expected missing CTE-backed resultMap column: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'missing_cte_col'")));
        assertFalse("Valid view columns must not warn: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("'star_id'") || w.contains("'star_name'")
                        || w.contains("'star_email'") || w.contains("'cid'") || w.contains("'cname'")));
        assertEquals("Invalid views must fail closed silently for downstream queries/resultMaps: " + warnings,
                2, warnings.size());
    }

    public void testSchemaQualifiedViewQuickDocAndDuplicateViewDocFailClosed() {
        addBaseTables();
        myFixture.addFileToProject("db/qualified_views.sql",
                "CREATE VIEW s1.v_same AS SELECT u.id AS a_id, u.user_name AS a_name FROM users u;\n"
                        + "CREATE VIEW s2.v_same AS SELECT u.id AS b_id, u.email AS b_email FROM users u;\n"
                        + "CREATE VIEW v_duponly AS SELECT u.id AS d_id FROM users u;\n"
                        + "CREATE VIEW v_duponly AS SELECT u.email AS d_email FROM users u;\n");

        PsiFile xml = myFixture.addFileToProject("QualifiedViewMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <select id='qS1'>SELECT x.a_id, x.a_name FROM s1.v_same x</select>\n"
                        + "  <select id='qS2'>SELECT x.b_id, x.b_email FROM s2.v_same x</select>\n"
                        + "  <select id='qS2Missing'>SELECT x.missing_s2 FROM s2.v_same x</select>\n"
                        + "  <select id='qAmb'>SELECT x.anything FROM v_same x</select>\n"
                        + "  <select id='qDup'>SELECT x.d_id FROM v_duponly x</select>\n"
                        + "  <select id='completeS2'>SELECT x. FROM s2.v_same x</select>\n"
                        + "  <select id='completeAmb'>SELECT x. FROM v_same x</select>\n"
                        + "  <select id='completeDup'>SELECT x. FROM v_duponly x</select>\n"
                        + "</mapper>\n");

        List<String> s2Cols = lookupAt(xml, "SELECT x. FROM s2.v_same x", "SELECT x.".length());
        assertTrue("Schema-qualified view completion: " + s2Cols,
                s2Cols.containsAll(Arrays.asList("b_id", "b_email")));
        assertFalse("Other schema's view columns must not leak: " + s2Cols, s2Cols.contains("a_id"));
        assertEmpty("Unqualified duplicate-simple-name views must fail closed",
                lookupAt(xml, "SELECT x. FROM v_same x", "SELECT x.".length()));
        assertEmpty("Duplicate unqualified view must fail closed",
                lookupAt(xml, "SELECT x. FROM v_duponly x", "SELECT x.".length()));

        assertEquals("id", sliceResolvedText(resolveAt(xml, "x.a_id", 2)));
        assertEquals("email", sliceResolvedText(resolveAt(xml, "x.b_email", 2)));
        assertNull("Unqualified view name matching two schemas must be ambiguous",
                resolveAt(xml, "FROM v_same x", 6));

        PsiElement s1View = resolveAt(xml, "s1.v_same x", 5);
        PsiElement s2View = resolveAt(xml, "s2.v_same x", 5);
        assertTrue(s1View instanceof LocalSchemaModel.SchemaNavigationElement);
        assertTrue(s2View instanceof LocalSchemaModel.SchemaNavigationElement);
        String s1Doc = DocumentationManager.getProviderFromElement(s1View).generateDoc(s1View, null);
        String s2Doc = DocumentationManager.getProviderFromElement(s2View).generateDoc(s2View, null);
        assertNotNull(s1Doc);
        assertNotNull(s2Doc);
        assertTrue("s1 view doc must describe s1 definition: " + s1Doc,
                s1Doc.contains("Local DDL View: v_same") && s1Doc.contains("a_id") && s1Doc.contains("a_name"));
        assertFalse("s1 view doc must not show s2 columns: " + s1Doc, s1Doc.contains("b_id"));
        assertTrue("s2 view doc must describe s2 definition: " + s2Doc,
                s2Doc.contains("Local DDL View: v_same") && s2Doc.contains("b_id") && s2Doc.contains("b_email"));
        assertFalse("s2 view doc must not show s1 columns: " + s2Doc, s2Doc.contains("a_id"));

        PsiReference dupRef = referenceAt(xml, "FROM v_duponly x", 6);
        assertNotNull(dupRef);
        assertNull("Duplicate view name must be ambiguous", dupRef.resolve());
        ResolveResult[] dupTargets = ((PsiPolyVariantReference) dupRef).multiResolve(false);
        assertEquals(2, dupTargets.length);
        for (ResolveResult target : dupTargets) {
            String dupDoc = DocumentationManager.getProviderFromElement(target.getElement())
                    .generateDoc(target.getElement(), null);
            assertNotNull(dupDoc);
            assertTrue(dupDoc, dupDoc.contains("Local DDL View: v_duponly"));
            assertFalse("Duplicate view doc must stay fail-closed without guessed columns: " + dupDoc,
                    dupDoc.contains("d_id") || dupDoc.contains("d_email"));
        }

        List<String> warnings = sqlWarnings(xml);
        assertTrue("Expected missing column warning on qualified s2 view: " + warnings,
                warnings.contains("Column 'missing_s2' not found in view 'v_same'"));
        assertEquals("Qualified valid/ambiguous/duplicate queries must stay otherwise silent: " + warnings,
                1, warnings.size());
    }

    public void testViewExplicitOutputEdgesAndReadOnlyDeleteCompletion() {
        addBaseTables();
        myFixture.addFileToProject("db/edge_output_views.sql",
                "CREATE VIEW v_const_explicit (one, two) AS SELECT 1, 'x';\n"
                        + "CREATE VIEW v_union_explicit (uid, uname) AS\n"
                        + "  SELECT u.id, u.user_name FROM users u\n"
                        + "  UNION ALL SELECT o.id, o.ship_city FROM user_order o;\n"
                        + "CREATE VIEW v_star_explicit (e_id, e_mail) AS\n"
                        + "  SELECT * FROM (SELECT u.id, u.email FROM users u) d;\n"
                        + "CREATE VIEW v_alias_complex (cid, cname, computed) AS\n"
                        + "  SELECT u.id, u.user_name AS uname, COUNT(*) FROM users u GROUP BY u.id, u.user_name;\n");

        PsiFile xml = myFixture.addFileToProject("ExplicitOutputViewMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <resultMap id='constMap' type='demo.ActiveUserSummary'>\n"
                        + "    <result property='userName' column='one'/>\n"
                        + "    <result property='email' column='two'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='qConst' resultMap='constMap'>SELECT * FROM v_const_explicit</select>\n"
                        + "  <select id='qConstExplicit'>SELECT x.one, x.two FROM v_const_explicit x</select>\n"
                        + "  <select id='qUnion'>SELECT x.uid, x.uname FROM v_union_explicit x</select>\n"
                        + "  <select id='qUnionMissing'>SELECT x.missing_union FROM v_union_explicit x</select>\n"
                        + "  <select id='qStarExplicit'>SELECT x.e_id, x.e_mail FROM v_star_explicit x</select>\n"
                        + "  <select id='qAliasComplex'>SELECT x.cid, x.cname, x.computed FROM v_alias_complex x</select>\n"
                        + "  <select id='completeConst'>SELECT x. FROM v_const_explicit x</select>\n"
                        + "  <select id='completeUnion'>SELECT x. FROM v_union_explicit x</select>\n"
                        + "  <select id='completeStarExplicit'>SELECT x. FROM v_star_explicit x</select>\n"
                        + "  <select id='completeAliasComplex'>SELECT x. FROM v_alias_complex x</select>\n"
                        + "\n"
                        + "  <sql id='delAll'>DELETE FROM </sql>\n"
                        + "  <delete id='delSub'>DELETE FROM users WHERE id IN (SELECT du.id FROM )</delete>\n"
                        + "  <sql id='updTarget'>UPDATE </sql>\n"
                        + "</mapper>\n");

        assertTrue(lookupAt(xml, "SELECT x. FROM v_const_explicit x", "SELECT x.".length())
                .containsAll(Arrays.asList("one", "two")));
        assertTrue(lookupAt(xml, "SELECT x. FROM v_union_explicit x", "SELECT x.".length())
                .containsAll(Arrays.asList("uid", "uname")));
        assertTrue(lookupAt(xml, "SELECT x. FROM v_star_explicit x", "SELECT x.".length())
                .containsAll(Arrays.asList("e_id", "e_mail")));
        assertTrue(lookupAt(xml, "SELECT x. FROM v_alias_complex x", "SELECT x.".length())
                .containsAll(Arrays.asList("cid", "cname", "computed")));

        assertEquals("id", sliceResolvedText(resolveAt(xml, "x.e_id", 2)));
        assertEquals("email", sliceResolvedText(resolveAt(xml, "x.e_mail", 2)));
        assertEquals("user_name", sliceResolvedText(resolveAt(xml, "x.cname, x.computed", 2)));
        assertNull("Constant view column has no base DDL lineage", resolveAt(xml, "x.one, x.two FROM v_const_explicit", 2));
        assertNull("Non-unanimous UNION column has no single DDL lineage",
                resolveAt(xml, "x.uid, x.uname", 2));
        assertNull("Computed view column has no single DDL lineage",
                resolveAt(xml, "x.computed FROM v_alias_complex", 2));

        List<String> deleteItems = lookupStrings(xml, "DELETE FROM ");
        assertTrue("DELETE target completion should include real tables: " + deleteItems, deleteItems.contains("users"));
        assertFalse("DELETE target completion must exclude views: " + deleteItems,
                deleteItems.contains("v_const_explicit") || deleteItems.contains("v_union_explicit")
                        || deleteItems.contains("v_star_explicit") || deleteItems.contains("v_alias_complex"));
        List<String> updateItems = lookupStrings(xml, "UPDATE ");
        assertTrue("UPDATE target completion should include real tables: " + updateItems, updateItems.contains("users"));
        assertFalse("UPDATE target completion must exclude views: " + updateItems,
                updateItems.contains("v_const_explicit") || updateItems.contains("v_union_explicit"));
        List<String> deleteSubItems = lookupAt(xml, "SELECT du.id FROM )", "SELECT du.id FROM ".length());
        assertTrue("Read-only SELECT subquery in DELETE should still include views: " + deleteSubItems,
                deleteSubItems.contains("v_const_explicit") && deleteSubItems.contains("users"));

        List<String> warnings = sqlWarnings(xml);
        assertTrue("Expected missing column warning on union view: " + warnings,
                warnings.contains("Column 'missing_union' not found in view 'v_union_explicit'"));
        assertEquals("Explicit-output view queries must not produce extra false warnings: " + warnings,
                1, warnings.size());
    }

}
