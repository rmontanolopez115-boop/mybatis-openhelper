package org.mybatis.openhelper.codegen;

import com.intellij.codeInsight.FileModificationService;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDirectory;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiFileFactory;
import com.intellij.psi.PsiManager;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Safely previews and atomically applies {@link GenerationPlan} file edits.
 * Pre-validates the entire change set (duplicate/conflicting paths, path segments,
 * read-only state, document readiness, optimistic concurrency, and project content root scope)
 * and rolls back only files/directories created or modified by the current apply attempt
 * if a mid-way failure occurs.
 */
public final class SafeChangeApplier {
    public enum PreviewDecision {
        APPROVE,
        CANCEL
    }

    public static final class ApplyResult {
        public final boolean applied;
        public final boolean cancelled;
        public final @Nullable String error;
        public final List<VirtualFile> touchedFiles;

        private ApplyResult(boolean applied, boolean cancelled, @Nullable String error,
                            @NotNull List<VirtualFile> touchedFiles) {
            this.applied = applied;
            this.cancelled = cancelled;
            this.error = error;
            this.touchedFiles = touchedFiles;
        }

        static ApplyResult ok(@NotNull List<VirtualFile> files) {
            return new ApplyResult(true, false, null, files);
        }

        static ApplyResult cancelled() {
            return new ApplyResult(false, true, null, List.of());
        }

        static ApplyResult failed(@NotNull String error) {
            return new ApplyResult(false, false, error, List.of());
        }
    }

    private static final class ModifiedDocRecord {
        final Document doc;
        final String originalText;

        ModifiedDocRecord(@NotNull Document doc, @NotNull String originalText) {
            this.doc = doc;
            this.originalText = originalText;
        }
    }

    private static final class RollbackAbort extends RuntimeException {
        RollbackAbort(@NotNull String message) {
            super(message);
        }
    }

    public static final Key<GenerationPlan> LAST_PLAN_KEY = Key.create("mybatis.openhelper.lastGenerationPlan");
    public static final Key<ApplyResult> LAST_RESULT_KEY = Key.create("mybatis.openhelper.lastApplyResult");
    public static final Key<PreviewDecision> TEST_DECISION_KEY = Key.create("mybatis.openhelper.testPreviewDecision");

    private SafeChangeApplier() {}

    @Nullable
    public static GenerationPlan getLastPlan(@NotNull Project project) {
        return project.getUserData(LAST_PLAN_KEY);
    }

    @Nullable
    public static ApplyResult getLastApplyResult(@NotNull Project project) {
        return project.getUserData(LAST_RESULT_KEY);
    }

    public static void setTestDecision(@NotNull Project project, @Nullable PreviewDecision decision) {
        project.putUserData(TEST_DECISION_KEY, decision);
    }

    /**
     * Records the preview plan, prompts the user with {@link ChangePreviewDialog} in interactive IDE sessions
     * (or respects {@link #TEST_DECISION_KEY} in headless tests), and applies changes only if approved and safe.
     */
    @NotNull
    public static ApplyResult previewAndApply(@NotNull Project project, @NotNull GenerationPlan plan) {
        project.putUserData(LAST_PLAN_KEY, plan);
        if (!plan.isApplicable()) {
            String reason = plan.refusalReason != null ? plan.refusalReason : "Nothing to apply";
            if (!isHeadlessOrTest()) {
                Messages.showWarningDialog(project, reason, plan.title);
            }
            ApplyResult failed = ApplyResult.failed(reason);
            project.putUserData(LAST_RESULT_KEY, failed);
            return failed;
        }

        String preCheckError = validateBeforeApply(project, plan);
        if (preCheckError != null) {
            if (!isHeadlessOrTest()) {
                Messages.showErrorDialog(project, preCheckError, plan.title);
            }
            ApplyResult failed = ApplyResult.failed(preCheckError);
            project.putUserData(LAST_RESULT_KEY, failed);
            return failed;
        }

        boolean approved;
        if (isHeadlessOrTest()) {
            PreviewDecision testDecision = project.getUserData(TEST_DECISION_KEY);
            approved = testDecision != PreviewDecision.CANCEL;
        } else {
            ChangePreviewDialog dialog = new ChangePreviewDialog(project, plan);
            approved = dialog.showAndGet();
        }

        if (!approved) {
            ApplyResult cancelled = ApplyResult.cancelled();
            project.putUserData(LAST_RESULT_KEY, cancelled);
            return cancelled;
        }
        ApplyResult applied = apply(project, plan);
        project.putUserData(LAST_RESULT_KEY, applied);
        return applied;
    }

