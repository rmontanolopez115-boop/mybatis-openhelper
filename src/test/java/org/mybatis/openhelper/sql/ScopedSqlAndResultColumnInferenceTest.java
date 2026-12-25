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
import com.intellij.psi.PsiPolyVariantReference;
import com.intellij.psi.PsiReference;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.stream.Collectors;

/**
 * End-to-end IDEA 2021.1 fixture regression tests for scoped SQL and {@code <resultMap>} column
 * inference across nested subqueries, derived tables, non-recursive CTEs, cross-layer alias
 * projection lineage, outer/inner invisible alias shielding, duplicate columns, dynamic uncertain
 * branches, recursive/complex fail-closed SQL, and unsaved editor edits.
 */
public class ScopedSqlAndResultColumnInferenceTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public final class Integer {}");
        myFixture.addClass("package java.math; public class BigDecimal {}");
        myFixture.addClass("package demo;\n"
                + "public class Address {\n"
                + "  private String city;\n"
                + "}\n");
        myFixture.addClass("package demo;\n"
                + "import java.math.BigDecimal;\n"
                + "public class UserSummary {\n"
                + "  private Long id;\n"
                + "  private String userName;\n"
                + "  private String email;\n"
                + "  private BigDecimal totalAmt;\n"
                + "  private String latestCity;\n"
                + "  private Integer orderCnt;\n"
                + "  private Address address;\n"
                + "}\n");
        myFixture.addClass("package demo; public interface UserMapper {}");
        myFixture.enableInspections(new MyBatisSqlInspection());

        myFixture.addFileToProject("db/schema.sql",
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
                        + ");\n"
                        + "CREATE TABLE category (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  parent_id BIGINT,\n"
                        + "  title VARCHAR(64) NOT NULL\n"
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

    private PsiElement resolveAt(PsiFile file, String snippet, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(snippet);
        assertTrue("Snippet not found: " + snippet, pos >= 0);
        PsiReference ref = file.findReferenceAt(pos + delta);
        return ref == null ? null : ref.resolve();
    }

    private PsiReference referenceAt(PsiFile file, String snippet, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(snippet);
        assertTrue("Snippet not found: " + snippet, pos >= 0);
        return file.findReferenceAt(pos + delta);
    }

    private String sliceResolvedText(PsiElement resolved) {
        assertNotNull(resolved);
        return resolved.getContainingFile().getText().substring(
                resolved.getTextRange().getStartOffset(), resolved.getTextRange().getEndOffset());
    }

    public void testDerivedTablesMultiLayerAliasProjectionAndLineage() {
        PsiFile xml = myFixture.addFileToProject("DerivedMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <resultMap id='derivedMap' type='demo.UserSummary'>\n"
                        + "    <id property='id' column='uid'/>\n"
                        + "    <result property='userName' column='final_name'/>\n"
                        + "    <result property='totalAmt' column='total_amt'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='validDerived' resultMap='derivedMap'>\n"
                        + "    SELECT outer_t.uid, outer_t.final_name, outer_t.total_amt\n"
                        + "    FROM (\n"
                        + "      SELECT inner_t.uid, inner_t.uname AS final_name, inner_t.order_amt AS total_amt\n"
                        + "      FROM (\n"
                        + "        SELECT u.id AS uid, u.user_name AS uname, o.amount AS order_amt\n"
                        + "        FROM users u\n"
                        + "        JOIN user_order o ON o.user_id = u.id\n"
                        + "      ) inner_t\n"
                        + "    ) outer_t\n"
                        + "    WHERE outer_t.uid = #{id}\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <select id='starDerived'>\n"
                        + "    SELECT sub.uid, sub.uname FROM (SELECT u.id AS uid, u.user_name AS uname FROM users u) sub\n"
                        + "  </select>\n"
                        + "  <select id='pgColListDerived'>\n"
                        + "    SELECT sub.mapped_id, sub.mapped_name\n"
                        + "    FROM (SELECT u.id, u.user_name FROM users u) AS sub(mapped_id, mapped_name)\n"
                        + "  </select>\n"
                        + "  <select id='badDerivedCols'>\n"
                        + "    SELECT outer_t.user_name, outer_t.missing_outer\n"
                        + "    FROM (SELECT u.id AS uid, u.user_name AS uname FROM users u WHERE u.bad_inner = 1) outer_t\n"
                        + "  </select>\n"
                        + "  <select id='badPgColList'>\n"
                        + "    SELECT sub.user_name\n"
                        + "    FROM (SELECT u.id, u.user_name FROM users u) AS sub(mapped_id, mapped_name)\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <resultMap id='badDerivedResultMap' type='demo.UserSummary'>\n"
                        + "    <id property='userName' column='final_name'/>\n"
                        + "    <result property='id' column='final_name'/>\n"
                        + "    <result property='email' column='not_projected'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='selectForBadDerivedMap' resultMap='badDerivedResultMap'>\n"
                        + "    SELECT t.uid, t.final_name\n"
                        + "    FROM (SELECT u.id AS uid, u.user_name AS final_name FROM users u) t\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- Completion probes -->\n"
                        + "  <select id='completeOuter'>\n"
                        + "    SELECT outer_t.\n"
                        + "    FROM (\n"
                        + "      SELECT inner_t.uid, inner_t.uname AS final_name\n"
                        + "      FROM (SELECT u.id AS uid, u.user_name AS uname FROM users u) inner_t\n"
                        + "    ) outer_t\n"
                        + "  </select>\n"
                        + "  <select id='completeInner'>\n"
                        + "    SELECT outer_t.uid\n"
                        + "    FROM (\n"
                        + "      SELECT inner_t.\n"
                        + "      FROM (SELECT u.id AS uid, u.user_name AS uname FROM users u) inner_t\n"
                        + "    ) outer_t\n"
                        + "  </select>\n"
                        + "  <select id='completeUnqualOuter'>\n"
                        + "    SELECT  FROM (SELECT u.id AS uid, u.user_name AS final_name FROM users u) outer_t\n"
                        + "  </select>\n"
                        + "  <resultMap id='completeDerivedRm' type='demo.UserSummary'>\n"
                        + "    <result property='userName' column=''/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='selectForCompleteRm' resultMap='completeDerivedRm'>\n"
                        + "    SELECT t.uid, t.final_name FROM (SELECT u.id AS uid, u.user_name AS final_name FROM users u) t\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // 1. Scoped completion across layers
        List<String> outerCols = lookupStrings(xml, "SELECT outer_t.");
        assertTrue("Expected uid: " + outerCols, outerCols.contains("uid"));
        assertTrue("Expected final_name: " + outerCols, outerCols.contains("final_name"));
        assertFalse("Must not leak inner alias uname: " + outerCols, outerCols.contains("uname"));
        assertFalse("Must not leak base column user_name: " + outerCols, outerCols.contains("user_name"));
        assertFalse("Must not leak unprojected email: " + outerCols, outerCols.contains("email"));

        List<String> innerCols = lookupStrings(xml, "SELECT inner_t.");
        assertTrue("Expected uid: " + innerCols, innerCols.contains("uid"));
        assertTrue("Expected uname: " + innerCols, innerCols.contains("uname"));
        assertFalse("Must not leak base user_name: " + innerCols, innerCols.contains("user_name"));

        List<String> unqualOuter = lookupStrings(xml, "SELECT  FROM (SELECT u.id AS uid");
        // Marker places caret after "SELECT  FROM...", use prefix right after "SELECT "
        myFixture.openFileInEditor(xml.getVirtualFile());
        int selPos = xml.getText().indexOf("SELECT  FROM (SELECT u.id AS uid") + "SELECT ".length();
        myFixture.getEditor().getCaretModel().moveToOffset(selPos);
        LookupElement[] unqualItems = myFixture.completeBasic();
        assertNotNull(unqualItems);
        List<String> unqualList = Arrays.stream(unqualItems).map(LookupElement::getLookupString).collect(Collectors.toList());
        assertTrue("Expected uid: " + unqualList, unqualList.contains("uid"));
        assertTrue("Expected final_name: " + unqualList, unqualList.contains("final_name"));
        assertFalse("Must not leak base user_name: " + unqualList, unqualList.contains("user_name"));

        // ResultMap column completion backed by derived table SELECT
        List<String> rmCols = lookupStrings(xml, "<result property='userName' column='");
        assertTrue("Expected final_name: " + rmCols, rmCols.contains("final_name"));
        assertTrue("Expected uid: " + rmCols, rmCols.contains("uid"));
        assertFalse("Must not offer unprojected user_name: " + rmCols, rmCols.contains("user_name"));

        // 2. Cross-layer Go To Declaration + Quick Documentation
        PsiElement resolvedFinalName = resolveAt(xml, "outer_t.final_name", 10);
        assertTrue(resolvedFinalName instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("user_name", sliceResolvedText(resolvedFinalName));
        DocumentationProvider docProvider = DocumentationManager.getProviderFromElement(resolvedFinalName);
        String colDoc = docProvider.generateDoc(resolvedFinalName, null);
        assertNotNull(colDoc);
        assertTrue(colDoc, colDoc.contains("Local DDL Column: users.user_name"));

        PsiElement resolvedPgCol = resolveAt(xml, "sub.mapped_name", 6);
        assertTrue(resolvedPgCol instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("user_name", sliceResolvedText(resolvedPgCol));

        // ResultMap <result column="final_name"/> navigates straight to users.user_name + Quick Doc
        PsiElement rmResolved = resolveAt(xml, "column='final_name'", 10);
        assertTrue(rmResolved instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("user_name", sliceResolvedText(rmResolved));
        String rmDoc = DocumentationManager.getProviderFromElement(rmResolved).generateDoc(rmResolved, null);
        assertNotNull(rmDoc);
        assertTrue(rmDoc, rmDoc.contains("Local DDL Column: users.user_name"));

        // 3. Inspections: valid queries silent, invalid derived/inner/resultMap columns caught
        List<String> warnings = sqlWarnings(xml);
        assertTrue("Expected outer_t.user_name error: " + warnings,
                warnings.contains("Column 'user_name' not found in derived table 'outer_t'"));
        assertTrue("Expected outer_t.missing_outer error: " + warnings,
                warnings.contains("Column 'missing_outer' not found in derived table 'outer_t'"));
        assertTrue("Expected inner u.bad_inner error: " + warnings,
                warnings.contains("Column 'bad_inner' not found in table 'users'"));
        assertTrue("Expected PG column-list error on sub.user_name: " + warnings,
                warnings.contains("Column 'user_name' not found in derived table 'sub'"));
        assertTrue("Expected unknown resultMap column 'not_projected': " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'not_projected'")));
        assertTrue("Expected cross-layer <id> non-PK warning on final_name -> user_name: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("<id> column 'user_name' is not a PRIMARY KEY in table 'users'")));
        assertTrue("Expected cross-layer type mismatch Long vs VARCHAR(64) on final_name: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("incompatible with column 'user_name'")));
        assertFalse("Valid derivedMap columns must not warn: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("'uid'") || w.contains("'total_amt'")));
    }

    public void testNonRecursiveCtesChainedAndExplicitColumnLists() {
        PsiFile xml = myFixture.addFileToProject("CteMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <resultMap id='cteMap' type='demo.UserSummary'>\n"
                        + "    <id property='id' column='uid'/>\n"
                        + "    <result property='userName' column='display_name'/>\n"
                        + "    <result property='totalAmt' column='order_amt'/>\n"
                        + "    <result property='email' column='missing_cte_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='validCteChain' resultMap='cteMap'>\n"
                        + "    WITH base_users AS (\n"
                        + "      SELECT u.id, u.user_name AS uname FROM users u WHERE u.status = 1\n"
                        + "    ),\n"
                        + "    enriched(uid, display_name, order_amt) AS (\n"
                        + "      SELECT b.id, b.uname, o.amount\n"
                        + "      FROM base_users b\n"
                        + "      JOIN user_order o ON o.user_id = b.id\n"
                        + "    )\n"
                        + "    SELECT e.uid, e.display_name, e.order_amt FROM enriched e\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- Positional CTE column list disambiguating two 'id' columns -->\n"
                        + "  <select id='positionalCteDisambiguate'>\n"
                        + "    WITH pair(user_pk, order_pk) AS (\n"
                        + "      SELECT u.id, o.id FROM users u JOIN user_order o ON o.user_id = u.id\n"
                        + "    )\n"
                        + "    SELECT p.user_pk, p.order_pk FROM pair p\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <select id='badCteRefs'>\n"
                        + "    WITH base_users AS (SELECT u.id, u.user_name AS uname FROM users u),\n"
                        + "    enriched(uid, display_name) AS (SELECT b.id, b.ghost_base FROM base_users b)\n"
                        + "    SELECT e.uname FROM enriched e\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- Completion probes -->\n"
                        + "  <select id='cteTableCompletion'>\n"
                        + "    WITH c1 AS (SELECT id FROM ),\n"
                        + "         c2 AS (SELECT id FROM  WHERE id > 0)\n"
                        + "    SELECT * FROM \n"
                        + "  </select>\n"
                        + "  <select id='cteColCompletion'>\n"
                        + "    WITH enriched(uid, display_name) AS (SELECT u.id, u.user_name FROM users u)\n"
                        + "    SELECT e. FROM enriched e\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // 1. CTE visibility in FROM completion (lexical order, no self/forward leak)
        List<String> inC1 = lookupStrings(xml, "WITH c1 AS (SELECT id FROM ");
        assertTrue(inC1.contains("users"));
        assertFalse("c1 must not see itself in non-recursive CTE: " + inC1, inC1.contains("c1"));
        assertFalse("c1 must not see forward CTE c2: " + inC1, inC1.contains("c2"));

        List<String> inC2 = lookupStrings(xml, "c2 AS (SELECT id FROM ");
        assertTrue("c2 must see prior CTE c1: " + inC2, inC2.contains("c1"));
        assertFalse("c2 must not see itself: " + inC2, inC2.contains("c2"));

        List<String> inMain = lookupStrings(xml, "SELECT * FROM ");
        assertTrue("Main query must see c1: " + inMain, inMain.contains("c1"));
        assertTrue("Main query must see c2: " + inMain, inMain.contains("c2"));
        assertTrue("Main query must see DDL table users: " + inMain, inMain.contains("users"));

        // 2. Qualified column completion on CTE with explicit column list
        List<String> cteCols = lookupStrings(xml, "SELECT e.");
        assertTrue("Expected uid: " + cteCols, cteCols.contains("uid"));
        assertTrue("Expected display_name: " + cteCols, cteCols.contains("display_name"));
        assertFalse("Must not offer renamed base column user_name: " + cteCols, cteCols.contains("user_name"));
        assertFalse("Must not offer renamed base column id: " + cteCols, cteCols.contains("id"));

        // 3. Cross-layer Go To Declaration through chained CTE + explicit column list
        PsiElement resolvedDisplay = resolveAt(xml, "e.display_name", 4);
        assertTrue(resolvedDisplay instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("user_name", sliceResolvedText(resolvedDisplay));

        PsiElement resolvedAmt = resolveAt(xml, "e.order_amt", 4);
        assertTrue(resolvedAmt instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("amount", sliceResolvedText(resolvedAmt));

        // Positional disambiguation: p.user_pk -> users.id, p.order_pk -> user_order.id
        PsiElement userPk = resolveAt(xml, "p.user_pk", 4);
        PsiElement orderPk = resolveAt(xml, "p.order_pk", 4);
        assertNotNull(userPk);
        assertNotNull(orderPk);
        assertEquals("id", sliceResolvedText(userPk));
        assertEquals("id", sliceResolvedText(orderPk));
        assertFalse("p.user_pk and p.order_pk must resolve to distinct DDL id declarations",
                userPk.getTextRange().equals(orderPk.getTextRange()));

        // ResultMap column='display_name' traces through 2 CTEs to users.user_name
        PsiElement rmDisplay = resolveAt(xml, "column='display_name'", 10);
        assertTrue(rmDisplay instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("user_name", sliceResolvedText(rmDisplay));

        // 4. Inspections
        List<String> warnings = sqlWarnings(xml);
        assertTrue("Expected unknown CTE column on base_users: " + warnings,
                warnings.contains("Column 'ghost_base' not found in CTE 'base_users'"));
        assertTrue("Expected unknown CTE column on enriched: " + warnings,
                warnings.contains("Column 'uname' not found in CTE 'enriched'"));
        assertTrue("Expected unknown resultMap column 'missing_cte_col': " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'missing_cte_col'")));
        assertEquals("Unexpected extra warnings on valid CTEs: " + warnings, 3, warnings.size());
    }

    public void testCorrelatedSubqueriesShadowingAndScalarSubqueryLineage() {
        PsiFile xml = myFixture.addFileToProject("SubqueryMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <resultMap id='scalarMap' type='demo.UserSummary'>\n"
                        + "    <id property='id' column='id'/>\n"
                        + "    <result property='latestCity' column='latest_city'/>\n"
                        + "    <result property='orderCnt' column='order_cnt'/>\n"
                        + "    <result property='email' column='unknown_scalar'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='withScalarAndExists' resultMap='scalarMap'>\n"
                        + "    SELECT u.id,\n"
                        + "           (SELECT o.ship_city FROM user_order o WHERE o.user_id = u.id LIMIT 1) AS latest_city,\n"
                        + "           (SELECT COUNT(*) FROM user_order o2 WHERE o2.user_id = u.id) AS order_cnt\n"
                        + "    FROM users u\n"
                        + "    WHERE EXISTS (SELECT 1 FROM user_order eo WHERE eo.user_id = u.id AND eo.amount > 10)\n"
                        + "      AND u.id IN (SELECT io.user_id FROM user_order io WHERE io.ship_city = #{city})\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <select id='shadowedCorrelated'>\n"
                        + "    SELECT u.id\n"
                        + "    FROM users u\n"
                        + "    WHERE EXISTS (SELECT 1 FROM user_order u WHERE u.user_id = 1 AND u.user_name = 'x')\n"
                        + "  </select>\n"
                        + "  <select id='badCorrelatedCols'>\n"
                        + "    SELECT u.id FROM users u\n"
                        + "    WHERE EXISTS (SELECT 1 FROM user_order o WHERE o.bad_inner = u.bad_outer)\n"
                        + "  </select>\n"
                        + "  <update id='updateWithExists'>\n"
                        + "    UPDATE users u SET u.status = 0\n"
                        + "    WHERE EXISTS (SELECT 1 FROM user_order o WHERE o.user_id = u.id AND o.amount > 50)\n"
                        + "  </update>\n"
                        + "  <insert id='insertFromSelect'>\n"
                        + "    INSERT INTO user_order (user_id, amount)\n"
                        + "    SELECT u.id, 100 FROM users u WHERE u.status = 1\n"
                        + "  </insert>\n"
                        + "\n"
                        + "  <!-- Completion probes -->\n"
                        + "  <select id='completeCorrelated'>\n"
                        + "    SELECT u.id FROM users u\n"
                        + "    WHERE EXISTS (SELECT 1 FROM user_order o WHERE o.user_id = u.)\n"
                        + "  </select>\n"
                        + "  <select id='completeShadowed'>\n"
                        + "    SELECT u.id FROM users u\n"
                        + "    WHERE EXISTS (SELECT 1 FROM user_order u WHERE u.)\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // 1. Correlated completion & shadowing
        List<String> corrOuter = lookupStrings(xml, "WHERE o.user_id = u.");
        assertTrue("Correlated subquery must see outer u.id: " + corrOuter, corrOuter.contains("id"));
        assertTrue("Correlated subquery must see outer u.user_name: " + corrOuter, corrOuter.contains("user_name"));

        List<String> shadowed = lookupStrings(xml, "FROM user_order u WHERE u.");
        assertTrue("Shadowed alias must offer user_order.ship_city: " + shadowed, shadowed.contains("ship_city"));
        assertTrue("Shadowed alias must offer user_order.user_id: " + shadowed, shadowed.contains("user_id"));
        assertFalse("Shadowed alias must hide outer users.user_name: " + shadowed, shadowed.contains("user_name"));
        assertFalse("Shadowed alias must hide outer users.email: " + shadowed, shadowed.contains("email"));

        // 2. Navigation inside correlated subquery & scalar subquery resultMap lineage
        PsiElement eoUserId = resolveAt(xml, "eo.user_id", 4);
        assertEquals("user_id", sliceResolvedText(eoUserId));
        PsiElement corrUId = resolveAt(xml, "eo.user_id = u.id", 15);
        assertEquals("id", sliceResolvedText(corrUId));

        PsiElement rmScalarCity = resolveAt(xml, "column='latest_city'", 10);
        assertTrue(rmScalarCity instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("ship_city", sliceResolvedText(rmScalarCity));

        // 3. Inspections
        List<String> warnings = sqlWarnings(xml);
        assertTrue("Shadowed u.user_name must warn against user_order: " + warnings,
                warnings.contains("Column 'user_name' not found in table 'user_order'"));
        assertTrue("Correlated inner o.bad_inner must warn: " + warnings,
                warnings.contains("Column 'bad_inner' not found in table 'user_order'"));
        assertTrue("Correlated outer u.bad_outer must warn: " + warnings,
                warnings.contains("Column 'bad_outer' not found in table 'users'"));
        assertTrue("Unknown scalar resultMap column must warn: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'unknown_scalar'")));
        assertEquals("Valid scalar/EXISTS/IN/UPDATE/INSERT-SELECT must produce no extra warnings: " + warnings,
                4, warnings.size());
    }

    public void testOuterAndInnerInvisibleAliasShielding() {
        PsiFile xml = myFixture.addFileToProject("IsolationMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <!-- 1. Outer query cannot see inner derived-table alias 'u' or base table 'users' -->\n"
                        + "  <select id='outerCannotSeeInner'>\n"
                        + "    SELECT u.id FROM (SELECT u.id AS uid FROM users u) sub\n"
                        + "  </select>\n"
                        + "  <select id='outerCompleteInnerAlias'>\n"
                        + "    SELECT u. FROM (SELECT u.id AS uid FROM users u) sub\n"
                        + "  </select>\n"
                        + "  <select id='outerCompleteBaseTable'>\n"
                        + "    SELECT users. FROM (SELECT u.id AS uid FROM users u) sub\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 2. Non-lateral derived table cannot see outer alias 'outer_u' -->\n"
                        + "  <select id='derivedCannotSeeOuter'>\n"
                        + "    SELECT sub.uid\n"
                        + "    FROM users outer_u\n"
                        + "    JOIN (SELECT o.user_id AS uid FROM user_order o WHERE outer_u.id = o.user_id) sub\n"
                        + "      ON sub.uid = outer_u.id\n"
                        + "  </select>\n"
                        + "  <select id='derivedCompleteOuterAlias'>\n"
                        + "    SELECT sub.uid\n"
                        + "    FROM users outer_u\n"
                        + "    JOIN (SELECT o.user_id AS uid FROM user_order o WHERE outer_u.) sub\n"
                        + "      ON sub.uid = outer_u.id\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 3. Outer query cannot see WHERE EXISTS inner alias 'eo' -->\n"
                        + "  <select id='outerCannotSeeExistsAlias'>\n"
                        + "    SELECT u.id FROM users u\n"
                        + "    WHERE EXISTS (SELECT 1 FROM user_order eo WHERE eo.user_id = u.id)\n"
                        + "      AND eo.amount > 0\n"
                        + "  </select>\n"
                        + "  <select id='outerCompleteExistsAlias'>\n"
                        + "    SELECT u.id FROM users u\n"
                        + "    WHERE EXISTS (SELECT 1 FROM user_order eo WHERE eo.user_id = u.id)\n"
                        + "      AND eo.\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 4. Correlated subquery inside derived table stops at derived table boundary -->\n"
                        + "  <select id='correlatedStopsAtDerived'>\n"
                        + "    SELECT top_u.id\n"
                        + "    FROM users top_u\n"
                        + "    JOIN (\n"
                        + "      SELECT o.user_id\n"
                        + "      FROM user_order o\n"
                        + "      WHERE EXISTS (SELECT 1 FROM category c WHERE c.id = top_u.)\n"
                        + "    ) d ON d.user_id = top_u.id\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // 1. Outer cannot complete or resolve inner derived alias 'u' or unreferenced 'users'
        assertEmpty("Inner alias 'u' must not leak into outer completion",
                lookupAt(xml, "SELECT u. FROM (SELECT u.id AS uid", "SELECT u.".length()));
        assertEmpty("Base table 'users' must not leak into outer completion via global fallback",
                lookupAt(xml, "SELECT users. FROM (SELECT u.id AS uid", "SELECT users.".length()));
        assertNull("Inner alias 'u.id' must not resolve in outer scope",
                resolveAt(xml, "SELECT u.id FROM (SELECT u.id AS uid", 9));

        // 2. Non-lateral derived table cannot complete or resolve outer alias 'outer_u'
        assertEmpty("Outer alias 'outer_u' must not leak into non-lateral derived table",
                lookupAt(xml, "WHERE outer_u.) sub", "WHERE outer_u.".length()));
        assertNull("Outer alias 'outer_u.id' must not resolve inside non-lateral derived table",
                resolveAt(xml, "WHERE outer_u.id = o.user_id", 14));

        // 3. Outer cannot complete or resolve WHERE EXISTS inner alias 'eo'
        assertEmpty("EXISTS inner alias 'eo' must not leak into outer completion",
                lookupAt(xml, "AND eo.\n", "AND eo.".length()));
        assertNull("EXISTS inner alias 'eo.amount' must not resolve in outer scope",
                resolveAt(xml, "AND eo.amount > 0", 7));

        // 4. Correlated subquery inside derived table cannot see past derived table to 'top_u'
        assertEmpty("Correlated subquery inside derived table must not see outermost 'top_u'",
                lookupAt(xml, "WHERE c.id = top_u.", "WHERE c.id = top_u.".length()));
    }

    public void testDuplicateColumnsAndAmbiguityShielding() {
        PsiFile xml = myFixture.addFileToProject("DuplicateMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <!-- 1. Derived table exposing duplicate 'id' alongside unique 'user_name' -->\n"
                        + "  <select id='dupDerived'>\n"
                        + "    SELECT sub.id, sub.user_name, sub.ghost_col\n"
                        + "    FROM (\n"
                        + "      SELECT u.id, o.id, u.user_name\n"
                        + "      FROM users u JOIN user_order o ON o.user_id = u.id\n"
                        + "    ) sub\n"
                        + "  </select>\n"
                        + "  <select id='dupDerivedComplete'>\n"
                        + "    SELECT sub.\n"
                        + "    FROM (\n"
                        + "      SELECT u.id, o.id, u.user_name\n"
                        + "      FROM users u JOIN user_order o ON o.user_id = u.id\n"
                        + "    ) sub\n"
                        + "  </select>\n"
                        + "  <select id='dupStarDerived'>\n"
                        + "    SELECT s.id, s.ship_city\n"
                        + "    FROM (SELECT * FROM users u JOIN user_order o ON o.user_id = u.id) s\n"
                        + "  </select>\n"
                        + "  <select id='dupCteExplicit'>\n"
                        + "    WITH d(x, x, uname) AS (SELECT u.id, u.email, u.user_name FROM users u)\n"
                        + "    SELECT d.x, d.uname FROM d\n"
                        + "  </select>\n"
                        + "  <select id='dupQualifierInSameScope'>\n"
                        + "    SELECT dup.id, dup.anything FROM users dup JOIN user_order dup ON dup.id = 1\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 2. ResultMap backed by SELECT with duplicate 'id' -->\n"
                        + "  <resultMap id='dupResultMap' type='demo.UserSummary'>\n"
                        + "    <id property='id' column='id'/>\n"
                        + "    <result property='userName' column='user_name'/>\n"
                        + "    <result property='email' column='missing_dup_rm'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='selectWithDupId' resultMap='dupResultMap'>\n"
                        + "    SELECT u.id, o.id, u.user_name\n"
                        + "    FROM users u JOIN user_order o ON o.user_id = u.id\n"
                        + "  </select>\n"
                        + "  <resultMap id='dupRmComplete' type='demo.UserSummary'>\n"
                        + "    <result property='userName' column=''/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='selectForDupRmComplete' resultMap='dupRmComplete'>\n"
                        + "    SELECT u.id, o.id, u.user_name FROM users u JOIN user_order o ON o.user_id = u.id\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 3. ResultMap shared by two SELECTs tracing alias 'label' to different columns -->\n"
                        + "  <resultMap id='multiSelectConflictMap' type='demo.UserSummary'>\n"
                        + "    <result property='userName' column='label'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='selectLabelA' resultMap='multiSelectConflictMap'>\n"
                        + "    SELECT u.user_name AS label FROM users u\n"
                        + "  </select>\n"
                        + "  <select id='selectLabelB' resultMap='multiSelectConflictMap'>\n"
                        + "    SELECT o.ship_city AS label FROM user_order o\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 4. Unqualified 'id' across two joined base tables produces poly-variant ref -->\n"
                        + "  <select id='ambigUnqualJoin'>\n"
                        + "    SELECT id FROM users u JOIN user_order o ON o.user_id = u.id\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // 1. Derived table completion shields duplicate 'id' while keeping 'user_name'
        List<String> dupCols = lookupStrings(xml, "SELECT sub.\n");
        assertTrue("Expected unambiguous user_name: " + dupCols, dupCols.contains("user_name"));
        assertFalse("Duplicate column 'id' must be shielded from derived completion: " + dupCols,
                dupCols.contains("id"));

        // ResultMap completion shields duplicate 'id' while keeping 'user_name'
        List<String> dupRmCols = lookupStrings(xml, "<result property='userName' column='");
        assertTrue("Expected user_name: " + dupRmCols, dupRmCols.contains("user_name"));
        assertFalse("Duplicate column 'id' must be shielded from resultMap completion: " + dupRmCols,
                dupRmCols.contains("id"));

        // 2. Duplicate column references must not pick an arbitrary single DDL target
        assertNull("Duplicate sub.id must not resolve to a single DDL column",
                resolveAt(xml, "SELECT sub.id, sub.user_name", 11));
        assertEquals("Unique sub.user_name must still resolve to users.user_name",
                "user_name", sliceResolvedText(resolveAt(xml, "SELECT sub.id, sub.user_name", 19)));
        assertNull("Duplicate s.id from SELECT * join must not resolve to a single DDL column",
                resolveAt(xml, "SELECT s.id, s.ship_city", 9));
        assertEquals("Unique s.ship_city must still resolve to user_order.ship_city",
                "ship_city", sliceResolvedText(resolveAt(xml, "SELECT s.id, s.ship_city", 15)));
        assertNull("Duplicate CTE column d.x must not resolve",
                resolveAt(xml, "SELECT d.x, d.uname", 9));
        assertEquals("Unique CTE column d.uname must resolve to users.user_name",
                "user_name", sliceResolvedText(resolveAt(xml, "SELECT d.x, d.uname", 14)));
        assertNull("Duplicate resultMap column='id' must not resolve to a single DDL column",
                resolveAt(xml, "<id property='id' column='id'/>", 26));
        assertNull("Conflicting multi-select resultMap column='label' must not resolve to one DDL column",
                resolveAt(xml, "column='label'", 9));

        // Unqualified 'id' across two base tables exposes poly-variant candidates (resolve() == null)
        PsiReference ambigRef = referenceAt(xml, "SELECT id FROM users u JOIN user_order", 7);
        assertNotNull("Expected poly-variant reference for unqualified id across 2 tables", ambigRef);
        assertNull("Ambiguous unqualified id must return null from resolve()", ambigRef.resolve());
        assertTrue(ambigRef instanceof PsiPolyVariantReference);
        assertEquals(2, ((PsiPolyVariantReference) ambigRef).multiResolve(false).length);

        // 3. Inspections: zero false positives on duplicates/ambiguities, still catch true missing columns
        List<String> warnings = sqlWarnings(xml);
        assertTrue("Expected ghost_col warning on derived table 'sub': " + warnings,
                warnings.contains("Column 'ghost_col' not found in derived table 'sub'"));
        assertTrue("Expected unknown resultMap column 'missing_dup_rm': " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'missing_dup_rm'")));
        assertEquals("Duplicate/ambiguous columns must not trigger false warnings: " + warnings,
                2, warnings.size());
    }

    public void testDynamicUncertainBranchesRecursiveAndComplexSqlFailClosed() {
        PsiFile xml = myFixture.addFileToProject("ComplexFailClosedMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <!-- 1. Dynamic <if> in derived table WHERE stays fully analyzable -->\n"
                        + "  <resultMap id='staticProjDynWhereMap' type='demo.UserSummary'>\n"
                        + "    <id property='id' column='uid'/>\n"
                        + "    <result property='userName' column='uname'/>\n"
                        + "    <result property='email' column='bad_after_dyn_where'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='derivedWithDynWhere' resultMap='staticProjDynWhereMap'>\n"
                        + "    SELECT t.uid, t.uname\n"
                        + "    FROM (\n"
                        + "      SELECT u.id AS uid, u.user_name AS uname\n"
                        + "      FROM users u\n"
                        + "      <where><if test='status != null'>AND u.status = #{status}</if></where>\n"
                        + "    ) t\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 2. Dynamic <if> in SELECT projection list fails closed -->\n"
                        + "  <resultMap id='dynIfProjMap' type='demo.UserSummary'>\n"
                        + "    <id property='id' column='id'/>\n"
                        + "    <result property='email' column='maybe_present'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='dynIfProj' resultMap='dynIfProjMap'>\n"
                        + "    SELECT u.id <if test='withEmail'>, u.email</if> FROM users u\n"
                        + "  </select>\n"
                        + "  <select id='derivedDynIfProj'>\n"
                        + "    SELECT t.id, t.anything_ok\n"
                        + "    FROM (SELECT u.id <if test='ext'>, u.email AS anything_ok</if> FROM users u) t\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 3. Dynamic <choose> in SELECT projection fails closed (must not trust first branch) -->\n"
                        + "  <resultMap id='dynChooseProjMap' type='demo.UserSummary'>\n"
                        + "    <result property='userName' column='label'/>\n"
                        + "    <result property='email' column='otherwise_only_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='dynChooseProj' resultMap='dynChooseProjMap'>\n"
                        + "    SELECT\n"
                        + "    <choose>\n"
                        + "      <when test='mode == 1'>u.id, u.user_name AS label</when>\n"
                        + "      <otherwise>u.id, u.email AS otherwise_only_col</otherwise>\n"
                        + "    </choose>\n"
                        + "    FROM users u\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 4. Dynamic <if> in FROM/JOIN with SELECT * fails closed -->\n"
                        + "  <resultMap id='dynJoinMap' type='demo.UserSummary'>\n"
                        + "    <result property='email' column='conditional_join_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='dynJoinStar' resultMap='dynJoinMap'>\n"
                        + "    SELECT * FROM users u\n"
                        + "    <if test='joinOrder'>LEFT JOIN user_order o ON o.user_id = u.id</if>\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 5. Recursive CTE (WITH RECURSIVE and implicit self-ref) fails closed -->\n"
                        + "  <resultMap id='recursiveMap' type='demo.UserSummary'>\n"
                        + "    <result property='userName' column='any_recursive_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='recursiveCte' resultMap='recursiveMap'>\n"
                        + "    WITH RECURSIVE tree AS (\n"
                        + "      SELECT c.id, c.parent_id, c.title FROM category c WHERE c.parent_id IS NULL\n"
                        + "      UNION ALL\n"
                        + "      SELECT c.id, c.parent_id, c.title FROM category c JOIN tree t ON c.parent_id = t.id\n"
                        + "    )\n"
                        + "    SELECT t.id, t.unverifiable_col FROM tree t\n"
                        + "  </select>\n"
                        + "  <select id='selfRefCteWithoutKeyword'>\n"
                        + "    WITH tree AS (\n"
                        + "      SELECT c.id FROM category c JOIN tree t ON c.parent_id = t.id\n"
                        + "    )\n"
                        + "    SELECT t.anything FROM tree t\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 6. UNION set operation: branches isolated, combined output fails closed -->\n"
                        + "  <resultMap id='unionMap' type='demo.UserSummary'>\n"
                        + "    <result property='userName' column='second_branch_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='unionQuery' resultMap='unionMap'>\n"
                        + "    SELECT u.id, u.user_name FROM users u\n"
                        + "    UNION ALL\n"
                        + "    SELECT o.id, o.ship_city FROM user_order o\n"
                        + "  </select>\n"
                        + "  <select id='unionBranchIsolation'>\n"
                        + "    SELECT u.id FROM users u\n"
                        + "    UNION\n"
                        + "    SELECT u. FROM user_order o\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 7. Complex SQL constructs: LATERAL, NATURAL JOIN, table-valued function -->\n"
                        + "  <select id='lateralAndTvf'>\n"
                        + "    SELECT u.id, lat.x, tvf.val\n"
                        + "    FROM users u\n"
                        + "    JOIN LATERAL (SELECT o.amount AS x FROM user_order o WHERE o.user_id = u.id) lat ON 1 = 1\n"
                        + "    JOIN unnest(u.user_name) tvf ON 1 = 1\n"
                        + "  </select>\n"
                        + "  <resultMap id='naturalJoinMap' type='demo.UserSummary'>\n"
                        + "    <result property='userName' column='any_nat_col'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='naturalJoinStar' resultMap='naturalJoinMap'>\n"
                        + "    SELECT * FROM users NATURAL JOIN user_order\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 8. Derived table provided via <include> fragment -->\n"
                        + "  <sql id='derivedFrag'>FROM (SELECT u.id AS uid, u.user_name AS uname FROM users u) inc_sub</sql>\n"
                        + "  <select id='selectWithIncludedDerived'>\n"
                        + "    SELECT inc_sub.uid, inc_sub.uname <include refid='derivedFrag'/>\n"
                        + "  </select>\n"
                        + "  <select id='completeIncludedDerived'>\n"
                        + "    SELECT inc_sub. <include refid='derivedFrag'/>\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // Dynamic <choose> in SELECT must not falsely resolve 'label' to users.user_name
        assertNull("Dynamic <choose> projection must not falsely bind resultMap column to first branch DDL",
                resolveAt(xml, "<result property='userName' column='label'/>", 36));

        // UNION branch 2 must not leak branch 1 alias 'u'
        assertEmpty("UNION branch 1 alias 'u' must not leak into branch 2 completion",
                lookupStrings(xml, "UNION\n    SELECT u."));

        // Derived table via <include> works for completion and navigation
        List<String> incCols = lookupStrings(xml, "SELECT inc_sub.");
        assertTrue("Expected uid from included derived table: " + incCols, incCols.contains("uid"));
        assertTrue("Expected uname from included derived table: " + incCols, incCols.contains("uname"));
        assertEquals("user_name", sliceResolvedText(resolveAt(xml, "inc_sub.uname", 9)));

        // Inspections: ONLY the single verified bad_after_dyn_where warning should be reported;
        // every dynamic branch, recursive CTE, UNION, LATERAL, TVF, and NATURAL JOIN stays silent!
        List<String> warnings = sqlWarnings(xml);
        assertEquals("Only 'bad_after_dyn_where' should warn; all fail-closed cases must be silent: " + warnings,
                1, warnings.size());
        assertTrue(warnings.get(0).contains("Unknown MyBatis resultMap column 'bad_after_dyn_where'"));
    }

    public void testUnsavedXmlAndDdlEditsInvalidateScopedInference() {
        PsiFile fragXml = myFixture.addFileToProject("FragMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <sql id='cteFrag'>\n"
                        + "    WITH active_u AS (SELECT u.id AS uid, u.user_name AS uname FROM users u)\n"
                        + "  </sql>\n"
                        + "</mapper>\n");

        PsiFile xml = myFixture.addFileToProject("LiveEditMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <resultMap id='liveMap' type='demo.UserSummary'>\n"
                        + "    <id property='id' column='uid'/>\n"
                        + "    <result property='userName' column='uname'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='liveSelect' resultMap='liveMap'>\n"
                        + "    <include refid='cteFrag'/>\n"
                        + "    SELECT a.uid, a.uname FROM active_u a\n"
                        + "  </select>\n"
                        + "  <select id='liveStarDerived'>\n"
                        + "    SELECT sub.user_name FROM (SELECT * FROM users) sub\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // Initially valid (zero warnings)
        assertEmpty("Initial query must have zero warnings", sqlWarnings(xml));

        // 1. Unsaved edit in sibling <sql> fragment renames CTE projection alias 'uname' -> 'full_name'
        Document fragDoc = FileDocumentManager.getInstance().getDocument(fragXml.getVirtualFile());
        assertNotNull(fragDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                fragDoc.setText(fragDoc.getText().replace("AS uname", "AS full_name")));
        PsiDocumentManager.getInstance(getProject()).commitDocument(fragDoc);

        List<String> afterXmlEdit = sqlWarnings(xml);
        assertTrue("Unsaved <sql> fragment alias rename must immediately warn on a.uname: " + afterXmlEdit,
                afterXmlEdit.contains("Column 'uname' not found in CTE 'active_u'"));

        // 2. Unsaved edit in DDL file adds 'tier' column and updates SELECT * derived table immediately
        PsiFile ddlFile = getPsiManager().findFile(myFixture.findFileInTempDir("db/schema.sql"));
        assertNotNull(ddlFile);
        Document ddlDoc = FileDocumentManager.getInstance().getDocument(ddlFile.getVirtualFile());
        assertNotNull(ddlDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                ddlDoc.setText(ddlDoc.getText() + "\nALTER TABLE users ADD COLUMN tier VARCHAR(16);\n"));
        PsiDocumentManager.getInstance(getProject()).commitDocument(ddlDoc);

        Document xmlDoc = FileDocumentManager.getInstance().getDocument(xml.getVirtualFile());
        assertNotNull(xmlDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () ->
                xmlDoc.setText(xmlDoc.getText().replace(
                        "SELECT sub.user_name FROM (SELECT * FROM users) sub",
                        "SELECT sub.tier FROM (SELECT * FROM users) sub")));
        PsiDocumentManager.getInstance(getProject()).commitDocument(xmlDoc);

        PsiElement resolvedTier = resolveAt(xml, "sub.tier", 5);
        assertTrue("Unsaved DDL column must resolve through SELECT * derived table",
                resolvedTier instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("tier", sliceResolvedText(resolvedTier));

        List<String> afterDdlEdit = sqlWarnings(xml);
        assertFalse("Newly added unsaved DDL column 'tier' must not warn: " + afterDdlEdit,
                afterDdlEdit.stream().anyMatch(w -> w.contains("tier")));
    }

    public void testOrderByAliasNestedWithColumnPrefixAndDeepNestingCap() {
        // Build a 20-level deep derived table query (exceeds MAX_SCOPE_DEPTH=16) to verify fail-closed safety
        StringBuilder deepSql = new StringBuilder("SELECT d20.id, d20.anything FROM ");
        for (int i = 20; i >= 1; i--) {
            deepSql.append("(SELECT d").append(i - 1).append(".id FROM ");
        }
        deepSql.append("users d0");
        for (int i = 1; i <= 20; i++) {
            deepSql.append(") d").append(i);
        }

        PsiFile xml = myFixture.addFileToProject("AdvancedScopeMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <!-- 1. SELECT alias visible in ORDER BY (with DDL lineage), not in WHERE -->\n"
                        + "  <select id='orderByAlias'>\n"
                        + "    SELECT u.user_name AS display_name FROM users u ORDER BY display_name\n"
                        + "  </select>\n"
                        + "  <select id='whereCannotUseSelectAlias'>\n"
                        + "    SELECT u.user_name AS display_name FROM users u WHERE display_name = #{n}\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 2. Nested WITH inside derived table stays isolated from outer scope -->\n"
                        + "  <select id='nestedWithInDerived'>\n"
                        + "    SELECT sub.uid FROM (\n"
                        + "      WITH inner_cte AS (SELECT u.id AS uid FROM users u)\n"
                        + "      SELECT ic.uid FROM inner_cte ic\n"
                        + "    ) sub\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 3. <association columnPrefix> backed by CTE SELECT with cross-layer lineage -->\n"
                        + "  <resultMap id='prefixedCteMap' type='demo.UserSummary'>\n"
                        + "    <id property='id' column='uid'/>\n"
                        + "    <association property='address' javaType='demo.Address' columnPrefix='addr_'>\n"
                        + "      <result property='city' column='city'/>\n"
                        + "      <result property='city' column='missing_prefixed'/>\n"
                        + "    </association>\n"
                        + "  </resultMap>\n"
                        + "  <select id='selectPrefixedCte' resultMap='prefixedCteMap'>\n"
                        + "    WITH joined AS (\n"
                        + "      SELECT u.id AS uid, o.ship_city AS addr_city\n"
                        + "      FROM users u JOIN user_order o ON o.user_id = u.id\n"
                        + "    )\n"
                        + "    SELECT j.uid, j.addr_city FROM joined j\n"
                        + "  </select>\n"
                        + "\n"
                        + "  <!-- 4. Deeply nested derived table beyond depth cap fails closed cleanly -->\n"
                        + "  <select id='deeplyNested'>" + deepSql + "</select>\n"
                        + "</mapper>\n");

        PsiFile probeXml = myFixture.addFileToProject("AdvancedCompletionProbeMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <select id='orderByAliasComplete'>\n"
                        + "    SELECT u.user_name AS display_name FROM users u ORDER BY disp\n"
                        + "  </select>\n"
                        + "  <select id='nestedWithCompleteOuterFrom'>\n"
                        + "    SELECT * FROM (\n"
                        + "      WITH inner_cte AS (SELECT u.id AS uid FROM users u)\n"
                        + "      SELECT ic.uid FROM inner_cte ic\n"
                        + "    ) sub JOIN \n"
                        + "  </select>\n"
                        + "</mapper>\n");

        // 1. ORDER BY alias completion & DDL navigation
        List<String> orderCols = lookupStrings(probeXml, "ORDER BY disp");
        assertTrue("Expected display_name in ORDER BY completion: " + orderCols,
                orderCols.contains("display_name") || probeXml.getText().contains("ORDER BY display_name"));
        PsiElement orderResolved = resolveAt(xml, "ORDER BY display_name", 11);
        assertTrue(orderResolved instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("user_name", sliceResolvedText(orderResolved));

        // 2. Nested WITH inside derived table traces sub.uid -> users.id and does not leak inner_cte to outer FROM
        assertEquals("id", sliceResolvedText(resolveAt(xml, "SELECT sub.uid", 11)));
        List<String> outerFromTables = lookupAt(probeXml, ") sub JOIN \n", ") sub JOIN ".length());
        assertFalse("inner_cte must not leak into outer FROM completion: " + outerFromTables,
                outerFromTables.contains("inner_cte"));

        // 3. Prefixed <association> column='city' (addr_city) traces through CTE to user_order.ship_city
        PsiElement prefixedCity = resolveAt(xml, "column='city'", 9);
        assertTrue(prefixedCity instanceof LocalSchemaModel.SchemaNavigationElement);
        assertEquals("ship_city", sliceResolvedText(prefixedCity));

        // 4. Inspections: WHERE display_name warns, missing_prefixed warns, deep nesting stays fail-closed silent
        List<String> warnings = sqlWarnings(xml);
        assertTrue("WHERE must not accept SELECT alias display_name: " + warnings,
                warnings.contains("Column 'display_name' not found in table(s): users"));
        assertTrue("Expected missing_prefixed warning: " + warnings,
                warnings.stream().anyMatch(w -> w.contains("Unknown MyBatis resultMap column 'missing_prefixed'")));
        assertEquals("ORDER BY alias, nested WITH, valid prefixed CTE, and deep-nesting cap must not cause false warnings: "
                + warnings, 2, warnings.size());
    }

    public void testCompoundProjectionCompletionAndConservativeWarnings() {
        PsiFile xml = myFixture.addFileToProject("set.xml", "<mapper namespace='demo.UserMapper'>"
                + "<resultMap id='summary' type='demo.UserSummary'><result property='userName' column='bad_label'/></resultMap>"
                + "<select id='list' resultMap='summary'>SELECT id AS uid, user_name AS label FROM users "
                + "UNION ALL SELECT id AS other_id, user_name AS other_name FROM users</select>"
                + "<select id='wrapped'>SELECT t.uid FROM (SELECT id AS uid, email FROM users "
                + "INTERSECT SELECT id, email FROM users) t</select>"
                + "<resultMap id='invalid' type='demo.UserSummary'><result property='email' column='skip_this'/></resultMap>"
                + "<select id='mismatch' resultMap='invalid'>SELECT id, email FROM users EXCEPT SELECT id FROM users</select>"
                + "</mapper>");
        List<String> messages = sqlWarnings(xml);
        assertTrue(messages.toString(), messages.stream().anyMatch(m -> m.contains("bad_label")));
        assertFalse(messages.toString(), messages.stream().anyMatch(m -> m.contains("skip_this")));
        List<String> labels = lookupStrings(xml, "column='");
        assertContainsElements(labels, "uid", "label");
        assertFalse(labels.contains("other_name"));
        assertContainsElements(lookupStrings(xml, "SELECT t."), "uid", "email");
    }
}
