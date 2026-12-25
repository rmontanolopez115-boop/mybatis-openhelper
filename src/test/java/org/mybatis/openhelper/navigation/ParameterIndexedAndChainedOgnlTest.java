package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.psi.*;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.refactoring.BaseRefactoringProcessor;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.*;
import java.util.stream.Collectors;

/**
 * Real IDEA fixture tests (positive and negative) for:
 * 1. Provably safe {@code @Param} insertion (static CDATA, operator-only CDATA, indexed/chained OGNL,
 *    {@code #root}/{@code #this}, {@code <selectKey>}) and strict refusal guards.
 * 2. Indexed placeholder completion, resolution, conservative diagnostics, and safe rename
 *    ({@code list[0].name}, {@code user.children[0].parent.id}, {@code arr[0].name}, {@code map[k].name}).
 * 3. Typed {@code Map<K, V>} completion, resolution, validation, and keyProperty traversal
 *    (multi-param {@code @Param}, single unannotated {@code Map<String, Person>}, and raw/Object/Integer-key silence).
 * 4. Chained OGNL completion, resolution, type inference, diagnostics, and rename
 *    ({@code user.getParent().name}, {@code user.getChildren()[0].parent.name}, {@code matrix[0][1].name},
 *    {@code list.get(0).name}, {@code map.get('k').name}, {@code #root.list[0].name}, {@code map.values}).
 */
public class ParameterIndexedAndChainedOgnlTest extends LightJavaCodeInsightFixtureTestCase {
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
        myFixture.addClass("package demo; import java.util.List; public class Person { "
                + "public int id; public String name; public Person parent; public List<Person> children; "
                + "public int getAge() { return 0; } public Person getParent() { return parent; } "
                + "public List<Person> getChildren() { return children; } }");
        myFixture.addClass("package demo; public class Util { public static Person getPerson() { return null; } }");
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

