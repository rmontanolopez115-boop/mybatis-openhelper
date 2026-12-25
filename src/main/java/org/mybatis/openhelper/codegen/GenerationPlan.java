package org.mybatis.openhelper.codegen;

import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDirectory;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * Immutable dry-run code generation plan containing exact before/after file snapshots
 * and unified diffs. Never mutates project files on construction.
 */
public final class GenerationPlan {
    public enum ChangeKind {
        CREATE_FILE,
        MODIFY_FILE
    }

    public static final class FileChange {
        public final ChangeKind kind;
        public final String displayPath;
        public final @Nullable VirtualFile targetFile;
        public final @Nullable PsiDirectory targetDirectory;
        public final List<String> relativeSubDirs;
        public final String fileName;
        public final String beforeContent;
        public final String afterContent;
        public final String unifiedDiff;
        public final String summary;

        private FileChange(@NotNull ChangeKind kind,
                           @NotNull String displayPath,
                           @Nullable VirtualFile targetFile,
                           @Nullable PsiDirectory targetDirectory,
                           @NotNull List<String> relativeSubDirs,
                           @NotNull String fileName,
                           @NotNull String beforeContent,
                           @NotNull String afterContent,
                           @NotNull String summary) {
            this.kind = kind;
            this.displayPath = displayPath;
            this.targetFile = targetFile;
            this.targetDirectory = targetDirectory;
            this.relativeSubDirs = Collections.unmodifiableList(new ArrayList<>(relativeSubDirs));
            this.fileName = fileName;
            this.beforeContent = beforeContent;
            this.afterContent = afterContent;
            this.unifiedDiff = computeUnifiedDiff(displayPath, beforeContent, afterContent);
            this.summary = summary;
        }

        @NotNull
        public static FileChange createFile(@NotNull PsiDirectory targetDirectory,
                                            @NotNull String fileName,
                                            @NotNull String content,
                                            @NotNull String summary) {
            return createFile(targetDirectory, Collections.emptyList(), fileName, content, summary);
        }

        @NotNull
        public static FileChange createFile(@NotNull PsiDirectory baseDirectory,
                                            @NotNull List<String> relativeSubDirs,
                                            @NotNull String fileName,
                                            @NotNull String content,
                                            @NotNull String summary) {
            StringBuilder display = new StringBuilder(baseDirectory.getVirtualFile().getPath());
            for (String sub : relativeSubDirs) {
                if (sub == null || sub.isBlank()) continue;
                if (display.length() > 0 && display.charAt(display.length() - 1) != '/') display.append('/');
                display.append(sub.trim());
            }
            if (display.length() > 0 && display.charAt(display.length() - 1) != '/') display.append('/');
            display.append(fileName);
            return new FileChange(ChangeKind.CREATE_FILE, display.toString(), null, baseDirectory,
                    relativeSubDirs, fileName, "", content, summary);
        }

        @NotNull
        public static FileChange modifyFile(@NotNull VirtualFile targetFile,
                                            @NotNull String beforeContent,
                                            @NotNull String afterContent,
                                            @NotNull String summary) {
            return new FileChange(ChangeKind.MODIFY_FILE, targetFile.getPath(), targetFile, null,
                    Collections.emptyList(), targetFile.getName(), beforeContent, afterContent, summary);
        }

        public boolean hasEffectiveDiff() {
            return !beforeContent.equals(afterContent);
        }
    }

    public final String title;
    public final String summary;
    public final List<FileChange> changes;
    public final List<String> warnings;
    public final @Nullable String refusalReason;

    private GenerationPlan(@NotNull String title,
                           @NotNull String summary,
                           @NotNull List<FileChange> changes,
                           @NotNull List<String> warnings,
                           @Nullable String refusalReason) {
        this.title = title;
        this.summary = summary;
        this.changes = Collections.unmodifiableList(new ArrayList<>(changes));
        this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
        this.refusalReason = refusalReason;
    }

    @NotNull
    public static GenerationPlan ready(@NotNull String title,
                                       @NotNull String summary,
                                       @NotNull List<FileChange> changes,
                                       @NotNull List<String> warnings) {
        if (changes.isEmpty()) {
            return refused(title, "No file changes to apply");
        }
        return new GenerationPlan(title, summary, changes, warnings, null);
    }

    @NotNull
    public static GenerationPlan refused(@NotNull String title, @NotNull String reason) {
        return new GenerationPlan(title, reason, Collections.emptyList(), Collections.emptyList(), reason);
    }

    public boolean isApplicable() {
        return refusalReason == null && !changes.isEmpty();
    }

