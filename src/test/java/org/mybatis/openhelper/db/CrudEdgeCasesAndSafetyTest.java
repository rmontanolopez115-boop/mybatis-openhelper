package org.mybatis.openhelper.db;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.Presentation;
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

import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Fixture regression tests via registered intentions, actions, and inspections for offline CRUD
 * edge cases: composite PK drift &amp; custom preservation, inherited entity field safety,
 * custom {@code @Column}/XML property preservation, customized SQL protection, primitive-nullable
 * widening, import collision avoidance, multi-table DDL caret selection, quoted/special identifiers,
 * and negative refusals.
 */
public class CrudEdgeCasesAndSafetyTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public final class Integer {}");
        myFixture.addClass("package java.lang; public final class Boolean {}");
        myFixture.addClass("package java.lang; public @interface Deprecated {}");
        myFixture.addClass("package java.math; public class BigDecimal {}");
        myFixture.addClass("package java.time; public class LocalDateTime {}");
        myFixture.addClass("package java.util; public interface List<E> {}");
        myFixture.addClass("package java.util; public final class Optional<T> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Mapper {}");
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
            DataSourceRegistry.getInstance(getProject()).clearAllCustomAndMockDataSources();
            MyBatisSettingsState.getInstance().paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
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
                "app", Collections.emptyList(), Collections.emptyList(), true);
        return new DatabaseMetadataModel.SchemaCatalog(desc, tables, Collections.emptyList(), Collections.emptyList());
    }

    private void openAt(PsiFile file, String token, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + delta);
    }

    public void testCompositePkParamDriftMissingParamAndCustomMapperPreservationViaRegisteredEntries() {
        DatabaseMetadataModel.TableMetadata v1 = new DatabaseMetadataModel.TableMetadata(
                "comp-mock", "app", "tenant_item", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("tenant_id", "BIGINT", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("item_code", "VARCHAR(32)", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("title", "VARCHAR(64)", false, true, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);

        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        registry.registerMockCatalog(buildMockCatalog("comp-mock", List.of(v1)));
        registry.setActiveDataSourceId("comp-mock");

        PsiFile entityFile = myFixture.addFileToProject("app/entity/TenantItem.java",
                "package app.entity;\n"
                        + "public class TenantItem {\n"
                        + "  private Long tenantId;\n"
                        + "  private String itemCode;\n"
                        + "  private String title;\n"
                        + "}\n");
        // Mapper has missing @Param on composite selectByPrimaryKey (with JavaDoc, @Deprecated, Optional<TenantItem>)
        // and a default deleteByPrimaryKey method that must NEVER be clobbered.
        PsiFile mapperFile = myFixture.addFileToProject("app/mapper/TenantItemMapper.java",
                "package app.mapper;\n"
                        + "import app.entity.TenantItem;\n"
                        + "import java.util.List;\n"
                        + "import java.util.Optional;\n"
                        + "import org.apache.ibatis.annotations.Mapper;\n"
                        + "@Mapper\n"
                        + "public interface TenantItemMapper {\n"
                        + "  /** Custom lookup doc */\n"
                        + "  @Deprecated\n"
                        + "  Optional<TenantItem> selectByPrimaryKey(Long tenantId, String itemCode);\n"
                        + "  List<TenantItem> selectAll();\n"
                        + "  int insert(TenantItem record);\n"
                        + "  int insertSelective(TenantItem record);\n"
                        + "  int updateByPrimaryKey(TenantItem record);\n"
                        + "  int updateByPrimaryKeySelective(TenantItem record);\n"
                        + "  default int deleteByPrimaryKey(Long tenantId, String itemCode) {\n"
                        + "    return 0;\n"
                        + "  }\n"
                        + "}\n");
        PsiFile xmlFile = myFixture.addFileToProject("app/mapper/TenantItemMapper.xml",
                "<mapper namespace=\"app.mapper.TenantItemMapper\">\n"
                        + "  <resultMap id=\"BaseResultMap\" type=\"app.entity.TenantItem\">\n"
                        + "    <id column=\"tenant_id\" property=\"tenantId\"/>\n"
                        + "    <id column=\"item_code\" property=\"itemCode\"/>\n"
                        + "    <result column=\"title\" property=\"title\"/>\n"
                        + "  </resultMap>\n"
                        + "  <sql id=\"Base_Column_List\">tenant_id, item_code, title</sql>\n"
                        + "  <select id=\"selectByPrimaryKey\" resultMap=\"BaseResultMap\">\n"
                        + "    SELECT <include refid=\"Base_Column_List\"/> FROM tenant_item\n"
                        + "    WHERE tenant_id = #{tenantId} AND item_code = #{itemCode}\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // Cancel preview -> zero edits
        String mapperBefore = mapperFile.getText();
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);
        openAt(mapperFile, "TenantItemMapper", 3);
        myFixture.launchAction(myFixture.findSingleIntention(MergeCrudWithSchemaIntention.TEXT));
        assertEquals(mapperBefore, mapperFile.getText());

        // Approve merge -> fixes missing @Param on composite PK while preserving JavaDoc, @Deprecated, Optional<TenantItem>, and default method
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        openAt(mapperFile, "TenantItemMapper", 3);
        myFixture.launchAction(myFixture.findSingleIntention(MergeCrudWithSchemaIntention.TEXT));

        String mapperAfter1 = mapperFile.getText();
        assertTrue("Expected @Param annotations added to composite PK: " + mapperAfter1,
                mapperAfter1.contains("Optional<TenantItem> selectByPrimaryKey(@Param(\"tenantId\") Long tenantId, @Param(\"itemCode\") String itemCode);"));
        assertTrue("Expected JavaDoc preserved: " + mapperAfter1, mapperAfter1.contains("Custom lookup doc"));
        assertTrue("Expected @Deprecated preserved: " + mapperAfter1, mapperAfter1.contains("@Deprecated"));
        assertTrue("Expected default method body preserved: " + mapperAfter1,
                mapperAfter1.contains("default int deleteByPrimaryKey(Long tenantId, String itemCode)") && mapperAfter1.contains("return 0;"));
        assertFalse(PsiTreeUtil.hasErrorElements(mapperFile));

        GenerationPlan plan1 = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(plan1);
        assertTrue("Expected warning for preserved default deleteByPrimaryKey: " + plan1.warnings,
                plan1.warnings.stream().anyMatch(w -> w.contains("default") && w.contains("deleteByPrimaryKey")));

        // Evolve composite PK column name with SAME Java type (tenant_id BIGINT -> org_id BIGINT) and invoke registered Action on XML
        DatabaseMetadataModel.TableMetadata v2 = new DatabaseMetadataModel.TableMetadata(
                "comp-mock", "app", "tenant_item", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("org_id", "BIGINT", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("item_code", "VARCHAR(32)", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("title", "VARCHAR(64)", false, true, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);
        registry.registerMockCatalog(buildMockCatalog("comp-mock", List.of(v2)));

        AnAction crudAction = ActionManager.getInstance().getAction("org.mybatis.openhelper.db.GenerateCrudFromSchema");
        assertNotNull(crudAction);
        openAt(xmlFile, "selectByPrimaryKey", 3);
        Presentation pres = myFixture.testAction(crudAction);
        assertTrue("GenerateCrudFromSchema action must be enabled on mapper XML", pres.isEnabledAndVisible());

        String mapperAfter2 = mapperFile.getText();
        assertTrue("Same-type composite PK rename must update @Param(\"orgId\"): " + mapperAfter2,
                mapperAfter2.contains("Optional<TenantItem> selectByPrimaryKey(@Param(\"orgId\") Long orgId, @Param(\"itemCode\") String itemCode);"));
        String xmlAfter2 = xmlFile.getText();
        assertTrue("XML WHERE must update to org_id = #{orgId}: " + xmlAfter2,
                xmlAfter2.contains("WHERE org_id = #{orgId} AND item_code = #{itemCode}"));
        assertFalse(PsiTreeUtil.hasErrorElements(entityFile));
        assertFalse(PsiTreeUtil.hasErrorElements(mapperFile));
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));
    }

    public void testInheritedFieldSafetyCustomPropertyMappingAndCustomSqlProtection() {
        DatabaseMetadataModel.TableMetadata acctV2 = new DatabaseMetadataModel.TableMetadata(
                "cust-mock", "app", "accounts", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("tenant_id", "BIGINT", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("acct_name", "VARCHAR(64)", false, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("version", "INT", false, true, true, "0", false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("legacy_rank", "VARCHAR(32)", false, false, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("email", "VARCHAR(128)", false, false, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);

        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        registry.registerMockCatalog(buildMockCatalog("cust-mock", List.of(acctV2)));
        registry.setActiveDataSourceId("cust-mock");

        PsiFile baseEntity = myFixture.addFileToProject("app/entity/BaseEntity.java",
                "package app.entity;\n"
                        + "public class BaseEntity {\n"
                        + "  private Integer legacyRank;\n"
                        + "  public Integer getLegacyRank() { return legacyRank; }\n"
                        + "  public void setLegacyRank(Integer legacyRank) { this.legacyRank = legacyRank; }\n"
                        + "}\n");
        String baseBefore = baseEntity.getText();

        PsiFile acctEntity = myFixture.addFileToProject("app/entity/Account.java",
                "package app.entity;\n"
                        + "import javax.persistence.*;\n"
                        + "@Table(name = \"accounts\")\n"
                        + "public class Account extends BaseEntity {\n"
                        + "  @Id @Column(name = \"tenant_id\") private Long orgId;\n"
                        + "  @Id private Long id;\n"
                        + "  @Column(name = \"acct_name\") private String displayName;\n"
                        + "  private Integer version;\n"
                        + "}\n");
        myFixture.addFileToProject("app/mapper/AccountMapper.java",
                "package app.mapper;\n"
                        + "import app.entity.Account;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.Mapper;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "@Mapper\n"
                        + "public interface AccountMapper {\n"
                        + "  Account selectByPrimaryKey(@Param(\"orgId\") Long orgId, @Param(\"id\") Long id);\n"
                        + "  List<Account> selectAll();\n"
                        + "  int insert(Account record);\n"
                        + "  int insertSelective(Account record);\n"
                        + "  int updateByPrimaryKey(Account record);\n"
                        + "  int updateByPrimaryKeySelective(Account record);\n"
                        + "  int deleteByPrimaryKey(@Param(\"orgId\") Long orgId, @Param(\"id\") Long id);\n"
                        + "}\n");
        PsiFile acctXml = myFixture.addFileToProject("app/mapper/AccountMapper.xml",
                "<mapper namespace=\"app.mapper.AccountMapper\">\n"
                        + "  <resultMap id=\"BaseResultMap\" type=\"app.entity.Account\">\n"
                        + "    <id column=\"tenant_id\" property=\"orgId\"/>\n"
                        + "    <id column=\"id\" property=\"id\"/>\n"
                        + "    <result column=\"acct_name\" property=\"displayName\"/>\n"
                        + "    <result column=\"version\" property=\"version\"/>\n"
                        + "  </resultMap>\n"
                        + "  <sql id=\"Base_Column_List\">tenant_id, id, acct_name, version</sql>\n"
                        + "  <select id=\"selectAll\" resultMap=\"CustomSummaryMap\" useCache=\"false\">\n"
                        + "    SELECT DISTINCT <include refid=\"Base_Column_List\"/> FROM accounts\n"
                        + "  </select>\n"
                        + "  <insert id=\"insert\">\n"
                        + "    INSERT IGNORE INTO accounts (tenant_id, id, acct_name) VALUES (#{orgId}, #{id}, #{displayName})\n"
                        + "  </insert>\n"
                        + "  <insert id=\"insertSelective\">\n"
                        + "    INSERT INTO accounts\n"
                        + "    <trim prefix=\"(\" suffix=\")\" suffixOverrides=\",\">\n"
                        + "      <if test=\"orgId != null\">tenant_id,</if>\n"
                        + "      <if test=\"id != null\">id,</if>\n"
                        + "      <if test=\"displayName != null\">acct_name,</if>\n"
                        + "    </trim>\n"
                        + "    <trim prefix=\"VALUES (\" suffix=\")\" suffixOverrides=\",\">\n"
                        + "      <if test=\"orgId != null\">#{orgId},</if>\n"
                        + "      <if test=\"id != null\">#{id},</if>\n"
                        + "      <if test=\"displayName != null\">#{displayName},</if>\n"
                        + "    </trim>\n"
                        + "  </insert>\n"
                        + "  <update id=\"updateByPrimaryKey\">\n"
                        + "    UPDATE accounts SET acct_name = #{displayName}, version = version + 1\n"
                        + "    WHERE tenant_id = #{orgId} AND id = #{id} AND version = #{version}\n"
                        + "  </update>\n"
                        + "  <update id=\"updateByPrimaryKeySelective\">\n"
                        + "    UPDATE accounts\n"
                        + "    <set>\n"
                        + "      <if test=\"displayName != null\">acct_name = #{displayName},</if>\n"
                        + "      version = version + 1\n"
                        + "    </set>\n"
                        + "    WHERE tenant_id = #{orgId} AND id = #{id}\n"
                        + "  </update>\n"
                        + "</mapper>\n");

        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        openAt(acctEntity, "class Account", 6);
        myFixture.launchAction(myFixture.findSingleIntention(MergeCrudWithSchemaIntention.TEXT));

        // Superclass BaseEntity must NEVER be mutated!
        assertEquals("Superclass BaseEntity must remain untouched during merge", baseBefore, baseEntity.getText());
        GenerationPlan plan = SafeChangeApplier.getLastPlan(getProject());
        assertNotNull(plan);
        assertTrue("Expected warning for inherited field legacyRank: " + plan.warnings,
                plan.warnings.stream().anyMatch(w -> w.contains("inherited") && w.contains("legacyRank")));

        // Entity gets new email field cleanly
        assertTrue(acctEntity.getText(), acctEntity.getText().contains("private String email;"));
        assertFalse(PsiTreeUtil.hasErrorElements(acctEntity));

        // XML preserves custom property names (orgId, displayName) in regenerated insertSelective AND protects customized CRUD statements
        String xmlAfter = acctXml.getText();
        assertTrue("insertSelective must preserve custom property #{displayName}: " + xmlAfter,
                xmlAfter.contains("#{displayName}") && !xmlAfter.contains("#{acctName}"));
        assertTrue("insertSelective must preserve custom PK property #{orgId}: " + xmlAfter,
                xmlAfter.contains("#{orgId}") && !xmlAfter.contains("#{tenantId}"));
        assertTrue("insertSelective must include newly added email column: " + xmlAfter,
                xmlAfter.contains("#{email}"));
        assertTrue("Customized selectAll (resultMap/useCache/DISTINCT) must be preserved: " + xmlAfter,
                xmlAfter.contains("resultMap=\"CustomSummaryMap\"") && xmlAfter.contains("SELECT DISTINCT"));
        assertTrue("Customized INSERT IGNORE must be preserved: " + xmlAfter,
                xmlAfter.contains("INSERT IGNORE INTO accounts"));
        assertTrue("Customized updateByPrimaryKey with optimistic locking must be preserved: " + xmlAfter,
                xmlAfter.contains("version = version + 1") && xmlAfter.contains("AND version = #{version}"));
        assertTrue("Customized updateByPrimaryKeySelective with static expression must be preserved: " + xmlAfter,
                xmlAfter.contains("<set>") && xmlAfter.indexOf("version = version + 1", xmlAfter.indexOf("updateByPrimaryKeySelective")) > 0);
        assertFalse(PsiTreeUtil.hasErrorElements(acctXml));
    }

    public void testPrimitiveNullableQuickFixImportCollisionAndMultiTableDdlSafety() {
        myFixture.enableInspections(new MyBatisEntitySchemaInspection());

        // 1. PRIMITIVE_NULLABLE quick fix actually widens primitive int -> Integer
        DatabaseMetadataModel.TableMetadata metricTable = new DatabaseMetadataModel.TableMetadata(
                "drift-mock", "app", "metrics", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, true, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("retry_count", "INT", false, false, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);
        // 2. Import collision table: amount drifted to DECIMAL(10, 2) while entity imports custom.BigDecimal
        DatabaseMetadataModel.TableMetadata invoiceTable = new DatabaseMetadataModel.TableMetadata(
                "drift-mock", "app", "invoices", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, true, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("amount", "DECIMAL(10, 2)", false, true, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);

        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        registry.registerMockCatalog(buildMockCatalog("drift-mock", List.of(metricTable, invoiceTable)));
        registry.setActiveDataSourceId("drift-mock");

        PsiFile metricEntity = myFixture.addFileToProject("app/entity/Metric.java",
                "package app.entity;\n"
                        + "import javax.persistence.*;\n"
                        + "@Table(name = \"metrics\")\n"
                        + "public class Metric {\n"
                        + "  @Id private Long id;\n"
                        + "  private int retryCount;\n"
                        + "  public int getRetryCount() { return retryCount; }\n"
                        + "  public void setRetryCount(int retryCount) { this.retryCount = retryCount; }\n"
                        + "}\n");

        myFixture.openFileInEditor(metricEntity.getVirtualFile());
        List<String> beforeWarnings = myFixture.doHighlighting().stream()
                .map(HighlightInfo::getDescription)
                .filter(d -> d != null && !d.isEmpty())
                .collect(Collectors.toList());
        assertTrue("Expected PRIMITIVE_NULLABLE warning: " + beforeWarnings,
                beforeWarnings.stream().anyMatch(w -> w.contains("Primitive field 'retryCount'")));

        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        openAt(metricEntity, "retryCount;", 2);
        IntentionAction fix = myFixture.findSingleIntention("Merge entity and CRUD with offline schema (preview)");
        myFixture.launchAction(fix);

        String metricAfter = metricEntity.getText();
        assertTrue("Expected primitive int widened to Integer: " + metricAfter,
                metricAfter.contains("private Integer retryCount;"));
        assertTrue("Expected getter widened to Integer: " + metricAfter,
                metricAfter.contains("public Integer getRetryCount()"));
        assertTrue("Expected setter widened to Integer: " + metricAfter,
                metricAfter.contains("public void setRetryCount(Integer retryCount)"));
        assertFalse(PsiTreeUtil.hasErrorElements(metricEntity));

        myFixture.openFileInEditor(metricEntity.getVirtualFile());
        List<String> afterWarnings = myFixture.doHighlighting().stream()
                .map(HighlightInfo::getDescription)
                .filter(d -> d != null && d.contains("Primitive field"))
                .collect(Collectors.toList());
        assertTrue("PRIMITIVE_NULLABLE warning must clear after quick fix: " + afterWarnings, afterWarnings.isEmpty());

        // 2. Import collision avoidance: custom.BigDecimal already imported -> uses FQN java.math.BigDecimal
        myFixture.addClass("package custom; public class BigDecimal {}");
        PsiFile invoiceEntity = myFixture.addFileToProject("app/entity/Invoice.java",
                "package app.entity;\n"
                        + "import custom.BigDecimal;\n"
                        + "import javax.persistence.*;\n"
                        + "@Table(name = \"invoices\")\n"
                        + "public class Invoice {\n"
                        + "  @Id private Long id;\n"
                        + "  private Integer amount;\n"
                        + "  @Transient private BigDecimal customVal;\n"
                        + "}\n");
        openAt(invoiceEntity, "class Invoice", 6);
        myFixture.launchAction(myFixture.findSingleIntention(MergeCrudWithSchemaIntention.TEXT));
        String invoiceAfter = invoiceEntity.getText();
        assertTrue("Must use FQN java.math.BigDecimal to avoid colliding with custom.BigDecimal: " + invoiceAfter,
                invoiceAfter.contains("private java.math.BigDecimal amount;"));
        assertFalse("Must NOT add conflicting import java.math.BigDecimal: " + invoiceAfter,
                invoiceAfter.contains("import java.math.BigDecimal;"));
        assertFalse(PsiTreeUtil.hasErrorElements(invoiceEntity));

        // 3. Multi-table short DDL caret selection, special/quoted identifiers, Oracle VARCHAR2(64 CHAR), and domain filename 'password_reset.sql'
        PsiFile multiDdl = myFixture.addFileToProject("schema/password_reset.sql",
                "CREATE TABLE reset_token (id BIGINT PRIMARY KEY, `2fa_code` VARCHAR2(64 CHAR), `first-name` VARCHAR(32));\n"
                        + "CREATE TABLE second_table (id BIGINT PRIMARY KEY);\n");
        openAt(multiDdl, "2fa_code", 1);
        myFixture.launchAction(myFixture.findSingleIntention(GenerateCrudFromDdlIntention.TEXT));

        VirtualFile resetEntityVf = myFixture.findFileInTempDir("app/entity/ResetToken.java");
        VirtualFile resetXmlVf = myFixture.findFileInTempDir("app/mapper/ResetTokenMapper.xml");
        assertNotNull("Caret in first short table must generate ResetToken (not SecondTable)", resetEntityVf);
        assertNull("SecondTable must not be generated", myFixture.findFileInTempDir("app/entity/SecondTable.java"));
        assertNotNull(resetXmlVf);

        PsiFile resetEntity = getPsiManager().findFile(resetEntityVf);
        PsiFile resetXml = getPsiManager().findFile(resetXmlVf);
        assertFalse(PsiTreeUtil.hasErrorElements(resetEntity));
        assertFalse(PsiTreeUtil.hasErrorElements(resetXml));
        assertTrue(resetEntity.getText(), resetEntity.getText().contains("private String col2faCode;"));
        assertTrue(resetEntity.getText(), resetEntity.getText().contains("private String firstName;"));
        assertTrue(resetXml.getText(), resetXml.getText().contains("`2fa_code`") && resetXml.getText().contains("`first-name`"));
        assertTrue(resetXml.getText(), resetXml.getText().contains("#{col2faCode}") && resetXml.getText().contains("#{firstName}"));

        // Verify Oracle VARCHAR2(64 CHAR) length parsing
        int[] dims = DatabaseMetadataModel.parseTypeDimensions("VARCHAR2(64 CHAR)");
        assertEquals(64, dims[0]);

        // 4. Negative: duplicate columns in TableMetadata refused cleanly
        DatabaseMetadataModel.TableMetadata dupColTable = new DatabaseMetadataModel.TableMetadata(
                "drift-mock", "app", "dup_cols", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("ID", "BIGINT", true, true, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);
        DatabaseMetadataModel.SchemaCatalog dupColCat = buildMockCatalog("drift-mock", List.of(dupColTable));
        GenerationPlan dupColPlan = CrudCodeGenerator.planCrudForTable(
                getProject(), dupColCat, "dup_cols", CrudGenerationConfig.builder("app.entity", "app.mapper").build());
        assertFalse("Duplicate column definitions must refuse CRUD generation", dupColPlan.isApplicable());
        assertTrue(dupColPlan.refusalReason.contains("duplicate column"));

        // 5. Negative: uncommitted document in DDL refuses CRUD generation
        Document ddlDoc = FileDocumentManager.getInstance().getDocument(multiDdl.getVirtualFile());
        assertNotNull(ddlDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                ddlDoc.insertString(0, "-- uncommitted\n"));
        assertTrue(PsiDocumentManager.getInstance(getProject()).isUncommited(ddlDoc));
        GenerationPlan uncommittedPlan = CrudCodeGenerator.planFromDdlAtOffset(multiDdl, 20);
        assertFalse("Uncommitted DDL document must fail closed", uncommittedPlan.isApplicable());
        assertTrue(uncommittedPlan.refusalReason.contains("uncommitted"));
        PsiDocumentManager.getInstance(getProject()).commitAllDocuments();
    }
}
