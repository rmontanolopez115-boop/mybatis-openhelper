package org.mybatis.openhelper.db;

import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.MyBatisSqlInspection;

import java.util.Collections;
import java.util.List;

/**
 * End-to-end IDEA 2021.1 fixture tests for:
 * <ul>
 *   <li>Offline database metadata -&gt; CRUD generation (auto-generated keys, assigned PKs, composite PKs,
 *       tables without PKs, pure PK join tables, batch multi-table generation, duplicate table refusal)</li>
 *   <li>PSI-based incremental safe merge preserving custom entity fields/methods, custom mapper methods,
 *       custom XML mappings, nested associations, and hand-customized SQL statements</li>
 *   <li>Mandatory diff preview (cancel-without-mutation, drift abort, idempotency, syntax-error refusal)</li>
 * </ul>
 */
public class DatabaseToCrudAndIncrementalMergeTest extends LightJavaCodeInsightFixtureTestCase {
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
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Mapper {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Select { String[] value(); }");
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
            DataSourceRegistry.getInstance(getProject()).clearAllCustomAndMockDataSources();
        } finally {
            super.tearDown();
        }
    }

    private DatabaseMetadataModel.SchemaCatalog buildMockCatalog(
            String id, List<DatabaseMetadataModel.TableMetadata> tables) {
        DatabaseMetadataModel.DataSourceDescriptor desc = new DatabaseMetadataModel.DataSourceDescriptor(
                id, "Mock " + id,
                DatabaseMetadataModel.DataSourceKind.MOCK_CATALOG,
                MyBatisSettingsState.PaginationDialect.MYSQL,
                "shop", Collections.emptyList(), Collections.emptyList(), true);
        return new DatabaseMetadataModel.SchemaCatalog(desc, tables, Collections.emptyList(), Collections.emptyList());
    }

    private void openAt(PsiFile file, String token, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + delta);
    }

    public void testCrudGenerationKeyInferenceCompositePkNoPkAndPreviewCancellation() {
        DatabaseMetadataModel.TableMetadata autoPkTable = new DatabaseMetadataModel.TableMetadata(
                "shop-mock", "shop", "t_customer", "Customer master table",
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, true, "Primary key", null),
                        new DatabaseMetadataModel.ColumnMetadata("full_name", "VARCHAR(64)", false, true, false, null, false, "Customer name", null),
                        new DatabaseMetadataModel.ColumnMetadata("balance", "DECIMAL(12, 2)", false, false, true, "0.00", false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);

        DatabaseMetadataModel.TableMetadata assignedPkTable = new DatabaseMetadataModel.TableMetadata(
                "shop-mock", "shop", "api_key", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("key_uuid", "VARCHAR(36)", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("label", "VARCHAR(64)", false, true, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);

        DatabaseMetadataModel.TableMetadata compositePkTable = new DatabaseMetadataModel.TableMetadata(
                "shop-mock", "shop", "tenant_order", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("tenant_id", "BIGINT", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("order_no", "VARCHAR(32)", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("status", "VARCHAR(16)", false, true, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);

        DatabaseMetadataModel.TableMetadata noPkTable = new DatabaseMetadataModel.TableMetadata(
                "shop-mock", "shop", "audit_log", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("event_msg", "VARCHAR(255)", false, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("created_at", "DATETIME", false, true, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);

        DatabaseMetadataModel.TableMetadata pureJoinTable = new DatabaseMetadataModel.TableMetadata(
                "shop-mock", "shop", "user_role", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("user_id", "BIGINT", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("role_id", "BIGINT", true, true, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);

        DatabaseMetadataModel.SchemaCatalog catalog = buildMockCatalog("shop-mock",
                List.of(autoPkTable, assignedPkTable, compositePkTable, noPkTable, pureJoinTable));

        // 1. Cancel preview -> zero files created
        CrudGenerationConfig customerCfg = CrudGenerationConfig.builder("shop.entity", "shop.mapper")
                .tablePrefix("t_")
                .generateJpaAnnotations(true)
                .allowIncrementalMerge(false)
                .build();
        GenerationPlan customerPlan = CrudCodeGenerator.planCrudForTable(getProject(), catalog, "t_customer", customerCfg);
        assertTrue(customerPlan.isApplicable());
        assertEquals(3, customerPlan.changes.size());
        assertTrue(customerPlan.fullUnifiedDiff().contains("useGeneratedKeys=\"true\""));

        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);
        SafeChangeApplier.ApplyResult cancelRes = SafeChangeApplier.previewAndApply(getProject(), customerPlan);
        assertTrue(cancelRes.cancelled);
        assertNull("Cancelled preview must not create entity", myFixture.findFileInTempDir("shop/entity/Customer.java"));
        assertNull("Cancelled preview must not create mapper", myFixture.findFileInTempDir("shop/mapper/CustomerMapper.java"));
        assertNull("Cancelled preview must not create xml", myFixture.findFileInTempDir("shop/mapper/CustomerMapper.xml"));

        // 2. Approve preview -> creates Customer, CustomerMapper, CustomerMapper.xml with inferred generated key
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        SafeChangeApplier.ApplyResult okRes = SafeChangeApplier.previewAndApply(getProject(), customerPlan);
        assertTrue("Apply should succeed: " + okRes.error, okRes.applied);

        PsiFile entityFile = getPsiManager().findFile(myFixture.findFileInTempDir("shop/entity/Customer.java"));
        PsiFile mapperFile = getPsiManager().findFile(myFixture.findFileInTempDir("shop/mapper/CustomerMapper.java"));
        PsiFile xmlFile = getPsiManager().findFile(myFixture.findFileInTempDir("shop/mapper/CustomerMapper.xml"));
        assertNotNull(entityFile);
        assertNotNull(mapperFile);
        assertNotNull(xmlFile);
        assertFalse(PsiTreeUtil.hasErrorElements(entityFile));
        assertFalse(PsiTreeUtil.hasErrorElements(mapperFile));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));

        String entityText = entityFile.getText();
        assertTrue(entityText, entityText.contains("@Table(name = \"t_customer\")"));
        assertTrue(entityText, entityText.contains("private BigDecimal balance;"));
        assertTrue(entityText, entityText.contains("import java.math.BigDecimal;"));
        assertTrue(entityText, entityText.contains("Customer master table"));

        String mapperText = mapperFile.getText();
        assertTrue(mapperText, mapperText.contains("@Mapper"));
        assertTrue(mapperText, mapperText.contains("Customer selectByPrimaryKey(Long id);"));
        assertTrue(mapperText, mapperText.contains("int insertSelective(Customer record);"));

        String xmlText = xmlFile.getText();
        assertTrue(xmlText, xmlText.contains("useGeneratedKeys=\"true\" keyProperty=\"id\" keyColumn=\"id\""));
        assertTrue(xmlText, xmlText.contains("INSERT INTO t_customer (full_name, balance)"));
        assertTrue(xmlText, xmlText.contains("<id column=\"id\" property=\"id\"/>"));

        // 3. Re-running with allowIncrementalMerge=false must refuse overwrite
        GenerationPlan refuseOverwrite = CrudCodeGenerator.planCrudForTable(getProject(), catalog, "t_customer", customerCfg);
        assertFalse(refuseOverwrite.isApplicable());
        assertTrue(refuseOverwrite.refusalReason.contains("already exist"));

        // 4. Batch generation for assigned PK + composite PK + no-PK + pure-PK join table
        CrudGenerationConfig batchCfg = CrudGenerationConfig.builder("shop.entity", "shop.mapper").build();
        GenerationPlan batchPlan = CrudCodeGenerator.planCrudForTables(
                getProject(), catalog, List.of("api_key", "tenant_order", "audit_log", "user_role"), batchCfg);
        assertTrue(batchPlan.isApplicable());
        assertEquals(12, batchPlan.changes.size());
        assertTrue("No-PK table warning expected: " + batchPlan.warnings,
                batchPlan.warnings.stream().anyMatch(w -> w.contains("audit_log") && w.contains("no primary key")));
        assertTrue("Pure-PK join table warning expected: " + batchPlan.warnings,
                batchPlan.warnings.stream().anyMatch(w -> w.contains("user_role") && w.contains("only primary key")));

        SafeChangeApplier.ApplyResult batchRes = SafeChangeApplier.previewAndApply(getProject(), batchPlan);
        assertTrue(batchRes.applied);

        // Verify assigned PK omits useGeneratedKeys and includes key_uuid in INSERT
        String apiKeyXml = getPsiManager().findFile(myFixture.findFileInTempDir("shop/mapper/ApiKeyMapper.xml")).getText();
        assertFalse(apiKeyXml, apiKeyXml.contains("useGeneratedKeys"));
        assertTrue(apiKeyXml, apiKeyXml.contains("INSERT INTO api_key (key_uuid, label)"));

        // Verify composite PK uses @Param annotations and compound WHERE
        String compMapper = getPsiManager().findFile(myFixture.findFileInTempDir("shop/mapper/TenantOrderMapper.java")).getText();
        assertTrue(compMapper, compMapper.contains("@Param(\"tenantId\") Long tenantId, @Param(\"orderNo\") String orderNo"));
        String compXml = getPsiManager().findFile(myFixture.findFileInTempDir("shop/mapper/TenantOrderMapper.xml")).getText();
        assertFalse(compXml, compXml.contains("useGeneratedKeys"));
        assertTrue(compXml, compXml.contains("WHERE tenant_id = #{tenantId} AND order_no = #{orderNo}"));

        // Verify no-PK table never emits WHERE-less UPDATE or DELETE
        String auditXml = getPsiManager().findFile(myFixture.findFileInTempDir("shop/mapper/AuditLogMapper.xml")).getText();
        assertFalse(auditXml, auditXml.contains("updateByPrimaryKey"));
        assertFalse(auditXml, auditXml.contains("deleteByPrimaryKey"));
        assertTrue(auditXml, auditXml.contains("id=\"insert\""));
        assertTrue(auditXml, auditXml.contains("id=\"selectAll\""));

        // Verify pure-PK join table omits empty UPDATE statements
        String joinXml = getPsiManager().findFile(myFixture.findFileInTempDir("shop/mapper/UserRoleMapper.xml")).getText();
        assertFalse(joinXml, joinXml.contains("updateByPrimaryKey"));
        assertTrue(joinXml, joinXml.contains("deleteByPrimaryKey"));

        // 5. Duplicate table definition must fail closed
        DatabaseMetadataModel.SchemaCatalog dupCatalog = buildMockCatalog("dup-mock",
                List.of(assignedPkTable, assignedPkTable));
        GenerationPlan dupPlan = CrudCodeGenerator.planCrudForTable(getProject(), dupCatalog, "api_key", batchCfg);
        assertFalse("Duplicate table definition must refuse CRUD generation", dupPlan.isApplicable());
        assertTrue(dupPlan.refusalReason.contains("duplicate"));
    }

    public void testIncrementalSafeMergePreservesCustomCodeIdempotencyAndSafetyGuards() {
        // 1. Register v1 mock schema for 'users' and generate initial CRUD
        DatabaseMetadataModel.TableMetadata usersV1 = new DatabaseMetadataModel.TableMetadata(
                "app-mock", "app", "users", "Users table",
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, true, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("user_name", "VARCHAR(64)", false, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("email", "VARCHAR(128)", false, false, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("status", "INT", false, true, true, "1", false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("legacy_note", "VARCHAR(64)", false, false, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);

        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        DatabaseMetadataModel.SchemaCatalog catV1 = buildMockCatalog("app-mock", List.of(usersV1));
        registry.registerMockCatalog(catV1);
        registry.setActiveDataSourceId("app-mock");

        CrudGenerationConfig cfg = CrudGenerationConfig.builder("app.entity", "app.mapper").build();
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        assertTrue(SafeChangeApplier.previewAndApply(getProject(),
                CrudCodeGenerator.planCrudForTable(getProject(), catV1, "users", cfg)).applied);

        // 2. Developer customizes Entity, Mapper interface, and Mapper XML
        VirtualFile entityVf = myFixture.findFileInTempDir("app/entity/Users.java");
        VirtualFile mapperVf = myFixture.findFileInTempDir("app/mapper/UsersMapper.java");
        VirtualFile xmlVf = myFixture.findFileInTempDir("app/mapper/UsersMapper.xml");
        assertNotNull(entityVf);
        assertNotNull(mapperVf);
        assertNotNull(xmlVf);

        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            FileDocumentManager fdm = FileDocumentManager.getInstance();
            // Add custom transient field & custom helper method to entity
            Document entityDoc = fdm.getDocument(entityVf);
            String eTxt = entityDoc.getText();
            eTxt = eTxt.replace("package app.entity;\n", "package app.entity;\n\nimport javax.persistence.Transient;\n");
            eTxt = eTxt.replace("public class Users {\n",
                    "public class Users {\n    @Transient\n    private String displayTag;\n");
            int lastBraceE = eTxt.lastIndexOf('}');
            eTxt = eTxt.substring(0, lastBraceE)
                    + "\n    public String customSummary() {\n        return userName;\n    }\n}\n";
            entityDoc.setText(eTxt);

            // Add custom method & annotated method to mapper
            Document mapperDoc = fdm.getDocument(mapperVf);
            String mTxt = mapperDoc.getText();
            mTxt = mTxt.replace("import java.util.List;\n",
                    "import java.util.List;\nimport org.apache.ibatis.annotations.Param;\nimport org.apache.ibatis.annotations.Select;\n");
            int lastBraceM = mTxt.lastIndexOf('}');
            mTxt = mTxt.substring(0, lastBraceM)
                    + "    List<Users> findActiveByEmail(@Param(\"email\") String email);\n\n"
                    + "    @Select(\"SELECT COUNT(*) FROM users\")\n"
                    + "    long countAllUsers();\n}\n";
            mapperDoc.setText(mTxt);

            // Customize XML: extra jdbcType on email, custom resultMap, custom <select>, AND hand-customized selectAll!
            Document xmlDoc = fdm.getDocument(xmlVf);
            String xTxt = xmlDoc.getText();
            xTxt = xTxt.replace("<result column=\"email\" property=\"email\"/>",
                    "<result column=\"email\" property=\"email\" jdbcType=\"VARCHAR\"/>");
            xTxt = xTxt.replace("FROM users\n    </select>",
                    "FROM users\n        WHERE status = 1\n    </select>");
            xTxt = xTxt.replace("</mapper>",
                    "    <resultMap id=\"CustomSummaryMap\" type=\"app.entity.Users\">\n"
                            + "        <id column=\"id\" property=\"id\"/>\n"
                            + "    </resultMap>\n"
                            + "    <select id=\"findActiveByEmail\" resultMap=\"BaseResultMap\">\n"
                            + "        SELECT * FROM users WHERE email = #{email}\n"
                            + "    </select>\n"
                            + "</mapper>");
            xmlDoc.setText(xTxt);
            PsiDocumentManager.getInstance(getProject()).commitAllDocuments();
        });

        // 3. Schema evolves to v2: add phone & credit_limit, change status INT -> VARCHAR(32), drop legacy_note
        DatabaseMetadataModel.TableMetadata usersV2 = new DatabaseMetadataModel.TableMetadata(
                "app-mock", "app", "users", "Users table",
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, true, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("user_name", "VARCHAR(64)", false, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("email", "VARCHAR(128)", false, false, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("status", "VARCHAR(32)", false, true, true, "'ACTIVE'", false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("phone", "VARCHAR(32)", false, true, false, null, false, "Phone", null),
                        new DatabaseMetadataModel.ColumnMetadata("credit_limit", "DECIMAL(12, 2)", false, false, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);
        registry.registerMockCatalog(buildMockCatalog("app-mock", List.of(usersV2)));

        // 4. Invoke registered MergeCrudWithSchemaIntention on entity -> CANCEL first -> zero mutation
        PsiFile entityPsi = getPsiManager().findFile(entityVf);
        String entityBeforeMerge = entityPsi.getText();
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);
        openAt(entityPsi, "class Users", 6);
        myFixture.launchAction(myFixture.findSingleIntention(MergeCrudWithSchemaIntention.TEXT));
        assertEquals("Cancelled merge must not modify entity", entityBeforeMerge, entityPsi.getText());

        // 5. Verify optimistic concurrency drift guard: modify file after plan creation, apply must abort!
        GenerationPlan stalePlan = CrudCodeGenerator.planMergeForExistingEntity(
                ((com.intellij.psi.PsiJavaFile) entityPsi).getClasses()[0]);
        assertTrue("stalePlan refused: " + stalePlan.refusalReason, stalePlan.isApplicable());
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            Document d = FileDocumentManager.getInstance().getDocument(entityVf);
            d.setText(d.getText() + "// concurrent user edit\n");
            PsiDocumentManager.getInstance(getProject()).commitDocument(d);
        });
        SafeChangeApplier.ApplyResult driftRes = SafeChangeApplier.apply(getProject(), stalePlan);
        assertFalse("Apply must abort when file changed since preview", driftRes.applied);
        assertTrue(driftRes.error.contains("changed since preview"));

        // 6. Approve fresh incremental merge via registered intention
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        openAt(entityPsi, "class Users", 6);
        myFixture.launchAction(myFixture.findSingleIntention(MergeCrudWithSchemaIntention.TEXT));

        GenerationPlan mergePlan = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(mergePlan);
        assertTrue("Warning for preserved dropped field expected: " + mergePlan.warnings,
                mergePlan.warnings.stream().anyMatch(w -> w.contains("legacy_note") && w.contains("preserved")));
        assertTrue("Warning for preserved customized selectAll expected: " + mergePlan.warnings,
                mergePlan.warnings.stream().anyMatch(w -> w.contains("selectAll") && w.contains("customized")));

        PsiFile mergedEntity = getPsiManager().findFile(entityVf);
        PsiFile mergedMapper = getPsiManager().findFile(mapperVf);
        PsiFile mergedXml = getPsiManager().findFile(xmlVf);
        assertFalse(PsiTreeUtil.hasErrorElements(mergedEntity));
        assertFalse(PsiTreeUtil.hasErrorElements(mergedMapper));
        assertFalse(PsiTreeUtil.hasErrorElements(mergedXml));

        // Verify Entity merge results
        String eAfter = mergedEntity.getText();
        assertTrue("Added phone field", eAfter.contains("private String phone;"));
        assertTrue("Added creditLimit field", eAfter.contains("private BigDecimal creditLimit;"));
        assertTrue("Updated status type to String", eAfter.contains("private String status;"));
        assertTrue("Updated getStatus return type", eAfter.contains("public String getStatus()"));
        assertTrue("Preserved custom @Transient field", eAfter.contains("private String displayTag;"));
        assertTrue("Preserved custom business method", eAfter.contains("public String customSummary()"));
        assertTrue("Non-destructively preserved dropped column field", eAfter.contains("private String legacyNote;"));

        // Verify Mapper merge preserved 100% of custom methods
        String mAfter = mergedMapper.getText();
        assertTrue(mAfter, mAfter.contains("findActiveByEmail"));
        assertTrue(mAfter, mAfter.contains("countAllUsers"));

        // Verify XML merge results
        String xAfter = mergedXml.getText();
        assertTrue("Added phone to BaseResultMap", xAfter.contains("column=\"phone\" property=\"phone\""));
        assertTrue("Added credit_limit to BaseResultMap", xAfter.contains("column=\"credit_limit\" property=\"creditLimit\""));
        assertFalse("Removed dropped legacy_note from BaseResultMap", xAfter.contains("column=\"legacy_note\""));
        assertTrue("Preserved extra jdbcType attribute on email", xAfter.contains("jdbcType=\"VARCHAR\""));
        assertTrue("Updated Base_Column_List with phone & credit_limit", xAfter.contains("phone, credit_limit"));
        assertTrue("Updated insert with phone", xAfter.contains("phone"));
        assertTrue("Preserved custom resultMap", xAfter.contains("id=\"CustomSummaryMap\""));
        assertTrue("Preserved custom select", xAfter.contains("id=\"findActiveByEmail\""));
        assertTrue("Preserved hand-customized selectAll WHERE clause", xAfter.contains("WHERE status = 1"));

        // 7. Re-running merge immediately must be idempotent (zero changes)
        GenerationPlan idempotentPlan = CrudCodeGenerator.planMergeForExistingEntity(
                ((com.intellij.psi.PsiJavaFile) mergedEntity).getClasses()[0]);
        assertFalse("Second merge with unchanged schema must be a no-op: " + idempotentPlan.changes,
                idempotentPlan.isApplicable());
        assertTrue(idempotentPlan.refusalReason.contains("Already up to date"));

        // 8. Syntax error in existing XML must fail closed
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            Document xmlDoc = FileDocumentManager.getInstance().getDocument(xmlVf);
            xmlDoc.setText("<mapper namespace=\"app.mapper.UsersMapper\"><select id=\"broken\"");
            PsiDocumentManager.getInstance(getProject()).commitDocument(xmlDoc);
        });
        GenerationPlan brokenXmlPlan = CrudCodeGenerator.planMergeForExistingEntity(
                ((com.intellij.psi.PsiJavaFile) mergedEntity).getClasses()[0]);
        assertFalse("Malformed XML must fail closed", brokenXmlPlan.isApplicable());
        assertTrue(brokenXmlPlan.refusalReason.contains("syntax errors"));
    }

    public void testGenerateCrudFromDdlIntentionEndToEnd() {
        PsiFile ddlFile = myFixture.addFileToProject("schema/products.sql",
                "CREATE TABLE products (\n"
                        + "  id BIGINT AUTO_INCREMENT PRIMARY KEY,\n"
                        + "  sku VARCHAR(32) NOT NULL,\n"
                        + "  price DECIMAL(10, 2) NOT NULL\n"
                        + ");\n");
        PsiFile emptySql = myFixture.addFileToProject("schema/query_only.sql",
                "SELECT 1;\n");

        // Negative: non-DDL SQL file must not offer CRUD intention
        openAt(emptySql, "SELECT", 2);
        assertEmpty(myFixture.filterAvailableIntentions(GenerateCrudFromDdlIntention.TEXT));

        // Positive: CREATE TABLE offers CRUD intention and creates Entity + Mapper + XML
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        openAt(ddlFile, "products", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GenerateCrudFromDdlIntention.TEXT));

        VirtualFile entityVf = myFixture.findFileInTempDir("demo/entity/Products.java");
        VirtualFile mapperVf = myFixture.findFileInTempDir("demo/mapper/ProductsMapper.java");
        VirtualFile xmlVf = myFixture.findFileInTempDir("demo/mapper/ProductsMapper.xml");
        assertNotNull("Products.java must be created from DDL", entityVf);
        assertNotNull("ProductsMapper.java must be created from DDL", mapperVf);
        assertNotNull("ProductsMapper.xml must be created from DDL", xmlVf);

        // Generated XML must pass MyBatisSqlInspection with zero warnings!
        myFixture.enableInspections(new MyBatisSqlInspection());
        myFixture.openFileInEditor(xmlVf);
        List<String> xmlWarnings = myFixture.doHighlighting().stream()
                .map(com.intellij.codeInsight.daemon.impl.HighlightInfo::getDescription)
                .filter(d -> d != null && !d.isEmpty() && !d.contains("URI is not registered"))
                .collect(java.util.stream.Collectors.toList());
        assertTrue("Generated CRUD XML should have zero SQL inspection warnings: " + xmlWarnings, xmlWarnings.isEmpty());

        com.intellij.psi.xml.XmlFile generated = (com.intellij.psi.xml.XmlFile) getPsiManager().findFile(xmlVf);
        com.intellij.psi.xml.XmlTag selective = java.util.Arrays.stream(generated.getRootTag().findSubTags("update"))
                .filter(tag -> "updateByPrimaryKeySelective".equals(tag.getAttributeValue("id")))
                .findFirst().orElseThrow();
        java.util.Map<String, Object> patch = new java.util.HashMap<>();
        patch.put("id", 42);
        patch.put("sku", null);
        patch.put("price", null);
        String empty = org.mybatis.openhelper.testing.ParameterizedSqlTester.evaluateAndRender(selective, patch).renderedSql;
        assertEquals("UPDATE products SET sku = sku WHERE 1 = 0", empty);
        patch.put("price", 15);
        String priced = org.mybatis.openhelper.testing.ParameterizedSqlTester.evaluateAndRender(selective, patch).renderedSql;
        assertEquals("UPDATE products SET price = 15 WHERE id = 42", priced);

        // Verify registered GenerateCrudFromSchemaAction is present
        com.intellij.openapi.actionSystem.AnAction crudAction =
                com.intellij.openapi.actionSystem.ActionManager.getInstance()
                        .getAction("org.mybatis.openhelper.db.GenerateCrudFromSchema");
        assertNotNull("GenerateCrudFromSchema action must be registered", crudAction);
    }

    public void testPkEvolutionMergeFromXmlKeywordColumnsAndPropertyCollisionRefusal() {
        // 1. Property collision (user_name vs userName) must fail closed
        DatabaseMetadataModel.TableMetadata collidingTable = new DatabaseMetadataModel.TableMetadata(
                "edge-mock", null, "bad_cols", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("user_name", "VARCHAR(32)", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("userName", "VARCHAR(32)", false, false, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);
        DatabaseMetadataModel.SchemaCatalog edgeCat = buildMockCatalog("edge-mock", List.of(collidingTable));
        CrudGenerationConfig cfg = CrudGenerationConfig.builder("edge.entity", "edge.mapper").build();
        GenerationPlan collisionPlan = CrudCodeGenerator.planCrudForTable(getProject(), edgeCat, "bad_cols", cfg);
        assertFalse("Column-to-property collision must be refused", collisionPlan.isApplicable());
        assertTrue(collisionPlan.refusalReason.contains("same Java property"));

        // 2. Java keyword column ('default') safely escapes to 'defaultValue' and PK evolution merges from Mapper XML
        DatabaseMetadataModel.TableMetadata v1 = new DatabaseMetadataModel.TableMetadata(
                "edge-mock", null, "setting_item", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, true, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("default", "VARCHAR(64)", false, false, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);
        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        DatabaseMetadataModel.SchemaCatalog cat1 = buildMockCatalog("edge-mock", List.of(v1));
        registry.registerMockCatalog(cat1);
        registry.setActiveDataSourceId("edge-mock");

        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        assertTrue(SafeChangeApplier.previewAndApply(getProject(),
                CrudCodeGenerator.planCrudForTable(getProject(), cat1, "setting_item", cfg)).applied);

        PsiFile entityV1 = getPsiManager().findFile(myFixture.findFileInTempDir("edge/entity/SettingItem.java"));
        assertTrue("Java keyword column 'default' must map to 'defaultValue'",
                entityV1.getText().contains("private String defaultValue;"));
        assertFalse(PsiTreeUtil.hasErrorElements(entityV1));

        // Evolve PK from single (id) to composite (tenant_id, id) and trigger merge from XML file!
        DatabaseMetadataModel.TableMetadata v2 = new DatabaseMetadataModel.TableMetadata(
                "edge-mock", null, "setting_item", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("tenant_id", "BIGINT", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("default", "VARCHAR(64)", false, false, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);
        registry.registerMockCatalog(buildMockCatalog("edge-mock", List.of(v2)));

        com.intellij.psi.xml.XmlFile xmlPsi = (com.intellij.psi.xml.XmlFile)
                getPsiManager().findFile(myFixture.findFileInTempDir("edge/mapper/SettingItemMapper.xml"));
        GenerationPlan xmlMergePlan = CrudCodeGenerator.planMergeForExistingXml(xmlPsi);
        assertTrue("Merge from XML must succeed: " + xmlMergePlan.refusalReason, xmlMergePlan.isApplicable());
        assertTrue(SafeChangeApplier.previewAndApply(getProject(), xmlMergePlan).applied);

        String updatedMapper = getPsiManager().findFile(
                myFixture.findFileInTempDir("edge/mapper/SettingItemMapper.java")).getText();
        assertTrue("PK evolution must update selectByPrimaryKey signature to composite @Param",
                updatedMapper.contains("@Param(\"tenantId\") Long tenantId, @Param(\"id\") Long id"));
        String updatedXml = xmlPsi.getText();
        assertTrue("PK evolution must update WHERE clause to composite key",
                updatedXml.contains("WHERE tenant_id = #{tenantId} AND id = #{id}"));
    }

    public void testUnsignedKeyAndReservedWordFromDdlThroughIntention() {
        myFixture.addClass("package java.math; public class BigInteger {}");
        PsiFile ddl = myFixture.addFileToProject("schema/audit.sql",
                "CREATE TABLE audit_rows (id BIGINT UNSIGNED PRIMARY KEY, `order` VARCHAR(30));");
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        openAt(ddl, "audit_rows", 2);
        myFixture.launchAction(myFixture.findSingleIntention(GenerateCrudFromDdlIntention.TEXT));
        String entity = com.intellij.psi.PsiManager.getInstance(getProject()).findFile(myFixture.findFileInTempDir("demo/entity/AuditRows.java")).getText();
        String api = com.intellij.psi.PsiManager.getInstance(getProject()).findFile(myFixture.findFileInTempDir("demo/mapper/AuditRowsMapper.java")).getText();
        String xml = com.intellij.psi.PsiManager.getInstance(getProject()).findFile(myFixture.findFileInTempDir("demo/mapper/AuditRowsMapper.xml")).getText();
        assertTrue(entity, entity.contains("BigInteger id"));
        assertTrue(api, api.contains("BigInteger id"));
        assertTrue(xml, xml.contains("`order`") && xml.contains("column=\"order\""));
    }
}
