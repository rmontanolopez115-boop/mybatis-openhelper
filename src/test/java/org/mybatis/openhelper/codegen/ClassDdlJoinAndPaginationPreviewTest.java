package org.mybatis.openhelper.codegen;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiJavaFile;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.navigation.GeneratePaginationJavaIntention;
import org.mybatis.openhelper.navigation.PaginationGenerator;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.LocalSchemaIndex;
import org.mybatis.openhelper.sql.LocalSchemaModel;

/**
 * End-to-end IDEA 2021.1 fixture tests for:
 * <ul>
 *   <li>Java class -&gt; SQL DDL generation across dialects, append mode, and overwrite refusal</li>
 *   <li>JOIN generation: flat {@code <association>}/{@code <collection>} and dialect-aware JSON aggregation</li>
 *   <li>Pagination diff preview cancellation and safe {@code ORDER BY} count stripping</li>
 * </ul>
 */
public class ClassDdlJoinAndPaginationPreviewTest extends LightJavaCodeInsightFixtureTestCase {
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
        myFixture.addClass("package java.lang; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends java.lang.Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package javax.persistence; public @interface Table { String name() default \"\"; }");
        myFixture.addClass("package javax.persistence; public @interface Id {}");
        myFixture.addClass("package javax.persistence; public @interface Transient {}");
        myFixture.addClass("package javax.persistence;\n"
                + "public @interface Column {\n"
                + "  String name() default \"\";\n"
                + "  boolean nullable() default true;\n"
                + "  int length() default 255;\n"
                + "  int precision() default 0;\n"
                + "  int scale() default 0;\n"
                + "}\n");
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            SafeChangeApplier.setTestDecision(getProject(), null);
            MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
        } finally {
            super.tearDown();
        }
    }

    private void openAt(PsiFile file, String token, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + delta);
    }

    public void testClassToDdlAcrossDialectsLiveSchemaParsingAndOverwriteRefusal() {
        PsiFile entityFile = myFixture.addFileToProject("demo/Account.java",
                "package demo;\n"
                        + "import java.math.BigDecimal;\n"
                        + "import java.time.LocalDateTime;\n"
                        + "import java.util.List;\n"
                        + "import javax.persistence.*;\n"
                        + "/** User account table */\n"
                        + "@Table(name = \"accounts\")\n"
                        + "public class Account {\n"
                        + "  private static final long serialVersionUID = 1L;\n"
                        + "  /** Primary identifier */\n"
                        + "  @Id private Long id;\n"
                        + "  @Column(name = \"acct_no\", nullable = false, length = 32) private String accountNo;\n"
                        + "  @Column(precision = 14, scale = 4) private BigDecimal balance;\n"
                        + "  private boolean active;\n"
                        + "  private LocalDateTime createdAt;\n"
                        + "  private byte[] avatar;\n"
                        + "  @Transient private String tempToken;\n"
                        + "  private transient int cachedHash;\n"
                        + "  private List<String> tags;\n"
                        + "}\n");
        PsiFile interfaceFile = myFixture.addFileToProject("demo/NotEntity.java",
                "package demo; public interface NotEntity {}");

        // 1. Non-entity interface must not offer DDL intention
        openAt(interfaceFile, "NotEntity", 2);
        assertEmpty(myFixture.filterAvailableIntentions(GenerateDdlFromClassIntention.TEXT));

        // 2. Cancel preview -> zero DDL file created
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);
        openAt(entityFile, "class Account", 7);
        myFixture.launchAction(myFixture.findSingleIntention(GenerateDdlFromClassIntention.TEXT));
        assertNull("Cancelled preview must not create accounts.sql",
                myFixture.findFileInTempDir("demo/accounts.sql"));

        // 3. Approve preview (MYSQL) -> creates accounts.sql, skips @Transient/static/transient/List with warning
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        openAt(entityFile, "class Account", 7);
        myFixture.launchAction(myFixture.findSingleIntention(GenerateDdlFromClassIntention.TEXT));

        GenerationPlan ddlPlan = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(ddlPlan);
        assertTrue("Non-scalar field 'tags' should be noted in warnings: " + ddlPlan.warnings,
                ddlPlan.warnings.stream().anyMatch(w -> w.contains("tags")));

        PsiFile createdSql = getPsiManager().findFile(myFixture.findFileInTempDir("demo/accounts.sql"));
        assertNotNull("accounts.sql must be created", createdSql);
        String mysqlDdl = createdSql.getText();
        assertTrue(mysqlDdl, mysqlDdl.contains("CREATE TABLE IF NOT EXISTS `accounts`"));
        assertTrue(mysqlDdl, mysqlDdl.contains("`id` BIGINT NOT NULL AUTO_INCREMENT COMMENT 'Primary identifier'"));
        assertTrue(mysqlDdl, mysqlDdl.contains("`acct_no` VARCHAR(32) NOT NULL"));
        assertTrue(mysqlDdl, mysqlDdl.contains("`balance` DECIMAL(14, 4)"));
        assertTrue(mysqlDdl, mysqlDdl.contains("`active` TINYINT(1) NOT NULL"));
        assertTrue(mysqlDdl, mysqlDdl.contains("`created_at` DATETIME"));
        assertTrue(mysqlDdl, mysqlDdl.contains("`avatar` BLOB"));
        assertTrue(mysqlDdl, mysqlDdl.contains("PRIMARY KEY (`id`)"));
        assertFalse(mysqlDdl, mysqlDdl.contains("temp_token"));
        assertFalse(mysqlDdl, mysqlDdl.contains("cached_hash"));
        assertFalse(mysqlDdl, mysqlDdl.contains("serial_version"));

        // Generated DDL must parse cleanly in LocalSchemaIndex!
        LocalSchemaModel.SchemaTable parsed = LocalSchemaIndex.getSchema(getProject()).findTable("accounts");
        assertNotNull("Generated DDL must be indexed by LocalSchemaIndex", parsed);
        assertNotNull(parsed.findColumn("acct_no"));
        assertTrue(parsed.findColumn("id").primaryKey);
        assertTrue(parsed.findColumn("id").autoGenerated);

        // 4. Second invocation must refuse overwriting existing accounts.sql!
        openAt(entityFile, "class Account", 7);
        assertEmpty("Must refuse overwriting existing accounts.sql",
                myFixture.filterAvailableIntentions(GenerateDdlFromClassIntention.TEXT));

        // 5. Verify PostgreSQL and Oracle dialect rendering + safe append to existing schema file
        PsiClass acctCls = ((PsiJavaFile) entityFile).getClasses()[0];
        String pgDdl = ClassToDdlGenerator.renderCreateTableDdl(
                acctCls, "accounts", MyBatisSettingsState.PaginationDialect.POSTGRESQL, new java.util.ArrayList<>());
        assertTrue(pgDdl, pgDdl.contains("id BIGSERIAL"));
        assertTrue(pgDdl, pgDdl.contains("active BOOLEAN NOT NULL"));
        assertTrue(pgDdl, pgDdl.contains("avatar BYTEA"));

        String oracleDdl = ClassToDdlGenerator.renderCreateTableDdl(
                acctCls, "accounts", MyBatisSettingsState.PaginationDialect.ORACLE, new java.util.ArrayList<>());
        assertTrue(oracleDdl, oracleDdl.contains("CREATE TABLE accounts"));
        assertTrue(oracleDdl, oracleDdl.contains("id NUMBER(19) NOT NULL GENERATED BY DEFAULT AS IDENTITY"));
        assertTrue(oracleDdl, oracleDdl.contains("acct_no VARCHAR2(32) NOT NULL"));
        assertTrue(oracleDdl, oracleDdl.contains("balance NUMBER(14, 4)"));

        // Append into an existing .sql file that already defines 'accounts' -> refused; another file -> succeeds!
        GenerationPlan dupAppend = ClassToDdlGenerator.planAppendToDdlFile(acctCls, createdSql, null);
        assertFalse("Must refuse appending duplicate table into same SQL file", dupAppend.isApplicable());

        PsiFile otherSql = myFixture.addFileToProject("db/other.sql", "CREATE TABLE audit_log (id BIGINT PRIMARY KEY);\n");
        GenerationPlan okAppend = ClassToDdlGenerator.planAppendToDdlFile(
                acctCls, otherSql, MyBatisSettingsState.PaginationDialect.SQL_STANDARD);
        assertTrue(okAppend.isApplicable());
        assertTrue(SafeChangeApplier.apply(getProject(), okAppend).applied);
        assertTrue(otherSql.getText(), otherSql.getText().contains("CREATE TABLE IF NOT EXISTS accounts"));
        assertTrue(otherSql.getText(), otherSql.getText().contains("GENERATED BY DEFAULT AS IDENTITY"));
    }

    public void testJoinGenerationFlatCollectionAssociationAndJsonAggregation() {
        myFixture.addClass("package demo;\n"
                + "import java.util.List;\n"
                + "import javax.persistence.Id;\n"
                + "import javax.persistence.Table;\n"
                + "@Table(name = \"customers\")\n"
                + "public class Customer {\n"
                + "  @Id private Long id;\n"
                + "  private String name;\n"
                + "  private List<PurchaseOrder> orders;\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "import java.math.BigDecimal;\n"
                + "import javax.persistence.Id;\n"
                + "import javax.persistence.Table;\n"
                + "@Table(name = \"purchase_orders\")\n"
                + "public class PurchaseOrder {\n"
                + "  @Id private Long id;\n"
                + "  private Long buyerRefId;\n"
                + "  private BigDecimal total;\n"
                + "  private Customer customer;\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "public class Orphan {\n"
                + "  private Long id;\n"
                + "  private Unrelated target;\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "public class Unrelated { private Long code; }\n");

        // Explicit FOREIGN KEY with non-standard column name 'buyer_ref_id' proves DDL FK parsing works!
        myFixture.addFileToProject("db/fk_schema.sql",
                "CREATE TABLE customers (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  name VARCHAR(64) NOT NULL\n"
                        + ");\n"
                        + "CREATE TABLE purchase_orders (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  buyer_ref_id BIGINT NOT NULL,\n"
                        + "  total DECIMAL(10, 2),\n"
                        + "  CONSTRAINT fk_po_customer FOREIGN KEY (buyer_ref_id) REFERENCES customers(id)\n"
                        + ");\n");

        PsiFile customerMapperJava = myFixture.addFileToProject("demo/CustomerMapper.java",
                "package demo;\npublic interface CustomerMapper {\n}\n");
        PsiFile customerMapperXml = myFixture.addFileToProject("demo/CustomerMapper.xml",
                "<mapper namespace=\"demo.CustomerMapper\">\n</mapper>\n");

        PsiFile poMapperJava = myFixture.addFileToProject("demo/PurchaseOrderMapper.java",
                "package demo;\npublic interface PurchaseOrderMapper {\n}\n");
        PsiFile poMapperXml = myFixture.addFileToProject("demo/PurchaseOrderMapper.xml",
                "<mapper namespace=\"demo.PurchaseOrderMapper\">\n</mapper>\n");

        PsiFile orphanMapperJava = myFixture.addFileToProject("demo/OrphanMapper.java",
                "package demo;\npublic interface OrphanMapper {\n}\n");
        myFixture.addFileToProject("demo/OrphanMapper.xml",
                "<mapper namespace=\"demo.OrphanMapper\">\n</mapper>\n");

        // 1. Flat 1:N (<collection>) JOIN via registered GenerateJoinQueryIntention using explicit DDL FK!
        openAt(customerMapperJava, "CustomerMapper", 3);
        myFixture.launchAction(myFixture.findSingleIntention(GenerateJoinQueryIntention.TEXT));

        assertTrue(customerMapperJava.getText(), customerMapperJava.getText().contains("List<Customer> selectCustomerWithOrders();"));
        String cXml = customerMapperXml.getText();
        assertTrue(cXml, cXml.contains("<collection property=\"orders\" ofType=\"demo.PurchaseOrder\" columnPrefix=\"orders_\">"));
        assertTrue(cXml, cXml.contains("LEFT JOIN purchase_orders c ON c.buyer_ref_id = p.id"));
        assertTrue(cXml, cXml.contains("c.total AS orders_total"));
        assertFalse(PsiTreeUtil.hasErrorElements(customerMapperJava));
        assertFalse(PsiTreeUtil.hasErrorElements(customerMapperXml));

        // Second flat JOIN invocation declines because selectCustomerWithOrders already exists
        openAt(customerMapperJava, "CustomerMapper", 3);
        assertEmpty(myFixture.filterAvailableIntentions(GenerateJoinQueryIntention.TEXT));

        // 2. Flat N:1 (<association>) JOIN on PurchaseOrderMapper
        openAt(poMapperJava, "PurchaseOrderMapper", 3);
        myFixture.launchAction(myFixture.findSingleIntention(GenerateJoinQueryIntention.TEXT));
        assertTrue(poMapperJava.getText(), poMapperJava.getText().contains("List<PurchaseOrder> selectPurchaseOrderWithCustomer();"));
        assertTrue(poMapperXml.getText(), poMapperXml.getText().contains(
                "<association property=\"customer\" javaType=\"demo.Customer\" columnPrefix=\"customer_\">"));
        assertTrue(poMapperXml.getText(), poMapperXml.getText().contains("LEFT JOIN customers c ON c.id = p.buyer_ref_id"));

        // 3. JSON Aggregation JOIN (POSTGRESQL) via registered GenerateJoinJsonQueryIntention
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.POSTGRESQL;
        openAt(customerMapperJava, "CustomerMapper", 3);
        myFixture.launchAction(myFixture.findSingleIntention(GenerateJoinJsonQueryIntention.TEXT));

        PsiFile jsonDto = getPsiManager().findFile(myFixture.findFileInTempDir("demo/CustomerWithOrdersJsonView.java"));
        assertNotNull("JSON view DTO must be created", jsonDto);
        assertTrue(jsonDto.getText(), jsonDto.getText().contains("private String ordersJson;"));
        assertTrue(jsonDto.getText(), jsonDto.getText().contains("public String getOrdersJson()"));
        assertFalse(PsiTreeUtil.hasErrorElements(jsonDto));

        assertTrue(customerMapperJava.getText(),
                customerMapperJava.getText().contains("List<CustomerWithOrdersJsonView> selectCustomerWithOrdersJson();"));
        assertTrue(customerMapperXml.getText(), customerMapperXml.getText().contains("json_agg(json_build_object("));
        assertTrue(customerMapperXml.getText(), customerMapperXml.getText().contains("GROUP BY p.id, p.name"));
        assertTrue(customerMapperXml.getText(), customerMapperXml.getText().contains("<result property=\"ordersJson\" column=\"orders_json\"/>"));
        assertFalse(PsiTreeUtil.hasErrorElements(customerMapperXml));

        // 4. MYSQL JSON aggregation on PurchaseOrderMapper (N:1 JSON_OBJECT)
        MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
        openAt(poMapperJava, "PurchaseOrderMapper", 3);
        myFixture.launchAction(myFixture.findSingleIntention(GenerateJoinJsonQueryIntention.TEXT));
        assertTrue(poMapperXml.getText(), poMapperXml.getText().contains("JSON_OBJECT('id', c.id, 'name', c.name)"));

        // 5. Negative safety: OrphanMapper has unresolvable join key -> both JOIN intentions refused!
        openAt(orphanMapperJava, "OrphanMapper", 3);
        assertEmpty(myFixture.filterAvailableIntentions(GenerateJoinQueryIntention.TEXT));
        assertEmpty(myFixture.filterAvailableIntentions(GenerateJoinJsonQueryIntention.TEXT));
    }

    public void testPaginationDiffPreviewCancelAndOrderByCountOptimization() {
        myFixture.addClass("package demo; public class Item { private Long id; private String name; }");
        PsiFile javaFile = myFixture.addFileToProject("demo/ItemMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface ItemMapper {\n"
                        + "  List<Item> findActive(@Param(\"status\") Integer status);\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("demo/ItemMapper.xml",
                "<mapper namespace=\"demo.ItemMapper\">\n"
                        + "  <select id=\"findActive\" resultType=\"demo.Item\">\n"
                        + "    SELECT id, name FROM items WHERE status = #{status} ORDER BY id DESC\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // 1. Cancel pagination diff preview -> zero edits!
        String beforeJava = javaFile.getText();
        String beforeXml = xmlFile.getText();
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);

        openAt(javaFile, "findActive", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));
        GenerationPlan preview = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(preview);
        assertEquals(2, preview.changes.size());
        assertEquals(beforeJava, javaFile.getText());
        assertEquals(beforeXml, xmlFile.getText());

        // 2. Approve pagination diff preview -> applies both files, keeps ORDER BY in Page, strips redundant ORDER BY in Count!
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        openAt(javaFile, "findActive", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GeneratePaginationJavaIntention.TEXT));

        String afterXml = xmlFile.getText();
        int pageStart = afterXml.indexOf("id=\"findActivePage\"");
        int countStart = afterXml.indexOf("id=\"countFindActive\"");
        assertTrue(pageStart > 0 && countStart > pageStart);
        String pageBlock = afterXml.substring(pageStart, countStart);
        String countBlock = afterXml.substring(countStart);

        assertTrue("Page query must keep ORDER BY: " + pageBlock, pageBlock.contains("ORDER BY id DESC"));
        assertFalse("Count query should strip redundant trailing ORDER BY: " + countBlock, countBlock.contains("ORDER BY"));
        assertTrue(countBlock, countBlock.contains("SELECT COUNT(1)"));
        assertFalse(PsiTreeUtil.hasErrorElements(javaFile));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));

        // Verify PaginationGenerator.planFromMethod refuses re-generation now that companions exist
        PsiClass cls = ((PsiJavaFile) javaFile).getClasses()[0];
        assertFalse(PaginationGenerator.planFromMethod(cls.getMethods()[0]).isApplicable());
    }

    public void testDuplicateForeignKeyAmbiguityFailsClosedAndRegisteredActionsWorkEndToEnd() {
        myFixture.addClass("package demo;\n"
                + "import java.util.List;\n"
                + "import javax.persistence.Id;\n"
                + "import javax.persistence.Table;\n"
                + "@Table(name = \"members\")\n"
                + "public class Member {\n"
                + "  @Id private Long id;\n"
                + "  private String name;\n"
                + "  private List<Shipment> shipments;\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "import javax.persistence.Id;\n"
                + "import javax.persistence.Table;\n"
                + "@Table(name = \"shipments\")\n"
                + "public class Shipment {\n"
                + "  @Id private Long id;\n"
                + "  private Long senderId;\n"
                + "  private Long receiverId;\n"
                + "}\n");
        myFixture.addFileToProject("db/ambig_fk.sql",
                "CREATE TABLE members (id BIGINT PRIMARY KEY, name VARCHAR(64));\n"
                        + "CREATE TABLE shipments (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  sender_id BIGINT NOT NULL,\n"
                        + "  receiver_id BIGINT NOT NULL,\n"
                        + "  FOREIGN KEY (sender_id) REFERENCES members(id),\n"
                        + "  FOREIGN KEY (receiver_id) REFERENCES members(id)\n"
                        + ");\n");
        PsiFile memberMapper = myFixture.addFileToProject("demo/MemberMapper.java",
                "package demo;\npublic interface MemberMapper {}\n");
        myFixture.addFileToProject("demo/MemberMapper.xml",
                "<mapper namespace=\"demo.MemberMapper\"></mapper>\n");

        // Two FKs between shipments and members -> ambiguous -> JOIN must fail closed!
        PsiClass memberMapperCls = ((PsiJavaFile) memberMapper).getClasses()[0];
        GenerationPlan ambigJoin = JoinQueryGenerator.planJoinQuery(
                memberMapperCls, JoinQueryGenerator.JoinMode.FLAT, "shipments", null);
        assertFalse("Ambiguous dual foreign keys must fail closed", ambigJoin.isApplicable());

        // End-to-end execution of registered GenerateDdlAction via IDEA ActionManager / testAction
        PsiFile simpleEntity = myFixture.addFileToProject("demo/Product.java",
                "package demo;\npublic class Product {\n  private Long id;\n  private String sku;\n}\n");
        openAt(simpleEntity, "class Product", 7);
        com.intellij.openapi.actionSystem.AnAction ddlAction =
                com.intellij.openapi.actionSystem.ActionManager.getInstance()
                        .getAction("org.mybatis.openhelper.codegen.GenerateDdl");
        assertNotNull(ddlAction);
        com.intellij.openapi.actionSystem.Presentation presentation = myFixture.testAction(ddlAction);
        assertTrue("GenerateDdlAction should be enabled on concrete entity", presentation.isEnabledAndVisible());
        PsiFile productDdl = getPsiManager().findFile(myFixture.findFileInTempDir("demo/product.sql"));
        assertNotNull("GenerateDdlAction must actually create product.sql", productDdl);
        assertTrue(productDdl.getText(), productDdl.getText().contains("CREATE TABLE IF NOT EXISTS `product`"));
    }
}
