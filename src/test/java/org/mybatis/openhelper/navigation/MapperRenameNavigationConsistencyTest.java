package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.TargetElementUtil;
import com.intellij.codeInsight.daemon.LineMarkerProviders;
import com.intellij.codeInsight.daemon.RelatedItemLineMarkerInfo;
import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.template.impl.TemplateManagerImpl;
import com.intellij.codeInsight.template.impl.TemplateState;
import com.intellij.ide.DataManager;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.navigation.GotoRelatedItem;
import com.intellij.openapi.actionSystem.DataContext;
import com.intellij.openapi.actionSystem.IdeActions;
import com.intellij.openapi.actionSystem.KeyboardShortcut;
import com.intellij.openapi.actionSystem.Shortcut;
import javax.swing.KeyStroke;
import java.awt.event.KeyEvent;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.command.undo.UndoManager;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileEditor.FileEditor;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.ui.TestDialog;
import com.intellij.openapi.ui.TestDialogManager;
import com.intellij.openapi.util.TextRange;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.refactoring.BaseRefactoringProcessor;
import com.intellij.refactoring.rename.RenameHandler;
import com.intellij.refactoring.rename.RenameHandlerRegistry;
import com.intellij.refactoring.rename.RenameProcessor;
import com.intellij.refactoring.rename.RenamePsiElementProcessor;
import com.intellij.refactoring.rename.inplace.MemberInplaceRenameHandler;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import java.util.*;

public class MapperRenameNavigationConsistencyTest extends LightJavaCodeInsightFixtureTestCase {

    private PsiFile file(String path, String text) {
        return myFixture.addFileToProject(path, text);
    }

    private void openIfNeeded(PsiFile file) {
        if (myFixture.getFile() == null || !file.getVirtualFile().equals(myFixture.getFile().getVirtualFile())) {
            myFixture.openFileInEditor(file.getVirtualFile());
        }
    }

    private void renameAtCaret(PsiFile file, String token, String newName) {
        openIfNeeded(file);
        int offset = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, offset >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(offset + 1);
        myFixture.renameElementAtCaret(newName);
    }

    private XmlAttributeValue xmlId(PsiFile xmlFile, String token) {
        int offset = xmlFile.getText().indexOf(token);
        assertTrue("XML token not found: " + token, offset >= 0);
        PsiElement leaf = xmlFile.findElementAt(offset);
        assertNotNull(leaf);
        assertTrue(leaf.getParent() instanceof XmlAttributeValue);
        return (XmlAttributeValue) leaf.getParent();
    }

    private PsiMethod findMethod(PsiFile javaFile, String name) {
        PsiClass cls = ((PsiJavaFile) javaFile).getClasses()[0];
        PsiMethod[] methods = cls.findMethodsByName(name, false);
        assertEquals("Expected unique method " + name + " in " + javaFile.getName(), 1, methods.length);
        return methods[0];
    }

    private List<PsiElement> lineMarkerTargets(PsiFile file, String token) {
        int offset = file.getText().indexOf(token);
        assertTrue("Token not found: " + token, offset >= 0);
        PsiElement leaf = file.findElementAt(offset);
        assertNotNull(leaf);
        List<RelatedItemLineMarkerInfo<?>> markers = new ArrayList<>();
        MapperLineMarkerProvider provider = LineMarkerProviders.getInstance().allForLanguage(file.getLanguage())
                .stream().filter(MapperLineMarkerProvider.class::isInstance)
                .map(MapperLineMarkerProvider.class::cast).findFirst().orElseThrow();
        provider.collectNavigationMarkers(leaf, markers);
        List<PsiElement> targets = new ArrayList<>();
        for (RelatedItemLineMarkerInfo<?> marker : markers) {
            for (GotoRelatedItem item : marker.createGotoRelatedItems()) {
                if (item.getElement() != null) targets.add(item.getElement());
            }
        }
        return targets;
    }

    private void assertBidirectionalResolution(PsiFile javaFile, PsiFile xmlFile, String name) {
        PsiMethod method = findMethod(javaFile, name);
        XmlAttributeValue idVal = xmlId(xmlFile, name);
        int start = xmlFile.getText().indexOf(name);
        assertTrue(start >= 0);

        for (int delta = 0; delta < name.length(); delta++) {
            PsiReference ref = xmlFile.findReferenceAt(start + delta);
            assertNotNull("Expected reference at delta=" + delta + " for " + name, ref);
            assertEquals("Expected resolve to " + name + " at delta=" + delta, method, ref.resolve());
            assertEquals(ElementManipulators.getValueTextRange(idVal), ref.getRangeInElement());
        }

        if (myFixture.getFile() != null && xmlFile.getVirtualFile().equals(myFixture.getFile().getVirtualFile())) {
            for (int delta = 0; delta <= name.length(); delta++) {
                int pos = start + delta;
                myFixture.getEditor().getCaretModel().moveToOffset(pos);
                PsiReference editorRef = TargetElementUtil.findReference(myFixture.getEditor(), pos);
                assertNotNull("Expected TargetElementUtil ref at delta=" + delta + " for " + name, editorRef);
                assertEquals("Expected TargetElementUtil resolve at delta=" + delta, method, editorRef.resolve());
            }
        }

        assertEquals(List.of(idVal), MapperIndex.targets(method));
        assertEquals(List.of(idVal), lineMarkerTargets(javaFile, name));
        assertEquals(List.of(method.getNameIdentifier()), lineMarkerTargets(xmlFile, name));
    }

