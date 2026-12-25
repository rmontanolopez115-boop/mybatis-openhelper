package org.mybatis.openhelper.db;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.TestActionEvent;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.codegen.SafeChangeApplier;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.MyBatisSqlInspection;

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * End-to-end IDEA 2021.1 fixture tests for offline database consistency checks:
 * <ul>
 *   <li>Registered {@link MyBatisEntitySchemaInspection} (missing table, missing column, SQL/Java type mismatch,
 *       BIGINT narrowing, primitive-on-nullable, nullability drift, PK mismatch, length overflow,
 *       omitted NOT NULL column + quick fix, and conservative silence on duplicates/enums/helpers)</li>
 *   <li>Enhanced {@link MyBatisSqlInspection} ({@code useGeneratedKeys}/{@code keyColumn} checks,
 *       {@code <resultMap>} {@code <id>} non-PK warning, SQL/Java type mismatch, and {@code typeHandler} exemption)</li>
 *   <li>Project-wide {@link DatabaseConsistencyChecker#checkProject} &amp; registered
 *       {@link MyBatisDbActions.CheckDatabaseConsistencyAction} (including broken foreign keys &amp; duplicate tables)</li>
 * </ul>
 */
public class DatabaseConsistencyCheckTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public final class Integer {}");
        myFixture.addClass("package java.lang; public final class Boolean {}");
        myFixture.addClass("package java.math; public class BigDecimal {}");
        myFixture.addClass("package java.time; public class LocalDateTime {}");
        myFixture.addClass("package java.util; public interface List<E> {}");
        myFixture.addClass("package javax.persistence; public @interface Table { String name() default \"\"; }");
        myFixture.addClass("package javax.persistence; public @interface Id {}");
        myFixture.addClass("package javax.persistence; public @interface Transient {}");
        myFixture.addClass("package javax.persistence;\n"
                + "public @interface Column {\n"
                + "  String name() default \"\";\n"
                + "  boolean nullable() default true;\n"
                + "  int length() default 255;\n"
                + "}\n");
        myFixture.enableInspections(new MyBatisEntitySchemaInspection(), new MyBatisSqlInspection());
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            SafeChangeApplier.setTestDecision(getProject(), null);
            DataSourceRegistry.getInstance(getProject()).clearAllCustomAndMockDataSources();
        } finally {
            super.tearDown();
        }
    }

    private List<String> highlightDescriptions(PsiFile file) {
        myFixture.openFileInEditor(file.getVirtualFile());
        return myFixture.doHighlighting().stream()
                .map(HighlightInfo::getDescription)
                .filter(d -> d != null && !d.isEmpty())
                .collect(Collectors.toList());
    }

    public void testEntitySchemaConsistencyPositiveNegativeAndQuickFix() {
        DatabaseMetadataModel.DataSourceDescriptor desc = new DatabaseMetadataModel.DataSourceDescriptor(
                "consistency-mock", "Consistency Mock DB",
                DatabaseMetadataModel.DataSourceKind.MOCK_CATALOG,
                MyBatisSettingsState.PaginationDialect.MYSQL,
                "app", Collections.emptyList(), Collections.emptyList(), true);

        DatabaseMetadataModel.TableMetadata ordersTable = new DatabaseMetadataModel.TableMetadata(
                "consistency-mock", "app", "orders", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, true, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("order_no", "VARCHAR(32)", false, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("amount", "DECIMAL(10, 2)", false, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("retry_count", "INT", false, false, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("status", "VARCHAR(16)", false, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("created_at", "TIMESTAMP", false, false, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("tenant_code", "VARCHAR(16)", false, true, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);

        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        registry.registerMockCatalog(new DatabaseMetadataModel.SchemaCatalog(
                desc, List.of(ordersTable), Collections.emptyList(), Collections.emptyList()));
        registry.setActiveDataSourceId("consistency-mock");

        // 1. Clean matching entity + enum + @Transient + unrelated helper -> ZERO warnings
        myFixture.addClass("package demo; public enum OrderStatus { NEW, PAID }");
        PsiFile cleanEntity = myFixture.addFileToProject("demo/CleanOrder.java",
                "package demo;\n"
                        + "import java.math.BigDecimal;\n"
                        + "import java.time.LocalDateTime;\n"
                        + "import java.util.List;\n"
                        + "import javax.persistence.*;\n"
                        + "@Table(name = \"orders\")\n"
                        + "public class CleanOrder {\n"
                        + "  @Id private Long id;\n"
                        + "  @Column(length = 32, nullable = false) private String orderNo;\n"
                        + "  private BigDecimal amount;\n"
                        + "  private Integer retryCount;\n"
                        + "  private OrderStatus status;\n"
                        + "  private LocalDateTime createdAt;\n"
                        + "  private String tenantCode;\n"
                        + "  @Transient private String cachedLabel;\n"
                        + "  private List<String> tags;\n"
                        + "}\n");
        List<String> cleanWarnings = highlightDescriptions(cleanEntity);
        assertTrue("Matching entity must produce zero warnings: " + cleanWarnings, cleanWarnings.isEmpty());

        PsiFile helperClass = myFixture.addFileToProject("demo/OrderHelper.java",
                "package demo; public class OrderHelper { private String foo; }");
        assertTrue("Unannotated helper class must stay silent", highlightDescriptions(helperClass).isEmpty());

        // 2. Entity with explicit @Table pointing to missing table
        PsiFile missingTableEntity = myFixture.addFileToProject("demo/GhostEntity.java",
                "package demo;\n"
                        + "import javax.persistence.Table;\n"
                        + "@Table(name = \"no_such_table\")\n"
                        + "public class GhostEntity { private Long id; }\n");
        List<String> ghostWarnings = highlightDescriptions(missingTableEntity);
        assertTrue("Must flag missing @Table: " + ghostWarnings,
                ghostWarnings.stream().anyMatch(w -> w.contains("Table 'no_such_table'") && w.contains("not found")));

        // 3. Entity with every consistency violation:
        //    - id: Integer on BIGINT (narrowing)
        //    - orderNo: @Column(length = 128) on VARCHAR(32) (length overflow)
        //    - amount: String on DECIMAL (type mismatch)
        //    - retryCount: primitive int on nullable INT (primitive-on-nullable)
        //    - status: @Id on non-PK column (PK mismatch)
        //    - createdAt: @Column(nullable = false) on nullable TIMESTAMP (nullability drift)
        //    - phantomCol: missing column in table
        //    - omits required NOT NULL column 'tenant_code'
        PsiFile brokenEntity = myFixture.addFileToProject("demo/BrokenOrder.java",
                "package demo;\n"
                        + "import java.time.LocalDateTime;\n"
                        + "import javax.persistence.*;\n"
                        + "@Table(name = \"orders\")\n"
                        + "public class BrokenOrder {\n"
                        + "  private Integer id;\n"
                        + "  @Column(length = 128) private String orderNo;\n"
                        + "  private String amount;\n"
                        + "  private int retryCount;\n"
                        + "  @Id private String status;\n"
                        + "  @Column(nullable = false) private LocalDateTime createdAt;\n"
                        + "  private String phantomCol;\n"
                        + "}\n");
        List<String> brokenWarnings = highlightDescriptions(brokenEntity);
        assertTrue("Must flag BIGINT narrowing: " + brokenWarnings,
                brokenWarnings.stream().anyMatch(w -> w.contains("may overflow BIGINT")));
        assertTrue("Must flag length overflow: " + brokenWarnings,
                brokenWarnings.stream().anyMatch(w -> w.contains("max length (128) exceeds") && w.contains("(32)")));
        assertTrue("Must flag DECIMAL vs String type mismatch: " + brokenWarnings,
                brokenWarnings.stream().anyMatch(w -> w.contains("incompatible with column 'amount'")));
        assertTrue("Must flag primitive on nullable column: " + brokenWarnings,
                brokenWarnings.stream().anyMatch(w -> w.contains("Primitive field 'retryCount'")));
        assertTrue("Must flag @Id on non-PK column: " + brokenWarnings,
                brokenWarnings.stream().anyMatch(w -> w.contains("not a PRIMARY KEY")));
        assertTrue("Must flag nullability drift: " + brokenWarnings,
                brokenWarnings.stream().anyMatch(w -> w.contains("marked non-null") && w.contains("nullable")));
        assertTrue("Must flag missing column phantom_col: " + brokenWarnings,
                brokenWarnings.stream().anyMatch(w -> w.contains("Column 'phantom_col'") && w.contains("not found")));
        assertTrue("Must flag omitted NOT NULL column tenant_code: " + brokenWarnings,
                brokenWarnings.stream().anyMatch(w -> w.contains("omits NOT NULL column(s)") && w.contains("tenant_code")));

        // 4. Quick fix on unmapped required column merges missing field safely via preview!
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        myFixture.openFileInEditor(brokenEntity.getVirtualFile());
        int clsPos = brokenEntity.getText().indexOf("BrokenOrder");
        myFixture.getEditor().getCaretModel().moveToOffset(clsPos + 2);
        IntentionAction fix = myFixture.findSingleIntention("Merge entity and CRUD with offline schema (preview)");
        myFixture.launchAction(fix);
        org.mybatis.openhelper.codegen.GenerationPlan lastPlan = SafeChangeApplier.getLastPlan(getProject());
        SafeChangeApplier.ApplyResult lastRes = SafeChangeApplier.getLastApplyResult(getProject());
        assertTrue("Quick fix must merge omitted tenantCode field into BrokenOrder; lastPlan="
                        + (lastPlan == null ? "NULL"
                        : ("applicable=" + lastPlan.isApplicable() + ", refusal=" + lastPlan.refusalReason
                        + ", changes=" + lastPlan.changes.size()))
                        + ", lastRes=" + (lastRes == null ? "NULL"
                        : ("applied=" + lastRes.applied + ", cancelled=" + lastRes.cancelled + ", err=" + lastRes.error))
                        + ", text=\n" + brokenEntity.getText(),
                brokenEntity.getText().contains("private String tenantCode;"));
    }

    public void testXmlGeneratedKeysResultMapTypesAndProjectConsistencyAction() {
        DatabaseMetadataModel.DataSourceDescriptor desc = new DatabaseMetadataModel.DataSourceDescriptor(
                "audit-mock", "Audit Mock DB",
                DatabaseMetadataModel.DataSourceKind.MOCK_CATALOG,
                MyBatisSettingsState.PaginationDialect.MYSQL,
                "audit", Collections.emptyList(), Collections.emptyList(), true);

        DatabaseMetadataModel.TableMetadata usersTable = new DatabaseMetadataModel.TableMetadata(
                "audit-mock", "audit", "users", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("id", "VARCHAR(36)", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("email", "VARCHAR(128)", false, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("age", "INT", false, false, false, null, false, null, null)
                ),
                List.of(
                        new DatabaseMetadataModel.ForeignKeyMetadata("org_id", "orgs", "id") // broken FK column & target table!
                ),
                Collections.emptyList(), false, null);

        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        registry.registerMockCatalog(new DatabaseMetadataModel.SchemaCatalog(
                desc, List.of(usersTable), Collections.emptyList(), Collections.emptyList()));
        registry.setActiveDataSourceId("audit-mock");

        myFixture.addClass("package demo;\n"
                + "import javax.persistence.Table;\n"
                + "@Table(name = \"users\")\n"
                + "public class User {\n"
                + "  private String id;\n"
                + "  private String email;\n"
                + "  private Integer age;\n"
                + "}\n");
        myFixture.addClass("package demo; public interface UserMapper {}");
        myFixture.addClass("package demo; public class CustomHandler {}");

        PsiFile xml = myFixture.addFileToProject("demo/UserMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <resultMap id='BadMap' type='demo.User'>\n"
                        + "    <id column='email' property='email'/>\n"
                        + "    <result column='age' property='email'/>\n"
                        + "    <result column='age' property='id' typeHandler='demo.CustomHandler'/>\n"
                        + "  </resultMap>\n"
                        + "  <insert id='badKeyCol' useGeneratedKeys='true' keyColumn='no_such_col'>\n"
                        + "    INSERT INTO users (id, email) VALUES (#{id}, #{email})\n"
                        + "  </insert>\n"
                        + "  <insert id='nonAutoKey' useGeneratedKeys='true'>\n"
                        + "    INSERT INTO users (id, email) VALUES (#{id}, #{email})\n"
                        + "  </insert>\n"
                        + "</mapper>\n");

        List<String> xmlWarnings = highlightDescriptions(xml);
        assertTrue("Must flag <id> on non-PK column email: " + xmlWarnings,
                xmlWarnings.stream().anyMatch(w -> w.contains("<id> column 'email' is not a PRIMARY KEY")));
        assertTrue("Must flag SQL/Java type mismatch INT vs String on resultMap: " + xmlWarnings,
                xmlWarnings.stream().anyMatch(w -> w.contains("incompatible with column 'age'")));
        assertEquals("Custom typeHandler mapping must stay exempt (only 1 type mismatch warning)",
                1, xmlWarnings.stream().filter(w -> w.contains("incompatible with column 'age'")).count());
        assertTrue("Must flag missing keyColumn: " + xmlWarnings,
                xmlWarnings.stream().anyMatch(w -> w.contains("keyColumn 'no_such_col' not found")));
        assertTrue("Must flag useGeneratedKeys on non-auto-generated table: " + xmlWarnings,
                xmlWarnings.stream().anyMatch(w -> w.contains("no auto-generated primary key")));

        // Run registered CheckDatabaseConsistencyAction and inspect structured report
        AnAction action = ActionManager.getInstance().getAction("org.mybatis.openhelper.db.CheckDatabaseConsistency");
        assertNotNull("CheckDatabaseConsistency action must be registered", action);
        TestActionEvent event = new TestActionEvent(action);
        action.update(event);
        assertTrue(event.getPresentation().isEnabledAndVisible());
        action.actionPerformed(event);

        DatabaseConsistencyChecker.ConsistencyReport report = MyBatisDbActions.getLastConsistencyReport(getProject());
        assertNotNull(report);
        assertFalse(report.isClean());
        assertTrue("Report must include broken foreign key issues: " + report.formatSummary(),
                report.issues.stream().anyMatch(i -> i.kind == DatabaseConsistencyChecker.IssueKind.BROKEN_FOREIGN_KEY));
        assertTrue("Report must include generated key mismatch issues: " + report.formatSummary(),
                report.issues.stream().anyMatch(i -> i.kind == DatabaseConsistencyChecker.IssueKind.GENERATED_KEY_MISMATCH));

        // Duplicate table definition: entity inspection stays conservative/silent while project audit reports DUPLICATE_TABLE
        DatabaseMetadataModel.TableMetadata dupTable = new DatabaseMetadataModel.TableMetadata(
                "audit-mock", "audit", "users", null,
                List.of(new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, true, null, null)),
                Collections.emptyList(), Collections.emptyList(), false, null);
        registry.registerMockCatalog(new DatabaseMetadataModel.SchemaCatalog(
                desc, List.of(usersTable, dupTable), Collections.emptyList(), Collections.emptyList()));

        PsiFile userEntityFile = myFixture.addFileToProject("demo/DupUser.java",
                "package demo; import javax.persistence.Table; @Table(name = \"users\") "
                        + "public class DupUser { private String unknownCol; }");
        assertTrue("Entity inspection must stay silent on duplicate table definition",
                highlightDescriptions(userEntityFile).isEmpty());

        DatabaseConsistencyChecker.ConsistencyReport dupReport =
                DatabaseConsistencyChecker.checkProject(getProject(), "audit-mock");
        assertTrue("Catalog audit must flag DUPLICATE_TABLE: " + dupReport.formatSummary(),
                dupReport.issues.stream().anyMatch(i -> i.kind == DatabaseConsistencyChecker.IssueKind.DUPLICATE_TABLE));
    }
}