    /**
     * Applies a verified {@link GenerationPlan} inside a single {@link WriteCommandAction}.
     * Pre-validates the entire change set before mutating any file, and rolls back only
     * changes made by this operation if a mid-way failure occurs.
     */
    @NotNull
    public static ApplyResult apply(@NotNull Project project, @NotNull GenerationPlan plan) {
        if (!plan.isApplicable()) {
            return ApplyResult.failed(plan.refusalReason != null ? plan.refusalReason : "Plan is not applicable");
        }
        // Validate structural invariants (paths, duplicates/conflicts, root scope, documents) before VCS/write prep.
        String structuralError = validateSet(project, plan, false);
        if (structuralError != null) {
            return ApplyResult.failed(structuralError);
        }

        List<VirtualFile> filesToModify = new ArrayList<>();
        for (GenerationPlan.FileChange change : plan.changes) {
            if (change.kind == GenerationPlan.ChangeKind.MODIFY_FILE && change.targetFile != null) {
                filesToModify.add(change.targetFile);
            }
        }
        if (!filesToModify.isEmpty()
                && !FileModificationService.getInstance().prepareVirtualFilesForWrite(project, filesToModify)) {
            return ApplyResult.failed("Target file(s) could not be prepared for writing");
        }
        String checkError = validateBeforeApply(project, plan);
        if (checkError != null) {
            return ApplyResult.failed(checkError);
        }

        List<VirtualFile> touched = new ArrayList<>();
        String[] writeError = new String[1];

        WriteCommandAction.writeCommandAction(project)
                .withName(plan.title)
                .run(() -> {
                    // Re-check inside write action to eliminate TOCTOU races.
                    String insideError = validateBeforeApply(project, plan);
                    if (insideError != null) {
                        writeError[0] = insideError;
                        return;
                    }
                    PsiManager psiManager = PsiManager.getInstance(project);
                    PsiDocumentManager psiDocManager = PsiDocumentManager.getInstance(project);
                    FileDocumentManager fileDocManager = FileDocumentManager.getInstance();
                    PsiFileFactory fileFactory = PsiFileFactory.getInstance(project);

                    List<ModifiedDocRecord> modifiedDocs = new ArrayList<>();
                    List<VirtualFile> createdFiles = new ArrayList<>();
                    List<VirtualFile> createdDirs = new ArrayList<>();
                    // Target of an in-flight dir.add(...): verified non-existent immediately before, so if the
                    // add fails midway and leaves a partial file behind, that file is ours and may be removed.
                    VirtualFile[] pendingDir = new VirtualFile[1];
                    String[] pendingName = new String[1];

                    try {
                        for (GenerationPlan.FileChange change : plan.changes) {
                            if (change.kind == GenerationPlan.ChangeKind.CREATE_FILE) {
                                PsiDirectory dir = change.targetDirectory;
                                if (dir == null || !dir.isValid() || !isWithinProjectRoot(project, dir.getVirtualFile())) {
                                    throw new RollbackAbort("Target directory is no longer valid: " + change.displayPath);
                                }
                                for (String segment : change.relativeSubDirs) {
                                    if (!isValidPathSegment(segment)) {
                                        throw new RollbackAbort("Invalid path segment '" + segment + "' in: " + change.displayPath);
                                    }
                                    VirtualFile existingChild = dir.getVirtualFile().findChild(segment);
                                    if (existingChild != null) {
                                        if (!existingChild.isDirectory()) {
                                            throw new RollbackAbort("Path segment collides with existing file: " + existingChild.getPath());
                                        }
                                        PsiDirectory next = psiManager.findDirectory(existingChild);
                                        if (next == null || !next.isValid()) {
                                            throw new RollbackAbort("Target directory is no longer valid: " + existingChild.getPath());
                                        }
                                        dir = next;
                                    } else {
                                        if (!dir.isWritable()) {
                                            throw new RollbackAbort("Target directory is not writable: " + change.displayPath);
                                        }
                                        PsiDirectory createdSub = dir.createSubdirectory(segment);
                                        VirtualFile createdSubVf = createdSub.getVirtualFile();
                                        if (createdSubVf != null) {
                                            createdDirs.add(createdSubVf);
                                        }
                                        dir = createdSub;
                                    }
                                }
                                if (dir.getVirtualFile().findChild(change.fileName) != null
                                        || dir.findFile(change.fileName) != null
                                        || dir.findSubdirectory(change.fileName) != null) {
                                    throw new RollbackAbort("Refusing to overwrite existing file: " + change.displayPath);
                                }
                                FileType ft = FileTypeManager.getInstance().getFileTypeByFileName(change.fileName);
                                PsiFile createdRaw = fileFactory.createFileFromText(change.fileName, ft, change.afterContent);
                                pendingDir[0] = dir.getVirtualFile();
                                pendingName[0] = change.fileName;
                                PsiFile created = (PsiFile) dir.add(createdRaw);
                                VirtualFile vf = created.getVirtualFile();
                                if (vf == null || !vf.isValid()) {
                                    throw new RollbackAbort("Created file is invalid: " + change.displayPath);
                                }
                                createdFiles.add(vf);
                                pendingDir[0] = null;
                                pendingName[0] = null;
                                touched.add(vf);
                            } else {
                                VirtualFile vf = change.targetFile;
                                if (vf == null || !vf.isValid() || !vf.isWritable() || !isWithinProjectRoot(project, vf)) {
                                    throw new RollbackAbort("Target file is no longer writable or valid: " + change.displayPath);
                                }
                                Document doc = fileDocManager.getDocument(vf);
                                if (doc == null || !doc.isWritable()) {
                                    throw new RollbackAbort("Target document is not writable: " + change.displayPath);
                                }
                                String liveText = doc.getText();
                                if (!liveText.equals(change.beforeContent)) {
                                    throw new RollbackAbort("File changed mid-apply (aborting and rolling back): " + change.displayPath);
                                }
                                modifiedDocs.add(new ModifiedDocRecord(doc, liveText));
                                doc.setText(change.afterContent);
                                psiDocManager.commitDocument(doc);
                                touched.add(vf);
                            }
                        }
                        psiDocManager.commitAllDocuments();
                    } catch (RollbackAbort abort) {
                        rollback(psiManager, psiDocManager, modifiedDocs, createdFiles, createdDirs, pendingDir[0], pendingName[0]);
                        touched.clear();
                        writeError[0] = abort.getMessage();
                    } catch (ProcessCanceledException pce) {
                        rollback(psiManager, psiDocManager, modifiedDocs, createdFiles, createdDirs, pendingDir[0], pendingName[0]);
                        touched.clear();
                        throw pce;
                    } catch (Error err) {
                        rollback(psiManager, psiDocManager, modifiedDocs, createdFiles, createdDirs, pendingDir[0], pendingName[0]);
                        touched.clear();
                        throw err;
                    } catch (Throwable t) {
                        rollback(psiManager, psiDocManager, modifiedDocs, createdFiles, createdDirs, pendingDir[0], pendingName[0]);
                        touched.clear();
                        String msg = t.getMessage();
                        writeError[0] = "Failed while applying changes (rolled back): "
                                + (msg != null && !msg.isBlank() ? msg : t.getClass().getSimpleName());
                    }
                });

        if (writeError[0] != null) {
            return ApplyResult.failed(writeError[0]);
        }
        return ApplyResult.ok(touched);
    }