    private void assertUnsaved(PsiFile... files) {
        FileDocumentManager fdm = FileDocumentManager.getInstance();
        Set<Document> unsaved = new HashSet<>(Arrays.asList(fdm.getUnsavedDocuments()));
        for (PsiFile f : files) {
            Document doc = fdm.getCachedDocument(f.getVirtualFile());
            assertNotNull("Expected cached document for " + f.getName(), doc);
            assertTrue("Expected " + f.getName() + " to remain unsaved (no global save)", unsaved.contains(doc));
        }
    }

    public void testXmlRenameToLongerNameImmediatelyNavigatesBidirectionallyWithoutSave() {
        PsiFile javaFile = file("demo/UserMapper.java",
                "package demo;\npublic interface UserMapper {\n    String findUser(long id);\n}\n");
        PsiFile xmlFile = file("UserMapper.xml",
                "<mapper namespace=\"demo.UserMapper\">\n    <select id=\"findUser\">select 1</select>\n</mapper>\n");

        // Pre-warm caches & references before rename
        assertBidirectionalResolution(javaFile, xmlFile, "findUser");

        // Rename from XML without saving or flushing to disk
        renameAtCaret(xmlFile, "findUser", "lookupUser");

        assertUnsaved(javaFile, xmlFile);
        assertFalse("Affected documents should be committed immediately after rename",
                PsiDocumentManager.getInstance(getProject()).hasUncommitedDocuments());
        assertFalse(MapperIndex.contains(getProject(), "demo.UserMapper", "findUser"));
        assertTrue(MapperIndex.contains(getProject(), "demo.UserMapper", "lookupUser"));

        assertBidirectionalResolution(javaFile, xmlFile, "lookupUser");
    }

