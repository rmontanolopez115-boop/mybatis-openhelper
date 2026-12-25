package org.mybatis.openhelper.db;

import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiJavaFile;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;
import org.mybatis.openhelper.settings.MyBatisSettingsState;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Fixture regression tests for selective-update incremental merging:
 * <ul>
 *   <li>Generator-produced {@code <choose>/<when>/<otherwise>} selective update is recognized
 *       structurally and safely regenerated on schema evolution</li>
 *   <li>Older generated {@code <set>} form is migrated to the current choose template</li>
 *   <li>Hand-customized choose/set SQL, altered fallback branch and unsafe empty-patch branch are preserved</li>
 *   <li>Cancel preview leaves zero mutations, drift after preview aborts, duplicate selective statements are not overwritten</li>
 * </ul>
 */
public class SelectiveUpdateMergeSafetyTest extends LightJavaCodeInsightFixtureTestCase {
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

    private DatabaseMetadataModel.TableMetadata productsTable(String... columns) {
        List<DatabaseMetadataModel.ColumnMetadata> cols = new ArrayList<>();
        cols.add(new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", true, true, false, null, true, null, null));
        for (String name : columns) {
            cols.add(new DatabaseMetadataModel.ColumnMetadata(name, "VARCHAR(64)", false, false, false, null, false, null, null));
        }
        return new DatabaseMetadataModel.TableMetadata(
                "sel-mock", "app", "products", null, cols,
                Collections.emptyList(), Collections.emptyList(), false, null);
    }

    private void openAt(PsiFile file, String token, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + delta);
    }

    private String selectiveBlock(PsiFile xmlFile) {
        String text = xmlFile.getText();
        int idIdx = text.indexOf("id=\"updateByPrimaryKeySelective\"");
        assertTrue("selective update not found: " + text, idIdx >= 0);
        int start = text.lastIndexOf("<update", idIdx);
        int end = text.indexOf("</update>", idIdx);
        assertTrue(start >= 0 && end > idIdx);
        return text.substring(start, end + "</update>".length());
    }

