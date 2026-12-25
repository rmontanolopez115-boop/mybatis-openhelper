package org.mybatis.openhelper.codegen;

import com.intellij.openapi.application.WriteAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.event.DocumentEvent;
import com.intellij.openapi.editor.event.DocumentListener;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.vfs.VirtualFileManager;
import com.intellij.psi.PsiDirectory;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Real-fixture tests for {@link SafeChangeApplier}: whole-set pre-validation (nothing is written when any
 * entry is bad) and rollback that is strictly limited to what the failed attempt itself created/modified.
 */
public class SafeChangeApplierAtomicityTest extends LightJavaCodeInsightFixtureTestCase {
    private PsiFile keep;
    private PsiFile fileA;
    private PsiFile fileB;
    private PsiDirectory genDir;
    private final Throwable[] sabotageError = new Throwable[1];
    /** Documents are weakly cached by the platform; keep the sabotaged ones alive so the listener stays attached. */
    private final List<Document> pinnedDocs = new ArrayList<>();

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        keep = myFixture.addFileToProject("gen/keep.txt", "keep-me");
        fileA = myFixture.addFileToProject("gen/A.txt", "A-original");
        fileB = myFixture.addFileToProject("gen/B.txt", "B-original");
        genDir = keep.getContainingDirectory();
        assertNotNull(genDir);
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            pinnedDocs.clear();
            SafeChangeApplier.setTestDecision(getProject(), null);
        } finally {
            super.tearDown();
        }
    }

    private static String text(@NotNull VirtualFile vf) {
        Document doc = FileDocumentManager.getInstance().getDocument(vf);
        assertNotNull(doc);
        return doc.getText();
    }

    private GenerationPlan.FileChange modify(PsiFile file, String after) {
        VirtualFile vf = file.getVirtualFile();
        return GenerationPlan.FileChange.modifyFile(vf, text(vf), after, "modify " + file.getName());
    }

    private GenerationPlan.FileChange create(PsiDirectory base, List<String> subDirs, String name, String content) {
        return GenerationPlan.FileChange.createFile(base, subDirs, name, content, "create " + name);
    }

    private SafeChangeApplier.ApplyResult apply(GenerationPlan.FileChange... changes) {
        List<GenerationPlan.FileChange> list = new ArrayList<>();
        Collections.addAll(list, changes);
        return SafeChangeApplier.apply(getProject(), GenerationPlan.ready("test", "test", list, List.of()));
    }

    private void assertFailedWith(SafeChangeApplier.ApplyResult result, String fragment) {
        assertFalse("Expected failure", result.applied);
        assertNotNull(result.error);
        assertTrue("Error <" + result.error + "> should mention <" + fragment + ">", result.error.contains(fragment));
        assertTrue(result.touchedFiles.isEmpty());
    }

    private void assertUntouched() {
        assertEquals("keep-me", text(keep.getVirtualFile()));
        assertEquals("A-original", text(fileA.getVirtualFile()));
        assertEquals("B-original", text(fileB.getVirtualFile()));
        assertNotNull(genDir.getVirtualFile().findChild("keep.txt"));
    }

    // ---------------------------------------------------------------- pre-validation of the whole set

    public void testDuplicateCreatePathsAreRejectedBeforeAnythingIsWritten() {
        SafeChangeApplier.ApplyResult result = apply(
                create(genDir, List.of("sub"), "N.txt", "one"),
                create(genDir, List.of("sub"), "N.txt", "two"));
        assertFailedWith(result, "Duplicate target path");
        assertNull(genDir.getVirtualFile().findChild("sub"));
        assertUntouched();
    }

    public void testFileVersusDirectoryConflictsInEitherOrderAreRejected() {
        SafeChangeApplier.ApplyResult fileFirst = apply(
                create(genDir, List.of(), "clash.txt", "I am a file"),
                create(genDir, List.of("clash.txt"), "inner.txt", "I need clash as a dir"));
        assertFailedWith(fileFirst, "Conflicting");
        assertNull(genDir.getVirtualFile().findChild("clash.txt"));

        SafeChangeApplier.ApplyResult dirFirst = apply(
                create(genDir, List.of("clash.txt"), "inner.txt", "I need clash as a dir"),
                create(genDir, List.of(), "clash.txt", "I am a file"));
        assertFailedWith(dirFirst, "Conflicting");
        assertNull(genDir.getVirtualFile().findChild("clash.txt"));
        assertUntouched();
    }

    public void testModifyAndCreateOfTheSamePathAndDuplicateModifyAreRejected() {
        SafeChangeApplier.ApplyResult dupModify = apply(
                modify(fileA, "A-1"),
                modify(fileA, "A-2"));
        assertFailedWith(dupModify, "Duplicate target path");

        SafeChangeApplier.ApplyResult modifyThenCreate = apply(
                modify(fileA, "A-3"),
                create(genDir, List.of(), "A.txt", "collides with the modified file"));
        assertFalse(modifyThenCreate.applied);
        assertUntouched();
    }

    public void testInvalidPathSegmentsAreRejectedAndNothingIsCreated() {
        String[][] badSubDirs = {{".."}, {"."}, {"a/b"}, {"a\\b"}, {" lead"}, {"trail "}, {""}, {"ok", "../esc"}, {"c:d"}};
        for (String[] segments : badSubDirs) {
            SafeChangeApplier.ApplyResult result = apply(
                    create(genDir, List.of("good-before"), "Fine.txt", "fine"),
                    create(genDir, List.of(segments), "X.txt", "x"));
            assertFalse("Segments " + List.of(segments) + " must be rejected", result.applied);
            assertNotNull(result.error);
            assertNull("no partial directory for " + List.of(segments), genDir.getVirtualFile().findChild("good-before"));
        }
        for (String badName : new String[]{"a/b.txt", "..", ".", "", " pad.txt", "bad\u0000.txt"}) {
            SafeChangeApplier.ApplyResult result = apply(create(genDir, List.of("good-before"), badName, "x"));
            assertFalse("File name <" + badName + "> must be rejected", result.applied);
            assertNull(genDir.getVirtualFile().findChild("good-before"));
        }
        assertUntouched();
    }

    public void testRefusesToOverwriteExistingFileOrUseFileAsDirectory() {
        SafeChangeApplier.ApplyResult overwrite = apply(
                create(genDir, List.of("fresh"), "Z.txt", "z"),
                create(genDir, List.of(), "keep.txt", "overwritten!"));
        assertFailedWith(overwrite, "Refusing to overwrite");
        assertNull(genDir.getVirtualFile().findChild("fresh"));

        SafeChangeApplier.ApplyResult fileAsDir = apply(
                create(genDir, List.of("keep.txt"), "child.txt", "x"));
        assertFailedWith(fileAsDir, "collides with existing file");
        assertUntouched();
    }

    public void testStaleSnapshotOfLaterFileBlocksEarlierValidChanges() {
        GenerationPlan.FileChange createNew = create(genDir, List.of("newdir"), "New.txt", "new");
        GenerationPlan.FileChange goodA = modify(fileA, "A-changed");
        GenerationPlan.FileChange staleB = GenerationPlan.FileChange.modifyFile(
                fileB.getVirtualFile(), "B-what-the-preview-saw", "B-changed", "stale");
        SafeChangeApplier.ApplyResult result = apply(createNew, goodA, staleB);
        assertFailedWith(result, "changed since preview");
        assertNull(genDir.getVirtualFile().findChild("newdir"));
        assertUntouched();
    }

    public void testReadOnlyLaterFileBlocksEarlierValidChanges() throws IOException {
        VirtualFile vfB = fileB.getVirtualFile();
        WriteAction.runAndWait(() -> vfB.setWritable(false));
        try {
            SafeChangeApplier.ApplyResult result = apply(
                    create(genDir, List.of("newdir"), "New.txt", "new"),
                    modify(fileA, "A-changed"),
                    modify(fileB, "B-changed"));
            assertFalse(result.applied);
            assertNotNull(result.error);
            assertNull(genDir.getVirtualFile().findChild("newdir"));
            assertEquals("A-original", text(fileA.getVirtualFile()));
            assertEquals("B-original", text(vfB));
        } finally {
            WriteAction.runAndWait(() -> vfB.setWritable(true));
        }
    }

    public void testTargetDirectoryOutsideContentRootIsRejected() throws IOException {
        VirtualFile root = VirtualFileManager.getInstance().findFileByUrl("temp:///");
        assertNotNull(root);
        VirtualFile outside = WriteAction.computeAndWait(() -> VfsUtil.createDirectoryIfMissing(root, "outside-content"));
        assertNotNull(outside);
        PsiDirectory outsideDir = getPsiManager().findDirectory(outside);
        assertNotNull(outsideDir);
        SafeChangeApplier.ApplyResult result = apply(
                modify(fileA, "A-changed"),
                create(outsideDir, List.of(), "Leak.txt", "leak"));
        assertFailedWith(result, "outside project content root");
        assertNull(outside.findChild("Leak.txt"));
        assertUntouched();
    }

    public void testCancelledPreviewWritesNothing() {
        SafeChangeApplier.setTestDecision(getProject(), SafeChangeApplier.PreviewDecision.CANCEL);
        GenerationPlan plan = GenerationPlan.ready("t", "t", List.of(
                create(genDir, List.of("c"), "C.txt", "c"), modify(fileA, "A-changed")), List.of());
        SafeChangeApplier.ApplyResult result = SafeChangeApplier.previewAndApply(getProject(), plan);
        assertTrue(result.cancelled);
        assertFalse(result.applied);
        assertNull(genDir.getVirtualFile().findChild("c"));
        assertUntouched();
    }

    // ---------------------------------------------------------------- mid-apply failure + rollback scope

    /** Runs {@code onFirstChange} exactly once, the first time {@code doc} is changed (inside the apply write action). */
    private void sabotageOnFirstChange(PsiFile target, Runnable onFirstChange) {
        Document doc = FileDocumentManager.getInstance().getDocument(target.getVirtualFile());
        assertNotNull(doc);
        pinnedDocs.add(doc);
        boolean[] fired = new boolean[1];
        doc.addDocumentListener(new DocumentListener() {
            @Override
            public void documentChanged(@NotNull DocumentEvent event) {
                if (!fired[0]) {
                    fired[0] = true;
                    try {
                        onFirstChange.run();
                    } catch (Throwable t) {
                        sabotageError[0] = t;
                    }
                }
            }
        }, getTestRootDisposable());
    }

    public void testMidApplyFailureRollsBackOnlyThisAttemptsFilesDirectoriesAndEdits() {
        // A pre-existing file in an existing directory that the plan never mentions must survive.
        PsiFile unrelated = myFixture.addFileToProject("gen/unrelated.txt", "unrelated");
        VirtualFile vfB = fileB.getVirtualFile();
        // Simulates an external actor flipping B read-only after validation but before B is reached.
        sabotageOnFirstChange(fileA, () -> {
            try {
                vfB.setWritable(false);
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        try {
            SafeChangeApplier.ApplyResult result = apply(
                    create(genDir, List.of("newdir", "deep"), "N1.txt", "n1"),
                    create(genDir, List.of("newdir"), "N2.txt", "n2"),
                    modify(fileA, "A-changed"),
                    modify(fileB, "B-changed"));
            assertFalse("Apply must fail when B turns read-only mid-way", result.applied);
            assertNotNull(result.error);
            assertTrue(result.error, result.error.contains("no longer writable"));
            assertTrue(result.touchedFiles.isEmpty());
            // Everything this attempt created is gone (files first, then now-empty directories)...
            assertNull("newly created directory must be removed", genDir.getVirtualFile().findChild("newdir"));
            // ...everything it modified is restored...
            assertEquals("A-original", text(fileA.getVirtualFile()));
            assertEquals("B-original", text(vfB));
            // ...and nothing else was touched or deleted.
            assertEquals("keep-me", text(keep.getVirtualFile()));
            assertEquals("unrelated", text(unrelated.getVirtualFile()));
            assertNotNull(genDir.getVirtualFile().findChild("keep.txt"));
            assertNotNull(genDir.getVirtualFile().findChild("unrelated.txt"));
        } finally {
            try {
                WriteAction.runAndWait(() -> vfB.setWritable(true));
            } catch (IOException ignored) {
                // best effort
            }
        }
    }

    public void testRollbackNeverDeletesAFileCreatedByAnotherActorAtTheSamePath() {
        // After A has been written, "someone else" creates gen/Late.txt; our later CREATE of that path must
        // refuse, roll back A and the directory we made - and must NOT delete the foreign Late.txt.
        VirtualFile gen = genDir.getVirtualFile();
        sabotageOnFirstChange(fileA, () -> {
            try {
                VirtualFile late = gen.createChildData(this, "Late.txt");
                VfsUtil.saveText(late, "foreign content");
            } catch (IOException e) {
                throw new IllegalStateException(e);
            }
        });
        SafeChangeApplier.ApplyResult result = apply(
                create(genDir, List.of("mine"), "Mine.txt", "mine"),
                modify(fileA, "A-changed"),
                create(genDir, List.of(), "Late.txt", "ours"));
        assertNull("sabotage action failed: " + sabotageError[0], sabotageError[0]);
        assertFailedWith(result, "Refusing to overwrite");
        assertEquals("A-original", text(fileA.getVirtualFile()));
        assertNull("our directory is rolled back", gen.findChild("mine"));
        VirtualFile late = gen.findChild("Late.txt");
        assertNotNull("foreign file must survive rollback", late);
        assertEquals("foreign content", text(late));
        assertEquals("keep-me", text(keep.getVirtualFile()));
    }

    public void testSuccessfulApplyWritesEveryChangeAndReportsTouchedFiles() {
        SafeChangeApplier.ApplyResult result = apply(
                create(genDir, List.of("out", "deep"), "N1.txt", "n1"),
                modify(fileA, "A-changed"),
                modify(fileB, "B-changed"));
        assertTrue(result.error, result.applied);
        assertEquals(3, result.touchedFiles.size());
        VirtualFile n1 = genDir.getVirtualFile().findChild("out").findChild("deep").findChild("N1.txt");
        assertNotNull(n1);
        assertEquals("n1", text(n1));
        assertEquals("A-changed", text(fileA.getVirtualFile()));
        assertEquals("B-changed", text(fileB.getVirtualFile()));
        assertEquals("keep-me", text(keep.getVirtualFile()));
    }
}