    private static void rollback(@NotNull PsiManager psiManager,
                                 @NotNull PsiDocumentManager psiDocManager,
                                 @NotNull List<ModifiedDocRecord> modifiedDocs,
                                 @NotNull List<VirtualFile> createdFiles,
                                 @NotNull List<VirtualFile> createdDirs,
                                 @Nullable VirtualFile pendingDir,
                                 @Nullable String pendingName) {
        // 0. A file whose creation failed midway (never registered as created): remove only that exact path.
        if (pendingDir != null && pendingName != null) {
            try {
                VirtualFile partial = pendingDir.isValid() ? pendingDir.findChild(pendingName) : null;
                if (partial != null && !partial.isDirectory() && !createdFiles.contains(partial)) {
                    partial.delete(SafeChangeApplier.class);
                }
            } catch (Throwable ignored) {
                // Continue rolling back remaining entries.
            }
        }
        // 1. Restore only documents modified in this attempt (in reverse order).
        for (int i = modifiedDocs.size() - 1; i >= 0; i--) {
            ModifiedDocRecord rec = modifiedDocs.get(i);
            try {
                if (rec.doc.isWritable() && !rec.originalText.equals(rec.doc.getText())) {
                    rec.doc.setText(rec.originalText);
                    psiDocManager.commitDocument(rec.doc);
                }
            } catch (Throwable ignored) {
                // Continue rolling back remaining entries.
            }
        }
        // 2. Delete only files newly created in this attempt (in reverse order).
        for (int i = createdFiles.size() - 1; i >= 0; i--) {
            VirtualFile vf = createdFiles.get(i);
            try {
                if (vf != null && vf.isValid() && !vf.isDirectory()) {
                    PsiFile pf = psiManager.findFile(vf);
                    if (pf != null && pf.isValid()) {
                        pf.delete();
                    } else {
                        vf.delete(SafeChangeApplier.class);
                    }
                }
            } catch (Throwable ignored) {
                // Continue rolling back remaining entries.
            }
        }
        // 3. Delete only directories newly created in this attempt, deepest first, and strictly only when empty.
        for (int i = createdDirs.size() - 1; i >= 0; i--) {
            VirtualFile dirVf = createdDirs.get(i);
            try {
                if (dirVf != null && dirVf.isValid() && dirVf.isDirectory() && dirVf.getChildren().length == 0) {
                    PsiDirectory pd = psiManager.findDirectory(dirVf);
                    if (pd != null && pd.isValid() && pd.getChildren().length == 0) {
                        pd.delete();
                    } else if (dirVf.isValid() && dirVf.getChildren().length == 0) {
                        dirVf.delete(SafeChangeApplier.class);
                    }
                }
            } catch (Throwable ignored) {
                // Continue rolling back remaining entries.
            }
        }
        try {
            psiDocManager.commitAllDocuments();
        } catch (Throwable ignored) {
            // Best-effort commit after rollback.
        }
    }

