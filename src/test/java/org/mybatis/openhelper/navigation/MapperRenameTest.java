package org.mybatis.openhelper.navigation;

import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiJavaFile;
import com.intellij.psi.PsiMethod;
import com.intellij.refactoring.BaseRefactoringProcessor;
import com.intellij.refactoring.rename.RenameProcessor;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

public class MapperRenameTest extends LightJavaCodeInsightFixtureTestCase {
    private PsiFile file(String path, String text) {
        return myFixture.addFileToProject(path, text);
    }

    private void rename(PsiFile file, String name, String replacement) {
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile());
        int offset = file.getText().indexOf(name);
        assertTrue(offset >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(offset + 1);
        myFixture.renameElementAtCaret(replacement);
    }

    public void testJavaRenameUpdatesOnlyMatchingStatements() {
        PsiFile mapper = file("demo/User.java", "package demo; public interface User { void lookup(); }");
        PsiFile a = file("a.xml", "<mapper namespace='demo.User'><select id='lookup'>lookup</select></mapper>");
        PsiFile b = file("b.xml", "<mapper namespace='demo.User'><select id='lookup'/></mapper>");
        rename(mapper, "lookup", "fetch");
        assertEquals("package demo; public interface User { void fetch(); }", mapper.getText());
        assertEquals("<mapper namespace='demo.User'><select id='fetch'>lookup</select></mapper>", a.getText());
        assertEquals("<mapper namespace='demo.User'><select id='fetch'/></mapper>", b.getText());
    }

    public void testXmlRenameUpdatesMethodAndJavaUsages() {
        PsiFile mapper = file("demo/User.java", "package demo; public interface User { void lookup(); }");
        PsiFile caller = file("demo/Caller.java", "package demo; class Caller { void call(User u) { u.lookup(); } }");
        PsiFile xml = file("user.xml", "<mapper namespace='demo.User'><select id='lookup'/></mapper>");
        rename(xml, "lookup", "fetch");
        assertEquals("package demo; public interface User { void fetch(); }", mapper.getText());
        assertEquals("package demo; class Caller { void call(User u) { u.fetch(); } }", caller.getText());
        assertEquals("<mapper namespace='demo.User'><select id='fetch'/></mapper>", xml.getText());
    }
    public void testInheritedXmlRenameUpdatesAllChildrenAndOverrides() {
        PsiFile base = file("demo/Base.java", "package demo; public interface Base { void save(); }");
        file("demo/Child.java", "package demo; public interface Child extends Base {}");
        PsiFile override = file("demo/Other.java", "package demo; public interface Other extends Base { void save(); }");
        PsiFile childXml = file("child.xml", "<mapper namespace='demo.Child'><insert id='save'/></mapper>");
        PsiFile baseXml = file("base.xml", "<mapper namespace='demo.Base'><update id='save'/></mapper>");
        PsiFile otherXml = file("other.xml", "<mapper namespace='demo.Other'><delete id='save'/></mapper>");
        rename(childXml, "save", "store");
        assertEquals("package demo; public interface Base { void store(); }", base.getText());
        assertEquals("package demo; public interface Other extends Base { void store(); }", override.getText());
        assertEquals("<mapper namespace='demo.Child'><insert id='store'/></mapper>", childXml.getText());
        assertEquals("<mapper namespace='demo.Base'><update id='store'/></mapper>", baseXml.getText());
        assertEquals("<mapper namespace='demo.Other'><delete id='store'/></mapper>", otherXml.getText());
    }

    public void testOverloadDoesNotRetargetAmbiguousId() {
        PsiFile mapper = file("demo/User.java", "package demo; public interface User { void lookup(); void lookup(int n); }");
        PsiFile xml = file("user.xml", "<mapper namespace='demo.User'><select id='lookup'/></mapper>");
        assertNull(xml.findReferenceAt(xml.getText().indexOf("lookup") + 1));
        rename(mapper, "lookup", "fetch");
        assertEquals("package demo; public interface User { void fetch(); void lookup(int n); }", mapper.getText());
        assertEquals("<mapper namespace='demo.User'><select id='lookup'/></mapper>", xml.getText());
    }

    public void testUnrelatedXmlRemainsIntact() {
        PsiFile mapper = file("demo/User.java", "package demo; public interface User { void lookup(); }");
        file("demo/Other.java", "package demo; public interface Other { void lookup(); }");
        String[] texts = {
                "<mapper namespace='demo.Other'><select id='lookup'/></mapper>",
                "<mapper namespace='demo.Unknown'><select id='lookup'/></mapper>",
                "<mapper><select id='lookup'/></mapper>",
                "<mapper namespace='demo.User'><sql id='lookup'/><resultMap id='lookup'/></mapper>",
                "<mapper namespace='demo.User'><sql><select id='lookup'/></sql></mapper>",
                "<config><mapper namespace='demo.User'><select id='lookup'/></mapper></config>",
                "<mapper xmlns='urn:other' namespace='demo.User'><select id='lookup'/></mapper>",
                "<mapper namespace='demo.User'><select name='lookup'/><!--lookup--></mapper>"
        };
        PsiFile[] files = new PsiFile[texts.length];
        for (int i = 0; i < texts.length; i++) files[i] = file("other" + i + ".xml", texts[i]);
        rename(mapper, "lookup", "fetch");
        assertEquals("package demo; public interface User { void fetch(); }", mapper.getText());
        for (int i = 0; i < texts.length; i++) assertEquals(texts[i], files[i].getText());
    }
    public void testChildOnlyRefactoringKeepsParentAndSibling() {
        PsiFile base = file("demo/Base.java", "package demo; public interface Base { void save(); }");
        PsiJavaFile child = (PsiJavaFile) file("demo/Child.java", "package demo; public interface Child extends Base { void save(); }");
        file("demo/Other.java", "package demo; public interface Other extends Base {}");
        PsiFile childXml = file("child.xml", "<mapper namespace='demo.Child'><update id='save'/></mapper>");
        PsiFile baseXml = file("base.xml", "<mapper namespace='demo.Base'><update id='save'/></mapper>");
        PsiFile otherXml = file("other.xml", "<mapper namespace='demo.Other'><update id='save'/></mapper>");
        PsiMethod method = child.getClasses()[0].getMethods()[0];
        assertEquals(method, childXml.findReferenceAt(childXml.getText().indexOf("save")).resolve());
        new RenameProcessor(getProject(), method, "store", false, false).run();
        assertEquals("package demo; public interface Base { void save(); }", base.getText());
        assertEquals("package demo; public interface Child extends Base { void store(); }", child.getText());
        assertEquals("<mapper namespace='demo.Child'><update id='store'/></mapper>", childXml.getText());
        assertEquals("<mapper namespace='demo.Base'><update id='save'/></mapper>", baseXml.getText());
        assertEquals("<mapper namespace='demo.Other'><update id='save'/></mapper>", otherXml.getText());
    }