    public void testAddParamSafeStaticCdataIndexedOgnlRootAndRefusals() {
        // Positive 1: top-level static CDATA with proven positional/explicit roots and indexed placeholder
        PsiFile javaStaticCdata = myFixture.addFileToProject("demo/StaticCdataMapper.java",
                "package demo; import java.util.List; "
                        + "public interface StaticCdataMapper { void find(List<Person> people, int minAge); }");
        PsiFile xmlStaticCdata = myFixture.addFileToProject("static_cdata.xml",
                "<mapper namespace='demo.StaticCdataMapper'>"
                        + "<select id='find'><![CDATA[SELECT * FROM users WHERE name = #{param1[0].name} AND age > #{param2}]]></select>"
                        + "</mapper>");
        String xmlBefore = xmlStaticCdata.getText();
        openAt(javaStaticCdata, "find(", 2);
        IntentionAction action = myFixture.findSingleIntention(ADD_PARAM_ACTION);
        myFixture.launchAction(action);
        assertTrue(javaStaticCdata.getText(), javaStaticCdata.getText().contains(
                "find(@Param(\"people\") List<Person> people, @Param(\"minAge\") int minAge)"));
        assertEquals(xmlBefore, xmlStaticCdata.getText());

        // Positive 2: pure-SQL CDATA operator inside <if>, #root/#this proven roots, chained OGNL, and <selectKey>
        PsiFile javaDynamicOp = myFixture.addFileToProject("demo/DynOpCdataMapper.java",
                "package demo; import org.apache.ibatis.annotations.Param; import java.util.List; "
                        + "public interface DynOpCdataMapper {\n"
                        + "  void search(@Param(\"people\") List<Person> people, int minAge);\n"
                        + "  int save(Person row, int tenantId);\n"
                        + "}");
        myFixture.addFileToProject("dyn_op_cdata.xml",
                "<mapper namespace='demo.DynOpCdataMapper'>\n"
                        + "  <select id='search'>\n"
                        + "    <if test='#root.people[0].age &gt; #this.param2 and people.get(0).name != null'>\n"
                        + "      SELECT * FROM users WHERE age <![CDATA[ >= ]]> #{param2} AND name = #{people[0].name}\n"
                        + "    </if>\n"
                        + "  </select>\n"
                        + "  <insert id='save'>\n"
                        + "    <selectKey keyProperty='param1.id' resultType='int' order='BEFORE'>SELECT 1</selectKey>\n"
                        + "    INSERT INTO users(name, tenant_id) VALUES (#{param1.name}, #{param2})\n"
                        + "  </insert>\n"
                        + "</mapper>");
        openAt(javaDynamicOp, "search(", 2);
        myFixture.launchAction(myFixture.findSingleIntention(ADD_PARAM_ACTION));
        assertTrue(javaDynamicOp.getText(), javaDynamicOp.getText().contains(
                "search(@Param(\"people\") List<Person> people, @Param(\"minAge\") int minAge)"));
        openAt(javaDynamicOp, "save(", 2);
        myFixture.launchAction(myFixture.findSingleIntention(ADD_PARAM_ACTION));
        assertTrue(javaDynamicOp.getText(), javaDynamicOp.getText().contains(
                "save(@Param(\"row\") Person row, @Param(\"tenantId\") int tenantId)"));

        // Negative 1: single unannotated parameter with static CDATA MUST NEVER be wrapped
        assertAddParamRefused("SingleCdata", "Person person",
                "<select id='go'><![CDATA[SELECT * FROM users WHERE id > #{id}]]></select>");
        // Negative 2: single unannotated Map MUST NEVER be wrapped
        assertAddParamRefused("SingleMap", "java.util.Map<String, Person> params",
                "<select id='go'>SELECT * FROM users WHERE name = #{entry.name}</select>");
        // Negative 3: implicit name inside top-level static CDATA MUST be refused
        assertAddParamRefused("ImplicitInStaticCdata", "java.util.List<Person> people, int minAge",
                "<select id='go'><![CDATA[SELECT * FROM users WHERE name = #{people[0].name} AND age > #{param2}]]></select>");
        // Negative 4: split CDATA boundary MUST be refused
        assertAddParamRefused("SplitCdataAddParam", "int left, int right",
                "<select id='go'>SELECT * FROM users WHERE a > #<![CDATA[{param1}]]> AND b = #{param2}</select>");
        // Negative 5: implicit name via #root.left MUST be refused
        assertAddParamRefused("ImplicitRootAccess", "int left, int right",
                "<select id='go'><if test='#root.left != null'>#{param1} #{param2}</if></select>");
        // Negative 6: uncertain <selectKey keyProperty='row.id'> MUST be refused
        assertAddParamRefused("UncertainSelectKey", "Person row, int tenantId",
                "<insert id='go'><selectKey keyProperty='row.id' resultType='int' order='BEFORE'>SELECT 1</selectKey>#{param1.name} #{param2}</insert>");
    }

