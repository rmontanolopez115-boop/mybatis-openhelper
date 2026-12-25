package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.daemon.LineMarkerProviders;
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo;
import com.intellij.navigation.GotoRelatedItem;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

public class MapperLineMarkerProviderTest extends LightJavaCodeInsightFixtureTestCase {
    public void testJavaAndXmlMarkers() {
        PsiFile javaFile = myFixture.addFileToProject("demo/UserMapper.java", "package demo; public interface UserMapper { void findById(); void missing(); }");
        PsiFile xmlFile = myFixture.addFileToProject("UserMapper.xml", "<mapper namespace=\"demo.UserMapper\"><select id=\"findById\">select 1</select><resultMap id=\"unused\"/></mapper>");
        assertEquals(1, markers(javaFile, "findById").size());
        assertEquals(1, markers(xmlFile, "findById").size());
        assertEquals(0, markers(javaFile, "missing").size());
        assertEquals(0, markers(xmlFile, "unused").size());
    }

    public void testWriteStatements() {
        PsiFile javaFile = myFixture.addFileToProject("demo/WriteMapper.java", "package demo; public interface WriteMapper { void insertOne(); void updateOne(); void deleteOne(); }");
        PsiFile xmlFile = myFixture.addFileToProject("WriteMapper.xml", "<mapper namespace=\"demo.WriteMapper\"><insert id=\"insertOne\"/><update id=\"updateOne\"/><delete id=\"deleteOne\"/></mapper>");
        for (String name : new String[]{"insertOne", "updateOne", "deleteOne"}) {
            assertEquals(1, markers(javaFile, name).size());
            assertEquals(1, markers(xmlFile, name).size());
        }
    }

    public void testIgnoresUnrelatedAndNestedTags() {
        PsiFile javaFile = myFixture.addFileToProject("demo/AMapper.java", "package demo; public interface AMapper { void run(); void shadow(); void nested(); }");
        PsiFile other = myFixture.addFileToProject("Other.xml", "<mapper namespace=\"other.AMapper\"><select id=\"run\"/></mapper>");
        PsiFile xmlFile = myFixture.addFileToProject("A.xml", "<mapper namespace=\"demo.AMapper\"><resultMap id=\"shadow\"/><sql id=\"part\"><select id=\"nested\"/></sql></mapper>");
        for (String name : new String[]{"run", "shadow", "nested"}) assertEquals(0, markers(javaFile, name).size());
        assertEquals(0, markers(other, "run").size());
        assertEquals(0, markers(xmlFile, "shadow").size());
        assertEquals(0, markers(xmlFile, "nested").size());
    }

    public void testIndexUpdatesAfterXmlEdit() {
        PsiFile javaFile = myFixture.addFileToProject("demo/CacheMapper.java", "package demo; public interface CacheMapper { void find(); }");
        PsiFile xmlFile = myFixture.addFileToProject("Cache.xml", "<mapper namespace=\"demo.CacheMapper\"/>");
        assertEquals(0, markers(javaFile, "find").size());
        edit(xmlFile, "<mapper namespace='demo.CacheMapper'><select id='find'/></mapper>");
        assertTargets(javaFile, "find", xmlId(xmlFile, "find"));
        edit(xmlFile, "<mapper namespace='demo.CacheMapper'><select id='other'/></mapper>");
        assertTargets(javaFile, "find");
        assertTargets(xmlFile, "other");
    }

    public void testDuplicateNamespacesKeepIndependentTargetsAfterEdit() {
        PsiFile mapper = myFixture.addFileToProject("demo/TargetMapper.java",
                "package demo; public interface TargetMapper { void lookup(); }");
        PsiFile a = statement("A.xml", "TargetMapper", "lookup");
        PsiFile b = statement("B.xml", "TargetMapper", "lookup");
        assertTargets(mapper, "lookup", xmlId(a, "lookup"), xmlId(b, "lookup"));
        assertTargets(a, "lookup", leaf(mapper, "lookup"));
        assertTargets(b, "lookup", leaf(mapper, "lookup"));

        edit(a, "<mapper namespace='demo.OtherMapper'><select id='lookup'/></mapper>");
        assertTargets(mapper, "lookup", xmlId(b, "lookup"));
        assertTargets(a, "lookup");
    }

    public void testIndexUpdatesAfterFileCreationAndDeletion() {
        PsiFile javaFile = myFixture.addFileToProject("demo/LateMapper.java", "package demo; public interface LateMapper { void find(); }");
        assertEquals(0, markers(javaFile, "find").size());
        PsiFile xmlFile = myFixture.addFileToProject("Late.xml", "<mapper namespace=\"demo.LateMapper\"><select id=\"find\"/></mapper>");
        assertEquals(1, markers(javaFile, "find").size());
        WriteCommandAction.runWriteCommandAction(getProject(), () -> xmlFile.delete());
        assertEquals(0, markers(javaFile, "find").size());
    }

