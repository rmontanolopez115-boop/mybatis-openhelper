package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.psi.*;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.refactoring.BaseRefactoringProcessor;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Real PSI fixture coverage for static {@code <include><property>} consistency and
 * indexed/chained OGNL consistency across completion, resolution, checks, @Param insertion,
 * and local/alias rename, including fail-closed behavior.
 */
public class ParameterIncludePropertyAndChainedOgnlTest extends LightJavaCodeInsightFixtureTestCase {
    private static final String ADD_PARAM_ACTION = "Add MyBatis @Param annotations";

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public interface CharSequence {}");
        myFixture.addClass("package java.lang; public final class String implements CharSequence { "
                + "public int length() { return 0; } public String trim() { return this; } }");
        myFixture.addClass("package java.lang; public final class Integer {}");
        myFixture.addClass("package java.lang; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends java.lang.Iterable<E> {}");
        myFixture.addClass("package java.util; public interface Set<E> extends Collection<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> { E get(int index); }");
        myFixture.addClass("package java.util; public interface Map<K, V> { "
                + "V get(Object key); Collection<V> values(); Set<K> keySet(); }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package org.apache.ibatis.session; public class RowBounds {}");
        myFixture.addClass("package demo; import java.util.List; public class Item { "
                + "public int id; public String name; public Item parent; public List<Item> children; }");
        myFixture.addClass("package demo; import java.util.*; public class Holder { "
                + "public List<Item> items; public Map<String, Item> byKey; public Map<Integer, Item> byId; "
                + "public Item[] arr; public List<Item> getItems() { return items; } }");
        myFixture.addClass("package demo; public class Overloaded { "
                + "public Item find(int i) { return null; } public Item find(String s) { return null; } "
                + "public String find(long l) { return null; } }");
        myFixture.addClass("package demo; public class SameOverload { "
                + "public Item find(int i) { return null; } public Item find(String s) { return null; } }");
        myFixture.addClass("package demo; import java.util.List; public class Person { "
                + "public int id; public String name; public Person parent; public List<Person> children; "
                + "public int getAge() { return 0; } }");
    }

    private PsiElement resolve(PsiFile file, String token, int delta) {
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        PsiReference ref = file.findReferenceAt(pos + delta);
        return ref == null ? null : ref.resolve();
    }

    private PsiElement resolveSub(PsiFile file, String token, String sub) {
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        int inToken = token.indexOf(sub);
        assertTrue("Sub token not found: " + sub, inToken >= 0);
        PsiReference ref = file.findReferenceAt(pos + inToken + (sub.equals("'k'") || sub.equals("\"k\"") ? 1 : 0));
        return ref == null ? null : ref.resolve();
    }

    private PsiReference referenceAt(PsiFile file, String token, int delta) {
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        return file.findReferenceAt(pos + delta);
    }

    private Set<String> completeText(String fileName, String text) {
        myFixture.configureByText(fileName, text);
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new LinkedHashSet<>();
        if (items != null) {
            for (LookupElement item : items) names.add(item.getLookupString());
        }
        return names;
    }

    private Set<String> completeAtCaret(PsiFile file, String marker) {
        myFixture.configureFromExistingVirtualFile(file.getVirtualFile());
        int pos = file.getText().indexOf(marker);
        assertTrue("Marker not found: " + marker, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos);
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new LinkedHashSet<>();
        if (items != null) {
            for (LookupElement item : items) names.add(item.getLookupString());
        }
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

    private void commitEdit(PsiFile file, String content) {
        PsiDocumentManager manager = PsiDocumentManager.getInstance(getProject());
        Document doc = manager.getDocument(file);
        assertNotNull(doc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            doc.setText(content);
            manager.commitDocument(doc);
        });
    }

    private void uncommittedEdit(PsiFile file, String content) {
        PsiDocumentManager manager = PsiDocumentManager.getInstance(getProject());
        Document doc = manager.getDocument(file);
        assertNotNull(doc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> doc.setText(content));
        assertTrue("Document must stay uncommitted", manager.isUncommited(doc));
    }

    public void testStaticIncludePropertiesAddParamNestedAndRefusals() {
        PsiFile java = myFixture.addFileToProject("demo/PropAdd.java",
                "package demo; import org.apache.ibatis.annotations.Param;\n"
                        + "public interface PropAdd {\n"
                        + "  void direct(int left, int right);\n"
                        + "  void nested(int left, int right);\n"
                        + "  void bounded(int left, int right);\n"
                        + "  void sharedA(int left, int right);\n"
                        + "  void sharedB(int left, int right);\n"
                        + "  void dynValue(int left, int right);\n"
                        + "  void badName(int left, int right);\n"
                        + "  void dupProp(int left, int right);\n"
                        + "}");
        PsiFile xml = myFixture.addFileToProject("prop_add.xml",
                "<mapper namespace='demo.PropAdd'>\n"
                        + "  <sql id='inner'>WHERE ${innerCol} = #{param1} AND other = #{param2}</sql>\n"
                        + "  <sql id='outer'><include refid='inner'><property name='innerCol' value='${col}'/></include></sql>\n"
                        + "  <sql id='directFrag'>WHERE ${col} = #{param1} AND other = #{param2}</sql>\n"
                        + "  <sql id='boundedFrag'><bind name='localBound' value='param1'/>AND ${col} = #{localBound} AND other = #{param2}</sql>\n"
                        + "  <sql id='sharedFrag'>WHERE ${col} = #{param1} AND other = #{param2}</sql>\n"
                        + "  <sql id='dynTarget'>WHERE ${col} = #{param1} AND other = #{param2}</sql>\n"
                        + "  <sql id='badNameTarget'>WHERE ${col} = #{param1} AND other = #{param2}</sql>\n"
                        + "  <sql id='dupTarget'>WHERE ${col} = #{param1} AND other = #{param2}</sql>\n"
                        + "  <sql id='unusedFrag'>WHERE other = #{param1} AND x = #{param2}</sql>\n"
                        + "  <select id='direct'>SELECT * FROM t <include refid='directFrag'><property name='col' value='name'/></include></select>\n"
                        + "  <select id='nested'>SELECT * FROM t <include refid='outer'><property name='col' value='name'/></include></select>\n"
                        + "  <select id='bounded'>SELECT * FROM t <include refid='boundedFrag'><property name='col' value='name'/></include> AND localBound = #{localBound}</select>\n"
                        + "  <select id='sharedA'>SELECT * FROM t <include refid='sharedFrag'><property name='col' value='name'/></include></select>\n"
                        + "  <select id='sharedB'>SELECT * FROM t <include refid='sharedFrag'><property name='col' value='name'/></include></select>\n"
                        + "  <select id='dynValue'>SELECT * FROM t <include refid='dynTarget'><property name='col' value='${param1}'/></include></select>\n"
                        + "  <select id='badName'>SELECT * FROM t <include refid='badNameTarget'><property name='a${param1}' value='name'/></include></select>\n"
                        + "  <select id='dupProp'>SELECT * FROM t <include refid='dupTarget'><property name='col' value='name'/><property name='col' value='id'/></include></select>\n"
                        + "</mapper>");
        String xmlBefore = xml.getText();

        // Positive: direct static include property used in fragment
        openAt(java, "direct(", 2);
        myFixture.launchAction(myFixture.findSingleIntention(ADD_PARAM_ACTION));
        assertTrue(java.getText(), java.getText().contains(
                "direct(@Param(\"left\") int left, @Param(\"right\") int right)"));
        // Positive: nested static include property substitution + inherited outer property
        openAt(java, "nested(", 2);
        myFixture.launchAction(myFixture.findSingleIntention(ADD_PARAM_ACTION));
        assertTrue(java.getText(), java.getText().contains(
                "nested(@Param(\"left\") int left, @Param(\"right\") int right)"));
        // Positive: top-level <bind> in an included fragment propagates to following siblings
        openAt(java, "bounded(", 2);
        myFixture.launchAction(myFixture.findSingleIntention(ADD_PARAM_ACTION));
        assertTrue(java.getText(), java.getText().contains(
                "bounded(@Param(\"left\") int left, @Param(\"right\") int right)"));
        assertEquals(xmlBefore, xml.getText());

        // Negative: shared fragment (two methods), unresolved dynamic property value, malformed name, duplicate property
        for (String signature : new String[]{"sharedA(", "dynValue(", "badName(", "dupProp("}) {
            openAt(java, signature, 1);
            assertEmpty("Expected AddParam refusal for " + signature,
                    myFixture.filterAvailableIntentions(ADD_PARAM_ACTION));
        }
        assertEquals(xmlBefore, xml.getText());

        // Negative: unused static property declaration stays declined (fail closed)
        PsiFile javaUnused = myFixture.addFileToProject("demo/PropUnused.java",
                "package demo; import org.apache.ibatis.annotations.Param; "
                        + "public interface PropUnused { void go(int left, int right); }");
        myFixture.addFileToProject("prop_unused.xml",
                "<mapper namespace='demo.PropUnused'><sql id='p'>#{param1} #{param2}</sql>"
                        + "<select id='go'>SELECT 1 <include refid='p'><property name='k' value='v'/></include></select></mapper>");
        openAt(javaUnused, "go(", 1);
        assertEmpty(myFixture.filterAvailableIntentions(ADD_PARAM_ACTION));
        assertFalse(javaUnused.getText().contains("@Param"));

        // Negative: uncommitted sibling XML edit keeps AddParam fail closed even for a valid property include
        uncommittedEdit(xml, xml.getText().replace("other = #{param2}</sql>", "left = #{param2}</sql>"));
        openAt(java, "direct(", 2);
        assertEmpty(myFixture.filterAvailableIntentions(ADD_PARAM_ACTION));
    }

    public void testIncludePropertyCompletionReferencesDiagnosticsAndSharedIntersection() {
        myFixture.addFileToProject("demo/PropUsers.java",
                "package demo; import org.apache.ibatis.annotations.Param; "
                        + "public interface PropUsers {\n"
                        + "  void one(@Param(\"user\") Person user);\n"
                        + "  void two(@Param(\"user\") Person user);\n"
                        + "  void onlyA(@Param(\"user\") Person user);\n"
                        + "}");
        PsiFile common = myFixture.addFileToProject("props_common.xml",
                "<mapper namespace='demo.Props'>\n"
                        + "  <sql id='inner'>SELECT ${innerCol}, ${col}, ${tbl}, #{user.name}, #{user.badField} FROM base</sql>\n"
                        + "  <sql id='outer'><include refid='inner'><property name='innerCol' value='${col}'/></include></sql>\n"
                        + "  <sql id='solo'>SELECT ${col}, ${tbl} FROM base</sql>\n"
                        + "</mapper>");
        PsiFile callers = myFixture.addFileToProject("props_callers.xml",
                "<mapper namespace='demo.PropUsers'>\n"
                        + "  <select id='one'>SELECT 1 <include refid='demo.Props.outer'>"
                        + "<property name='col' value='name'/><property name='tbl' value='users'/></include></select>\n"
                        + "  <select id='two'>SELECT 1 <include refid='demo.Props.outer'>"
                        + "<property name='col' value='name'/><property name='tbl' value='users'/></include></select>\n"
                        + "  <select id='onlyA'>SELECT 1 <include refid='demo.Props.solo'>"
                        + "<property name='col' value='name'/><property name='tbl' value='users'/></include></select>\n"
                        + "</mapper>");

        // Completion inside nested fragment offers both inherited outer properties and the locally declared one
        assertContainsElements(completeAtCaret(common, "innerCol}, ${col}"), "innerCol", "col", "tbl", "user");

        // Completion inside <property value="${...}"> offers properties inherited at that include site
        assertContainsElements(completeAtCaret(common, "col}'/>"), "col", "tbl");

        // Unique single-caller fragment reference resolves to the caller's property declaration
        PsiElement soloProp = resolve(common, "solo'>SELECT ${col}", 16);
        assertTrue(soloProp instanceof XmlAttributeValue);
        assertEquals("col", ((XmlAttributeValue) soloProp).getValue());

        // Shared fragment property references are poly-variant across both callers and never resolve arbitrarily
        PsiReference colRef = referenceAt(common, "${col}, ${tbl}", 3);
        assertTrue(colRef instanceof PsiPolyVariantReference);
        assertNull(colRef.resolve());
        assertEquals(2, ((PsiPolyVariantReference) colRef).multiResolve(false).length);
        PsiReference innerColRef = referenceAt(common, "${innerCol}", 3);
        assertTrue(innerColRef instanceof PsiReference);
        PsiElement innerDecl = innerColRef.resolve();
        assertTrue(innerDecl instanceof XmlAttributeValue);
        assertEquals("innerCol", ((XmlAttributeValue) innerDecl).getValue());

        // ${outer} reference inside nested <property value> is poly-variant across both callers (one/two)
        PsiReference outerRef = referenceAt(common, "value='${col}'", 9);
        assertTrue(outerRef instanceof PsiPolyVariantReference);
        assertNull(outerRef.resolve());
        ResolveResult[] outerTargets = ((PsiPolyVariantReference) outerRef).multiResolve(false);
        assertEquals(2, outerTargets.length);
        String callersText = callers.getText();
        int oneStart = callersText.indexOf("<select id='one'>");
        int twoStart = callersText.indexOf("<select id='two'>");
        int twoEnd = callersText.indexOf("</select>", twoStart) + "</select>".length();
        assertTrue(oneStart >= 0 && twoStart > oneStart);
        Set<Integer> matchedSections = new HashSet<>();
        for (ResolveResult resolveResult : outerTargets) {
            PsiElement target = resolveResult.getElement();
            assertTrue(target instanceof XmlAttributeValue);
            assertEquals("col", ((XmlAttributeValue) target).getValue());
            assertEquals(callers, target.getContainingFile());
            int offset = target.getTextRange().getStartOffset();
            if (offset >= oneStart && offset < twoStart) matchedSections.add(1);
            else if (offset >= twoStart && offset < twoEnd) matchedSections.add(2);
        }
        assertEquals(new HashSet<>(Arrays.asList(1, 2)), matchedSections);

        // Diagnostics: validated property substitutions are silent, only the unknown bean member is flagged
        List<String> warnings = paramWarnings(common);
        assertEquals("Warnings: " + warnings, 1, warnings.size());
        assertTrue(warnings.get(0).contains("badField"));

        // Static property references resolve inside the statement text too (not treated as runtime roots)
        PsiReference userRootRef = referenceAt(common, "#{user.name}", 3);
        assertTrue(userRootRef instanceof PsiPolyVariantReference);
        assertNull(userRootRef.resolve());
        assertEquals(2, ((PsiPolyVariantReference) userRootRef).multiResolve(false).length);
        assertEquals("name", ((PsiField) resolve(common, "#{user.name}", 8)).getName());
    }

    public void testInvalidAndDynamicIncludePropertiesFailClosedEverywhere() {
        PsiFile java = myFixture.addFileToProject("demo/PropBad.java",
                "package demo; import org.apache.ibatis.annotations.Param; "
                        + "public interface PropBad { void one(@Param(\"user\") Person user); "
                        + "void two(@Param(\"user\") Person user); }");
        PsiFile frag = myFixture.addFileToProject("prop_bad_frag.xml",
                "<mapper namespace='demo.PropBadCommon'>"
                        + "<sql id='badFrag'>SELECT ${col}, #{user.id}, #{user.bad} FROM t</sql>"
                        + "<sql id='dupFrag'>SELECT ${col}, #{user.id} FROM t</sql>"
                        + "</mapper>");
        myFixture.addFileToProject("prop_bad_dup.xml",
                "<mapper namespace='demo.PropBadCommon'><sql id='dupFrag'>SELECT 1</sql></mapper>");
        PsiFile callers = myFixture.addFileToProject("prop_bad_callers.xml",
                "<mapper namespace='demo.PropBad'>"
                        + "<select id='one'>SELECT 1 <include refid='demo.PropBadCommon.badFrag'>"
                        + "<property name='col' value='${dynamic}'/></include></select>"
                        + "<select id='two'>SELECT 1 <include refid='demo.PropBadCommon.dupFrag'>"
                        + "<property name='col' value='name'/></include></select>"
                        + "</mapper>");

        // Dynamic/unresolved property value: no completion, no reference, no false-positive warning
        PsiElement colLeaf = frag.findElementAt(frag.getText().indexOf("${col}") + 3);
        ParameterModel.Scope badScope = ParameterModel.scopeAt(colLeaf);
        assertNotNull(badScope);
        assertFalse("Unresolved property substitution must fail closed", badScope.allCallersKnown());
        assertNull(resolve(frag, "${col}", 3));
        assertEmpty(paramWarnings(frag));
        assertFalse(completeAtCaret(frag, "${col}").contains("col"));
        assertFalse(completeAtCaret(callers, "value='${dynamic}'").contains("col"));

        // Duplicate <sql> fragment with static property: also fail closed
        PsiElement dupLeaf = frag.findElementAt(frag.getText().indexOf("dupFrag'>SELECT ${col}") + "dupFrag'>SELECT ${".length());
        ParameterModel.Scope dupScope = ParameterModel.scopeAt(dupLeaf);
        assertNotNull(dupScope);
        assertFalse(dupScope.allCallersKnown());

        // AddParam and @Param rename refuse in the presence of unresolved/dynamic include properties
        openAt(java, "one(", 1);
        assertEmpty(myFixture.filterAvailableIntentions(ADD_PARAM_ACTION));
        PsiMethod one = ((PsiJavaFile) java).getClasses()[0].findMethodsByName("one", false)[0];
        assertFalse(ParameterEdits.safe(one, ParameterModel.forMethod(one), "account"));
        openAt(java, "one(@Param(\"user\")", 14);
        try {
            myFixture.renameElementAtCaret("account");
            fail("Expected rename refusal for unresolved property include");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("Unsafe MyBatis alias"));
        }
        assertTrue(frag.getText().contains("${col}"));
        assertTrue(callers.getText().contains("${dynamic}"));
    }

    public void testIndexedChainedOgnlCompletionReferencesDiagnosticsAndGuards() {
        myFixture.addFileToProject("demo/ChainIndex.java",
                "package demo; import org.apache.ibatis.annotations.Param; import java.util.*;\n"
                        + "public interface ChainIndex {\n"
                        + "  void find(@Param(\"holder\") Holder holder, @Param(\"byName\") Map<String, Item> byName,\n"
                        + "            @Param(\"byId\") Map<Integer, Item> byId, @Param(\"list\") List<Item> list,\n"
                        + "            @Param(\"idx\") int idx, @Param(\"key\") String key,\n"
                        + "            @Param(\"ov\") Overloaded ov, @Param(\"ov2\") SameOverload ov2);\n"
                        + "}");

        // Positive completion: bean.items[0].name, map['k'].x, list.get(0).x, numeric Integer map key
        assertContainsElements(completeText("ci_c1.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>#{holder.items[0].<caret>}</select></mapper>"),
                "id", "name", "parent");
        assertContainsElements(completeText("ci_c2.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>${holder.items[0].<caret>}</select></mapper>"),
                "id", "name", "parent");
        assertContainsElements(completeText("ci_c3.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>${byName['k'].<caret>}</select></mapper>"),
                "id", "name", "parent");
        assertContainsElements(completeText("ci_c4.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>${list.get(0).<caret>}</select></mapper>"),
                "id", "name", "parent");
        assertContainsElements(completeText("ci_c5.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>#{byId[0].<caret>}</select></mapper>"),
                "id", "name", "parent");
        assertContainsElements(completeText("ci_c6.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>${byId[0].<caret>}</select></mapper>"),
                "id", "name", "parent");
        assertContainsElements(completeText("ci_c7.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>${byName[key].<caret>}</select></mapper>"),
                "id", "name", "parent");

        // Negative completion: string key on Integer-keyed map, bracket string on List/Array, arity mismatch, overloads
        assertFalse(completeText("ci_n1.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>${byId['k'].<caret>}</select></mapper>").contains("name"));
        assertFalse(completeText("ci_n2.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>#{byId[key].<caret>}</select></mapper>").contains("name"));
        assertFalse(completeText("ci_n3.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>${list['k'].<caret>}</select></mapper>").contains("name"));
        assertFalse(completeText("ci_n4.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>${holder.arr['k'].<caret>}</select></mapper>").contains("name"));
        assertFalse(completeText("ci_n5.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>${list.get().<caret>}</select></mapper>").contains("name"));
        assertFalse(completeText("ci_n6.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>${list.get(0,1).<caret>}</select></mapper>").contains("name"));
        assertFalse(completeText("ci_n7.xml",
                "<mapper namespace='demo.ChainIndex'><select id='find'>${ov.find(0).<caret>}</select></mapper>").contains("name"));

        PsiFile xml = myFixture.addFileToProject("ci_refs.xml",
                "<mapper namespace='demo.ChainIndex'>\n"
                        + "  <select id='find'>\n"
                        + "    <bind name='first' value='holder.items[0]'/>\n"
                        + "    <bind name='mapped' value=\"byName['k']\"/>\n"
                        + "    <if test=\"holder.items[0].name != null and holder.items[idx].name != null and byName['k'].name != null and list.get(0).name != null and mapped.name != null and first.parent.name != null\">\n"
                        + "      SELECT #{holder.items[0].name}, #{byName[k].name}, #{byId[0].name}, #{list[0].name}\n"
                        + "      , ${holder.items[0].name}, ${holder.items[idx].name}, ${byName['k'].name}, ${list.get(0).name}\n"
                        + "      , #{holder.items[0].badItemProp}, ${byName['k'].badMapProp}, ${list.get(0).badListProp}\n"
                        + "      , #{byId[key].ignoredIntKey}, ${byId['k'].ignoredOgnlIntKey}\n"
                        + "      , ${list['k'].ignoredListStrKey}, ${holder.arr['k'].ignoredArrKey}\n"
                        + "      , ${list.get().ignoredArity}, ${list.get(0,1).ignoredArity2}, ${ov.find(0).ignoredOverload}\n"
                        + "    </if>\n"
                        + "  </select>\n"
                        + "</mapper>");

        assertTrue(resolveSub(xml, "${holder.items[0].name}", "holder") instanceof PsiLiteralExpression);
        assertEquals("name", ((PsiField) resolveSub(xml, "${holder.items[0].name}", "name")).getName());
        assertEquals("getItems", ((PsiMethod) resolveSub(xml, "${holder.items[0].name}", "items")).getName());
        assertTrue(resolveSub(xml, "${holder.items[idx].name}", "idx") instanceof PsiLiteralExpression);
        assertEquals("name", ((PsiField) resolveSub(xml, "${holder.items[idx].name}", "name")).getName());
        assertEquals("name", ((PsiField) resolveSub(xml, "${byName['k'].name}", "name")).getName());
        assertNull("String literal map key must never resolve as a parameter", resolveSub(xml, "${byName['k'].name}", "'k'"));
        assertEquals("get", ((PsiMethod) resolveSub(xml, "${list.get(0).name}", "get")).getName());
        assertEquals("name", ((PsiField) resolveSub(xml, "${list.get(0).name}", "name")).getName());
        assertTrue(resolveSub(xml, "list.get(0).name", "list") instanceof PsiLiteralExpression);
        assertNull("Arity-mismatched call must not resolve", resolve(xml, "${list.get().ignoredArity}", 15));
        assertNull("Overloaded call must not resolve to an arbitrary method", resolve(xml, "${ov.find(0).ignoredOverload}", 7));
        // Bind expression `byName['k']` infers Item; `first.parent.name` resolves through bind
        assertEquals("name", ((PsiField) resolve(xml, "first.parent.name", 13)).getName());

        List<String> warnings = paramWarnings(xml);
        assertEquals("Warnings: " + warnings, 3, warnings.size());
        assertTrue(warnings.get(0).contains("badItemProp"));
        assertTrue(warnings.get(1).contains("badMapProp"));
        assertTrue(warnings.get(2).contains("badListProp"));
    }

    public void testIndexedAndChainedAliasRenameConsistencyAndCaptureRefusal() {
        PsiFile java = myFixture.addFileToProject("demo/ChainRename.java",
                "package demo; import org.apache.ibatis.annotations.Param; import java.util.*;\n"
                        + "public interface ChainRename {\n"
                        + "  void query(@Param(\"holder\") Holder holder, @Param(\"byName\") Map<String, Item> byName,\n"
                        + "            @Param(\"list\") List<Item> list, @Param(\"idx\") int idx);\n"
                        + "}");
        PsiFile xml = myFixture.addFileToProject("ci_rename.xml",
                "<mapper namespace='demo.ChainRename'>\n"
                        + "  <select id='query'>\n"
                        + "    <bind name='first' value='holder.items[0]'/>\n"
                        + "    <if test=\"holder.items[idx].name != null and byName['k'].name != null and first.name != null\">\n"
                        + "      SELECT #{holder.items[0].name}, #{byName[k].name}, #{list[0].name}\n"
                        + "      , ${holder.items[idx].name}, ${byName['k'].name}, ${list.get(0).name}\n"
                        + "    </if>\n"
                        + "  </select>\n"
                        + "</mapper>");

        // Rename the indexed bean root across bind, OGNL, placeholder and indexed expressions
        openAt(java, "@Param(\"holder\")", 8);
        myFixture.renameElementAtCaret("bean");
        assertTrue(java.getText(), java.getText().contains("@Param(\"bean\") Holder holder"));
        assertTrue(xml.getText(), xml.getText().contains("<bind name='first' value='bean.items[0]'/>"));
        assertTrue(xml.getText(), xml.getText().contains("bean.items[idx].name != null"));
        assertTrue(xml.getText(), xml.getText().contains("#{bean.items[0].name}"));
        assertTrue(xml.getText(), xml.getText().contains("${bean.items[idx].name}"));

        // Rename the map root: literal key forms stay untouched
        openAt(java, "@Param(\"byName\")", 8);
        myFixture.renameElementAtCaret("named");
        assertTrue(xml.getText(), xml.getText().contains("named['k'].name != null"));
        assertTrue(xml.getText(), xml.getText().contains("#{named[k].name}"));
        assertTrue(xml.getText(), xml.getText().contains("${named['k'].name}"));

        // Rename the int index parameter used inside OGNL brackets (but never inside literal map keys)
        openAt(java, "@Param(\"idx\")", 8);
        myFixture.renameElementAtCaret("position");
        assertTrue(xml.getText(), xml.getText().contains("bean.items[position].name != null"));
        assertTrue(xml.getText(), xml.getText().contains("${bean.items[position].name}"));
        assertTrue(xml.getText(), xml.getText().contains("#{named[k].name}"));
        assertTrue(xml.getText(), xml.getText().contains("${named['k'].name}"));

        // Conflict: alias rename to a bind-local name must be refused atomically
        String javaBefore = java.getText();
        String xmlBefore = xml.getText();
        openAt(java, "@Param(\"bean\")", 8);
        try {
            myFixture.renameElementAtCaret("first");
            fail("Expected refusal when alias destination collides with local bind");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("Unsafe MyBatis alias"));
        }
        assertEquals(javaBefore, java.getText());
        assertEquals(xmlBefore, xml.getText());
    }

    public void testUncommittedEditDynamicIncludeAndAmbiguityFailClosedForPropertiesAndIndexed() {
        PsiFile java = myFixture.addFileToProject("demo/LiveIdx.java",
                "package demo; import org.apache.ibatis.annotations.Param; import java.util.List;\n"
                        + "public interface LiveIdx {\n"
                        + "  void one(@Param(\"items\") List<Item> items);\n"
                        + "  void two(@Param(\"items\") List<Item> items);\n"
                        + "  void add(int left, int right);\n"
                        + "}");
        PsiFile frag = myFixture.addFileToProject("live_idx_frag.xml",
                "<mapper namespace='demo.LiveIdxCommon'>\n"
                        + "  <sql id='indexed'>SELECT ${col}, #{items[0].name}, #{items[0].badFragProp}</sql>\n"
                        + "  <sql id='propertyAdd'>SELECT ${col}, #{param1}, #{param2}</sql>\n"
                        + "</mapper>");
        PsiFile callers = myFixture.addFileToProject("live_idx_callers.xml",
                "<mapper namespace='demo.LiveIdx'>\n"
                        + "  <select id='one'>SELECT 1 <include refid='demo.LiveIdxCommon.indexed'><property name='col' value='name'/></include></select>\n"
                        + "  <select id='two'>SELECT 1 <include refid='demo.LiveIdxCommon.indexed'><property name='col' value='id'/></include></select>\n"
                        + "  <select id='add'>SELECT 1 <include refid='demo.LiveIdxCommon.propertyAdd'><property name='col' value='name'/></include></select>\n"
                        + "</mapper>");

        // Sanity: indexed reference/warning and AddParam are available before edits
        assertEquals("name", ((PsiField) resolve(frag, "#{items[0].name}", 11)).getName());
        List<String> initialWarnings = paramWarnings(frag);
        assertEquals("Warnings: " + initialWarnings, 1, initialWarnings.size());
        assertTrue(initialWarnings.get(0).contains("badFragProp"));
        openAt(java, "add(", 1);
        assertNotNull(myFixture.findSingleIntention(ADD_PARAM_ACTION));

        // Uncommitted edit in a sibling caller must fail closed for references, diagnostics, completion scope and AddParam
        uncommittedEdit(callers, callers.getText().replace("value='id'", "value='code'"));
        PsiElement indexedLeaf = frag.findElementAt(frag.getText().indexOf("#{items[0].name}") + 3);
        ParameterModel.Scope uncommittedScope = ParameterModel.scopeAt(indexedLeaf);
        assertNotNull(uncommittedScope);
        assertFalse("Uncommitted sibling XML must fail closed", uncommittedScope.allCallersKnown());
        assertNull(resolve(frag, "#{items[0].name}", 3));
        PsiElement addLeaf = java.findElementAt(java.getText().indexOf("add(") + 2);
        assertFalse("Uncommitted sibling XML must refuse AddParam",
                new AddParamIntention().isAvailable(getProject(), myFixture.getEditor(), addLeaf));
        PsiMethod oneMethod = ((PsiJavaFile) java).getClasses()[0].findMethodsByName("one", false)[0];
        assertFalse("Uncommitted sibling XML must refuse @Param rename",
                ParameterEdits.safe(oneMethod, ParameterModel.forMethod(oneMethod), "rows"));

        // Commit: scope recovers and then a dynamic <include refid="${...}"/> anywhere fails closed again
        PsiDocumentManager.getInstance(getProject()).commitAllDocuments();
        PsiReference recoveredRef = referenceAt(frag, "#{items[0].name}", 3);
        assertTrue("Recovered shared root reference must be poly-variant",
                recoveredRef instanceof PsiPolyVariantReference);
        assertEquals(2, ((PsiPolyVariantReference) recoveredRef).multiResolve(false).length);
        assertEquals(1, paramWarnings(frag).size());
        commitEdit(callers,
                "<mapper namespace='demo.LiveIdx'>\n"
                        + "  <select id='one'>SELECT 1 <include refid='demo.LiveIdxCommon.indexed'><property name='col' value='name'/></include></select>\n"
                        + "  <select id='two'>SELECT 1 <include refid='demo.LiveIdxCommon.indexed'><property name='col' value='id'/></include></select>\n"
                        + "  <select id='add'>SELECT 1 <include refid='demo.LiveIdxCommon.propertyAdd'><property name='col' value='name'/></include></select>\n"
                        + "  <select id='dynamic'><include refid='${items}'/></select>\n"
                        + "</mapper>");
        assertNull(resolve(frag, "#{items[0].name}", 3));
        assertEmpty(paramWarnings(frag));
        openAt(java, "add(", 1);
        assertEmpty(myFixture.filterAvailableIntentions(ADD_PARAM_ACTION));
        PsiMethod twoMethod = ((PsiJavaFile) java).getClasses()[0].findMethodsByName("two", false)[0];
        assertFalse(ParameterEdits.safe(twoMethod, ParameterModel.forMethod(twoMethod), "rows"));
    }
}
