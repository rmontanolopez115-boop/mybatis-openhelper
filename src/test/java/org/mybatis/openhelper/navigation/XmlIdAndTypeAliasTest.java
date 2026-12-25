package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.psi.*;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.*;

public class XmlIdAndTypeAliasTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package org.apache.ibatis.type; public @interface Alias { String value(); }");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.util; public interface Map<K, V> {}");
        myFixture.addClass("package demo; public interface UserMapper { void find(); }");
        myFixture.addClass("package demo; public interface CommonMapper {}");
        myFixture.addClass("package demo; public class User { public int id; }");
        myFixture.addClass("package demo; public class Order { public int id; }");
    }

    private PsiReference refAt(PsiFile file, String token, int delta) {
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        return file.findReferenceAt(pos + delta);
    }

    private PsiElement resolve(PsiFile file, String token, int delta) {
        PsiReference ref = refAt(file, token, delta);
        return ref == null ? null : ref.resolve();
    }

    private ResolveResult[] multiResolve(PsiFile file, String token, int delta) {
        PsiReference ref = refAt(file, token, delta);
        assertNotNull("Expected reference at " + token, ref);
        assertTrue("Expected PsiPolyVariantReference", ref instanceof PsiPolyVariantReference);
        return ((PsiPolyVariantReference) ref).multiResolve(false);
    }

    private Set<String> complete(String fileName, String content) {
        myFixture.configureByText(fileName, content);
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new LinkedHashSet<>();
        if (items != null) {
            for (LookupElement item : items) names.add(item.getLookupString());
        }
        return names;
    }

    private void edit(PsiFile file, String text) {
        PsiDocumentManager manager = PsiDocumentManager.getInstance(getProject());
        Document doc = manager.getDocument(file);
        assertNotNull(doc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            doc.setText(text);
            manager.commitDocument(doc);
        });
    }

    public void testSameFileResultMapExtendsNestedAndRefidNavigation() {
        PsiFile xml = myFixture.addFileToProject("UserMapper.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "<sql id='baseCols'>id, name</sql>"
                        + "<resultMap id='baseMap' type='demo.User'/>"
                        + "<resultMap id='detailMap' type='demo.User' extends='baseMap'>"
                        + "  <association property='a' resultMap='baseMap'/>"
                        + "  <collection property='b' resultMap='baseMap'/>"
                        + "  <discriminator javaType='int' column='k'><case value='1' resultMap='baseMap'/></discriminator>"
                        + "</resultMap>"
                        + "<select id='find' resultMap='detailMap'>select <include refid='baseCols'/> from t</select>"
                        + "</mapper>");

        PsiElement baseMapId = xml.findElementAt(xml.getText().indexOf("id='baseMap'") + 4).getParent();
        PsiElement detailMapId = xml.findElementAt(xml.getText().indexOf("id='detailMap'") + 4).getParent();
        PsiElement baseColsId = xml.findElementAt(xml.getText().indexOf("id='baseCols'") + 4).getParent();

        assertEquals(baseMapId, resolve(xml, "extends='baseMap'", 10));
        assertEquals(baseMapId, resolve(xml, "association property='a' resultMap='baseMap'", 38));
        assertEquals(baseMapId, resolve(xml, "collection property='b' resultMap='baseMap'", 37));
        assertEquals(baseMapId, resolve(xml, "case value='1' resultMap='baseMap'", 28));
        assertEquals(detailMapId, resolve(xml, "select id='find' resultMap='detailMap'", 30));
        assertEquals(baseColsId, resolve(xml, "refid='baseCols'", 8));
    }

    public void testSelectCommaSeparatedResultMapsNavigationAndCompletion() {
        PsiFile xml = myFixture.addFileToProject("MultiResult.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "<resultMap id='firstMap' type='demo.User'/>"
                        + "<resultMap id='secondMap' type='demo.Order'/>"
                        + "<select id='find' resultMap='firstMap, secondMap'>select 1</select>"
                        + "</mapper>");

        PsiElement firstId = xml.findElementAt(xml.getText().indexOf("id='firstMap'") + 4).getParent();
        PsiElement secondId = xml.findElementAt(xml.getText().indexOf("id='secondMap'") + 4).getParent();

        assertEquals(firstId, resolve(xml, "resultMap='firstMap, secondMap'", 12));
        assertEquals(secondId, resolve(xml, "resultMap='firstMap, secondMap'", 22));

        Set<String> choices = complete("MultiComplete.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "<select id='find' resultMap='firstMap, <caret>'/>"
                        + "</mapper>");
        assertContainsElements(choices, "firstMap", "secondMap");
    }

    public void testCrossFileSameNamespaceAndDifferentNamespaceResolutionAndCompletion() {
        PsiFile common = myFixture.addFileToProject("CommonMapper.xml",
                "<mapper namespace='demo.CommonMapper'>"
                        + "<sql id='commonCols'>id</sql>"
                        + "<resultMap id='commonMap' type='demo.User'/>"
                        + "</mapper>");
        PsiFile sibling = myFixture.addFileToProject("UserMapperPart.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "<sql id='sharedCols'>name</sql>"
                        + "<resultMap id='sharedMap' type='demo.User'/>"
                        + "</mapper>");
        PsiFile user = myFixture.addFileToProject("UserMapper.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "<resultMap id='localMap' type='demo.User' extends='demo.CommonMapper.commonMap'/>"
                        + "<select id='a' resultMap='sharedMap'><include refid='sharedCols'/></select>"
                        + "<select id='b' resultMap='demo.CommonMapper.commonMap'><include refid='demo.CommonMapper.commonCols'/></select>"
                        + "<select id='c' resultMap='commonMap'><include refid='commonCols'/></select>"
                        + "</mapper>");

        PsiElement commonMapId = common.findElementAt(common.getText().indexOf("id='commonMap'") + 4).getParent();
        PsiElement commonColsId = common.findElementAt(common.getText().indexOf("id='commonCols'") + 4).getParent();
        PsiElement sharedMapId = sibling.findElementAt(sibling.getText().indexOf("id='sharedMap'") + 4).getParent();
        PsiElement sharedColsId = sibling.findElementAt(sibling.getText().indexOf("id='sharedCols'") + 4).getParent();

        assertEquals(sharedMapId, resolve(user, "resultMap='sharedMap'", 12));
        assertEquals(sharedColsId, resolve(user, "refid='sharedCols'", 8));
        assertEquals(commonMapId, resolve(user, "extends='demo.CommonMapper.commonMap'", 12));
        assertEquals(commonMapId, resolve(user, "resultMap='demo.CommonMapper.commonMap'", 15));
        assertEquals(commonColsId, resolve(user, "refid='demo.CommonMapper.commonCols'", 12));
        // Unqualified ID from another namespace must NOT resolve
        assertNull(resolve(user, "resultMap='commonMap'", 12));
        assertNull(resolve(user, "refid='commonCols'", 8));

        // Completion offers local short IDs + cross-namespace qualified IDs, excluding self in extends
        Set<String> extendsChoices = complete("ExtendsCheck.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "<resultMap id='selfMap' type='demo.User' extends='<caret>'/>"
                        + "</mapper>");
        assertContainsElements(extendsChoices, "sharedMap", "localMap", "demo.CommonMapper.commonMap");
        assertFalse(extendsChoices.contains("selfMap"));

        Set<String> refidChoices = complete("RefidCheck.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "<select id='q'><include refid='<caret>'/></select>"
                        + "</mapper>");
        assertContainsElements(refidChoices, "sharedCols", "demo.CommonMapper.commonCols");
        assertFalse(refidChoices.contains("sharedMap"));

        // Qualified prefix completion: single match auto-inserts; multiple matches populate lookup list
        myFixture.configureByText("QualifiedAutoInsert.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "<select id='q' resultMap='demo.CommonMapper.<caret>'/>"
                        + "</mapper>");
        myFixture.completeBasic();
        assertTrue(myFixture.getFile().getText(),
                myFixture.getFile().getText().contains("resultMap='demo.CommonMapper.commonMap'"));

        Set<String> sameNsQualified = complete("QualifiedMulti.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "<select id='q' resultMap='demo.UserMapper.<caret>'/>"
                        + "</mapper>");
        assertContainsElements(sameNsQualified, "demo.UserMapper.sharedMap", "demo.UserMapper.localMap");
    }

    public void testAmbiguousXmlIdsReturnNullOnSingleResolveAndAllOnMultiResolve() {
        PsiFile a = myFixture.addFileToProject("DupA.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "<resultMap id='dupMap' type='demo.User'/>"
                        + "<sql id='dupSql'>1</sql>"
                        + "</mapper>");
        PsiFile b = myFixture.addFileToProject("DupB.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "<resultMap id='dupMap' type='demo.Order'/>"
                        + "<sql id='dupSql'>2</sql>"
                        + "<select id='find' resultMap='dupMap'><include refid='dupSql'/></select>"
                        + "</mapper>");

        assertNull(resolve(b, "resultMap='dupMap'", 12));
        ResolveResult[] mapTargets = multiResolve(b, "resultMap='dupMap'", 12);
        assertEquals(2, mapTargets.length);
        assertTrue(mapTargets[0].getElement() instanceof XmlAttributeValue);
        assertTrue(mapTargets[1].getElement() instanceof XmlAttributeValue);
        assertNotSame(mapTargets[0].getElement().getContainingFile(), mapTargets[1].getElement().getContainingFile());

        assertNull(resolve(b, "refid='dupSql'", 8));
        ResolveResult[] sqlTargets = multiResolve(b, "refid='dupSql'", 8);
        assertEquals(2, sqlTargets.length);

        // Removing duplicate restores unique resolution
        edit(a, "<mapper namespace='demo.UserMapper'/>");
        assertNotNull(resolve(b, "resultMap='dupMap'", 12));
        assertNotNull(resolve(b, "refid='dupSql'", 8));
    }

    public void testKindIsolationDynamicAndInvalidXmlAreIgnored() {
        PsiFile xml = myFixture.addFileToProject("Edge.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "<sql id='onlySql'>1</sql>"
                        + "<resultMap id='onlyMap' type='demo.User'/>"
                        + "<select id='s1' resultMap='onlySql'><include refid='onlyMap'/></select>"
                        + "<select id='s2' resultMap='${dynMap}'><include refid='${dynSql}'/></select>"
                        + "<select id='s3'><sql id='nestedSql'>x</sql><include refid='nestedSql'/></select>"
                        + "</mapper>");
        assertNull(resolve(xml, "resultMap='onlySql'", 12));
        assertNull(resolve(xml, "refid='onlyMap'", 8));
        assertNull(refAt(xml, "resultMap='${dynMap}'", 12));
        assertNull(refAt(xml, "refid='${dynSql}'", 8));
        assertNull(resolve(xml, "refid='nestedSql'", 8));

        PsiFile noNs = myFixture.addFileToProject("NoNs.xml",
                "<mapper><resultMap id='m' type='demo.User'/><select id='s' resultMap='m'/></mapper>");
        assertNull(refAt(noNs, "resultMap='m'", 11));

        PsiFile foreignNs = myFixture.addFileToProject("Foreign.xml",
                "<mapper xmlns='urn:other' namespace='demo.UserMapper'><resultMap id='m'/><select id='s' resultMap='m'/></mapper>");
        assertNull(refAt(foreignNs, "resultMap='m'", 11));
    }

    public void testExplicitTypeAliasPackageScanAndAnnotationResolutionAndCompletion() {
        myFixture.addClass("package demo.model; public class Account { public int id; }");
        myFixture.addClass("package demo.model.sub; public class Invoice { public int id; }");
        myFixture.addClass("package demo.model; public interface IgnoredInterface {}");
        PsiClass annotatedInPkg = myFixture.addClass(
                "package demo.model; import org.apache.ibatis.type.Alias; @Alias(\"vipCustomer\") public class Customer {}");
        PsiClass standaloneAnnotated = myFixture.addClass(
                "package demo.standalone; import org.apache.ibatis.type.Alias; @Alias(\"customTag\") public class Tag {}");
        myFixture.addClass("package foreign; public @interface Alias { String value(); }");
        myFixture.addClass("package demo.standalone; @foreign.Alias(\"fakeAlias\") public class FakeBean {}");

        PsiFile config = myFixture.addFileToProject("mybatis-config.xml",
                "<configuration>"
                        + "  <typeAliases>"
                        + "    <typeAlias alias='usr' type='demo.User'/>"
                        + "    <typeAlias type='demo.Order'/>"
                        + "    <package name='demo.model'/>"
                        + "  </typeAliases>"
                        + "</configuration>");

        PsiFile mapper = myFixture.addFileToProject("Types.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "  <select id='s1' resultType='USR' parameterType='order'/>"
                        + "  <select id='s2' resultType='account' parameterType='Invoice'/>"
                        + "  <select id='s3' resultType='vipCustomer' parameterType='Customer'/>"
                        + "  <select id='s4' resultType='customTag' parameterType='fakeAlias'/>"
                        + "  <select id='s5' resultType='IgnoredInterface' parameterType='string'/>"
                        + "  <select id='s6' resultType='demo.User' parameterType='map'/>"
                        + "</mapper>");

        // Explicit alias (case-insensitive) and implicit simple-name <typeAlias>
        assertEquals("demo.User", ((PsiClass) resolve(mapper, "resultType='USR'", 12)).getQualifiedName());
        assertEquals("demo.Order", ((PsiClass) resolve(mapper, "parameterType='order'", 16)).getQualifiedName());

        // <package> scan (including subpackage) & @Alias overrides simple name
        assertEquals("demo.model.Account", ((PsiClass) resolve(mapper, "resultType='account'", 12)).getQualifiedName());
        assertEquals("demo.model.sub.Invoice", ((PsiClass) resolve(mapper, "parameterType='Invoice'", 16)).getQualifiedName());
        assertEquals(annotatedInPkg, resolve(mapper, "resultType='vipCustomer'", 12));
        assertNull(resolve(mapper, "parameterType='Customer'", 16));

        // Standalone @Alias works; foreign @Alias and interfaces are excluded
        assertEquals(standaloneAnnotated, resolve(mapper, "resultType='customTag'", 12));
        assertNull(resolve(mapper, "parameterType='fakeAlias'", 16));
        assertNull(resolve(mapper, "resultType='IgnoredInterface'", 12));

        // Built-in aliases and direct FQN
        assertEquals("java.lang.String", ((PsiClass) resolve(mapper, "parameterType='string'", 16)).getQualifiedName());
        assertEquals("demo.User", ((PsiClass) resolve(mapper, "resultType='demo.User'", 12)).getQualifiedName());
        assertEquals("java.util.Map", ((PsiClass) resolve(mapper, "parameterType='map'", 16)).getQualifiedName());

        // Config XML navigation (<typeAlias type> -> PsiClass, <package name> -> PsiPackage) and mapper namespace
        assertEquals("demo.User", ((PsiClass) resolve(config, "type='demo.User'", 8)).getQualifiedName());
        PsiElement pkg = resolve(config, "name='demo.model'", 8);
        assertTrue(pkg instanceof PsiPackage);
        assertEquals("demo.model", ((PsiPackage) pkg).getQualifiedName());
        assertEquals("demo.UserMapper", ((PsiClass) resolve(mapper, "namespace='demo.UserMapper'", 12)).getQualifiedName());

        // Completion in mapper resultType includes aliases, built-ins, and project Java types
        Set<String> mapperTypes = complete("CompleteTypes.xml",
                "<mapper namespace='demo.UserMapper'><select id='q' resultType='<caret>'/></mapper>");
        assertContainsElements(mapperTypes, "usr", "Order", "Account", "Invoice", "vipCustomer", "customTag", "string", "demo.User");
        assertFalse(mapperTypes.contains("Customer"));
        assertFalse(mapperTypes.contains("fakeAlias"));
        assertFalse(mapperTypes.contains("IgnoredInterface"));

        // Package-qualified Java class completion
        Set<String> pkgClasses = complete("CompletePkgClasses.xml",
                "<mapper namespace='demo.UserMapper'><select id='q' resultType='demo.model.<caret>'/></mapper>");
        assertContainsElements(pkgClasses, "demo.model.Account", "demo.model.Customer", "demo.model.sub");

        // Config <typeAlias type> completes Java classes but NOT aliases
        Set<String> configTypeChoices = complete("ConfigTypeComplete.xml",
                "<configuration><typeAliases><typeAlias alias='x' type='<caret>'/></typeAliases></configuration>");
        assertContainsElements(configTypeChoices, "demo.User");
        assertFalse(configTypeChoices.contains("usr"));

        // Config <package name> completes Java packages
        Set<String> configPkgChoices = complete("ConfigPkgComplete.xml",
                "<configuration><typeAliases><package name='demo.<caret>'/></typeAliases></configuration>");
        assertContainsElements(configPkgChoices, "demo.model", "demo.standalone");
    }

    public void testAmbiguousTypeAliasAndLiveJavaEditInvalidation() {
        myFixture.addClass("package demo.a; public class Item {}");
        myFixture.addClass("package demo.b; public class Item {}");
        PsiFile editable = myFixture.addFileToProject("demo/DynamicBean.java",
                "package demo; import org.apache.ibatis.type.Alias; @Alias(\"beforeAlias\") public class DynamicBean {}");
        myFixture.addFileToProject("mybatis-config.xml",
                "<configuration><typeAliases><package name='demo'/></typeAliases></configuration>");

        PsiFile xml = myFixture.addFileToProject("AmbiguousAlias.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "  <select id='s1' resultType='item'/>"
                        + "  <select id='s2' resultType='beforeAlias' parameterType='afterAlias'/>"
                        + "</mapper>");

        // Ambiguous alias: single resolve is null, multiResolve returns both classes
        assertNull(resolve(xml, "resultType='item'", 12));
        ResolveResult[] targets = multiResolve(xml, "resultType='item'", 12);
        assertEquals(2, targets.length);

        // Live Java @Alias edit immediately updates resolution
        assertEquals("demo.DynamicBean", ((PsiClass) resolve(xml, "resultType='beforeAlias'", 12)).getQualifiedName());
        assertNull(resolve(xml, "parameterType='afterAlias'", 16));

        edit(editable, "package demo; import org.apache.ibatis.type.Alias; @Alias(\"afterAlias\") public class DynamicBean {}");
        assertNull(resolve(xml, "resultType='beforeAlias'", 12));
        assertEquals("demo.DynamicBean", ((PsiClass) resolve(xml, "parameterType='afterAlias'", 16)).getQualifiedName());
    }

    public void testRenamingJavaClassPreservesExplicitAliasAndUpdatesFqn() {
        PsiClass bean = myFixture.addClass("package demo; public class LegacyUser { public int id; }");
        PsiFile config = myFixture.addFileToProject("mybatis-config.xml",
                "<configuration><typeAliases><typeAlias alias='legacyAlias' type='demo.LegacyUser'/></typeAliases></configuration>");
        PsiFile xml = myFixture.addFileToProject("RenameType.xml",
                "<mapper namespace='demo.UserMapper'>"
                        + "  <select id='a' resultType='demo.LegacyUser'/>"
                        + "  <select id='b' resultType='legacyAlias'/>"
                        + "</mapper>");

        myFixture.renameElement(bean, "ModernUser");
        assertTrue(config.getText(), config.getText().contains("type='demo.ModernUser'"));
        assertTrue(xml.getText(), xml.getText().contains("resultType='demo.ModernUser'"));
        assertTrue(xml.getText(), xml.getText().contains("resultType='legacyAlias'"));
        assertEquals("demo.ModernUser", ((PsiClass) resolve(xml, "resultType='legacyAlias'", 12)).getQualifiedName());
    }
}
