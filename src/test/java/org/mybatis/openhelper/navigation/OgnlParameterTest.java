package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.psi.*;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.refactoring.BaseRefactoringProcessor;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.*;
import java.util.stream.Collectors;

public class OgnlParameterTest extends LightJavaCodeInsightFixtureTestCase {
    private static final String HEAD = "package demo; import org.apache.ibatis.annotations.Param; public interface Users { void find(";
    private static final String OPEN = "<mapper namespace='demo.Users'><select id='find'>";
    private static final String END = "</select></mapper>";

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String { public int length(){return 0;} public String trim(){return this;} }");
        myFixture.addClass("package java.lang; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends java.lang.Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package java.util; public interface Map<K, V> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package org.apache.ibatis.session; public class RowBounds {}");
        myFixture.addClass("package demo; public class BaseModel<T> { public T payload; public T getPayload() { return payload; } }");
        myFixture.addClass("package demo; import java.util.List; public class Person extends BaseModel<Person> { "
                + "public int id; public String name; public Person parent; public List<Person> children; "
                + "public int getAge() { return 0; } public List<Person> getChildren() { return children; } }");
        myFixture.addClass("package demo; public class Util { public static boolean isNotEmpty(Object o) { return o != null; } }");
    }

    private PsiJavaFile mapper(String args) {
        return (PsiJavaFile) myFixture.addFileToProject("demo/Users.java", HEAD + args + "); }");
    }

    private PsiFile xml(String body) {
        return myFixture.addFileToProject("users.xml", OPEN + body + END);
    }

    private PsiElement resolve(PsiFile file, String token, int delta) {
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        PsiReference ref = file.findReferenceAt(pos + delta);
        return ref == null ? null : ref.resolve();
    }

    private Set<String> complete(String body) {
        myFixture.configureByText("complete.xml", OPEN + body + END);
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new LinkedHashSet<>();
        if (items != null) for (LookupElement item : items) names.add(item.getLookupString());
        return names;
    }

    private List<String> paramWarnings(PsiFile file) {
        myFixture.openFileInEditor(file.getVirtualFile());
        return myFixture.doHighlighting().stream()
                .filter(h -> h.getSeverity() == HighlightSeverity.WEAK_WARNING && h.getDescription() != null
                        && (h.getDescription().startsWith("No explicit MyBatis parameter")
                        || h.getDescription().startsWith("Unknown MyBatis property")))
                .map(h -> h.getDescription())
                .collect(Collectors.toList());
    }

    private void openAt(PsiFile file, String token, int delta) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + delta);
    }

    public void testIfAndWhenOgnlCompletionReferencesAndChecks() {
        mapper("@Param(\"user\") Person p, @Param(\"minAge\") int minAge");

        // Completion in if/@test and when/@test after operators, entities, static call args, and dotted paths
        assertContainsElements(complete("<if test='<caret>'/>"), "user", "minAge", "param1", "param2");
        assertContainsElements(complete("<if test='user != null and <caret>'/>"), "user", "minAge", "param1", "param2");
        assertContainsElements(complete("<if test='minAge &gt; 0 and user.<caret>'/>"), "id", "name", "parent", "age", "payload", "children");
        assertContainsElements(complete("<choose><when test='@demo.Util@isNotEmpty(user.parent.<caret>)'/></choose>"), "id", "name", "age");
        assertContainsElements(complete("<if test='user.payload.<caret>'/>"), "id", "name", "parent");

        // Negative completion positions inside string literal, static class ref, or OGNL #root
        assertFalse(complete("<if test=\"user.name == '<caret>'\"/>").contains("user"));
        assertFalse(complete("<if test='@demo.<caret>'/>").contains("user"));
        assertFalse(complete("<if test='#root.<caret>'/>").contains("id"));

        // References and exact entity offset mapping
        PsiFile x = xml("<if test='minAge &gt; 0 and user != null and user.age &gt;= minAge and @demo.Util@isNotEmpty(user.parent.name)'>"
                + "<choose><when test=\"user.name != '' and user.getAge() &gt; 0\">#{user.id}</when></choose>"
                + "</if>");
        assertTrue(resolve(x, "minAge &gt; 0", 1) instanceof PsiLiteralExpression);
        assertTrue(resolve(x, "user != null", 1) instanceof PsiLiteralExpression);
        assertEquals("getAge", ((PsiMethod) resolve(x, "user.age", 6)).getName());
        assertTrue(resolve(x, "&gt;= minAge", 7) instanceof PsiLiteralExpression);
        assertEquals("parent", ((PsiField) resolve(x, "user.parent.name", 6)).getName());
        assertEquals("name", ((PsiField) resolve(x, "user.parent.name", 13)).getName());
        assertEquals("getAge", ((PsiMethod) resolve(x, "user.getAge()", 6)).getName());
        assertEmpty(paramWarnings(x));

        // Conservative diagnostics on unknown root and unknown bean property in if/when
        PsiFile bad = myFixture.addFileToProject("bad_if.xml", OPEN
                + "<if test='ghost != null and user.noSuchProp != null and minAge &gt; 0'>"
                + "<choose><when test='missingWhen != null and user.parent.badField == 1'>#{user.id}</when></choose>"
                + "</if>" + END);
        List<String> w = paramWarnings(bad);
        assertEquals("Warnings: " + w, 4, w.size());
        assertTrue(w.get(0).contains("ghost"));
        assertTrue(w.get(1).contains("noSuchProp"));
        assertTrue(w.get(2).contains("missingWhen"));
        assertTrue(w.get(3).contains("badField"));
    }

    public void testBindScopeTypeInferenceCompletionReferencesAndChecks() {
        mapper("@Param(\"user\") Person p, @Param(\"suffix\") String suffix");

        // Bind is visible only to following siblings, not to its own value or preceding siblings
        assertFalse(complete("<bind name='aliasUser' value='<caret>'/>").contains("aliasUser"));
        assertContainsElements(complete("<bind name='aliasUser' value='user.parent'/>"
                + "<if test='aliasUser.<caret>'/>"), "id", "name", "parent", "age");
        assertContainsElements(complete("<bind name='pat' value=\"'%' + user.name + suffix\"/>"
                + "#{<caret>}"), "pat", "user", "suffix");

        PsiFile x = xml("<bind name='pat' value=\"'%' + user.name + suffix\"/>"
                + "<bind name='boss' value='user.parent'/>"
                + "<if test='pat != null and boss.age &gt; 10'>#{pat} ${boss.name}</if>");
        assertTrue(resolve(x, "user.name", 1) instanceof PsiLiteralExpression);
        assertEquals("name", ((PsiField) resolve(x, "user.name", 6)).getName());
        assertTrue(resolve(x, "+ suffix", 3) instanceof PsiLiteralExpression);
        assertTrue(resolve(x, "pat != null", 1) instanceof XmlAttributeValue);
        assertTrue(resolve(x, "#{pat}", 3) instanceof XmlAttributeValue);
        assertTrue(resolve(x, "boss.age", 1) instanceof XmlAttributeValue);
        assertEquals("getAge", ((PsiMethod) resolve(x, "boss.age", 6)).getName());
        assertEquals("name", ((PsiField) resolve(x, "boss.name", 6)).getName());
        assertEmpty(paramWarnings(x));

        // Bind before foreach propagates collection element type
        assertContainsElements(complete("<bind name='kids' value='user.children'/>"
                + "<foreach collection='kids' item='kid'>#{kid.<caret>}</foreach>"), "id", "name", "age");

        // Bind used BEFORE declaration is unknown; unknown root in bind/@value and bad property on inferred bind are flagged
        PsiFile bad = myFixture.addFileToProject("bad_bind.xml", OPEN
                + "#{tooEarly}"
                + "<bind name='tooEarly' value='ghostVal + suffix'/>"
                + "<bind name='boss' value='user.parent'/>"
                + "#{boss.unknownProp}" + END);
        List<String> w = paramWarnings(bad);
        assertEquals("Warnings: " + w, 3, w.size());
        assertTrue(w.get(0).contains("tooEarly"));
        assertTrue(w.get(1).contains("ghostVal"));
        assertTrue(w.get(2).contains("unknownProp"));

        // Conditional bind inside preceding <if> suppresses false-positive warning on later sibling
        PsiFile cond = myFixture.addFileToProject("cond_bind.xml", OPEN
                + "<if test='user != null'><bind name='maybe' value='user.name'/></if>#{maybe}" + END);
        assertEmpty(paramWarnings(cond));
    }

    public void testForeachOgnlCollectionAndMapIteration() {
        mapper("@Param(\"user\") Person p, @Param(\"byKey\") java.util.Map<String, Person> map");

        // Foreach collection attribute completion sees outer scope, NOT its own item/index
        Set<String> collChoices = complete("<foreach collection='<caret>' item='row' index='idx'/>");
        assertContainsElements(collChoices, "user", "byKey");
        assertFalse(collChoices.contains("row"));
        assertFalse(collChoices.contains("idx"));
        assertContainsElements(complete("<foreach collection='user.<caret>' item='row'/>"), "children", "parent", "name");

        // Map iteration infers value type for item and key type for index
        assertContainsElements(complete("<foreach collection='byKey' item='val' index='k'>#{val.<caret>}</foreach>"), "id", "name", "age");

        // Complex OGNL collection expression (method call) infers item type too
        PsiFile x = xml("<foreach collection='user.getChildren()' item='child' index='i'>"
                + "<if test='child.age &gt; 0'>#{child.name} ${i}</if>"
                + "</foreach>");
        assertTrue(resolve(x, "user.getChildren()", 1) instanceof PsiLiteralExpression);
        assertEquals("getChildren", ((PsiMethod) resolve(x, "user.getChildren()", 6)).getName());
        assertTrue(resolve(x, "child.age", 1) instanceof XmlAttributeValue);
        assertEquals("getAge", ((PsiMethod) resolve(x, "child.age", 7)).getName());
        assertTrue(resolve(x, "${i}", 2) instanceof XmlAttributeValue);
        assertEmpty(paramWarnings(x));

        // Foreach checks unknown root in collection and unknown property on item inside body
        PsiFile bad = myFixture.addFileToProject("bad_foreach.xml", OPEN
                + "<foreach collection='unknownList' item='x'>#{x}</foreach>"
                + "<foreach collection='byKey' item='val'>#{val.missingProp} <if test='ghostInLoop != null'/></foreach>" + END);
        List<String> w = paramWarnings(bad);
        assertEquals("Warnings: " + w, 3, w.size());
        assertTrue(w.get(0).contains("unknownList"));
        assertTrue(w.get(1).contains("missingProp"));
        assertTrue(w.get(2).contains("ghostInLoop"));
    }

    public void testDollarExpressionsCompletionReferencesAndChecks() {
        mapper("@Param(\"user\") Person p, @Param(\"orderBy\") String orderBy");

        assertContainsElements(complete("ORDER BY ${<caret>}"), "user", "orderBy", "param1", "param2");
        assertContainsElements(complete("ORDER BY ${user.<caret>}"), "id", "name", "parent", "age");
        assertContainsElements(complete("ORDER BY ${orderBy != null ? user.<caret> : 'id'}"), "id", "name", "parent");

        PsiFile x = xml("SELECT * FROM t ORDER BY ${orderBy != null ? user.parent.name : orderBy}");
        assertTrue(resolve(x, "${orderBy", 3) instanceof PsiLiteralExpression);
        assertTrue(resolve(x, "user.parent.name", 1) instanceof PsiLiteralExpression);
        assertEquals("parent", ((PsiField) resolve(x, "user.parent.name", 6)).getName());
        assertEquals("name", ((PsiField) resolve(x, "user.parent.name", 13)).getName());
        assertEmpty(paramWarnings(x));

        PsiFile bad = myFixture.addFileToProject("bad_dollar.xml", OPEN
                + "ORDER BY ${missingCol} ${user.noSuchField}" + END);
        List<String> w = paramWarnings(bad);
        assertEquals("Warnings: " + w, 2, w.size());
        assertTrue(w.get(0).contains("missingCol"));
        assertTrue(w.get(1).contains("noSuchField"));
    }

    public void testConservativeSilenceOnMapUnannotatedAndOpaqueInclude() {
        // Map parameter properties stay silent
        mapper("@Param(\"m\") java.util.Map<String, Object> m");
        PsiFile mapXml = xml("<if test='m.anything != null'>#{m.dynamicKey} ${m.otherKey}</if>");
        assertEmpty(paramWarnings(mapXml));

        // Statement containing <include> stays silent on unknown roots (included fragment may bind variables)
        PsiFile incXml = myFixture.addFileToProject("inc.xml", OPEN
                + "<include refid='common'/>#{fromInclude} <if test='alsoFromInclude != null'/>" + END);
        assertEmpty(paramWarnings(incXml));
    }

    public void testParamAliasRenameAcrossIfWhenBindForeachAndDollar() {
        PsiJavaFile java = mapper("@Param(\"user\") Person p, @Param(\"limit\") int limit");
        PsiFile x = xml("<bind name='pat' value=\"user.name + '%'\"/>"
                + "<if test='user != null and user.age &gt; limit'>"
                + "<choose><when test='user.id &gt; 0'>#{user.id} ${user.name}</when></choose>"
                + "<foreach collection='user.children' item='c'>#{c.name} #{user.id}</foreach>"
                + "</if>");
        PsiFile copy = myFixture.addFileToProject("copy.xml", OPEN
                + "<if test='user != null'>#{user.name} ${user.name}</if>" + END);

        openAt(x, "user != null", 1);
        myFixture.renameElementAtCaret("account");

        assertEquals(HEAD + "@Param(\"account\") Person p, @Param(\"limit\") int limit); }", java.getText());
        assertEquals(OPEN
                + "<bind name='pat' value=\"account.name + '%'\"/>"
                + "<if test='account != null and account.age &gt; limit'>"
                + "<choose><when test='account.id &gt; 0'>#{account.id} ${account.name}</when></choose>"
                + "<foreach collection='account.children' item='c'>#{c.name} #{account.id}</foreach>"
                + "</if>" + END, x.getText());
        assertEquals(OPEN + "<if test='account != null'>#{account.name} ${account.name}</if>" + END, copy.getText());
        assertEmpty(paramWarnings(x));
    }

    public void testParamAliasRenameRespectsBindShadowingAndRefusesUnsafeOgnl() {
        PsiJavaFile java = mapper("@Param(\"user\") Person p");
        PsiFile x = xml("<if test='user != null'>"
                + "<bind name='user' value='user.parent'/>"
                + "#{user.name}"
                + "</if>");
        openAt(x, "user != null", 1);
        myFixture.renameElementAtCaret("account");
        assertEquals(HEAD + "@Param(\"account\") Person p); }", java.getText());
        // Outer test and bind/@value update to 'account'; <bind name='user'> and shadowed #{user.name} stay 'user'.
        assertEquals(OPEN + "<if test='account != null'>"
                + "<bind name='user' value='account.parent'/>"
                + "#{user.name}"
                + "</if>" + END, x.getText());

        // Destination colliding with bind/@name is refused
        openAt(x, "account != null", 1);
        try {
            myFixture.renameElementAtCaret("user");
            fail("Expected conflict when destination collides with <bind name='user'>");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis alias"));
        }

        // Unmodeled OGNL (#root or projection) refuses rename
        PsiFile unsafeOgnl = myFixture.addFileToProject("unsafe_ognl.xml", OPEN
                + "<if test='#root != null and account != null'>#{account.id}</if>" + END);
        openAt(x, "account != null", 1);
        try {
            myFixture.renameElementAtCaret("member");
            fail("Expected conflict for unmodeled OGNL #root in another mapped statement");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis alias"));
        }
        assertTrue(unsafeOgnl.getText().contains("#{account.id}"));
    }

    public void testLocalForeachAndBindAliasSafeRenameAndCaptureRejection() {
        PsiJavaFile java = mapper("@Param(\"user\") Person p, @Param(\"limit\") int limit");
        PsiFile x = xml("<bind name='pat' value=\"user.name + '%'\"/>"
                + "<if test='pat != null'>#{pat} ${pat}</if>"
                + "<foreach collection='user.children' item='row' index='idx'>"
                + "<if test='row.age &gt; limit'>#{row.name} ${row.id} #{idx}</if>"
                + "<foreach collection='row.children' item='row'>#{row.id}</foreach>"
                + "</foreach>");

        // Rename <foreach item='row'> -> 'child' from usage inside <if test>
        openAt(x, "row.age", 1);
        myFixture.renameElementAtCaret("child");
        assertTrue(x.getText(), x.getText().contains("item='child' index='idx'"));
        assertTrue(x.getText(), x.getText().contains("test='child.age &gt; limit'"));
        assertTrue(x.getText(), x.getText().contains("#{child.name} ${child.id} #{idx}"));
        // Inner collection='row.children' referred to outer row -> updated to child.children; inner item='row' and #{row.id} preserved!
        assertTrue(x.getText(), x.getText().contains("<foreach collection='child.children' item='row'>#{row.id}</foreach>"));

        // Rename <bind name='pat'> -> 'pattern' from declaration itself
        openAt(x, "name='pat'", 6);
        myFixture.renameElementAtCaret("pattern");
        assertTrue(x.getText(), x.getText().contains("<bind name='pattern' value=\"user.name + '%'\"/>"));
        assertTrue(x.getText(), x.getText().contains("<if test='pattern != null'>#{pattern} ${pattern}</if>"));
        assertEquals(HEAD + "@Param(\"user\") Person p, @Param(\"limit\") int limit); }", java.getText());
        assertEmpty(paramWarnings(x));

        // Capture rejection: cannot rename item='child' to 'limit' (referenced inside loop) or 'idx' (sibling index) or 'param1'
        for (String badTarget : new String[]{"limit", "idx", "row", "param1", "_parameter"}) {
            openAt(x, "item='child'", 6);
            try {
                myFixture.renameElementAtCaret(badTarget);
                fail("Expected local alias rename conflict for target: " + badTarget);
            } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis local alias"));
            }
        }
    }

    public void testSingleUnannotatedBeanOgnlPreservesSafetyRules() {
        PsiJavaFile java = mapper("Person person");
        PsiFile x = xml("<bind name='p' value='parent'/>"
                + "<if test='parent != null and age &gt; 0'>#{p.name} ${name} #{unknownRoot} #{p.badProp}</if>");

        assertEquals("parent", ((PsiField) resolve(x, "value='parent'", 8)).getName());
        assertEquals("getAge", ((PsiMethod) resolve(x, "age &gt; 0", 1)).getName());
        assertEquals("name", ((PsiField) resolve(x, "${name}", 3)).getName());
        assertContainsElements(complete("<if test='parent.<caret>'/>"), "id", "name", "parent", "age");

        // Single unannotated bean: unknown root stays silent (not fullyNamed), while known bean property mismatch IS flagged.
        List<String> w = paramWarnings(x);
        assertEquals("Warnings: " + w, 1, w.size());
        assertTrue(w.get(0).contains("badProp"));

        // Single-parameter safety rule strictly preserved: AddParamIntention is never offered.
        openAt(java, "find", 1);
        assertEmpty(myFixture.filterAvailableIntentions("Add MyBatis @Param annotations"));
    }

    public void testMalformedOgnlOrUnclosedDollarRefusesParamRename() {
        PsiJavaFile java = mapper("@Param(\"user\") Person p");
        PsiFile x = xml("#{user.id}");
        PsiFile broken = myFixture.addFileToProject("broken.xml", OPEN + "<if test='user == ('>#{user.id}</if>" + END);

        openAt(x, "user.id", 1);
        try {
            myFixture.renameElementAtCaret("account");
            fail("Expected conflict when another mapped statement has malformed OGNL");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis alias"));
        }
        assertEquals(HEAD + "@Param(\"user\") Person p); }", java.getText());
        assertTrue(broken.getText().contains("#{user.id}"));
    }
}
