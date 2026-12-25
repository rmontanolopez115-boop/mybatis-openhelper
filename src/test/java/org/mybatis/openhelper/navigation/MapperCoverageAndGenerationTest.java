package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.daemon.LineMarkerProviders;
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo;
import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.xml.XmlFile;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

public class MapperCoverageAndGenerationTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends java.lang.Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package java.util; public final class Optional<T> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Mapper {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Select { String[] value(); }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Insert { String[] value(); }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Update { String[] value(); }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Delete { String[] value(); }");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface SelectProvider { Class<?> type(); String method(); }");
        myFixture.addClass("package demo; public class User { private Long id; private String name; }");
        myFixture.enableInspections(new MissingMapperStatementInspection());
    }

    private void openAt(PsiFile file, String token) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int pos = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, pos >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(pos + 1);
    }

    private List<String> warnings(PsiFile file) {
        myFixture.openFileInEditor(file.getVirtualFile());
        return myFixture.doHighlighting().stream()
                .filter(h -> h.getSeverity() == HighlightSeverity.WARNING && h.getDescription() != null)
                .map(HighlightInfo::getDescription)
                .collect(Collectors.toList());
    }

    public void testMissingStatementDetectionAndSafeStubCreation() {
        PsiFile mapper = myFixture.addFileToProject("demo/UserMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import java.util.Optional;\n"
                        + "import org.apache.ibatis.annotations.*;\n"
                        + "public interface UserMapper {\n"
                        + "  User findExisting();\n"
                        + "  @Select(\"SELECT 1\") int annotatedSelect();\n"
                        + "  @SelectProvider(type = Object.class, method = \"sql\") String providerSelect();\n"
                        + "  default User defaultHelper() { return null; }\n"
                        + "  static void staticHelper() {}\n"
                        + "  List<User> listActive();\n"
                        + "  Optional<User> findOptional();\n"
                        + "  long countAll();\n"
                        + "  int insertUser(User u);\n"
                        + "  int updateUser(User u);\n"
                        + "  int deleteUser(long id);\n"
                        + "}\n");
        PsiFile xml = myFixture.addFileToProject("demo/UserMapper.xml",
                "<mapper namespace='demo.UserMapper'>\n"
                        + "  <select id='findExisting' resultType='demo.User'>SELECT * FROM users</select>\n"
                        + "</mapper>\n");

        List<String> initialWarnings = warnings(mapper);
        assertEquals(6, initialWarnings.size());
        assertTrue(initialWarnings.stream().anyMatch(w -> w.contains("listActive")));
        assertTrue(initialWarnings.stream().anyMatch(w -> w.contains("findOptional")));
        assertTrue(initialWarnings.stream().anyMatch(w -> w.contains("countAll")));
        assertTrue(initialWarnings.stream().anyMatch(w -> w.contains("insertUser")));
        assertTrue(initialWarnings.stream().anyMatch(w -> w.contains("updateUser")));
        assertTrue(initialWarnings.stream().anyMatch(w -> w.contains("deleteUser")));

        // Annotated, existing, default, static methods must not offer creation intention.
        for (String covered : new String[]{"findExisting", "annotatedSelect", "providerSelect", "defaultHelper", "staticHelper"}) {
            openAt(mapper, covered);
            assertEmpty("Should not offer stub creation for " + covered,
                    myFixture.filterAvailableIntentions(CreateMapperStatementIntention.TEXT));
        }

        // Create stubs via registered intention/quick fix for each missing method.
        for (String missing : new String[]{"listActive", "findOptional", "countAll", "insertUser", "updateUser", "deleteUser"}) {
            openAt(mapper, missing);
            IntentionAction action = myFixture.findSingleIntention(CreateMapperStatementIntention.TEXT);
            myFixture.launchAction(action);
        }

        String xmlText = xml.getText();
        assertTrue(xmlText, xmlText.contains("<select id=\"listActive\" resultType=\"demo.User\">"));
        assertTrue(xmlText, xmlText.contains("<select id=\"findOptional\" resultType=\"demo.User\">"));
        assertTrue(xmlText, xmlText.contains("<select id=\"countAll\" resultType=\"java.lang.Long\">"));
        assertTrue(xmlText, xmlText.contains("<insert id=\"insertUser\">"));
        assertTrue(xmlText, xmlText.contains("<update id=\"updateUser\">"));
        assertTrue(xmlText, xmlText.contains("<delete id=\"deleteUser\">"));

        // Existing statement preserved verbatim.
        assertTrue(xmlText, xmlText.contains("SELECT * FROM users"));

        // All warnings cleared and gutter navigation immediately resolves newly created statement.
        assertEmpty(warnings(mapper));
        PsiElement listActiveLeaf = mapper.findElementAt(mapper.getText().indexOf("listActive"));
        assertNotNull(listActiveLeaf);
        List<RelatedItemLineMarkerInfo<?>> markers = new ArrayList<>();
        MapperLineMarkerProvider provider = LineMarkerProviders.getInstance().allForLanguage(mapper.getLanguage())
                .stream().filter(MapperLineMarkerProvider.class::isInstance)
                .map(MapperLineMarkerProvider.class::cast).findFirst().orElseThrow();
        provider.collectNavigationMarkers(listActiveLeaf, markers);
        assertEquals(1, markers.size());
    }

    public void testMissingMapperXmlDetectionAndSafeGeneration() {
        // 1. Annotation-only @Mapper must NOT trigger missing XML warning.
        PsiFile annoOnly = myFixture.addFileToProject("demo/AnnoOnlyMapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.*;\n"
                        + "@Mapper\n"
                        + "public interface AnnoOnlyMapper {\n"
                        + "  @Select(\"SELECT 1\") int ping();\n"
                        + "  default int helper() { return 1; }\n"
                        + "}\n");
        assertEmpty(warnings(annoOnly));

        // 2. Plain non-@Mapper interface without XML must NOT trigger inspection false positive.
        PsiFile plainService = myFixture.addFileToProject("demo/PlainService.java",
                "package demo; public interface PlainService { User load(); }");
        assertEmpty(warnings(plainService));

        // 3. @Mapper with unannotated methods and no XML IS flagged, and quick fix generates XML.
        PsiFile orderMapper = myFixture.addFileToProject("demo/OrderMapper.java",
                "package demo;\n"
                        + "import java.util.List;\n"
                        + "import org.apache.ibatis.annotations.*;\n"
                        + "@Mapper\n"
                        + "public interface OrderMapper {\n"
                        + "  List<User> findOrders();\n"
                        + "  int deleteOrder(long id);\n"
                        + "  @Select(\"SELECT 1\") int ping();\n"
                        + "  User overloaded(int id);\n"
                        + "  User overloaded(String name);\n"
                        + "  default void local() {}\n"
                        + "}\n");
        List<String> orderWarnings = warnings(orderMapper);
        assertTrue(orderWarnings.stream().anyMatch(w -> w.contains("has no mapper XML file")));

        openAt(orderMapper, "OrderMapper");
        IntentionAction genAction = myFixture.findSingleIntention(GenerateMapperXmlIntention.TEXT);
        myFixture.launchAction(genAction);

        PsiFile generated = orderMapper.getContainingDirectory().findFile("OrderMapper.xml");
        assertNotNull("Expected OrderMapper.xml to be created", generated);
        assertTrue(generated instanceof XmlFile);
        String genText = generated.getText();
        assertTrue(genText, genText.contains("DOCTYPE mapper"));
        assertTrue(genText, genText.contains("namespace=\"demo.OrderMapper\""));
        assertTrue(genText, genText.contains("<select id=\"findOrders\" resultType=\"demo.User\">"));
        assertTrue(genText, genText.contains("<delete id=\"deleteOrder\">"));
        // Annotated, default, and overloaded methods must NOT be emitted.
        assertFalse(genText, genText.contains("id=\"ping\""));
        assertFalse(genText, genText.contains("id=\"local\""));
        assertFalse(genText, genText.contains("id=\"overloaded\""));

        // Once generated, GenerateMapperXmlIntention is no longer offered.
        openAt(orderMapper, "OrderMapper");
        assertEmpty(myFixture.filterAvailableIntentions(GenerateMapperXmlIntention.TEXT));

        // 4. Refuse to overwrite an existing file with the same filename.
        PsiFile blocked = myFixture.addFileToProject("demo/BlockedMapper.java",
                "package demo; import org.apache.ibatis.annotations.Mapper; "
                        + "@Mapper public interface BlockedMapper { User find(); }");
        myFixture.addFileToProject("demo/BlockedMapper.xml", "<unrelated>keep me safe</unrelated>");
        openAt(blocked, "BlockedMapper");
        assertEmpty(myFixture.filterAvailableIntentions(GenerateMapperXmlIntention.TEXT));
    }

    public void testSafetyOnInheritanceOverloadingAndDuplicateNamespaces() {
        // Inheritance: BaseMapper without @Mapper/XML gets no false positive; ChildMapper overriding @Select without re-annotating IS flagged.
        PsiFile base = myFixture.addFileToProject("demo/BaseMapper.java",
                "package demo;\n"
                        + "import org.apache.ibatis.annotations.Select;\n"
                        + "public interface BaseMapper {\n"
                        + "  User findById(long id);\n"
                        + "  @Select(\"SELECT 1\") int checkHealth();\n"
                        + "  User sharedOverload(int a);\n"
                        + "}\n");
        PsiFile child = myFixture.addFileToProject("demo/ChildMapper.java",
                "package demo;\n"
                        + "public interface ChildMapper extends BaseMapper {\n"
                        + "  @Override int checkHealth();\n"
                        + "  User sharedOverload(String b);\n"
                        + "}\n");
        myFixture.addFileToProject("demo/ChildMapper.xml",
                "<mapper namespace='demo.ChildMapper'><select id='findById'/></mapper>");

        assertEmpty(warnings(base));
        List<String> childWarnings = warnings(child);
        assertTrue(childWarnings.stream().anyMatch(w -> w.contains("checkHealth")));
        assertTrue(childWarnings.stream().anyMatch(w -> w.contains("sharedOverload") && w.contains("overloaded")));

        // Inherited overload: ChildMapper.sharedOverload(String) collides with BaseMapper.sharedOverload(int) -> decline creation!
        openAt(child, "sharedOverload");
        assertEmpty(myFixture.filterAvailableIntentions(CreateMapperStatementIntention.TEXT));

        // Duplicate namespace XML files: detect missing statement, but decline automatic insertion (ambiguous target file).
        PsiFile dupMapper = myFixture.addFileToProject("demo/DupNsMapper.java",
                "package demo; public interface DupNsMapper { User inFirst(); User inSecond(); User missingInBoth(); }");
        myFixture.addFileToProject("demo/DupA.xml",
                "<mapper namespace='demo.DupNsMapper'><select id='inFirst'/></mapper>");
        myFixture.addFileToProject("demo/DupB.xml",
                "<mapper namespace='demo.DupNsMapper'><select id='inSecond'/></mapper>");

        List<String> dupWarnings = warnings(dupMapper);
        assertEquals(1, dupWarnings.size());
        assertTrue(dupWarnings.get(0), dupWarnings.get(0).contains("missingInBoth"));
        assertTrue(dupWarnings.get(0), dupWarnings.get(0).contains("multiple mapper XML files"));

        openAt(dupMapper, "missingInBoth");
        assertEmpty(myFixture.filterAvailableIntentions(CreateMapperStatementIntention.TEXT));
    }
}
