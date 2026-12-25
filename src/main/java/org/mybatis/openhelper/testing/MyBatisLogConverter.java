package org.mybatis.openhelper.testing;

import com.intellij.openapi.project.Project;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import org.mybatis.openhelper.sql.DynamicSqlExpander;
import org.mybatis.openhelper.sql.SqlAnalyzer;
import org.mybatis.openhelper.sql.SqlLexer;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure offline MyBatis log-to-SQL converter.
 * Parses standard MyBatis {@code ==>  Preparing:} and {@code ==> Parameters:} log blocks
 * (including multi-line SQL, multi-entry / interleaved logs, commas/parentheses in string values,
 * {@code null} arguments, and {@code ?} inside string literals or comments) into safely formatted
 * preview SQL. Strictly read-only: never executes any SQL or persists credentials.
 */
public final class MyBatisLogConverter {
    private static final Pattern PREPARING_PATTERN = Pattern.compile("^(.*?)==>\\s*Preparing:\\s*(.*)$");
    private static final Pattern PARAMETERS_PATTERN = Pattern.compile("^(.*?)==>\\s*Parameters:\\s*(.*)$");
    private static final Pattern TOTAL_PATTERN = Pattern.compile("^(.*?)<==\\s*(?:Total|Updates):\\s*(\\d+).*$");
    private static final Pattern LOG_HEADER_START = Pattern.compile(
            "^\\s*(?:\\d{4}-\\d{2}-\\d{2}|\\d{2}:\\d{2}:\\d{2}|\\[|==>|<==|(?:TRACE|DEBUG|INFO|WARN|ERROR)\\b).*");
    private static final Pattern NUMERIC_LITERAL = Pattern.compile("^[+-]?\\d+(?:\\.\\d+)?(?:[eE][+-]?\\d+)?$");
    private static final Pattern JAVA_TYPE_NAME = Pattern.compile(
            "^(?:(?:int|long|short|byte|double|float|boolean|char)(?:\\[\\])?|(?:[a-z_][a-z0-9_]*\\.)*[A-Z][A-Za-z0-9_$]*(?:\\[\\])?)$");
    private static final Pattern SPRING_BOOT_HEADER = Pattern.compile(
            "(?:TRACE|DEBUG|INFO|WARN|ERROR)\\s+\\d+\\s+---\\s+((?:\\[[^\\]]*]\\s*)+)([A-Za-z0-9_.$]+)(?::\\d+)?");
    private static final Pattern BRACKET_GROUP = Pattern.compile("\\[([^\\]]+)]");
    private static final Pattern LEVEL_AFTER_BRACKET = Pattern.compile(
            "((?:\\[[^\\]]*]\\s*)+)(?:TRACE|DEBUG|INFO|WARN|ERROR)\\s+([A-Za-z0-9_.$]+)(?::\\d+)?");
    private static final Pattern LEVEL_BEFORE_BRACKET = Pattern.compile(
            "(?:TRACE|DEBUG|INFO|WARN|ERROR)\\s+((?:\\[[^\\]]*]\\s*)+)([A-Za-z0-9_.$]+)?(?::\\d+)?");
    private static final Pattern LEVEL_AND_LOGGER = Pattern.compile(
            "(?:TRACE|DEBUG|INFO|WARN|ERROR)\\s+([A-Za-z0-9_.$]+)(?::\\d+)?");
    private static final Pattern THREAD_HINT_PATTERN = Pattern.compile(
            "(?i)(?:exec|thread|pool|worker|main|http|nio|grpc|reactor|task|async|sched|catalina|jetty|undertow)");

    private static final Set<String> NUMERIC_TYPES = Set.of(
            "integer", "int", "long", "short", "byte", "double", "float",
            "bigdecimal", "biginteger", "atomicinteger", "atomiclong"
    );

    private static final Set<String> BOOLEAN_TYPES = Set.of("boolean", "bool");

    private static final Set<String> BINARY_TYPES = Set.of("byte[]", "blob", "binary");

    private static final List<String> CREDENTIAL_MARKERS = List.of(
            "jdbc:", "password=", "passwd=", "pwd=", "secret=", "token=",
            "api_key=", "apikey=", "access_key=", "private_key=", "authorization:", "x-api-key:"
    );

    private static final Pattern SENSITIVE_VALUE_PATTERN = Pattern.compile(
            "(?i)(?:bearer\\s+[a-z0-9._~+/=-]{8,}|eyJ[A-Za-z0-9_-]{8,}\\.eyJ[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{6,}"
                    + "|AKIA[0-9A-Z]{16}|[a-z][a-z0-9+.-]*://[^/\\s:@]+:[^/\\s@]+@"
                    + "|(?:password|passwd|pwd|secret|token|api_key|apikey|access_key|private_key)\\s*=\\s*\\S+)");

    private static final Set<String> SENSITIVE_COLUMN_KEYWORDS = Set.of(
            "password", "passwd", "pwd", "password_hash", "pass_hash", "passphrase",
            "secret", "client_secret", "api_key", "apikey", "access_key", "secret_key",
            "access_token", "refresh_token", "auth_token", "private_key",
            "credit_card", "card_number", "cvv", "ssn", "id_card"
    );

    private static final Set<String> KNOWN_MYBATIS_PARAM_TYPES = Set.of(
            "string", "integer", "int", "long", "short", "byte", "double", "float",
            "boolean", "bool", "character", "char", "bigdecimal", "biginteger",
            "timestamp", "date", "time", "localdate", "localtime", "localdatetime",
            "offsetdatetime", "offsettime", "zoneddatetime", "instant", "year", "yearmonth", "monthday",
            "uuid", "blob", "clob", "nclob", "byte[]", "bytearrayinputstream",
            "inputstream", "reader", "url", "sqlxml", "object", "atomicinteger", "atomiclong", "number"
    );

    private static final String REDACTED_SQL_LITERAL = "'***REDACTED***'";

    private static final Set<String> WRITE_OR_DDL_KEYWORDS = Set.of(
            "INSERT", "UPDATE", "DELETE", "DROP", "ALTER", "TRUNCATE", "CREATE", "MERGE", "REPLACE", "GRANT", "REVOKE"
    );

    public static final class LogParameter {
        public final int index;
        public final @Nullable String rawValue;
        public final @Nullable String typeName;
        public final boolean isNull;
        public final String formattedSqlLiteral;

        public LogParameter(int index, @Nullable String rawValue, @Nullable String typeName,
                            boolean isNull, @NotNull String formattedSqlLiteral) {
            this.index = index;
            this.rawValue = rawValue;
            this.typeName = typeName;
            this.isNull = isNull;
            this.formattedSqlLiteral = formattedSqlLiteral;
        }
    }

    public static final class ConvertedEntry {
        public final @Nullable String mapperOrLogger;
        public final @Nullable String threadName;
        public final boolean batchRepeated;
        public final String preparingSql;
        public final @Nullable String rawParametersLine;
        public final List<LogParameter> parameters;
        public final String executablePreviewSql;
        public final String formattedPreviewSql;
        public final SqlAnalyzer.StatementKind statementKind;
        public final boolean complete;
        public final boolean readOnlySafe;
        public final boolean multiStatement;
        public final @Nullable Integer reportedRows;
        public final List<String> warnings;
        public final boolean sensitiveDataDetected;
        public final Set<Integer> sensitiveParameterIndices;
        public final String redactedPreviewSql;

        public ConvertedEntry(@Nullable String mapperOrLogger,
                              @NotNull String preparingSql,
                              @Nullable String rawParametersLine,
                              @NotNull List<LogParameter> parameters,
                              @NotNull String executablePreviewSql,
                              @NotNull String formattedPreviewSql,
                              @NotNull SqlAnalyzer.StatementKind statementKind,
                              boolean complete,
                              boolean readOnlySafe,
                              boolean multiStatement,
                              @Nullable Integer reportedRows,
                              @NotNull List<String> warnings) {
            this(mapperOrLogger, null, false, preparingSql, rawParametersLine, parameters,
                    executablePreviewSql, formattedPreviewSql, statementKind, complete,
                    readOnlySafe, multiStatement, reportedRows, warnings,
                    false, Collections.emptySet(), formattedPreviewSql);
        }

