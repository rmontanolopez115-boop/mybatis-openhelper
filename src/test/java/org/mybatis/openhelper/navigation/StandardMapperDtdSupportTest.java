package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.completion.CompletionType;
import com.intellij.codeInsight.daemon.LineMarkerProviders;
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo;
import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.codeInsight.template.TemplateActionContext;
import com.intellij.codeInsight.template.impl.TemplateManagerImpl;
import com.intellij.codeInsight.template.impl.TemplateState;
import com.intellij.ide.DataManager;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.navigation.GotoRelatedItem;
import com.intellij.openapi.actionSystem.DataContext;
import com.intellij.openapi.actionSystem.IdeActions;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.codeStyle.CodeStyleManager;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import com.intellij.refactoring.rename.RenameHandler;
import com.intellij.refactoring.rename.RenameHandlerRegistry;
import com.intellij.refactoring.rename.inplace.MemberInplaceRenameHandler;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.db.DatabaseMetadataModel;
import org.mybatis.openhelper.db.IncrementalCrudMerger;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.*;
import org.mybatis.openhelper.testing.MyBatisSlowSqlInspection;
import org.mybatis.openhelper.testing.MyBatisSqlLabToolWindowFactory;
import org.mybatis.openhelper.testing.ParameterizedSqlTester;
import org.mybatis.openhelper.testing.TestParameterizedSqlIntention;

import java.util.*;

/**
 * End-to-end IDEA 2021.1 fixture tests verifying official HTTP/HTTPS MyBatis 3 Mapper DTD support
 * across all Mapper XML entry points while strictly rejecting foreign XML, explicit {@code xmlns},
 * prefixed tags, spoofed DTDs, and nested foreign namespaces.
 */
public class StandardMapperDtdSupportTest extends LightJavaCodeInsightFixtureTestCase {
    private static final String HTTP_DTD =
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
                    + "\"http://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n";

    private static final String HTTPS_DTD =
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                    + "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\"\n"
                    + "        \"https://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n";