    private void assertAddParamRefused(String name, String args, String mapperBody) {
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

    public void testIndexedPlaceholderCompletionReferencesValidationAndOptions() {
        myFixture.addFileToProject("demo/IndexedUsers.java",
                "package demo; import org.apache.ibatis.annotations.Param; import java.util.*; "
                        + "public interface IndexedUsers {\n"
                        + "  void find(@Param(\"users\") List<Person> users, @Param(\"arr\") Person[] arr, "
                        + "@Param(\"col\") Collection<Person> col, @Param(\"rawList\") List rawList, "
                        + "@Param(\"wildList\") List<? extends Person> wildList, @Param(\"owner\") Person owner);\n"
                        + "  void singleList(List<Person> people);\n"
                        + "}");

        // Completion on indexed placeholders (List, nested bean List, Array, wildcard List, options, CDATA)
        assertContainsElements(completeText("idx_c1.xml",
                "<mapper namespace='demo.IndexedUsers'><select id='find'>#{users[0].<caret>}</select></mapper>"),
                "id", "name", "parent", "age", "children");
        assertContainsElements(completeText("idx_c2.xml",
                "<mapper namespace='demo.IndexedUsers'><select id='find'>#{owner.children[0].parent.<caret>}</select></mapper>"),
                "id", "name", "parent", "age");
        assertContainsElements(completeText("idx_c3.xml",
                "<mapper namespace='demo.IndexedUsers'><select id='find'>#{arr[0].<caret>}</select></mapper>"),
                "id", "name", "age");
        assertContainsElements(completeText("idx_c4.xml",
                "<mapper namespace='demo.IndexedUsers'><select id='find'>#{wildList[0].<caret>}</select></mapper>"),
                "id", "name", "age");
        assertContainsElements(completeText("idx_c5.xml",
                "<mapper namespace='demo.IndexedUsers'><select id='find'><![CDATA[WHERE name = #{users[0].<caret>}]]></select></mapper>"),
                "id", "name", "age");
        assertContainsElements(completeText("idx_c6.xml",
                "<mapper namespace='demo.IndexedUsers'><select id='find'>#{users[0].name, <caret>}</select></mapper>"),
                "jdbcType=", "mode=", "javaType=");
        assertContainsElements(completeText("idx_c7.xml",
                "<mapper namespace='demo.IndexedUsers'><select id='find'>#{users[0].name, jdbcType=<caret>}</select></mapper>"),
                "VARCHAR", "INTEGER");
        assertContainsElements(completeText("idx_c8.xml",
                "<mapper namespace='demo.IndexedUsers'><select id='singleList'>#{list[0].<caret>}</select></mapper>"),
                "id", "name", "age");

        // Negative completion: non-numeric List index in #{...}, non-List Collection, raw List, double bracket in #{...}
        assertFalse(completeText("idx_n1.xml",
                "<mapper namespace='demo.IndexedUsers'><select id='find'>#{users[abc].<caret>}</select></mapper>").contains("name"));
        assertFalse(completeText("idx_n2.xml",
                "<mapper namespace='demo.IndexedUsers'><select id='find'>#{col[0].<caret>}</select></mapper>").contains("name"));
        assertFalse(completeText("idx_n3.xml",
                "<mapper namespace='demo.IndexedUsers'><select id='find'>#{rawList[0].<caret>}</select></mapper>").contains("name"));
        assertFalse(completeText("idx_n4.xml",
                "<mapper namespace='demo.IndexedUsers'><select id='find'>#{users[0][1].<caret>}</select></mapper>").contains("name"));

        // References & validation
        PsiFile xml = myFixture.addFileToProject("indexed_refs.xml",
                "<mapper namespace='demo.IndexedUsers'>\n"
                        + "  <select id='find'>\n"
                        + "    SELECT #{users[0].name}, #{owner.children[0].parent.id}, #{arr[0].age}, #{wildList[0].name}\n"
                        + "    , #{users[0].noSuchField}, #{missingList[0].name}\n"
                        + "    , #{users[abc].ignoredProp}, #{col[0].ignoredCol}, #{rawList[0].ignoredRaw}\n"
                        + "  </select>\n"
                        + "  <select id='singleList'>SELECT #{list[0].name}, #{list[0].badSingle}</select>\n"
                        + "</mapper>");
        assertTrue(resolve(xml, "#{users[0].name}", 3) instanceof PsiLiteralExpression);
        assertEquals("name", ((PsiField) resolve(xml, "#{users[0].name}", 12)).getName());
        assertEquals("getChildren", ((PsiMethod) resolve(xml, "owner.children[0].parent.id", 7)).getName());
        assertEquals("getParent", ((PsiMethod) resolve(xml, "owner.children[0].parent.id", 19)).getName());
        assertEquals("id", ((PsiField) resolve(xml, "owner.children[0].parent.id", 26)).getName());
        assertEquals("getAge", ((PsiMethod) resolve(xml, "#{arr[0].age}", 10)).getName());
        assertEquals("name", ((PsiField) resolve(xml, "#{wildList[0].name}", 15)).getName());
        assertTrue(resolve(xml, "#{list[0].name}", 3) instanceof PsiParameter);
        assertEquals("name", ((PsiField) resolve(xml, "#{list[0].name}", 11)).getName());

        List<String> warnings = paramWarnings(xml);
        assertEquals("Warnings: " + warnings, 3, warnings.size());
        assertTrue(warnings.get(0).contains("noSuchField"));
        assertTrue(warnings.get(1).contains("missingList"));
        assertTrue(warnings.get(2).contains("badSingle"));
    }

    public void testTypedMapCompletionReferencesValidationKeyPropertyAndSilence() {
        myFixture.addFileToProject("demo/MapUsers.java",
                "package demo; import org.apache.ibatis.annotations.Param; import java.util.*; "
                        + "public interface MapUsers {\n"
                        + "  void query(@Param(\"byName\") Map<String, Person> byName, "
                        + "@Param(\"byId\") Map<Integer, Person> byId, "
                        + "@Param(\"rawMap\") Map rawMap, "
                        + "@Param(\"objMap\") Map<String, Object> objMap, "
                        + "@Param(\"grouped\") Map<String, List<Person>> grouped, "
                        + "@Param(\"k\") String k);\n"
                        + "  void singleTypedMap(Map<String, Person> params);\n"
                        + "  void singleObjMap(Map<String, Object> params);\n"
                        + "  int insertFromMap(@Param(\"byName\") Map<String, Person> byName);\n"
                        + "}");

        // Completion on typed Map: bracket key, dot key (String-keyed only), method get(), nested List value, single unannotated Map
        assertContainsElements(completeText("map_c1.xml",
                "<mapper namespace='demo.MapUsers'><select id='query'>#{byName[admin].<caret>}</select></mapper>"),
                "id", "name", "parent", "age");
        assertContainsElements(completeText("map_c2.xml",
                "<mapper namespace='demo.MapUsers'><select id='query'>#{byName.admin.<caret>}</select></mapper>"),
                "id", "name", "parent", "age");
        assertContainsElements(completeText("map_c3.xml",
                "<mapper namespace='demo.MapUsers'><select id='query'>#{byId[0].<caret>}</select></mapper>"),
                "id", "name", "age");
        assertContainsElements(completeText("map_c4.xml",
                "<mapper namespace='demo.MapUsers'><select id='query'><if test=\"byName['admin'].<caret>\"/></select></mapper>"),
                "id", "name", "age");
        assertContainsElements(completeText("map_c5.xml",
                "<mapper namespace='demo.MapUsers'><select id='query'><if test='byName.get(k).<caret>'/></select></mapper>"),
                "id", "name", "age");
        assertContainsElements(completeText("map_c6.xml",
                "<mapper namespace='demo.MapUsers'><select id='query'><if test=\"grouped['vip'][0].<caret>\"/></select></mapper>"),
                "id", "name", "age");
        assertContainsElements(completeText("map_c7.xml",
                "<mapper namespace='demo.MapUsers'><select id='singleTypedMap'>#{anyKey.<caret>}</select></mapper>"),
                "id", "name", "parent", "age");
        assertContainsElements(completeText("map_c8.xml",
                "<mapper namespace='demo.MapUsers'><insert id='insertFromMap' keyProperty='byName.first.<caret>'/></mapper>"),
                "id", "name", "parent", "age");

        // Negative completion: rawMap, Map<String, Object>, Integer-keyed dot access, OGNL built-in map.size
        assertFalse(completeText("map_n1.xml",
                "<mapper namespace='demo.MapUsers'><select id='query'>#{rawMap.admin.<caret>}</select></mapper>").contains("name"));
        assertFalse(completeText("map_n2.xml",
                "<mapper namespace='demo.MapUsers'><select id='query'>#{objMap[admin].<caret>}</select></mapper>").contains("name"));
        assertFalse(completeText("map_n3.xml",
                "<mapper namespace='demo.MapUsers'><select id='query'>#{byId.admin.<caret>}</select></mapper>").contains("name"));
        assertFalse(completeText("map_n4.xml",
                "<mapper namespace='demo.MapUsers'><select id='query'><if test='byName.size.<caret>'/></select></mapper>").contains("name"));
        assertFalse(completeText("map_n5.xml",
                "<mapper namespace='demo.MapUsers'><select id='singleObjMap'>#{anyKey.<caret>}</select></mapper>").contains("name"));

        // References & conservative diagnostics
        PsiFile xml = myFixture.addFileToProject("map_refs.xml",
                "<mapper namespace='demo.MapUsers'>\n"
                        + "  <select id='query'>\n"
                        + "    <if test=\"byName.size &gt; 0 and !byName.isEmpty and byName['admin'].age &gt; 0 and byName.get(k).name != null\">\n"
                        + "      SELECT #{byName[literalKey].name}, #{byName.admin.parent.id}, #{byId[0].name}\n"
                        + "      , #{byName[literalKey].badMapProp}, #{byName.admin.badDotProp}\n"
                        + "      , #{rawMap.a.b}, #{objMap[a].b}, #{byId.notInt.ignored}\n"
                        + "    </if>\n"
                        + "    <foreach collection='byName.values' item='v'>#{v.name} #{v.badValProp}</foreach>\n"
                        + "  </select>\n"
                        + "  <select id='singleTypedMap'>\n"
                        + "    <if test='size &gt; 0 and anyEntry.age &gt; 0'>#{anyEntry.name} #{anyEntry.badSingleMap} #{justKey}</if>\n"
                        + "  </select>\n"
                        + "  <select id='singleObjMap'>#{anyEntry.whatever}</select>\n"
                        + "  <insert id='insertFromMap' useGeneratedKeys='true' keyProperty='byName.first.id, byName.second.badKey'>\n"
                        + "    INSERT INTO t VALUES (#{byName.first.name})\n"
                        + "  </insert>\n"
                        + "</mapper>");

        // Note: literalKey inside #{byName[literalKey].name} is a literal Map key, NOT a reference and NOT flagged!
        assertTrue(resolve(xml, "#{byName[literalKey].name}", 3) instanceof PsiLiteralExpression);
        assertNull(resolve(xml, "literalKey", 2));
        assertEquals("name", ((PsiField) resolve(xml, "#{byName[literalKey].name}", 22)).getName());
        assertEquals("getParent", ((PsiMethod) resolve(xml, "#{byName.admin.parent.id}", 16)).getName());
        assertEquals("id", ((PsiField) resolve(xml, "#{byName.admin.parent.id}", 23)).getName());
        assertEquals("name", ((PsiField) resolve(xml, "#{byId[0].name}", 11)).getName());
        assertEquals("get", ((PsiMethod) resolve(xml, "byName.get(k).name", 8)).getName());
        assertEquals("name", ((PsiField) resolve(xml, "byName.get(k).name", 15)).getName());
        assertEquals("name", ((PsiField) resolve(xml, "#{v.name}", 5)).getName());
        assertEquals("name", ((PsiField) resolve(xml, "#{anyEntry.name}", 12)).getName());
        assertEquals("id", ((PsiField) resolve(xml, "byName.first.id", 14)).getName());

        List<String> warnings = paramWarnings(xml);
        assertEquals("Warnings: " + warnings, 5, warnings.size());
        assertTrue(warnings.get(0).contains("badMapProp"));
        assertTrue(warnings.get(1).contains("badDotProp"));
        assertTrue(warnings.get(2).contains("badValProp"));
        assertTrue(warnings.get(3).contains("badSingleMap"));
        assertTrue(warnings.get(4).contains("badKey"));
    }

    public void testChainedOgnlCompletionResolutionInferenceDiagnosticsAndGuards() {
        myFixture.addFileToProject("demo/ChainUsers.java",
                "package demo; import org.apache.ibatis.annotations.Param; import java.util.*; "
                        + "public interface ChainUsers {\n"
                        + "  void find(@Param(\"user\") Person user, @Param(\"matrix\") Person[][] matrix, "
                        + "@Param(\"grid\") List<List<Person>> grid, @Param(\"idx\") int idx);\n"
                        + "}");

        // Chained OGNL completion: method(), method()[0]., [0][1]., #root.user.children[0]., #this.user.getParent()., ${...}
        assertContainsElements(completeText("chain_c1.xml",
                "<mapper namespace='demo.ChainUsers'><select id='find'><if test='user.getParent().<caret>'/></select></mapper>"),
                "id", "name", "parent", "age");
        assertContainsElements(completeText("chain_c2.xml",
                "<mapper namespace='demo.ChainUsers'><select id='find'><if test='user.getChildren()[0].parent.<caret>'/></select></mapper>"),
                "id", "name", "parent", "age");
        assertContainsElements(completeText("chain_c3.xml",
                "<mapper namespace='demo.ChainUsers'><select id='find'><if test='matrix[0][1].<caret>'/></select></mapper>"),
                "id", "name", "age");
        assertContainsElements(completeText("chain_c4.xml",
                "<mapper namespace='demo.ChainUsers'><select id='find'><if test='grid.get(0)[idx].<caret>'/></select></mapper>"),
                "id", "name", "age");
        assertContainsElements(completeText("chain_c5.xml",
                "<mapper namespace='demo.ChainUsers'><select id='find'><if test='#root.user.children[0].<caret>'/></select></mapper>"),
                "id", "name", "age");
        assertContainsElements(completeText("chain_c6.xml",
                "<mapper namespace='demo.ChainUsers'><select id='find'><if test='#this.user.getParent().<caret>'/></select></mapper>"),
                "id", "name", "age");
        assertContainsElements(completeText("chain_c7.xml",
                "<mapper namespace='demo.ChainUsers'><select id='find'>ORDER BY ${user.getChildren()[0].<caret>}</select></mapper>"),
                "id", "name", "age");

        // Negative completion guards: new, instanceof, static call, #this inside projection, #root[0]
        assertFalse(completeText("chain_n1.xml",
                "<mapper namespace='demo.ChainUsers'><select id='find'><if test='new demo.Person().<caret>'/></select></mapper>").contains("name"));
        assertFalse(completeText("chain_n2.xml",
                "<mapper namespace='demo.ChainUsers'><select id='find'><if test='user instanceof <caret>'/></select></mapper>").contains("user"));
        assertFalse(completeText("chain_n3.xml",
                "<mapper namespace='demo.ChainUsers'><select id='find'><if test='@demo.Util@getPerson().<caret>'/></select></mapper>").contains("name"));
        assertFalse(completeText("chain_n4.xml",
                "<mapper namespace='demo.ChainUsers'><select id='find'><if test='user.children.?{#this.<caret>}'/></select></mapper>").contains("user"));
        assertFalse(completeText("chain_n5.xml",
                "<mapper namespace='demo.ChainUsers'><select id='find'><if test='#root[0].<caret>'/></select></mapper>").contains("name"));

        // Resolution, <bind>/<foreach> type inference through chained/indexed OGNL, and conservative diagnostics
        PsiFile xml = myFixture.addFileToProject("chain_refs.xml",
                "<mapper namespace='demo.ChainUsers'>\n"
                        + "  <select id='find'>\n"
                        + "    <bind name='firstKid' value='user.getChildren()[0]'/>\n"
                        + "    <bind name='cell' value='matrix[0][idx]'/>\n"
                        + "    <if test='matrix.length &gt; 0 and user.getParent().name != null and firstKid.age &gt; 0 and cell.parent.id &gt; 0'>\n"
                        + "      SELECT #{firstKid.name}, ${grid[0][idx].name}\n"
                        + "      , #{firstKid.badBindProp}, ${user.getChildren()[0].badChainProp}\n"
                        + "      , ${user.unknownMethod().ignoredAfterUnknown}\n"
                        + "    </if>\n"
                        + "    <foreach collection='grid[0]' item='entry'>#{entry.name} #{entry.badGridItem}</foreach>\n"
                        + "  </select>\n"
                        + "</mapper>");

        assertEquals("getChildren", ((PsiMethod) resolve(xml, "user.getChildren()[0]", 6)).getName());
        assertTrue(resolve(xml, "matrix[0][idx]", 11) instanceof PsiLiteralExpression);
        assertEquals("getParent", ((PsiMethod) resolve(xml, "user.getParent().name", 6)).getName());
        assertEquals("name", ((PsiField) resolve(xml, "user.getParent().name", 18)).getName());
        assertEquals("name", ((PsiField) resolve(xml, "#{firstKid.name}", 12)).getName());
        assertEquals("name", ((PsiField) resolve(xml, "${grid[0][idx].name}", 16)).getName());
        assertEquals("name", ((PsiField) resolve(xml, "#{entry.name}", 9)).getName());

        List<String> warnings = paramWarnings(xml);
        assertEquals("Warnings: " + warnings, 3, warnings.size());
        assertTrue(warnings.get(0).contains("badBindProp"));
        assertTrue(warnings.get(1).contains("badChainProp"));
        assertTrue(warnings.get(2).contains("badGridItem"));
    }

    public void testRenameAcrossIndexedPlaceholdersTypedMapOgnlChainsAndLocalVars() {
        PsiFile java = myFixture.addFileToProject("demo/RenameChains.java",
                "package demo; import org.apache.ibatis.annotations.Param; import java.util.*; "
                        + "public interface RenameChains {\n"
                        + "  void query(@Param(\"rows\") List<Person> rows, @Param(\"byKey\") Map<String, Person> byKey, "
                        + "@Param(\"k\") String k, @Param(\"limit\") int limit);\n"
                        + "  void sharedA(@Param(\"rows\") List<Person> rows);\n"
                        + "  void sharedB(@Param(\"rows\") List<Object> rows);\n"
                        + "}");
        PsiFile frag = myFixture.addFileToProject("rename_frags.xml",
                "<mapper namespace='demo.RenameFrags'>\n"
                        + "  <sql id='exclusiveIdx'>\n"
                        + "    <if test='#root.rows[0].age &gt; 0 and rows.get(0).name != null'>\n"
                        + "      AND name = #{rows[0].name} AND val = #{byKey[k].name} AND dyn = ${byKey[k].name}\n"
                        + "    </if>\n"
                        + "  </sql>\n"
                        + "  <sql id='sharedIdx'>AND x = #{rows[0].dynamicField}</sql>\n"
                        + "</mapper>");
        PsiFile xml = myFixture.addFileToProject("rename_chains.xml",
                "<mapper namespace='demo.RenameChains'>\n"
                        + "  <select id='query'>\n"
                        + "    <![CDATA[SELECT * FROM t WHERE a = #{rows[0].name}]]>\n"
                        + "    <include refid='demo.RenameFrags.exclusiveIdx'/>\n"
                        + "    <foreach collection='rows' item='row' index='pos'>\n"
                        + "      <if test='rows[pos].age &gt; limit'>${rows[pos].name}</if>\n"
                        + "    </foreach>\n"
                        + "  </select>\n"
                        + "  <select id='sharedA'><include refid='demo.RenameFrags.sharedIdx'/></select>\n"
                        + "  <select id='sharedB'><include refid='demo.RenameFrags.sharedIdx'/></select>\n"
                        + "</mapper>");

        // Shared fragment with mixed List<Person> / List<Object> must stay silent (no false positive on dynamicField)
        assertEmpty(paramWarnings(frag));
        PsiReference sharedRef = referenceAt(frag, "#{rows[0].dynamicField}", 3);
        assertTrue(sharedRef instanceof PsiPolyVariantReference);
        assertNull(sharedRef.resolve());

        // 1. Rename @Param("rows") -> "items" updates CDATA #{rows[0].name}, exclusive fragment #root.rows[0], rows.get(0), #{rows[0]}, and loop rows[pos]
        openAt(java, "query(@Param(\"rows\")", 15);
        myFixture.renameElementAtCaret("items");
        assertTrue(java.getText(), java.getText().contains("query(@Param(\"items\") List<Person> rows"));
        assertTrue(xml.getText(), xml.getText().contains("<![CDATA[SELECT * FROM t WHERE a = #{items[0].name}]]>"));
        assertTrue(xml.getText(), xml.getText().contains("<foreach collection='items' item='row' index='pos'>"));
        assertTrue(xml.getText(), xml.getText().contains("<if test='items[pos].age &gt; limit'>${items[pos].name}</if>"));
        assertTrue(frag.getText(), frag.getText().contains("#root.items[0].age &gt; 0 and items.get(0).name != null"));
        assertTrue(frag.getText(), frag.getText().contains("AND name = #{items[0].name}"));
        // Shared fragment MUST remain untouched
        assertTrue(frag.getText(), frag.getText().contains("<sql id='sharedIdx'>AND x = #{rows[0].dynamicField}</sql>"));

        // 2. Rename @Param("k") -> "key" updates OGNL ${byKey[k].name} -> ${byKey[key].name},
        //    while preserving literal map key #{byKey[k].name}!
        openAt(java, "@Param(\"k\")", 8);
        myFixture.renameElementAtCaret("key");
        assertTrue(java.getText(), java.getText().contains("@Param(\"key\") String k"));
        assertTrue(frag.getText(), frag.getText().contains("AND val = #{byKey[k].name} AND dyn = ${byKey[key].name}"));

        // 3. Rename local <foreach index='pos'> -> "idx" updates items[pos] in OGNL <if> and ${...}
        openAt(xml, "index='pos'", 7);
        myFixture.renameElementAtCaret("idx");
        assertTrue(xml.getText(), xml.getText().contains("index='idx'"));
        assertTrue(xml.getText(), xml.getText().contains("<if test='items[idx].age &gt; limit'>${items[idx].name}</if>"));

        // 4. Local alias capture refusal: cannot rename item='row' to 'limit' (referenced inside loop)
        openAt(xml, "item='row'", 6);
        try {
            myFixture.renameElementAtCaret("limit");
            fail("Expected capture conflict when renaming loop item to 'limit'");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("Unsafe MyBatis local alias"));
        }

        // 5. Shared fragment refusal: renaming @Param("rows") on sharedA MUST be refused
        openAt(java, "sharedA(@Param(\"rows\")", 17);
        try {
            myFixture.renameElementAtCaret("entries");
            fail("Expected rename refusal on shared indexed fragment");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("Unsafe MyBatis alias"));
        }
        assertTrue(frag.getText().contains("#{rows[0].dynamicField}"));