        public ConvertedEntry(@Nullable String mapperOrLogger,
                              @Nullable String threadName,
                              boolean batchRepeated,
                              @NotNull String preparingSql,
                              @Nullable String rawParametersLine,
                              @NotNull List<LogParameter> parameters,
                              @NotNull String executablePreviewSql,
                              @NotNull String formattedPreviewSql,
                              @NotNull SqlAnalyzer.StatementKind statementKind,
                              boolean complete,
                              boolean readOnlySafe,
                              boolean multiStatement,
                              @Nullable Integer reportedRows,
                              @NotNull List<String> warnings) {
            this(mapperOrLogger, threadName, batchRepeated, preparingSql, rawParametersLine, parameters,
                    executablePreviewSql, formattedPreviewSql, statementKind, complete,
                    readOnlySafe, multiStatement, reportedRows, warnings,
                    false, Collections.emptySet(), formattedPreviewSql);
        }

        public ConvertedEntry(@Nullable String mapperOrLogger,
                              @Nullable String threadName,
                              boolean batchRepeated,
                              @NotNull String preparingSql,
                              @Nullable String rawParametersLine,
                              @NotNull List<LogParameter> parameters,
                              @NotNull String executablePreviewSql,
                              @NotNull String formattedPreviewSql,
                              @NotNull SqlAnalyzer.StatementKind statementKind,
                              boolean complete,
                              boolean readOnlySafe,
                              boolean multiStatement,
                              @Nullable Integer reportedRows,
                              @NotNull List<String> warnings,
                              boolean sensitiveDataDetected,
                              @NotNull Set<Integer> sensitiveParameterIndices,
                              @NotNull String redactedPreviewSql) {
            this.mapperOrLogger = mapperOrLogger;
            this.threadName = threadName;
            this.batchRepeated = batchRepeated;
            this.preparingSql = preparingSql;
            this.rawParametersLine = rawParametersLine;
            this.parameters = Collections.unmodifiableList(new ArrayList<>(parameters));
            this.executablePreviewSql = executablePreviewSql;
            this.formattedPreviewSql = formattedPreviewSql;
            this.statementKind = statementKind;
            this.complete = complete;
            this.readOnlySafe = readOnlySafe;
            this.multiStatement = multiStatement;
            this.reportedRows = reportedRows;
            this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
            this.sensitiveDataDetected = sensitiveDataDetected;
            this.sensitiveParameterIndices = Collections.unmodifiableSet(new LinkedHashSet<>(sensitiveParameterIndices));
            this.redactedPreviewSql = redactedPreviewSql;
        }

        @NotNull
        public String buildRedactedSql() {
            return redactedPreviewSql;
        }

        @NotNull
        public String formatReport() {
            StringBuilder sb = new StringBuilder();
            if (mapperOrLogger != null && !mapperOrLogger.isBlank()) {
                sb.append("-- Source: ").append(mapperOrLogger);
                if (threadName != null && !threadName.isBlank()) {
                    sb.append(" [").append(threadName).append(']');
                }
                if (batchRepeated) {
                    sb.append(" (batch execution)");
                }
                sb.append('\n');
            } else if (threadName != null && !threadName.isBlank()) {
                sb.append("-- Thread: [").append(threadName).append(']');
                if (batchRepeated) sb.append(" (batch execution)");
                sb.append('\n');
            }
            sb.append("-- Mode: OFFLINE PREVIEW ONLY (never executed against any database)\n");
            sb.append("-- Safety: ").append(readOnlySafe
                    ? "READ-ONLY SELECT"
                    : "NON-READ-ONLY / RESTRICTED (" + statementKind + ")").append('\n');
            if (reportedRows != null) {
                sb.append("-- Logged Rows/Updates: ").append(reportedRows).append('\n');
            }
            sb.append(sensitiveDataDetected ? redactedPreviewSql : formattedPreviewSql);
            if (!warnings.isEmpty()) {
                sb.append("\n-- Warnings:\n");
                for (String w : warnings) {
                    sb.append("--   * ").append(w).append('\n');
                }
            }
            return sb.toString().trim();
        }

        /**
         * Infers a MyBatis mapper namespace (e.g. {@code demo.UserMapper}) from a logger name
         * like {@code demo.UserMapper.findById}, or {@code null} when unavailable.
         */
        @Nullable
        public String inferMapperNamespace() {
            if (mapperOrLogger == null || mapperOrLogger.isBlank()) return null;
            int lastDot = mapperOrLogger.lastIndexOf('.');
            if (lastDot <= 0) return null;
            String candidate = mapperOrLogger.substring(0, lastDot).trim();
            return candidate.contains(".") ? candidate : null;
        }

        @Nullable
        public String inferStatementId() {
            if (mapperOrLogger == null || mapperOrLogger.isBlank()) return null;
            int lastDot = mapperOrLogger.lastIndexOf('.');
            if (lastDot <= 0 || lastDot + 1 >= mapperOrLogger.length()) return null;
            String candidate = mapperOrLogger.substring(lastDot + 1).trim();
            return candidate.isEmpty() ? null : candidate;
        }
    }

    public enum ReplayEligibility {
        READY_READ_ONLY,
        BLOCKED_WRITE_OR_DDL,
        BLOCKED_MULTI_STATEMENT,
        INCOMPLETE_BINDING,
        SYNTAX_ERROR
    }

    public static final class ReplayStep {
        public final int sequence;
        public final ConvertedEntry entry;
        public final ReplayEligibility eligibility;
        public final @Nullable String blockedReason;
        public final @Nullable ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport offlineDiagnosis;
        public final @Nullable String resolvedProjectStatement;

        public ReplayStep(int sequence,
                          @NotNull ConvertedEntry entry,
                          @NotNull ReplayEligibility eligibility,
                          @Nullable String blockedReason,
                          @Nullable ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport offlineDiagnosis,
                          @Nullable String resolvedProjectStatement) {
            this.sequence = sequence;
            this.entry = entry;
            this.eligibility = eligibility;
            this.blockedReason = blockedReason;
            this.offlineDiagnosis = offlineDiagnosis;
            this.resolvedProjectStatement = resolvedProjectStatement;
        }

        public boolean isReadyForOfflineReplay() {
            return eligibility == ReplayEligibility.READY_READ_ONLY;
        }
    }

    public static final class OfflineReplayReport {
        public final List<ReplayStep> steps;
        public final List<String> globalWarnings;
        public final int readyCount;
        public final int blockedCount;
        public final int incompleteCount;
        public final boolean hasSensitiveData;
        public final boolean executedAgainstDatabase;

        public OfflineReplayReport(@NotNull List<ReplayStep> steps, @NotNull List<String> globalWarnings) {
            this.steps = Collections.unmodifiableList(new ArrayList<>(steps));
            int ready = 0;
            int blocked = 0;
            int incomplete = 0;
            boolean sensitive = false;
            for (ReplayStep s : steps) {
                if (s.eligibility == ReplayEligibility.READY_READ_ONLY) ready++;
                else if (s.eligibility == ReplayEligibility.INCOMPLETE_BINDING) incomplete++;
                else blocked++;
                if (s.entry.sensitiveDataDetected) sensitive = true;
            }
            List<String> mergedWarnings = new ArrayList<>(globalWarnings);
            if (sensitive && mergedWarnings.stream().noneMatch(w -> w.contains("Sensitive parameter"))) {
                mergedWarnings.add("Sensitive parameter/credential data detected; sensitive literals are redacted in replay output.");
            }
            this.globalWarnings = Collections.unmodifiableList(mergedWarnings);
            this.readyCount = ready;
            this.blockedCount = blocked;
            this.incompleteCount = incomplete;
            this.hasSensitiveData = sensitive;
            this.executedAgainstDatabase = false;
        }

        /**
         * Builds a strictly read-only offline replay script with sensitive literals redacted by default:
         * safe SELECT statements are emitted cleanly, while writes, multi-statement SQL, and incomplete
         * bindings are commented out with guard reasons.
         */
        @NotNull
        public String buildSafeReplayScript() {
            return buildSafeReplayScript(true);
        }

