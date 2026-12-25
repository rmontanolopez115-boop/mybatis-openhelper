package org.mybatis.openhelper.testing;

import com.intellij.execution.filters.ConsoleFilterProvider;
import com.intellij.execution.filters.Filter;
import com.intellij.execution.filters.HyperlinkInfo;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Registered IDEA console filter that detects MyBatis {@code ==>  Preparing:} and {@code ==> Parameters:}
 * log lines in Run/Debug consoles and attaches a read-only preview hyperlink that restores the matched
 * SQL query into the MyBatis OpenHelper SQL Lab tool window.
 * Never executes SQL or connects to any database.
 */
public final class MyBatisLogConsoleFilterProvider implements ConsoleFilterProvider {
    public static final Key<MyBatisLogConverter.ConversionResult> LAST_LOG_CONVERSION_KEY =
            Key.create("mybatis.openhelper.lastLogConversion");
    public static final Key<String> LAST_LOG_RAW_INPUT_KEY =
            Key.create("mybatis.openhelper.lastLogRawInput");

    @Override
    public Filter @NotNull [] getDefaultFilters(@NotNull Project project) {
        return new Filter[]{new MyBatisLogConsoleFilter()};
    }

    @Nullable
    public static MyBatisLogConverter.ConversionResult getLastConversion(@NotNull Project project) {
        return project.getUserData(LAST_LOG_CONVERSION_KEY);
    }

    @Nullable
    public static String getLastRawLogInput(@NotNull Project project) {
        return project.getUserData(LAST_LOG_RAW_INPUT_KEY);
    }

    static final class MyBatisLogConsoleFilter implements Filter {
        private static final int MAX_BUFFER_LINES = 256;
        private final Deque<String> recentLines = new ArrayDeque<>();

        @Override
        public @Nullable Result applyFilter(@NotNull String line, int entireLength) {
            if (recentLines.size() >= MAX_BUFFER_LINES) {
                recentLines.pollFirst();
            }
            recentLines.addLast(line);

            int paramsIdx = indexOfParametersMarker(line);
            if (paramsIdx < 0) {
                return null;
            }

            List<String> snapshot = new ArrayList<>(recentLines);
            String clickedLine = line;
            int lineStart = Math.max(0, entireLength - line.length());
            int highlightStart = lineStart + paramsIdx;
            int highlightEnd = Math.min(entireLength, highlightStart + "==> Parameters:".length());

            HyperlinkInfo link = project -> {
                MyBatisLogConverter.ConversionResult result =
                        MyBatisLogConverter.convertSingleFromConsoleWindow(snapshot, clickedLine);
                String rawDisplay = formatMatchedSnippet(result, snapshot);
                project.putUserData(LAST_LOG_CONVERSION_KEY, result);
                project.putUserData(LAST_LOG_RAW_INPUT_KEY, rawDisplay);
                MyBatisSqlLabToolWindowFactory.showLogConversion(project, rawDisplay, result);
            };
            return new Result(highlightStart, highlightEnd, link);
        }

        @NotNull
        private static String formatMatchedSnippet(@NotNull MyBatisLogConverter.ConversionResult result,
                                                   @NotNull List<String> fallbackWindow) {
            if (result.entries.size() == 1) {
                MyBatisLogConverter.ConvertedEntry entry = result.entries.get(0);
                StringBuilder sb = new StringBuilder();
                String prefix = buildDisplayPrefix(entry);
                sb.append(prefix).append("==>  Preparing: ").append(entry.preparingSql).append('\n');
                if (entry.rawParametersLine != null) {
                    sb.append(prefix).append("==> Parameters: ").append(entry.rawParametersLine);
                }
                return sb.toString();
            }
            return String.join("\n", fallbackWindow);
        }

        @NotNull
        private static String buildDisplayPrefix(@NotNull MyBatisLogConverter.ConvertedEntry entry) {
            StringBuilder sb = new StringBuilder();
            if (entry.threadName != null && !entry.threadName.isBlank()) {
                sb.append('[').append(entry.threadName).append("] ");
            }
            if (entry.mapperOrLogger != null && !entry.mapperOrLogger.isBlank()) {
                sb.append("DEBUG ").append(entry.mapperOrLogger).append(" - ");
            } else if (sb.length() > 0) {
                sb.append("DEBUG - ");
            }
            return sb.toString();
        }

        private static int indexOfParametersMarker(@NotNull String line) {
            int arrow = line.indexOf("==>");
            if (arrow < 0) return -1;
            int p = line.indexOf("Parameters:", arrow + 3);
            if (p < 0) return -1;
            for (int i = arrow + 3; i < p; i++) {
                if (!Character.isWhitespace(line.charAt(i))) return -1;
            }
            return arrow;
        }
    }
}