    public void testCachedReferenceRangeAndResolveStayLiveAfterInPlaceMutation() {
        PsiFile javaFile = file("demo/UserMapper.java",
                "package demo;\npublic interface UserMapper {\n    String findUser();\n}\n");
        PsiFile xmlFile = file("UserMapper.xml",
                "<mapper namespace=\"demo.UserMapper\">\n    <select id=\"findUser\">select 1</select>\n</mapper>\n");

        XmlAttributeValue attrVal = xmlId(xmlFile, "findUser");
        PsiReference[] refsBefore = attrVal.getReferences();
        assertEquals(1, refsBefore.length);
        PsiReference heldRef = refsBefore[0];
        assertEquals(TextRange.create(1, 9), heldRef.getRangeInElement());

        // Grow name in-place: findUser (8) -> lookupUser (10)
        PsiMethod method = findMethod(javaFile, "findUser");
        WriteCommandAction.runWriteCommandAction(getProject(), (Runnable) () -> {
            method.setName("lookupUser");
            heldRef.handleElementRename("lookupUser");
        });
        assertEquals(TextRange.create(1, 11), heldRef.getRangeInElement());
        assertEquals("lookupUser", heldRef.getCanonicalText());
        assertEquals(findMethod(javaFile, "lookupUser"), heldRef.resolve());

        // Shrink name in-place: lookupUser (10) -> id (2)
        PsiMethod lookupMethod = findMethod(javaFile, "lookupUser");
        WriteCommandAction.runWriteCommandAction(getProject(), (Runnable) () -> {
            lookupMethod.setName("id");
            heldRef.handleElementRename("id");
        });
        assertEquals(TextRange.create(1, 3), heldRef.getRangeInElement());
        assertEquals("id", heldRef.getCanonicalText());
        assertEquals(findMethod(javaFile, "id"), heldRef.resolve());

        // Add overload in Java WITHOUT touching XML: held reference must immediately fail closed
        Document javaDoc = PsiDocumentManager.getInstance(getProject()).getDocument(javaFile);
        assertNotNull(javaDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            javaDoc.setText("package demo;\npublic interface UserMapper {\n    String id();\n    String id(int x);\n}\n");
            PsiDocumentManager.getInstance(getProject()).commitDocument(javaDoc);
        });
        assertNull("Held reference must dynamically fail closed on newly introduced overload", heldRef.resolve());
        assertNull("Fresh lookup must also return null on overload", xmlFile.findReferenceAt(xmlFile.getText().indexOf("id=\"id\"") + 4));
    }

    public void testReferenceSurvivesTransientSkewWhenJavaUpdatesAfterXmlWithoutXmlEdit() {
        PsiFile javaFile = file("demo/UserMapper.java",
                "package demo;\npublic interface UserMapper {\n    String findUser();\n}\n");
        PsiFile xmlFile = file("UserMapper.xml",
                "<mapper namespace=\"demo.UserMapper\">\n    <select id=\"lookupUser\">select 1</select>\n</mapper>\n");

        openIfNeeded(xmlFile);
        int offset = xmlFile.getText().indexOf("lookupUser");
        PsiReference refDuringSkew = xmlFile.findReferenceAt(offset + 1);
        assertNotNull("Soft statement reference should exist during transient skew", refDuringSkew);
        assertTrue(refDuringSkew.isSoft());
        assertNull("Unmatched method must resolve to null", refDuringSkew.resolve());

        // Soft unresolved reference must not introduce highlight errors
        List<HighlightInfo> highlights = myFixture.doHighlighting(HighlightSeverity.ERROR);
        assertTrue("Expected no highlight errors for soft unresolved statement id, got: " + highlights,
                highlights.isEmpty());

        // Update Java WITHOUT editing XML
        PsiMethod method = findMethod(javaFile, "findUser");
        WriteCommandAction.runWriteCommandAction(getProject(), (Runnable) () -> method.setName("lookupUser"));

        PsiMethod renamed = findMethod(javaFile, "lookupUser");
        assertEquals("Previously obtained reference should immediately resolve once Java catches up",
                renamed, refDuringSkew.resolve());
        assertBidirectionalResolution(javaFile, xmlFile, "lookupUser");
    }

    public void testConsecutiveRenamesWithoutSaveFromXmlAndJava() {
        PsiFile javaFile = file("demo/UserMapper.java",
                "package demo;\npublic interface UserMapper {\n    String findUser();\n}\n");
        PsiFile caller = file("demo/Caller.java",
                "package demo;\nclass Caller { String run(UserMapper m) { return m.findUser(); } }\n");
        PsiFile xmlFile = file("UserMapper.xml",
                "<mapper namespace=\"demo.UserMapper\">\n    <select id=\"findUser\">select 1</select>\n</mapper>\n");

        // 1. XML -> lookupUser
        renameAtCaret(xmlFile, "findUser", "lookupUser");
        assertUnsaved(javaFile, xmlFile, caller);
        assertBidirectionalResolution(javaFile, xmlFile, "lookupUser");

        // 2. Immediately XML -> fetchUser (without saving or reloading)
        renameAtCaret(xmlFile, "lookupUser", "fetchUser");
        assertUnsaved(javaFile, xmlFile, caller);
        assertBidirectionalResolution(javaFile, xmlFile, "fetchUser");

        // 3. Immediately Java -> loadUser via registered RenameProcessor (without saving)
        PsiMethod fetchMethod = findMethod(javaFile, "fetchUser");
        new RenameProcessor(getProject(), fetchMethod, "loadUser", false, false).run();
        assertUnsaved(javaFile, xmlFile, caller);
        assertBidirectionalResolution(javaFile, xmlFile, "loadUser");

        // 4. Immediately XML -> findUser (back to original name, without saving)
        renameAtCaret(xmlFile, "loadUser", "findUser");
        assertUnsaved(javaFile, xmlFile, caller);
        assertBidirectionalResolution(javaFile, xmlFile, "findUser");
        assertTrue(caller.getText().contains("m.findUser()"));
    }

    public void testUndoAndRedoAfterXmlRenameImmediatelyRestoreBidirectionalNavigationWithoutSave() {
        PsiFile javaFile = file("demo/UserMapper.java",
                "package demo;\npublic interface UserMapper {\n    String findUser();\n}\n");
        PsiFile xmlFile = file("UserMapper.xml",
                "<mapper namespace=\"demo.UserMapper\">\n    <select id=\"findUser\">select 1</select>\n</mapper>\n");

        renameAtCaret(xmlFile, "findUser", "lookupUser");
        assertBidirectionalResolution(javaFile, xmlFile, "lookupUser");

        FileEditor fileEditor = FileEditorManager.getInstance(getProject()).getSelectedEditor(xmlFile.getVirtualFile());
        assertNotNull(fileEditor);
        UndoManager undoManager = UndoManager.getInstance(getProject());
        assertTrue("Expected rename to be undoable", undoManager.isUndoAvailable(fileEditor));

        TestDialog prevDialog = TestDialogManager.setTestDialog(TestDialog.OK);
        try {
            undoManager.undo(fileEditor);
            PsiDocumentManager.getInstance(getProject()).commitAllDocuments();

            assertTrue(javaFile.getText().contains("findUser"));
            assertTrue(xmlFile.getText().contains("id=\"findUser\""));
            assertFalse(MapperIndex.contains(getProject(), "demo.UserMapper", "lookupUser"));
            assertTrue(MapperIndex.contains(getProject(), "demo.UserMapper", "findUser"));
            assertBidirectionalResolution(javaFile, xmlFile, "findUser");

            assertTrue("Expected rename to be redoable", undoManager.isRedoAvailable(fileEditor));
            undoManager.redo(fileEditor);
            PsiDocumentManager.getInstance(getProject()).commitAllDocuments();

            assertUnsaved(javaFile, xmlFile);
            assertTrue(javaFile.getText().contains("lookupUser"));
            assertTrue(xmlFile.getText().contains("id=\"lookupUser\""));
            assertFalse(MapperIndex.contains(getProject(), "demo.UserMapper", "findUser"));
            assertTrue(MapperIndex.contains(getProject(), "demo.UserMapper", "lookupUser"));
            assertBidirectionalResolution(javaFile, xmlFile, "lookupUser");
        } finally {
            TestDialogManager.setTestDialog(prevDialog);
        }
    }

    public void testMultiXmlAndDatabaseIdVariantsImmediatelyNavigateAfterRenameWithoutSave() {
        PsiFile javaFile = file("demo/MultiXmlMapper.java",
                "package demo;\npublic interface MultiXmlMapper {\n    String findUser();\n}\n");
        PsiFile primaryXml = file("MultiXmlPrimary.xml",
                "<mapper namespace=\"demo.MultiXmlMapper\">\n"
                        + "    <select id=\"findUser\" databaseId=\"mysql\">select 1</select>\n"
                        + "    <select id=\"findUser\" databaseId=\"oracle\">select 2</select>\n"
                        + "</mapper>\n");
        PsiFile secondaryXml = file("MultiXmlSecondary.xml",
                "<mapper namespace=\"demo.MultiXmlMapper\">\n"
                        + "    <select id=\"findUser\">select 3</select>\n"
                        + "</mapper>\n");

        renameAtCaret(primaryXml, "findUser", "lookupUser");
        assertUnsaved(javaFile, primaryXml, secondaryXml);

        PsiMethod renamed = findMethod(javaFile, "lookupUser");
        int firstPos = primaryXml.getText().indexOf("lookupUser");
        int secondPos = primaryXml.getText().lastIndexOf("lookupUser");
        assertTrue(firstPos >= 0 && secondPos > firstPos);
        assertEquals(renamed, primaryXml.findReferenceAt(firstPos + 2).resolve());
        assertEquals(renamed, primaryXml.findReferenceAt(secondPos + 2).resolve());
        assertEquals(renamed, secondaryXml.findReferenceAt(secondaryXml.getText().indexOf("lookupUser") + 2).resolve());

        List<XmlAttributeValue> targets = MapperIndex.targets(renamed);
        assertEquals(3, targets.size());
        assertFalse(MapperIndex.contains(getProject(), "demo.MultiXmlMapper", "findUser"));
        assertTrue(MapperIndex.contains(getProject(), "demo.MultiXmlMapper", "lookupUser"));
    }

    public void testInheritedAndOverriddenMapperRenameImmediatelyNavigatesWithoutSave() {
        PsiFile base = file("demo/BaseMapper.java",
                "package demo;\npublic interface BaseMapper {\n    String findUser();\n}\n");
        file("demo/ChildMapper.java",
                "package demo;\npublic interface ChildMapper extends BaseMapper {}\n");
        PsiFile override = file("demo/OverrideMapper.java",
                "package demo;\npublic interface OverrideMapper extends BaseMapper {\n    @Override String findUser();\n}\n");
        PsiFile baseXml = file("BaseMapper.xml",
                "<mapper namespace=\"demo.BaseMapper\"><select id=\"findUser\">select 1</select></mapper>");
        PsiFile childXml = file("ChildMapper.xml",
                "<mapper namespace=\"demo.ChildMapper\"><select id=\"findUser\">select 2</select></mapper>");
        PsiFile overrideXml = file("OverrideMapper.xml",
                "<mapper namespace=\"demo.OverrideMapper\"><select id=\"findUser\">select 3</select></mapper>");

        // Rename from inherited ChildMapper.xml without saving
        renameAtCaret(childXml, "findUser", "lookupUser");
        assertUnsaved(base, override, baseXml, childXml, overrideXml);

        PsiMethod baseMethod = findMethod(base, "lookupUser");
        PsiMethod overrideMethod = findMethod(override, "lookupUser");

        assertEquals(baseMethod, baseXml.findReferenceAt(baseXml.getText().indexOf("lookupUser") + 2).resolve());
        assertEquals(baseMethod, childXml.findReferenceAt(childXml.getText().indexOf("lookupUser") + 2).resolve());
        assertEquals(overrideMethod, overrideXml.findReferenceAt(overrideXml.getText().indexOf("lookupUser") + 2).resolve());

        assertEquals(Set.of(xmlId(baseXml, "lookupUser"), xmlId(childXml, "lookupUser")),
                new HashSet<>(MapperIndex.targets(baseMethod)));
        assertEquals(List.of(xmlId(overrideXml, "lookupUser")), MapperIndex.targets(overrideMethod));

        // Child-only rename on OverrideMapper leaves Base and Child untouched
        new RenameProcessor(getProject(), overrideMethod, "customLookup", false, false).run();
        PsiMethod customMethod = findMethod(override, "customLookup");
        assertEquals(customMethod, overrideXml.findReferenceAt(overrideXml.getText().indexOf("customLookup") + 2).resolve());
        assertEquals(List.of(xmlId(overrideXml, "customLookup")), MapperIndex.targets(customMethod));
        assertEquals(baseMethod, baseXml.findReferenceAt(baseXml.getText().indexOf("lookupUser") + 2).resolve());
        assertEquals(baseMethod, childXml.findReferenceAt(childXml.getText().indexOf("lookupUser") + 2).resolve());
    }

    public void testAmbiguityProtectionPreservedBeforeAndAfterRename() {
        PsiFile overloaded = file("demo/OverloadMapper.java",
                "package demo;\npublic interface OverloadMapper {\n    String findUser();\n    String findUser(int id);\n}\n");
        PsiFile overloadedXml = file("OverloadMapper.xml",
                "<mapper namespace=\"demo.OverloadMapper\"><select id=\"findUser\">select 1</select></mapper>");

        // Ambiguous overload must have no reference
        assertNull(overloadedXml.findReferenceAt(overloadedXml.getText().indexOf("findUser") + 1));

        // Renaming one overload must NOT touch the ambiguous XML statement
        PsiMethod noArg = ((PsiJavaFile) overloaded).getClasses()[0].findMethodsByName("findUser", false)[0];
        new RenameProcessor(getProject(), noArg, "lookupUser", false, false).run();
        assertTrue(overloadedXml.getText().contains("id=\"findUser\""));

        // Once ambiguity is gone, XML immediately resolves to the remaining unique findUser(int) without XML edit
        PsiMethod remaining = findMethod(overloaded, "findUser");
        PsiReference resolvedAfterDisambiguation = overloadedXml.findReferenceAt(overloadedXml.getText().indexOf("findUser") + 1);
        assertNotNull(resolvedAfterDisambiguation);
        assertEquals(remaining, resolvedAfterDisambiguation.resolve());

        // Two unrelated parent interfaces remain ambiguous
        PsiFile first = file("demo/First.java", "package demo; public interface First { void dup(); }");
        file("demo/Second.java", "package demo; public interface Second { void dup(); }");
        file("demo/Dual.java", "package demo; public interface Dual extends First, Second {}");
        PsiFile dualXml = file("Dual.xml", "<mapper namespace=\"demo.Dual\"><select id=\"dup\"/></mapper>");
        assertNull(dualXml.findReferenceAt(dualXml.getText().indexOf("dup") + 1));
        new RenameProcessor(getProject(), findMethod(first, "dup"), "renamed", false, false).run();
        assertTrue(dualXml.getText().contains("id=\"dup\""));

        // Collision protection remains intact
        PsiFile conflictMapper = file("demo/ConflictMapper.java",
                "package demo;\npublic interface ConflictMapper {\n    void findUser();\n    void existing();\n}\n");
        PsiFile conflictXml = file("ConflictMapper.xml",
                "<mapper namespace=\"demo.ConflictMapper\"><select id=\"findUser\"/><select id=\"existing\"/></mapper>");
        try {
            renameAtCaret(conflictXml, "findUser", "existing");
            fail("Expected collision conflict");
        } catch (BaseRefactoringProcessor.ConflictsInTestsException expected) {
            assertTrue(expected.getMessage().contains("Mapper demo.ConflictMapper"));
        }
        assertTrue(conflictMapper.getText().contains("void findUser()"));
        assertTrue(conflictXml.getText().contains("id=\"findUser\""));
    }

    public void testRegisteredMapperRenameProcessorHandlesUnsavedXmlAndRespectsAmbiguity() {
        PsiFile javaFile = file("demo/ProcMapper.java",
                "package demo;\npublic interface ProcMapper {\n    String findUser();\n    String dup();\n    String dup(int x);\n}\n");
        PsiFile xmlFile = file("ProcMapper.xml",
                "<mapper namespace=\"demo.ProcMapper\"><select id=\"findUser\"/><select id=\"dup\"/></mapper>");

        PsiMethod unique = findMethod(javaFile, "findUser");
        RenamePsiElementProcessor processor = RenamePsiElementProcessor.forElement(unique);
        assertTrue("Expected MapperRenameProcessor to be registered first, got: " + processor,
                processor instanceof MapperRenameProcessor);

        Collection<PsiReference> uniqueRefs = processor.findReferences(
                unique, GlobalSearchScope.projectScope(getProject()), false);
        boolean foundXmlRef = false;
        for (PsiReference ref : uniqueRefs) {
            if (ref.getElement() instanceof XmlAttributeValue
                    && "findUser".equals(((XmlAttributeValue) ref.getElement()).getValue())) {
                foundXmlRef = true;
            }
        }
        assertTrue("Expected MapperRenameProcessor.findReferences to include XML statement id", foundXmlRef);

        // Overloaded method must NOT receive XML references from MapperRenameProcessor
        PsiMethod overloaded = ((PsiJavaFile) javaFile).getClasses()[0].findMethodsByName("dup", false)[0];
        Collection<PsiReference> dupRefs = processor.findReferences(
                overloaded, GlobalSearchScope.projectScope(getProject()), false);
        for (PsiReference ref : dupRefs) {
            assertFalse("Overloaded method must not include ambiguous XML id reference",
                    ref.getElement() instanceof XmlAttributeValue);
        }
    }

    private void assertGotoDeclarationNavigatesToJavaMethod(PsiFile expectedJavaFile, String expectedMethodName) {
        myFixture.performEditorAction(IdeActions.ACTION_GOTO_DECLARATION);
        FileEditorManager fem = FileEditorManager.getInstance(getProject());
        VirtualFile[] selected = fem.getSelectedFiles();
        assertTrue("Expected selected editor after GotoDeclarationAction", selected.length > 0);
        assertEquals("Expected GotoDeclarationAction to navigate to " + expectedJavaFile.getName(),
                expectedJavaFile.getVirtualFile(), selected[0]);
        Editor activeEditor = fem.getSelectedTextEditor();
        assertNotNull("Expected active text editor in " + expectedJavaFile.getName(), activeEditor);
        // Navigation must have selected the correct file immediately. Some IDEs
        // enqueue the Java refactoring after closing the XML live template.
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
        while (((PsiJavaFile) expectedJavaFile).getClasses()[0].findMethodsByName(expectedMethodName, false).length == 0
                && System.nanoTime() < deadline) {
            com.intellij.testFramework.PlatformTestUtil.waitForAlarm(10);
        }
        PsiMethod targetMethod = findMethod(expectedJavaFile, expectedMethodName);
        PsiIdentifier nameId = targetMethod.getNameIdentifier();
        assertNotNull(nameId);
        int caretOffset = activeEditor.getCaretModel().getOffset();
        assertTrue("Expected Java caret inside method identifier " + expectedMethodName
                        + ", got offset=" + caretOffset + " range=" + nameId.getTextRange(),
                nameId.getTextRange().containsOffset(caretOffset));
    }

    private void assertGotoDeclarationStaysInFile(PsiFile expectedFile) {
        myFixture.performEditorAction(IdeActions.ACTION_GOTO_DECLARATION);
        VirtualFile[] selected = FileEditorManager.getInstance(getProject()).getSelectedFiles();
        assertTrue("Expected selected editor to remain open", selected.length > 0);
        assertEquals("Expected GotoDeclarationAction to remain in " + expectedFile.getName(),
                expectedFile.getVirtualFile(), selected[0]);
    }

    private void invokeInplaceRenameAndCommit(PsiFile xmlFile, int caretOffset, String newName) {
        myFixture.openFileInEditor(xmlFile.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(caretOffset);
        DataContext dc = DataManager.getInstance().getDataContext(myFixture.getEditor().getContentComponent());
        RenameHandler handler = RenameHandlerRegistry.getInstance().getRenameHandler(dc);
        assertTrue("Expected MemberInplaceRenameHandler for Shift+F6 on XML statement id, got: " + handler,
                handler instanceof MemberInplaceRenameHandler);

        myFixture.performEditorAction(IdeActions.ACTION_RENAME);
        TemplateState state = TemplateManagerImpl.getTemplateState(myFixture.getEditor());
        assertNotNull("Expected active in-place rename template for -> " + newName, state);
        myFixture.type(newName);
        myFixture.type('\n');
        assertNull("Expected in-place rename template to finish on Enter",
                TemplateManagerImpl.getTemplateState(myFixture.getEditor()));
    }

    public void testRenameRecoveryOnlyMatchesConfiguredSingleStroke() {
        int mask = KeyEvent.CTRL_DOWN_MASK;
        KeyStroke target = KeyStroke.getKeyStroke(KeyEvent.VK_F9, mask);
        Shortcut[] shortcuts = {new KeyboardShortcut(target, null)};
        javax.swing.JPanel source = new javax.swing.JPanel();
        KeyEvent press = new KeyEvent(source, KeyEvent.KEY_PRESSED, 1, mask, KeyEvent.VK_F9, KeyEvent.CHAR_UNDEFINED);
        assertTrue(MapperRenameNavigation.matchesShortcut(press, shortcuts));
        assertFalse(MapperRenameNavigation.matchesShortcut(press, new Shortcut[0]));
        assertFalse(MapperRenameNavigation.matchesShortcut(press,
                new Shortcut[]{new KeyboardShortcut(target, KeyStroke.getKeyStroke(KeyEvent.VK_B, mask))}));
        assertFalse(MapperRenameNavigation.matchesShortcut(new KeyEvent(source,
                KeyEvent.KEY_RELEASED, 1, mask, KeyEvent.VK_F9, KeyEvent.CHAR_UNDEFINED), shortcuts));
        assertFalse(MapperRenameNavigation.matchesShortcut(new KeyEvent(source,
                KeyEvent.KEY_PRESSED, 1, 0, KeyEvent.VK_F9, KeyEvent.CHAR_UNDEFINED), shortcuts));
    }

    public void testRealInplaceRenameAndImmediateGotoDeclarationFromValueEndCaretAcrossConsecutiveRenamesAndUndo() {
        TemplateManagerImpl.setTemplateTesting(getTestRootDisposable());
        PsiFile javaFile = file("demo/UserMapper.java",
                "package demo;\npublic interface UserMapper {\n    String lookupUser(long id);\n}\n");
        PsiFile callerFile = file("demo/Caller.java",
                "package demo;\nclass Caller { String run(UserMapper m) { return m.lookupUser(1L); } }\n");
        PsiFile xmlFile = file("UserMapper.xml",
                "<mapper namespace=\"demo.UserMapper\">\n"
                        + "    <select id=\"lookupUser\" databaseId=\"mysql\">select 1</select>\n"
                        + "    <select id=\"lookupUser\" databaseId=\"oracle\">select 2</select>\n"
                        + "</mapper>\n");
        PsiFile extraXml = file("UserMapperExtra.xml",
                "<mapper namespace=\"demo.UserMapper\">\n"
                        + "    <select id='lookupUser'/>\n"
                        + "</mapper>\n");

        // Pre-open both editors like a real IDE session.
        myFixture.openFileInEditor(javaFile.getVirtualFile());
        myFixture.openFileInEditor(xmlFile.getVirtualFile());

        PsiMethod initialMethod = findMethod(javaFile, "lookupUser");
        RenamePsiElementProcessor processor = RenamePsiElementProcessor.forElement(initialMethod);
        assertTrue(processor instanceof MapperRenameProcessor);
        assertTrue(processor.isInplaceRenameSupported());

        PsiDocumentManager pdm = PsiDocumentManager.getInstance(getProject());
        Document xmlDoc = pdm.getDocument(xmlFile);
        Document javaDoc = pdm.getDocument(javaFile);
        assertNotNull(xmlDoc);
        assertNotNull(javaDoc);

        // Consecutive Shift+F6 -> type -> Enter -> immediate Cmd+B from end-of-value caret (right before closing '"').
        String[] sequence = {"fetchUser", "x", "fetchUserByPrimaryKey", "lookupUser"};
        String current = "lookupUser";
        for (String next : sequence) {
            int start = xmlDoc.getText().indexOf("id=\"" + current + "\"") + 4;
            assertTrue("Expected id=\"" + current + "\" in XML", start >= 4);
            int endOfValue = start + current.length();

            invokeInplaceRenameAndCommit(xmlFile, endOfValue, next);

            assertUnsaved(xmlFile);
            assertFalse("XML document should be committed right after Enter", pdm.isUncommited(xmlDoc));
            assertFalse("Java document should be committed right after Enter", pdm.isUncommited(javaDoc));
            int caretAfter = myFixture.getEditor().getCaretModel().getOffset();
            assertEquals("Caret after inplace rename should sit at end of value right before closing quote",
                    '"', xmlDoc.getCharsSequence().charAt(caretAfter));
            assertEquals("Character before caret should be last char of " + next,
                    next.charAt(next.length() - 1), xmlDoc.getCharsSequence().charAt(caretAfter - 1));

            // Immediately invoke real GotoDeclarationAction (Cmd+B) without moving caret or saving.
            assertGotoDeclarationNavigatesToJavaMethod(javaFile, next);
            assertUnsaved(javaFile, callerFile, xmlFile, extraXml);

            assertTrue(callerFile.getText().contains("m." + next + "(1L)"));
            assertTrue(extraXml.getText().contains("id='" + next + "'"));
            assertEquals(3, MapperIndex.targets(findMethod(javaFile, next)).size());
            current = next;
        }

        // Real Undo / Redo from XML WITHOUT manual commitAllDocuments(), followed immediately by GotoDeclarationAction.
        myFixture.openFileInEditor(xmlFile.getVirtualFile());
        FileEditor xmlEditor = FileEditorManager.getInstance(getProject()).getSelectedEditor(xmlFile.getVirtualFile());
        assertNotNull(xmlEditor);
        UndoManager undoManager = UndoManager.getInstance(getProject());
        assertTrue(undoManager.isUndoAvailable(xmlEditor));

        TestDialog prevDialog = TestDialogManager.setTestDialog(TestDialog.OK);
        try {
            // Undo 1: lookupUser -> fetchUserByPrimaryKey
            undoManager.undo(xmlEditor);
            assertTrue("Documents are uncommitted right after raw undo", pdm.isUncommited(xmlDoc) || pdm.isUncommited(javaDoc));
            assertGotoDeclarationNavigatesToJavaMethod(javaFile, "fetchUserByPrimaryKey");

            // Undo 2: fetchUserByPrimaryKey -> x
            myFixture.openFileInEditor(xmlFile.getVirtualFile());
            undoManager.undo(xmlEditor);
            assertGotoDeclarationNavigatesToJavaMethod(javaFile, "x");

            // Redo: x -> fetchUserByPrimaryKey
            myFixture.openFileInEditor(xmlFile.getVirtualFile());
            assertTrue(undoManager.isRedoAvailable(xmlEditor));
            undoManager.redo(xmlEditor);
            assertGotoDeclarationNavigatesToJavaMethod(javaFile, "fetchUserByPrimaryKey");
        } finally {
            TestDialogManager.setTestDialog(prevDialog);
        }
    }

    public void testRealGotoDeclarationAcrossCaretPositionsInheritanceSkewAndNegativeBoundaries() {
        TemplateManagerImpl.setTemplateTesting(getTestRootDisposable());
        PsiFile baseJava = file("demo/BaseMapper.java",
                "package demo;\npublic interface BaseMapper {\n    String lookupUser();\n}\n");
        file("demo/ChildMapper.java",
                "package demo;\npublic interface ChildMapper extends BaseMapper {}\n");
        PsiFile childXml = file("ChildMapper.xml",
                "<mapper namespace=\"demo.ChildMapper\">\n"
                        + "    <select id=\"lookupUser\">select 1</select>\n"
                        + "</mapper>\n");

        PsiDocumentManager pdm = PsiDocumentManager.getInstance(getProject());
        Document childDoc = pdm.getDocument(childXml);
        assertNotNull(childDoc);

        // Positive: real inplace rename from start, middle, and value-end carets on inherited XML -> BaseMapper.
        String cur = "lookupUser";
        String[] nextNames = {"fetchUser", "loadUser", "findUser"};
        int[] relStarts = {0, 4, -1}; // start, middle, end-of-value
        for (int i = 0; i < nextNames.length; i++) {
            int valueStart = childDoc.getText().indexOf("id=\"" + cur + "\"") + 4;
            int offset = relStarts[i] < 0 ? valueStart + cur.length() : valueStart + relStarts[i];
            invokeInplaceRenameAndCommit(childXml, offset, nextNames[i]);
            assertGotoDeclarationNavigatesToJavaMethod(baseJava, nextNames[i]);
            cur = nextNames[i];
        }

        // Negative 1: Caret right after closing quote and at literal end of XML line must stay in XML.
        myFixture.openFileInEditor(childXml.getVirtualFile());
        int idStart = childDoc.getText().indexOf("id=\"findUser\"") + 4;
        int afterClosingQuote = idStart + "findUser".length() + 1;
        int literalLineEnd = childDoc.getLineEndOffset(childDoc.getLineNumber(idStart));
        myFixture.getEditor().getCaretModel().moveToOffset(afterClosingQuote);
        assertGotoDeclarationStaysInFile(childXml);
        myFixture.getEditor().getCaretModel().moveToOffset(literalLineEnd);
        assertGotoDeclarationStaysInFile(childXml);

        // Multiline tag where id="..." ends the line: value-end (before '"') jumps; literal EOL (after '"') stays.
        PsiFile multilineXml = file("MultilineChildMapper.xml",
                "<mapper namespace=\"demo.ChildMapper\">\n"
                        + "    <select\n"
                        + "        id=\"findUser\"\n"
                        + "        resultType=\"String\">select 1</select>\n"
                        + "</mapper>\n");
        myFixture.openFileInEditor(multilineXml.getVirtualFile());
        Document multiDoc = pdm.getDocument(multilineXml);
        assertNotNull(multiDoc);
        int multiIdStart = multiDoc.getText().indexOf("id=\"findUser\"") + 4;
        int multiValueEnd = multiIdStart + "findUser".length();
        int multiLineEnd = multiDoc.getLineEndOffset(multiDoc.getLineNumber(multiIdStart));
        assertEquals(multiValueEnd + 1, multiLineEnd);
        myFixture.getEditor().getCaretModel().moveToOffset(multiLineEnd);
        assertGotoDeclarationStaysInFile(multilineXml);
        myFixture.getEditor().getCaretModel().moveToOffset(multiValueEnd);
        assertGotoDeclarationNavigatesToJavaMethod(baseJava, "findUser");

        // Negative 2: In-flight inplace rename (XML updated, Enter not yet pressed -> Java still has old name)
        // must fail closed (stay in XML, no highlight errors), then immediately navigate once Enter commits.
        myFixture.openFileInEditor(childXml.getVirtualFile());
        myFixture.getEditor().getCaretModel().moveToOffset(idStart + "findUser".length());
        myFixture.performEditorAction(IdeActions.ACTION_RENAME);
        TemplateState inFlight = TemplateManagerImpl.getTemplateState(myFixture.getEditor());
        assertNotNull(inFlight);
        myFixture.type("pendingRename");
        assertTrue(childDoc.getText().contains("id=\"pendingRename\""));
        assertTrue(baseJava.getText().contains("findUser"));
        assertGotoDeclarationStaysInFile(childXml);
        List<HighlightInfo> skewErrors = myFixture.doHighlighting(HighlightSeverity.ERROR);
        assertTrue("Transient skew must not produce error highlights: " + skewErrors, skewErrors.isEmpty());

        // Complete the in-flight rename with Enter -> immediate Cmd+B navigates to BaseMapper.pendingRename.
        myFixture.type('\n');
        assertNull(TemplateManagerImpl.getTemplateState(myFixture.getEditor()));
        assertGotoDeclarationNavigatesToJavaMethod(baseJava, "pendingRename");

        // Negative 3: Uncommitted Java document with committed XML document is committed by GotoDeclarationAction.
        myFixture.openFileInEditor(childXml.getVirtualFile());
        Document baseDoc = pdm.getDocument(baseJava);
        assertNotNull(baseDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            childDoc.setText(childDoc.getText().replace("pendingRename", "committedXmlOnly"));
            pdm.commitDocument(childDoc);
            baseDoc.setText(baseDoc.getText().replace("pendingRename", "committedXmlOnly"));
        });
        assertFalse(pdm.isUncommited(childDoc));
        assertTrue(pdm.isUncommited(baseDoc));
        int newStart = childDoc.getText().indexOf("id=\"committedXmlOnly\"") + 4;
        myFixture.getEditor().getCaretModel().moveToOffset(newStart + "committedXmlOnly".length());
        assertGotoDeclarationNavigatesToJavaMethod(baseJava, "committedXmlOnly");
        assertFalse(pdm.isUncommited(baseDoc));

        // Negative 4: Overloaded statement ID must stay in XML under real GotoDeclarationAction.
        file("demo/OverloadGotoMapper.java",
                "package demo;\npublic interface OverloadGotoMapper {\n    String dup();\n    String dup(int id);\n}\n");
        PsiFile overloadXml = file("OverloadGotoMapper.xml",
                "<mapper namespace=\"demo.OverloadGotoMapper\">\n"
                        + "    <select id=\"dup\">select 1</select>\n"
                        + "</mapper>\n");
        myFixture.openFileInEditor(overloadXml.getVirtualFile());
        int dupStart = overloadXml.getText().indexOf("id=\"dup\"") + 4;
        myFixture.getEditor().getCaretModel().moveToOffset(dupStart + "dup".length());
        assertNull(overloadXml.findReferenceAt(dupStart + 1));
        assertGotoDeclarationStaysInFile(overloadXml);
    }
}
