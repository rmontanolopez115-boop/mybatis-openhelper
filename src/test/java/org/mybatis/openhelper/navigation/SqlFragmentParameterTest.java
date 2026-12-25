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

public class SqlFragmentParameterTest extends LightJavaCodeInsightFixtureTestCase {
    private static final String ADD_PARAM_ACTION = "Add MyBatis @Param annotations";

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String { public int length(){return 0;} }");
        myFixture.addClass("package java.lang; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends java.lang.Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package java.util; public interface Map<K, V> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package org.apache.ibatis.session; public class RowBounds {}");
        myFixture.addClass("package org.apache.ibatis.session; public interface ResultHandler {}");
        myFixture.addClass("package com.baomidou.mybatisplus.core.conditions; public abstract class Wrapper<T> {}");
        myFixture.addClass("package com.baomidou.mybatisplus.core.conditions.query; "
                + "import com.baomidou.mybatisplus.core.conditions.Wrapper; public class QueryWrapper<T> extends Wrapper<T> {}");
        myFixture.addClass("package com.baomidou.mybatisplus.core.toolkit; public interface Constants { String WRAPPER = \"ew\"; }");
        myFixture.addClass("package demo; import java.util.List; public class Person { "
                + "public int id; public String name; public Person parent; public List<Person> children; "
                + "public int getAge() { return 0; } }");
        myFixture.addClass("package demo; public class Order { public long orderId; public String title; }");
    }

    private PsiElement resolve(PsiFile file, String token, int delta) {
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        PsiReference ref = file.findReferenceAt(pos + delta);
        return ref == null ? null : ref.resolve();
    }

    private PsiReference referenceAt(PsiFile file, String token, int delta) {
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        return file.findReferenceAt(pos + delta);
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

    private Set<String> completeText(String fileName, String text) {
        myFixture.configureByText(fileName, text);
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

    public void testSameFileShortNameIncludeCompletionReferencesAndChecks() {
        myFixture.addFileToProject("demo/Users.java",
                "package demo; import org.apache.ibatis.annotations.Param; "
                        + "public interface Users { void find(@Param(\"user\") Person p, @Param(\"minAge\") int minAge); }");

        PsiFile xml = myFixture.addFileToProject("users.xml",
                "<mapper namespace='demo.Users'>\n"
                        + "  <sql id='whereUser'>\n"
                        + "    <if test='user != null and user.age &gt; minAge'>\n"
                        + "      AND id = #{user.id} AND name = ${user.name}\n"
                        + "    </if>\n"
                        + "  </sql>\n"
                        + "  <select id='find'>SELECT * FROM users WHERE 1=1 <include refid='whereUser'/></select>\n"
                        + "</mapper>");

        assertTrue(resolve(xml, "user != null", 1) instanceof PsiLiteralExpression);
        assertEquals("getAge", ((PsiMethod) resolve(xml, "user.age", 6)).getName());
        assertTrue(resolve(xml, "&gt; minAge", 6) instanceof PsiLiteralExpression);
        assertTrue(resolve(xml, "#{user.id}", 3) instanceof PsiLiteralExpression);
        assertEquals("id", ((PsiField) resolve(xml, "#{user.id}", 8)).getName());
        assertEquals("name", ((PsiField) resolve(xml, "${user.name}", 8)).getName());
        assertEmpty(paramWarnings(xml));

        // Completion inside same-file <sql> for #{...}, dotted bean, placeholder options, ${...}, and if/@test
        assertContainsElements(completeText("comp1.xml",
                "<mapper namespace='demo.Users'>"
                        + "<sql id='c1'>#{<caret>}</sql>"
                        + "<select id='find'><include refid='c1'/></select>"
                        + "</mapper>"), "user", "minAge", "param1", "param2");
        assertContainsElements(completeText("comp2.xml",
                "<mapper namespace='demo.Users'>"
                        + "<sql id='c2'>#{user.<caret>}</sql>"
                        + "<select id='find'><include refid='c2'/></select>"
                        + "</mapper>"), "id", "name", "parent", "age");
        assertContainsElements(completeText("comp3.xml",
                "<mapper namespace='demo.Users'>"
                        + "<sql id='c3'>#{user.id, <caret>}</sql>"
                        + "<select id='find'><include refid='c3'/></select>"
                        + "</mapper>"), "jdbcType=", "mode=");
        assertContainsElements(completeText("comp4.xml",
                "<mapper namespace='demo.Users'>"
                        + "<sql id='c4'><if test='user.<caret>'/>${user.name}</sql>"
                        + "<select id='find'><include refid='c4'/></select>"
                        + "</mapper>"), "id", "name", "parent", "age");

        // Conservative diagnostics inside same-file <sql>
        PsiFile bad = myFixture.addFileToProject("users_bad.xml",
                "<mapper namespace='demo.Users'>\n"
                        + "  <sql id='badWhere'>\n"
                        + "    <if test='ghost != null and user.noSuchProp != null'>#{missingRoot}</if>\n"
                        + "  </sql>\n"
                        + "  <select id='find'><include refid='badWhere'/></select>\n"
                        + "</mapper>");
        List<String> warnings = paramWarnings(bad);
        assertEquals("Warnings: " + warnings, 3, warnings.size());
        assertTrue(warnings.get(0).contains("ghost"));
        assertTrue(warnings.get(1).contains("noSuchProp"));
        assertTrue(warnings.get(2).contains("missingRoot"));
    }

    public void testCrossFileShortNameAndQualifiedCrossNamespaceIncludes() {
        myFixture.addFileToProject("demo/Users.java",
                "package demo; import org.apache.ibatis.annotations.Param; "
                        + "public interface Users { void find(@Param(\"user\") Person p, @Param(\"status\") String status); }");

        // Same-namespace cross-file short name
        PsiFile siblingFrag = myFixture.addFileToProject("users_frags.xml",
                "<mapper namespace='demo.Users'>\n"
                        + "  <sql id='sameNsFrag'>AND status = #{status} AND ghost = #{badShort}</sql>\n"
                        + "</mapper>");

        // Cross-namespace qualified name (demo.Common has NO Java interface)
        PsiFile commonFrag = myFixture.addFileToProject("common_frags.xml",
                "<mapper namespace='demo.Common'>\n"
                        + "  <sql id='qualifiedFrag'>\n"
                        + "    <if test='user != null'>AND parent_id = #{user.parent.id} AND x = #{user.nope}</if>\n"
                        + "  </sql>\n"
                        + "</mapper>");

        myFixture.addFileToProject("users_main.xml",
                "<mapper namespace='demo.Users'>\n"
                        + "  <select id='find'>\n"
                        + "    SELECT * FROM users WHERE 1=1\n"
                        + "    <include refid='sameNsFrag'/>\n"
                        + "    <include refid='demo.Common.qualifiedFrag'/>\n"
                        + "  </select>\n"
                        + "</mapper>");

        // Verify references in both cross-file fragments
        assertTrue(resolve(siblingFrag, "#{status}", 3) instanceof PsiLiteralExpression);
        assertTrue(resolve(commonFrag, "user != null", 1) instanceof PsiLiteralExpression);
        assertEquals("parent", ((PsiField) resolve(commonFrag, "user.parent.id", 6)).getName());
        assertEquals("id", ((PsiField) resolve(commonFrag, "user.parent.id", 13)).getName());

        // Verify conservative warnings in both cross-file fragments
        List<String> shortWarnings = paramWarnings(siblingFrag);
        assertEquals("Short-name cross-file warnings: " + shortWarnings, 1, shortWarnings.size());
        assertTrue(shortWarnings.get(0).contains("badShort"));

        List<String> qualWarnings = paramWarnings(commonFrag);
        assertEquals("Qualified cross-namespace warnings: " + qualWarnings, 1, qualWarnings.size());
        assertTrue(qualWarnings.get(0).contains("nope"));

        // Verify completion in cross-namespace fragment
        PsiFile compCommon = myFixture.addFileToProject("common_comp.xml",
                "<mapper namespace='demo.Common'>\n"
                        + "  <sql id='compFrag'>#{user.}</sql>\n"
                        + "</mapper>");
        myFixture.addFileToProject("users_comp_caller.xml",
                "<mapper namespace='demo.Users'>\n"
                        + "  <select id='find'><include refid='demo.Common.compFrag'/></select>\n"
                        + "</mapper>");
        assertContainsElements(completeAtCaret(compCommon, "}</sql>"), "id", "name", "parent", "age");
    }

    public void testStaticNestingAndForeachBindVisibilityBothDirections() {
        myFixture.addFileToProject("demo/Users.java",
                "package demo; import org.apache.ibatis.annotations.Param; "
                        + "public interface Users { void find(@Param(\"user\") Person p); }");

        PsiFile common = myFixture.addFileToProject("common_nested.xml",
                "<mapper namespace='demo.Common'>\n"
                        + "  <sql id='prepBind'>\n"
                        + "    <bind name='boss' value='user.parent'/>\n"
                        + "    <if test='user != null'><bind name='maybeNote' value='user.name'/></if>\n"
                        + "  </sql>\n"
                        + "  <sql id='outer'>\n"
                        + "    <bind name='kidName' value='kid.name'/>\n"
                        + "    <include refid='inner'/>\n"
                        + "  </sql>\n"
                        + "  <sql id='inner'>\n"
                        + "    <if test='boss != null and kidName != null and kid.age &gt; 0'>\n"
                        + "      #{boss.id} #{kidName} #{kid.name} #{kIdx} #{user.id} #{kid.badField}\n"
                        + "    </if>\n"
                        + "  </sql>\n"
                        + "</mapper>");

        PsiFile users = myFixture.addFileToProject("users_nested.xml",
                "<mapper namespace='demo.Users'>\n"
                        + "  <select id='find'>\n"
                        + "    #{bossTooEarly}\n"
                        + "    <include refid='demo.Common.prepBind'/>\n"
                        + "    AND boss_name = #{boss.name} AND note = #{maybeNote}\n"
                        + "    <foreach collection='user.children' item='kid' index='kIdx'>\n"
                        + "      <include refid='demo.Common.outer'/>\n"
                        + "    </foreach>\n"
                        + "  </select>\n"
                        + "</mapper>");

        // Fragment -> caller: <bind name='boss'> in prepBind is visible after <include refid='prepBind'/>
        assertTrue(resolve(users, "#{boss.name}", 3) instanceof XmlAttributeValue);
        assertEquals("name", ((PsiField) resolve(users, "#{boss.name}", 8)).getName());
        // Before <include refid='prepBind'/>, bossTooEarly is flagged; conditional maybeNote after include is NOT flagged.
        List<String> stmtWarnings = paramWarnings(users);
        assertEquals("Statement warnings: " + stmtWarnings, 1, stmtWarnings.size());
        assertTrue(stmtWarnings.get(0).contains("bossTooEarly"));

        // Caller -> nested outer -> inner: boss (from prepBind), kid/kIdx (from foreach), kidName (from outer), user (from method)
        assertTrue(resolve(common, "#{boss.id}", 3) instanceof XmlAttributeValue);
        assertEquals("id", ((PsiField) resolve(common, "#{boss.id}", 8)).getName());
        assertTrue(resolve(common, "#{kidName}", 3) instanceof XmlAttributeValue);
        assertTrue(resolve(common, "#{kid.name}", 3) instanceof XmlAttributeValue);
        assertEquals("name", ((PsiField) resolve(common, "#{kid.name}", 7)).getName());
        assertTrue(resolve(common, "#{kIdx}", 3) instanceof XmlAttributeValue);
        assertTrue(resolve(common, "#{user.id}", 3) instanceof PsiLiteralExpression);

        // Only #{kid.badField} should warn in common_nested.xml
        List<String> fragWarnings = paramWarnings(common);
        assertEquals("Nested fragment warnings: " + fragWarnings, 1, fragWarnings.size());
        assertTrue(fragWarnings.get(0).contains("badField"));
    }

    public void testCycleTruncationTerminatesSafelyAndFailsClosed() {
        PsiFile java = myFixture.addFileToProject("demo/Users.java",
                "package demo; import org.apache.ibatis.annotations.Param; "
                        + "public interface Users { void find(@Param(\"user\") Person p); }");
        PsiFile xml = myFixture.addFileToProject("cyclic.xml",
                "<mapper namespace='demo.Users'>\n"
                        + "  <sql id='cycA'><include refid='cycB'/> #{user.id} #{ghostInCycle}</sql>\n"
                        + "  <sql id='cycB'><include refid='cycA'/> #{user.name}</sql>\n"
                        + "  <sql id='deadX'><include refid='deadY'/> #{nobody}</sql>\n"
                        + "  <sql id='deadY'><include refid='deadX'/></sql>\n"
                        + "  <select id='find'><include refid='cycA'/> #{user.id}</select>\n"
                        + "</mapper>");

        // Must terminate without stack overflow and emit zero false-positive warnings on cyclic fragments/statements
        assertEmpty(paramWarnings(xml));
        assertNull(resolve(xml, "#{nobody}", 3));

        // Rename across cyclic include must be refused completely
        openAt(java, "\"user\"", 2);
        try {
            myFixture.renameElementAtCaret("account");
            fail("Expected rename conflict on cyclic <include>");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis alias"));
        }
        assertTrue(java.getText().contains("@Param(\"user\")"));
        assertTrue(xml.getText().contains("#{user.id}"));
    }

    public void testSharedFragmentIntersectionCompletionPolyRefsNoFalsePositivesAndNoRename() {
        PsiFile java = myFixture.addFileToProject("demo/Users.java",
                "package demo; import org.apache.ibatis.annotations.Param; import java.util.Map; "
                        + "public interface Users {\n"
                        + "  void find(@Param(\"user\") Person p, @Param(\"onlyFind\") int a);\n"
                        + "  void count(@Param(\"user\") Person p, @Param(\"onlyCount\") int b);\n"
                        + "  void mapQuery(@Param(\"user\") Map<String, Object> m);\n"
                        + "}");

        PsiFile shared = myFixture.addFileToProject("shared.xml",
                "<mapper namespace='demo.Common'>\n"
                        + "  <sql id='sharedFilter'>\n"
                        + "    <if test='onlyFind != null'>#{onlyFind}</if>\n"
                        + "    <if test='onlyCount != null'>#{onlyCount}</if>\n"
                        + "    AND id = #{user.id}\n"
                        + "    <foreach collection='user.children' item='row'>#{row.id}</foreach>\n"
                        + "  </sql>\n"
                        + "  <sql id='mixedTypeFilter'>#{user.dynamicKey}</sql>\n"
                        + "  <sql id='sharedComp'>#{}</sql>\n"
                        + "</mapper>");

        PsiFile usersXml = myFixture.addFileToProject("users_shared.xml",
                "<mapper namespace='demo.Users'>\n"
                        + "  <select id='find'><include refid='demo.Common.sharedFilter'/><include refid='demo.Common.mixedTypeFilter'/><include refid='demo.Common.sharedComp'/></select>\n"
                        + "  <select id='count'><include refid='demo.Common.sharedFilter'/><include refid='demo.Common.sharedComp'/></select>\n"
                        + "  <select id='mapQuery'><include refid='demo.Common.mixedTypeFilter'/></select>\n"
                        + "</mapper>");

        // Trusted completion offers ONLY common bindings ('user', 'param1'), NOT method-specific 'onlyFind'/'onlyCount'
        myFixture.configureFromExistingVirtualFile(shared.getVirtualFile());
        int compPos = shared.getText().indexOf("sharedComp'>#{") + "sharedComp'>#{".length();
        myFixture.getEditor().getCaretModel().moveToOffset(compPos);
        LookupElement[] compItems = myFixture.completeBasic();
        Set<String> choices = new LinkedHashSet<>();
        if (compItems != null) {
            for (LookupElement item : compItems) choices.add(item.getLookupString());
        }
        assertContainsElements(choices, "user", "param1");
        assertFalse(choices.contains("onlyFind"));
        assertFalse(choices.contains("onlyCount"));

        // Dotted property completion inside shared fragment succeeds when all callers agree on Person type
        PsiFile sharedPropComp = myFixture.addFileToProject("shared_prop_comp.xml",
                "<mapper namespace='demo.Common'><sql id='sharedProp'>#{user.}</sql></mapper>");
        PsiFile propCallers = myFixture.addFileToProject("users_prop_callers.xml",
                "<mapper namespace='demo.Users'>"
                        + "<select id='find'><include refid='demo.Common.sharedProp'/></select>"
                        + "<select id='count'><include refid='demo.Common.sharedProp'/></select>"
                        + "</mapper>");
        assertContainsElements(completeAtCaret(sharedPropComp, "}</sql>"), "id", "name", "parent", "age");
        assertTrue(propCallers.getText().contains("sharedProp"));

        // Poly-variant reference on shared root 'user': resolve()==null, multiResolve() lists both @Param literals; '.id' resolves uniquely to Person.id
        PsiReference userRef = referenceAt(shared, "#{user.id}", 3);
        assertTrue(userRef instanceof PsiPolyVariantReference);
        assertNull("Shared fragment @Param reference must not resolve to a single method", userRef.resolve());
        assertEquals(2, ((PsiPolyVariantReference) userRef).multiResolve(false).length);
        assertEquals("id", ((PsiField) resolve(shared, "#{user.id}", 8)).getName());

        // Zero false positives on caller-specific bindings ('onlyFind', 'onlyCount') and Map mixed-type property ('dynamicKey')
        assertEmpty(paramWarnings(shared));

        // Renaming @Param("user") on 'find' must be REFUSED because sharedFilter is also called by 'count'
        openAt(java, "find(@Param(\"user\")", 14);
        try {
            myFixture.renameElementAtCaret("account");
            fail("Expected rename refusal on shared <sql> fragment");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis alias"));
        }
        assertTrue(shared.getText().contains("#{user.id}"));

        // Renaming local foreach item='row' inside shared fragment must ALSO be refused (no mis-edit of shared fragment)
        openAt(shared, "item='row'", 6);
        try {
            myFixture.renameElementAtCaret("item2");
            fail("Expected local alias rename refusal inside shared <sql> fragment");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis local alias"));
        }
        assertTrue(shared.getText().contains("item='row'"));
        assertTrue(usersXml.getText().contains("demo.Common.sharedFilter"));
    }

    public void testDynamicRefidIncludePropertyAmbiguityAndUnknownCallersFailClosed() {
        PsiFile java = myFixture.addFileToProject("demo/Users.java",
                "package demo; import org.apache.ibatis.annotations.Param; "
                        + "public interface Users {\n"
                        + "  void findWithProp(@Param(\"user\") Person p);\n"
                        + "  void findWithDup(@Param(\"user\") Person p);\n"
                        + "  void findWithStatic(@Param(\"user\") Person p);\n"
                        + "  void findWithDyn(@Param(\"user\") Person p, @Param(\"dyn\") String dyn);\n"
                        + "  void overloaded(@Param(\"user\") Person p);\n"
                        + "  void overloaded();\n"
                        + "}");

        PsiFile frags = myFixture.addFileToProject("edge_frags.xml",
                "<mapper namespace='demo.Edge'>\n"
                        + "  <sql id='orphan'>#{unknownOrphan}</sql>\n"
                        + "  <sql id='fromOverload'>#{unknownFromOverload}</sql>\n"
                        + "  <sql id='propFrag'>WHERE ${col} = #{user.id} AND #{unknownProp}</sql>\n"
                        + "  <sql id='dupFrag'>#{user.id} #{unknownDup}</sql>\n"
                        + "  <sql id='staticVictim'>#{user.id} #{unknownVictim}</sql>\n"
                        + "</mapper>");

        myFixture.addFileToProject("edge_dup.xml",
                "<mapper namespace='demo.Edge'>\n"
                        + "  <sql id='dupFrag'>#{user.name} #{unknownDup2}</sql>\n"
                        + "</mapper>");

        PsiFile callers = myFixture.addFileToProject("edge_callers.xml",
                "<mapper namespace='demo.Users'>\n"
                        + "  <select id='overloaded'><include refid='demo.Edge.fromOverload'/></select>\n"
                        + "  <select id='findWithProp'><include refid='demo.Edge.propFrag'><property name='col' value='id'/></include>#{fromProp}</select>\n"
                        + "  <select id='findWithDup'><include refid='demo.Edge.dupFrag'/>#{fromDup}</select>\n"
                        + "  <select id='findWithStatic'><include refid='demo.Edge.staticVictim'/></select>\n"
                        + "  <select id='findWithDyn'><include refid='${dyn}'/>#{fromDyn}</select>\n"
                        + "</mapper>");

        // Zero false positives across all untrusted / dynamic / property / ambiguous / orphan fragments and callers
        assertEmpty(paramWarnings(frags));
        assertEmpty(paramWarnings(callers));

        // No untrusted references for orphan, overloaded, property-bearing, duplicate, or dynamically shadowed fragments
        assertNull(resolve(frags, "#{unknownOrphan}", 3));
        assertNull(resolve(frags, "#{user.id} AND #{unknownProp}", 3));
        assertNull(resolve(frags, "#{user.id} #{unknownDup}", 3));

        // Rename refused for property-bearing include, duplicate <sql>, dynamic <include>, AND static fragment when project has dynamic <include>
        for (String methodSig : new String[]{"findWithProp(@Param(\"user\")", "findWithDup(@Param(\"user\")",
                "findWithStatic(@Param(\"user\")", "findWithDyn(@Param(\"user\")"}) {
            openAt(java, methodSig, methodSig.indexOf("\"user\"") + 2);
            try {
                myFixture.renameElementAtCaret("account");
                fail("Expected rename refusal for " + methodSig);
            } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
                assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis alias"));
            }
        }
        assertTrue(frags.getText().contains("#{user.id}"));
    }

    public void testStaticIncludeAliasRenamePositiveAndAllOrNothingRefusal() {
        PsiFile java = myFixture.addFileToProject("demo/Users.java",
                "package demo; import org.apache.ibatis.annotations.Param; "
                        + "public interface Users {\n"
                        + "  void find(@Param(\"user\") Person p, @Param(\"limit\") int limit);\n"
                        + "  void splitShadow(@Param(\"user\") Person p);\n"
                        + "}");

        PsiFile common = myFixture.addFileToProject("common_rename.xml",
                "<mapper namespace='demo.Common'>\n"
                        + "  <sql id='prep'>\n"
                        + "    <bind name='pat' value=\"user.name + '%'\"/>\n"
                        + "  </sql>\n"
                        + "  <sql id='outer'>\n"
                        + "    <if test='user != null and user.age &gt; limit'>\n"
                        + "      <include refid='inner'/>\n"
                        + "    </if>\n"
                        + "  </sql>\n"
                        + "  <sql id='inner'>\n"
                        + "    AND id = #{user.id} AND name = ${user.name}\n"
                        + "    <bind name='user' value='user.parent'/>\n"
                        + "    AND shadowed = #{user.id}\n"
                        + "  </sql>\n"
                        + "  <sql id='kidFrag'>AND kid_name = #{kid.name}</sql>\n"
                        + "  <sql id='splitFrag'>AND x = #{user.id}</sql>\n"
                        + "</mapper>");

        PsiFile users = myFixture.addFileToProject("users_rename.xml",
                "<mapper namespace='demo.Users'>\n"
                        + "  <select id='find'>\n"
                        + "    <include refid='demo.Common.prep'/>\n"
                        + "    SELECT * FROM users WHERE name LIKE #{pat}\n"
                        + "    <include refid='demo.Common.outer'/>\n"
                        + "    <foreach collection='user.children' item='kid'>\n"
                        + "      <include refid='demo.Common.kidFrag'/>\n"
                        + "    </foreach>\n"
                        + "  </select>\n"
                        + "  <select id='splitShadow'>\n"
                        + "    <include refid='demo.Common.splitFrag'/>\n"
                        + "    <foreach collection='user.children' item='user'>\n"
                        + "      <include refid='demo.Common.splitFrag'/>\n"
                        + "    </foreach>\n"
                        + "  </select>\n"
                        + "</mapper>");

        // 1. Rename @Param("user") -> "account" initiated directly from nested cross-file <sql id='inner'>
        openAt(common, "AND id = #{user.id}", 12);
        myFixture.renameElementAtCaret("account");

        assertTrue(java.getText(), java.getText().contains("void find(@Param(\"account\") Person p, @Param(\"limit\") int limit);"));
        assertTrue(common.getText(), common.getText().contains("<bind name='pat' value=\"account.name + '%'\"/>"));
        assertTrue(common.getText(), common.getText().contains("<if test='account != null and account.age &gt; limit'>"));
        assertTrue(common.getText(), common.getText().contains("AND id = #{account.id} AND name = ${account.name}"));
        // Inner <bind name='user' value='account.parent'/> updates its value to account, keeps shadowed #{user.id} as user!
        assertTrue(common.getText(), common.getText().contains("<bind name='user' value='account.parent'/>"));
        assertTrue(common.getText(), common.getText().contains("AND shadowed = #{user.id}"));
        assertTrue(users.getText(), users.getText().contains("<foreach collection='account.children' item='kid'>"));

        // 2. Rename local <foreach item='kid'> -> 'child' updates inside cross-file included <sql id='kidFrag'>
        openAt(users, "item='kid'", 6);
        myFixture.renameElementAtCaret("child");
        assertTrue(users.getText(), users.getText().contains("item='child'"));
        assertTrue(common.getText(), common.getText().contains("AND kid_name = #{child.name}"));

        // 3. Rename top-level <bind name='pat'> -> 'pattern' in <sql id='prep'> updates caller's #{pat}
        openAt(common, "name='pat'", 6);
        myFixture.renameElementAtCaret("pattern");
        assertTrue(common.getText(), common.getText().contains("<bind name='pattern'"));
        assertTrue(users.getText(), users.getText().contains("LIKE #{pattern}"));

        // 4. Destination colliding with <bind name='user'> inside nested <sql id='inner'> is refused
        openAt(java, "find(@Param(\"account\")", 14);
        try {
            myFixture.renameElementAtCaret("user");
            fail("Expected collision refusal with inner <bind name='user'> in included <sql>");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis alias"));
        }

        // 5. Split shadowing: splitFrag included both outside and inside <foreach item='user'> -> REFUSED
        openAt(java, "splitShadow(@Param(\"user\")", 21);
        try {
            myFixture.renameElementAtCaret("member");
            fail("Expected refusal on split-shadowed <sql> fragment");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis alias"));
        }
        assertTrue(common.getText().contains("<sql id='splitFrag'>AND x = #{user.id}</sql>"));

        // 6. All-or-nothing: adding another statement for 'find' with unresolved <include> blocks the entire rename
        PsiFile extra = myFixture.addFileToProject("users_extra.xml",
                "<mapper namespace='demo.Users'><select id='find'><include refid='missingFrag'/>#{account.id}</select></mapper>");
        String javaBefore = java.getText();
        String commonBefore = common.getText();
        String usersBefore = users.getText();
        openAt(java, "find(@Param(\"account\")", 14);
        try {
            myFixture.renameElementAtCaret("member");
            fail("Expected all-or-nothing refusal when sibling statement has unresolved <include>");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis alias"));
        }
        assertEquals(javaBefore, java.getText());
        assertEquals(commonBefore, common.getText());
        assertEquals(usersBefore, users.getText());
        assertTrue(extra.getText().contains("#{account.id}"));
    }

    public void testMultiParamDynamicSqlAddParamPositiveAndRefusals() {
        // Positive 1: multi-param dynamic SQL with <where>, <if>, <choose>, <foreach>, <bind>, ${...}, entities, and static <include>
        PsiFile javaOk = myFixture.addFileToProject("demo/DynOk.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "import org.apache.ibatis.session.RowBounds;\n"
                        + "import java.util.List;\n"
                        + "public interface DynOk {\n"
                        + "  void search(@Param(\"ids\") List<Integer> ids, RowBounds page, int minAge, String orderCol);\n"
                        + "}");
        myFixture.addFileToProject("dyn_ok.xml",
                "<mapper namespace='demo.DynOk'>\n"
                        + "  <sql id='orderFrag'>\n"
                        + "    <if test='param3 != null'>ORDER BY ${param3}</if>\n"
                        + "  </sql>\n"
                        + "  <select id='search'>\n"
                        + "    <bind name='minBound' value='param2'/>\n"
                        + "    SELECT * FROM users\n"
                        + "    <where>\n"
                        + "      <if test='ids != null'>\n"
                        + "        id IN <foreach collection='ids' item='itemId' open='(' separator=',' close=')'>#{itemId}</foreach>\n"
                        + "      </if>\n"
                        + "      <choose>\n"
                        + "        <when test='minBound &gt; 0'>AND age &gt; #{minBound}</when>\n"
                        + "        <otherwise>AND age &gt;= #{param2}</otherwise>\n"
                        + "      </choose>\n"
                        + "    </where>\n"
                        + "    <include refid='orderFrag'/>\n"
                        + "  </select>\n"
                        + "</mapper>");

        openAt(javaOk, "search(", 2);
        IntentionAction action = myFixture.findSingleIntention(ADD_PARAM_ACTION);
        myFixture.launchAction(action);
        assertTrue(javaOk.getText(), javaOk.getText().contains(
                "search(@Param(\"ids\") List<Integer> ids, RowBounds page, @Param(\"minAge\") int minAge, @Param(\"orderCol\") String orderCol)"));

        // Positive 2: preserves constant @Param(Constants.WRAPPER) without duplicating @Param
        PsiFile javaMp = myFixture.addFileToProject("demo/MpDyn.java",
                "package demo;\n"
                        + "import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;\n"
                        + "import com.baomidou.mybatisplus.core.toolkit.Constants;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface MpDyn {\n"
                        + "  void query(@Param(Constants.WRAPPER) QueryWrapper<Person> wrapper, int limit);\n"
                        + "}");
        myFixture.addFileToProject("mp_dyn.xml",
                "<mapper namespace='demo.MpDyn'>\n"
                        + "  <select id='query'>SELECT * FROM users ${ew.customSqlSegment}<if test='param2 &gt; 0'> LIMIT #{param2}</if></select>\n"
                        + "</mapper>");
        openAt(javaMp, "query(", 2);
        myFixture.launchAction(myFixture.findSingleIntention(ADD_PARAM_ACTION));
        assertTrue(javaMp.getText(), javaMp.getText().contains(
                "query(@Param(Constants.WRAPPER) QueryWrapper<Person> wrapper, @Param(\"limit\") int limit)"));

        // Negative cases: every single unsafe dynamic SQL case MUST be refused
        assertAddParamRefused("SingleDyn", "Person user, org.apache.ibatis.session.RowBounds rb",
                "<if test='id != null'>#{id}</if>");
        assertAddParamRefused("ImplicitInIf", "int left, int right",
                "<if test='left != null'>#{param1} #{param2}</if>");
        assertAddParamRefused("ImplicitInForeach", "java.util.List<Integer> items, int limit",
                "<foreach collection='items' item='x'>#{x}</foreach>");
        assertAddParamRefused("ArgZeroInDynamic", "int left, int right",
                "<if test='arg0 != null'>#{param1}</if>");
        assertAddParamRefused("UnderscoreParameter", "int left, int right",
                "<if test='_parameter != null'>#{param1} #{param2}</if>");
        assertAddParamRefused("UnmodeledOgnlRoot", "int left, int right",
                "<if test='#root != null'>#{param1} #{param2}</if>");
        assertAddParamRefused("CdataDynamic", "int left, int right",
                "<if test='param1 != null'><![CDATA[AND age > #{param1}]]></if>");
        assertAddParamRefused("CondBindLeak", "int left, int right",
                "<if test='param1 != null'><bind name='b' value='param2'/></if>#{b}");
        assertAddParamRefused("ForeachCollision", "java.util.List<Integer> items, int row",
                "<foreach collection='param1' item='row'>#{row}</foreach>");
        assertAddParamRefused("BindCollision", "int left, int pat",
                "<bind name='pat' value='param1'/>#{pat}");
        assertAddParamRefused("DynamicInclude", "int left, int right",
                "<include refid='${param1}'/>#{param2}");
        assertAddParamRefused("UnresolvedInclude", "int left, int right",
                "<include refid='doesNotExist'/>#{param1} #{param2}");
        assertAddParamRefused("PropertyInclude", "int left, int right",
                "<sql id='p'>#{param1}</sql><select id='go'><include refid='p'><property name='k' value='v'/></include></select>", true);
        assertAddParamRefused("ImplicitInIncludedSql", "int left, int right",
                "<sql id='bad'>#{left}</sql><select id='go'><include refid='bad'/></select>", true);
    }

    private void assertAddParamRefused(String name, String args, String body) {
        assertAddParamRefused(name, args, "<select id='go'>" + body + "</select>", true);
    }

    private void assertAddParamRefused(String name, String args, String mapperBody, boolean rawMapperBody) {
        String javaSrc = "package demo; import org.apache.ibatis.annotations.Param; "
                + "public interface " + name + " { void go(" + args + "); }";
        PsiFile java = myFixture.addFileToProject("demo/" + name + ".java", javaSrc);
        myFixture.addFileToProject(name + ".xml",
                "<mapper namespace='demo." + name + "'>" + mapperBody + "</mapper>");
        openAt(java, "go(", 1);
        assertEmpty("Expected AddParamIntention refusal for " + name,
                myFixture.filterAvailableIntentions(ADD_PARAM_ACTION));
        assertEquals(javaSrc, java.getText());
    }

    public void testUnsavedCommittedAndUncommittedEditsInvalidateIncludeAndAddParam() {
        PsiFile java = myFixture.addFileToProject("demo/Live.java",
                "package demo; import org.apache.ibatis.annotations.Param; "
                        + "public interface Live {\n"
                        + "  void one(@Param(\"user\") Person p);\n"
                        + "  void two(@Param(\"user\") Person p);\n"
                        + "  void addTarget(int left, int right);\n"
                        + "}");
        PsiFile frag = myFixture.addFileToProject("live_frag.xml",
                "<mapper namespace='demo.LiveCommon'>\n"
                        + "  <sql id='f'>AND id = #{user.id} AND x = #{typo}</sql>\n"
                        + "  <sql id='addFrag'><if test='param1 &gt; 0'>#{param1} #{param2}</if></sql>\n"
                        + "</mapper>");
        PsiFile callers = myFixture.addFileToProject("live_callers.xml",
                "<mapper namespace='demo.Live'>\n"
                        + "  <select id='one'>SELECT * FROM t</select>\n"
                        + "  <select id='two'>SELECT * FROM t</select>\n"
                        + "  <select id='addTarget'><include refid='demo.LiveCommon.addFrag'/></select>\n"
                        + "</mapper>");

        // Initially 'f' has no callers -> no reference, no warnings
        assertNull(resolve(frag, "#{user.id}", 3));
        assertEmpty(paramWarnings(frag));

        // Committed unsaved edit wires 'one' -> 'f': immediately resolves & flags #{typo}
        commitEdit(callers,
                "<mapper namespace='demo.Live'>\n"
                        + "  <select id='one'>SELECT * FROM t <include refid='demo.LiveCommon.f'/></select>\n"
                        + "  <select id='two'>SELECT * FROM t</select>\n"
                        + "  <select id='addTarget'><include refid='demo.LiveCommon.addFrag'/></select>\n"
                        + "</mapper>");
        assertTrue(resolve(frag, "#{user.id}", 3) instanceof PsiLiteralExpression);
        assertEquals(1, paramWarnings(frag).size());

        // AddParamIntention is available on addTarget while addFrag only uses param1/param2
        openAt(java, "addTarget(", 2);
        assertNotNull(myFixture.findSingleIntention(ADD_PARAM_ACTION));

        // Uncommitted edit in sibling XML must fail closed (before IDEA commits documents)
        uncommittedEdit(callers,
                "<mapper namespace='demo.Live'>\n"
                        + "  <select id='one'>SELECT * FROM t <include refid='demo.LiveCommon.f'/></select>\n"
                        + "  <select id='two'>SELECT * FROM t <include refid='demo.LiveCommon.f'/></select>\n"
                        + "  <select id='addTarget'><include refid='demo.LiveCommon.addFrag'/></select>\n"
                        + "</mapper>");
        PsiElement typoPos = frag.findElementAt(frag.getText().indexOf("#{typo}") + 3);
        ParameterModel.Scope uncommittedScope = ParameterModel.scopeAt(typoPos);
        assertNotNull(uncommittedScope);
        assertFalse("Uncommitted sibling XML edit must fail closed on fragment scope",
                uncommittedScope.allCallersKnown());
        PsiElement addTargetLeaf = java.findElementAt(java.getText().indexOf("addTarget(") + 2);
        assertFalse("Uncommitted sibling XML edit must refuse AddParamIntention",
                new AddParamIntention().isAvailable(getProject(), myFixture.getEditor(), addTargetLeaf));
        PsiMethod oneMethod = ((PsiJavaFile) java).getClasses()[0].findMethodsByName("one", false)[0];
        assertFalse("Uncommitted sibling XML edit must refuse @Param rename",
                ParameterEdits.safe(oneMethod, ParameterModel.forMethod(oneMethod), "account"));

        // Commit the edit adding second caller 'two' -> 'f' becomes shared: rename on 'one' must now be refused
        PsiDocumentManager.getInstance(getProject()).commitAllDocuments();
        openAt(java, "one(@Param(\"user\")", 13);
        try {
            myFixture.renameElementAtCaret("account");
            fail("Expected rename refusal after unsaved edit turned fragment into shared fragment");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis alias"));
        }

        // Committed unsaved edit removing 'one' and 'two' callers immediately clears fragment warnings
        commitEdit(callers,
                "<mapper namespace='demo.Live'>\n"
                        + "  <select id='one'>SELECT * FROM t</select>\n"
                        + "  <select id='two'>SELECT * FROM t</select>\n"
                        + "  <select id='addTarget'><include refid='demo.LiveCommon.addFrag'/></select>\n"
                        + "</mapper>");
        assertEmpty("Removing callers via unsaved committed edit must clear fragment warnings", paramWarnings(frag));

        // Committed unsaved edit adding implicit name 'left' inside addFrag disables AddParamIntention immediately
        commitEdit(frag,
                "<mapper namespace='demo.LiveCommon'>\n"
                        + "  <sql id='f'>AND id = #{user.id}</sql>\n"
                        + "  <sql id='addFrag'><if test='left &gt; 0'>#{param1} #{param2}</if></sql>\n"
                        + "</mapper>");
        openAt(java, "addTarget(", 2);
        assertEmpty(myFixture.filterAvailableIntentions(ADD_PARAM_ACTION));
    }

    public void testMixedValidAndUnmappedCallerSingleArgIncludeAndCyclicAddParam() {
        PsiFile java = myFixture.addFileToProject("demo/Mixed.java",
                "package demo; import org.apache.ibatis.annotations.Param; import java.util.List; "
                        + "public interface Mixed {\n"
                        + "  void known(@Param(\"user\") Person p);\n"
                        + "  void singleList(List<Person> people);\n"
                        + "  void cyclicAdd(int left, int right);\n"
                        + "}");
        PsiFile frags = myFixture.addFileToProject("mixed_frags.xml",
                "<mapper namespace='demo.MixedCommon'>\n"
                        + "  <sql id='mixedCaller'>#{user.id} #{ghostMixed}</sql>\n"
                        + "  <sql id='singleLoop'><foreach collection='list' item='p'>#{p.id} #{p.badProp} #{ignoredRoot}</foreach></sql>\n"
                        + "  <sql id='cyc1'><include refid='cyc2'/>#{param1}</sql>\n"
                        + "  <sql id='cyc2'><include refid='cyc1'/>#{param2}</sql>\n"
                        + "</mapper>");
        myFixture.addFileToProject("mixed_callers.xml",
                "<mapper namespace='demo.Mixed'>\n"
                        + "  <select id='known'><include refid='demo.MixedCommon.mixedCaller'/></select>\n"
                        + "  <select id='noJavaMethod'><include refid='demo.MixedCommon.mixedCaller'/></select>\n"
                        + "  <select id='singleList'><include refid='demo.MixedCommon.singleLoop'/></select>\n"
                        + "  <select id='cyclicAdd'><include refid='demo.MixedCommon.cyc1'/></select>\n"
                        + "</mapper>");

        // Fragment called by one valid method AND one unmapped statement must fail closed (no ref, no warning, no rename)
        assertNull(resolve(frags, "#{user.id} #{ghostMixed}", 3));
        openAt(java, "known(@Param(\"user\")", 14);
        try {
            myFixture.renameElementAtCaret("account");
            fail("Expected rename refusal when fragment is also called by an unmapped statement");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("Unsafe MyBatis alias"));
        }

        // Single unannotated List<Person> inside <sql>: resolves list/p/p.id, flags only p.badProp (silent on unknown root), refuses AddParam
        assertTrue(resolve(frags, "collection='list'", 12) instanceof PsiParameter);
        assertEquals("id", ((PsiField) resolve(frags, "#{p.id}", 5)).getName());
        List<String> warnings = paramWarnings(frags);
        assertEquals("Expected only p.badProp warning (mixedCaller and ignoredRoot must stay silent): " + warnings,
                1, warnings.size());
        assertTrue(warnings.get(0).contains("badProp"));

        openAt(java, "singleList(", 2);
        assertEmpty(myFixture.filterAvailableIntentions(ADD_PARAM_ACTION));

        // Multi-param method calling cyclic <include> must refuse AddParamIntention
        openAt(java, "cyclicAdd(", 2);
        assertEmpty(myFixture.filterAvailableIntentions(ADD_PARAM_ACTION));
    }

    public void testKeyPropertyCdataAndOgnlRenameOneBindingOnly() {
        PsiFile mapper = myFixture.addFileToProject("demo/Writes.java",
                "package demo; import org.apache.ibatis.annotations.Param; public interface Writes {"
                + "int save(@Param(\"row\") Person person, @Param(\"other\") int other); }");
        PsiFile xml = myFixture.addFileToProject("writes.xml", "<mapper namespace='demo.Writes'>"
                + "<insert id='save' useGeneratedKeys='true' keyProperty='row.id'>"
                + "<if test='#root.row != null and #this.row.id != null'>"
                + "<![CDATA[VALUES (#{row.name}, #{param2})]]></if></insert></mapper>");
        PsiElement alias = resolve(xml, "row.id'", 1);
        assertTrue(alias instanceof PsiLiteralExpression);
        assertEquals(alias, resolve(xml, "#root.row", 7));
        assertEquals(alias, resolve(xml, "#this.row", 7));
        assertEquals(alias, resolve(xml, "#{row.name}", 3));
        openAt(mapper, "\"row\"", 2);
        myFixture.renameElementAtCaret("entity");
        assertTrue(mapper.getText(), mapper.getText().contains("@Param(\"entity\") Person person"));
        assertTrue(xml.getText(), xml.getText().contains("keyProperty='entity.id'"));
        assertTrue(xml.getText(), xml.getText().contains("#root.entity != null and #this.entity.id"));
        assertTrue(xml.getText(), xml.getText().contains("<![CDATA[VALUES (#{entity.name}, #{param2})]]>"));
    }

    public void testStaticIncludePropertiesStaySeparateFromRuntimeBindings() {
        myFixture.addClass("package demo; import org.apache.ibatis.annotations.Param; public interface Reads {"
                + "int find(@Param(\"row\") Person person); }");
        PsiFile fragment = myFixture.addFileToProject("filter.xml", "<mapper namespace='demo.Filters'>"
                + "<sql id='wrapper'><include refid='filter'/></sql><sql id='filter'>WHERE ${column} = #{row.name} AND #{row.missing}</sql></mapper>");
        PsiFile caller = myFixture.addFileToProject("reads.xml", "<mapper namespace='demo.Reads'>"
                + "<select id='find'>SELECT 1 <include refid='demo.Filters.wrapper'>"
                + "<property name='column' value='person_name'/></include></select></mapper>");
        PsiElement prop = resolve(fragment, "${column}", 3);
        assertNotNull(prop);
        assertEquals(caller, prop.getContainingFile());
        assertTrue(resolve(fragment, "#{row.name}", 3) instanceof PsiLiteralExpression);
        List<String> warnings = paramWarnings(fragment);
        assertEquals(warnings.toString(), 1, warnings.size());
        assertTrue(warnings.get(0).contains("missing"));
        assertContainsElements(completeAtCaret(fragment, "name}"), "name", "id");
    }

    public void testSafeGenericKeyPropertyAndAmbiguousKeyRefusal() {
        PsiFile mapper = myFixture.addFileToProject("demo/Keys.java",
                "package demo; public interface Keys {int save(Person row, int status);}");
        PsiFile xml = myFixture.addFileToProject("keys.xml", "<mapper namespace='demo.Keys'>"
                + "<insert id='save' useGeneratedKeys='true' keyProperty='param1.id'>"
                + "VALUES (#{param1.name}, #{param2})</insert></mapper>");
        String original = xml.getText();
        openAt(mapper, "save", 2);
        myFixture.launchAction(myFixture.findSingleIntention(ADD_PARAM_ACTION));
        assertTrue(mapper.getText(), mapper.getText().contains("@Param(\"row\")"));
        assertEquals(original, xml.getText());
        assertAddParamRefused("UncertainKey", "Person row, int status",
                "<insert id='go' keyProperty='row.id'>VALUES (#{param1.name}, #{param2})</insert>", true);
    }

    public void testBareGeneratedKeyIsNotAnAliasAndSplitPlaceholderBlocksRename() {
        PsiFile mapper = myFixture.addFileToProject("demo/MoreKeys.java",
                "package demo; import org.apache.ibatis.annotations.Param; public interface MoreKeys {"
                + "int save(@Param(\"id\") Person row); int read(@Param(\"item\") Person item); }");
        PsiFile xml = myFixture.addFileToProject("moreKeys.xml", "<mapper namespace='demo.MoreKeys'>"
                + "<insert id='save' useGeneratedKeys='true' keyProperty='id'>VALUES (#{id.name})</insert>"
                + "<select id='read'>SELECT #{item.id}<if test='item != null'>#<![CDATA[{item.name}]]></if></select>"
                + "</mapper>");
        assertTrue(resolve(xml, "keyProperty='id'", 14) instanceof PsiField);
        openAt(mapper, "\"id\"", 2);
        myFixture.renameElementAtCaret("record");
        assertTrue(xml.getText(), xml.getText().contains("keyProperty='id'>VALUES (#{record.name})"));
        String beforeXml = xml.getText();
        String beforeJava = mapper.getText();
        openAt(mapper, "\"item\"", 2);
        try {
            myFixture.renameElementAtCaret("entry");
            fail("A split placeholder cannot be updated atomically");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException expected) {
            assertEquals(beforeXml, xml.getText());
            assertEquals(beforeJava, mapper.getText());
        }
    }
}