    public void testTwoUnrelatedParentsHaveNoUniqueRenameTarget() {
        PsiFile first = file("demo/First.java", "package demo; public interface First { void lookup(); }");
        file("demo/Second.java", "package demo; public interface Second { void lookup(); }");
        file("demo/Child.java", "package demo; public interface Child extends First, Second {}");
        PsiFile xml = file("child.xml", "<mapper namespace='demo.Child'><select id='lookup'/></mapper>");
        assertNull(xml.findReferenceAt(xml.getText().indexOf("lookup") + 1));
        rename(first, "lookup", "fetch");
        assertEquals("package demo; public interface First { void fetch(); }", first.getText());
        assertEquals("<mapper namespace='demo.Child'><select id='lookup'/></mapper>", xml.getText());
    }

    public void testExistingStatementAndNewOverloadReportConflictsBeforeEditing() {
        PsiFile mapper = file("demo/User.java", "package demo; public interface User { void lookup(); void load(int id); }");
        PsiFile xml = file("user.xml", "<mapper namespace='demo.User'><select id='lookup'/></mapper>");
        PsiFile other = file("other.xml", "<mapper namespace='demo.User'><select id='fetch'/></mapper>");
        for (String name : new String[]{"fetch", "load"}) {
            try {
                rename(xml, "lookup", name);
                fail("Expected a conflict for " + name);
            } catch (BaseRefactoringProcessor.ConflictsInTestsException expected) {
                assertTrue(expected.getMessage(), expected.getMessage().contains("Mapper demo.User"));
            }
            assertEquals("package demo; public interface User { void lookup(); void load(int id); }", mapper.getText());
            assertEquals("<mapper namespace='demo.User'><select id='lookup'/></mapper>", xml.getText());
            assertEquals("<mapper namespace='demo.User'><select id='fetch'/></mapper>", other.getText());
        }
    }
    public void testXmlRenameAllDuplicatesThenRenameBackFromJava() {
        PsiFile mapper = file("demo/User.java", "package demo; public interface User { void lookup(); }");
        String original = "<mapper namespace='demo.User'><select id=\"lookup\"/><select id='lookup' databaseId='db'/></mapper>";
        PsiFile xml = file("user.xml", original);
        PsiFile copy = file("copy.xml", "<mapper namespace='demo.User'><select id='lookup'/></mapper>");
        rename(xml, "lookup", "fetch");
        assertEquals("<mapper namespace='demo.User'><select id=\"fetch\"/><select id='fetch' databaseId='db'/></mapper>", xml.getText());
        assertEquals("<mapper namespace='demo.User'><select id='fetch'/></mapper>", copy.getText());
        PsiMethod renamed = ((PsiJavaFile) mapper).getClasses()[0].getMethods()[0];
        assertEquals("fetch", renamed.getName());
        myFixture.renameElement(renamed, "lookup");
        assertEquals(original, xml.getText());
        assertEquals("<mapper namespace='demo.User'><select id='lookup'/></mapper>", copy.getText());
        assertEquals("package demo; public interface User { void lookup(); }", mapper.getText());
    }

    public void testGenericOverrideResolvesToChild() {
        file("demo/Base.java", "package demo; public interface Base<T> { void save(T item); }");
        PsiJavaFile child = (PsiJavaFile) file("demo/Child.java",
                "package demo; public interface Child extends Base<Child> { void save(Child item); }");
        PsiFile xml = file("child.xml", "<mapper namespace='demo.Child'><insert id='save'/></mapper>");
        assertEquals(child.getClasses()[0].getMethods()[0], xml.findReferenceAt(xml.getText().indexOf("save")).resolve());
        new RenameProcessor(getProject(), child.getClasses()[0].getMethods()[0], "store", false, false).run();
        assertEquals("<mapper namespace='demo.Child'><insert id='store'/></mapper>", xml.getText());
    }

    public void testStaticHelperIsNotAStatementTarget() {
        PsiFile mapper = file("demo/User.java", "package demo; public interface User { static void helper() {} }");
        PsiFile xml = file("user.xml", "<mapper namespace='demo.User'><select id='helper'/></mapper>");
        rename(mapper, "helper", "renamed");
        assertEquals("package demo; public interface User { static void renamed() {} }", mapper.getText());
        assertEquals("<mapper namespace='demo.User'><select id='helper'/></mapper>", xml.getText());
    }
}