    private static final String SPOOF_HOST_DTD =
            "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" "
                    + "\"http://evil.example/dtd/mybatis-3-mapper.dtd\">\n";

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.util; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Mapper {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            TestParameterizedSqlIntention.setTestBindingsOverride(getProject(), null);
            getProject().putUserData(MyBatisSqlLabToolWindowFactory.SQL_LAB_PANEL_KEY, null);
        } finally {
            super.tearDown();
        }
    }

    // -------------------------------------------------------------------------
    // 1. Strict DTD & namespace validation matrix (positive & negative)
    // -------------------------------------------------------------------------

    public void testStrictDtdValidationPositiveAndNegativeMatrix() {
        // Positive: official HTTP (double & single quotes, comments), official HTTPS, no DOCTYPE
        String[] validXmls = {
                HTTP_DTD + "<mapper namespace=\"demo.A\"><select id=\"q\">SELECT 1</select></mapper>",
                HTTPS_DTD + "<mapper namespace=\"demo.A\"><select id=\"q\">SELECT 1</select></mapper>",
                "<?xml version='1.0' encoding='UTF-8'?>\n<!-- lead -->\n"
                        + "<!DOCTYPE mapper PUBLIC '-//mybatis.org//DTD Mapper 3.0//EN' 'http://mybatis.org/dtd/mybatis-3-mapper.dtd'>\n"
                        + "<mapper namespace='demo.A'><select id='q'>SELECT 1</select></mapper>",
                "<mapper namespace=\"demo.A\"><select id=\"q\">SELECT 1</select></mapper>"
        };
        for (int i = 0; i < validXmls.length; i++) {
            XmlFile xf = (XmlFile) myFixture.addFileToProject("Valid" + i + ".xml", validXmls[i]);
            XmlTag root = xf.getRootTag();
            assertNotNull(root);
            assertTrue("Expected valid mapper #" + i, MapperStatements.isMapper(root));
            assertTrue("Expected valid statement #" + i, MapperStatements.isStatement(root.getSubTags()[0]));
        }

        // Negative: other XMLs, explicit xmlns, prefixed root, spoofed DTDs
        String[] invalidXmls = {
                // Other XML roots & MyBatis config DTD
                "<beans xmlns=\"http://www.springframework.org/schema/beans\"/>",
                "<!DOCTYPE configuration PUBLIC \"-//mybatis.org//DTD Config 3.0//EN\" \"http://mybatis.org/dtd/mybatis-3-config.dtd\"><configuration/>",
                "<!DOCTYPE html PUBLIC \"-//W3C//DTD XHTML 1.0 Strict//EN\" \"http://www.w3.org/TR/xhtml1/DTD/xhtml1-strict.dtd\"><mapper namespace=\"demo.A\"/>",
                // Explicit xmlns without DOCTYPE (including exact DTD URI & empty xmlns)
                "<mapper xmlns=\"urn:other\" namespace=\"demo.A\"><select id=\"q\"/></mapper>",
                "<mapper xmlns=\"http://mybatis.org/dtd/mybatis-3-mapper.dtd\" namespace=\"demo.A\"><select id=\"q\"/></mapper>",
                "<mapper xmlns=\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\" namespace=\"demo.A\"><select id=\"q\"/></mapper>",
                "<mapper xmlns=\"\" namespace=\"demo.A\"><select id=\"q\"/></mapper>",
                // Explicit xmlns combined with official DOCTYPE
                HTTP_DTD + "<mapper xmlns=\"http://mybatis.org/dtd/mybatis-3-mapper.dtd\" namespace=\"demo.A\"><select id=\"q\"/></mapper>",
                HTTP_DTD + "<mapper xmlns=\"urn:other\" namespace=\"demo.A\"><select id=\"q\"/></mapper>",
                HTTP_DTD + "<mapper xmlns=\"\" namespace=\"demo.A\"><select id=\"q\"/></mapper>",
                // Prefixed root
                "<m:mapper xmlns:m=\"urn:other\" namespace=\"demo.A\"><m:select id=\"q\"/></m:mapper>",
                HTTP_DTD + "<m:mapper xmlns:m=\"urn:other\" namespace=\"demo.A\"><select id=\"q\"/></m:mapper>",
                // Spoofed DTDs (fake host, subdomain spoof, query/fragment, wrong PUBLIC ID, SYSTEM-only, wrong root name, internal subset)
                SPOOF_HOST_DTD + "<mapper namespace=\"demo.A\"><select id=\"q\"/></mapper>",
                "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"https://mybatis.org.evil.com/dtd/mybatis-3-mapper.dtd\"><mapper namespace=\"demo.A\"/>",
                "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"http://mybatis.org/dtd/mybatis-3-mapper.dtd?x=1\"><mapper namespace=\"demo.A\"/>",
                "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"http://mybatis.org/dtd/mybatis-3-config.dtd\"><mapper namespace=\"demo.A\"/>",
                "<!DOCTYPE mapper PUBLIC \"-//spoof.org//DTD Mapper 3.0//EN\" \"http://mybatis.org/dtd/mybatis-3-mapper.dtd\"><mapper namespace=\"demo.A\"/>",
                "<!DOCTYPE mapper SYSTEM \"http://mybatis.org/dtd/mybatis-3-mapper.dtd\"><mapper namespace=\"demo.A\"/>",
                "<!DOCTYPE other PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"http://mybatis.org/dtd/mybatis-3-mapper.dtd\"><mapper namespace=\"demo.A\"/>",
                "<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\" \"http://mybatis.org/dtd/mybatis-3-mapper.dtd\" [<!ENTITY x \"y\">]><mapper namespace=\"demo.A\"/>"
        };
        for (int i = 0; i < invalidXmls.length; i++) {
            XmlFile xf = (XmlFile) myFixture.addFileToProject("Invalid" + i + ".xml", invalidXmls[i]);
            XmlTag root = xf.getRootTag();
            assertFalse("Expected invalid mapper #" + i + ": " + invalidXmls[i], MapperStatements.isMapper(root));
            if (root != null && root.getSubTags().length > 0) {
                assertFalse("Expected invalid child tag #" + i, MapperStatements.isMapperTag(root.getSubTags()[0]));
            }
        }

        // Nested namespace & prefix protection inside an official-DTD mapper
        XmlFile nested = (XmlFile) myFixture.addFileToProject("Nested.xml",
                HTTP_DTD
                        + "<mapper namespace=\"demo.A\" xmlns:x=\"urn:other\">\n"
                        + "    <select id=\"ok\">SELECT 1 <if test=\"a != null\">AND 1=1</if></select>\n"
                        + "    <x:select id=\"prefixed\">SELECT 1</x:select>\n"
                        + "    <select id=\"nsOther\" xmlns=\"urn:other\">SELECT 1</select>\n"
                        + "    <select id=\"nsDtd\" xmlns=\"http://mybatis.org/dtd/mybatis-3-mapper.dtd\">SELECT 1</select>\n"
                        + "    <select id=\"nsEmpty\" xmlns=\"\">SELECT 1</select>\n"
                        + "    <select id=\"nestedForeign\">\n"
                        + "        SELECT 1\n"
                        + "        <if xmlns=\"urn:other\" test=\"a != null\">AND 1=1</if>\n"
                        + "        <if xmlns=\"http://mybatis.org/dtd/mybatis-3-mapper.dtd\" test=\"a != null\">AND 2=2</if>\n"
                        + "        <if xmlns=\"\" test=\"a != null\">AND 3=3</if>\n"
                        + "        <x:if test=\"a != null\">AND 4=4</x:if>\n"
                        + "        <wrapper xmlns=\"urn:other\"><if test=\"a != null\">AND 5=5</if></wrapper>\n"
                        + "    </select>\n"
                        + "</mapper>\n");
        XmlTag root = nested.getRootTag();
        assertNotNull(root);
        assertTrue(MapperStatements.isMapper(root));
        XmlTag[] subs = root.getSubTags();
        assertTrue(MapperStatements.isStatement(subs[0]));
        assertTrue(MapperStatements.isMapperTag(subs[0].getSubTags()[0]));
        assertFalse(MapperStatements.isStatement(subs[1])); // x:select
        assertFalse(MapperStatements.isStatement(subs[2])); // xmlns=urn:other
        assertFalse(MapperStatements.isStatement(subs[3])); // xmlns=dtd uri
        assertFalse(MapperStatements.isStatement(subs[4])); // xmlns=""
        assertTrue(MapperStatements.isStatement(subs[5]));  // outer select is valid
        XmlTag[] inner = subs[5].getSubTags();
        assertFalse(MapperStatements.isMapperTag(inner[0])); // if xmlns=urn:other
        assertFalse(MapperStatements.isMapperTag(inner[1])); // if xmlns=dtd uri
        assertFalse(MapperStatements.isMapperTag(inner[2])); // if xmlns=""
        assertFalse(MapperStatements.isMapperTag(inner[3])); // x:if
        assertFalse(MapperStatements.isMapperTag(inner[4])); // wrapper xmlns=urn:other
        assertFalse(MapperStatements.isMapperTag(inner[4].getSubTags()[0])); // grandchild inherits wrapper xmlns
    }

    // -------------------------------------------------------------------------
    // 2. Registered navigation, real in-place rename, and post-rename jump
    // -------------------------------------------------------------------------

    public void testRegisteredNavigationInplaceRenameAndJumpWithHttpAndHttpsDtd() {
        TemplateManagerImpl.setTemplateTesting(getTestRootDisposable());

        PsiFile javaFile = myFixture.addFileToProject("demo/OrderMapper.java",
                "package demo;\n"
                        + "public interface OrderMapper {\n"
                        + "    String findOrder(long id);\n"
                        + "    String findSecure(long id);\n"
                        + "}\n");
        PsiFile httpXml = myFixture.addFileToProject("OrderMapperHttp.xml",
                HTTP_DTD
                        + "<mapper namespace=\"demo.OrderMapper\" xmlns:x=\"urn:other\">\n"
                        + "    <select id=\"findOrder\">SELECT 1</select>\n"
                        + "    <x:select id=\"findOrder\">SELECT 2</x:select>\n"
                        + "    <select id=\"findOrder\" xmlns=\"urn:other\">SELECT 3</select>\n"
                        + "</mapper>\n");
        PsiFile httpsXml = myFixture.addFileToProject("OrderMapperHttps.xml",
                HTTPS_DTD
                        + "<mapper namespace=\"demo.OrderMapper\">\n"
                        + "    <select id=\"findSecure\">SELECT 1</select>\n"
                        + "</mapper>\n");
        // Negative XML files that share the same namespace & id must be completely ignored
        PsiFile spoofXml = myFixture.addFileToProject("OrderMapperSpoof.xml",
                SPOOF_HOST_DTD
                        + "<mapper namespace=\"demo.OrderMapper\">\n"
                        + "    <select id=\"findOrder\">SELECT 9</select>\n"
                        + "</mapper>\n");
        PsiFile explicitXmlnsXml = myFixture.addFileToProject("OrderMapperXmlns.xml",
                "<mapper xmlns=\"http://mybatis.org/dtd/mybatis-3-mapper.dtd\" namespace=\"demo.OrderMapper\">\n"
                        + "    <select id=\"findOrder\">SELECT 8</select>\n"
                        + "</mapper>\n");

        // Positive gutter navigation (both directions) for HTTP & HTTPS DTD, ignoring spoof/xmlns/prefixed/nested
        assertEquals(List.of(xmlId(httpXml, "findOrder")), lineMarkerTargets(javaFile, "findOrder"));
        assertEquals(List.of(findMethod(javaFile, "findOrder").getNameIdentifier()), lineMarkerTargets(httpXml, "findOrder"));
        assertEquals(List.of(xmlId(httpsXml, "findSecure")), lineMarkerTargets(javaFile, "findSecure"));
        assertEquals(List.of(findMethod(javaFile, "findSecure").getNameIdentifier()), lineMarkerTargets(httpsXml, "findSecure"));

        // Negative: spoofed DTD & explicit xmlns get zero markers and null references
        assertTrue(lineMarkerTargets(spoofXml, "findOrder").isEmpty());
        assertTrue(lineMarkerTargets(explicitXmlnsXml, "findOrder").isEmpty());
        assertNull(spoofXml.findReferenceAt(spoofXml.getText().indexOf("findOrder") + 1));
        assertNull(explicitXmlnsXml.findReferenceAt(explicitXmlnsXml.getText().indexOf("findOrder") + 1));

        // Real in-place Shift+F6 rename from HTTP DTD XML -> immediate Cmd+B jump to Java method
        myFixture.openFileInEditor(javaFile.getVirtualFile());
        myFixture.openFileInEditor(httpXml.getVirtualFile());
        int idPos = httpXml.getText().indexOf("id=\"findOrder\"") + 4 + "findOrder".length();
        invokeInplaceRenameAndCommit(httpXml, idPos, "loadOrderById");

        // Immediate GotoDeclarationAction without moving caret
        assertGotoDeclarationNavigatesToJavaMethod(javaFile, "loadOrderById");
        assertTrue(httpXml.getText().contains("<select id=\"loadOrderById\">SELECT 1</select>"));
        // Foreign/prefixed/spoofed/explicit-xmlns statements MUST remain untouched!
        assertTrue(httpXml.getText().contains("<x:select id=\"findOrder\">SELECT 2</x:select>"));
        assertTrue(httpXml.getText().contains("<select id=\"findOrder\" xmlns=\"urn:other\">SELECT 3</select>"));
        assertTrue(spoofXml.getText().contains("<select id=\"findOrder\">SELECT 9</select>"));
        assertTrue(explicitXmlnsXml.getText().contains("<select id=\"findOrder\">SELECT 8</select>"));
        assertEquals(List.of(xmlId(httpXml, "loadOrderById")), lineMarkerTargets(javaFile, "loadOrderById"));

        // Real in-place Shift+F6 rename from HTTPS DTD XML -> immediate Cmd+B jump to Java method
        myFixture.openFileInEditor(httpsXml.getVirtualFile());
        int securePos = httpsXml.getText().indexOf("id=\"findSecure\"") + 4 + "findSecure".length();
        invokeInplaceRenameAndCommit(httpsXml, securePos, "loadSecureOrder");
        assertGotoDeclarationNavigatesToJavaMethod(javaFile, "loadSecureOrder");
        assertEquals(List.of(xmlId(httpsXml, "loadSecureOrder")), lineMarkerTargets(javaFile, "loadSecureOrder"));
    }

    // -------------------------------------------------------------------------
    // 3. Parameters: completion, annotator validation, OGNL, <include>, @Param, rename
    // -------------------------------------------------------------------------

    public void testParameterCompletionValidationOgnlIncludeAndRefactorWithStandardDtd() {
        myFixture.addClass("package demo;\n"
                + "public class Account {\n"
                + "    private String email;\n"
                + "    private Long id;\n"
                + "    public String getEmail() { return email; }\n"
                + "    public Long getId() { return id; }\n"
                + "}\n");
        PsiFile mapperJava = myFixture.addFileToProject("demo/AccountMapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface AccountMapper {\n"
                        + "    Account find(@Param(\"acc\") Account acc, @Param(\"status\") String status);\n"
                        + "    Account multiUnannotated(String first, String second);\n"
                        + "    Account withForeignNested(String first, String second);\n"
                        + "}\n");

        // Positive: HTTP DTD with placeholder completion, OGNL completion, <include>, and validation
        PsiFile compXml = myFixture.configureByText("AccountComp.xml",
                HTTP_DTD
                        + "<mapper namespace=\"demo.AccountMapper\">\n"
                        + "    <sql id=\"emailFilter\">\n"
                        + "        <if test=\"acc.email != null\">AND email = #{acc.email}</if>\n"
                        + "    </sql>\n"
                        + "    <select id=\"find\" resultType=\"demo.Account\">\n"
                        + "        SELECT id, email FROM t_acc WHERE email = #{acc.<caret>}\n"
                        + "        <include refid=\"emailFilter\"/>\n"
                        + "    </select>\n"
                        + "</mapper>\n");
        myFixture.complete(CompletionType.BASIC);
        List<String> lookup = myFixture.getLookupElementStrings();
        assertNotNull("Expected parameter completions under standard HTTP DTD", lookup);
        assertTrue("Expected 'email' in completions: " + lookup, lookup.contains("email"));
        assertTrue("Expected 'id' in completions: " + lookup, lookup.contains("id"));

        // Positive: OGNL attribute completion under HTTPS DTD
        myFixture.configureByText("AccountOgnl.xml",
                HTTPS_DTD
                        + "<mapper namespace=\"demo.AccountMapper\">\n"
                        + "    <select id=\"find\" resultType=\"demo.Account\">\n"
                        + "        SELECT id FROM t_acc\n"
                        + "        <if test=\"acc.<caret>\">WHERE 1=1</if>\n"
                        + "    </select>\n"
                        + "</mapper>\n");
        myFixture.complete(CompletionType.BASIC);
        List<String> ognlLookup = myFixture.getLookupElementStrings();
        assertNotNull("Expected OGNL completions under standard HTTPS DTD", ognlLookup);
        assertTrue("Expected 'email' in OGNL completions: " + ognlLookup, ognlLookup.contains("email"));

        // Positive: ParameterAnnotator flags unknown root & unknown property on clean official-DTD statement
        myFixture.configureByText("AccountAnnotClean.xml",
                HTTP_DTD
                        + "<mapper namespace=\"demo.AccountMapper\">\n"
                        + "    <select id=\"find\" resultType=\"demo.Account\">\n"
                        + "        SELECT id FROM t_acc WHERE email = #{acc.email} AND x = #{missing} AND y = #{acc.bogus}\n"
                        + "    </select>\n"
                        + "</mapper>\n");
        List<HighlightInfo> weakWarnings = weakWarningsInCurrentFile();
        assertTrue("Expected unknown parameter warning for 'missing': " + descriptions(weakWarnings),
                descriptions(weakWarnings).stream().anyMatch(d -> d.contains("missing")));
        assertTrue("Expected unknown property warning for 'bogus': " + descriptions(weakWarnings),
                descriptions(weakWarnings).stream().anyMatch(d -> d.contains("bogus")));
        assertFalse("Valid property 'email' must not warn: " + descriptions(weakWarnings),
                descriptions(weakWarnings).stream().anyMatch(d -> d.contains("email")));

        // Negative: nested foreign-namespace <if xmlns="urn:other"> marks statement opaque (fail-closed)
        myFixture.configureByText("AccountAnnotForeignNested.xml",
                HTTP_DTD
                        + "<mapper namespace=\"demo.AccountMapper\">\n"
                        + "    <select id=\"find\" resultType=\"demo.Account\">\n"
                        + "        SELECT id FROM t_acc WHERE email = #{acc.email}\n"
                        + "        <if xmlns=\"urn:other\" test=\"missing != null\">AND z = #{foreignUnknown}</if>\n"
                        + "    </select>\n"
                        + "</mapper>\n");
        assertTrue("Must fail closed (no annotations) when statement contains nested foreign-namespace tag",
                weakWarningsInCurrentFile().isEmpty());

        // Negative: spoofed DTD & explicit xmlns get ZERO parameter completions and ZERO weak warnings
        String[] rejectedParamXmls = {
                SPOOF_HOST_DTD + "<mapper namespace=\"demo.AccountMapper\"><select id=\"find\">SELECT #{acc.<caret>} #{missing}</select></mapper>",
                "<mapper xmlns=\"http://mybatis.org/dtd/mybatis-3-mapper.dtd\" namespace=\"demo.AccountMapper\"><select id=\"find\">SELECT #{acc.<caret>} #{missing}</select></mapper>",
                HTTP_DTD + "<mapper namespace=\"demo.AccountMapper\"><select id=\"find\"><if xmlns=\"http://mybatis.org/dtd/mybatis-3-mapper.dtd\" test=\"acc != null\">SELECT #{acc.<caret>} #{missing}</if></select></mapper>"
        };
        for (int i = 0; i < rejectedParamXmls.length; i++) {
            myFixture.configureByText("RejectedParam" + i + ".xml", rejectedParamXmls[i]);
            myFixture.complete(CompletionType.BASIC);
            List<String> badLookup = myFixture.getLookupElementStrings();
            assertTrue("Expected no parameter completion for rejected XML #" + i + ", got " + badLookup,
                    badLookup == null || !badLookup.contains("email"));
            String cleanForHighlight = rejectedParamXmls[i].replace("<caret>", "email");
            myFixture.configureByText("RejectedAnnot" + i + ".xml", cleanForHighlight);
            assertTrue("Expected no parameter annotations for rejected XML #" + i + ": " + descriptions(weakWarningsInCurrentFile()),
                    descriptions(weakWarningsInCurrentFile()).stream().noneMatch(d -> d.contains("missing")));
        }

        // Clean separate mapper for AddParamIntention & ParameterRenameProcessor tests
        PsiFile cleanJava = myFixture.addFileToProject("demo/CleanParamMapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface CleanParamMapper {\n"
                        + "    Account renameMe(@Param(\"acc\") Account acc, @Param(\"status\") String status);\n"
                        + "    Account addParamClean(String first, String second);\n"
                        + "    Account addParamForeignNested(String first, String second);\n"
                        + "}\n");
        PsiFile cleanXml = myFixture.addFileToProject("CleanParamMapper.xml",
                HTTP_DTD
                        + "<mapper namespace=\"demo.CleanParamMapper\">\n"
                        + "    <sql id=\"accWhere\"><if test=\"acc.email != null\">AND email = #{acc.email}</if></sql>\n"
                        + "    <select id=\"renameMe\" resultType=\"demo.Account\">\n"
                        + "        SELECT id FROM t_acc WHERE status = #{status} <include refid=\"accWhere\"/>\n"
                        + "    </select>\n"
                        + "    <select id=\"addParamClean\" resultType=\"demo.Account\">\n"
                        + "        SELECT id FROM t_acc WHERE a = #{param1} AND b = #{param2}\n"
                        + "    </select>\n"
                        + "    <select id=\"addParamForeignNested\" resultType=\"demo.Account\">\n"
                        + "        SELECT id FROM t_acc WHERE a = #{param1}\n"
                        + "        <if xmlns=\"urn:other\" test=\"param2 != null\">AND b = #{param2}</if>\n"
                        + "    </select>\n"
                        + "</mapper>\n");

        // Positive: AddParamIntention works on clean standard-DTD mapper
        myFixture.openFileInEditor(cleanJava.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(cleanJava.getText().indexOf("addParamClean") + 2);
        IntentionAction addParam = findIntention(AddParamIntention.class);
        assertNotNull("Expected AddParamIntention available for clean standard-DTD mapper", addParam);
        myFixture.launchAction(addParam);
        assertTrue(cleanJava.getText().contains("@Param(\"first\") String first"));
        assertTrue(cleanJava.getText().contains("@Param(\"second\") String second"));

        // Negative: AddParamIntention refuses statement with nested foreign-namespace <if>
        myFixture.getEditor().getCaretModel().moveToOffset(cleanJava.getText().indexOf("addParamForeignNested") + 2);
        assertNull("Expected AddParamIntention declined for nested foreign-namespace tag",
                findIntention(AddParamIntention.class));

        // Positive: ParameterRenameProcessor renames @Param("acc") -> "account" across standard-DTD XML & <include>
        myFixture.getEditor().getCaretModel().moveToOffset(cleanJava.getText().indexOf("\"acc\"") + 2);
        myFixture.renameElementAtCaret("account");
        assertTrue(cleanJava.getText().contains("@Param(\"account\")"));
        assertTrue(cleanXml.getText().contains("test=\"account.email != null\""));
        assertTrue(cleanXml.getText().contains("#{account.email}"));
    }

    // -------------------------------------------------------------------------
    // 4. SQL analysis, dynamic SQL preview, slow SQL inspection & SQL Lab rendering
    // -------------------------------------------------------------------------

    public void testSqlAnalysisDynamicPreviewSlowSqlAndSqlLabRenderingWithStandardDtd() {
        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE t_user (\n"
                        + "    id BIGINT PRIMARY KEY,\n"
                        + "    name VARCHAR(64) NOT NULL,\n"
                        + "    status VARCHAR(16)\n"
                        + ");\n");
        myFixture.addClass("package demo;\n"
                + "import java.util.List;\n"
                + "import org.apache.ibatis.annotations.Param;\n"
                + "public interface UserSqlMapper {\n"
                + "    List<String> search(@Param(\"name\") String name, @Param(\"ids\") List<Long> ids);\n"
                + "    int dangerDelete();\n"
                + "}\n");

        myFixture.enableInspections(MyBatisSqlInspection.class, MyBatisSlowSqlInspection.class);

        // Positive: official HTTPS DTD with <include><property>, <where>, <if>, <foreach>, slow SQL, danger SQL, schema check
        PsiFile validXml = myFixture.configureByText("UserSqlMapper.xml",
                HTTPS_DTD
                        + "<mapper namespace=\"demo.UserSqlMapper\">\n"
                        + "    <sql id=\"userCols\">${alias}.id, ${alias}.name</sql>\n"
                        + "    <select id=\"search\">\n"
                        + "        SELECT * FROM t_user u\n"
                        + "        <where>\n"
                        + "            <if test=\"name != null and name != ''\">AND u.name LIKE #{name}</if>\n"
                        + "            <if test=\"ids != null\">AND u.id IN <foreach collection=\"ids\" item=\"id\" open=\"(\" separator=\",\" close=\")\">#{id}</foreach></if>\n"
                        + "            <if xmlns=\"urn:other\" test=\"name != null\">AND u.bogus_foreign_col = 1</if>\n"
                        + "            <if xmlns=\"https://mybatis.org/dtd/mybatis-3-mapper.dtd\" test=\"name != null\">AND u.bogus_dtd_xmlns_col = 2</if>\n"
                        + "        </where>\n"
                        + "    </select>\n"
                        + "    <select id=\"withInclude\">\n"
                        + "        SELECT <include refid=\"userCols\"><property name=\"alias\" value=\"u\"/></include>, u.no_such_col FROM t_user u\n"
                        + "    </select>\n"
                        + "    <delete id=\"dangerDelete\">\n"
                        + "        DELETE FROM t_user\n"
                        + "    </delete>\n"
                        + "</mapper>\n");

        List<HighlightInfo> highlights = myFixture.doHighlighting();
        List<String> descs = descriptions(highlights);
        assertTrue("Expected dangerous DELETE without WHERE warning: " + descs,
                descs.stream().anyMatch(d -> d.toLowerCase(Locale.ROOT).contains("where")));
        assertTrue("Expected unknown column warning for no_such_col: " + descs,
                descs.stream().anyMatch(d -> d.contains("no_such_col")));
        assertTrue("Expected slow SQL SELECT * warning: " + descs,
                descs.stream().anyMatch(d -> d.contains("SELECT *")));
        assertFalse("Must NOT expand/analyze nested foreign-namespace <if>: " + descs,
                descs.stream().anyMatch(d -> d.contains("bogus_foreign_col") || d.contains("bogus_dtd_xmlns_col")));

        // Positive: Dynamic SQL preview intention & Quick Doc on official DTD
        myFixture.getEditor().getCaretModel().moveToOffset(validXml.getText().indexOf("refid=\"userCols\""));
        IntentionAction previewIntention = findIntention(MyBatisSqlPreviewIntention.class);
        assertNotNull("Expected MyBatisSqlPreviewIntention on official DTD mapper", previewIntention);
        myFixture.launchAction(previewIntention);
        String preview = MyBatisSqlPreviewIntention.getLastPreview(getProject());
        assertNotNull(preview);
        assertTrue("Expected expanded <include> property u.id, u.name in preview:\n" + preview,
                preview.contains("u.id") && preview.contains("u.name"));

        // Positive: MyBatisSqlDocumentationProvider works on official DTD statement header
        XmlTag withIncludeTag = ((XmlFile) validXml).getRootTag().findSubTags("select")[1];
        String quickDoc = new MyBatisSqlDocumentationProvider().generateDoc(withIncludeTag, withIncludeTag);
        assertNotNull("Expected Quick Documentation for official DTD statement", quickDoc);
        assertTrue(quickDoc.contains("u.id"));

        // Positive: SqlSchemaCompletion works under official DTD
        myFixture.configureByText("UserSchemaComp.xml",
                HTTP_DTD
                        + "<mapper namespace=\"demo.UserSqlMapper\">\n"
                        + "    <select id=\"comp\">SELECT u.<caret> FROM t_user u</select>\n"
                        + "</mapper>\n");
        myFixture.complete(CompletionType.BASIC);
        List<String> sqlLookup = myFixture.getLookupElementStrings();
        assertNotNull("Expected SQL schema completions under official DTD", sqlLookup);
        assertTrue("Expected 'name' column in SQL completions: " + sqlLookup, sqlLookup.contains("name"));

        // Positive: ParameterizedSqlTester + SQL Lab rendering under official HTTPS DTD (and skips nested foreign-ns <if>)
        XmlTag searchTag = ((XmlFile) validXml).getRootTag().findSubTags("select")[0];
        assertEquals(searchTag, ParameterizedSqlTester.resolveStatementTag(searchTag));
        Map<String, Object> bindings = new LinkedHashMap<>();
        bindings.put("name", "alice");
        bindings.put("ids", List.of(10L, 20L));
        ParameterizedSqlTester.TestPreviewResult eval = ParameterizedSqlTester.evaluateAndRender(searchTag, bindings);
        assertTrue("Expected rendered SQL with name='alice': " + eval.renderedSql,
                eval.renderedSql.contains("'alice'"));
        assertTrue("Expected rendered SQL with foreach (10, 20): " + eval.renderedSql,
                eval.renderedSql.contains("(10,20)") || eval.renderedSql.contains("(10, 20)"));
        assertFalse("Must NOT render nested foreign-namespace <if>: " + eval.renderedSql,
                eval.renderedSql.contains("bogus_foreign_col") || eval.renderedSql.contains("bogus_dtd_xmlns_col"));

        // Positive: Registered TestParameterizedSqlIntention & SqlLabPanel display
        myFixture.openFileInEditor(validXml.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(validXml.getText().indexOf("SELECT *"));
        IntentionAction sqlLabIntention = findIntention(TestParameterizedSqlIntention.class);
        assertNotNull("Expected TestParameterizedSqlIntention on official DTD statement", sqlLabIntention);
        TestParameterizedSqlIntention.setTestBindingsOverride(getProject(), bindings);
        myFixture.launchAction(sqlLabIntention);
        ParameterizedSqlTester.TestPreviewResult labResult = TestParameterizedSqlIntention.getLastResult(getProject());
        assertNotNull(labResult);
        assertTrue(labResult.renderedSql.contains("'alice'"));
        MyBatisSqlLabToolWindowFactory.showParameterizedPreview(getProject(), searchTag, bindings, labResult);
        MyBatisSqlLabToolWindowFactory.SqlLabPanel panel = MyBatisSqlLabToolWindowFactory.getPanel(getProject());
        if (panel != null) {
            assertNotNull(panel.getBoundStatementPointer());
            assertEquals(searchTag, panel.getBoundStatementPointer().getElement());
        }

        // Negative: Caret inside nested foreign-namespace <if> -> preview & parameterized tester return null/unavailable
        int foreignIfOffset = validXml.getText().indexOf("bogus_foreign_col");
        PsiElement foreignLeaf = validXml.findElementAt(foreignIfOffset);
        assertNotNull(foreignLeaf);
        assertNull("resolveStatementTag must refuse nested foreign-namespace <if>",
                ParameterizedSqlTester.resolveStatementTag(foreignLeaf));
        myFixture.getEditor().getCaretModel().moveToOffset(foreignIfOffset);
        assertNull("Preview intention must be unavailable inside nested foreign-namespace <if>",
                findIntention(MyBatisSqlPreviewIntention.class));

        // Negative: Spoofed DTD & explicit xmlns get ZERO SQL/slow-SQL warnings and null resolveStatementTag
        String[] badSqlXmls = {
                SPOOF_HOST_DTD + "<mapper namespace=\"demo.UserSqlMapper\"><select id=\"search\">SELECT * FROM t_user</select><delete id=\"dangerDelete\">DELETE FROM t_user</delete></mapper>",
                "<mapper xmlns=\"http://mybatis.org/dtd/mybatis-3-mapper.dtd\" namespace=\"demo.UserSqlMapper\"><select id=\"search\">SELECT * FROM t_user</select><delete id=\"dangerDelete\">DELETE FROM t_user</delete></mapper>"
        };
        for (int i = 0; i < badSqlXmls.length; i++) {
            PsiFile badFile = myFixture.configureByText("BadSql" + i + ".xml", badSqlXmls[i]);
            List<String> badDescs = descriptions(myFixture.doHighlighting());
            assertTrue("Expected zero SQL/SlowSQL warnings for rejected XML #" + i + ": " + badDescs,
                    badDescs.stream().noneMatch(d -> d.contains("SELECT *") || d.toLowerCase(Locale.ROOT).contains("where")));
            XmlTag badSelect = ((XmlFile) badFile).getRootTag().getSubTags()[0];
            assertNull(ParameterizedSqlTester.resolveStatementTag(badSelect));
            myFixture.getEditor().getCaretModel().moveToOffset(badFile.getText().indexOf("SELECT *"));
            assertNull(findIntention(MyBatisSqlPreviewIntention.class));
        }
    }

    // -------------------------------------------------------------------------
    // 5. ResultMap, XML IDs, Unused inspection, Formatter, Live Templates, Stub & CRUD Merge
    // -------------------------------------------------------------------------

    public void testResultMapXmlIdsUnusedFormatterTemplatesCodegenAndCrudMergeWithStandardDtd() {
        myFixture.addClass("package demo;\n"
                + "public class Item {\n"
                + "    private Long id;\n"
                + "    private String title;\n"
                + "    public Long getId() { return id; }\n"
                + "    public void setId(Long id) { this.id = id; }\n"
                + "    public String getTitle() { return title; }\n"
                + "    public void setTitle(String title) { this.title = title; }\n"
                + "}\n");
        PsiFile mapperJava = myFixture.addFileToProject("demo/ItemMapper.java",
                "package demo;\n"
                        + "public interface ItemMapper {\n"
                        + "    Item findItem(Long id);\n"
                        + "    Item missingStmt(Long id);\n"
                        + "}\n");

        // Positive: GenerateResultMapPropertiesIntention + CreateMapperStatementIntention emit clean tags without xmlns
        PsiFile itemXml = myFixture.configureByText("ItemMapper.xml",
                HTTP_DTD
                        + "<mapper namespace=\"demo.ItemMapper\">\n"
                        + "    <resultMap id=\"ItemMap\" type=\"demo.Item\"/>\n"
                        + "    <select id=\"findItem\" resultMap=\"ItemMap\">SELECT id, title FROM t_item WHERE id = #{id}</select>\n"
                        + "    <select id=\"orphanStmt\">SELECT   'keep  spaces' FROM t_item</select>\n"
                        + "</mapper>\n");

        // Verify XmlIdReferences resolves resultMap="ItemMap"
        int rmRefOffset = itemXml.getText().indexOf("resultMap=\"ItemMap\"") + 12;
        PsiReference rmRef = itemXml.findReferenceAt(rmRefOffset);
        assertNotNull("Expected XmlIdReferences for resultMap under official DTD", rmRef);
        assertNotNull("Expected resultMap reference to resolve under official DTD", rmRef.resolve());

        // Invoke GenerateResultMapPropertiesIntention on self-closing <resultMap>
        myFixture.getEditor().getCaretModel().moveToOffset(itemXml.getText().indexOf("<resultMap") + 3);
        IntentionAction genProps = findIntention(GenerateResultMapPropertiesIntention.class);
        assertNotNull("Expected GenerateResultMapPropertiesIntention under official DTD", genProps);
        myFixture.launchAction(genProps);
        assertTrue(itemXml.getText().contains("property=\"id\""));
        assertTrue(itemXml.getText().contains("property=\"title\""));
        assertFalse("Generated child tags must NOT emit spurious xmlns:\n" + itemXml.getText(),
                itemXml.getText().contains("xmlns"));

        // Invoke CreateMapperStatementIntention from Java method -> clean <select> without xmlns
        myFixture.openFileInEditor(mapperJava.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(mapperJava.getText().indexOf("missingStmt") + 2);
        IntentionAction createStmt = findIntention(CreateMapperStatementIntention.class);
        assertNotNull("Expected CreateMapperStatementIntention targeting official DTD mapper", createStmt);
        myFixture.launchAction(createStmt);
        assertTrue(itemXml.getText().contains("id=\"missingStmt\""));
        assertFalse("Created statement must NOT emit spurious xmlns:\n" + itemXml.getText(),
                itemXml.getText().contains("xmlns"));

        // Positive: UnusedMapperElementInspection flags orphanStmt under official DTD
        myFixture.enableInspections(UnusedMapperElementInspection.class);
        myFixture.openFileInEditor(itemXml.getVirtualFile());
        List<String> unusedDescs = descriptions(myFixture.doHighlighting());
        assertTrue("Expected UnusedMapperElementInspection to flag orphanStmt: " + unusedDescs,
                unusedDescs.stream().anyMatch(d -> d.contains("orphanStmt")));

        // Positive: Formatter preserves consecutive spaces inside SQL string literals under official DTD
        WriteCommandAction.runWriteCommandAction(getProject(), (Runnable) () ->
                CodeStyleManager.getInstance(getProject()).reformat(itemXml));
        assertTrue("Expected formatter to preserve literal spaces under official DTD:\n" + itemXml.getText(),
                itemXml.getText().contains("'keep  spaces'"));

        // Positive: Live Template contexts active under official DTD
        MyBatisTemplateContexts.SqlContext sqlCtx = new MyBatisTemplateContexts.SqlContext();
        MyBatisTemplateContexts.ResultMapContext rmCtx = new MyBatisTemplateContexts.ResultMapContext();
        int inSelect = itemXml.getText().indexOf("SELECT id");
        int inResultMap = itemXml.getText().indexOf("<id ") - 1;
        assertTrue(sqlCtx.isInContext(TemplateActionContext.expanding(itemXml, inSelect)));
        assertTrue(rmCtx.isInContext(TemplateActionContext.expanding(itemXml, inResultMap)));

        // Positive & Negative: IncrementalCrudMerger accepts official DTD and rejects spoofed DTD / explicit xmlns
        DatabaseMetadataModel.TableMetadata tbl = new DatabaseMetadataModel.TableMetadata(
                "default", null, "t_item", null,
                List.of(
                        new DatabaseMetadataModel.ColumnMetadata("id", "BIGINT", false, true, true, null, false, null, null),
                        new DatabaseMetadataModel.ColumnMetadata("title", "VARCHAR(64)", true, false, false, null, false, null, null)
                ),
                Collections.emptyList(), Collections.emptyList(), false, null);
        IncrementalCrudMerger.MergeStep okMerge = IncrementalCrudMerger.mergeMapperXml(
                (XmlFile) itemXml, "demo.ItemMapper", "demo.Item", tbl,
                MyBatisSettingsState.PaginationDialect.MYSQL, false);
        assertNull("Expected IncrementalCrudMerger to accept official DTD: " + okMerge.refusalReason, okMerge.refusalReason);

        XmlFile spoofCrudXml = (XmlFile) myFixture.configureByText("SpoofCrud.xml",
                SPOOF_HOST_DTD + "<mapper namespace=\"demo.ItemMapper\"><select id=\"orphanStmt\">SELECT 1</select></mapper>");
        IncrementalCrudMerger.MergeStep spoofMerge = IncrementalCrudMerger.mergeMapperXml(
                spoofCrudXml, "demo.ItemMapper", "demo.Item", tbl,
                MyBatisSettingsState.PaginationDialect.MYSQL, false);
        assertNotNull("Expected IncrementalCrudMerger to refuse spoofed DTD", spoofMerge.refusalReason);
        assertTrue("Expected zero unused warnings on spoofed DTD",
                descriptions(myFixture.doHighlighting()).stream().noneMatch(d -> d.contains("orphanStmt")));
        assertFalse(sqlCtx.isInContext(TemplateActionContext.expanding(spoofCrudXml, spoofCrudXml.getText().indexOf("SELECT 1"))));

        XmlFile xmlnsCrudXml = (XmlFile) myFixture.configureByText("XmlnsCrud.xml",
                "<mapper xmlns=\"http://mybatis.org/dtd/mybatis-3-mapper.dtd\" namespace=\"demo.ItemMapper\">"
                        + "<select id=\"orphanStmt\">SELECT 1</select></mapper>");
        IncrementalCrudMerger.MergeStep xmlnsMerge = IncrementalCrudMerger.mergeMapperXml(
                xmlnsCrudXml, "demo.ItemMapper", "demo.Item", tbl,
                MyBatisSettingsState.PaginationDialect.MYSQL, false);
        assertNotNull("Expected IncrementalCrudMerger to refuse explicit xmlns spoofing DTD URI", xmlnsMerge.refusalReason);
        assertTrue("Expected zero unused warnings on explicit xmlns mapper",
                descriptions(myFixture.doHighlighting()).stream().noneMatch(d -> d.contains("orphanStmt")));
        assertFalse(sqlCtx.isInContext(TemplateActionContext.expanding(xmlnsCrudXml, xmlnsCrudXml.getText().indexOf("SELECT 1"))));
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private XmlAttributeValue xmlId(PsiFile xmlFile, String token) {
        int offset = xmlFile.getText().indexOf("id=\"" + token + "\"");
        assertTrue("XML id token not found: " + token, offset >= 0);
        PsiElement leaf = xmlFile.findElementAt(offset + 4);
        assertNotNull(leaf);
        assertTrue(leaf.getParent() instanceof XmlAttributeValue);
        return (XmlAttributeValue) leaf.getParent();
    }

    private PsiMethod findMethod(PsiFile javaFile, String name) {
        PsiClass cls = ((PsiJavaFile) javaFile).getClasses()[0];
        PsiMethod[] methods = cls.findMethodsByName(name, false);
        assertEquals(1, methods.length);
        return methods[0];
    }

    private List<PsiElement> lineMarkerTargets(PsiFile file, String token) {
        int offset = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, offset >= 0);
        PsiElement leaf = file.findElementAt(offset);
        assertNotNull(leaf);
        List<RelatedItemLineMarkerInfo<?>> markers = new ArrayList<>();
        MapperLineMarkerProvider provider = LineMarkerProviders.getInstance().allForLanguage(file.getLanguage())
                .stream().filter(MapperLineMarkerProvider.class::isInstance)
                .map(MapperLineMarkerProvider.class::cast).findFirst().orElseThrow();
        provider.collectNavigationMarkers(leaf, markers);
        List<PsiElement> targets = new ArrayList<>();
        for (RelatedItemLineMarkerInfo<?> marker : markers) {
            for (GotoRelatedItem item : marker.createGotoRelatedItems()) {
                if (item.getElement() != null) targets.add(item.getElement());
            }
        }
        return targets;
    }

    private void invokeInplaceRenameAndCommit(PsiFile xmlFile, int caretOffset, String newName) {
        myFixture.openFileInEditor(xmlFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(caretOffset);
        DataContext dc = DataManager.getInstance().getDataContext(myFixture.getEditor().getContentComponent());
        RenameHandler handler = RenameHandlerRegistry.getInstance().getRenameHandler(dc);
        assertTrue("Expected MemberInplaceRenameHandler for XML statement id, got: " + handler,
                handler instanceof MemberInplaceRenameHandler);

        myFixture.performEditorAction(IdeActions.ACTION_RENAME);
        TemplateState state = TemplateManagerImpl.getTemplateState(myFixture.getEditor());
        assertNotNull("Expected active in-place rename template for -> " + newName, state);
        myFixture.type(newName);
        myFixture.type('\n');
        assertNull("Expected in-place rename template to finish on Enter",
                TemplateManagerImpl.getTemplateState(myFixture.getEditor()));
    }

    private void assertGotoDeclarationNavigatesToJavaMethod(PsiFile expectedJavaFile, String expectedMethodName) {
        myFixture.performEditorAction(IdeActions.ACTION_GOTO_DECLARATION);
        FileEditorManager fem = FileEditorManager.getInstance(getProject());
        VirtualFile[] selected = fem.getSelectedFiles();
        assertTrue(selected.length > 0);
        assertEquals(expectedJavaFile.getVirtualFile(), selected[0]);
        Editor activeEditor = fem.getSelectedTextEditor();
        assertNotNull(activeEditor);
        // Navigation must have selected the correct file immediately. Some IDEs
        // enqueue the Java refactoring after closing the XML live template.
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (((PsiJavaFile) expectedJavaFile).getClasses()[0].findMethodsByName(expectedMethodName, false).length == 0
                && System.nanoTime() < deadline) {
            com.intellij.testFramework.PlatformTestUtil.waitForAlarm(10);
        }
        PsiMethod targetMethod = findMethod(expectedJavaFile, expectedMethodName);
        PsiIdentifier nameId = targetMethod.getNameIdentifier();
        assertNotNull(nameId);
        int caretOffset = activeEditor.getCaretModel().getOffset();
        assertTrue("Expected Java caret inside " + expectedMethodName + ", got " + caretOffset,
                nameId.getTextRange().containsOffset(caretOffset));
    }

    private List<HighlightInfo> weakWarningsInCurrentFile() {
        List<HighlightInfo> out = new ArrayList<>();
        for (HighlightInfo info : myFixture.doHighlighting()) {
            if (info.getSeverity() == HighlightSeverity.WEAK_WARNING && info.getDescription() != null) {
                out.add(info);
            }
        }
        return out;
    }

    private static List<String> descriptions(List<HighlightInfo> infos) {
        List<String> out = new ArrayList<>();
        for (HighlightInfo info : infos) {
            if (info.getDescription() != null) out.add(info.getDescription());
        }
        return out;
    }

    private IntentionAction findIntention(Class<?> intentionClass) {
        for (IntentionAction action : myFixture.getAvailableIntentions()) {
            if (intentionClass.isInstance(action)) return action;
            String text = action.getText();
            if (intentionClass == AddParamIntention.class && "Add MyBatis @Param annotations".equals(text)) return action;
            if (intentionClass == GenerateResultMapPropertiesIntention.class
                    && GenerateResultMapPropertiesIntention.TEXT.equals(text)) return action;
            if (intentionClass == CreateMapperStatementIntention.class
                    && text.startsWith("Create MyBatis")) return action;
            if (intentionClass == MyBatisSqlPreviewIntention.class
                    && "Preview expanded MyBatis SQL".equals(text)) return action;
            if (intentionClass == TestParameterizedSqlIntention.class
                    && "Test / preview parameterized MyBatis SQL (offline)".equals(text)) return action;
        }
        return null;
    }
}