    public void testInheritedMapperMethodNavigation() {
        PsiFile base = myFixture.addFileToProject("demo/BaseMapper.java", "package demo; public interface BaseMapper { void find(); }");
        myFixture.addFileToProject("demo/ChildMapper.java", "package demo; public interface ChildMapper extends BaseMapper {}");
        PsiFile xml = myFixture.addFileToProject("Child.xml", "<mapper namespace=\"demo.ChildMapper\"><select id=\"find\"/></mapper>");
        assertTargets(base, "find", xmlId(xml, "find"));
        assertTargets(xml, "find", leaf(base, "find"));
    }

    public void testOverrideSeparatesBaseAndChildStatements() {
        PsiFile base = myFixture.addFileToProject("demo/Base.java",
                "package demo; public interface Base { void find(); }");
        PsiFile child = myFixture.addFileToProject("demo/Child.java",
                "package demo; public interface Child extends Base { @Override void find(); }");
        myFixture.addFileToProject("demo/Grandchild.java",
                "package demo; public interface Grandchild extends Child {}");
        myFixture.addFileToProject("demo/Sibling.java",
                "package demo; public interface Sibling extends Base {}");
        PsiFile parentXml = statement("Base.xml", "Base", "find");
        PsiFile childXml = statement("Child.xml", "Child", "find");
        PsiFile grandXml = statement("Grand.xml", "Grandchild", "find");
        PsiFile siblingXml = statement("Sibling.xml", "Sibling", "find");

        assertTargets(base, "find", xmlId(parentXml, "find"), xmlId(siblingXml, "find"));
        assertTargets(child, "find", xmlId(childXml, "find"), xmlId(grandXml, "find"));
        assertTargets(parentXml, "find", leaf(base, "find"));
        assertTargets(childXml, "find", leaf(child, "find"));
        assertTargets(grandXml, "find", leaf(child, "find"));
        assertTargets(siblingXml, "find", leaf(base, "find"));
    }

    public void testAddingOverrideMovesTargetsWithoutXmlEdit() {
        PsiFile base = myFixture.addFileToProject("demo/Base.java",
                "package demo; public interface Base { void find(int id); }");
        PsiFile child = myFixture.addFileToProject("demo/Child.java",
                "package demo; public interface Child extends Base { void find(); }");
        PsiFile xml = statement("Child.xml", "Child", "find");
        assertTargets(xml, "find", leaf(base, "find"), leaf(child, "find"));
        assertTargets(base, "find", xmlId(xml, "find"));

        edit(child, "package demo; public interface Child extends Base { @Override void find(int id); }");
        assertTargets(base, "find");
        assertTargets(child, "find", xmlId(xml, "find"));
        assertTargets(xml, "find", leaf(child, "find"));
    }

    private PsiFile statement(String file, String mapper, String id) {
        return myFixture.addFileToProject(file,
                "<mapper namespace='demo." + mapper + "'><select id='" + id + "'/></mapper>");
    }

    private void edit(PsiFile file, String text) {
        PsiDocumentManager manager = PsiDocumentManager.getInstance(getProject());
        Document document = manager.getDocument(file);
        assertNotNull(document);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            document.setText(text);
            manager.commitDocument(document);
        });
    }

    private void assertTargets(PsiFile file, String token, PsiElement... expected) {
        List<RelatedItemLineMarkerInfo<?>> markers = markers(file, token);
        assertEquals(expected.length == 0 ? 0 : 1, markers.size());
        if (expected.length == 0) return;
        java.util.Collection<? extends GotoRelatedItem> items = markers.get(0).createGotoRelatedItems();
        assertEquals(expected.length, items.size());
        Set<PsiElement> actual = new HashSet<>();
        for (GotoRelatedItem item : items) actual.add(item.getElement());
        assertEquals(Set.of(expected), actual);
    }

    private PsiElement xmlId(PsiFile file, String token) {
        return leaf(file, token).getParent();
    }

    private PsiElement leaf(PsiFile file, String token) {
        int offset = file.getText().indexOf(token);
        assertTrue(offset >= 0);
        PsiElement leaf = file.findElementAt(offset);
        assertNotNull(leaf);
        return leaf;
    }

    private List<RelatedItemLineMarkerInfo<?>> markers(PsiFile file, String token) {
        PsiElement leaf = leaf(file, token);
        List<RelatedItemLineMarkerInfo<?>> result = new ArrayList<>();
        MapperLineMarkerProvider provider = LineMarkerProviders.getInstance().allForLanguage(file.getLanguage())
                .stream().filter(MapperLineMarkerProvider.class::isInstance)
                .map(MapperLineMarkerProvider.class::cast).findFirst().orElseThrow();
        provider.collectNavigationMarkers(leaf, result);
        return result;
    }
}
