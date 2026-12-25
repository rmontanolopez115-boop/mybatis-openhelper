package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.psi.*;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.refactoring.BaseRefactoringProcessor;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.*;

public class ParameterSupportTest extends LightJavaCodeInsightFixtureTestCase {
    private static final String ACTION = "Add MyBatis @Param annotations";
    private static final String HEAD = "package demo; import org.apache.ibatis.annotations.Param; public interface Users { void find(";
    private static final String OPEN = "<mapper namespace='demo.Users'><select id='find'>";
    private static final String END = "</select></mapper>";

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        // This light SDK has no collection classes. Model only their public type hierarchy.
        myFixture.addClass("package java.lang; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends java.lang.Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package org.apache.ibatis.session; public class RowBounds {}");
        myFixture.addClass("package org.apache.ibatis.session; public interface ResultHandler {}");
        myFixture.addClass("package demo; public class Person { public int id; public Person parent; public int getAge(){return 0;} }");
    }

    private PsiJavaFile mapper(String args) {
        return (PsiJavaFile) myFixture.addFileToProject("demo/Users.java", HEAD + args + "); }");
    }

    private PsiFile xml(String text) {
        return myFixture.addFileToProject("users.xml", OPEN + text + END);
    }

    private void open(PsiFile f, String token) {
        myFixture.configureFromExistingVirtualFile(f.getVirtualFile());
        int offset = f.getText().indexOf(token);
        assertTrue(offset >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(offset + 1);
    }

    private PsiElement resolve(PsiFile file, String token, int delta) {
        int pos = file.getText().indexOf(token);
        assertTrue(pos >= 0);
        PsiReference ref = file.findReferenceAt(pos + delta);
        return ref == null ? null : ref.resolve();
    }

    private Set<String> complete(String sql) {
        myFixture.configureByText("query.xml", OPEN + sql + END);
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new HashSet<>();
        if (items != null) for (LookupElement item : items) names.add(item.getLookupString());
        return names;
    }

    private long warnings(PsiFile file) {
        open(file, "select");
        return myFixture.doHighlighting().stream().filter(h -> h.getDescription() != null
                && h.getDescription().startsWith("No explicit MyBatis parameter")).count();
    }

    public void testRegisteredIntentionPreservesNamesAndSkipsSpecialParameters() {
        PsiJavaFile f = mapper("@Param(\"key\") int id, org.apache.ibatis.session.RowBounds page, int limit, org.apache.ibatis.session.ResultHandler handler");
        PsiFile x = xml("#{key} #{param1} #{param2}");
        open(f, "find");
        IntentionAction action = myFixture.findSingleIntention(ACTION);
        myFixture.launchAction(action);
        PsiParameter[] p = f.getClasses()[0].getMethods()[0].getParameterList().getParameters();
        assertEquals("@Param(\"key\") int id", p[0].getText());
        assertNull(p[1].getAnnotation(ParameterModel.PARAM));
        assertEquals("@Param(\"limit\") int limit", p[2].getText());
        assertNull(p[3].getAnnotation(ParameterModel.PARAM));
        assertEquals(OPEN + "#{key} #{param1} #{param2}" + END, x.getText());
        assertEquals(p[2], resolve(x, "param2", 1));
        assertEmpty(myFixture.filterAvailableIntentions(ACTION));
    }

    private PsiFile refused(String args, String sql) {
        PsiFile f = mapper(args);
        PsiFile x = xml(sql);
        open(f, "find");
        assertEmpty(myFixture.filterAvailableIntentions(ACTION));
        assertEquals(HEAD + args + "); }", f.getText());
        return x;
    }

    public void testSingleObjectWithRowBoundsIsNeverWrapped() {
        refused("Person person, org.apache.ibatis.session.RowBounds page", "#{id} <if test='parent != null'>#{parent.id}</if>");
    }

    public void testCollectionIsNeverWrapped() {
        refused("java.util.List<Person> people", "<foreach collection='list' item='p'>#{p.id}</foreach>");
    }

    public void testUncertainActualNames() {
        PsiFile x = refused("int first, int last", "#{first} #{param2} #{arg0}");
        assertNull(resolve(x, "first", 1));
        assertTrue(resolve(x, "param2", 1) instanceof PsiParameter);
        assertEquals(0L, warnings(x));
    }

    public void testGenericCollisionDisablesEdits() {
        refused("@Param(\"param2\") int id, int limit", "#{param2}");
    }

    public void testRootCompletion() {
        mapper("@Param(\"user\") Person p, int limit");
        Set<String> choices = complete("#{<caret>}");
        assertContainsElements(choices, "user", "param1", "param2");
        assertFalse(choices.contains("limit"));
    }

    public void testSingleBeanNestedCompletionAndReferences() {
        mapper("Person p");
        PsiFile x = xml("#{parent.id} #{age}");
        assertTrue(resolve(x, "parent", 1) instanceof PsiField);
        assertTrue(resolve(x, "parent.id", 7) instanceof PsiField);
        assertTrue(resolve(x, "age", 1) instanceof PsiMethod);
        assertContainsElements(complete("#{parent.<caret>}"), "id", "age", "parent");
    }

    public void testListAndForeachScope() {
        mapper("java.util.List<Person> people");
        String each = "<foreach collection='list' item='row' index='idx'>#{row.id} #{idx}</foreach>";
        PsiFile x = xml(each + " #{row.age}");
        assertTrue(resolve(x, "'list'", 2) instanceof PsiParameter);
        assertTrue(resolve(x, "row.id", 1) instanceof XmlAttributeValue);
        assertTrue(resolve(x, "row.id", 4) instanceof PsiField);
        assertTrue(resolve(x, "#{idx}", 3) instanceof XmlAttributeValue);
        assertNull(resolve(x, "row.age", 1));
        assertContainsElements(complete(each.replace("#{row.id}", "#{<caret>}")), "row", "idx", "list", "collection");
    }

    public void testArrayAndLoopItemCompletion() {
        mapper("Person[] people");
        PsiFile x = xml("#{array} #{list} #{param1}");
        assertTrue(resolve(x, "array", 1) instanceof PsiParameter);
        assertNull(resolve(x, "list", 1));
        assertNull(resolve(x, "param1", 1));
        assertContainsElements(complete("<foreach collection='array' item='row'>#{row.<caret>}</foreach>"), "id", "age");
    }

    public void testValidationIsLimitedToKnownBindings() {
        mapper("@Param(\"person\") Person p");
        PsiFile x = xml("#{person.unknown} #{missing} #{param1} #{_parameter} <foreach collection='person' item='v'>#{v} #{other}</foreach>");
        // Both top-level #{missing} and loop-body #{other} are unknown explicit roots; #{param1}, #{_parameter}, and loop item #{v} are valid.
        assertEquals(2L, warnings(x));
    }

    public void testBindSuppressesUnknownRootWarning() {
        mapper("@Param(\"key\") int k");
        assertEquals(0L, warnings(xml("<bind name='other' value='key'/>#{other}")));
    }

    public void testJavaRenameKeepsStableExplicitAlias() {
        PsiJavaFile java = mapper("@Param(\"code\") int code");
        PsiFile x = xml("#{code} #{param1}");
        open(java, "code);");
        myFixture.renameElementAtCaret("newCode");
        assertEquals(HEAD + "@Param(\"code\") int newCode); }", java.getText());
        assertEquals(OPEN + "#{code} #{param1}" + END, x.getText());
    }

    public void testRenameFromXmlUpdatesAliasAndDuplicateStatementsOnly() {
        PsiJavaFile java = mapper("@Param(\"user\") Person person");
        PsiFile x = xml("#{user.id} #{ user.age,jdbcType=INTEGER} #{param1.id} user");
        PsiFile copy = myFixture.addFileToProject("copy.xml", OPEN + "#{user.id}" + END);
        PsiFile unrelated = myFixture.addFileToProject("other.xml", "<mapper namespace='other.Users'><select id='find'>#{user.id}</select></mapper>");
        open(x, "user.id");
        myFixture.renameElementAtCaret("account");
        assertEquals(HEAD + "@Param(\"account\") Person person); }", java.getText());
        assertEquals(OPEN + "#{account.id} #{ account.age,jdbcType=INTEGER} #{param1.id} user" + END, x.getText());
        assertEquals(OPEN + "#{account.id}" + END, copy.getText());
        assertTrue(unrelated.getText().contains("#{user.id}"));
    }

    public void testRenameRespectsForeachShadowing() {
        PsiJavaFile java = mapper("@Param(\"rows\") Person[] data");
        PsiFile x = xml("<foreach collection='rows' item='rows'>#{rows.id}</foreach> #{rows}");
        open(x, "'rows'");
        myFixture.renameElementAtCaret("people");
        assertEquals(HEAD + "@Param(\"people\") Person[] data); }", java.getText());
        assertEquals(OPEN + "<foreach collection='people' item='rows'>#{rows.id}</foreach> #{people}" + END, x.getText());
    }

    public void testRenameFromJavaAliasPreservesVariable() {
        PsiFile f = mapper("@Param(\"stable\") int id");
        PsiFile x = xml("#{stable} #{param1}");
        open(f, "stable");
        myFixture.renameElementAtCaret("key");
        assertEquals(HEAD + "@Param(\"key\") int id); }", f.getText());
        assertEquals(OPEN + "#{key} #{param1}" + END, x.getText());
    }

    private void conflict(PsiFile file, String target) {
        open(file, "rows");
        try {
            myFixture.renameElementAtCaret(target);
            fail("Expected alias conflict for " + target);
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis alias"));
        }
    }

    public void testRejectAliasGenericAndLoopCollisions() {
        String args = "@Param(\"rows\") Person[] data, @Param(\"limit\") int n";
        PsiFile f = mapper(args);
        String body = "#{rows}<foreach collection='rows' item='person' index='idx'>#{person.id}</foreach>";
        PsiFile x = xml(body);
        for (String target : new String[]{"limit", "param1", "param2", "person", "idx", "_parameter", "bad.name"}) {
            conflict(x, target);
            assertEquals(HEAD + args + "); }", f.getText());
            assertEquals(OPEN + body + END, x.getText());
        }
    }

    public void testRefusePartialMigrationAcrossDynamicStatements() {
        PsiFile f = mapper("@Param(\"rows\") int n");
        PsiFile x = xml("#{rows}");
        String unsupported = OPEN + "<include refid='frag'/>#{rows}" + END;
        PsiFile other = myFixture.addFileToProject("dynamic.xml", unsupported);
        conflict(x, "items");
        assertEquals(HEAD + "@Param(\"rows\") int n); }", f.getText());
        assertEquals(OPEN + "#{rows}" + END, x.getText());
        assertEquals(unsupported, other.getText());
    }

    private void edit(PsiFile file, String content) {
        PsiDocumentManager manager = PsiDocumentManager.getInstance(getProject());
        Document doc = manager.getDocument(file);
        assertNotNull(doc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            doc.setText(content);
            manager.commitDocument(doc);
        });
    }

    public void testUnsavedAliasAndNamespaceChangesInvalidateReferences() {
        PsiJavaFile f = mapper("@Param(\"before\") int id");
        PsiFile x = xml("#{before} #{after}");
        assertTrue(resolve(x, "before", 1) instanceof PsiLiteralExpression);
        edit(f, HEAD + "@Param(\"after\") int id); }");
        assertNull(resolve(x, "before", 1));
        assertTrue(resolve(x, "after", 1) instanceof PsiLiteralExpression);
        edit(x, OPEN.replace("demo.Users", "demo.Other") + "#{after}" + END);
        assertNull(resolve(x, "after", 1));
    }

    public void testUnsavedXmlInvalidatesIntention() {
        PsiFile f = mapper("int left, int right");
        PsiFile x = xml("#{param1} #{param2}");
        open(f, "find");
        assertNotNull(myFixture.findSingleIntention(ACTION));
        edit(x, OPEN + "<if test='left != null'>#{param1}</if>" + END);
        assertEmpty(myFixture.filterAvailableIntentions(ACTION));
    }

    public void testOverloadAndForeignNamespaceGetNoBinding() {
        PsiFile f = myFixture.addFileToProject("demo/Users.java", HEAD + "@Param(\"id\") int n); void find(); }");
        PsiFile x = xml("#{id} #{param1}");
        assertNull(resolve(x, "#{id}", 2));
        assertNull(resolve(x, "param1", 1));
        assertEquals(0L, warnings(x));
        open(f, "find");
        assertEmpty(myFixture.filterAvailableIntentions(ACTION));
    }

    public void testAddAllMissingAnnotationsAndImport() {
        PsiFile java = myFixture.addFileToProject("demo/Users.java",
                "package demo; public interface Users { void find(int id, int limit); }");
        PsiFile x = xml("#{param1} #{param2}");
        open(java, "find");
        myFixture.launchAction(myFixture.findSingleIntention(ACTION));
        assertTrue(java.getText(), java.getText().contains("import org.apache.ibatis.annotations.Param;"));
        assertTrue(java.getText(), java.getText().contains("find(@Param(\"id\") int id, @Param(\"limit\") int limit)"));
        assertEquals(OPEN + "#{param1} #{param2}" + END, x.getText());
    }

    public void testSinglePlainBeanIsNeverWrapped() {
        refused("Person person", "#{parent.id}");
    }

    public void testSingleArrayIsNeverWrapped() {
        refused("Person[] people", "#{array}");
    }

    public void testUnannotatedGenericNameCollision() {
        PsiFile x = refused("int param2, int last", "#{param2}");
        assertNull(resolve(x, "param2", 1));
        assertEquals(0L, warnings(x));
    }

    public void testDuplicateAnnotationNamesDisableBindings() {
        PsiFile x = refused("@Param(\"id\") int a, @Param(\"id\") int b, int c", "#{id}");
        assertNull(resolve(x, "#{id}", 2));
        assertEquals(0L, warnings(x));
    }

    public void testAmbiguousActualNameRenameKeepsXmlUnchanged() {
        String declaration = "package demo; public interface Users { void find(int first, int limit); }";
        PsiFile f = myFixture.addFileToProject("demo/Users.java", declaration);
        PsiFile x = xml("#{first} #{arg0} #{param1}");
        open(f, "first");
        myFixture.renameElementAtCaret("renamed");
        assertEquals(declaration.replace("first", "renamed"), f.getText());
        assertEquals(OPEN + "#{first} #{arg0} #{param1}" + END, x.getText());
    }

    public void testNestedLoopsResolveNearestAliasOnly() {
        mapper("@Param(\"rows\") Person[][] groups");
        PsiFile x = xml("<foreach collection='rows' item='row' index='outer'>"
                + "<foreach collection='row' item='row' index='inner'>#{row.id} #{outer}</foreach>"
                + "#{row} #{inner}</foreach> #{row}");
        PsiElement outside = resolve(x, "collection='row'", 12);
        PsiElement inside = resolve(x, "row.id", 1);
        assertTrue(outside instanceof XmlAttributeValue);
        assertTrue(inside instanceof XmlAttributeValue);
        assertNotSame(outside, inside);
        assertEquals(outside, resolve(x, "#{row}", 2));
        assertTrue(resolve(x, "row.id", 4) instanceof PsiField);
        assertTrue(resolve(x, "#{outer}", 2) instanceof XmlAttributeValue);
        assertNull(resolve(x, "#{inner}", 2));
        assertNull(x.findReferenceAt(x.getText().lastIndexOf("#{row}") + 2));
    }

    public void testInheritedMappingDoesNotEditOverride() {
        PsiFile f = mapper("@Param(\"key\") int id");
        myFixture.addClass("package demo; public interface Child extends Users {}");
        PsiClass other = myFixture.addClass("package demo; public interface Other extends Users { void find(@org.apache.ibatis.annotations.Param(\"key\") int id); }");
        PsiFile x = myFixture.addFileToProject("child.xml", OPEN.replace("demo.Users", "demo.Child") + "#{key}" + END);
        PsiFile y = myFixture.addFileToProject("other.xml", OPEN.replace("demo.Users", "demo.Other") + "#{key}" + END);
        open(x, "key");
        myFixture.renameElementAtCaret("code");
        assertEquals(HEAD + "@Param(\"code\") int id); }", f.getText());
        assertTrue(x.getText().contains("#{code}"));
        assertTrue(y.getText().contains("#{key}"));
        assertTrue(other.getText().contains("Param(\"key\")"));
    }

    public void testMixedExplicitAndUncertainArgumentsDeclineAliasRename() {
        String args = "@Param(\"rows\") int id, int limit";
        PsiFile f = mapper(args);
        PsiFile x = xml("#{rows} #{param2}");
        conflict(x, "key");
        assertEquals(HEAD + args + "); }", f.getText());
        assertEquals(OPEN + "#{rows} #{param2}" + END, x.getText());
    }
    public void testNoPlaceholderCompletionInDollarOrSqlText() {
        mapper("@Param(\"uniqueKey\") int n");
        // Dollar substitution expressions now participate in OGNL completion; plain SQL, #{...} options, escaped \${ and literals do not.
        assertTrue(complete("${<caret>}").contains("uniqueKey"));
        assertFalse(complete("\\${<caret>}").contains("uniqueKey"));
        assertFalse(complete("${'<caret>'}").contains("uniqueKey"));
        assertFalse(complete("select <caret>").contains("uniqueKey"));
        assertFalse(complete("#{uniqueKey,jdbcType=<caret>}").contains("uniqueKey"));
    }

    public void testExistingExplicitAliasCannotBeShadowedByNewAnnotation() {
        refused("@Param(\"limit\") int id, int limit", "#{limit} #{param2}");
    }

    public void testDifferentParamAnnotationIsNotMyBatis() {
        myFixture.addClass("package foreign; public @interface Param { String value(); }");
        PsiFile x = refused("@foreign.Param(\"external\") int id, int limit", "#{param1} #{param2}");
        assertNull(resolve(x, "param1", 1));
        assertEquals(0L, warnings(x));
    }

    public void testUnsavedStatementChangesAreIncludedInRename() {
        PsiFile f = mapper("@Param(\"key\") int id");
        PsiFile x = xml("#{key}");
        assertTrue(resolve(x, "key", 1) instanceof PsiLiteralExpression);
        open(x, "key");
        edit(x, OPEN + "where a=#{key} or b=#{key} or c=#{param1}" + END);
        myFixture.getEditor().getCaretModel().moveToOffset(x.getText().indexOf("key") + 1);
        myFixture.renameElementAtCaret("code");
        assertEquals(OPEN + "where a=#{code} or b=#{code} or c=#{param1}" + END, x.getText());
        assertEquals(HEAD + "@Param(\"code\") int id); }", f.getText());
    }

    public void testSingleCollectionDoesNotSupplyListKey() {
        mapper("java.util.Collection<Person> people");
        PsiFile x = xml("#{collection} #{list} #{people}");
        assertTrue(resolve(x, "collection", 1) instanceof PsiParameter);
        assertNull(resolve(x, "list", 1));
        assertNull(resolve(x, "people", 1));
        assertEquals(0L, warnings(x));
    }
}