    @Nullable
    public static String validateBeforeApply(@NotNull Project project, @NotNull GenerationPlan plan) {
        return validateSet(project, plan, true);
    }

    @Nullable
    private static String validateSet(@NotNull Project project, @NotNull GenerationPlan plan,
                                      boolean requireWritable) {
        if (!plan.isApplicable()) {
            return plan.refusalReason != null ? plan.refusalReason : "Plan is not applicable";
        }
        PsiManager psiManager = PsiManager.getInstance(project);
        FileDocumentManager fdm = FileDocumentManager.getInstance();

        Map<String, String> plannedFileTargets = new HashMap<>();
        Map<String, String> plannedRequiredDirs = new HashMap<>();

        for (GenerationPlan.FileChange change : plan.changes) {
            if (change == null || change.kind == null) {
                return "Plan contains an invalid change entry";
            }
            if (change.kind == GenerationPlan.ChangeKind.CREATE_FILE) {
                PsiDirectory dir = change.targetDirectory;
                if (dir == null || !dir.isValid() || !project.equals(dir.getProject())) {
                    return "Target directory is not valid for project: " + change.displayPath;
                }
                VirtualFile baseVf = dir.getVirtualFile();
                if (!baseVf.isValid() || !baseVf.isDirectory()) {
                    return "Target directory is not valid: " + change.displayPath;
                }
                if (!isWithinProjectRoot(project, baseVf)) {
                    return "Target directory is outside project content root: " + change.displayPath;
                }
                if (requireWritable && (!dir.isWritable() || !baseVf.isWritable())) {
                    return "Target directory is not writable: " + change.displayPath;
                }
                if (!isValidPathSegment(change.fileName)) {
                    return "Invalid target file name: " + change.fileName;
                }
                FileType ft = FileTypeManager.getInstance().getFileTypeByFileName(change.fileName);
                if (ft.isBinary()) {
                    return "Refusing to create text content for binary file type: " + change.displayPath;
                }

                boolean caseSensitive = baseVf.isCaseSensitive();
                String currentPath = stripTrailingSlash(baseVf.getPath());
                String baseDirKey = normalizePathKey(currentPath, caseSensitive);
                if (plannedFileTargets.containsKey(baseDirKey)) {
                    return "Conflicting directory/file path in plan: " + currentPath;
                }
                plannedRequiredDirs.putIfAbsent(baseDirKey, change.displayPath);

                VirtualFile walkedVf = baseVf;
                VirtualFile deepestExistingDir = baseVf;

                for (String segment : change.relativeSubDirs) {
                    if (!isValidPathSegment(segment)) {
                        return "Invalid path segment '" + segment + "' in: " + change.displayPath;
                    }
                    currentPath = currentPath + "/" + segment;
                    String dirKey = normalizePathKey(currentPath, caseSensitive);
                    if (plannedFileTargets.containsKey(dirKey)) {
                        return "Conflicting directory/file path in plan: " + currentPath;
                    }
                    plannedRequiredDirs.putIfAbsent(dirKey, change.displayPath);

                    if (walkedVf != null) {
                        VirtualFile child = walkedVf.findChild(segment);
                        if (child != null) {
                            if (!child.isDirectory()) {
                                return "Path segment collides with existing file: " + currentPath;
                            }
                            if (!isWithinProjectRoot(project, child)) {
                                return "Target directory is outside project content root: " + currentPath;
                            }
                            PsiDirectory nextDir = psiManager.findDirectory(child);
                            if (nextDir == null || !nextDir.isValid()) {
                                return "Target directory is not valid: " + currentPath;
                            }
                            if (requireWritable && (!child.isWritable() || !nextDir.isWritable())) {
                                return "Target directory is not writable: " + change.displayPath;
                            }
                            walkedVf = child;
                            deepestExistingDir = child;
                        } else {
                            if (requireWritable && !deepestExistingDir.isWritable()) {
                                return "Target directory is not writable: " + change.displayPath;
                            }
                            walkedVf = null;
                        }
                    }
                }

                String fullFilePath = currentPath + "/" + change.fileName;
                String fileKey = normalizePathKey(fullFilePath, caseSensitive);
                if (plannedFileTargets.containsKey(fileKey)) {
                    return "Duplicate target path in plan: " + fullFilePath;
                }
                if (plannedRequiredDirs.containsKey(fileKey)) {
                    return "Conflicting file/directory path in plan: " + fullFilePath;
                }
                plannedFileTargets.put(fileKey, change.displayPath);

                if (walkedVf != null) {
                    if (requireWritable && !walkedVf.isWritable()) {
                        return "Target directory is not writable: " + change.displayPath;
                    }
                    PsiDirectory finalDir = psiManager.findDirectory(walkedVf);
                    if (walkedVf.findChild(change.fileName) != null
                            || (finalDir != null && (finalDir.findFile(change.fileName) != null
                            || finalDir.findSubdirectory(change.fileName) != null))) {
                        return "Refusing to overwrite existing file: " + change.displayPath;
                    }
                }
            } else {
                VirtualFile vf = change.targetFile;
                if (vf == null || !vf.isValid() || vf.isDirectory()) {
                    return "Target file is not valid: " + change.displayPath;
                }
                if (!isWithinProjectRoot(project, vf)) {
                    return "Target file is outside project content root: " + change.displayPath;
                }
                if (vf.getFileType().isBinary()) {
                    return "Refusing to modify binary file: " + change.displayPath;
                }
                if (requireWritable && !vf.isWritable()) {
                    return "Target file is not writable: " + change.displayPath;
                }

                String normPath = stripTrailingSlash(vf.getPath());
                String fileKey = normalizePathKey(normPath, vf.isCaseSensitive());
                if (plannedFileTargets.containsKey(fileKey)) {
                    return "Duplicate target path in plan: " + normPath;
                }
                if (plannedRequiredDirs.containsKey(fileKey)) {
                    return "Conflicting file/directory path in plan: " + normPath;
                }
                plannedFileTargets.put(fileKey, change.displayPath);

                Document doc = fdm.getDocument(vf);
                if (doc == null) {
                    return "Cannot open document for: " + change.displayPath;
                }
                if (requireWritable && !doc.isWritable()) {
                    return "Target document is read-only: " + change.displayPath;
                }
                String currentText = doc.getText();
                if (!currentText.equals(change.beforeContent)) {
                    return "File changed since preview was generated (aborting to avoid clobbering edits): " + change.displayPath;
                }
            }
        }
        return null;
    }

