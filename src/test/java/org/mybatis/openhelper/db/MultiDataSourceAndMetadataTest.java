package org.mybatis.openhelper.db;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.project.DumbServiceImpl;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.LocalSchemaIndex;
import org.mybatis.openhelper.sql.LocalSchemaModel;
import org.mybatis.openhelper.sql.MyBatisSqlInspection;

import javax.swing.*;
import javax.swing.event.TreeModelEvent;
import javax.swing.event.TreeModelListener;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeModel;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

/**
 * End-to-end IDEA 2021.1 fixture tests for offline database metadata modeling,
 * credential/network isolation guards, JSON metadata snapshots, multi-datasource
 * namespace routing, fail-closed ambiguity handling, and the offline schema tool window tree.
 */
public class MultiDataSourceAndMetadataTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package demo.orders; public interface OrderMapper {}");
        myFixture.addClass("package demo.analytics; public interface EventMapper {}");
        myFixture.addClass("package demo.billing; public interface InvoiceMapper {}");
        myFixture.addClass("package demo.shared; public interface SharedMapper {}");
        myFixture.enableInspections(new MyBatisSqlInspection());
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            DataSourceRegistry.getInstance(getProject()).clearAllCustomAndMockDataSources();
        } finally {
            super.tearDown();
        }
    }

    private List<String> sqlWarnings(PsiFile file) {
        myFixture.openFileInEditor(file.getVirtualFile());
        return myFixture.doHighlighting().stream()
                .map(HighlightInfo::getDescription)
                .filter(d -> d != null && !d.isEmpty())
                .collect(Collectors.toList());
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

    public void testOfflineCredentialAndNetworkIsolationGuards() {
        // 1. DataSourceDescriptor refuses JDBC URLs, network URIs, and credential strings
        String[] forbiddenValues = {
                "jdbc:mysql://localhost:3306/prod",
                "my_password_field",
                "secret-schema",
                "https://db.example.com/schema",
                "token=abc123"
        };
        for (String bad : forbiddenValues) {
            try {
                new DatabaseMetadataModel.DataSourceDescriptor(
                        "bad-ds", bad,
                        DatabaseMetadataModel.DataSourceKind.LOCAL_DDL,
                        MyBatisSettingsState.PaginationDialect.MYSQL,
                        null, Collections.emptyList(), Collections.emptyList(), true);
                fail("Expected IllegalArgumentException for unsafe marker: " + bad);
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains("credentials or live DB URLs"));
            }
        }

        // 2. Reserved default-local-ddl id cannot be overwritten
        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        try {
            registry.registerDataSource(registry.defaultLocalDdlDescriptor());
            fail("Expected IllegalArgumentException when overwriting built-in default-local-ddl");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains(DataSourceRegistry.DEFAULT_LOCAL_DDL_ID));
        }

        // 3. OfflineSnapshotParser refuses JSON containing credentials / jdbcUrl / malformed JSON
        DatabaseMetadataModel.DataSourceDescriptor snapDesc = new DatabaseMetadataModel.DataSourceDescriptor(
                "snap", "Snapshot",
                DatabaseMetadataModel.DataSourceKind.METADATA_SNAPSHOT,
                MyBatisSettingsState.PaginationDialect.POSTGRESQL,
                "public", Collections.emptyList(), Collections.emptyList(), true);

        OfflineSnapshotParser.ParseResult withPwd = OfflineSnapshotParser.parse(snapDesc,
                "{ \"password\": \"hunter2\", \"tables\": [] }", null);
        assertFalse(withPwd.isOk());
        assertNull(withPwd.catalog);
        assertTrue(withPwd.errors.stream().anyMatch(e -> e.contains("password")));

        OfflineSnapshotParser.ParseResult withJdbc = OfflineSnapshotParser.parse(snapDesc,
                "{ \"jdbcUrl\": \"jdbc:postgresql://host/db\", \"tables\": [] }", null);
        assertFalse(withJdbc.isOk());
        assertNull(withJdbc.catalog);

        OfflineSnapshotParser.ParseResult malformed = OfflineSnapshotParser.parse(snapDesc, "{ broken json", null);
        assertFalse(malformed.isOk());
        assertNull(malformed.catalog);
    }

    public void testJsonMetadataSnapshotRoundTripAndMultiDataSourceRouting() {
        // 1. Local DDL data source scoped to db/orders/ for demo.orders
        myFixture.addFileToProject("db/orders/orders.sql",
                "CREATE TABLE orders (\n"
                        + "  id BIGINT AUTO_INCREMENT PRIMARY KEY,\n"
                        + "  order_no VARCHAR(32) NOT NULL,\n"
                        + "  total_amount DECIMAL(12, 2) NOT NULL\n"
                        + ") COMMENT = 'Customer orders';\n");

        // 2. Offline JSON metadata snapshot scoped to db/analytics/events.schema.json for demo.analytics
        String snapshotJson = "{\n"
                + "  \"dialect\": \"POSTGRESQL\",\n"
                + "  \"schema\": \"analytics\",\n"
                + "  \"tables\": [\n"
                + "    {\n"
                + "      \"name\": \"events\",\n"
                + "      \"comment\": \"Tracking events\",\n"
                + "      \"columns\": [\n"
                + "        { \"name\": \"event_id\", \"type\": \"BIGSERIAL\", \"primaryKey\": true, \"notNull\": true, \"autoGenerated\": true },\n"
                + "        { \"name\": \"event_type\", \"type\": \"VARCHAR(64)\", \"notNull\": true },\n"
                + "        { \"name\": \"payload\", \"type\": \"JSONB\", \"notNull\": false }\n"
                + "      ],\n"
                + "      \"indexes\": [\n"
                + "        { \"name\": \"idx_events_type\", \"unique\": false, \"columns\": [\"event_type\"] }\n"
                + "      ]\n"
                + "    }\n"
                + "  ]\n"
                + "}\n";
        myFixture.addFileToProject("db/analytics/events.schema.json", snapshotJson);

        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        DatabaseMetadataModel.DataSourceDescriptor ordersDs = new DatabaseMetadataModel.DataSourceDescriptor(
                "orders-db", "Orders Local DDL",
                DatabaseMetadataModel.DataSourceKind.LOCAL_DDL,
                MyBatisSettingsState.PaginationDialect.MYSQL,
                "orders_schema",
                List.of("db/orders/"),
                List.of("demo.orders"),
                true);
        DatabaseMetadataModel.DataSourceDescriptor analyticsDs = new DatabaseMetadataModel.DataSourceDescriptor(
                "analytics-db", "Analytics Snapshot",
                DatabaseMetadataModel.DataSourceKind.METADATA_SNAPSHOT,
                MyBatisSettingsState.PaginationDialect.POSTGRESQL,
                "analytics",
                List.of("db/analytics/events.schema.json"),
                List.of("demo.analytics"),
                true);
        registry.registerDataSource(ordersDs);
        registry.registerDataSource(analyticsDs);

        // 3. In-memory mocked metadata catalog (strictly isolated from external DB) for demo.billing
        DatabaseMetadataModel.DataSourceDescriptor billingDs = new DatabaseMetadataModel.DataSourceDescriptor(
                "billing-mock", "Billing Mock Catalog",
                DatabaseMetadataModel.DataSourceKind.MOCK_CATALOG,
                MyBatisSettingsState.PaginationDialect.ORACLE,
                "billing",
                Collections.emptyList(),
                List.of("demo.billing"),
                true);
        DatabaseMetadataModel.TableMetadata invoicesTable = new DatabaseMetadataModel.TableMetadata(
                "billing-mock", "billing", "invoices", "Mock invoices",
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("invoice_id", "NUMBER(19)", true, true, false, null, true, "PK", null),
                        new DatabaseMetadataModel.ColumnMetadata("invoice_code", "VARCHAR2(32)", false, true, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);
        DatabaseMetadataModel.SchemaCatalog billingCatalog = new DatabaseMetadataModel.SchemaCatalog(
                billingDs, List.of(invoicesTable), Collections.emptyList(), Collections.emptyList());
        registry.registerMockCatalog(billingCatalog);

        // Verify JSON serialization round-trip preserves table, columns, and comment
        String exportedJson = OfflineSnapshotParser.toJson(billingCatalog);
        OfflineSnapshotParser.ParseResult reParsed = OfflineSnapshotParser.parse(billingDs, exportedJson, null);
        assertTrue("Round-tripped JSON snapshot must parse cleanly: " + reParsed.errors, reParsed.isOk());
        assertNotNull(reParsed.catalog.findTable("invoices"));
        assertEquals("Mock invoices", reParsed.catalog.findTable("invoices").comment);
        assertTrue(reParsed.catalog.findTable("invoices").findColumn("invoice_id").autoGenerated);

        // Verify namespace-scoped SQL validation & completion isolation
        PsiFile ordersMapperXml = myFixture.addFileToProject("demo/orders/OrderMapper.xml",
                "<mapper namespace='demo.orders.OrderMapper'>\n"
                        + "  <select id='validOrder'>SELECT order_no, total_amount FROM orders WHERE id = #{id}</select>\n"
                        + "  <select id='crossDbLeak'>SELECT event_type FROM events</select>\n"
                        + "  <select id='completeTable'>SELECT * FROM </select>\n"
                        + "</mapper>\n");
        List<String> orderWarnings = sqlWarnings(ordersMapperXml);
        assertTrue("orders-db mapper must flag table 'events' from analytics-db as unknown: " + orderWarnings,
                orderWarnings.stream().anyMatch(w -> w.contains("Table 'events' not found")));
        assertFalse("orders-db mapper must accept 'orders' table: " + orderWarnings,
                orderWarnings.stream().anyMatch(w -> w.contains("Table 'orders' not found")));

        List<String> orderTables = lookupStrings(ordersMapperXml, "SELECT * FROM ");
        assertTrue("orders-db completion should include 'orders': " + orderTables, orderTables.contains("orders"));
        assertFalse("orders-db completion must NOT leak 'events': " + orderTables, orderTables.contains("events"));

        PsiFile analyticsMapperXml = myFixture.addFileToProject("demo/analytics/EventMapper.xml",
                "<mapper namespace='demo.analytics.EventMapper'>\n"
                        + "  <select id='validEvent'>SELECT event_id, event_type, payload FROM events</select>\n"
                        + "  <select id='wrongTable'>SELECT id FROM orders</select>\n"
                        + "</mapper>\n");
        List<String> analyticsWarnings = sqlWarnings(analyticsMapperXml);
        assertTrue("analytics-db mapper must flag table 'orders' as unknown: " + analyticsWarnings,
                analyticsWarnings.stream().anyMatch(w -> w.contains("Table 'orders' not found")));
        assertFalse("analytics-db mapper must accept 'events' from JSON snapshot: " + analyticsWarnings,
                analyticsWarnings.stream().anyMatch(w -> w.contains("events")));

        PsiFile billingMapperXml = myFixture.addFileToProject("demo/billing/InvoiceMapper.xml",
                "<mapper namespace='demo.billing.InvoiceMapper'>\n"
                        + "  <select id='validInvoice'>SELECT invoice_id, invoice_code FROM invoices</select>\n"
                        + "  <select id='badCol'>SELECT missing_col FROM invoices</select>\n"
                        + "</mapper>\n");
        List<String> billingWarnings = sqlWarnings(billingMapperXml);
        assertTrue("billing-mock mapper must flag unknown column 'missing_col': " + billingWarnings,
                billingWarnings.stream().anyMatch(w -> w.contains("Column 'missing_col' not found")));
        assertFalse(billingWarnings.stream().anyMatch(w -> w.contains("invoice_code")));

        // Verify persistence state round-trip
        DataSourceRegistry.State persisted = registry.getState();
        assertNotNull(persisted);
        assertEquals(2, persisted.entries.size());
        registry.loadState(persisted);
        assertEquals(2, registry.getState().entries.size());

        // Verify offline tool window tree builds cleanly with all enabled data sources and tables
        DefaultMutableTreeNode treeRoot = new DefaultMutableTreeNode("Root");
        DefaultTreeModel treeModel = new DefaultTreeModel(treeRoot);
        MyBatisSchemaToolWindowFactory.rebuildTree(getProject(), treeRoot, treeModel);
        assertTrue("Tree root should contain configured data sources", treeRoot.getChildCount() >= 3);
    }

    public void testAmbiguousMultiDataSourceNamespaceFailsClosed() {
        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        DatabaseMetadataModel.DataSourceDescriptor dsA = new DatabaseMetadataModel.DataSourceDescriptor(
                "shared-a", "Shared A", DatabaseMetadataModel.DataSourceKind.MOCK_CATALOG,
                MyBatisSettingsState.PaginationDialect.MYSQL, null,
                Collections.emptyList(), List.of("demo.shared"), true);
        DatabaseMetadataModel.DataSourceDescriptor dsB = new DatabaseMetadataModel.DataSourceDescriptor(
                "shared-b", "Shared B", DatabaseMetadataModel.DataSourceKind.MOCK_CATALOG,
                MyBatisSettingsState.PaginationDialect.POSTGRESQL, null,
                Collections.emptyList(), List.of("demo.shared"), true);

        DatabaseMetadataModel.TableMetadata tA = new DatabaseMetadataModel.TableMetadata(
                "shared-a", null, "table_a", null,
                List.of(new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, true, null, null)),
                Collections.emptyList(), Collections.emptyList(), false, null);
        DatabaseMetadataModel.TableMetadata tB = new DatabaseMetadataModel.TableMetadata(
                "shared-b", null, "table_b", null,
                List.of(new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, true, null, null)),
                Collections.emptyList(), Collections.emptyList(), false, null);

        registry.registerMockCatalog(new DatabaseMetadataModel.SchemaCatalog(dsA, List.of(tA), List.of(), List.of()));
        registry.registerMockCatalog(new DatabaseMetadataModel.SchemaCatalog(dsB, List.of(tB), List.of(), List.of()));

        DatabaseMetadataModel.CatalogResolution res = registry.resolveForNamespace("demo.shared.SharedMapper");
        assertTrue("Equal-length prefix tie must be ambiguous", res.ambiguous);
        assertNull(res.catalog);
        assertEquals(2, res.matchedDataSourceIds.size());

        LocalSchemaModel.LocalSchema resolvedSchema =
                LocalSchemaIndex.getSchemaForNamespace(getProject(), "demo.shared.SharedMapper");
        assertTrue("Ambiguous namespace must fail closed to empty schema", resolvedSchema.isEmpty());

        PsiFile sharedXml = myFixture.addFileToProject("demo/shared/SharedMapper.xml",
                "<mapper namespace='demo.shared.SharedMapper'>\n"
                        + "  <select id='q'>SELECT id FROM unknown_table</select>\n"
                        + "</mapper>\n");
        List<String> warnings = sqlWarnings(sharedXml);
        assertTrue("Ambiguous multi-datasource namespace must stay silent on schema checks: " + warnings,
                warnings.isEmpty());

        // Longest prefix wins without ambiguity, and disabled sources are ignored
        DatabaseMetadataModel.DataSourceDescriptor specificDs = new DatabaseMetadataModel.DataSourceDescriptor(
                "shared-specific", "Specific Subpackage", DatabaseMetadataModel.DataSourceKind.MOCK_CATALOG,
                MyBatisSettingsState.PaginationDialect.MYSQL, null,
                Collections.emptyList(), List.of("demo.shared.special"), true);
        DatabaseMetadataModel.DataSourceDescriptor disabledDs = new DatabaseMetadataModel.DataSourceDescriptor(
                "shared-disabled", "Disabled Tie", DatabaseMetadataModel.DataSourceKind.MOCK_CATALOG,
                MyBatisSettingsState.PaginationDialect.MYSQL, null,
                Collections.emptyList(), List.of("demo.shared.special"), false);
        registry.registerMockCatalog(new DatabaseMetadataModel.SchemaCatalog(specificDs, List.of(tA), List.of(), List.of()));
        registry.registerMockCatalog(new DatabaseMetadataModel.SchemaCatalog(disabledDs, List.of(tB), List.of(), List.of()));

        DatabaseMetadataModel.CatalogResolution specificRes =
                registry.resolveForNamespace("demo.shared.special.SpecialMapper");
        assertFalse("Longest enabled prefix must win cleanly", specificRes.ambiguous);
        assertNotNull(specificRes.catalog);
        assertEquals("shared-specific", specificRes.catalog.descriptor.id);
    }

    public void testSchemaToolWindowRebuildTreeUsesReadActionAndUpdatesModelOnEdt() throws Exception {
        myFixture.addFileToProject("db/refresh_check.sql",
                "CREATE TABLE t_refresh_check (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  code VARCHAR(32) NOT NULL\n"
                        + ");\n");

        DefaultMutableTreeNode root = new DefaultMutableTreeNode("Offline Data Sources");
        DefaultTreeModel model = new DefaultTreeModel(root);
        AtomicInteger edtReloads = new AtomicInteger();
        AtomicInteger offEdtMutations = new AtomicInteger();
        model.addTreeModelListener(new TreeModelListener() {
            private void record() {
                if (SwingUtilities.isEventDispatchThread()) {
                    edtReloads.incrementAndGet();
                } else {
                    offEdtMutations.incrementAndGet();
                }
            }
            @Override public void treeNodesChanged(TreeModelEvent e) { record(); }
            @Override public void treeNodesInserted(TreeModelEvent e) { record(); }
            @Override public void treeNodesRemoved(TreeModelEvent e) { record(); }
            @Override public void treeStructureChanged(TreeModelEvent e) { record(); }
        });

        AtomicBoolean ranWithoutReadAccess = new AtomicBoolean(false);
        Future<?> refreshFuture = ApplicationManager.getApplication().executeOnPooledThread(() -> {
            Application app = ApplicationManager.getApplication();
            ranWithoutReadAccess.set(!app.isDispatchThread() && !app.isReadAccessAllowed());
            MyBatisSchemaToolWindowFactory.rebuildTree(getProject(), root, model);
        });
        refreshFuture.get(10, TimeUnit.SECONDS);
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();

        assertTrue("Schema refresh test must start outside EDT and without read access", ranWithoutReadAccess.get());
        assertEquals("Tree model must never be mutated off EDT", 0, offEdtMutations.get());
        assertTrue("Tree model must reload on EDT", edtReloads.get() >= 1);

        boolean foundTable = false;
        for (int i = 0; i < root.getChildCount(); i++) {
            DefaultMutableTreeNode dsNode = (DefaultMutableTreeNode) root.getChildAt(i);
            for (int j = 0; j < dsNode.getChildCount(); j++) {
                DefaultMutableTreeNode tableNode = (DefaultMutableTreeNode) dsNode.getChildAt(j);
                if (String.valueOf(tableNode.getUserObject()).startsWith("t_refresh_check")) {
                    foundTable = true;
                }
            }
        }
        assertTrue("Schema refresh under ReadAction must load t_refresh_check from local DDL", foundTable);

        // In dumb mode, rebuildTree replaces stale nodes with indexing indicator instead of keeping stale schema
        DumbServiceImpl dumbService = DumbServiceImpl.getInstance(getProject());
        dumbService.setDumb(true);
        try {
            MyBatisSchemaToolWindowFactory.rebuildTree(getProject(), root, model);
            assertEquals(1, root.getChildCount());
            assertEquals("Indexing in progress...",
                    String.valueOf(((DefaultMutableTreeNode) root.getChildAt(0)).getUserObject()));
        } finally {
            dumbService.setDumb(false);
        }
    }
}