    private void replaceSelectiveBlock(VirtualFile xmlVf, String replacement) {
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            Document doc = FileDocumentManager.getInstance().getDocument(xmlVf);
            assertNotNull(doc);
            String text = doc.getText();
            int idIdx = text.indexOf("id=\"updateByPrimaryKeySelective\"");
            assertTrue("selective update not found", idIdx >= 0);
            int start = text.lastIndexOf("<update", idIdx);
            int end = text.indexOf("</update>", idIdx);
            assertTrue(start >= 0 && end > idIdx);
            doc.replaceString(start, end + "</update>".length(), replacement);
            PsiDocumentManager.getInstance(getProject()).commitDocument(doc);
        });
    }

    private String renderSelective(Map<String, Object> patch) {
        XmlFile xml = (XmlFile) getPsiManager().findFile(myFixture.findFileInTempDir("app/mapper/ProductsMapper.xml"));
        assertNotNull(xml);
        XmlTag selective = null;
        for (XmlTag tag : xml.getRootTag().findSubTags("update")) {
            if ("updateByPrimaryKeySelective".equals(tag.getAttributeValue("id"))) {
                selective = tag;
                break;
            }
        }
        assertNotNull("updateByPrimaryKeySelective missing", selective);
        return org.mybatis.openhelper.testing.ParameterizedSqlTester.evaluateAndRender(selective, patch).renderedSql;
    }

    public void testGeneratedChooseSelectiveUpdateRegeneratesWithCancelDriftGuardAndEmptyPatchSafety() {
        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        DatabaseMetadataModel.SchemaCatalog catalogV1 = buildMockCatalog("sel-mock", List.of(productsTable("name", "price")));
        registry.registerMockCatalog(catalogV1);
        registry.setActiveDataSourceId("sel-mock");

        CrudGenerationConfig cfg = CrudGenerationConfig.builder("app.entity", "app.mapper").build();
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        GenerationPlan initial = CrudCodeGenerator.planCrudForTable(
                getProject(), catalogV1, "products", cfg);
        assertTrue("initial CRUD plan failed: " + initial.refusalReason, initial.isApplicable());
        assertTrue(SafeChangeApplier.previewAndApply(getProject(), initial).applied);

        VirtualFile entityVf = myFixture.findFileInTempDir("app/entity/Products.java");
        VirtualFile xmlVf = myFixture.findFileInTempDir("app/mapper/ProductsMapper.xml");
        assertNotNull(entityVf);
        assertNotNull(xmlVf);
        PsiFile xmlFile = getPsiManager().findFile(xmlVf);
        assertFalse(PsiTreeUtil.hasErrorElements(xmlFile));

        String chooseXml = selectiveBlock(xmlFile);
        assertTrue("Expected generated choose wrapper: " + chooseXml, chooseXml.contains("<choose>"));
        assertTrue(chooseXml, chooseXml.contains("<when test=\"name != null or price != null\">"));
        assertTrue(chooseXml, chooseXml.contains("<if test=\"name != null\">name = #{name},</if>"));
        assertTrue(chooseXml, chooseXml.contains("<if test=\"price != null\">price = #{price},</if>"));
        assertTrue(chooseXml, chooseXml.contains("<otherwise>SET name = name WHERE 1 = 0</otherwise>"));

        // Empty all-null patch must still be valid SQL affecting zero rows; real patch updates only supplied columns.
        Map<String, Object> emptyPatch = new HashMap<>();
        emptyPatch.put("id", 42L);
        emptyPatch.put("name", null);
        emptyPatch.put("price", null);
        assertEquals("UPDATE products SET name = name WHERE 1 = 0", renderSelective(emptyPatch));
        Map<String, Object> pricePatch = new HashMap<>(emptyPatch);
        pricePatch.put("price", 15);
        assertEquals("UPDATE products SET price = 15 WHERE id = 42", renderSelective(pricePatch));

        // Evolve schema: add sku column -> previously generated choose must be structurally recognized and regenerated.
        registry.registerMockCatalog(buildMockCatalog("sel-mock", List.of(productsTable("name", "price", "sku"))));
        PsiFile entityPsi = getPsiManager().findFile(entityVf);
        String xmlBefore = xmlFile.getText();

        // Cancel preview -> zero mutation.
        GenerationPlan mergePlan = CrudCodeGenerator.planMergeForExistingEntity(((PsiJavaFile) entityPsi).getClasses()[0]);
        assertTrue("merge plan refused: " + mergePlan.refusalReason, mergePlan.isApplicable());
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);
        SafeChangeApplier.ApplyResult cancel = SafeChangeApplier.previewAndApply(getProject(), mergePlan);
        assertTrue(cancel.cancelled);
        assertEquals("Cancelled merge must not change Mapper XML", xmlBefore, xmlFile.getText());

        // Conflict/drift guard: mutate XML after preview -> apply must abort without overwriting concurrent edit.
        GenerationPlan stalePlan = CrudCodeGenerator.planMergeForExistingEntity(((PsiJavaFile) entityPsi).getClasses()[0]);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            Document xmlDoc = FileDocumentManager.getInstance().getDocument(xmlVf);
            assertNotNull(xmlDoc);
            xmlDoc.insertString(xmlDoc.getText().lastIndexOf("</mapper>"), "<!-- concurrent edit -->\n");
            PsiDocumentManager.getInstance(getProject()).commitDocument(xmlDoc);
        });
        SafeChangeApplier.ApplyResult drift = SafeChangeApplier.apply(getProject(), stalePlan);
        assertFalse("Apply must abort when target changed since preview", drift.applied);
        assertTrue(drift.error, drift.error.contains("changed since preview"));

        // Fresh approve now regenerates choose with sku and preserves safe fallback.
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        PsiFile latestXml = getPsiManager().findFile(xmlVf);
        GenerationPlan freshPlan = CrudCodeGenerator.planMergeForExistingEntity(
                ((PsiJavaFile) getPsiManager().findFile(entityVf)).getClasses()[0]);
        assertTrue("fresh merge plan refused: " + freshPlan.refusalReason, freshPlan.isApplicable());
        assertTrue("Expected no customized-statement warning for generator choose: " + freshPlan.warnings,
                freshPlan.warnings.stream().noneMatch(w -> w.contains("Preserved customized XML statement 'updateByPrimaryKeySelective'")));
        assertTrue(SafeChangeApplier.previewAndApply(getProject(), freshPlan).applied);

        PsiFile mergedXml = getPsiManager().findFile(xmlVf);
        assertFalse(PsiTreeUtil.hasErrorElements(mergedXml));
        String regenerated = selectiveBlock(mergedXml);
        assertTrue("Regenerated choose must include new sku column: " + regenerated,
                regenerated.contains("sku") && regenerated.contains("#{sku}"));
        assertTrue(regenerated, regenerated.contains("name != null or price != null or sku != null"));
        assertTrue("Empty-update fallback must remain safe: " + regenerated,
                regenerated.contains("WHERE 1 = 0") && regenerated.contains("SET name = name"));
        assertFalse(regenerated, regenerated.contains("updated"));

        Map<String, Object> skuPatch = new HashMap<>();
        skuPatch.put("id", 7L);
        skuPatch.put("sku", "SKU-1");
        assertEquals("UPDATE products SET sku = 'SKU-1' WHERE id = 7", renderSelective(skuPatch));
        Map<String, Object> stillEmpty = new HashMap<>();
        stillEmpty.put("id", 7L);
        stillEmpty.put("name", null);
        stillEmpty.put("price", null);
        stillEmpty.put("sku", null);
        assertEquals("UPDATE products SET name = name WHERE 1 = 0", renderSelective(stillEmpty));
        assertTrue(latestXml.isValid());
    }

    public void testLegacyGeneratedSetFormMigratesAndCustomChooseOrUnsafeFallbackIsPreserved() {
        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        DatabaseMetadataModel.SchemaCatalog catalogV1 = buildMockCatalog("sel-mock", List.of(productsTable("name", "price")));
        registry.registerMockCatalog(catalogV1);
        registry.setActiveDataSourceId("sel-mock");
        CrudGenerationConfig cfg = CrudGenerationConfig.builder("app.entity", "app.mapper").build();
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        assertTrue(SafeChangeApplier.previewAndApply(getProject(),
                CrudCodeGenerator.planCrudForTable(getProject(), catalogV1, "products", cfg)).applied);

        VirtualFile entityVf = myFixture.findFileInTempDir("app/entity/Products.java");
        VirtualFile xmlVf = myFixture.findFileInTempDir("app/mapper/ProductsMapper.xml");
        assertNotNull(entityVf);
        assertNotNull(xmlVf);

        // 1. Replace current choose with old generated dynamic <set> form; schema adds sku -> migrated to choose form.
        replaceSelectiveBlock(xmlVf,
                "  <update id=\"updateByPrimaryKeySelective\">\n"
                        + "    UPDATE products\n"
                        + "    <set>\n"
                        + "      <if test=\"name != null\">name = #{name},</if>\n"
                        + "      <if test=\"price != null\">price = #{price},</if>\n"
                        + "    </set>\n"
                        + "    WHERE id = #{id}\n"
                        + "  </update>");
        assertFalse(PsiTreeUtil.hasErrorElements(getPsiManager().findFile(xmlVf)));
        registry.registerMockCatalog(buildMockCatalog("sel-mock", List.of(productsTable("name", "price", "sku"))));
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        GenerationPlan migratePlan = CrudCodeGenerator.planMergeForExistingEntity(
                ((PsiJavaFile) getPsiManager().findFile(entityVf)).getClasses()[0]);
        assertTrue("migrate plan refused: " + migratePlan.refusalReason, migratePlan.isApplicable());
        assertTrue("Expected no customized warning for provable old set form: " + migratePlan.warnings,
                migratePlan.warnings.stream().noneMatch(w -> w.contains("Preserved customized XML statement 'updateByPrimaryKeySelective'")));
        assertTrue(SafeChangeApplier.previewAndApply(getProject(), migratePlan).applied);
        String migrated = selectiveBlock(getPsiManager().findFile(xmlVf));
        assertTrue("Old <set> form should migrate to choose template: " + migrated,
                migrated.contains("<choose>") && migrated.contains("sku") && migrated.contains("WHERE 1 = 0"));
        assertFalse(migrated, migrated.contains("<set>"));

        // 2. Custom expression inside choose must be preserved on further schema evolution.
        replaceSelectiveBlock(xmlVf,
                "  <update id=\"updateByPrimaryKeySelective\">\n"
                        + "    UPDATE products\n"
                        + "    <choose>\n"
                        + "      <when test=\"name != null or price != null or sku != null\">\n"
                        + "        SET\n"
                        + "        <trim suffixOverrides=\",\">\n"
                        + "          <if test=\"name != null\">name = #{name}, updated_at = NOW(),</if>\n"
                        + "          <if test=\"price != null\">price = #{price},</if>\n"
                        + "          <if test=\"sku != null\">sku = #{sku},</if>\n"
                        + "        </trim>\n"
                        + "        WHERE id = #{id}\n"
                        + "      </when>\n"
                        + "      <otherwise>SET name = name WHERE 1 = 0</otherwise>\n"
                        + "    </choose>\n"
                        + "  </update>");
        registry.registerMockCatalog(buildMockCatalog("sel-mock", List.of(productsTable("name", "price", "sku", "note"))));
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        GenerationPlan customPlan = CrudCodeGenerator.planMergeForExistingEntity(
                ((PsiJavaFile) getPsiManager().findFile(entityVf)).getClasses()[0]);
        assertTrue("custom plan refused: " + customPlan.refusalReason, customPlan.isApplicable());
        assertTrue("Customized choose expression must warn and be preserved: " + customPlan.warnings,
                customPlan.warnings.stream().anyMatch(w -> w.contains("Preserved customized XML statement 'updateByPrimaryKeySelective'")));
        assertTrue(SafeChangeApplier.previewAndApply(getProject(), customPlan).applied);
        String preservedCustom = selectiveBlock(getPsiManager().findFile(xmlVf));
        assertTrue("Custom choose SQL must not be clobbered: " + preservedCustom,
                preservedCustom.contains("updated_at = NOW()") && preservedCustom.contains("price = #{price}"));
        assertFalse("New column must not be injected into a customized statement: " + preservedCustom,
                preservedCustom.contains("note"));

        // 3. Unsafe empty-update fallback (WHERE 1 = 1) must be treated as custom and preserved, never regenerated as if safe.
        replaceSelectiveBlock(xmlVf,
                "  <update id=\"updateByPrimaryKeySelective\">\n"
                        + "    UPDATE products\n"
                        + "    <choose>\n"
                        + "      <when test=\"name != null or price != null or sku != null or note != null\">\n"
                        + "        SET\n"
                        + "        <trim suffixOverrides=\",\">\n"
                        + "          <if test=\"name != null\">name = #{name},</if>\n"
                        + "          <if test=\"price != null\">price = #{price},</if>\n"
                        + "          <if test=\"sku != null\">sku = #{sku},</if>\n"
                        + "          <if test=\"note != null\">note = #{note},</if>\n"
                        + "        </trim>\n"
                        + "        WHERE id = #{id}\n"
                        + "      </when>\n"
                        + "      <otherwise>SET name = name WHERE 1 = 1</otherwise>\n"
                        + "    </choose>\n"
                        + "  </update>");
        registry.registerMockCatalog(buildMockCatalog("sel-mock", List.of(productsTable("name", "price", "sku", "note", "tag"))));
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        GenerationPlan unsafeElsePlan = CrudCodeGenerator.planMergeForExistingEntity(
                ((PsiJavaFile) getPsiManager().findFile(entityVf)).getClasses()[0]);
        assertTrue("unsafe else plan refused: " + unsafeElsePlan.refusalReason, unsafeElsePlan.isApplicable());
        assertTrue("Unsafe fallback mutation must be preserved as customized: " + unsafeElsePlan.warnings,
                unsafeElsePlan.warnings.stream().anyMatch(w -> w.contains("Preserved customized XML statement 'updateByPrimaryKeySelective'")));
        assertTrue(SafeChangeApplier.previewAndApply(getProject(), unsafeElsePlan).applied);
        String preservedUnsafe = selectiveBlock(getPsiManager().findFile(xmlVf));
        assertTrue("Custom fallback must remain untouched: " + preservedUnsafe,
                preservedUnsafe.contains("WHERE 1 = 1"));
        assertFalse(preservedUnsafe, preservedUnsafe.contains("tag = #{tag}"));
    }

    private String generatedChooseBlock(String updateTable, String whereClause, String... columns) {
        StringBuilder whenTest = new StringBuilder();
        StringBuilder ifs = new StringBuilder();
        for (int i = 0; i < columns.length; i++) {
            String col = columns[i];
            String prop = "class".equals(col) ? "classValue" : col;
            if (i > 0) whenTest.append(" or ");
            whenTest.append(prop).append(" != null");
            ifs.append("          <if test=\"").append(prop).append(" != null\">")
                    .append(col).append(" = #{").append(prop).append("},</if>\n");
        }
        String first = columns[0];
        return "  <update id=\"updateByPrimaryKeySelective\">\n"
                + "    UPDATE " + updateTable + "\n"
                + "    <choose>\n"
                + "      <when test=\"" + whenTest + "\">\n"
                + "        SET\n"
                + "        <trim suffixOverrides=\",\">\n"
                + ifs
                + "        </trim>\n"
                + "        " + whereClause + "\n"
                + "      </when>\n"
                + "      <otherwise>SET " + first + " = " + first + " WHERE 1 = 0</otherwise>\n"
                + "    </choose>\n"
                + "  </update>";
    }

    private void assertPreservedSelectiveWarning(GenerationPlan plan) {
        assertTrue("Expected preserved customized selective update warning: " + plan.warnings,
                plan.warnings.stream().anyMatch(w ->
                        w.contains("Preserved customized XML statement 'updateByPrimaryKeySelective'")));
    }

    public void testManualTableWherePropertyUnknownColumnMutationsArePreservedAndKeywordColumnStillRegenerates() {
        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        DatabaseMetadataModel.SchemaCatalog catalogV1 = buildMockCatalog("sel-mock", List.of(productsTable("name", "price")));
        registry.registerMockCatalog(catalogV1);
        registry.setActiveDataSourceId("sel-mock");
        CrudGenerationConfig cfg = CrudGenerationConfig.builder("app.entity", "app.mapper").build();
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        assertTrue(SafeChangeApplier.previewAndApply(getProject(),
                CrudCodeGenerator.planCrudForTable(getProject(), catalogV1, "products", cfg)).applied);

        VirtualFile entityVf = myFixture.findFileInTempDir("app/entity/Products.java");
        VirtualFile xmlVf = myFixture.findFileInTempDir("app/mapper/ProductsMapper.xml");
        assertNotNull(entityVf);
        assertNotNull(xmlVf);

        // 1. Manual UPDATE target table change must be preserved (not overwritten) on schema evolution.
        replaceSelectiveBlock(xmlVf, generatedChooseBlock("archive_products", "WHERE id = #{id}", "name", "price"));
        registry.registerMockCatalog(buildMockCatalog("sel-mock", List.of(productsTable("name", "price", "sku"))));
        GenerationPlan tablePlan = CrudCodeGenerator.planMergeForExistingEntity(
                ((PsiJavaFile) getPsiManager().findFile(entityVf)).getClasses()[0]);
        assertTrue(tablePlan.refusalReason, tablePlan.isApplicable());
        assertPreservedSelectiveWarning(tablePlan);
        assertTrue(SafeChangeApplier.previewAndApply(getProject(), tablePlan).applied);
        String tableBlock = selectiveBlock(getPsiManager().findFile(xmlVf));
        assertTrue("Renamed UPDATE target must be preserved: " + tableBlock,
                tableBlock.contains("UPDATE archive_products"));
        assertFalse("New column must not be injected into customized statement: " + tableBlock,
                tableBlock.contains("sku = #{sku}"));

        // 2. Manual WHERE parameter property change must be preserved.
        replaceSelectiveBlock(xmlVf, generatedChooseBlock("products", "WHERE id = #{userId}", "name", "price", "sku"));
        registry.registerMockCatalog(buildMockCatalog("sel-mock", List.of(productsTable("name", "price", "sku", "note"))));
        GenerationPlan wherePlan = CrudCodeGenerator.planMergeForExistingEntity(
                ((PsiJavaFile) getPsiManager().findFile(entityVf)).getClasses()[0]);
        assertTrue(wherePlan.refusalReason, wherePlan.isApplicable());
        assertPreservedSelectiveWarning(wherePlan);
        assertTrue(SafeChangeApplier.previewAndApply(getProject(), wherePlan).applied);
        String whereBlock = selectiveBlock(getPsiManager().findFile(xmlVf));
        assertTrue("Custom WHERE parameter must be preserved: " + whereBlock,
                whereBlock.contains("WHERE id = #{userId}"));
        assertFalse("New column must not be injected into customized WHERE statement: " + whereBlock,
                whereBlock.contains("note = #{note}"));

        // 3. Unknown assignment column (not in metadata) must be treated as customized, not generator output.
        replaceSelectiveBlock(xmlVf, generatedChooseBlock("products", "WHERE id = #{id}",
                "name", "price", "sku", "note", "ghost"));
        registry.registerMockCatalog(buildMockCatalog("sel-mock", List.of(productsTable("name", "price", "sku", "note", "class"))));
        GenerationPlan unknownAssignPlan = CrudCodeGenerator.planMergeForExistingEntity(
                ((PsiJavaFile) getPsiManager().findFile(entityVf)).getClasses()[0]);
        assertTrue(unknownAssignPlan.refusalReason, unknownAssignPlan.isApplicable());
        assertPreservedSelectiveWarning(unknownAssignPlan);
        assertTrue(SafeChangeApplier.previewAndApply(getProject(), unknownAssignPlan).applied);
        String unknownAssignBlock = selectiveBlock(getPsiManager().findFile(xmlVf));
        assertTrue("Unknown assignment column must be preserved: " + unknownAssignBlock,
                unknownAssignBlock.contains("ghost = #{ghost}"));
        assertFalse("New column must not be injected when unknown column present: " + unknownAssignBlock,
                unknownAssignBlock.contains("class = #{class}"));

        // 4. Unknown WHERE column (not in metadata) must be treated as customized too.
        replaceSelectiveBlock(xmlVf, generatedChooseBlock("products", "WHERE ghost_id = #{ghostId}",
                "name", "price", "sku", "note", "class"));
        registry.registerMockCatalog(buildMockCatalog("sel-mock", List.of(productsTable("name", "price", "sku", "note", "class", "tag"))));
        GenerationPlan unknownWherePlan = CrudCodeGenerator.planMergeForExistingEntity(
                ((PsiJavaFile) getPsiManager().findFile(entityVf)).getClasses()[0]);
        assertTrue(unknownWherePlan.refusalReason, unknownWherePlan.isApplicable());
        assertPreservedSelectiveWarning(unknownWherePlan);
        assertTrue(SafeChangeApplier.previewAndApply(getProject(), unknownWherePlan).applied);
        String unknownWhereBlock = selectiveBlock(getPsiManager().findFile(xmlVf));
        assertTrue("Unknown WHERE column must be preserved: " + unknownWhereBlock,
                unknownWhereBlock.contains("WHERE ghost_id = #{ghostId}"));
        assertFalse("New column must not be injected when unknown WHERE present: " + unknownWhereBlock,
                unknownWhereBlock.contains("tag = #{tag}"));

        // 5. Positive: Java-keyword column property escaping (class -> classValue) still matches generator output
        //    and normal schema evolution regenerates cleanly without customization warning.
        replaceSelectiveBlock(xmlVf, generatedChooseBlock("products", "WHERE id = #{id}",
                "name", "price", "sku", "note", "class", "tag"));
        registry.registerMockCatalog(buildMockCatalog("sel-mock",
                List.of(productsTable("name", "price", "sku", "note", "class", "tag", "extra"))));
        GenerationPlan validPlan = CrudCodeGenerator.planMergeForExistingEntity(
                ((PsiJavaFile) getPsiManager().findFile(entityVf)).getClasses()[0]);
        assertTrue(validPlan.refusalReason, validPlan.isApplicable());
        assertTrue("Generator-equivalent keyword-column choose must NOT be treated as customized: " + validPlan.warnings,
                validPlan.warnings.stream().noneMatch(w ->
                        w.contains("Preserved customized XML statement 'updateByPrimaryKeySelective'")));
        assertTrue(SafeChangeApplier.previewAndApply(getProject(), validPlan).applied);
        String regenerated = selectiveBlock(getPsiManager().findFile(xmlVf)).replaceAll("\\s+", " ");
        assertTrue("Keyword column mapping class -> classValue must stay valid: " + regenerated,
                regenerated.contains("class = #{classValue}")
                        && regenerated.contains("classValue != null")
                        && regenerated.contains("tag = #{tag}"));
        assertTrue("Normal schema evolution must add new column after prior preserved cases: " + regenerated,
                regenerated.contains("extra = #{extra}") && regenerated.contains("extra != null"));
    }

    public void testDuplicateSelectiveUpdateStatementsConflictIsNotOverwritten() {
        DataSourceRegistry registry = DataSourceRegistry.getInstance(getProject());
        DatabaseMetadataModel.SchemaCatalog catalogV1 = buildMockCatalog("sel-mock", List.of(productsTable("name", "price")));
        registry.registerMockCatalog(catalogV1);
        registry.setActiveDataSourceId("sel-mock");
        CrudGenerationConfig cfg = CrudGenerationConfig.builder("app.entity", "app.mapper").build();
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        assertTrue(SafeChangeApplier.previewAndApply(getProject(),
                CrudCodeGenerator.planCrudForTable(getProject(), catalogV1, "products", cfg)).applied);

        VirtualFile entityVf = myFixture.findFileInTempDir("app/entity/Products.java");
        VirtualFile xmlVf = myFixture.findFileInTempDir("app/mapper/ProductsMapper.xml");
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            Document doc = FileDocumentManager.getInstance().getDocument(xmlVf);
            assertNotNull(doc);
            String duplicate = "  <update id=\"updateByPrimaryKeySelective\">\n"
                    + "    UPDATE products SET name = 'manual' WHERE id = #{id}\n"
                    + "  </update>\n";
            doc.insertString(doc.getText().lastIndexOf("</mapper>"), duplicate);
            PsiDocumentManager.getInstance(getProject()).commitDocument(doc);
        });
        registry.registerMockCatalog(buildMockCatalog("sel-mock", List.of(productsTable("name", "price", "sku"))));
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.APPROVE);
        GenerationPlan plan = CrudCodeGenerator.planMergeForExistingEntity(
                ((PsiJavaFile) getPsiManager().findFile(entityVf)).getClasses()[0]);
        assertTrue("duplicate plan refused: " + plan.refusalReason, plan.isApplicable());
        assertTrue("Duplicate selective id must be reported as skipped/ambiguous: " + plan.warnings,
                plan.warnings.stream().anyMatch(w -> w.contains("duplicate XML statement id 'updateByPrimaryKeySelective'")));
        String xmlBefore = getPsiManager().findFile(xmlVf).getText();
        assertTrue(SafeChangeApplier.previewAndApply(getProject(), plan).applied);
        PsiFile after = getPsiManager().findFile(xmlVf);
        assertFalse(PsiTreeUtil.hasErrorElements(after));
        assertTrue("Both duplicate statements must remain untouched: " + after.getText(),
                after.getText().contains("UPDATE products SET name = 'manual' WHERE id = #{id}"));
        assertTrue("Existing generated choose duplicate also remains: " + after.getText(),
                after.getText().contains("<choose>"));
        int count = after.getText().split("id=\"updateByPrimaryKeySelective\"", -1).length - 1;
        assertEquals("Duplicate conflict must not create a third statement", 2, count);
        assertTrue(xmlBefore.contains("UPDATE products SET name = 'manual'"));
    }
}