        @NotNull
        public String buildSafeReplayScript(boolean redactSensitive) {
            StringBuilder sb = new StringBuilder();
            sb.append("-- MyBatis OpenHelper Offline Replay Script (READ-ONLY PREVIEW)\n");
            sb.append("-- Never executed automatically against any database; writes/incomplete entries are guarded.\n");
            if (hasSensitiveData) {
                sb.append("-- WARNING: Sensitive parameter/credential data detected; ")
                        .append(redactSensitive
                                ? "sensitive literals are redacted as '***REDACTED***'.\n"
                                : "unredacted literals requested — handle with care.\n");
            }
            for (ReplayStep step : steps) {
                sb.append("\n-- Step #").append(step.sequence);
                if (step.entry.threadName != null && !step.entry.threadName.isBlank()) {
                    sb.append(" [").append(step.entry.threadName).append(']');
                }
                if (step.entry.mapperOrLogger != null && !step.entry.mapperOrLogger.isBlank()) {
                    sb.append(' ').append(step.entry.mapperOrLogger);
                }
                if (step.entry.reportedRows != null) {
                    sb.append(" (logged rows=").append(step.entry.reportedRows).append(')');
                }
                sb.append(" -> ").append(step.eligibility).append('\n');
                String sqlBody = (redactSensitive && step.entry.sensitiveDataDetected
                        ? step.entry.redactedPreviewSql
                        : step.entry.formattedPreviewSql).trim();
                if (step.isReadyForOfflineReplay()) {
                    sb.append(sqlBody);
                    if (!sqlBody.endsWith(";")) sb.append(';');
                    sb.append('\n');
                } else {
                    sb.append("-- [GUARDED: ").append(step.blockedReason != null ? step.blockedReason : step.eligibility).append("]\n");
                    for (String line : sqlBody.split("\n")) {
                        sb.append("-- ").append(line).append('\n');
                    }
                }
            }
            return sb.toString().trim();
        }

        @NotNull
        public String formatReport() {
            StringBuilder sb = new StringBuilder();
            sb.append("-- MyBatis Offline Log Replay Audit (ZERO DB EXECUTION)\n");
            sb.append("-- Summary: ").append(steps.size()).append(" step(s) | ")
                    .append(readyCount).append(" ready read-only SELECT | ")
                    .append(blockedCount).append(" guarded/blocked | ")
                    .append(incompleteCount).append(" incomplete\n");
            if (!globalWarnings.isEmpty()) {
                sb.append("-- Global Warnings:\n");
                for (String w : globalWarnings) {
                    sb.append("--   * ").append(w).append('\n');
                }
            }
            for (ReplayStep step : steps) {
                sb.append("\n-- Step #").append(step.sequence).append(" [").append(step.eligibility).append("]");
                if (step.entry.threadName != null && !step.entry.threadName.isBlank()) {
                    sb.append(" thread=").append(step.entry.threadName);
                }
                if (step.entry.mapperOrLogger != null && !step.entry.mapperOrLogger.isBlank()) {
                    sb.append(" logger=").append(step.entry.mapperOrLogger);
                }
                if (step.resolvedProjectStatement != null) {
                    sb.append(" xml=").append(step.resolvedProjectStatement);
                }
                if (step.entry.reportedRows != null) {
                    sb.append(" rows=").append(step.entry.reportedRows);
                }
                if (step.entry.sensitiveDataDetected) {
                    sb.append(" [SENSITIVE_REDACTED]");
                }
                sb.append('\n');
                if (step.blockedReason != null) {
                    sb.append("--   Guard: ").append(step.blockedReason).append('\n');
                }
                if (step.offlineDiagnosis != null && !step.offlineDiagnosis.findings.isEmpty()) {
                    sb.append("--   Offline Slow-SQL Findings (").append(step.offlineDiagnosis.findings.size()).append("): ");
                    for (int i = 0; i < step.offlineDiagnosis.findings.size(); i++) {
                        if (i > 0) sb.append(", ");
                        sb.append(step.offlineDiagnosis.findings.get(i).code);
                    }
                    sb.append('\n');
                }
                String sqlToShow = step.entry.sensitiveDataDetected
                        ? step.entry.redactedPreviewSql
                        : step.entry.formattedPreviewSql;
                if (step.isReadyForOfflineReplay()) {
                    sb.append(sqlToShow).append(";\n");
                } else {
                    for (String line : sqlToShow.split("\n")) {
                        sb.append("--   ").append(line).append('\n');
                    }
                }
            }
            return sb.toString().trim();
        }
    }

    public static final class ConversionResult {
        public final List<ConvertedEntry> entries;
        public final List<String> globalWarnings;

        public ConversionResult(@NotNull List<ConvertedEntry> entries, @NotNull List<String> globalWarnings) {
            this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
            this.globalWarnings = Collections.unmodifiableList(new ArrayList<>(globalWarnings));
        }

        public boolean isEmpty() {
            return entries.isEmpty();
        }

        /**
         * Returns clean restored SQL statements (without report headers/comments) for clipboard copy
         * or handoff to offline slow-SQL diagnosis.
         */
        @NotNull
        public String formatCleanSql() {
            if (entries.isEmpty()) return "";
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < entries.size(); i++) {
                if (i > 0) sb.append(";\n\n");
                MyBatisLogConverter.ConvertedEntry e = entries.get(i);
                sb.append(e.sensitiveDataDetected ? e.redactedPreviewSql : e.formattedPreviewSql);
            }
            return sb.toString().trim();
        }

