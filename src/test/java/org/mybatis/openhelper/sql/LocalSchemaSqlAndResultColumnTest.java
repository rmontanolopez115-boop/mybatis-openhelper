package org.mybatis.openhelper.sql;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.documentation.DocumentationManager;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.lang.documentation.DocumentationProvider;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiReference;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * End-to-end IDEA 2021.1 fixture tests for local DDL schema parsing &amp; live invalidation,
 * schema-backed SQL completion &amp; DDL navigation, static schema consistency checks,
 * and {@code <resultMap>} {@code column} completion, navigation, and conservative validation.
 */
public class LocalSchemaSqlAndResultColumnTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package javax.persistence; public @interface Table { String name() default \"\"; }");
        myFixture.addClass("package demo;\n"
                + "import javax.persistence.Table;\n"
                + "@Table(name = \"users\")\n"
                + "public class User {\n"
                + "  private Long id;\n"
                + "  private String userName;\n"
                + "  private String email;\n"
                + "  private Address address;\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "public class Address {\n"
                + "  private String city;\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "public class UserOrder {\n"
                + "  private Long id;\n"
                + "  private Long userId;\n"
                + "}\n");
        myFixture.addClass("package demo; public interface UserMapper {}");
        myFixture.enableInspections(new MyBatisSqlInspection());
    }

    private void addStandardSchema() {
        myFixture.addFileToProject("db/V1__init.sql",
                "-- Base tables\n"
                        + "CREATE TABLE IF NOT EXISTS `users` (\n"
                        + "  `id` BIGINT AUTO_INCREMENT COMMENT 'primary key',\n"
                        + "  `user_name` VARCHAR(64) NOT NULL,\n"
                        + "  `email` VARCHAR(128) DEFAULT '',\n"
                        + "  `status` INT NOT NULL DEFAULT 1,\n"
                        + "  PRIMARY KEY (`id`)\n"
                        + ");\n"
                        + "\n"
                        + "CREATE TABLE \"user_order\" (\n"
                        + "  \"id\" BIGSERIAL PRIMARY KEY,\n"
                        + "  \"user_id\" BIGINT NOT NULL,\n"
                        + "  \"amount\" DECIMAL(10, 2) NOT NULL,\n"
                        + "  \"city\" VARCHAR(64)\n"
                        + ");\n");

        myFixture.addFileToProject("db/V2__alter.sql",
                "ALTER TABLE users ADD COLUMN phone VARCHAR(32);\n"
                        + "ALTER TABLE users ADD COLUMN legacy_col VARCHAR(16);\n"
                        + "ALTER TABLE users DROP COLUMN legacy_col;\n"
                        + "ALTER TABLE user_order RENAME COLUMN city TO ship_city;\n");
    }

    private List<String> lookupStrings(PsiFile file, String marker) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(marker);
        assertTrue("Marker not found: " + marker, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + marker.length());
        LookupElement[] items = myFixture.completeBasic();
        if (items == null) return Collections.emptyList();
        return Arrays.stream(items).map(LookupElement::getLookupString).collect(Collectors.toList());
    }

    private List<String> sqlWarnings(PsiFile file) {
        myFixture.openFileInEditor(file.getVirtualFile());
        return myFixture.doHighlighting().stream()
                .map(HighlightInfo::getDescription)
                .filter(d -> d != null && !d.isEmpty())
                .collect(Collectors.toList());
    }

    public void testDdlParserCreateAlterAndLiveUnsavedEditInvalidation() {
        addStandardSchema();
        LocalSchemaModel.LocalSchema schema = LocalSchemaIndex.getSchema(getProject());
        assertFalse(schema.isEmpty());

        LocalSchemaModel.SchemaTable users = schema.findTable("users");
        assertNotNull(users);
        assertNotNull(users.findColumn("id"));
        assertTrue(users.findColumn("id").primaryKey);
        assertTrue(users.findColumn("id").autoGenerated);
        assertFalse(users.findColumn("id").isRequiredForInsert());

        assertNotNull(users.findColumn("user_name"));
        assertTrue(users.findColumn("user_name").isRequiredForInsert());

        assertNotNull(users.findColumn("status"));
        assertFalse(users.findColumn("status").isRequiredForInsert()); // has DEFAULT

        assertNotNull(users.findColumn("phone"));
        assertNull("Dropped column must be removed", users.findColumn("legacy_col"));

        LocalSchemaModel.SchemaTable orders = schema.findTable("user_order");
        assertNotNull(orders);
        assertTrue(orders.findColumn("id").autoGenerated);
        assertNull(orders.findColumn("city"));
        assertNotNull(orders.findColumn("ship_city"));

        // Unsaved live edit to V2__alter.sql should invalidate cache immediately
        PsiFile alterFile = getPsiManager().findFile(myFixture.findFileInTempDir("db/V2__alter.sql"));
        assertNotNull(alterFile);
        Document doc = FileDocumentManager.getInstance().getDocument(alterFile.getVirtualFile());
        assertNotNull(doc);
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                doc.setText(doc.getText() + "\nALTER TABLE users ADD COLUMN nickname VARCHAR(64);\n"));
        PsiDocumentManager.getInstance(getProject()).commitDocument(doc);

        LocalSchemaModel.LocalSchema refreshed = LocalSchemaIndex.getSchema(getProject());
        assertNotNull("Live unsaved DDL edit must be visible immediately",
                refreshed.findTable("users").findColumn("nickname"));
    }

    public void testSqlSchemaCompletionDdlNavigationAndPlaceholderIsolation() {
        addStandardSchema();
        PsiFile xml = myFixture.addFileToProject("UserMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <sql id='fromUsers'>FROM users u</sql>\n"
                        + "  <select id='tableComplete'>SELECT * FROM </select>\n"
                        + "  <select id='qualComplete'>\n"
                        + "    SELECT u.user_n, u.email\n"
                        + "    <include refid='fromUsers'/>\n"
                        + "    WHERE u.id = #{id}\n"
                        + "  </select>\n"
                        + "  <select id='unqualComplete'>\n"
                        + "    SELECT em FROM users WHERE us\n"
                        + "  </select>\n"
                        + "  <select id='navQuery'>\n"
                        + "    SELECT u.user_name, email FROM users u JOIN user_order o ON o.user_id = u.id\n"
                        + "    WHERE u.status = 1 AND 'FROM ' = #{placeholder}\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // 1. Table completion after FROM
        List<String> tables = lookupStrings(xml, "SELECT * FROM ");
        assertTrue("Expected users table: " + tables, tables.contains("users"));
        assertTrue("Expected user_order table: " + tables, tables.contains("user_order"));

        // 2. Qualified column completion using alias from expanded <include>
        List<String> qualCols = lookupStrings(xml, "SELECT u.user_");
        assertTrue("Expected user_name: " + qualCols, qualCols.contains("user_name"));

        // 3. Unqualified column completion in SELECT and WHERE
        List<String> selectCols = lookupStrings(xml, "SELECT em");
        assertTrue("Expected email: " + selectCols, selectCols.contains("email"));
        List<String> whereCols = lookupStrings(xml, "WHERE us");
        assertTrue("Expected user_name: " + whereCols, whereCols.contains("user_name"));

        // 4. Isolation inside string literals and #{...} placeholders
        List<String> insideString = lookupStrings(xml, "'FROM ");
        assertFalse("Must not offer table names inside SQL string literal", insideString.contains("users"));
        List<String> insidePlaceholder = lookupStrings(xml, "#{place");
        assertFalse("Must not offer schema columns inside #{...}", insidePlaceholder.contains("user_name"));

        // 5. Go To Declaration from SQL table and column to local DDL file
        myFixture.openFileInEditor(xml.getVirtualFile());
        int tablePos = xml.getText().indexOf("FROM users u") + 6;
        PsiReference tableRef = xml.findReferenceAt(tablePos);
        assertNotNull("Expected reference on SQL table 'users'", tableRef);
        PsiElement resolvedTable = tableRef.resolve();
        assertTrue(resolvedTable instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("V1__init.sql", resolvedTable.getContainingFile().getName());
        assertEquals("`users`", resolvedTable.getContainingFile().getText().substring(
                resolvedTable.getTextRange().getStartOffset(), resolvedTable.getTextRange().getEndOffset()));

        // Quick documentation on resolved DDL table element
        DocumentationProvider docProvider = DocumentationManager.getProviderFromElement(resolvedTable);
        String tableDoc = docProvider.generateDoc(resolvedTable, null);
        assertNotNull(tableDoc);
        assertTrue(tableDoc, tableDoc.contains("Local DDL Table: users"));
        assertTrue(tableDoc, tableDoc.contains("user_name"));

        int colPos = xml.getText().indexOf("u.user_name") + 4;
        PsiReference colRef = xml.findReferenceAt(colPos);
        assertNotNull("Expected reference on SQL column 'user_name'", colRef);
        PsiElement resolvedCol = colRef.resolve();
        assertTrue(resolvedCol instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("V1__init.sql", resolvedCol.getContainingFile().getName());
        assertEquals("`user_name`", resolvedCol.getContainingFile().getText().substring(
                resolvedCol.getTextRange().getStartOffset(), resolvedCol.getTextRange().getEndOffset()));
    }

    public void testStaticSchemaConsistencyPositiveNegativeAndConservativeBoundaries() {
        // Without any local DDL files, schema checks stay completely silent
        PsiFile xml = myFixture.addFileToProject("ConsistencyMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <select id='validJoin'>\n"
                        + "    SELECT u.id, u.user_name, o.ship_city\n"
                        + "    FROM users u\n"
                        + "    JOIN user_order o ON o.user_id = u.id\n"
                        + "    WHERE u.status = #{status}\n"
                        + "  </select>\n"
                        + "  <select id='validCteAndSystem'>\n"
                        + "    WITH active_users AS (SELECT id FROM users WHERE status = 1)\n"
                        + "    SELECT id FROM active_users\n"
                        + "  </select>\n"
                        + "  <select id='validDual'>SELECT 1 FROM DUAL</select>\n"
                        + "  <insert id='validInsert'>\n"
                        + "    INSERT INTO users (user_name, email) VALUES (#{name}, #{email})\n"
                        + "  </insert>\n"
                        + "  <select id='unknownTable'>SELECT id FROM ghost_table</select>\n"
                        + "  <select id='unknownQualCol'>SELECT u.ghost_col FROM users u</select>\n"
                        + "  <select id='unknownUnqualCol'>SELECT ghost_col FROM users</select>\n"
                        + "  <insert id='badInsertCol'>\n"
                        + "    INSERT INTO users (user_name, bad_col) VALUES (#{name}, #{bad})\n"
                        + "  </insert>\n"
                        + "  <insert id='badInsertCount'>\n"
                        + "    INSERT INTO users (user_name, email) VALUES (#{name})\n"
                        + "  </insert>\n"
                        + "  <insert id='missingNotNull'>\n"
                        + "    INSERT INTO users (email) VALUES (#{email})\n"
                        + "  </insert>\n"
                        + "</mapper>\n");

        assertEmpty("Must not report schema errors when project has no local DDL files", sqlWarnings(xml));

        // Now add local DDL schema
        addStandardSchema();
        List<String> warnings = sqlWarnings(xml);
        assertTrue("Expected unknown table: " + warnings,
                warnings.contains("Table 'ghost_table' not found in local schema"));
        assertTrue("Expected unknown qualified column: " + warnings,
                warnings.contains("Column 'ghost_col' not found in table 'users'"));
        assertTrue("Expected unknown unqualified column: " + warnings,
                warnings.contains("Column 'ghost_col' not found in table(s): users"));
        assertTrue("Expected unknown INSERT column: " + warnings,
                warnings.contains("Column 'bad_col' not found in table 'users'"));
        assertTrue("Expected INSERT count mismatch: " + warnings,
                warnings.contains("INSERT column count (2) does not match VALUES expression count (1)"));
        assertTrue("Expected missing NOT NULL column: " + warnings,
                warnings.contains("INSERT into 'users' omits NOT NULL column(s) without default: user_name"));
        assertEquals("Unexpected extra warnings on valid CTE/JOIN/DUAL/INSERT: " + warnings, 6, warnings.size());

        // Duplicate table definitions across two DDL files must stay conservative (no false column errors)
        myFixture.addFileToProject("db/duplicate.sql",
                "CREATE TABLE users (id BIGINT PRIMARY KEY, other_col VARCHAR(10));\n");
        List<String> dupWarnings = sqlWarnings(xml);
        assertFalse("Duplicate table definition must suppress column error on 'users': " + dupWarnings,
                dupWarnings.contains("Column 'ghost_col' not found in table 'users'"));
    }

    public void testResultMapColumnCompletionNavigationAndValidation() {
        addStandardSchema();
        PsiFile xml = myFixture.addFileToProject("ResultColMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <resultMap id='selectBackedMap' type='demo.User'>\n"
                        + "    <id property='id' column='id'/>\n"
                        + "    <result property='userName' column='display_name'/>\n"
                        + "    <result property='email' column='email'/>\n"
                        + "    <result property='userName' column='missing_col'/>\n"
                        + "    <association property='address' javaType='demo.Address' columnPrefix='addr_'>\n"
                        + "      <result property='city' column='city'/>\n"
                        + "      <result property='city' column='unknown_sub'/>\n"
                        + "    </association>\n"
                        + "  </resultMap>\n"
                        + "  <select id='findUserWithAddr' resultMap='selectBackedMap'>\n"
                        + "    SELECT u.id, u.user_name AS display_name, u.email, o.ship_city AS addr_city\n"
                        + "    FROM users u JOIN user_order o ON o.user_id = u.id\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <resultMap id='annotationBackedMap' type='demo.User'>\n"
                        + "    <id property='id' column='id'/>\n"
                        + "    <result property='userName' column='user_name'/>\n"
                        + "    <result property='email' column='no_such_user_col'/>\n"
                        + "  </resultMap>\n"
                        + "\n"
                        + "  <resultMap id='snakeCaseMap' type='demo.UserOrder'>\n"
                        + "    <id property='id' column='id'/>\n"
                        + "    <result property='userId' column='ship_city'/>\n"
                        + "    <result property='userId' column='bad_order_col'/>\n"
                        + "  </resultMap>\n"
                        + "\n"
                        + "  <resultMap id='dynamicUnverifiableMap' type='demo.User'>\n"
                        + "    <result property='email' column='anything_allowed'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='dynamicSelect' resultMap='dynamicUnverifiableMap'>\n"
                        + "    SELECT ${cols} FROM users\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <resultMap id='completionMap' type='demo.User'>\n"
                        + "    <result property='userName' column='user_'/>\n"
                        + "  </resultMap>\n"
                        + "</mapper>\n");

        // 1. Completion in <resultMap column="...">
        List<String> colCompletions = lookupStrings(xml, "column='user_");
        assertTrue("Expected user_name completion: " + colCompletions, colCompletions.contains("user_name"));

        // 2. Navigation from <result column="email"/> to local DDL column
        myFixture.openFileInEditor(xml.getVirtualFile());
        int colAttrPos = xml.getText().indexOf("column='email'") + 9;
        PsiReference ref = xml.findReferenceAt(colAttrPos);
        assertNotNull("Expected DDL navigation reference on resultMap column='email'", ref);
        PsiElement target = ref.resolve();
        assertTrue(target instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("V1__init.sql", target.getContainingFile().getName());
        assertEquals("`email`", target.getContainingFile().getText().substring(
                target.getTextRange().getStartOffset(), target.getTextRange().getEndOffset()));

        // Quick documentation on resolved DDL column element
        DocumentationProvider colDocProvider = DocumentationManager.getProviderFromElement(target);
        String colDoc = colDocProvider.generateDoc(target, null);
        assertNotNull(colDoc);
        assertTrue(colDoc, colDoc.contains("Local DDL Column: users.email"));
        assertTrue(colDoc, colDoc.contains("VARCHAR"));

        // 3. Conservative resultMap column validation
        List<String> warnings = sqlWarnings(xml);
        assertTrue("Expected unknown column in select-backed map: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'missing_col'")));
        assertTrue("Expected unknown column in prefixed association: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'unknown_sub'")));
        assertTrue("Expected unknown column in @Table-backed map: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'no_such_user_col'")));
        assertTrue("Expected unknown column in snake_case-backed map: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'bad_order_col'")));
        assertFalse("Valid prefixed column 'city' (addr_city) must not warn: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("'city'")));
        assertFalse("Valid aliased projection 'display_name' must not warn: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("'display_name'")));
        assertFalse("Dynamic ${cols} select must suppress column warning: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("'anything_allowed'")));

        // 4. Composite column="{k=col1,k2=bad}" + SELECT * expansion + non-mapper XML isolation
        PsiFile compositeXml = myFixture.addFileToProject("CompositeResultMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <resultMap id='starMap' type='demo.User'>\n"
                        + "    <id property='id' column='id'/>\n"
                        + "    <association property='address' javaType='demo.Address' column='{uid=id,bad=no_such_col}'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='selectStar' resultMap='starMap'>SELECT * FROM users</select>\n"
                        + "</mapper>\n");
        List<String> compWarnings = sqlWarnings(compositeXml);
        assertEquals("Only 'no_such_col' in composite column should warn: " + compWarnings, 1, compWarnings.size());
        assertTrue(compWarnings.get(0).contains("Unknown MyBatis resultMap column 'no_such_col'"));

        PsiFile nonMapper = myFixture.addFileToProject("other.xml",
                "<root><select id='x'>DELETE FROM ghost_table</select></root>");
        assertEmpty("Non-mapper XML must never produce MyBatis SQL warnings", sqlWarnings(nonMapper));
    }
}
