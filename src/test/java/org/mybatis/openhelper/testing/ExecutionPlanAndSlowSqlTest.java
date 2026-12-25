package org.mybatis.openhelper.testing;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.ui.SimpleToolWindowPanel;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.TestActionEvent;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import com.intellij.ui.components.JBTabbedPane;
import org.mybatis.openhelper.db.DataSourceRegistry;
import org.mybatis.openhelper.db.DatabaseMetadataModel;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.LocalSchemaModel;

import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * IDEA 2021.1 fixture tests for offline execution plan preview, pasted EXPLAIN diagnosis
 * (MySQL tabular, MySQL FORMAT=JSON, PostgreSQL text), DDL index parsing, static slow-SQL diagnosis,
 * registered {@link MyBatisSlowSqlInspection}, {@link DiagnoseSqlPerformanceIntention},
 * {@link MyBatisTestingActions.DiagnoseSqlPerformanceAction}, {@link MyBatisTestingActions.AnalyzeExplainOutputAction},
 * and {@link MyBatisSqlLabToolWindowFactory}.
 */
public class ExecutionPlanAndSlowSqlTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.enableInspections(new MyBatisSlowSqlInspection());
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            DataSourceRegistry.getInstance(getProject()).clearAllCustomAndMockDataSources();
        } finally {
            super.tearDown();
        }
    }

    public void testDdlIndexParsingAndReadOnlyExplainPreviewGuard() {
        String ddl = "CREATE TABLE t_order (\n"
                + "  id BIGINT PRIMARY KEY,\n"
                + "  order_no VARCHAR(32) UNIQUE NOT NULL,\n"
                + "  tenant_id BIGINT NOT NULL,\n"
                + "  status VARCHAR(16) NOT NULL,\n"
                + "  user_id BIGINT NOT NULL,\n"
                + "  remark VARCHAR(255),\n"
                + "  KEY idx_tenant_status (tenant_id, status)\n"
                + ");\n"
                + "CREATE INDEX idx_order_user ON t_order (user_id);\n";

        LocalSchemaModel.LocalSchema schema = LocalSchemaModel.parseSingleDdl(null, ddl);
        LocalSchemaModel.SchemaTable table = schema.findTable("t_order");
        assertNotNull(table);
        assertEquals(3, table.indexes.size());
        assertTrue(table.indexes.stream().anyMatch(i -> i.unique && i.normalizedColumns.equals(List.of("order_no"))));
        assertTrue(table.indexes.stream().anyMatch(i -> i.normalizedColumns.equals(List.of("tenant_id", "status"))));
        assertTrue(table.indexes.stream().anyMatch(i -> i.normalizedColumns.equals(List.of("user_id"))));

        // Read-only EXPLAIN preview across dialects
        ExecutionPlanAndSlowSqlAnalyzer.ExplainPreview mysql =
                ExecutionPlanAndSlowSqlAnalyzer.buildReadOnlyExplainPreview(
                        "SELECT id FROM t_order WHERE id = 1", MyBatisSettingsState.PaginationDialect.MYSQL);
        assertTrue(mysql.allowed);
        assertEquals("EXPLAIN FORMAT=JSON SELECT id FROM t_order WHERE id = 1;", mysql.explainSql);

        ExecutionPlanAndSlowSqlAnalyzer.ExplainPreview pg =
                ExecutionPlanAndSlowSqlAnalyzer.buildReadOnlyExplainPreview(
                        "SELECT id FROM t_order WHERE id = 1", MyBatisSettingsState.PaginationDialect.POSTGRESQL);
        assertTrue(pg.allowed);
        assertTrue(pg.explainSql.startsWith("EXPLAIN (FORMAT JSON, COSTS TRUE)"));
        assertFalse("PostgreSQL EXPLAIN preview must never include ANALYZE",
                pg.explainSql.toUpperCase().contains("ANALYZE"));

        // Non-SELECT and multi-statement SQL strictly refused
        assertFalse(ExecutionPlanAndSlowSqlAnalyzer.buildReadOnlyExplainPreview(
                "DELETE FROM t_order WHERE id = 1", MyBatisSettingsState.PaginationDialect.MYSQL).allowed);
        assertFalse(ExecutionPlanAndSlowSqlAnalyzer.buildReadOnlyExplainPreview(
                "UPDATE t_order SET status = 'X' WHERE id = 1", MyBatisSettingsState.PaginationDialect.MYSQL).allowed);
        assertFalse(ExecutionPlanAndSlowSqlAnalyzer.buildReadOnlyExplainPreview(
                "SELECT 1; DROP TABLE t_order", MyBatisSettingsState.PaginationDialect.MYSQL).allowed);
    }

    public void testStaticSlowSqlDiagnosisPositiveNegativeAndInspection() {
        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE t_user (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  tenant_id BIGINT NOT NULL,\n"
                        + "  status VARCHAR(16) NOT NULL,\n"
                        + "  email VARCHAR(64) NOT NULL,\n"
                        + "  phone VARCHAR(32) NOT NULL,\n"
                        + "  bio VARCHAR(255),\n"
                        + "  created_at DATETIME,\n"
                        + "  KEY idx_tenant_status (tenant_id, status)\n"
                        + ");\n"
                        + "CREATE TABLE t_audit (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  actor_id BIGINT NOT NULL\n"
                        + ");\n");

        // 1. Leading wildcard, function on filter column, SELECT *, large OFFSET, implicit type conversion,
        //    composite leftmost-prefix violation, unindexed JOIN key, negation on indexed column, ORDER BY unindexed
        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport badReport = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(
                getProject(),
                "SELECT * FROM t_user u JOIN t_audit a ON u.id = a.actor_id "
                        + "WHERE u.status = 'ACTIVE' AND u.email LIKE '%@demo.com' "
                        + "AND LOWER(u.bio) = 'dev' AND u.phone = 13800138000 "
                        + "ORDER BY u.created_at DESC LIMIT 20 OFFSET 50000",
                null);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> codes = badReport.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertFalse(badReport.executedAgainstDatabase);
        assertTrue("Expected SELECT_STAR: " + codes, codes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.SELECT_STAR));
        assertTrue("Expected LEADING_WILDCARD_LIKE: " + codes, codes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.LEADING_WILDCARD_LIKE));
        assertTrue("Expected FUNCTION_ON_FILTER_COLUMN: " + codes, codes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.FUNCTION_ON_FILTER_COLUMN));
        assertTrue("Expected IMPLICIT_TYPE_CONVERSION: " + codes, codes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.IMPLICIT_TYPE_CONVERSION));
        assertTrue("Expected COMPOSITE_INDEX_LEFTMOST_PREFIX: " + codes, codes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.COMPOSITE_INDEX_LEFTMOST_PREFIX));
        assertTrue("Expected UNINDEXED_JOIN_KEY: " + codes, codes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.UNINDEXED_JOIN_KEY));
        assertTrue("Expected ORDER_BY_UNINDEXED: " + codes, codes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.ORDER_BY_UNINDEXED));
        assertTrue("Expected LARGE_OFFSET_PAGINATION: " + codes, codes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.LARGE_OFFSET_PAGINATION));

        // 2. Unbounded SELECT vs aggregate-only COUNT(*)
        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport unbounded = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(
                getProject(), "SELECT id, email FROM t_user", null);
        assertTrue(unbounded.findings.stream()
                .anyMatch(f -> f.code == ExecutionPlanAndSlowSqlAnalyzer.RuleCode.UNBOUNDED_SELECT));

        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport countOnly = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(
                getProject(), "SELECT COUNT(*) FROM t_user", null);
        assertTrue("COUNT(*) must produce zero slow-SQL warnings: " + countOnly.findings, countOnly.isClean());

        // 3. Well-indexed query with prefix LIKE and leading composite index column -> ZERO warnings
        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport clean = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(
                getProject(),
                "SELECT id, email FROM t_user WHERE tenant_id = #{tenantId} AND status = 'ACTIVE' "
                        + "AND email LIKE 'alice%' ORDER BY tenant_id ASC LIMIT 20 OFFSET 40",
                null);
        assertTrue("Well-indexed query must be clean: " + clean.findings, clean.isClean());

        // 4. Negation on PK + OR with unindexed branch
        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport negOr = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(
                getProject(),
                "SELECT id FROM t_user WHERE id != 1 OR bio = 'x'", null);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> negOrCodes = negOr.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue(negOrCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.NEGATION_ON_INDEXED_COLUMN));
        assertTrue(negOrCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.OR_WITH_UNINDEXED_BRANCH));

        // 5. Registered MyBatisSlowSqlInspection & DiagnoseSqlPerformanceIntention in XML editor
        PsiFile mapperXml = myFixture.configureByText("UserMapper.xml",
                "<mapper namespace=\"demo.UserMapper\">\n"
                        + "  <select id=\"slowQuery\" resultType=\"long\">\n"
                        + "    SELECT <caret>* FROM t_user WHERE email LIKE '%@test.com'\n"
                        + "  </select>\n"
                        + "</mapper>\n");
        List<String> highlights = myFixture.doHighlighting().stream()
                .map(HighlightInfo::getDescription)
                .filter(d -> d != null && !d.isEmpty())
                .collect(Collectors.toList());
        assertTrue("Inspection must flag SELECT *: " + highlights,
                highlights.stream().anyMatch(h -> h.contains("SELECT *")));
        assertTrue("Inspection must flag leading wildcard LIKE: " + highlights,
                highlights.stream().anyMatch(h -> h.contains("Leading wildcard")));

        IntentionAction intention = myFixture.findSingleIntention(
                "Diagnose MyBatis SQL execution plan and performance (offline)");
        myFixture.launchAction(intention);
        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport fromIntention =
                DiagnoseSqlPerformanceIntention.getLastReport(getProject());
        assertNotNull(fromIntention);
        assertTrue(fromIntention.explainPreview.allowed);
        assertFalse(fromIntention.isClean());

        // 6. Non-mapper XML isolation
        myFixture.configureByText("other.xml", "<root><select id=\"x\">SELECT * FROM t_user</select></root>");
        assertTrue(myFixture.doHighlighting().stream()
                .filter(h -> h.getDescription() != null && h.getDescription().contains("SELECT *"))
                .collect(Collectors.toList()).isEmpty());
    }

    public void testOfflineExplainOutputParsersActionAndToolWindow() {
        // 1. MySQL tabular EXPLAIN with bottlenecks
        String mysqlTable = "+----+-------------+--------+------+---------------+------+---------+------+-------+----------------------------------------------------+\n"
                + "| id | select_type | table  | type | possible_keys | key  | key_len | ref  | rows  | Extra                                              |\n"
                + "+----+-------------+--------+------+---------------+------+---------+------+-------+----------------------------------------------------+\n"
                + "|  1 | SIMPLE      | t_user | ALL  | idx_status    | NULL | NULL    | NULL | 85000 | Using where; Using temporary; Using filesort       |\n"
                + "+----+-------------+--------+------+---------------+------+---------+------+-------+----------------------------------------------------+\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport mysqlTabRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(mysqlTable);
        assertTrue(mysqlTabRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.MYSQL_TABLE, mysqlTabRes.format);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> tabCodes = mysqlTabRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue(tabCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue(tabCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_NO_INDEX_CHOSEN));
        assertTrue(tabCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_USING_FILESORT));
        assertTrue(tabCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_USING_TEMPORARY));
        assertTrue(tabCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_HIGH_ESTIMATED_ROWS));

        // 2. MySQL EXPLAIN FORMAT=JSON
        String mysqlJson = "{\n"
                + "  \"query_block\": {\n"
                + "    \"ordering_operation\": {\n"
                + "      \"using_filesort\": true,\n"
                + "      \"table\": {\n"
                + "        \"table_name\": \"t_order\",\n"
                + "        \"access_type\": \"ALL\",\n"
                + "        \"rows_examined_per_scan\": 50000\n"
                + "      }\n"
                + "    }\n"
                + "  }\n"
                + "}";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport mysqlJsonRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(mysqlJson);
        assertTrue(mysqlJsonRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.MYSQL_JSON, mysqlJsonRes.format);
        assertTrue(mysqlJsonRes.findings.stream()
                .anyMatch(f -> f.code == ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue(mysqlJsonRes.findings.stream()
                .anyMatch(f -> f.code == ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_USING_FILESORT));

        // 3. PostgreSQL text EXPLAIN (bad vs clean)
        String pgBad = "Sort  (cost=25000.00..25500.00 rows=50000 width=64)\n"
                + "  Sort Key: created_at DESC\n"
                + "  ->  Seq Scan on t_user  (cost=0.00..18000.00 rows=50000 width=64)\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport pgBadRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(pgBad);
        assertTrue(pgBadRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.POSTGRESQL_TEXT, pgBadRes.format);
        assertTrue(pgBadRes.findings.stream()
                .anyMatch(f -> f.code == ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue(pgBadRes.findings.stream()
                .anyMatch(f -> f.code == ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_HIGH_COST));

        String pgClean = "Index Only Scan using idx_user_email on t_user  (cost=0.42..8.44 rows=1 width=32)\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport pgCleanRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(pgClean);
        assertTrue(pgCleanRes.isParsed());
        assertTrue("Clean index-only scan must report zero bottlenecks: " + pgCleanRes.findings,
                pgCleanRes.findings.isEmpty());

        // 4. Malformed / unrecognized input fails closed cleanly
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport invalid =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain("not an explain output at all");
        assertFalse(invalid.isParsed());
        assertFalse(invalid.errors.isEmpty());

        // 5. Registered AnalyzeExplainOutputAction
        AnAction explainAction = ActionManager.getInstance().getAction("org.mybatis.openhelper.testing.AnalyzeExplainOutput");
        assertNotNull(explainAction);
        myFixture.configureByText("plan.txt", pgBad);
        TestActionEvent ev = new TestActionEvent(explainAction);
        explainAction.update(ev);
        assertTrue(ev.getPresentation().isEnabledAndVisible());
        explainAction.actionPerformed(ev);
        assertNotNull(MyBatisTestingActions.getLastExplainReport(getProject()));
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.POSTGRESQL_TEXT,
                MyBatisTestingActions.getLastExplainReport(getProject()).format);

        // 6. Tool Window panel construction (pure IDEA 2021.1 Swing API)
        SimpleToolWindowPanel panel = MyBatisSqlLabToolWindowFactory.createPanel(getProject());
        assertNotNull(panel);
        assertTrue(panel.getContent() instanceof JBTabbedPane);
        assertEquals(3, ((JBTabbedPane) panel.getContent()).getTabCount());
    }

    public void testConservativeSilenceOnAmbiguousMultiDataSource() {
        DataSourceRegistry reg = DataSourceRegistry.getInstance(getProject());
        DatabaseMetadataModel.TableMetadata t = new DatabaseMetadataModel.TableMetadata(
                "ds1", null, "t_item", null,
                List.of(new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, true, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("code", "VARCHAR(32)", false, true, false, null, false, null, null)),
                Collections.emptyList(), Collections.emptyList(), false, null);
        reg.registerMockCatalog(new DatabaseMetadataModel.SchemaCatalog(
                new DatabaseMetadataModel.DataSourceDescriptor("ds1", "DS1", DatabaseMetadataModel.DataSourceKind.MOCK_CATALOG,
                        MyBatisSettingsState.PaginationDialect.MYSQL, null, List.of(), List.of("demo.dup"), true),
                List.of(t), List.of(), List.of()));
        reg.registerMockCatalog(new DatabaseMetadataModel.SchemaCatalog(
                new DatabaseMetadataModel.DataSourceDescriptor("ds2", "DS2", DatabaseMetadataModel.DataSourceKind.MOCK_CATALOG,
                        MyBatisSettingsState.PaginationDialect.MYSQL, null, List.of(), List.of("demo.dup"), true),
                List.of(t), List.of(), List.of()));

        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport report = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(
                getProject(), "SELECT id FROM t_item WHERE code = 'ABC'", "demo.dup.ItemMapper");
        assertTrue("Ambiguous data source routing must skip schema-dependent unindexed checks: " + report.findings,
                report.isClean());
    }

    public void testAdditionalRealWorldExplainFormatsDiagnosticsAndNegativeGuards() {
        // 1. MySQL \G vertical EXPLAIN with low filtered% + full scan + filesort + no index chosen
        String mysqlVertical = ""
                + "*************************** 1. row ***************************\n"
                + "           id: 1\n"
                + "  select_type: SIMPLE\n"
                + "        table: t_order\n"
                + "         type: ALL\n"
                + "possible_keys: idx_tenant_status\n"
                + "          key: NULL\n"
                + "         rows: 60000\n"
                + "     filtered: 5.00\n"
                + "        Extra: Using where; Using filesort\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport vertRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(mysqlVertical);
        assertTrue(vertRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.MYSQL_VERTICAL, vertRes.format);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> vertCodes = vertRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue(vertCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue(vertCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_NO_INDEX_CHOSEN));
        assertTrue(vertCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_USING_FILESORT));
        assertTrue(vertCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_HIGH_FILTER_DISCARD));

        // 2. MySQL 8 EXPLAIN FORMAT=TREE / EXPLAIN ANALYZE (bad with cardinality skew vs clean index lookup)
        String mysqlTreeBad = ""
                + "-> Sort: t_order.created_at DESC  (cost=12540.50 rows=50) (actual time=180.1..195.2 rows=45000 loops=1)\n"
                + "    -> Table scan on t_order  (cost=5240.00 rows=50) (actual time=0.10..62.1 rows=45000 loops=1)\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport treeBadRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(mysqlTreeBad);
        assertTrue(treeBadRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.MYSQL_TREE, treeBadRes.format);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> treeCodes = treeBadRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue("Expected full scan on tree: " + treeCodes,
                treeCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue("Expected filesort on tree: " + treeCodes,
                treeCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_USING_FILESORT));
        assertTrue("Expected cardinality skew on tree: " + treeCodes,
                treeCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_CARDINALITY_SKEW));

        String mysqlTreeClean = "-> Index lookup on t_user using idx_email (email='alice@demo.com')  (cost=0.35 rows=1)\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport treeCleanRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(mysqlTreeClean);
        assertTrue(treeCleanRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.MYSQL_TREE, treeCleanRes.format);
        assertTrue("Clean index lookup tree must report zero bottlenecks: " + treeCleanRes.findings,
                treeCleanRes.findings.isEmpty());

        // 3. PostgreSQL EXPLAIN (FORMAT JSON) — matches our own generated EXPLAIN (FORMAT JSON, COSTS TRUE)!
        String pgJsonBad = "[\n"
                + "  {\n"
                + "    \"Plan\": {\n"
                + "      \"Node Type\": \"Sort\",\n"
                + "      \"Total Cost\": 25500.0,\n"
                + "      \"Plan Rows\": 100,\n"
                + "      \"Actual Rows\": 40000,\n"
                + "      \"Actual Loops\": 1,\n"
                + "      \"Sort Space Type\": \"Disk\",\n"
                + "      \"Plans\": [\n"
                + "        {\n"
                + "          \"Node Type\": \"Parallel Seq Scan\",\n"
                + "          \"Relation Name\": \"t_order\",\n"
                + "          \"Total Cost\": 18000.0,\n"
                + "          \"Plan Rows\": 200,\n"
                + "          \"Actual Rows\": 20000,\n"
                + "          \"Actual Loops\": 2,\n"
                + "          \"Rows Removed by Filter\": 80000\n"
                + "        }\n"
                + "      ]\n"
                + "    }\n"
                + "  }\n"
                + "]";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport pgJsonRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(pgJsonBad);
        assertTrue(pgJsonRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.POSTGRESQL_JSON, pgJsonRes.format);
        assertEquals(2, pgJsonRes.nodes.size());
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> pgJsonCodes = pgJsonRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue(pgJsonCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue(pgJsonCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_USING_FILESORT));
        assertTrue(pgJsonCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_DISK_SPILL));
        assertTrue(pgJsonCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_HIGH_FILTER_DISCARD));
        assertTrue(pgJsonCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_CARDINALITY_SKEW));

        String pgJsonClean = "[{\"Plan\": {\"Node Type\": \"Index Only Scan\", \"Index Name\": \"idx_user_email\", "
                + "\"Relation Name\": \"t_user\", \"Total Cost\": 8.44, \"Plan Rows\": 1}}]";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport pgJsonCleanRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(pgJsonClean);
        assertTrue(pgJsonCleanRes.isParsed());
        assertTrue("Clean PG JSON index-only scan must be clean: " + pgJsonCleanRes.findings,
                pgJsonCleanRes.findings.isEmpty());

        // 4. PostgreSQL EXPLAIN ANALYZE text with Parallel Seq Scan, Disk sort spill, Rows Removed by Filter, skew
        String pgAnalyze = ""
                + "Sort  (cost=25000.00..25500.00 rows=50 width=64) (actual time=310.5..345.2 rows=50000 loops=1)\n"
                + "  Sort Key: created_at DESC\n"
                + "  Sort Method: external merge  Disk: 4096kB\n"
                + "  ->  Parallel Seq Scan on t_user  (cost=0.00..18000.00 rows=50 width=64) (actual time=0.05..140.2 rows=25000 loops=2)\n"
                + "        Filter: (status = 'ACTIVE'::text)\n"
                + "        Rows Removed by Filter: 95000\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport pgAnalyzeRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(pgAnalyze);
        assertTrue(pgAnalyzeRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.POSTGRESQL_TEXT, pgAnalyzeRes.format);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> pgAnaCodes = pgAnalyzeRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue(pgAnaCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue(pgAnaCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_DISK_SPILL));
        assertTrue(pgAnaCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_HIGH_FILTER_DISCARD));
        assertTrue(pgAnaCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_CARDINALITY_SKEW));

        // 5. Oracle DBMS_XPLAN (bad with TABLE ACCESS FULL, SORT ORDER BY, MERGE JOIN CARTESIAN vs clean INDEX UNIQUE SCAN)
        String oracleBad = ""
                + "----------------------------------------------------------------------------------\n"
                + "| Id  | Operation             | Name     | Rows  | Bytes | Cost (%CPU)| Time     |\n"
                + "----------------------------------------------------------------------------------\n"
                + "|   0 | SELECT STATEMENT      |          | 50K   |  3200K|  1420   (1)| 00:00:01 |\n"
                + "|   1 |  SORT ORDER BY        |          | 50K   |  3200K|  1420   (1)| 00:00:01 |\n"
                + "|   2 |   MERGE JOIN CARTESIAN|          | 50K   |  3200K|   900   (1)| 00:00:01 |\n"
                + "|*  3 |    TABLE ACCESS FULL  | T_USER   | 50K   |  3200K|   480   (1)| 00:00:01 |\n"
                + "----------------------------------------------------------------------------------\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport oraBadRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(oracleBad);
        assertTrue(oraBadRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.ORACLE_XPLAN, oraBadRes.format);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> oraCodes = oraBadRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue(oraCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue(oraCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_USING_FILESORT));
        assertTrue(oraCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_CARTESIAN_JOIN));
        assertTrue(oraCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_HIGH_ESTIMATED_ROWS));

        String oracleClean = ""
                + "----------------------------------------------------------------------------------------\n"
                + "| Id  | Operation                   | Name        | Rows  | Bytes | Cost (%CPU)| Time  |\n"
                + "----------------------------------------------------------------------------------------\n"
                + "|   0 | SELECT STATEMENT            |             |     1 |    64 |     2   (0)| 00:01 |\n"
                + "|   1 |  TABLE ACCESS BY INDEX ROWID| T_USER      |     1 |    64 |     2   (0)| 00:01 |\n"
                + "|*  2 |   INDEX UNIQUE SCAN         | PK_T_USER   |     1 |       |     1   (0)| 00:01 |\n"
                + "----------------------------------------------------------------------------------------\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport oraCleanRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(oracleClean);
        assertTrue(oraCleanRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.ORACLE_XPLAN, oraCleanRes.format);
        assertTrue("Clean Oracle index lookup plan must have zero bottlenecks: " + oraCleanRes.findings,
                oraCleanRes.findings.isEmpty());

        // 6. Negative malformed JSON / empty array / broken input fail closed cleanly
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport brokenJson =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain("[{\"Plan\": {\"Node Type\": \"Seq Scan\"");
        assertFalse(brokenJson.isParsed());
        assertFalse(brokenJson.errors.isEmpty());

        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport emptyArr =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain("[]");
        assertFalse(emptyArr.isParsed());
        assertFalse(emptyArr.errors.isEmpty());

        // 7. Registered AnalyzeExplainOutputAction on Oracle DBMS_XPLAN
        AnAction explainAction = ActionManager.getInstance().getAction("org.mybatis.openhelper.testing.AnalyzeExplainOutput");
        assertNotNull(explainAction);
        myFixture.configureByText("oracle_plan.txt", oracleBad);
        TestActionEvent ev = new TestActionEvent(explainAction);
        explainAction.update(ev);
        assertTrue(ev.getPresentation().isEnabledAndVisible());
        explainAction.actionPerformed(ev);
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport fromAction =
                MyBatisTestingActions.getLastExplainReport(getProject());
        assertNotNull(fromAction);
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.ORACLE_XPLAN, fromAction.format);
        assertTrue(fromAction.findings.stream()
                .anyMatch(f -> f.code == ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_CARTESIAN_JOIN));
    }

    public void testPostgresYamlSqliteMysqlTreeRangeAndConservativeStaticSilence() {
        // 1. PostgreSQL EXPLAIN (FORMAT YAML) — bad (Parallel Seq Scan, Disk Sort, Rows Removed, skew) vs clean
        String pgYamlBad = ""
                + "- Plan:\n"
                + "    Node Type: \"Sort\"\n"
                + "    Total Cost: 28000.50\n"
                + "    Plan Rows: 50\n"
                + "    Actual Rows: 40000\n"
                + "    Actual Loops: 1\n"
                + "    Sort Space Type: \"Disk\"\n"
                + "    Plans:\n"
                + "      - Node Type: \"Parallel Seq Scan\"\n"
                + "        Relation Name: \"t_order\"\n"
                + "        Total Cost: 19500.00\n"
                + "        Plan Rows: 100\n"
                + "        Actual Rows: 20000\n"
                + "        Actual Loops: 2\n"
                + "        Rows Removed by Filter: 75000\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport yamlRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(pgYamlBad);
        assertTrue(yamlRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.POSTGRESQL_YAML, yamlRes.format);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> yamlCodes = yamlRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue(yamlCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue(yamlCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_USING_FILESORT));
        assertTrue(yamlCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_DISK_SPILL));
        assertTrue(yamlCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_HIGH_FILTER_DISCARD));
        assertTrue(yamlCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_CARDINALITY_SKEW));

        String pgYamlClean = "- Plan:\n    Node Type: \"Index Only Scan\"\n    Index Name: \"idx_order_no\"\n"
                + "    Relation Name: \"t_order\"\n    Total Cost: 4.20\n    Plan Rows: 1\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport yamlClean =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(pgYamlClean);
        assertTrue(yamlClean.isParsed());
        assertTrue("Clean PG YAML plan must produce zero findings: " + yamlClean.findings, yamlClean.findings.isEmpty());

        // 2. SQLite EXPLAIN QUERY PLAN (modern tree + legacy pipe format vs clean SEARCH USING INDEX)
        String sqliteTreeBad = ""
                + "QUERY PLAN\n"
                + "|--SCAN t_order\n"
                + "|--USE TEMP B-TREE FOR GROUP BY\n"
                + "`--USE TEMP B-TREE FOR ORDER BY\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport sqliteBadRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(sqliteTreeBad);
        assertTrue(sqliteBadRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.SQLITE_QUERY_PLAN, sqliteBadRes.format);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> sqliteCodes = sqliteBadRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue(sqliteCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue(sqliteCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_USING_TEMPORARY));
        assertTrue(sqliteCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_USING_FILESORT));

        String sqliteLegacyClean = "0|0|0|SEARCH TABLE t_user USING INDEX idx_email (email=?)\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport sqliteCleanRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(sqliteLegacyClean);
        assertTrue(sqliteCleanRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.SQLITE_QUERY_PLAN, sqliteCleanRes.format);
        assertTrue("Clean SQLite SEARCH USING INDEX must be clean: " + sqliteCleanRes.findings,
                sqliteCleanRes.findings.isEmpty());

        // 3. Hardened parsers: MySQL 8 TREE cost range + float rows + Block nested loop;
        //    PG text Hash node Batches: 4 disk spill; MySQL JSON nested cost_info before table_name; Oracle DUAL clean
        String mysqlTreeRange = ""
                + "-> Block nested loop join  (cost=1.20..14500.50 rows=45000.5) (actual rows=45000 loops=1)\n"
                + "    -> Table scan on t_order  (cost=0.50..5200.25 rows=4.5e+04)\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport treeRangeRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(mysqlTreeRange);
        assertTrue(treeRangeRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.MYSQL_TREE, treeRangeRes.format);
        assertTrue(treeRangeRes.findings.stream().anyMatch(f -> f.code == ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_USING_JOIN_BUFFER));
        assertTrue(treeRangeRes.findings.stream().anyMatch(f -> f.code == ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));

        String pgHashSpill = ""
                + "Hash Join  (cost=100.00..900.00 rows=500 width=64) (actual time=2.1..15.2 rows=500 loops=1)\n"
                + "  ->  Index Scan Backward using idx_a on t_a  (cost=0.42..200.00 rows=500 width=32) (never executed)\n"
                + "  ->  Hash  (cost=50.00..50.00 rows=500 width=32) (actual time=1.0..1.0 rows=500 loops=1)\n"
                + "        Buckets: 1024  Batches: 4  Memory Usage: 64kB\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport pgHashRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(pgHashSpill);
        assertTrue(pgHashRes.isParsed());
        assertTrue("Hash Batches > 1 must attach PLAN_DISK_SPILL to Hash node: " + pgHashRes.findings,
                pgHashRes.findings.stream().anyMatch(f -> f.code == ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_DISK_SPILL));

        String mysqlJsonReordered = "{\"query_block\": {\"table\": {\"cost_info\": {\"read_cost\": \"100.0\"}, "
                + "\"table_name\": \"t_reordered\", \"access_type\": \"ALL\", \"rows_examined_per_scan\": 20000}}}";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport reorderedRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(mysqlJsonReordered);
        assertTrue("MySQL JSON with cost_info before table_name must parse cleanly", reorderedRes.isParsed());
        assertEquals("t_reordered", reorderedRes.nodes.get(0).tableName);
        assertTrue(reorderedRes.findings.stream().anyMatch(f -> f.code == ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));

        String oracleDual = ""
                + "-----------------------------------------------------------------------\n"
                + "| Id | Operation         | Name | Rows | Cost (%CPU)| Time     |\n"
                + "-----------------------------------------------------------------------\n"
                + "|  0 | SELECT STATEMENT  |      |    1 |     2   (0)| 00:00:01 |\n"
                + "|  1 |  TABLE ACCESS FULL| DUAL |    1 |     2   (0)| 00:00:01 |\n"
                + "-----------------------------------------------------------------------\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport oraDualRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(oracleDual);
        assertTrue(oraDualRes.isParsed());
        assertTrue("Oracle DUAL must not trigger PLAN_FULL_TABLE_SCAN: " + oraDualRes.findings,
                oraDualRes.findings.isEmpty());

        // 4. Conservative static slow-SQL silence checks (no false positives!)
        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE t_user (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  tenant_id BIGINT NOT NULL,\n"
                        + "  status VARCHAR(16) NOT NULL,\n"
                        + "  price DECIMAL(10,2),\n"
                        + "  qty INT,\n"
                        + "  created_at DATETIME,\n"
                        + "  KEY idx_tenant_status (tenant_id, status)\n"
                        + ");\n"
                        + "CREATE TABLE t_audit (id BIGINT PRIMARY KEY, actor_id BIGINT NOT NULL);\n");

        // Multiplication in SELECT list must NOT trigger SELECT_STAR
        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport multRes = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(
                getProject(), "SELECT price * qty AS total FROM t_user WHERE id = #{id}", null);
        assertTrue("Arithmetic price * qty must not trigger SELECT_STAR: " + multRes.findings, multRes.isClean());

        // SELECT 1 FROM DUAL must NOT trigger UNBOUNDED_SELECT
        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport dualSql = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(
                getProject(), "SELECT 1 FROM DUAL", null);
        assertTrue("SELECT 1 FROM DUAL must be clean: " + dualSql.findings, dualSql.isClean());

        // DATE_ADD(NOW(), INTERVAL 7 DAY) must NOT trigger FUNCTION_ON_FILTER_COLUMN on fake column 'INTERVAL'
        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport intervalSql = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(
                getProject(), "SELECT id FROM t_user WHERE id = #{id} AND DATE_ADD(NOW(), INTERVAL 7 DAY) > created_at", null);
        assertTrue("INTERVAL keyword in DATE_ADD must not trigger FUNCTION_ON_FILTER_COLUMN: " + intervalSql.findings,
                intervalSql.isClean());

        // Single-column PK equality + ORDER BY unindexed column must NOT warn ORDER_BY_UNINDEXED
        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport pkOrderSql = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(
                getProject(), "SELECT id, created_at FROM t_user WHERE id = #{id} ORDER BY created_at DESC", null);
        assertTrue("Single-row PK lookup with ORDER BY must stay silent: " + pkOrderSql.findings, pkOrderSql.isClean());

        // Raw ${...} in WHERE must fail closed on unindexed/leftmost-prefix checks
        ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport dollarWhereSql = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(
                getProject(), "SELECT id FROM t_user WHERE status = 'ACTIVE' ${ew.customSqlSegment}", null);
        assertTrue("Dynamic ${...} in WHERE must stay silent on composite index checks: " + dollarWhereSql.findings,
                dollarWhereSql.isClean());

        // Registered MyBatisSlowSqlInspection must fail closed on syntax-broken XML
        myFixture.configureByText("BrokenSlowMapper.xml",
                "<mapper namespace=\"demo.BrokenSlowMapper\">\n"
                        + "  <select id=\"broken\" resultType=\"long\">\n"
                        + "    SELECT * FROM t_user WHERE email LIKE '%abc'\n"
                        + "  </select\n"
                        + "</mapper>\n");
        List<String> brokenHighlights = myFixture.doHighlighting().stream()
                .map(HighlightInfo::getDescription)
                .filter(d -> d != null && d.contains("SELECT *"))
                .collect(Collectors.toList());
        assertTrue("Syntax-broken XML must fail closed in MyBatisSlowSqlInspection: " + brokenHighlights,
                brokenHighlights.isEmpty());

        // Registered AnalyzeExplainOutputAction on SQLite EXPLAIN QUERY PLAN
        AnAction explainAction = ActionManager.getInstance().getAction("org.mybatis.openhelper.testing.AnalyzeExplainOutput");
        myFixture.configureByText("sqlite_plan.txt", sqliteTreeBad);
        TestActionEvent ev = new TestActionEvent(explainAction);
        explainAction.update(ev);
        assertTrue(ev.getPresentation().isEnabledAndVisible());
        explainAction.actionPerformed(ev);
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport fromSqliteAction =
                MyBatisTestingActions.getLastExplainReport(getProject());
        assertNotNull(fromSqliteAction);
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.SQLITE_QUERY_PLAN, fromSqliteAction.format);
    }

    public void testStrictJsonFailClosedMysqlPossibleKeysPgFilterVariantsYamlCommentsAndSqliteUnion() {
        // 1. MySQL FORMAT=JSON possible_keys array + key NULL must detect PLAN_NO_INDEX_CHOSEN
        String mysqlJson = "{\"query_block\":{\"table\":{\"table_name\":\"t_user\",\"access_type\":\"ALL\","
                + "\"possible_keys\":[\"idx_status\",\"idx_email\"],\"key\":null,"
                + "\"rows_examined_per_scan\":50000,\"filtered\":\"5.00\"}}}";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport mysqlRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(mysqlJson);
        assertTrue("MySQL JSON with possible_keys array must parse: " + mysqlRes.errors, mysqlRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.MYSQL_JSON, mysqlRes.format);
        assertEquals("idx_status, idx_email", mysqlRes.nodes.get(0).possibleKeys);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> mysqlCodes = mysqlRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue("Expected full scan: " + mysqlCodes,
                mysqlCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue("possible_keys array + key NULL must report no index chosen: " + mysqlCodes,
                mysqlCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_NO_INDEX_CHOSEN));
        assertTrue("Low filtered percent must report filter discard: " + mysqlCodes,
                mysqlCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_HIGH_FILTER_DISCARD));

        // 2. Balanced but syntactically invalid JSON must fail closed instead of partially parsing
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport trailingComma =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(
                        "[{\"Plan\": {\"Node Type\": \"Seq Scan\", \"Total Cost\": 1.0,}}]");
        assertFalse("Trailing comma JSON must fail closed", trailingComma.isParsed());
        assertFalse(trailingComma.errors.isEmpty());
        assertTrue("Expected malformed PG JSON error: " + trailingComma.errors,
                trailingComma.errors.get(0).contains("Malformed PostgreSQL EXPLAIN JSON"));

        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport unquotedKey =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(
                        "{query_block: {\"table\": {\"table_name\": \"t_user\", \"access_type\": \"ALL\"}}}");
        assertFalse("Unquoted-key JSON must fail closed", unquotedKey.isParsed());
        assertFalse(unquotedKey.errors.isEmpty());
        assertTrue("Expected malformed MySQL JSON error: " + unquotedKey.errors,
                unquotedKey.errors.get(0).contains("Malformed MySQL EXPLAIN JSON"));

        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport trailingCommaMysql =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(
                        "{\"query_block\":{\"table\":{\"table_name\":\"t_user\",\"access_type\":\"ALL\",}}}");
        assertFalse("MySQL JSON trailing comma must fail closed", trailingCommaMysql.isParsed());
        assertFalse(trailingCommaMysql.errors.isEmpty());

        // 3. PostgreSQL JSON Rows Removed by Join Filter + Sort Method disk + Hash Batches
        String pgJson = "[{\"Plan\":{\"Node Type\":\"Hash Join\",\"Hash Batches\":4,\"Total Cost\":12000.0,"
                + "\"Plan Rows\":50,\"Actual Rows\":20000,\"Actual Loops\":1,\"Plans\":[{\"Node Type\":\"Parallel Seq Scan\","
                + "\"Relation Name\":\"t_order\",\"Total Cost\":9000.0,\"Plan Rows\":1000,\"Actual Rows\":5000,"
                + "\"Actual Loops\":4,\"Rows Removed by Join Filter\":25000}]}}]";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport pgJsonRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(pgJson);
        assertTrue("PG JSON variants must parse: " + pgJsonRes.errors, pgJsonRes.isParsed());
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> pgJsonCodes = pgJsonRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue(pgJsonCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue("Hash Batches > 1 must report disk spill: " + pgJsonCodes,
                pgJsonCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_DISK_SPILL));
        assertTrue("Rows Removed by Join Filter must report filter discard: " + pgJsonCodes,
                pgJsonCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_HIGH_FILTER_DISCARD));
        assertTrue("Estimated vs actual row skew must be detected: " + pgJsonCodes,
                pgJsonCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_CARDINALITY_SKEW));

        // 4. PostgreSQL text Rows Removed by Join Filter
        String pgJoinText = "Hash Join  (cost=100.00..500.00 rows=100 width=64) (actual time=1.0..20.0 rows=100 loops=1)\n"
                + "  ->  Seq Scan on t_a  (cost=0.00..50.00 rows=1000 width=32) (actual time=0.1..5.0 rows=5000 loops=1)\n"
                + "        Rows Removed by Join Filter: 20000\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport pgJoinRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(pgJoinText);
        assertTrue(pgJoinRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.POSTGRESQL_TEXT, pgJoinRes.format);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> pgJoinCodes = pgJoinRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue("Rows Removed by Join Filter in PG text must report filter discard: " + pgJoinCodes,
                pgJoinCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_HIGH_FILTER_DISCARD));

        // 5. PostgreSQL YAML inline comments on quoted/unquoted scalars + join filter
        String pgYaml = "- Plan:\n"
                + "    Node Type: \"Seq Scan\" # full scan\n"
                + "    Relation Name: \"t_user\" # table\n"
                + "    Total Cost: 15000.0\n"
                + "    Plan Rows: 50000\n"
                + "    Rows Removed by Join Filter: 12000 # discard\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport yamlRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(pgYaml);
        assertTrue("PG YAML with inline comments must parse: " + yamlRes.errors, yamlRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.POSTGRESQL_YAML, yamlRes.format);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> yamlCodes = yamlRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue("Inline-commented Seq Scan must still be recognized: " + yamlCodes,
                yamlCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
        assertTrue("Inline-commented join filter must be recognized: " + yamlCodes,
                yamlCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_HIGH_FILTER_DISCARD));

        // 6. SQLite UNION USING TEMP B-TREE is reported as temporary usage
        String sqliteUnion = "QUERY PLAN\n|--UNION USING TEMP B-TREE\n|--SCAN t_a\n";
        ExecutionPlanAndSlowSqlAnalyzer.ParsedExplainReport sqliteRes =
                ExecutionPlanAndSlowSqlAnalyzer.parseAndDiagnoseExplain(sqliteUnion);
        assertTrue(sqliteRes.isParsed());
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.SQLITE_QUERY_PLAN, sqliteRes.format);
        Set<ExecutionPlanAndSlowSqlAnalyzer.RuleCode> sqliteCodes = sqliteRes.findings.stream()
                .map(f -> f.code).collect(Collectors.toSet());
        assertTrue("UNION USING TEMP B-TREE must report temporary usage: " + sqliteCodes,
                sqliteCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_USING_TEMPORARY));
        assertTrue(sqliteCodes.contains(ExecutionPlanAndSlowSqlAnalyzer.RuleCode.PLAN_FULL_TABLE_SCAN));
    }
}