        @NotNull
        public String formatAll() {
            if (entries.isEmpty()) {
                return globalWarnings.isEmpty()
                        ? "No MyBatis '==> Preparing:' log entries found."
                        : String.join("\n", globalWarnings);
            }
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < entries.size(); i++) {
                if (i > 0) sb.append("\n\n");
                sb.append(entries.get(i).formatReport());
            }
            if (!globalWarnings.isEmpty()) {
                sb.append("\n\n-- Global Notes:\n");
                for (String w : globalWarnings) {
                    sb.append("--   * ").append(w).append('\n');
                }
            }
            return sb.toString().trim();
        }
    }

    private static final class LogMeta {
        final String threadCorrelation;
        final @Nullable String threadIdentity;
        final @Nullable String threadDisplay;
        final @Nullable String mapperOrLogger;
        final String correlationKey;

        LogMeta(@NotNull String threadCorrelation,
                @Nullable String threadIdentity,
                @Nullable String threadDisplay,
                @Nullable String mapperOrLogger) {
            this.threadCorrelation = threadCorrelation;
            this.threadIdentity = threadIdentity;
            this.threadDisplay = threadDisplay;
            this.mapperOrLogger = mapperOrLogger;
            this.correlationKey = threadCorrelation + "|" + (mapperOrLogger != null ? mapperOrLogger : "");
        }

        boolean hasThread() {
            return !threadCorrelation.isEmpty();
        }

        boolean hasLogger() {
            return mapperOrLogger != null && !mapperOrLogger.isEmpty();
        }

        boolean sameThreadIdentity(@NotNull LogMeta other) {
            if (!hasThread() || !other.hasThread()) return false;
            if (threadCorrelation.equals(other.threadCorrelation)) return true;
            if (threadIdentity == null || other.threadIdentity == null) return false;
            return threadIdentity.equals(other.threadIdentity)
                    && isExplicitThreadBracket(threadIdentity)
                    && isExplicitThreadBracket(other.threadIdentity);
        }
    }

    private static final class PendingPreparing {
        final LogMeta meta;
        final StringBuilder sql = new StringBuilder();
        final boolean batchRepeated;
        @Nullable String rawParameters;
        @Nullable Integer reportedRows;
        boolean hasParametersLine;

        PendingPreparing(@NotNull LogMeta meta, @NotNull String firstLine, boolean batchRepeated) {
            this.meta = meta;
            this.batchRepeated = batchRepeated;
            this.sql.append(firstLine.trim());
        }
    }

    private MyBatisLogConverter() {}

    /**
     * Builds a strictly offline, zero-DB replay audit and safe read-only replay script from converted log entries.
     */
    @NotNull
    public static OfflineReplayReport buildOfflineReplay(@Nullable Project project,
                                                         @NotNull ConversionResult conversion) {
        List<ReplayStep> steps = new ArrayList<>(conversion.entries.size());
        int seq = 1;
        for (ConvertedEntry entry : conversion.entries) {
            ReplayEligibility eligibility;
            String blockedReason = null;
            SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyze(
                    DynamicSqlExpander.ExpandedSql.fromRawSql(entry.executablePreviewSql));

            if (analysis.hasUnclosedLexical) {
                eligibility = ReplayEligibility.SYNTAX_ERROR;
                blockedReason = "Unclosed string literal or SQL comment.";
            } else if (!entry.complete) {
                eligibility = ReplayEligibility.INCOMPLETE_BINDING;
                blockedReason = "Missing Parameters line or placeholder/parameter count mismatch.";
            } else if (entry.multiStatement) {
                eligibility = ReplayEligibility.BLOCKED_MULTI_STATEMENT;
                blockedReason = "Multiple SQL statements detected; offline replay blocked.";
            } else if (!entry.readOnlySafe) {
                eligibility = ReplayEligibility.BLOCKED_WRITE_OR_DDL;
                blockedReason = "Non-SELECT / write statement (" + entry.statementKind
                        + ") is blocked by read-only replay guard.";
            } else {
                eligibility = ReplayEligibility.READY_READ_ONLY;
            }

            ExecutionPlanAndSlowSqlAnalyzer.SlowSqlReport diag = null;
            String resolvedStmt = null;
            if (project != null && !project.isDisposed()) {
                String ns = entry.inferMapperNamespace();
                if (eligibility == ReplayEligibility.READY_READ_ONLY) {
                    diag = ExecutionPlanAndSlowSqlAnalyzer.diagnoseSql(project, entry.executablePreviewSql, ns);
                }
                resolvedStmt = resolveProjectStatementLabel(project, ns, entry.inferStatementId());
            }

            steps.add(new ReplayStep(seq++, entry, eligibility, blockedReason, diag, resolvedStmt));
        }
        return new OfflineReplayReport(steps, conversion.globalWarnings);
    }

    @Nullable
    private static String resolveProjectStatementLabel(@NotNull Project project,
                                                       @Nullable String namespace,
                                                       @Nullable String stmtId) {
        if (namespace == null || stmtId == null) return null;
        try {
            List<XmlTag> roots = MapperXmlSupport.mapperRoots(project, namespace);
            for (XmlTag root : roots) {
                for (XmlTag sub : root.getSubTags()) {
                    if (MapperXmlSupport.isStatement(sub) && stmtId.equals(sub.getAttributeValue("id"))) {
                        return namespace + "." + stmtId + " (<" + sub.getName() + ">)";
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // Conservative fallback when indexes/PSI are unavailable
        }
        return null;
    }

    @NotNull
    public static ConversionResult convert(@Nullable String rawLogText) {
        if (rawLogText == null || rawLogText.isBlank()) {
            return new ConversionResult(Collections.emptyList(),
                    Collections.singletonList("Input log text is empty."));
        }
        String[] lines = rawLogText.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        return parseLogStream(Arrays.asList(lines), null);
    }

    /**
     * Converts a console line window ending at a clicked {@code ==> Parameters:} line and isolates
     * ONLY the entry matched by that specific parameters line (so unrelated prior queries or
     * interleaved threads in the same console buffer are not mixed into the preview).
     */
    @NotNull
    public static ConversionResult convertSingleFromConsoleWindow(@NotNull List<String> recentLines,
                                                                  @NotNull String targetParametersLine) {
        if (recentLines.isEmpty()) {
            return convert(targetParametersLine);
        }
        List<String> normalizedLines = new ArrayList<>(recentLines.size());
        for (String rawLine : recentLines) {
            if (rawLine == null) continue;
            String cleaned = rawLine.replace("\r\n", "\n").replace('\r', '\n');
            if (cleaned.endsWith("\n")) {
                cleaned = cleaned.substring(0, cleaned.length() - 1);
            }
            Collections.addAll(normalizedLines, cleaned.split("\n", -1));
        }
        String targetNormalized = targetParametersLine.replace("\r\n", "\n").replace('\r', '\n');
        if (targetNormalized.endsWith("\n")) {
            targetNormalized = targetNormalized.substring(0, targetNormalized.length() - 1);
        }
        return parseLogStream(normalizedLines, targetNormalized);
    }

    @NotNull
    private static ConversionResult parseLogStream(@NotNull List<String> lines,
                                                   @Nullable String isolateTargetParamsLine) {
        List<String> globalWarnings = new ArrayList<>();
        String joined = String.join("\n", lines);
        String lowerAll = joined.toLowerCase(Locale.ROOT);
        boolean credentialWarned = false;
        for (String marker : CREDENTIAL_MARKERS) {
            if (lowerAll.contains(marker)) {
                globalWarnings.add("Input log contains sensitive/connection marker ('" + marker
                        + "'); values are never saved or used to open connections.");
                credentialWarned = true;
                break;
            }
        }
        if (!credentialWarned && SENSITIVE_VALUE_PATTERN.matcher(joined).find()) {
            globalWarnings.add("Input log appears to contain credential/token material (Bearer/JWT/key/URI); "
                    + "values are never persisted or used to open connections.");
        }

        List<PendingPreparing> allEntries = new ArrayList<>();
        Deque<PendingPreparing> awaitingParams = new ArrayDeque<>();
        Deque<PendingPreparing> awaitingTotal = new ArrayDeque<>();
        Map<String, PendingPreparing> lastMatchedByKey = new LinkedHashMap<>();
        PendingPreparing activePreparingForMultiline = null;
        PendingPreparing activeParametersForMultiline = null;
        PendingPreparing targetMatched = null;

        for (int idx = 0; idx < lines.size(); idx++) {
            String line = lines.get(idx);
            boolean isTarget = isolateTargetParamsLine != null
                    && idx == lines.size() - 1
                    && line.equals(isolateTargetParamsLine);

            Matcher prep = PREPARING_PATTERN.matcher(line);
            if (prep.matches()) {
                activeParametersForMultiline = null;
                LogMeta meta = extractLogMeta(prep.group(1));
                PendingPreparing pending = new PendingPreparing(meta, prep.group(2), false);
                allEntries.add(pending);
                awaitingParams.addLast(pending);
                // Clear previous batch template(s) for this thread (or unthreaded correlation) when a new Preparing arrives,
                // without affecting concurrent batch templates on other threads.
                clearBatchTemplatesForNewPreparing(lastMatchedByKey, meta);
                activePreparingForMultiline = pending;
                continue;
            }

            Matcher params = PARAMETERS_PATTERN.matcher(line);
            if (params.matches()) {
                activePreparingForMultiline = null;
                activeParametersForMultiline = null;
                LogMeta meta = extractLogMeta(params.group(1));
                String paramPart = params.group(2);
                PendingPreparing matched = matchPendingForParams(awaitingParams, meta);
                if (matched == null) {
                    PendingPreparing batchTemplate = findBatchTemplate(lastMatchedByKey, meta, paramPart);
                    if (batchTemplate != null) {
                        matched = new PendingPreparing(batchTemplate.meta, batchTemplate.sql.toString(), true);
                        allEntries.add(matched);
                    }
                }
                if (matched != null) {
                    matched.rawParameters = paramPart;
                    matched.hasParametersLine = true;
                    awaitingTotal.addLast(matched);
                    lastMatchedByKey.put(matched.meta.correlationKey, matched);
                    if (looksIncompleteParametersTail(paramPart)) {
                        activeParametersForMultiline = matched;
                    }
                    if (isTarget) {
                        targetMatched = matched;
                    }
                } else if (isolateTargetParamsLine == null || isTarget) {
                    String scopeHint = meta.hasThread()
                            ? " for thread [" + meta.threadDisplay + "]"
                            : (meta.hasLogger() ? " for logger '" + meta.mapperOrLogger + "'" : "");
                    globalWarnings.add("Found '==> Parameters:'" + scopeHint
                            + " without a matching preceding '==> Preparing:' line.");
                }
                continue;
            }

            Matcher total = TOTAL_PATTERN.matcher(line);
            if (total.matches()) {
                activePreparingForMultiline = null;
                activeParametersForMultiline = null;
                try {
                    int count = Integer.parseInt(total.group(2));
                    LogMeta meta = extractLogMeta(total.group(1));
                    PendingPreparing owner = matchPendingForTotal(awaitingTotal, meta);
                    if (owner != null) {
                        owner.reportedRows = count;
                    }
                } catch (NumberFormatException ignored) {}
                continue;
            }

            // Continuation line after multi-line Preparing: or multi-line Parameters:
            String trimmed = line.trim();
            if (activePreparingForMultiline != null) {
                if (!trimmed.isEmpty() && !LOG_HEADER_START.matcher(line).matches()) {
                    if (activePreparingForMultiline.sql.length() > 0) {
                        activePreparingForMultiline.sql.append(' ');
                    }
                    activePreparingForMultiline.sql.append(trimmed);
                } else if (!trimmed.isEmpty()) {
                    activePreparingForMultiline = null;
                }
            } else if (activeParametersForMultiline != null) {
                if (!LOG_HEADER_START.matcher(line).matches()) {
                    activeParametersForMultiline.rawParameters =
                            (activeParametersForMultiline.rawParameters != null
                                    ? activeParametersForMultiline.rawParameters : "")
                                    + "\n" + line;
                    if (!looksIncompleteParametersTail(activeParametersForMultiline.rawParameters)) {
                        activeParametersForMultiline = null;
                    }
                } else {
                    activeParametersForMultiline = null;
                }
            }
        }

        if (isolateTargetParamsLine != null) {
            if (targetMatched == null) {
                return new ConversionResult(Collections.emptyList(), globalWarnings);
            }
            return new ConversionResult(Collections.singletonList(buildEntry(targetMatched)), globalWarnings);
        }

        List<ConvertedEntry> converted = new ArrayList<>(allEntries.size());
        for (PendingPreparing p : allEntries) {
            converted.add(buildEntry(p));
        }
        return new ConversionResult(converted, globalWarnings);
    }

    private static boolean looksIncompleteParametersTail(@Nullable String rawParams) {
        if (rawParams == null) return false;
        String trimmed = rawParams.trim();
        if (trimmed.isEmpty()) return false;
        if (trimmed.equals("null")) return false;
        int lastComma = trimmed.lastIndexOf(',');
        String tail = lastComma >= 0 ? trimmed.substring(lastComma + 1).trim() : trimmed;
        if (tail.isEmpty()) return true;
        return tryParseSingleParam(tail) == null;
    }

    private static void clearBatchTemplatesForNewPreparing(@NotNull Map<String, PendingPreparing> lastMatchedByKey,
                                                           @NotNull LogMeta newMeta) {
        if (lastMatchedByKey.isEmpty()) return;
        lastMatchedByKey.remove(newMeta.correlationKey);
        if (newMeta.hasThread()) {
            lastMatchedByKey.values().removeIf(cand -> newMeta.sameThreadIdentity(cand.meta));
        } else if (newMeta.hasLogger()) {
            lastMatchedByKey.values().removeIf(cand -> !cand.meta.hasThread()
                    && loggersCompatible(cand.meta.mapperOrLogger, newMeta.mapperOrLogger));
        } else {
            lastMatchedByKey.values().removeIf(cand -> !cand.meta.hasThread());
        }
    }

    @Nullable
    private static PendingPreparing findBatchTemplate(@NotNull Map<String, PendingPreparing> lastMatchedByKey,
                                                      @NotNull LogMeta meta,
                                                      @NotNull String paramPart) {
        if (paramPart.isBlank()) return null;
        PendingPreparing template = lastMatchedByKey.get(meta.correlationKey);
        if (template == null && meta.hasThread()) {
            for (PendingPreparing cand : lastMatchedByKey.values()) {
                if (meta.sameThreadIdentity(cand.meta)
                        && loggersCompatible(cand.meta.mapperOrLogger, meta.mapperOrLogger)) {
                    template = cand;
                    break;
                }
            }
        } else if (template == null && !meta.hasThread()) {
            for (PendingPreparing cand : lastMatchedByKey.values()) {
                if (!cand.meta.hasThread()
                        && loggersCompatible(cand.meta.mapperOrLogger, meta.mapperOrLogger)) {
                    template = cand;
                    break;
                }
            }
        }
        if (template == null) return null;
        // Strict isolation: never reuse a batch template across threads
        if (meta.hasThread() != template.meta.hasThread()) return null;
        if (meta.hasThread() && !meta.sameThreadIdentity(template.meta)) return null;
        int placeholders = countQuestionPlaceholders(template.sql.toString());
        if (placeholders <= 0) return null;
        List<LogParameter> parsed = parseParameters(paramPart, new ArrayList<>());
        return parsed.size() == placeholders ? template : null;
    }

    private static int countQuestionPlaceholders(@NotNull String sql) {
        SqlLexer.LexResult lex = SqlLexer.lex(sql);
        int count = 0;
        for (SqlLexer.Token tok : lex.significantTokens) {
            if (tok.kind == SqlLexer.Kind.OPERATOR && "?".equals(tok.text)) {
                count++;
            }
        }
        return count;
    }

    /**
     * Parses a MyBatis {@code Parameters:} payload string into typed {@link LogParameter} items.
     */
    @NotNull
    public static List<LogParameter> parseParameters(@Nullable String rawParams, @NotNull List<String> warnings) {
        if (rawParams == null || rawParams.isBlank()) {
            return Collections.emptyList();
        }
        List<LogParameter> result = new ArrayList<>();
        String trimmed = rawParams.trim();
        int n = trimmed.length();
        int tokenStart = 0;
        int paramIdx = 1;

        for (int i = 0; i <= n; i++) {
            boolean atEnd = (i == n);
            boolean atComma = !atEnd && trimmed.charAt(i) == ',';
            if (!atEnd && !atComma) continue;

            // Check if substring [tokenStart, i) forms a complete MyBatis parameter token
            String candidate = trimmed.substring(tokenStart, i).trim();
            if (candidate.isEmpty() && atEnd) break;

            ParsedToken parsed = tryParseSingleParam(candidate);
            if (parsed != null) {
                String literal = formatLiteral(parsed.value, parsed.typeName, parsed.isNull, warnings);
                result.add(new LogParameter(paramIdx++, parsed.value, parsed.typeName, parsed.isNull, literal));
                tokenStart = i + 1;
                while (tokenStart < n && Character.isWhitespace(trimmed.charAt(tokenStart))) {
                    tokenStart++;
                }
            } else if (atEnd && !candidate.isEmpty()) {
                // Unrecognized tail: keep safely quoted as untyped string and warn
                warnings.add("Parameter #" + paramIdx + " lacked a standard '(Type)' suffix and was safely quoted.");
                String literal = quoteSqlString(candidate);
                result.add(new LogParameter(paramIdx++, candidate, "Unknown", false, literal));
            }
        }
        return result;
    }

    private static final class ParsedToken {
        final @Nullable String value;
        final @Nullable String typeName;
        final boolean isNull;

        ParsedToken(@Nullable String value, @Nullable String typeName, boolean isNull) {
            this.value = value;
            this.typeName = typeName;
            this.isNull = isNull;
        }
    }

    @Nullable
    private static ParsedToken tryParseSingleParam(@NotNull String candidate) {
        if (candidate.equals("null")) {
            return new ParsedToken(null, null, true);
        }
        if (candidate.endsWith(")")) {
            int open = candidate.lastIndexOf('(');
            if (open >= 0) {
                String type = candidate.substring(open + 1, candidate.length() - 1).trim();
                if (!type.isEmpty() && JAVA_TYPE_NAME.matcher(type).matches()) {
                    boolean knownOrFqn = type.indexOf('.') >= 0
                            || KNOWN_MYBATIS_PARAM_TYPES.contains(type.toLowerCase(Locale.ROOT));
                    boolean spaceBeforeParen = open > 0 && Character.isWhitespace(candidate.charAt(open - 1));
                    if (knownOrFqn || !spaceBeforeParen) {
                        String val = candidate.substring(0, open);
                        return new ParsedToken(val, type, false);
                    }
                }
            }
        }
        return null;
    }

    @NotNull
    public static String formatLiteral(@Nullable String rawValue,
                                       @Nullable String typeName,
                                       boolean isNull,
                                       @NotNull List<String> warnings) {
        if (isNull || rawValue == null) {
            return "NULL";
        }
        String simpleType = typeName == null ? "" : typeName.trim();
        int dot = simpleType.lastIndexOf('.');
        if (dot >= 0) simpleType = simpleType.substring(dot + 1);
        String lowerType = simpleType.toLowerCase(Locale.ROOT);

        if (NUMERIC_TYPES.contains(lowerType)) {
            String trimmed = rawValue.trim();
            if (NUMERIC_LITERAL.matcher(trimmed).matches()) {
                return trimmed;
            }
            warnings.add("Non-numeric value '" + rawValue + "' declared as " + typeName
                    + "; safely quoted to prevent SQL distortion.");
            return quoteSqlString(rawValue);
        }
        if (BOOLEAN_TYPES.contains(lowerType)) {
            String trimmed = rawValue.trim();
            if ("true".equalsIgnoreCase(trimmed)) return "TRUE";
            if ("false".equalsIgnoreCase(trimmed)) return "FALSE";
            warnings.add("Non-boolean value '" + rawValue + "' declared as " + typeName + "; safely quoted.");
            return quoteSqlString(rawValue);
        }
        if (BINARY_TYPES.contains(lowerType)) {
            return quoteSqlString(rawValue);
        }
        return quoteSqlString(rawValue);
    }

    @NotNull
    public static String quoteSqlString(@NotNull String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        sb.append('\'');
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '\\') {
                sb.append("\\\\");
            } else if (c == '\'') {
                sb.append("''");
            } else {
                sb.append(c);
            }
        }
        sb.append('\'');
        return sb.toString();
    }

    private static ConvertedEntry buildEntry(@NotNull PendingPreparing pending) {
        String prepSql = pending.sql.toString().trim();
        List<String> warnings = new ArrayList<>();
        if (!pending.hasParametersLine) {
            warnings.add("No matching '==> Parameters:' line was found; placeholders remain unbound.");
        }
        List<LogParameter> params = parseParameters(pending.rawParameters, warnings);

        SqlLexer.LexResult lex = SqlLexer.lex(prepSql);
        List<SqlLexer.Token> questionMarks = new ArrayList<>();
        for (SqlLexer.Token tok : lex.significantTokens) {
            if (tok.kind == SqlLexer.Kind.OPERATOR && "?".equals(tok.text)) {
                questionMarks.add(tok);
            }
        }

        boolean complete = true;
        if (!pending.hasParametersLine && !questionMarks.isEmpty()) {
            complete = false;
        } else if (questionMarks.size() != params.size()) {
            complete = false;
            warnings.add("Placeholder count (" + questionMarks.size()
                    + ") does not match parameter count (" + params.size() + ").");
        }

        Map<Integer, String> placeholderColumns = inferPlaceholderColumns(lex.significantTokens);
        Set<Integer> sensitiveIndices = new LinkedHashSet<>();
        List<String> sensitiveLabels = new ArrayList<>();
        int replaceCount = Math.min(questionMarks.size(), params.size());
        for (int i = 0; i < replaceCount; i++) {
            int oneBased = i + 1;
            LogParameter lp = params.get(i);
            String col = placeholderColumns.get(i);
            boolean colSensitive = col != null && isSensitiveColumnName(col);
            boolean valSensitive = !lp.isNull && lp.rawValue != null
                    && SENSITIVE_VALUE_PATTERN.matcher(lp.rawValue).find();
            if (colSensitive || valSensitive) {
                sensitiveIndices.add(oneBased);
                if (colSensitive) {
                    sensitiveLabels.add("column '" + col + "' (param #" + oneBased + ")");
                } else {
                    sensitiveLabels.add("credential/token pattern in param #" + oneBased);
                }
            }
        }

        StringBuilder rendered = new StringBuilder(prepSql.length() + params.size() * 8);
        StringBuilder redacted = new StringBuilder(prepSql.length() + params.size() * 8);
        int cursor = 0;
        for (int i = 0; i < replaceCount; i++) {
            SqlLexer.Token q = questionMarks.get(i);
            rendered.append(prepSql, cursor, q.start);
            redacted.append(prepSql, cursor, q.start);
            rendered.append(params.get(i).formattedSqlLiteral);
            redacted.append(sensitiveIndices.contains(i + 1)
                    ? REDACTED_SQL_LITERAL
                    : params.get(i).formattedSqlLiteral);
            cursor = q.end;
        }
        rendered.append(prepSql, cursor, prepSql.length());
        redacted.append(prepSql, cursor, prepSql.length());

        String executablePreview = rendered.toString().trim();
        String formattedPreview = formatSql(executablePreview);
        String redactedFormatted = sensitiveIndices.isEmpty()
                ? formattedPreview
                : formatSql(redacted.toString().trim());
        boolean sensitiveDetected = !sensitiveIndices.isEmpty();
        if (sensitiveDetected) {
            List<String> sensitiveRawValues = new ArrayList<>();
            for (int oneBased : sensitiveIndices) {
                int pIdx = oneBased - 1;
                if (pIdx >= 0 && pIdx < params.size()) {
                    String raw = params.get(pIdx).rawValue;
                    if (raw != null && !raw.isEmpty()) sensitiveRawValues.add(raw);
                }
            }
            for (int wi = 0; wi < warnings.size(); wi++) {
                String w = warnings.get(wi);
                for (String raw : sensitiveRawValues) {
                    w = w.replace("'" + raw + "'", "'***REDACTED***'");
                }
                warnings.set(wi, w);
            }
            warnings.add("Sensitive parameter data detected (" + String.join(", ", sensitiveLabels)
                    + "); avoid sharing unredacted SQL — offline replay redacts these values automatically.");
        }

        SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyze(
                DynamicSqlExpander.ExpandedSql.fromRawSql(executablePreview));
        boolean multiStatement = hasMultipleStatements(executablePreview);
        boolean readOnlySafe = isReadOnlySelect(executablePreview, analysis, multiStatement);
        if (multiStatement) {
            warnings.add("Multiple SQL statements detected; execution/replay is restricted.");
        }
        if (analysis.hasUnclosedLexical) {
            warnings.add("SQL contains an unclosed string literal or comment.");
        }

        return new ConvertedEntry(
                pending.meta.mapperOrLogger,
                pending.meta.threadDisplay,
                pending.batchRepeated,
                prepSql,
                pending.rawParameters,
                params,
                executablePreview,
                formattedPreview,
                analysis.statementKind,
                complete,
                readOnlySafe,
                multiStatement,
                pending.reportedRows,
                warnings,
                sensitiveDetected,
                sensitiveIndices,
                redactedFormatted
        );
    }

    public static boolean hasMultipleStatements(@NotNull String sql) {
        SqlLexer.LexResult lex = SqlLexer.lex(sql);
        List<SqlLexer.Token> sig = lex.significantTokens;
        for (int i = 0; i < sig.size(); i++) {
            if (sig.get(i).isPunct(";") && i + 1 < sig.size()) {
                return true;
            }
        }
        return false;
    }

    public static boolean isReadOnlySelect(@NotNull String sql,
                                           @NotNull SqlAnalyzer.AnalysisResult analysis,
                                           boolean multiStatement) {
        if (multiStatement || analysis.hasUnclosedLexical) return false;
        if (analysis.statementKind != SqlAnalyzer.StatementKind.SELECT) return false;
        SqlLexer.LexResult lex = SqlLexer.lex(sql);
        for (SqlLexer.Token tok : lex.significantTokens) {
            if (tok.kind == SqlLexer.Kind.WORD) {
                String up = tok.upper();
                if (WRITE_OR_DDL_KEYWORDS.contains(up)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Lightweight, string/comment-safe SQL pretty printer for readable previews.
     */
    @NotNull
    public static String formatSql(@NotNull String sql) {
        String trimmed = sql.trim();
        if (trimmed.isEmpty()) return "";
        SqlLexer.LexResult lex = SqlLexer.lex(trimmed);
        if (lex.hasUnclosedLiteralOrComment) return trimmed;

        List<SqlLexer.Token> sig = lex.significantTokens;
        if (sig.isEmpty()) return trimmed;

        StringBuilder out = new StringBuilder(trimmed.length() + 32);
        int depth = 0;
        int prevEnd = 0;

        for (int i = 0; i < sig.size(); i++) {
            SqlLexer.Token tok = sig.get(i);
            boolean breakBefore = false;
            if (depth == 0 && tok.kind == SqlLexer.Kind.WORD && i > 0) {
                String up = tok.upper();
                SqlLexer.Token prev = sig.get(i - 1);
                if (up.equals("FROM") || up.equals("WHERE") || up.equals("HAVING")
                        || up.equals("LIMIT") || up.equals("OFFSET") || up.equals("SET")
                        || up.equals("VALUES") || up.equals("UNION") || up.equals("FETCH")) {
                    breakBefore = true;
                } else if (up.equals("GROUP") || up.equals("ORDER")) {
                    breakBefore = true;
                } else if (up.equals("LEFT") || up.equals("RIGHT") || up.equals("INNER")
                        || up.equals("FULL") || up.equals("CROSS")) {
                    breakBefore = true;
                } else if (up.equals("JOIN") && !prev.isKeyword("LEFT") && !prev.isKeyword("RIGHT")
                        && !prev.isKeyword("INNER") && !prev.isKeyword("FULL")
                        && !prev.isKeyword("CROSS") && !prev.isKeyword("OUTER")) {
                    breakBefore = true;
                }
            }

            if (breakBefore) {
                out.append('\n').append(tok.text);
            } else {
                String gap = trimmed.substring(prevEnd, tok.start);
                if (i == 0) {
                    out.append(tok.text);
                } else if (gap.contains("\n")) {
                    out.append(' ').append(tok.text);
                } else if (gap.isEmpty()) {
                    out.append(tok.text);
                } else {
                    out.append(' ').append(tok.text);
                }
            }

            if (tok.isPunct("(")) depth++;
            else if (tok.isPunct(")") && depth > 0) depth--;
            prevEnd = tok.end;
        }
        return out.toString().trim();
    }

    @Nullable
    private static PendingPreparing matchPendingForParams(@NotNull Deque<PendingPreparing> queue,
                                                          @NotNull LogMeta meta) {
        if (queue.isEmpty()) return null;
        // 1. Exact thread + exact logger match
        if (meta.hasThread() || meta.hasLogger()) {
            for (Iterator<PendingPreparing> it = queue.iterator(); it.hasNext(); ) {
                PendingPreparing p = it.next();
                if (meta.correlationKey.equals(p.meta.correlationKey)) {
                    it.remove();
                    return p;
                }
            }
        }
        // 2. Exact thread + compatible (e.g. abbreviated) logger match (also tolerating same-thread MDC/span changes)
        if (meta.hasThread()) {
            for (Iterator<PendingPreparing> it = queue.iterator(); it.hasNext(); ) {
                PendingPreparing p = it.next();
                if (meta.threadCorrelation.equals(p.meta.threadCorrelation)
                        && loggersCompatible(p.meta.mapperOrLogger, meta.mapperOrLogger)) {
                    it.remove();
                    return p;
                }
            }
            if (meta.threadIdentity != null) {
                for (Iterator<PendingPreparing> it = queue.iterator(); it.hasNext(); ) {
                    PendingPreparing p = it.next();
                    if (meta.sameThreadIdentity(p.meta)
                            && loggersCompatible(p.meta.mapperOrLogger, meta.mapperOrLogger)) {
                        it.remove();
                        return p;
                    }
                }
            }
            // Never steal a Preparing belonging to a different explicit thread
            return null;
        }
        // 3. No thread, explicit logger -> match only compatible logger (never steal another explicit thread or incompatible logger)
        if (meta.hasLogger()) {
            for (Iterator<PendingPreparing> it = queue.iterator(); it.hasNext(); ) {
                PendingPreparing p = it.next();
                if (!p.meta.hasThread() && loggersCompatible(p.meta.mapperOrLogger, meta.mapperOrLogger)) {
                    it.remove();
                    return p;
                }
            }
            return null;
        }
        // 4. Unprefixed plain log -> FIFO match only among unprefixed entries (or first if none have thread)
        for (Iterator<PendingPreparing> it = queue.iterator(); it.hasNext(); ) {
            PendingPreparing p = it.next();
            if (!p.meta.hasThread()) {
                it.remove();
                return p;
            }
        }
        return null;
    }

    @Nullable
    private static PendingPreparing matchPendingForTotal(@NotNull Deque<PendingPreparing> queue,
                                                         @NotNull LogMeta meta) {
        if (queue.isEmpty()) return null;
        if (meta.hasThread() || meta.hasLogger()) {
            for (Iterator<PendingPreparing> it = queue.iterator(); it.hasNext(); ) {
                PendingPreparing p = it.next();
                if (p.reportedRows != null) continue;
                if (meta.correlationKey.equals(p.meta.correlationKey)) {
                    it.remove();
                    return p;
                }
            }
        }
        if (meta.hasThread()) {
            for (Iterator<PendingPreparing> it = queue.iterator(); it.hasNext(); ) {
                PendingPreparing p = it.next();
                if (p.reportedRows != null) continue;
                if (meta.threadCorrelation.equals(p.meta.threadCorrelation)
                        && loggersCompatible(p.meta.mapperOrLogger, meta.mapperOrLogger)) {
                    it.remove();
                    return p;
                }
            }
            if (meta.threadIdentity != null) {
                for (Iterator<PendingPreparing> it = queue.iterator(); it.hasNext(); ) {
                    PendingPreparing p = it.next();
                    if (p.reportedRows != null) continue;
                    if (meta.sameThreadIdentity(p.meta)
                            && loggersCompatible(p.meta.mapperOrLogger, meta.mapperOrLogger)) {
                        it.remove();
                        return p;
                    }
                }
            }
            return null;
        }
        if (meta.hasLogger()) {
            for (Iterator<PendingPreparing> it = queue.iterator(); it.hasNext(); ) {
                PendingPreparing p = it.next();
                if (p.reportedRows != null) continue;
                if (!p.meta.hasThread() && loggersCompatible(p.meta.mapperOrLogger, meta.mapperOrLogger)) {
                    it.remove();
                    return p;
                }
            }
            return null;
        }
        for (Iterator<PendingPreparing> it = queue.iterator(); it.hasNext(); ) {
            PendingPreparing p = it.next();
            if (p.reportedRows == null && !p.meta.hasThread()) {
                it.remove();
                return p;
            }
        }
        return null;
    }

    private static boolean loggersCompatible(@Nullable String a, @Nullable String b) {
        if (a == null || a.isEmpty() || b == null || b.isEmpty()) return true;
        if (a.equals(b)) return true;
        // Handle Logback/Spring Boot abbreviated package loggers like c.e.d.UserMapper.findById vs com.example.demo.UserMapper.findById
        String tailA = lastTwoSegments(a);
        String tailB = lastTwoSegments(b);
        return tailA != null && tailA.equals(tailB);
    }

    @Nullable
    private static String lastTwoSegments(@NotNull String logger) {
        int last = logger.lastIndexOf('.');
        if (last <= 0) return null;
        int prev = logger.lastIndexOf('.', last - 1);
        return prev >= 0 ? logger.substring(prev + 1) : logger;
    }

    private static boolean isSensitiveColumnName(@NotNull String colName) {
        String lower = colName.toLowerCase(Locale.ROOT).trim();
        if (SENSITIVE_COLUMN_KEYWORDS.contains(lower)) return true;
        return lower.contains("password") || lower.contains("passwd") || lower.contains("secret")
                || lower.contains("private_key") || lower.contains("api_key") || lower.contains("apikey")
                || lower.contains("access_token") || lower.contains("refresh_token") || lower.contains("auth_token")
                || lower.contains("credit_card") || lower.contains("card_number");
    }

    @NotNull
    private static Map<Integer, String> inferPlaceholderColumns(@NotNull List<SqlLexer.Token> tokens) {
        Map<Integer, String> map = new LinkedHashMap<>();
        int n = tokens.size();
        // 1. Collect INSERT INTO tbl (c1, c2, ...) VALUES (?, ?, ...) positional columns
        List<String> insertCols = null;
        int valuesIdx = -1;
        for (int i = 0; i < n; i++) {
            if (tokens.get(i).isKeyword("INSERT")) {
                for (int j = i + 1; j < n; j++) {
                    if (tokens.get(j).isKeyword("VALUES")) {
                        valuesIdx = j;
                        break;
                    }
                    if (tokens.get(j).isPunct("(") && insertCols == null) {
                        List<String> cols = new ArrayList<>();
                        int k = j + 1;
                        while (k < n && !tokens.get(k).isPunct(")")) {
                            if (tokens.get(k).isIdent()) {
                                cols.add(tokens.get(k).unquoted);
                            }
                            k++;
                        }
                        if (!cols.isEmpty()) insertCols = cols;
                        j = k;
                    }
                }
                break;
            }
        }

        Map<String, String> sensitiveAliases = new LinkedHashMap<>();
        Set<String> keywordLike = Set.of(
                "FROM", "WHERE", "AS", "AND", "OR", "ON", "SET", "VALUES", "INTO", "GROUP", "ORDER",
                "BY", "HAVING", "LIMIT", "OFFSET", "UNION", "JOIN", "LEFT", "RIGHT", "INNER", "OUTER",
                "CROSS", "SELECT", "UPDATE", "INSERT", "DELETE", "RETURNING", "NOT", "IS", "NULL",
                "LIKE", "ILIKE", "DISTINCT", "ASC", "DESC", "DUPLICATE", "KEY", "CASE", "WHEN", "THEN", "ELSE", "END");
        for (int i = 0; i < n; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (!t.isIdent() || !isSensitiveColumnName(t.unquoted)) continue;
            String original = t.unquoted;
            int j = i + 1;
            if (j < n && tokens.get(j).isKeyword("AS")) j++;
            if (j >= n) continue;
            SqlLexer.Token aliasTok = tokens.get(j);
            if (!aliasTok.isIdent() || keywordLike.contains(aliasTok.upper())) continue;
            if (aliasTok.unquoted.equalsIgnoreCase(original)) continue;
            sensitiveAliases.putIfAbsent(aliasTok.unquoted.toLowerCase(Locale.ROOT), original);
        }

        int qIndex = 0;
        int tuplePos = 0;
        boolean inValuesTuple = false;
        for (int i = 0; i < n; i++) {
            SqlLexer.Token t = tokens.get(i);
            if (valuesIdx >= 0 && i > valuesIdx) {
                if (t.isPunct("(")) {
                    inValuesTuple = true;
                    tuplePos = 0;
                } else if (t.isPunct(")")) {
                    inValuesTuple = false;
                } else if (inValuesTuple && t.isPunct(",")) {
                    tuplePos++;
                }
            }
            if (t.kind == SqlLexer.Kind.OPERATOR && "?".equals(t.text)) {
                if (inValuesTuple && insertCols != null && tuplePos < insertCols.size()) {
                    map.put(qIndex, insertCols.get(tuplePos));
                } else if (i >= 2) {
                    SqlLexer.Token op = tokens.get(i - 1);
                    if (op.isOperator("=") || op.isOperator("!=") || op.isOperator("<>")
                            || op.isKeyword("LIKE") || op.isKeyword("ILIKE")) {
                        SqlLexer.Token lhs = tokens.get(i - 2);
                        if (lhs.isIdent()) {
                            String mappedAlias = sensitiveAliases.get(lhs.unquoted.toLowerCase(Locale.ROOT));
                            map.put(qIndex, mappedAlias != null ? mappedAlias : lhs.unquoted);
                        }
                    }
                }
                qIndex++;
            }
        }
        return map;
    }

    @NotNull
    private static LogMeta extractLogMeta(@NotNull String prefix) {
        if (prefix.isBlank()) return new LogMeta("", null, null, null);
        Matcher sb = SPRING_BOOT_HEADER.matcher(prefix);
        if (sb.find()) {
            List<String> brackets = extractBrackets(sb.group(1));
            String logger = cleanLogger(sb.group(2));
            return buildLogMeta(brackets, logger, true);
        }
        Matcher after = LEVEL_AFTER_BRACKET.matcher(prefix);
        if (after.find()) {
            List<String> brackets = extractBrackets(after.group(1));
            String logger = cleanLogger(after.group(2));
            return buildLogMeta(brackets, logger, false);
        }
        Matcher before = LEVEL_BEFORE_BRACKET.matcher(prefix);
        if (before.find()) {
            List<String> brackets = extractBrackets(before.group(1));
            String logger = cleanLogger(before.group(2));
            return buildLogMeta(brackets, logger, false);
        }
        Matcher lvl = LEVEL_AND_LOGGER.matcher(prefix);
        if (lvl.find()) {
            String logger = cleanLogger(lvl.group(1));
            return new LogMeta("", null, null, logger);
        }
        String trimmed = prefix.trim();
        if (trimmed.endsWith("-") || trimmed.endsWith(":")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1).trim();
        }
        return new LogMeta("", null, null, trimmed.isEmpty() ? null : trimmed);
    }

    @NotNull
    private static List<String> extractBrackets(@Nullable String bracketText) {
        List<String> out = new ArrayList<>();
        if (bracketText == null) return out;
        Matcher m = BRACKET_GROUP.matcher(bracketText);
        while (m.find()) {
            String v = m.group(1).trim();
            if (!v.isEmpty()) out.add(v);
        }
        return out;
    }

    @NotNull
    private static LogMeta buildLogMeta(@NotNull List<String> brackets, @Nullable String logger,
                                        boolean springBootLayout) {
        if (brackets.isEmpty()) {
            return new LogMeta("", null, null, logger);
        }
        String correlation = String.join("|", brackets);
        List<String> candidates = new ArrayList<>();
        for (String b : brackets) {
            if (!looksLikeTraceContextBracket(b)) candidates.add(b);
        }
        if (candidates.isEmpty()) candidates.addAll(brackets);

        int bestScore = Integer.MIN_VALUE;
        for (String cand : candidates) {
            bestScore = Math.max(bestScore, threadBracketScore(cand));
        }
        String chosen = null;
        // Only use the Spring Boot 3 [application] [thread] position as a tie-break when scores are equal.
        if (springBootLayout && candidates.size() >= 2
                && threadBracketScore(candidates.get(1)) == bestScore) {
            chosen = candidates.get(1);
        }
        if (chosen == null) {
            for (String cand : candidates) {
                if (threadBracketScore(cand) == bestScore) {
                    chosen = cand;
                    break;
                }
            }
        }
        if (chosen == null || chosen.isBlank()) {
            chosen = brackets.get(0);
        }
        return new LogMeta(correlation, chosen, chosen, logger);
    }

    private static boolean isExplicitThreadBracket(@Nullable String bracket) {
        if (bracket == null || bracket.isBlank()) return false;
        String s = bracket.trim();
        if (looksLikeTraceContextBracket(s)) return false;
        return THREAD_HINT_PATTERN.matcher(s).find();
    }

    private static boolean looksLikeTraceContextBracket(@NotNull String bracket) {
        String s = bracket.trim();
        if (s.indexOf(',') >= 0) return true;
        return s.matches("[0-9a-fA-F]{8,}[-.][0-9a-fA-F]{8,}");
    }

    private static int threadBracketScore(@NotNull String bracket) {
        String lower = bracket.trim().toLowerCase(Locale.ROOT);
        if (looksLikeTraceContextBracket(lower)) return -100;
        int score = 0;
        if (lower.equals("main") || lower.startsWith("main-") || lower.endsWith("-main")) score += 4;
        if (THREAD_HINT_PATTERN.matcher(lower).find()) score += 2;
        if (lower.matches(".*\\d.*")) score += 1;
        if (lower.matches(".*(?:^|[-_])(?:worker|pool|task|exec|sched|thread|nio|http|qtp|async)[-_]?\\d.*")) {
            score += 3;
        }
        return score;
    }

    @Nullable
    private static String cleanLogger(@Nullable String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.endsWith(":") || s.endsWith("-")) {
            s = s.substring(0, s.length() - 1).trim();
        }
        return s.isEmpty() ? null : s;
    }
}