    @NotNull
    public String fullUnifiedDiff() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < changes.size(); i++) {
            if (i > 0) sb.append('\n');
            sb.append(changes.get(i).unifiedDiff);
        }
        return sb.toString();
    }

    /**
     * Computes a compact standard unified diff (with 3 lines of context) without external dependencies.
     */
    @NotNull
    public static String computeUnifiedDiff(@NotNull String path, @NotNull String before, @NotNull String after) {
        List<String> oldLines = splitLines(before);
        List<String> newLines = splitLines(after);

        int m = oldLines.size();
        int n = newLines.size();

        // Standard DP LCS table (guard very large files by falling back to whole-file hunk).
        if ((long) m * n > 2_000_000L) {
            return fallbackDiff(path, oldLines, newLines);
        }

        int[][] dp = new int[m + 1][n + 1];
        for (int i = m - 1; i >= 0; i--) {
            for (int j = n - 1; j >= 0; j--) {
                if (oldLines.get(i).equals(newLines.get(j))) {
                    dp[i][j] = dp[i + 1][j + 1] + 1;
                } else {
                    dp[i][j] = Math.max(dp[i + 1][j], dp[i][j + 1]);
                }
            }
        }

        List<DiffLine> ops = new ArrayList<>();
        int i = 0;
        int j = 0;
        while (i < m && j < n) {
            if (oldLines.get(i).equals(newLines.get(j))) {
                ops.add(new DiffLine(' ', oldLines.get(i), i + 1, j + 1));
                i++;
                j++;
            } else if (dp[i + 1][j] >= dp[i][j + 1]) {
                ops.add(new DiffLine('-', oldLines.get(i), i + 1, j + 1));
                i++;
            } else {
                ops.add(new DiffLine('+', newLines.get(j), i + 1, j + 1));
                j++;
            }
        }
        while (i < m) {
            ops.add(new DiffLine('-', oldLines.get(i), i + 1, j + 1));
            i++;
        }
        while (j < n) {
            ops.add(new DiffLine('+', newLines.get(j), i + 1, j + 1));
            j++;
        }

        StringBuilder out = new StringBuilder();
        out.append("--- ").append(before.isEmpty() ? "/dev/null" : "a/" + path).append('\n');
        out.append("+++ b/").append(path).append('\n');

        int total = ops.size();
        int idx = 0;
        final int context = 3;
        while (idx < total) {
            if (ops.get(idx).tag == ' ') {
                idx++;
                continue;
            }
            int hunkStart = Math.max(0, idx - context);
            int hunkEnd = idx;
            int lastChange = idx;
            while (hunkEnd < total) {
                if (ops.get(hunkEnd).tag != ' ') {
                    lastChange = hunkEnd;
                } else if (hunkEnd - lastChange > context * 2) {
                    break;
                }
                hunkEnd++;
            }
            int sliceEnd = Math.min(total, lastChange + context + 1);

            int oldStart = ops.get(hunkStart).oldLine;
            int newStart = ops.get(hunkStart).newLine;
            int oldCount = 0;
            int newCount = 0;
            for (int k = hunkStart; k < sliceEnd; k++) {
                char tag = ops.get(k).tag;
                if (tag != '+') oldCount++;
                if (tag != '-') newCount++;
            }
            if (oldCount == 0) oldStart = 0;
            if (newCount == 0) newStart = 0;

            out.append("@@ -").append(oldStart).append(',').append(oldCount)
                    .append(" +").append(newStart).append(',').append(newCount).append(" @@\n");
            for (int k = hunkStart; k < sliceEnd; k++) {
                DiffLine dl = ops.get(k);
                out.append(dl.tag).append(dl.text).append('\n');
            }
            idx = sliceEnd;
        }
        return out.toString();
    }

    private static String fallbackDiff(String path, List<String> oldLines, List<String> newLines) {
        StringBuilder out = new StringBuilder();
        out.append("--- ").append(oldLines.isEmpty() ? "/dev/null" : "a/" + path).append('\n');
        out.append("+++ b/").append(path).append('\n');
        out.append("@@ -1,").append(oldLines.size()).append(" +1,").append(newLines.size()).append(" @@\n");
        for (String l : oldLines) out.append('-').append(l).append('\n');
        for (String l : newLines) out.append('+').append(l).append('\n');
        return out.toString();
    }

    private static List<String> splitLines(@NotNull String text) {
        if (text.isEmpty()) return Collections.emptyList();
        String normalized = text.replace("\r\n", "\n");
        if (normalized.endsWith("\n")) {
            normalized = normalized.substring(0, normalized.length() - 1);
        }
        return Arrays.asList(normalized.split("\n", -1));
    }

    private static final class DiffLine {
        final char tag;
        final String text;
        final int oldLine;
        final int newLine;

        DiffLine(char tag, String text, int oldLine, int newLine) {
            this.tag = tag;
            this.text = text;
            this.oldLine = oldLine;
            this.newLine = newLine;
        }
    }
}