    private static boolean isWithinProjectRoot(@NotNull Project project, @NotNull VirtualFile vf) {
        if (project.isDisposed() || !vf.isValid()) return false;
        return ProjectFileIndex.getInstance(project).isInContent(vf);
    }

    static boolean isValidPathSegment(@Nullable String segment) {
        if (segment == null || segment.isEmpty() || !segment.equals(segment.trim())) {
            return false;
        }
        if (".".equals(segment) || "..".equals(segment)) {
            return false;
        }
        for (int i = 0; i < segment.length(); i++) {
            char c = segment.charAt(i);
            if (c == '/' || c == '\\' || c == File.separatorChar || c == ':' || c == '\0' || c < 32) {
                return false;
            }
        }
        return true;
    }

    @NotNull
    private static String stripTrailingSlash(@NotNull String path) {
        int end = path.length();
        while (end > 1 && path.charAt(end - 1) == '/') {
            end--;
        }
        return path.substring(0, end);
    }

    @NotNull
    private static String normalizePathKey(@NotNull String path, boolean caseSensitive) {
        return caseSensitive ? path : path.toLowerCase(Locale.ROOT);
    }

    @Nullable
    public static String readCurrentFileText(@NotNull VirtualFile vf,
                                             @NotNull FileDocumentManager fdm,
                                             @NotNull PsiManager psiManager) {
        Document doc = fdm.getCachedDocument(vf);
        if (doc != null) return doc.getText();
        PsiFile pf = psiManager.findFile(vf);
        if (pf != null) return pf.getText();
        Document loaded = fdm.getDocument(vf);
        return loaded != null ? loaded.getText() : null;
    }

    private static boolean isHeadlessOrTest() {
        return ApplicationManager.getApplication().isHeadlessEnvironment()
                || ApplicationManager.getApplication().isUnitTestMode();
    }
}
