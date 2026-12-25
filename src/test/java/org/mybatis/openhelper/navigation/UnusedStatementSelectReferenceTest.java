package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.CommandProcessor;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Safety tests for {@link MapperUsageAnalyzer}: statements referenced only through XML
 * {@code select="..."} attributes (association / collection / arg / idArg / case) must never be reported
 * unused or offered for deletion; every uncertain situation fails closed.
 */
public class UnusedStatementSelectReferenceTest extends LightJavaCodeInsightFixtureTestCase {
    private static final String DELETE_STATEMENT = "Delete unused MyBatis statement";

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package demo; public class User { private Long id; }");
        myFixture.addClass("package demo; public interface RefMapper { User rootMethod(); }");
        myFixture.addClass("package demo; public interface OtherMapper { User otherRoot(); }");
        myFixture.enableInspections(new UnusedMapperElementInspection());
    }

    private List<String> unusedWarnings(PsiFile file) {
        myFixture.openFileInEditor(file.getVirtualFile());
        return myFixture.doHighlighting().stream()
                .filter(h -> h.getDescription() != null && h.getDescription().startsWith("Unused MyBatis "))
                .map(HighlightInfo::getDescription)
                .sorted()
                .collect(Collectors.toList());
    }

    private static XmlTag statement(PsiFile file, String id) {
        XmlTag root = ((XmlFile) file).getRootTag();
        assertNotNull(root);
        for (XmlTag sub : root.getSubTags()) {
            if (id.equals(sub.getAttributeValue("id"))) return sub;
        }
        throw new AssertionError("No tag with id " + id);
    }

    private void editWithoutCommit(PsiFile file, String find, String replacement) {
        PsiDocumentManager psiDocs = PsiDocumentManager.getInstance(getProject());
        psiDocs.commitAllDocuments();
        Document doc = FileDocumentManager.getInstance().getDocument(file.getVirtualFile());
        assertNotNull(doc);
        CommandProcessor.getInstance().runUndoTransparentAction(() ->
                ApplicationManager.getApplication().runWriteAction(() -> {
                    int i = doc.getText().indexOf(find);
                    assertTrue("missing <" + find + ">", i >= 0);
                    doc.replaceString(i, i + find.length(), replacement);
                }));
        assertTrue("edit must stay uncommitted", psiDocs.isUncommited(doc));
    }

    private String refMapperXmlWithNestedSelects() {
        return "<mapper namespace='demo.RefMapper'>\n"
                + "  <resultMap id='rm' type='demo.User'>\n"
                + "    <constructor>\n"
                + "      <idArg column='b' select='demo.RefMapper.idArgTarget'/>\n"
                + "      <arg column='a' select='argTarget'/>\n"
                + "    </constructor>\n"
                + "    <association property='x' column='c' select='assocTarget'/>\n"
                + "    <collection property='y' column='d' select=' collTarget '/>\n"
                + "    <discriminator column='k'>\n"
                + "      <case value='1'><association property='z' column='e' select='caseTarget'/></case>\n"
                + "    </discriminator>\n"
                + "  </resultMap>\n"
                + "  <select id='rootMethod' resultMap='rm'>SELECT 1</select>\n"
                + "  <select id='argTarget'>SELECT 2</select>\n"
                + "  <select id='idArgTarget'>SELECT 3</select>\n"
                + "  <select id='assocTarget'>SELECT 4</select>\n"
                + "  <select id='collTarget'>SELECT 5</select>\n"
                + "  <select id='caseTarget'>SELECT 6</select>\n"
                + "  <select id='orphan'>SELECT 7</select>\n"
                + "</mapper>\n";
    }

    public void testStatementsReachedOnlyThroughNestedXmlSelectAttributesAreNeverReportedUnused() {
        PsiFile xml = myFixture.addFileToProject("RefMapper.xml", refMapperXmlWithNestedSelects());
        // Positive control: the truly unreferenced statement IS reported; all five select targets are not.
        assertEquals(List.of("Unused MyBatis statement 'orphan'"), unusedWarnings(xml));
        for (String id : List.of("argTarget", "idArgTarget", "assocTarget", "collTarget", "caseTarget")) {
            assertNull(id, MapperUsageAnalyzer.classifyUnused(statement(xml, id)));
            assertFalse(id, MapperUsageAnalyzer.safeDelete(statement(xml, id)));
            assertTrue(id + " must still exist", statement(xml, id).isValid());
        }
        assertEquals(MapperUsageAnalyzer.UnusedKind.STATEMENT, MapperUsageAnalyzer.classifyUnused(statement(xml, "orphan")));
    }

    public void testNoDeleteIntentionIsOfferedForReferencedStatementButIsForOrphan() {
        PsiFile xml = myFixture.addFileToProject("RefMapper.xml", refMapperXmlWithNestedSelects());
        myFixture.openFileInEditor(xml.getVirtualFile());
        myFixture.doHighlighting();
        for (String id : List.of("argTarget", "caseTarget", "collTarget")) {
            myFixture.getEditor().getCaretModel().moveToOffset(xml.getText().indexOf("id='" + id + "'") + 5);
            assertEmpty(id, myFixture.filterAvailableIntentions(DELETE_STATEMENT));
        }
        myFixture.getEditor().getCaretModel().moveToOffset(xml.getText().indexOf("id='orphan'") + 5);
        myFixture.launchAction(myFixture.findSingleIntention(DELETE_STATEMENT));
        String after = xml.getText();
        assertFalse(after, after.contains("id='orphan'"));
        for (String id : List.of("argTarget", "idArgTarget", "assocTarget", "collTarget", "caseTarget", "rootMethod")) {
            assertTrue(id, after.contains("id='" + id + "'"));
        }
    }

    public void testQualifiedReferencesFromOtherMapperFilesProtectTheTarget() {
        PsiFile target = myFixture.addFileToProject("RefMapper.xml",
                "<mapper namespace='demo.RefMapper'>\n"
                        + "  <select id='rootMethod'>SELECT 1</select>\n"
                        + "  <select id='crossTarget'>SELECT 2</select>\n"
                        + "  <select id='stillOrphan'>SELECT 3</select>\n"
                        + "</mapper>\n");
        myFixture.addFileToProject("OtherMapper.xml",
                "<mapper namespace='demo.OtherMapper'>\n"
                        + "  <resultMap id='orm' type='demo.User'>\n"
                        + "    <collection property='c' column='id' select='demo.RefMapper.crossTarget'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='otherRoot' resultMap='orm'>SELECT 9</select>\n"
                        + "</mapper>\n");
        assertEquals(List.of("Unused MyBatis statement 'stillOrphan'"), unusedWarnings(target));
        assertNull(MapperUsageAnalyzer.classifyUnused(statement(target, "crossTarget")));
    }

    public void testShortNameReferenceFromAnotherNamespaceFailsClosed() {
        PsiFile target = myFixture.addFileToProject("RefMapper.xml",
                "<mapper namespace='demo.RefMapper'>\n"
                        + "  <select id='rootMethod'>SELECT 1</select>\n"
                        + "  <select id='sharedShort'>SELECT 2</select>\n"
                        + "</mapper>\n");
        myFixture.addFileToProject("OtherMapper.xml",
                "<mapper namespace='demo.OtherMapper'>\n"
                        + "  <resultMap id='orm' type='demo.User'><association property='a' select='sharedShort'/></resultMap>\n"
                        + "  <select id='otherRoot' resultMap='orm'>SELECT 9</select>\n"
                        + "</mapper>\n");
        // MyBatis can resolve unqualified names across namespaces; ambiguity => do not report.
        assertNull(MapperUsageAnalyzer.classifyUnused(statement(target, "sharedShort")));
        assertEmpty(unusedWarnings(target));
    }

    public void testDynamicBlankOrMalformedSelectValuesDisableUnusedReportingEverywhere() {
        for (String badSelect : new String[]{"${dyn}", "find#{x}", "", "   ", "a..b", ".lead", "trail.", "two words"}) {
            PsiFile target = myFixture.addFileToProject("Dyn" + Math.abs(badSelect.hashCode()) + "/RefMapper.xml",
                    "<mapper namespace='demo.RefMapper'>\n"
                            + "  <select id='rootMethod'>SELECT 1</select>\n"
                            + "  <select id='maybeUsed'>SELECT 2</select>\n"
                            + "</mapper>\n");
            PsiFile other = myFixture.addFileToProject("Dyn" + Math.abs(badSelect.hashCode()) + "/OtherMapper.xml",
                    "<mapper namespace='demo.OtherMapper'>\n"
                            + "  <resultMap id='orm' type='demo.User'><association property='a' select=\""
                            + badSelect + "\"/></resultMap>\n"
                            + "  <select id='otherRoot' resultMap='orm'>SELECT 9</select>\n"
                            + "</mapper>\n");
            assertNull("select=<" + badSelect + ">", MapperUsageAnalyzer.classifyUnused(statement(target, "maybeUsed")));
            assertFalse(MapperUsageAnalyzer.safeDelete(statement(target, "maybeUsed")));
            assertTrue(statement(target, "maybeUsed").isValid());
            // Remove the offender so the next iteration starts from a clean project.
            com.intellij.openapi.application.WriteAction.runAndWait(() -> {
                target.delete();
                other.delete();
            });
        }
    }

    public void testDuplicateDefinitionsAndDatabaseIdVariantsAreNeverReported() {
        PsiFile a = myFixture.addFileToProject("RefMapper.xml",
                "<mapper namespace='demo.RefMapper'>\n"
                        + "  <select id='rootMethod'>SELECT 1</select>\n"
                        + "  <select id='dupAcrossFiles'>SELECT 2</select>\n"
                        + "  <select id='dupInFile'>SELECT 3</select>\n"
                        + "  <select id='dupInFile'>SELECT 4</select>\n"
                        + "  <select id='dbVariant' databaseId='mysql'>SELECT 5</select>\n"
                        + "  <select id='dbVariant' databaseId='oracle'>SELECT 6</select>\n"
                        + "  <select id='soloDbId' databaseId='mysql'>SELECT 7</select>\n"
                        + "  <select id='plainOrphan'>SELECT 8</select>\n"
                        + "</mapper>\n");
        myFixture.addFileToProject("RefMapperExt.xml",
                "<mapper namespace='demo.RefMapper'>\n"
                        + "  <select id='dupAcrossFiles'>SELECT 20</select>\n"
                        + "</mapper>\n");
        assertEquals(List.of("Unused MyBatis statement 'plainOrphan'"), unusedWarnings(a));
        for (String id : List.of("dupAcrossFiles", "dupInFile", "dbVariant", "soloDbId")) {
            assertNull(id, MapperUsageAnalyzer.classifyUnused(statement(a, id)));
            assertFalse(id, MapperUsageAnalyzer.safeDelete(statement(a, id)));
        }
    }

    public void testUncommittedEditInAnotherMapperThatAddsAReferenceProtectsTheTarget() {
        PsiFile target = myFixture.addFileToProject("RefMapper.xml",
                "<mapper namespace='demo.RefMapper'>\n"
                        + "  <select id='rootMethod'>SELECT 1</select>\n"
                        + "  <select id='lateTarget'>SELECT 2</select>\n"
                        + "</mapper>\n");
        PsiFile other = myFixture.addFileToProject("OtherMapper.xml",
                "<mapper namespace='demo.OtherMapper'>\n"
                        + "  <resultMap id='orm' type='demo.User'>\n"
                        + "    <association property='a' column='id' select='demo.OtherMapper.otherRoot'/>\n"
                        + "  </resultMap>\n"
                        + "  <select id='otherRoot' resultMap='orm'>SELECT 9</select>\n"
                        + "</mapper>\n");
        XmlTag lateTarget = statement(target, "lateTarget");
        assertEquals(MapperUsageAnalyzer.UnusedKind.STATEMENT, MapperUsageAnalyzer.classifyUnused(lateTarget));

        editWithoutCommit(other, "demo.OtherMapper.otherRoot", "demo.RefMapper.lateTarget");
        assertNull("uncommitted reference must protect target", MapperUsageAnalyzer.classifyUnused(lateTarget));
        assertFalse(MapperUsageAnalyzer.safeDelete(lateTarget));
        assertTrue(lateTarget.isValid());

        // Committing keeps the same answer; reverting the edit (uncommitted) invalidates the cache again.
        PsiDocumentManager.getInstance(getProject()).commitAllDocuments();
        assertNull(MapperUsageAnalyzer.classifyUnused(statement(target, "lateTarget")));
        editWithoutCommit(other, "demo.RefMapper.lateTarget", "demo.OtherMapper.otherRoot");
        assertEquals(MapperUsageAnalyzer.UnusedKind.STATEMENT,
                MapperUsageAnalyzer.classifyUnused(statement(target, "lateTarget")));
    }

    public void testUncommittedEditThatRemovesTheOnlyReferenceIsReflectedAndTargetFileEditsFailClosed() {
        PsiFile target = myFixture.addFileToProject("RefMapper.xml",
                "<mapper namespace='demo.RefMapper'>\n"
                        + "  <resultMap id='rm' type='demo.User'><association property='a' select='viaAssoc'/></resultMap>\n"
                        + "  <select id='rootMethod' resultMap='rm'>SELECT 1</select>\n"
                        + "  <select id='viaAssoc'>SELECT 2</select>\n"
                        + "</mapper>\n");
        assertNull(MapperUsageAnalyzer.classifyUnused(statement(target, "viaAssoc")));

        // Editing the target's own file without commit: nothing is reported/deletable until committed.
        editWithoutCommit(target, "SELECT 2", "SELECT 22");
        assertNull(MapperUsageAnalyzer.classifyUnused(statement(target, "viaAssoc")));
        PsiDocumentManager.getInstance(getProject()).commitAllDocuments();
        assertNull(MapperUsageAnalyzer.classifyUnused(statement(target, "viaAssoc")));

        // Removing the reference (committed) makes it genuinely unused.
        editWithoutCommit(target, "<association property='a' select='viaAssoc'/>", "");
        PsiDocumentManager.getInstance(getProject()).commitAllDocuments();
        assertEquals(MapperUsageAnalyzer.UnusedKind.STATEMENT,
                MapperUsageAnalyzer.classifyUnused(statement(target, "viaAssoc")));
    }

    public void testUncommittedJavaEditReferencingStatementByStringProtectsIt() {
        PsiFile target = myFixture.addFileToProject("RefMapper.xml",
                "<mapper namespace='demo.RefMapper'>\n"
                        + "  <select id='rootMethod'>SELECT 1</select>\n"
                        + "  <select id='byJavaString'>SELECT 2</select>\n"
                        + "</mapper>\n");
        PsiFile dao = myFixture.addFileToProject("demo/Dao.java",
                "package demo;\n"
                        + "public class Dao {\n"
                        + "  void run(Object sqlSession) { String s = \"nothing\"; }\n"
                        + "}\n");
        assertEquals(MapperUsageAnalyzer.UnusedKind.STATEMENT,
                MapperUsageAnalyzer.classifyUnused(statement(target, "byJavaString")));
        editWithoutCommit(dao, "\"nothing\"", "\"demo.RefMapper.byJavaString\"");
        assertNull(MapperUsageAnalyzer.classifyUnused(statement(target, "byJavaString")));
    }

    public void testSyntaxBrokenMapperAnywhereDisablesAllReporting() {
        PsiFile target = myFixture.addFileToProject("RefMapper.xml",
                "<mapper namespace='demo.RefMapper'>\n"
                        + "  <select id='rootMethod'>SELECT 1</select>\n"
                        + "  <select id='orphan'>SELECT 2</select>\n"
                        + "</mapper>\n");
        assertEquals(MapperUsageAnalyzer.UnusedKind.STATEMENT, MapperUsageAnalyzer.classifyUnused(statement(target, "orphan")));
        myFixture.addFileToProject("BrokenMapper.xml",
                "<mapper namespace='demo.OtherMapper'>\n"
                        + "  <resultMap id='orm' type='demo.User'><association property='a' select='demo.RefMapper.orphan'/>\n"
                        + "</mapper>\n");
        assertNull(MapperUsageAnalyzer.classifyUnused(statement(target, "orphan")));
    }
}