        // 6. Unmodeled #root['byKey'] in a sibling statement MUST refuse @Param("byKey") rename atomically
        PsiFile unmodeled = myFixture.addFileToProject("rename_unmodeled.xml",
                "<mapper namespace='demo.RenameChains'><select id='query'><if test=\"#root['byKey'] != null\">#{byKey[k].name}</if></select></mapper>");
        String javaBeforeUnmodeled = java.getText();
        String fragBeforeUnmodeled = frag.getText();
        openAt(java, "@Param(\"byKey\")", 8);
        try {
            myFixture.renameElementAtCaret("entries");
            fail("Expected rename refusal when sibling statement uses #root['byKey']");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException expected) {
            assertTrue(expected.getMessage(), expected.getMessage().contains("Unsafe MyBatis alias"));
        }
        assertEquals(javaBeforeUnmodeled, java.getText());
        assertEquals(fragBeforeUnmodeled, frag.getText());
        assertTrue(unmodeled.getText().contains("#root['byKey']"));
    }

    public void testSharedFragmentIndexedCompletionIntersection() {
        myFixture.addFileToProject("demo/SharedIdxUsers.java",
                "package demo; import org.apache.ibatis.annotations.Param; import java.util.List; "
                        + "public interface SharedIdxUsers {\n"
                        + "  void one(@Param(\"rows\") List<Person> rows);\n"
                        + "  void two(@Param(\"rows\") List<Person> rows);\n"
                        + "  void mixed(@Param(\"rows\") List<Object> rows);\n"
                        + "}");
        PsiFile bothPerson = myFixture.addFileToProject("shared_idx_person.xml",
                "<mapper namespace='demo.SharedIdxUsers'>\n"
                        + "  <sql id='sameType'>#{rows[0].}</sql>\n"
                        + "  <sql id='mixedType'>#{rows[0].}</sql>\n"
                        + "  <select id='one'><include refid='sameType'/><include refid='mixedType'/></select>\n"
                        + "  <select id='two'><include refid='sameType'/></select>\n"
                        + "  <select id='mixed'><include refid='mixedType'/></select>\n"
                        + "</mapper>");
        myFixture.configureFromExistingVirtualFile(bothPerson.getVirtualFile());
        int samePos = bothPerson.getText().indexOf("sameType'>#{rows[0].") + "sameType'>#{rows[0].".length();
        myFixture.getEditor().getCaretModel().moveToOffset(samePos);
        LookupElement[] sameItems = myFixture.completeBasic();
        Set<String> sameChoices = new LinkedHashSet<>();
        if (sameItems != null) for (LookupElement item : sameItems) sameChoices.add(item.getLookupString());
        assertContainsElements(sameChoices, "id", "name", "parent", "age");

        int mixedPos = bothPerson.getText().indexOf("mixedType'>#{rows[0].") + "mixedType'>#{rows[0].".length();
        myFixture.getEditor().getCaretModel().moveToOffset(mixedPos);
        LookupElement[] mixedItems = myFixture.completeBasic();
        Set<String> mixedChoices = new LinkedHashSet<>();
        if (mixedItems != null) for (LookupElement item : mixedItems) mixedChoices.add(item.getLookupString());
        assertFalse(mixedChoices.contains("name"));
    }
}
