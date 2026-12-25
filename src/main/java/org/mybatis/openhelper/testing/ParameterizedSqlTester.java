package org.mybatis.openhelper.testing;

import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import com.intellij.psi.xml.XmlTagChild;
import com.intellij.psi.xml.XmlText;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.codegen.CodegenSupport;
import org.mybatis.openhelper.db.DataSourceRegistry;
import org.mybatis.openhelper.db.DatabaseMetadataModel;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.spring.SpringMapperModel;
import org.mybatis.openhelper.sql.DynamicSqlExpander;
import org.mybatis.openhelper.sql.SqlAnalyzer;
import org.mybatis.openhelper.sql.SqlLexer;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Offline parameterized SQL tester and dynamic SQL evaluator.
 * Discovers parameters from mapper Java PSI and XML placeholders, evaluates a strictly safe
 * zero-reflection OGNL subset for {@code <if>}, {@code <choose>/<when>/<otherwise>},
 * {@code <foreach>}, {@code <bind>}, {@code <where>}, {@code <set>}, {@code <trim>}, and
 * {@code <include>}, binds {@code #{...}} / {@code ${...}} values into prepared + preview SQL,
 * and validates the rendered SQL against offline schema metadata.
 * <p>
 * Strictly read-only preview: never executes statements against any real database and never stores credentials.
 */
public final class ParameterizedSqlTester {
    private static final int MAX_INCLUDE_DEPTH = 16;
    private static final int MAX_FOREACH_ITEMS = 1000;
    private static final Pattern GENERIC_PARAM_PATTERN = Pattern.compile("param([1-9][0-9]*)");
    private static final Pattern GENERIC_ARG_PATTERN = Pattern.compile("arg([0-9]+)");
    private static final Pattern SQL_INJECTION_KEYWORD_PATTERN = Pattern.compile(
            "(?i)(?:\\bunion\\s+(?:all\\s+)?select\\b|\\bor\\s+\\d+\\s*=\\s*\\d+\\b)");

    public static final class ParameterSpec {
        public final String name;
        public final String javaTypeName;
        public final @Nullable Object defaultValue;
        public final boolean collection;
        public final boolean usedInDollarInterpolation;
        public final List<String> aliases;

        public ParameterSpec(@NotNull String name, @NotNull String javaTypeName,
                             @Nullable Object defaultValue, boolean collection,
                             boolean usedInDollarInterpolation) {
            this(name, javaTypeName, defaultValue, collection, usedInDollarInterpolation, Collections.emptyList());
        }

        public ParameterSpec(@NotNull String name, @NotNull String javaTypeName,
                             @Nullable Object defaultValue, boolean collection,
                             boolean usedInDollarInterpolation,
                             @NotNull List<String> aliases) {
            this.name = name;
            this.javaTypeName = javaTypeName;
            this.defaultValue = defaultValue;
            this.collection = collection;
            this.usedInDollarInterpolation = usedInDollarInterpolation;
            this.aliases = Collections.unmodifiableList(new ArrayList<>(aliases));
        }
    }

    private static final class MethodParamEntry {
        final String canonicalName;
        final String javaTypeName;
        final @Nullable Object defaultValue;
        final boolean collection;
        final List<String> aliases;

        MethodParamEntry(@NotNull String canonicalName,
                         @NotNull String javaTypeName,
                         @Nullable Object defaultValue,
                         boolean collection,
                         @NotNull List<String> aliases) {
            this.canonicalName = canonicalName;
            this.javaTypeName = javaTypeName;
            this.defaultValue = defaultValue;
            this.collection = collection;
            this.aliases = Collections.unmodifiableList(new ArrayList<>(aliases));
        }
    }

    private static final class MethodParamPlan {
        final List<MethodParamEntry> entries = new ArrayList<>();
        final Map<String, MethodParamEntry> byCanonical = new LinkedHashMap<>();
        final Map<String, String> aliasToCanonical = new LinkedHashMap<>();
        final Set<String> conflictedAliases = new LinkedHashSet<>();
        final List<String> signatureWarnings = new ArrayList<>();

        void addEntry(@NotNull MethodParamEntry entry) {
            entries.add(entry);
            byCanonical.put(entry.canonicalName, entry);
            for (String alias : entry.aliases) {
                aliasToCanonical.put(alias, entry.canonicalName);
            }
        }

        @NotNull
        String rewriteAliasPath(@NotNull String path) {
            String root = rootSegment(path);
            String canonical = aliasToCanonical.get(root);
            if (canonical == null) return path;
            int dot = path.indexOf('.');
            return dot >= 0 ? canonical + path.substring(dot) : canonical;
        }
    }

    public static final class BoundParameter {
        public final int index;
        public final String expression;
        public final @Nullable Object value;
        public final String sqlLiteral;
        public final @Nullable String jdbcType;

        public BoundParameter(int index, @NotNull String expression, @Nullable Object value,
                              @NotNull String sqlLiteral, @Nullable String jdbcType) {
            this.index = index;
            this.expression = expression;
            this.value = value;
            this.sqlLiteral = sqlLiteral;
            this.jdbcType = jdbcType;
        }
    }

    public static final class TestPreviewResult {
        public final String statementId;
        public final String tagName;
        public final @Nullable String mapperNamespace;
        public final String preparedSql;
        public final String renderedSql;
        public final String formattedPreviewSql;
        public final List<BoundParameter> boundParameters;
        public final List<ParameterSpec> discoveredParameters;
        public final SqlAnalyzer.StatementKind statementKind;
        public final boolean readOnlySafe;
        public final boolean executedAgainstDatabase;
        public final List<String> warnings;
        public final List<String> schemaDiagnostics;

        public TestPreviewResult(@NotNull String statementId,
                                 @NotNull String tagName,
                                 @NotNull String preparedSql,
                                 @NotNull String renderedSql,
                                 @NotNull String formattedPreviewSql,
                                 @NotNull List<BoundParameter> boundParameters,
                                 @NotNull List<ParameterSpec> discoveredParameters,
                                 @NotNull SqlAnalyzer.StatementKind statementKind,
                                 boolean readOnlySafe,
                                 @NotNull List<String> warnings,
                                 @NotNull List<String> schemaDiagnostics) {
            this(statementId, tagName, null, preparedSql, renderedSql, formattedPreviewSql,
                    boundParameters, discoveredParameters, statementKind, readOnlySafe, warnings, schemaDiagnostics);
        }

        public TestPreviewResult(@NotNull String statementId,
                                 @NotNull String tagName,
                                 @Nullable String mapperNamespace,
                                 @NotNull String preparedSql,
                                 @NotNull String renderedSql,
                                 @NotNull String formattedPreviewSql,
                                 @NotNull List<BoundParameter> boundParameters,
                                 @NotNull List<ParameterSpec> discoveredParameters,
                                 @NotNull SqlAnalyzer.StatementKind statementKind,
                                 boolean readOnlySafe,
                                 @NotNull List<String> warnings,
                                 @NotNull List<String> schemaDiagnostics) {
            this.statementId = statementId;
            this.tagName = tagName;
            this.mapperNamespace = mapperNamespace;
            this.preparedSql = preparedSql;
            this.renderedSql = renderedSql;
            this.formattedPreviewSql = formattedPreviewSql;
            this.boundParameters = Collections.unmodifiableList(new ArrayList<>(boundParameters));
            this.discoveredParameters = Collections.unmodifiableList(new ArrayList<>(discoveredParameters));
            this.statementKind = statementKind;
            this.readOnlySafe = readOnlySafe;
            this.executedAgainstDatabase = false;
            this.warnings = Collections.unmodifiableList(new ArrayList<>(warnings));
            this.schemaDiagnostics = Collections.unmodifiableList(new ArrayList<>(schemaDiagnostics));
        }

        @NotNull
        public String formatReport() {
            StringBuilder sb = new StringBuilder();
            sb.append("-- Statement: <").append(tagName).append(" id=\"").append(statementId).append("\">");
            if (mapperNamespace != null && !mapperNamespace.isBlank()) {
                sb.append(" [").append(mapperNamespace).append(']');
            }
            sb.append('\n');
            sb.append("-- Mode: OFFLINE PREVIEW ONLY (never executed against any database)\n");
            sb.append("-- Safety: ").append(readOnlySafe
                    ? "READ-ONLY SELECT"
                    : "READ-ONLY GUARD: non-SELECT/restricted statement (" + statementKind + ") — preview only").append('\n');
            sb.append("\n-- Prepared SQL (?):\n").append(preparedSql).append('\n');
            sb.append("\n-- Bound Parameters (").append(boundParameters.size()).append("):\n");
            if (boundParameters.isEmpty()) {
                sb.append("--   (none)\n");
            } else {
                for (BoundParameter bp : boundParameters) {
                    sb.append("--   ").append(bp.index).append(". ").append(bp.expression)
                            .append(" = ").append(bp.sqlLiteral);
                    if (bp.jdbcType != null) sb.append(" (jdbcType=").append(bp.jdbcType).append(')');
                    sb.append('\n');
                }
            }
            sb.append("\n-- Rendered Preview SQL:\n").append(formattedPreviewSql);
            if (!warnings.isEmpty()) {
                sb.append("\n\n-- Warnings:\n");
                for (String w : warnings) sb.append("--   * ").append(w).append('\n');
            }
            if (!schemaDiagnostics.isEmpty()) {
                sb.append("\n\n-- Offline Schema Checks:\n");
                for (String d : schemaDiagnostics) sb.append("--   * ").append(d).append('\n');
            }
            return sb.toString().trim();
        }
    }

    private ParameterizedSqlTester() {}

    /**
     * Resolves a unique XML statement tag from either an XML statement/child element or a Java mapper method.
     */
    @Nullable
    public static XmlTag resolveStatementTag(@Nullable PsiElement element) {
        if (element == null) return null;
        if (element instanceof XmlTag && MapperXmlSupport.isStatement((XmlTag) element)) {
            XmlTag tag = (XmlTag) element;
            return MapperXmlSupport.isMapper(tag.getParentTag()) ? tag : null;
        }
        XmlTag tag = com.intellij.psi.util.PsiTreeUtil.getParentOfType(element, XmlTag.class, false);
        while (tag != null && !MapperXmlSupport.isStatement(tag)) {
            if (!MapperXmlSupport.isMapperTag(tag)) {
                tag = null;
                break;
            }
            tag = tag.getParentTag();
        }
        if (tag != null && MapperXmlSupport.isMapper(tag.getParentTag())) {
            return tag;
        }
        PsiMethod method = com.intellij.psi.util.PsiTreeUtil.getParentOfType(element, PsiMethod.class, false);
        if (method != null) {
            List<XmlTag> targets = MapperXmlSupport.statementTargets(method);
            if (targets.size() == 1) return targets.get(0);
        }
        return null;
    }

    /**
     * Extracts parameter specifications from the mapped Java method signature (if uniquely resolved)
     * merged with placeholders and dynamic tags found in the XML statement.
     */
    @NotNull
    public static List<ParameterSpec> extractParameters(@NotNull XmlTag statementTag) {
        Map<String, ParameterSpec> specs = new LinkedHashMap<>();

        // 1. Inspect mapped Java method parameters via PSI (including MyBatis paramN / collection aliases)
        MethodParamPlan plan = buildMethodParamPlan(statementTag);
        for (MethodParamEntry entry : plan.entries) {
            specs.put(entry.canonicalName, new ParameterSpec(
                    entry.canonicalName,
                    entry.javaTypeName,
                    entry.defaultValue,
                    entry.collection,
                    false,
                    entry.aliases));
        }

        // 2. Scan XML placeholders & <foreach collection="..."> (skipping local foreach item/index and bind names)
        Set<String> localVars = new HashSet<>();
        Set<String> dollarPaths = new HashSet<>();
        Set<String> collectionPaths = new HashSet<>();
        Set<String> xmlPaths = new LinkedHashSet<>();
        scanXmlParameters(statementTag, localVars, xmlPaths, dollarPaths, collectionPaths, new HashSet<>());

        for (String rawPath : xmlPaths) {
            String rawRoot = rootSegment(rawPath);
            if (rawRoot.isEmpty() || localVars.contains(rawRoot)) continue;
            boolean isDollar = dollarPaths.contains(rawPath) || dollarPaths.contains(rawRoot);
            boolean isCol = collectionPaths.contains(rawPath) || collectionPaths.contains(rawRoot);
            String path = plan.rewriteAliasPath(rawPath);
            String root = rootSegment(path);
            ParameterSpec existing = specs.get(path);
            if (existing == null && specs.containsKey(root)) {
                // If root is already registered (e.g. bean/map param or aliased param), populate nested map defaults & dollar flag
                ParameterSpec rootSpec = specs.get(root);
                if (path.indexOf('.') > 0 && rootSpec.defaultValue instanceof Map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> mapDef = (Map<String, Object>) rootSpec.defaultValue;
                    String nestedPath = path.substring(root.length() + 1);
                    if (!nestedPath.isEmpty() && !hasNestedKey(mapDef, nestedPath)) {
                        Object nestedDef = isCol ? List.of(1L, 2L) : suggestDefaultByName(nestedPath);
                        putNestedBinding(mapDef, nestedPath, nestedDef);
                    }
                }
                if (isDollar && !rootSpec.usedInDollarInterpolation) {
                    specs.put(root, new ParameterSpec(rootSpec.name, rootSpec.javaTypeName,
                            rootSpec.defaultValue, rootSpec.collection, true, rootSpec.aliases));
                }
                continue;
            }
            if (existing == null) {
                Object defVal;
                if ("_databaseId".equals(path)) {
                    defVal = resolveDefaultDatabaseId(statementTag);
                } else {
                    defVal = isCol ? List.of(1L, 2L) : suggestDefaultByName(path);
                }
                String typeName = isCol ? "List<Object>" : inferTypeNameByDefault(defVal);
                specs.put(path, new ParameterSpec(path, typeName, defVal, isCol, isDollar));
            } else if (isDollar && !existing.usedInDollarInterpolation) {
                specs.put(path, new ParameterSpec(existing.name, existing.javaTypeName,
                        existing.defaultValue, existing.collection, true, existing.aliases));
            }
        }
        return new ArrayList<>(specs.values());
    }

    /**
     * Builds a default sample bindings map from {@link #extractParameters(XmlTag)}.
     */
    @NotNull
    public static Map<String, Object> buildDefaultBindings(@NotNull XmlTag statementTag) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (ParameterSpec spec : extractParameters(statementTag)) {
            putNestedBinding(map, spec.name, spec.defaultValue);
        }
        return map;
    }

    /**
     * Evaluates dynamic SQL tags with {@code bindings} and renders both prepared ({@code ?}) and preview SQL.
     * Strictly offline and read-only: never executes any SQL against a database.
     */
    @NotNull
    public static TestPreviewResult evaluateAndRender(@NotNull XmlTag statementTag,
                                                      @Nullable Map<String, Object> bindings) {
        return evaluateAndRender(statementTag, bindings, Collections.emptyList());
    }

    @NotNull
    static TestPreviewResult evaluateAndRender(@NotNull XmlTag statementTag,
                                               @Nullable Map<String, Object> bindings,
                                               @NotNull List<String> extraWarnings) {
        List<ParameterSpec> discovered = extractParameters(statementTag);
        MethodParamPlan plan = buildMethodParamPlan(statementTag);
        Map<String, Object> rawBindings = bindings != null
                ? new LinkedHashMap<>(bindings)
                : buildDefaultBindings(statementTag);

        EvalContext ctx = new EvalContext(statementTag);
        ctx.warnings.addAll(extraWarnings);
        ctx.warnings.addAll(plan.signatureWarnings);
        Map<String, Object> effectiveBindings = normalizeBindingsForEvaluation(rawBindings, plan, ctx.warnings);
        injectBuiltInVariables(statementTag, plan, effectiveBindings);
        PsiFile containingFile = statementTag.getContainingFile();
        if (containingFile != null) {
            VirtualFile vf = containingFile.getVirtualFile();
            if (vf != null) {
                Document doc = FileDocumentManager.getInstance().getCachedDocument(vf);
                if (doc != null && PsiDocumentManager.getInstance(statementTag.getProject()).isUncommited(doc)) {
                    ctx.warnings.add("XML document has uncommitted editor edits; preview reflects the last committed PSI snapshot.");
                }
            }
            if (PsiTreeUtil.hasErrorElements(statementTag)) {
                ctx.warnings.add("XML statement contains syntax errors; preview may be incomplete.");
            }
        }
        EvalBuffer buf = new EvalBuffer();
        evalChildren(statementTag, effectiveBindings, buf, ctx, Collections.emptyMap());

        String preparedSql = normalizeWhitespace(buf.prepared.toString());
        String renderedSql = normalizeWhitespace(buf.rendered.toString());
        String formattedPreview = MyBatisLogConverter.formatSql(renderedSql);

        SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyze(
                DynamicSqlExpander.ExpandedSql.fromRawSql(renderedSql));
        boolean multiStatement = MyBatisLogConverter.hasMultipleStatements(renderedSql);
        boolean readOnlySafe = MyBatisLogConverter.isReadOnlySelect(renderedSql, analysis, multiStatement);

        if (multiStatement) {
            ctx.warnings.add("Multiple SQL statements detected in rendered preview; execution is blocked.");
        }
        if (analysis.hasUnclosedLexical) {
            ctx.warnings.add("Rendered SQL contains an unclosed string literal or comment.");
        }
        if (!readOnlySafe && analysis.statementKind != SqlAnalyzer.StatementKind.UNKNOWN) {
            ctx.warnings.add("Read-only guard: " + analysis.statementKind
                    + " statement is preview-only and will never be executed.");
        }
        if ((analysis.statementKind == SqlAnalyzer.StatementKind.UPDATE
                || analysis.statementKind == SqlAnalyzer.StatementKind.DELETE)
                && !analysis.hasWhereClause) {
            ctx.warnings.add("Dangerous " + analysis.statementKind
                    + " without WHERE clause in rendered SQL for current parameter values.");
        }
        for (SqlAnalyzer.SyntaxIssue si : analysis.syntaxIssues) {
            ctx.warnings.add("Rendered SQL syntax note: " + si.message);
        }

        List<String> schemaDiags = runOfflineSchemaCheck(statementTag, analysis);
        String stmtId = statementTag.getAttributeValue("id");
        XmlTag mapperRoot = statementTag.getParentTag();
        String namespace = mapperRoot != null ? mapperRoot.getAttributeValue("namespace") : null;
        return new TestPreviewResult(
                stmtId != null ? stmtId : "(anonymous)",
                statementTag.getName(),
                namespace != null && !namespace.isBlank() ? namespace.trim() : null,
                preparedSql,
                renderedSql,
                formattedPreview,
                ctx.boundParams,
                discovered,
                analysis.statementKind,
                readOnlySafe,
                ctx.warnings,
                schemaDiags
        );
    }

    /**
     * Parses simple line-based {@code key = value} bindings (supporting nested dotted keys,
     * numbers, booleans, {@code null}, quoted strings, {@code [a, b, c]} lists, and {@code {k: v}} maps).
     */
    @NotNull
    public static Map<String, Object> parseUserBindings(@Nullable String rawText) {
        return parseUserBindingsWithWarnings(rawText, new ArrayList<>());
    }

    @NotNull
    public static Map<String, Object> parseUserBindingsWithWarnings(@Nullable String rawText,
                                                                    @NotNull List<String> warnings) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (rawText == null || rawText.isBlank()) return map;
        String[] lines = rawText.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        for (int lineIdx = 0; lineIdx < lines.length; lineIdx++) {
            String trimmed = lines[lineIdx].trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith("//") || trimmed.startsWith("--")) {
                continue;
            }
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                warnings.add("Ignored malformed binding line #" + (lineIdx + 1) + " (expected 'key = value').");
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            String valStr = trimmed.substring(eq + 1).trim();
            putNestedBinding(map, key, parseScalarOrListValue(valStr, key, warnings));
        }
        return map;
    }

    @NotNull
    public static String formatBindingsForEditor(@NotNull Map<String, Object> bindings) {
        StringBuilder sb = new StringBuilder();
        appendFormattedBindings("", bindings, sb);
        return sb.toString().trim();
    }

    @SuppressWarnings("unchecked")
    private static void appendFormattedBindings(@NotNull String prefix, @NotNull Map<String, Object> map,
                                                @NotNull StringBuilder sb) {
        for (Map.Entry<String, Object> e : map.entrySet()) {
            String key = prefix.isEmpty() ? e.getKey() : prefix + "." + e.getKey();
            Object v = e.getValue();
            if (v instanceof Map) {
                Map<String, Object> sub = (Map<String, Object>) v;
                if (sub.isEmpty()) {
                    sb.append(key).append(" = {}\n");
                } else {
                    appendFormattedBindings(key, sub, sb);
                }
            } else {
                sb.append(key).append(" = ").append(formatBindingValue(v)).append('\n');
            }
        }
    }

    private static String formatBindingValue(@Nullable Object v) {
        if (v == null) return "null";
        if (v instanceof String) return "'" + escapeBindingString((String) v) + "'";
        if (v instanceof Map) {
            Map<?, ?> m = (Map<?, ?>) v;
            StringBuilder sb = new StringBuilder("{");
            int idx = 0;
            for (Map.Entry<?, ?> e : m.entrySet()) {
                if (idx++ > 0) sb.append(", ");
                sb.append(formatBindingMapKey(String.valueOf(e.getKey())))
                        .append(": ").append(formatBindingValue(e.getValue()));
            }
            sb.append('}');
            return sb.toString();
        }
        if (v instanceof List) {
            List<?> list = (List<?>) v;
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < list.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(formatBindingValue(list.get(i)));
            }
            sb.append(']');
            return sb.toString();
        }
        return String.valueOf(v);
    }

    @NotNull
    private static String escapeBindingString(@NotNull String raw) {
        StringBuilder sb = new StringBuilder(raw.length() + 8);
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '\'': sb.append("''"); break;
                case '\n': sb.append("\\u000A"); break;
                case '\r': sb.append("\\u000D"); break;
                case '\t': sb.append("\\u0009"); break;
                default:
                    if (c < 0x20 || c == 0x7f) {
                        sb.append(String.format(Locale.ROOT, "\\u%04X", (int) c));
                    } else {
                        sb.append(c);
                    }
            }
        }
        return sb.toString();
    }

    @NotNull
    private static String formatBindingMapKey(@NotNull String key) {
        boolean bare = !key.isEmpty();
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '_' || c == '$' || c == '.' || c == '-')) {
                bare = false;
                break;
            }
        }
        return bare ? key : "'" + escapeBindingString(key) + "'";
    }

    private static final class ParsedBindingLiteral {
        final boolean ok;
        final @Nullable String value;

        ParsedBindingLiteral(boolean ok, @Nullable String value) {
            this.ok = ok;
            this.value = value;
        }
    }

    @NotNull
    private static ParsedBindingLiteral parseQuotedBindingLiteral(@NotNull String s,
                                                                 char quote,
                                                                 @NotNull String keyForWarning,
                                                                 @NotNull List<String> warnings) {
        StringBuilder sb = new StringBuilder(s.length());
        int n = s.length();
        int i = 1;
        String quoteName = quote == '\'' ? "single" : "double";
        while (i < n) {
            char c = s.charAt(i++);
            if (c == quote) {
                if (quote == '\'' && i < n && s.charAt(i) == '\'') {
                    sb.append('\'');
                    i++;
                    continue;
                }
                if (i == n) {
                    return new ParsedBindingLiteral(true, sb.toString());
                }
                warnings.add("Malformed " + quoteName + "-quoted value for binding '" + keyForWarning
                        + "' (trailing characters after closing quote); treated as literal string.");
                return new ParsedBindingLiteral(false, null);
            }
            if (c == '\\' && i < n) {
                char esc = s.charAt(i);
                if (esc == '\\') {
                    sb.append('\\');
                    i++;
                    continue;
                }
                if (esc == quote) {
                    sb.append(quote);
                    i++;
                    continue;
                }
                if (esc == 'u' && i + 4 < n) {
                    int cp = 0;
                    boolean validHex = true;
                    for (int k = 1; k <= 4; k++) {
                        int hv = Character.digit(s.charAt(i + k), 16);
                        if (hv < 0) {
                            validHex = false;
                            break;
                        }
                        cp = (cp << 4) | hv;
                    }
                    if (validHex) {
                        sb.append((char) cp);
                        i += 5;
                        continue;
                    }
                }
                // Match SafeOgnlEvaluator: unknown backslash escapes consume the backslash and
                // keep the escaped character literally (for example \\' becomes ').
                sb.append(esc);
                i++;
                continue;
            }
            sb.append(c);
        }
        warnings.add("Unclosed " + quoteName + "-quoted value for binding '" + keyForWarning
                + "'; treated as literal string.");
        return new ParsedBindingLiteral(false, null);
    }

    @Nullable
    private static Object parseScalarOrListValue(@NotNull String raw,
                                                 @NotNull String keyForWarning,
                                                 @NotNull List<String> warnings) {
        String s = raw.trim();
        if (s.isEmpty() || "null".equalsIgnoreCase(s)) return null;
        if ("true".equalsIgnoreCase(s)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(s)) return Boolean.FALSE;
        if (s.startsWith("'")) {
            ParsedBindingLiteral parsed = parseQuotedBindingLiteral(s, '\'', keyForWarning, warnings);
            return parsed.ok && parsed.value != null ? parsed.value : s;
        }
        if (s.startsWith("\"")) {
            ParsedBindingLiteral parsed = parseQuotedBindingLiteral(s, '"', keyForWarning, warnings);
            return parsed.ok && parsed.value != null ? parsed.value : s;
        }
        if (s.startsWith("[")) {
            if (!s.endsWith("]")) {
                warnings.add("Unclosed list literal for binding '" + keyForWarning + "'; treated as literal string.");
                return s;
            }
            String inner = s.substring(1, s.length() - 1).trim();
            if (inner.isEmpty()) return Collections.emptyList();
            List<Object> list = new ArrayList<>();
            for (String part : splitTopLevel(inner, ',')) {
                if (!part.isEmpty()) list.add(parseScalarOrListValue(part, keyForWarning, warnings));
            }
            return list;
        }
        if (s.startsWith("{")) {
            if (!s.endsWith("}")) {
                warnings.add("Unclosed map literal for binding '" + keyForWarning + "'; treated as literal string.");
                return s;
            }
            String inner = s.substring(1, s.length() - 1).trim();
            Map<String, Object> objMap = new LinkedHashMap<>();
            if (inner.isEmpty()) return objMap;
            for (String entry : splitTopLevel(inner, ',')) {
                if (entry.isEmpty()) continue;
                int colon = findTopLevelChar(entry, ':');
                if (colon <= 0) {
                    warnings.add("Malformed map entry '" + entry + "' in binding '" + keyForWarning + "'.");
                    continue;
                }
                String k = entry.substring(0, colon).trim();
                if (!k.isEmpty() && (k.charAt(0) == '\'' || k.charAt(0) == '"')) {
                    char q = k.charAt(0);
                    ParsedBindingLiteral parsedKey = parseQuotedBindingLiteral(k, q, keyForWarning + " key", warnings);
                    if (!parsedKey.ok || parsedKey.value == null) continue;
                    k = parsedKey.value;
                }
                String v = entry.substring(colon + 1).trim();
                objMap.put(k, parseScalarOrListValue(v, keyForWarning + "." + k, warnings));
            }
            return objMap;
        }
        try {
            if (s.contains(".")) return new BigDecimal(s);
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            return s;
        }
    }

    @NotNull
    private static List<String> splitTopLevel(@NotNull String inner, char delimiter) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        char quote = 0;
        int bracketDepth = 0;
        int braceDepth = 0;
        for (int i = 0; i <= inner.length(); i++) {
            char c = i < inner.length() ? inner.charAt(i) : delimiter;
            if (quote != 0) {
                if (quote == '\'' && c == '\'' && i + 1 < inner.length() && inner.charAt(i + 1) == '\'') {
                    i++;
                    continue;
                }
                if (quote == '"' && c == '\\' && i + 1 < inner.length()) {
                    i++;
                    continue;
                }
                if (c == quote) quote = 0;
                continue;
            }
            if (c == '\'' || c == '"') {
                quote = c;
            } else if (c == '[') {
                bracketDepth++;
            } else if (c == ']' && bracketDepth > 0) {
                bracketDepth--;
            } else if (c == '{') {
                braceDepth++;
            } else if (c == '}' && braceDepth > 0) {
                braceDepth--;
            } else if (c == delimiter && bracketDepth == 0 && braceDepth == 0) {
                parts.add(inner.substring(start, i).trim());
                start = i + 1;
            }
        }
        return parts;
    }

    private static int findTopLevelChar(@NotNull String s, char target) {
        char quote = 0;
        int depth = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (quote == '\'' && c == '\'' && i + 1 < s.length() && s.charAt(i + 1) == '\'') {
                    i++;
                    continue;
                }
                if (quote == '"' && c == '\\' && i + 1 < s.length()) {
                    i++;
                    continue;
                }
                if (c == quote) quote = 0;
                continue;
            }
            if (c == '\'' || c == '"') quote = c;
            else if (c == '[' || c == '{') depth++;
            else if ((c == ']' || c == '}') && depth > 0) depth--;
            else if (c == target && depth == 0) return i;
        }
        return -1;
    }

    private static boolean hasNestedKey(@NotNull Map<?, ?> root, @NotNull String dottedKey) {
        String[] parts = dottedKey.split("\\.");
        Object curr = root;
        for (String p : parts) {
            if (!(curr instanceof Map)) return false;
            Map<?, ?> m = (Map<?, ?>) curr;
            if (!m.containsKey(p)) return false;
            curr = m.get(p);
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static void putNestedBinding(@NotNull Map<String, Object> root, @NotNull String dottedKey, @Nullable Object value) {
        String[] parts = dottedKey.split("\\.");
        Map<String, Object> curr = root;
        for (int i = 0; i < parts.length - 1; i++) {
            String seg = parts[i].trim();
            if (seg.isEmpty()) continue;
            Object existing = curr.get(seg);
            if (!(existing instanceof Map)) {
                Map<String, Object> next = new LinkedHashMap<>();
                curr.put(seg, next);
                curr = next;
            } else {
                curr = (Map<String, Object>) existing;
            }
        }
        String last = parts[parts.length - 1].trim();
        if (!last.isEmpty()) {
            curr.put(last, value);
        }
    }

    @Nullable
    private static PsiMethod resolveMappedMethod(@NotNull XmlTag statementTag) {
        XmlAttribute idAttr = statementTag.getAttribute("id");
        if (idAttr == null || idAttr.getValueElement() == null) return null;
        Set<PsiMethod> methods = MapperXmlSupport.statementMethods(idAttr.getValueElement());
        if (methods.size() != 1) return null;
        return methods.iterator().next();
    }

    private static boolean isSpecialMyBatisParameter(@NotNull PsiParameter parameter, @NotNull PsiType type) {
        if (InheritanceUtil.isInheritor(type, "org.apache.ibatis.session.RowBounds")
                || InheritanceUtil.isInheritor(type, "org.apache.ibatis.session.ResultHandler")) {
            return true;
        }
        return SpringMapperModel.isMyBatisPlusPageType(type) && extractParamAlias(parameter) == null;
    }

    private static boolean isOtherPositionGenericParam(@NotNull String name, int oneBasedPos) {
        Matcher m = GENERIC_PARAM_PATTERN.matcher(name);
        if (!m.matches()) return false;
        try {
            int n = Integer.parseInt(m.group(1));
            return n != oneBasedPos;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    private static boolean isOtherPositionGenericArg(@NotNull String name, int zeroBasedPos) {
        Matcher m = GENERIC_ARG_PATTERN.matcher(name);
        if (!m.matches()) return false;
        try {
            int n = Integer.parseInt(m.group(1));
            return n != zeroBasedPos;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }

    @NotNull
    private static MethodParamPlan buildMethodParamPlan(@NotNull XmlTag statementTag) {
        MethodParamPlan plan = new MethodParamPlan();
        PsiMethod method = resolveMappedMethod(statementTag);
        if (method == null) return plan;

        List<PsiParameter> bindable = new ArrayList<>();
        for (PsiParameter p : method.getParameterList().getParameters()) {
            PsiType t = p.getType();
            if (isSpecialMyBatisParameter(p, t)) {
                continue;
            }
            bindable.add(p);
        }
        if (bindable.isEmpty()) return plan;

        List<String> explicitNames = new ArrayList<>(bindable.size());
        boolean hasAnyParamAnnotation = false;
        for (PsiParameter p : bindable) {
            String exp = extractParamAlias(p);
            explicitNames.add(exp);
            if (exp != null) hasAnyParamAnnotation = true;
        }

        // Single unannotated parameter: MyBatis passes the root directly (no param1 ParamMap alias).
        if (bindable.size() == 1 && !hasAnyParamAnnotation) {
            PsiParameter only = bindable.get(0);
            PsiType type = only.getType();
            if (type instanceof PsiArrayType) {
                plan.addEntry(new MethodParamEntry("array", type.getPresentableText(),
                        suggestDefaultForType(type), true, Collections.emptyList()));
                return plan;
            }
            if (InheritanceUtil.isInheritor(type, "java.util.Collection")) {
                boolean isList = InheritanceUtil.isInheritor(type, "java.util.List");
                String key = isList ? "list" : "collection";
                List<String> aliases = isList ? List.of("collection") : Collections.emptyList();
                plan.addEntry(new MethodParamEntry(key, type.getPresentableText(),
                        suggestDefaultForType(type), true, aliases));
                return plan;
            }
            PsiClass cls = PsiUtil.resolveClassInType(type);
            if (CodegenSupport.isProjectEntityClass(cls)) {
                for (CodegenSupport.EntityFieldInfo f : CodegenSupport.inspectEntityFields(cls)) {
                    if (f.scalarMappable) {
                        plan.addEntry(new MethodParamEntry(f.fieldName, f.psiType.getPresentableText(),
                                suggestDefaultForType(f.psiType), false, Collections.emptyList()));
                    }
                }
                return plan;
            }
            String pName = only.getName();
            if (pName != null && !pName.isBlank()) {
                plan.addEntry(new MethodParamEntry(pName, type.getPresentableText(),
                        suggestDefaultForType(type), false, Collections.emptyList()));
            }
            return plan;
        }

        // Pass 1: reserve explicit @Param names (detect duplicate @Param declarations)
        Map<String, Integer> explicitOwnerIndex = new LinkedHashMap<>();
        Set<Integer> duplicateExplicitIndices = new HashSet<>();
        for (int i = 0; i < bindable.size(); i++) {
            String exp = explicitNames.get(i);
            if (exp != null) {
                Integer prev = explicitOwnerIndex.putIfAbsent(exp, i);
                if (prev != null) {
                    duplicateExplicitIndices.add(i);
                    plan.signatureWarnings.add("Duplicate @Param(\"" + exp + "\") on parameters #"
                            + (prev + 1) + " and #" + (i + 1) + "; parameter #" + (i + 1)
                            + " kept separately.");
                }
            }
        }

        // Pass 2: assign deterministic canonical names without letting unannotated names clobber @Param or other paramN
        String[] canonicalNames = new String[bindable.size()];
        Set<String> usedCanonicalNames = new LinkedHashSet<>(explicitOwnerIndex.keySet());
        for (int i = 0; i < bindable.size(); i++) {
            int pos = i + 1;
            String exp = explicitNames.get(i);
            if (exp != null && !duplicateExplicitIndices.contains(i)) {
                canonicalNames[i] = exp;
                continue;
            }
            String candidate = null;
            if (exp == null) {
                String javaName = bindable.get(i).getName();
                if (javaName != null && !javaName.isBlank()) {
                    if (isOtherPositionGenericParam(javaName, pos)) {
                        plan.conflictedAliases.add(javaName);
                        plan.signatureWarnings.add("Unannotated parameter #" + pos + " named '" + javaName
                                + "' conflicts with MyBatis generic alias '" + javaName
                                + "'; skipping automatic alias binding for '" + javaName + "'.");
                    } else if (isOtherPositionGenericArg(javaName, method.getParameterList().getParameterIndex(bindable.get(i)))) {
                        plan.conflictedAliases.add(javaName);
                        plan.signatureWarnings.add("Unannotated parameter #" + pos + " named '" + javaName
                                + "' conflicts with MyBatis generic alias '" + javaName
                                + "'; skipping automatic alias binding for '" + javaName + "'.");
                    } else if (!explicitOwnerIndex.containsKey(javaName) && !usedCanonicalNames.contains(javaName)) {
                        candidate = javaName;
                    }
                }
            }
            if (candidate == null) {
                String generic = "param" + pos;
                if (!usedCanonicalNames.contains(generic)) {
                    candidate = generic;
                } else {
                    String argFallback = "arg" + i;
                    int suffix = pos;
                    while (usedCanonicalNames.contains(argFallback)) {
                        argFallback = "arg" + (suffix++);
                    }
                    candidate = argFallback;
                }
            }
            canonicalNames[i] = candidate;
            usedCanonicalNames.add(candidate);
        }

        // Pass 3: build entries and attach valid MyBatis paramN aliases (never overwriting explicit/used/conflicted names)
        for (int i = 0; i < bindable.size(); i++) {
            PsiParameter p = bindable.get(i);
            int pos = i + 1;
            String canonical = canonicalNames[i];
            String generic = "param" + pos;
            List<String> aliases = new ArrayList<>();
            if (!generic.equals(canonical)
                    && !explicitOwnerIndex.containsKey(generic)
                    && !usedCanonicalNames.contains(generic)
                    && !plan.conflictedAliases.contains(generic)) {
                aliases.add(generic);
            }
            // Unannotated multi-parameter entries also receive MyBatis arg0/arg1... aliases when conflict-free
            if (explicitNames.get(i) == null && bindable.size() > 1) {
                String argAlias = "arg" + method.getParameterList().getParameterIndex(p);
                if (!argAlias.equals(canonical)
                        && !explicitOwnerIndex.containsKey(argAlias)
                        && !usedCanonicalNames.contains(argAlias)
                        && !plan.conflictedAliases.contains(argAlias)) {
                    aliases.add(argAlias);
                    if (statementTag.getText().contains(argAlias)) {
                        plan.signatureWarnings.add("Preview assumes '" + argAlias
                                + "' is available. Verify useActualParamName and compiler -parameters settings.");
                    }
                }
            }

            PsiType type = p.getType();
            boolean isCol = type instanceof PsiArrayType || InheritanceUtil.isInheritor(type, "java.util.Collection");
            PsiClass cls = PsiUtil.resolveClassInType(type);
            if (!isCol && CodegenSupport.isProjectEntityClass(cls)) {
                Map<String, Object> beanMap = new LinkedHashMap<>();
                for (CodegenSupport.EntityFieldInfo f : CodegenSupport.inspectEntityFields(cls)) {
                    if (f.scalarMappable) {
                        beanMap.put(f.fieldName, suggestDefaultForType(f.psiType));
                    }
                }
                plan.addEntry(new MethodParamEntry(canonical, type.getPresentableText(), beanMap, false, aliases));
            } else {
                plan.addEntry(new MethodParamEntry(canonical, type.getPresentableText(),
                        suggestDefaultForType(type), isCol, aliases));
            }
        }
        return plan;
    }

    @NotNull
    private static Map<String, Object> normalizeBindingsForEvaluation(@NotNull Map<String, Object> rawBindings,
                                                                      @NotNull MethodParamPlan plan,
                                                                      @NotNull List<String> warnings) {
        Map<String, Object> expanded = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : rawBindings.entrySet()) {
            String key = e.getKey();
            if (key == null) continue;
            if (key.indexOf('.') >= 0) {
                putNestedBinding(expanded, key, e.getValue());
            } else {
                expanded.put(key, e.getValue());
            }
        }
        if (plan.entries.isEmpty()) {
            return expanded;
        }

        Map<String, Object> scope = new LinkedHashMap<>(expanded);
        for (MethodParamEntry entry : plan.entries) {
            if (entry.aliases.isEmpty()) continue;
            String canonical = entry.canonicalName;
            boolean hasCanonical = expanded.containsKey(canonical);
            Object resolvedVal = hasCanonical ? expanded.get(canonical) : null;
            boolean hasAny = hasCanonical;
            String chosenSource = canonical;

            for (String alias : entry.aliases) {
                if (!expanded.containsKey(alias)) continue;
                Object aliasVal = expanded.get(alias);
                if (!hasAny) {
                    resolvedVal = aliasVal;
                    hasAny = true;
                    chosenSource = alias;
                } else if (resolvedVal instanceof Map && aliasVal instanceof Map) {
                    resolvedVal = mergeNestedMaps(chosenSource, alias, "",
                            (Map<?, ?>) resolvedVal, (Map<?, ?>) aliasVal, warnings);
                } else if (!valuesEquivalent(resolvedVal, aliasVal)) {
                    warnings.add("Conflicting bindings for parameter '" + chosenSource
                            + "' and MyBatis alias '" + alias + "'; using '" + chosenSource + "' = "
                            + formatJavaValueAsSql(resolvedVal) + ".");
                }
            }

            if (hasAny) {
                scope.put(canonical, resolvedVal);
                for (String alias : entry.aliases) {
                    scope.put(alias, resolvedVal);
                }
            }
        }
        return scope;
    }

    @SuppressWarnings("unchecked")
    @NotNull
    private static Map<String, Object> mergeNestedMaps(@NotNull String canonicalRoot,
                                                       @NotNull String aliasRoot,
                                                       @NotNull String prefix,
                                                       @NotNull Map<?, ?> canonicalMap,
                                                       @NotNull Map<?, ?> aliasMap,
                                                       @NotNull List<String> warnings) {
        Map<String, Object> merged = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : canonicalMap.entrySet()) {
            if (e.getKey() != null) {
                merged.put(String.valueOf(e.getKey()), e.getValue());
            }
        }
        for (Map.Entry<?, ?> e : aliasMap.entrySet()) {
            if (e.getKey() == null) continue;
            String k = String.valueOf(e.getKey());
            String subPath = prefix.isEmpty() ? k : prefix + "." + k;
            if (!merged.containsKey(k)) {
                merged.put(k, e.getValue());
            } else {
                Object canonVal = merged.get(k);
                Object aliasVal = e.getValue();
                if (canonVal instanceof Map && aliasVal instanceof Map) {
                    merged.put(k, mergeNestedMaps(canonicalRoot, aliasRoot, subPath,
                            (Map<?, ?>) canonVal, (Map<?, ?>) aliasVal, warnings));
                } else if (!valuesEquivalent(canonVal, aliasVal)) {
                    warnings.add("Conflicting bindings for '" + canonicalRoot + "." + subPath
                            + "' and MyBatis alias '" + aliasRoot + "." + subPath
                            + "'; using '" + canonicalRoot + "." + subPath + "' = "
                            + formatJavaValueAsSql(canonVal) + ".");
                }
            }
        }
        return merged;
    }

    private static boolean valuesEquivalent(@Nullable Object a, @Nullable Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (a instanceof Number && b instanceof Number) {
            try {
                return new BigDecimal(a.toString()).compareTo(new BigDecimal(b.toString())) == 0;
            } catch (NumberFormatException ignored) {
                return Objects.equals(a, b);
            }
        }
        if (a instanceof Map && b instanceof Map) {
            Map<?, ?> ma = (Map<?, ?>) a;
            Map<?, ?> mb = (Map<?, ?>) b;
            if (ma.size() != mb.size()) return false;
            for (Map.Entry<?, ?> e : ma.entrySet()) {
                if (!mb.containsKey(e.getKey()) || !valuesEquivalent(e.getValue(), mb.get(e.getKey()))) {
                    return false;
                }
            }
            return true;
        }
        if (a instanceof List && b instanceof List) {
            List<?> la = (List<?>) a;
            List<?> lb = (List<?>) b;
            if (la.size() != lb.size()) return false;
            for (int i = 0; i < la.size(); i++) {
                if (!valuesEquivalent(la.get(i), lb.get(i))) return false;
            }
            return true;
        }
        return Objects.equals(a, b);
    }

    @Nullable
    private static String extractParamAlias(@NotNull PsiParameter parameter) {
        PsiAnnotation ann = parameter.getAnnotation(CodegenSupport.PARAM_ANNOTATION);
        if (ann == null) return null;
        PsiAnnotationMemberValue v = ann.findDeclaredAttributeValue("value");
        if (v == null) return null;
        Object obj = JavaPsiFacade.getInstance(parameter.getProject())
                .getConstantEvaluationHelper().computeConstantExpression(v);
        if (obj instanceof String && !((String) obj).isBlank()) {
            return ((String) obj).trim();
        }
        return null;
    }

    @Nullable
    private static Object suggestDefaultForType(@Nullable PsiType type) {
        return suggestDefaultForType(type, new HashSet<>());
    }

    @Nullable
    private static Object suggestDefaultForType(@Nullable PsiType type, @NotNull Set<String> visitedEntities) {
        if (type == null) return "sample";
        if (type instanceof PsiArrayType) {
            Object elem = suggestDefaultForType(((PsiArrayType) type).getComponentType(), visitedEntities);
            return List.of(elem != null ? elem : 1L);
        }
        if (InheritanceUtil.isInheritor(type, "java.util.Collection")) {
            PsiType elem = PsiUtil.substituteTypeParameter(type, "java.util.Collection", 0, false);
            if (elem == null) {
                elem = PsiUtil.substituteTypeParameter(type, "java.lang.Iterable", 0, false);
            }
            if (elem == null && type instanceof PsiClassType) {
                PsiType[] typeParams = ((PsiClassType) type).getParameters();
                if (typeParams.length == 1) elem = typeParams[0];
            }
            Object v1 = suggestDefaultForType(elem, visitedEntities);
            return List.of(v1 != null ? v1 : 1L);
        }
        if (InheritanceUtil.isInheritor(type, "java.util.Map") || isUnresolvedMapType(type)) {
            return new LinkedHashMap<String, Object>();
        }
        String canonical = CodegenSupport.boxedCanonicalName(type);
        if ("java.lang.Long".equals(canonical)) return 1L;
        if ("java.lang.Integer".equals(canonical) || "java.lang.Short".equals(canonical)
                || "java.lang.Byte".equals(canonical)) return 1;
        if ("java.lang.Double".equals(canonical) || "java.lang.Float".equals(canonical)) return 1.0;
        if ("java.math.BigDecimal".equals(canonical)) return new BigDecimal("10.00");
        if ("java.math.BigInteger".equals(canonical)) return 1L;
        if ("java.lang.Boolean".equals(canonical)) return Boolean.TRUE;
        if ("java.time.LocalDate".equals(canonical) || "java.sql.Date".equals(canonical)) return "2026-01-01";
        if ("java.time.LocalTime".equals(canonical) || "java.sql.Time".equals(canonical)) return "12:00:00";
        if ("java.time.LocalDateTime".equals(canonical) || "java.util.Date".equals(canonical)
                || "java.sql.Timestamp".equals(canonical)) return "2026-01-01 00:00:00";
        PsiClass cls = PsiUtil.resolveClassInType(type);
        if (cls != null && CodegenSupport.isProjectEntityClass(cls)) {
            String fqn = cls.getQualifiedName();
            if (fqn != null && visitedEntities.add(fqn)) {
                try {
                    Map<String, Object> beanMap = new LinkedHashMap<>();
                    for (CodegenSupport.EntityFieldInfo f : CodegenSupport.inspectEntityFields(cls)) {
                        if (f.scalarMappable) {
                            beanMap.put(f.fieldName, suggestDefaultForType(f.psiType, visitedEntities));
                        } else if (f.psiType instanceof PsiArrayType
                                || InheritanceUtil.isInheritor(f.psiType, "java.util.Collection")) {
                            beanMap.put(f.fieldName, suggestDefaultForType(f.psiType, visitedEntities));
                        }
                    }
                    if (!beanMap.isEmpty()) {
                        return beanMap;
                    }
                } finally {
                    visitedEntities.remove(fqn);
                }
            }
        }
        return "sample";
    }

    private static boolean isUnresolvedMapType(@NotNull PsiType type) {
        String canonical = CodegenSupport.boxedCanonicalName(type);
        if ("java.util.Map".equals(canonical) || "java.util.HashMap".equals(canonical)
                || "java.util.LinkedHashMap".equals(canonical)) {
            return true;
        }
        String presentable = type.getPresentableText();
        return "Map".equals(presentable) || presentable.startsWith("Map<");
    }

    private static Object suggestDefaultByName(@NotNull String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.equals("id") || lower.endsWith("id") || lower.endsWith("_id")
                || lower.equals("limit") || lower.equals("offset") || lower.contains("count") || lower.contains("age")) {
            return 1L;
        }
        if (lower.startsWith("is") || lower.contains("enabled") || lower.contains("active") || lower.contains("deleted")) {
            return Boolean.TRUE;
        }
        if (lower.contains("amount") || lower.contains("price") || lower.contains("total")) {
            return new BigDecimal("10.00");
        }
        return "sample";
    }

    private static String inferTypeNameByDefault(@Nullable Object val) {
        if (val instanceof Long) return "Long";
        if (val instanceof Integer) return "Integer";
        if (val instanceof Boolean) return "Boolean";
        if (val instanceof BigDecimal) return "BigDecimal";
        if (val instanceof List) return "List<Object>";
        return "String";
    }

    private static final Set<String> OGNL_KEYWORDS = Set.of(
            "and", "or", "not", "null", "true", "false", "eq", "neq", "lt", "lte", "gt", "gte",
            "new", "in", "instanceof", "_parameter"
    );

    private static final Set<String> OGNL_INTRINSIC_PROPERTIES = Set.of(
            "length", "size", "empty", "isempty"
    );

    @NotNull
    private static String resolveDefaultDatabaseId(@NotNull XmlTag statementTag) {
        Project project = statementTag.getProject();
        XmlTag mapperRoot = statementTag.getParentTag();
        String namespace = mapperRoot != null ? mapperRoot.getAttributeValue("namespace") : null;
        DatabaseMetadataModel.CatalogResolution res = DataSourceRegistry.getInstance(project)
                .resolveForNamespace(namespace);
        MyBatisSettingsState.PaginationDialect dialect =
                (!res.ambiguous && res.catalog != null && !res.catalog.isEmpty())
                        ? res.catalog.descriptor.dialect
                        : MyBatisSettingsState.getInstance().paginationDialect;
        if (dialect == null) return "mysql";
        switch (dialect) {
            case POSTGRESQL: return "postgresql";
            case ORACLE: return "oracle";
            case SQL_STANDARD: return "sql";
            case MYSQL:
            default: return "mysql";
        }
    }

    private static void injectBuiltInVariables(@NotNull XmlTag statementTag,
                                               @NotNull MethodParamPlan plan,
                                               @NotNull Map<String, Object> scope) {
        if (!scope.containsKey("_databaseId")) {
            scope.put("_databaseId", resolveDefaultDatabaseId(statementTag));
        }
        if (!scope.containsKey("_parameter")) {
            if (plan.entries.size() == 1 && plan.aliasToCanonical.isEmpty()) {
                MethodParamEntry only = plan.entries.get(0);
                if (scope.containsKey(only.canonicalName)) {
                    scope.put("_parameter", scope.get(only.canonicalName));
                } else {
                    scope.put("_parameter", scope.isEmpty() ? null : new LinkedHashMap<>(scope));
                }
            } else {
                scope.put("_parameter", scope.isEmpty() ? null : new LinkedHashMap<>(scope));
            }
        }
    }

    @NotNull
    public static String formatBindingsForSqlLab(@NotNull XmlTag statementTag,
                                                 @NotNull Map<String, Object> bindings) {
        StringBuilder sb = new StringBuilder();
        String body = formatBindingsForEditor(bindings);
        if (body.isEmpty()) {
            sb.append("# (no parameters detected)");
        } else {
            sb.append(body);
        }
        MethodParamPlan plan = buildMethodParamPlan(statementTag);
        if (!plan.aliasToCanonical.isEmpty()) {
            sb.append("\n# Aliases: ");
            boolean first = true;
            for (Map.Entry<String, String> e : plan.aliasToCanonical.entrySet()) {
                if (!first) sb.append(", ");
                first = false;
                MethodParamEntry entry = plan.byCanonical.get(e.getValue());
                sb.append(e.getKey()).append(" -> ").append(e.getValue());
                if (entry != null) {
                    sb.append(" (").append(entry.javaTypeName).append(')');
                }
            }
        }
        return sb.toString();
    }

    private static void scanOgnlIdentifiers(@NotNull String rawExpr,
                                            @NotNull Set<String> localVars,
                                            @NotNull Set<String> xmlPaths) {
        String decoded = rawExpr.replace("&amp;", "&").replace("&lt;", "<")
                .replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").trim();
        if (decoded.isEmpty() || SafeOgnlEvaluator.containsUnsafeMarkerOutsideStrings(decoded)) return;
        try {
            List<SafeOgnlEvaluator.Tok> toks = SafeOgnlEvaluator.tokenize(decoded);
            int n = toks.size();
            for (int i = 0; i < n; i++) {
                SafeOgnlEvaluator.Tok t = toks.get(i);
                if (t.kind != SafeOgnlEvaluator.TokKind.IDENT) continue;
                if (i > 0 && toks.get(i - 1).kind == SafeOgnlEvaluator.TokKind.DOT) continue;
                String lower = t.text.toLowerCase(Locale.ROOT);
                if (OGNL_KEYWORDS.contains(lower)) continue;
                // Skip standalone method call
                if (i + 1 < n && toks.get(i + 1).kind == SafeOgnlEvaluator.TokKind.LPAREN) continue;

                StringBuilder path = new StringBuilder(t.text);
                int j = i;
                while (j + 2 < n
                        && toks.get(j + 1).kind == SafeOgnlEvaluator.TokKind.DOT
                        && toks.get(j + 2).kind == SafeOgnlEvaluator.TokKind.IDENT) {
                    // Stop before method call like .isEmpty() or .size()
                    if (j + 3 < n && toks.get(j + 3).kind == SafeOgnlEvaluator.TokKind.LPAREN) {
                        j += 2;
                        break;
                    }
                    String prop = toks.get(j + 2).text;
                    if (OGNL_INTRINSIC_PROPERTIES.contains(prop.toLowerCase(Locale.ROOT))) {
                        j += 2;
                        break;
                    }
                    path.append('.').append(prop);
                    j += 2;
                }
                i = j;
                String full = path.toString();
                if (!localVars.contains(rootSegment(full))) {
                    xmlPaths.add(full);
                }
            }
        } catch (IllegalArgumentException ignored) {
            // Malformed or unsupported OGNL expression: skip conservatively
        }
    }

    private static void scanXmlParameters(@NotNull XmlTag tag,
                                          @NotNull Set<String> localVars,
                                          @NotNull Set<String> xmlPaths,
                                          @NotNull Set<String> dollarPaths,
                                          @NotNull Set<String> collectionPaths,
                                          @NotNull Set<XmlTag> visitedIncludes) {
        for (XmlTagChild child : tag.getValue().getChildren()) {
            if (child instanceof XmlText) {
                SqlLexer.LexResult lex = SqlLexer.lex(child.getText());
                for (SqlLexer.Token tok : lex.significantTokens) {
                    if (tok.kind == SqlLexer.Kind.PLACEHOLDER_HASH || tok.kind == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                        String path = extractPlaceholderPath(tok.unquoted);
                        if (!path.isEmpty() && !localVars.contains(rootSegment(path))) {
                            xmlPaths.add(path);
                            if (tok.kind == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                                dollarPaths.add(path);
                            }
                        }
                    }
                }
            } else if (child instanceof XmlTag) {
                XmlTag sub = (XmlTag) child;
                if (!MapperXmlSupport.isMapperTag(sub)) continue;
                String name = sub.getName();
                if ("bind".equals(name)) {
                    String valExpr = sub.getAttributeValue("value");
                    if (valExpr != null && !valExpr.isBlank()) {
                        scanOgnlIdentifiers(valExpr, localVars, xmlPaths);
                    }
                    String bn = sub.getAttributeValue("name");
                    if (bn != null && !bn.isBlank()) localVars.add(bn.trim());
                    continue;
                }
                if ("if".equals(name) || "when".equals(name)) {
                    String testExpr = sub.getAttributeValue("test");
                    if (testExpr != null && !testExpr.isBlank()) {
                        scanOgnlIdentifiers(testExpr, localVars, xmlPaths);
                    }
                    scanXmlParameters(sub, new HashSet<>(localVars), xmlPaths, dollarPaths, collectionPaths, visitedIncludes);
                    continue;
                }
                if ("foreach".equals(name)) {
                    String col = sub.getAttributeValue("collection");
                    if (col != null && !col.isBlank()) {
                        String trimmed = col.trim();
                        if (!localVars.contains(rootSegment(trimmed))) {
                            xmlPaths.add(trimmed);
                            collectionPaths.add(trimmed);
                        }
                    }
                    Set<String> nestedLocals = new HashSet<>(localVars);
                    String item = sub.getAttributeValue("item");
                    if (item != null && !item.isBlank()) nestedLocals.add(item.trim());
                    String index = sub.getAttributeValue("index");
                    if (index != null && !index.isBlank()) nestedLocals.add(index.trim());
                    scanXmlParameters(sub, nestedLocals, xmlPaths, dollarPaths, collectionPaths, visitedIncludes);
                    continue;
                }
                if ("include".equals(name)) {
                    String refid = sub.getAttributeValue("refid");
                    if (refid != null && !refid.isBlank()) {
                        List<XmlAttributeValue> targets = MapperXmlSupport.resolveIdTargets(sub, "sql", refid.trim());
                        if (targets.size() == 1) {
                            XmlTag sqlTag = MapperXmlSupport.tagOf(targets.get(0));
                            if (sqlTag != null && visitedIncludes.add(sqlTag)) {
                                scanXmlParameters(sqlTag, new HashSet<>(localVars), xmlPaths, dollarPaths, collectionPaths, visitedIncludes);
                            }
                        }
                    }
                    continue;
                }
                scanXmlParameters(sub, new HashSet<>(localVars), xmlPaths, dollarPaths, collectionPaths, visitedIncludes);
            }
        }
    }

    private static final class EvalBuffer {
        final StringBuilder prepared = new StringBuilder();
        final StringBuilder rendered = new StringBuilder();

        void appendBoth(@NotNull String text) {
            prepared.append(text);
            rendered.append(text);
        }

        void appendSpaceIfNeeded() {
            if (prepared.length() > 0 && !Character.isWhitespace(prepared.charAt(prepared.length() - 1))) {
                prepared.append(' ');
            }
            if (rendered.length() > 0 && !Character.isWhitespace(rendered.charAt(rendered.length() - 1))) {
                rendered.append(' ');
            }
        }

        boolean hasContent() {
            return !SqlLexer.lex(rendered.toString()).significantTokens.isEmpty();
        }
    }

    private static final class EvalContext {
        final Deque<XmlTag> includeStack = new ArrayDeque<>();
        final List<BoundParameter> boundParams = new ArrayList<>();
        final List<String> warnings = new ArrayList<>();

        EvalContext(@NotNull XmlTag root) {
            includeStack.push(root);
        }
    }

    private static void evalChildren(@NotNull XmlTag parent,
                                     @NotNull Map<String, Object> scope,
                                     @NotNull EvalBuffer out,
                                     @NotNull EvalContext ctx,
                                     @NotNull Map<String, String> properties) {
        Map<String, Object> currentScope = new LinkedHashMap<>(scope);
        for (XmlTagChild child : parent.getValue().getChildren()) {
            if (child instanceof XmlText) {
                evalXmlText((XmlText) child, currentScope, out, ctx, properties);
            } else if (child instanceof XmlTag) {
                evalTag((XmlTag) child, currentScope, out, ctx, properties);
            }
        }
    }

    private static void evalTag(@NotNull XmlTag tag,
                                @NotNull Map<String, Object> scope,
                                @NotNull EvalBuffer out,
                                @NotNull EvalContext ctx,
                                @NotNull Map<String, String> properties) {
        if (!MapperXmlSupport.isMapperTag(tag)) return;
        String name = tag.getName();
        switch (name) {
            case "selectKey":
                return;
            case "bind": {
                String varName = tag.getAttributeValue("name");
                String valExpr = tag.getAttributeValue("value");
                if (varName != null && !varName.isBlank() && valExpr != null && !valExpr.isBlank()) {
                    SafeOgnlEvaluator.EvalOutcome res = SafeOgnlEvaluator.evaluate(valExpr, scope);
                    if (res.warning != null) ctx.warnings.add("<bind name=\"" + varName + "\">: " + res.warning);
                    scope.put(varName.trim(), res.value);
                }
                return;
            }
            case "if": {
                String test = tag.getAttributeValue("test");
                if (test == null || test.isBlank()) return;
                SafeOgnlEvaluator.EvalOutcome res = SafeOgnlEvaluator.evaluate(test, scope);
                if (res.warning != null) ctx.warnings.add("<if test=\"" + test + "\">: " + res.warning);
                if (SafeOgnlEvaluator.isTruthy(res.value)) {
                    out.appendSpaceIfNeeded();
                    evalChildren(tag, scope, out, ctx, properties);
                }
                return;
            }
            case "choose": {
                boolean matched = false;
                XmlTag otherwiseTag = null;
                for (XmlTag sub : tag.getSubTags()) {
                    if (!MapperXmlSupport.isMapperTag(sub)) continue;
                    if ("when".equals(sub.getName())) {
                        String test = sub.getAttributeValue("test");
                        if (test != null && !test.isBlank()) {
                            SafeOgnlEvaluator.EvalOutcome res = SafeOgnlEvaluator.evaluate(test, scope);
                            if (res.warning != null) ctx.warnings.add("<when test=\"" + test + "\">: " + res.warning);
                            if (SafeOgnlEvaluator.isTruthy(res.value)) {
                                out.appendSpaceIfNeeded();
                                evalChildren(sub, scope, out, ctx, properties);
                                matched = true;
                                break;
                            }
                        }
                    } else if ("otherwise".equals(sub.getName()) && otherwiseTag == null) {
                        otherwiseTag = sub;
                    }
                }
                if (!matched && otherwiseTag != null) {
                    out.appendSpaceIfNeeded();
                    evalChildren(otherwiseTag, scope, out, ctx, properties);
                }
                return;
            }
            case "where": {
                evalTrimmedContainer(tag, scope, out, ctx, properties,
                        "WHERE", null, List.of("AND", "OR"), Collections.emptyList(), true);
                return;
            }
            case "set": {
                evalTrimmedContainer(tag, scope, out, ctx, properties,
                        "SET", null, List.of(","), List.of(","), false);
                return;
            }
            case "trim": {
                String prefix = tag.getAttributeValue("prefix");
                String suffix = tag.getAttributeValue("suffix");
                List<String> preOv = splitOverrides(tag.getAttributeValue("prefixOverrides"));
                List<String> sufOv = splitOverrides(tag.getAttributeValue("suffixOverrides"));
                evalTrimmedContainer(tag, scope, out, ctx, properties, prefix, suffix, preOv, sufOv, false);
                return;
            }
            case "foreach": {
                evalForeach(tag, scope, out, ctx, properties);
                return;
            }
            case "include": {
                evalInclude(tag, scope, out, ctx, properties);
                return;
            }
            default:
                evalChildren(tag, scope, out, ctx, properties);
        }
    }

    private static void evalTrimmedContainer(@NotNull XmlTag tag,
                                             @NotNull Map<String, Object> scope,
                                             @NotNull EvalBuffer out,
                                             @NotNull EvalContext ctx,
                                             @NotNull Map<String, String> properties,
                                             @Nullable String prefix,
                                             @Nullable String suffix,
                                             @NotNull List<String> prefixOverrides,
                                             @NotNull List<String> suffixOverrides,
                                             boolean wordBoundary) {
        EvalBuffer inner = new EvalBuffer();
        evalChildren(tag, scope, inner, ctx, properties);
        if (!inner.hasContent()) return;

        String prep = applyStringTrim(inner.prepared.toString(), prefixOverrides, suffixOverrides, wordBoundary);
        String rend = applyStringTrim(inner.rendered.toString(), prefixOverrides, suffixOverrides, wordBoundary);

        out.appendSpaceIfNeeded();
        if (prefix != null && !prefix.isEmpty()) {
            out.appendBoth(prefix);
            if (!Character.isWhitespace(prefix.charAt(prefix.length() - 1))) {
                out.appendBoth(" ");
            }
        }
        out.prepared.append(prep);
        out.rendered.append(rend);
        if (suffix != null && !suffix.isEmpty()) {
            out.appendBoth(suffix);
        }
    }

    private static void evalForeach(@NotNull XmlTag tag,
                                    @NotNull Map<String, Object> scope,
                                    @NotNull EvalBuffer out,
                                    @NotNull EvalContext ctx,
                                    @NotNull Map<String, String> properties) {
        String colExpr = tag.getAttributeValue("collection");
        String itemName = tag.getAttributeValue("item");
        String indexName = tag.getAttributeValue("index");
        String open = tag.getAttributeValue("open");
        String close = tag.getAttributeValue("close");
        String separator = tag.getAttributeValue("separator");
        if (colExpr == null || colExpr.isBlank()) return;

        SafeOgnlEvaluator.EvalOutcome outcome = SafeOgnlEvaluator.evaluate(colExpr.trim(), scope);
        if (outcome.warning != null) ctx.warnings.add("<foreach collection=\"" + colExpr + "\">: " + outcome.warning);
        if (outcome.value != null
                && !(outcome.value instanceof Map)
                && !(outcome.value instanceof Iterable)
                && !outcome.value.getClass().isArray()) {
            ctx.warnings.add("<foreach collection=\"" + colExpr + "\"> resolved to non-iterable value ("
                    + outcome.value.getClass().getSimpleName() + "); loop skipped.");
            return;
        }
        List<Map.Entry<Object, Object>> entries = toIterableEntries(outcome.value);
        if (entries.isEmpty()) return;

        if (entries.size() > MAX_FOREACH_ITEMS) {
            ctx.warnings.add("<foreach collection=\"" + colExpr + "\"> truncated to " + MAX_FOREACH_ITEMS + " items.");
            entries = entries.subList(0, MAX_FOREACH_ITEMS);
        }

        out.appendSpaceIfNeeded();
        if (open != null && !open.isEmpty()) out.appendBoth(open);
        for (int i = 0; i < entries.size(); i++) {
            if (i > 0 && separator != null) {
                out.appendBoth(separator);
            }
            Map<String, Object> iterScope = new LinkedHashMap<>(scope);
            if (itemName != null && !itemName.isBlank()) {
                iterScope.put(itemName.trim(), entries.get(i).getValue());
            }
            if (indexName != null && !indexName.isBlank()) {
                iterScope.put(indexName.trim(), entries.get(i).getKey());
            }
            EvalBuffer iterBuf = new EvalBuffer();
            evalChildren(tag, iterScope, iterBuf, ctx, properties);
            out.prepared.append(iterBuf.prepared.toString().trim());
            out.rendered.append(iterBuf.rendered.toString().trim());
        }
        if (close != null && !close.isEmpty()) out.appendBoth(close);
    }

    private static void evalInclude(@NotNull XmlTag includeTag,
                                    @NotNull Map<String, Object> scope,
                                    @NotNull EvalBuffer out,
                                    @NotNull EvalContext ctx,
                                    @NotNull Map<String, String> parentProps) {
        String refid = includeTag.getAttributeValue("refid");
        if (refid == null || refid.isBlank()) return;
        String resolvedRef = substituteProps(refid.trim(), parentProps);
        List<XmlAttributeValue> targets = MapperXmlSupport.resolveIdTargets(includeTag, "sql", resolvedRef);
        if (targets.size() != 1) {
            ctx.warnings.add("Unable to uniquely resolve <include refid=\"" + resolvedRef + "\">.");
            return;
        }
        XmlTag sqlTag = MapperXmlSupport.tagOf(targets.get(0));
        if (sqlTag == null) return;
        if (ctx.includeStack.contains(sqlTag) || ctx.includeStack.size() >= MAX_INCLUDE_DEPTH) {
            ctx.warnings.add("Cyclic <include refid=\"" + resolvedRef + "\"> skipped.");
            return;
        }
        Map<String, String> childProps = new LinkedHashMap<>(parentProps);
        for (XmlTag prop : includeTag.findSubTags("property")) {
            if (!MapperXmlSupport.isMapperTag(prop)) continue;
            String k = prop.getAttributeValue("name");
            String v = prop.getAttributeValue("value");
            if (k != null && !k.isBlank() && v != null) {
                childProps.put(k.trim(), substituteProps(v, parentProps));
            }
        }
        ctx.includeStack.push(sqlTag);
        try {
            out.appendSpaceIfNeeded();
            evalChildren(sqlTag, scope, out, ctx, childProps);
        } finally {
            ctx.includeStack.pop();
        }
    }

    private static void evalXmlText(@NotNull XmlText xmlText,
                                    @NotNull Map<String, Object> scope,
                                    @NotNull EvalBuffer out,
                                    @NotNull EvalContext ctx,
                                    @NotNull Map<String, String> properties) {
        String text = decodeXmlAndCdata(xmlText.getText());
        if (!properties.isEmpty()) {
            text = substituteProps(text, properties);
        }
        if (text.isEmpty()) return;

        SqlLexer.LexResult lex = SqlLexer.lex(text);
        int cursor = 0;
        for (SqlLexer.Token tok : lex.significantTokens) {
            if (tok.kind == SqlLexer.Kind.PLACEHOLDER_HASH) {
                out.appendBoth(text.substring(cursor, tok.start));
                String path = extractPlaceholderPath(tok.unquoted);
                String jdbcType = extractJdbcType(tok.unquoted);
                Object val;
                if (looksUnsafePlaceholderExpr(path)) {
                    ctx.warnings.add("Unsafe/unsupported OGNL expression in '#{" + path + "}' declined and defaulted to NULL.");
                    val = null;
                } else {
                    val = SafeOgnlEvaluator.resolvePath(path, scope);
                    if (val == null && !SafeOgnlEvaluator.hasPath(path, scope)) {
                        ctx.warnings.add("Unbound parameter '#{" + path + "}' defaulted to NULL.");
                    }
                }
                String literal = formatJavaValueAsSql(val);
                int idx = ctx.boundParams.size() + 1;
                ctx.boundParams.add(new BoundParameter(idx, path, val, literal, jdbcType));
                out.prepared.append('?');
                out.rendered.append(literal);
                cursor = tok.end;
            } else if (tok.kind == SqlLexer.Kind.PLACEHOLDER_DOLLAR) {
                out.appendBoth(text.substring(cursor, tok.start));
                String path = tok.unquoted.trim();
                ctx.warnings.add("Raw interpolation '${" + path + "}' carries SQL injection risk if user-controlled.");
                String rawStr;
                if (looksUnsafePlaceholderExpr(path)) {
                    ctx.warnings.add("Unsafe/unsupported OGNL expression in '${" + path + "}' declined safely.");
                    rawStr = "";
                } else if (isComplexOgnlPlaceholder(path)) {
                    SafeOgnlEvaluator.EvalOutcome res = SafeOgnlEvaluator.evaluate(path, scope);
                    if (res.warning != null) {
                        ctx.warnings.add("'${" + path + "}': " + res.warning);
                        rawStr = "";
                    } else {
                        rawStr = res.value == null ? "" : String.valueOf(res.value);
                    }
                } else {
                    Object val = SafeOgnlEvaluator.resolvePath(path, scope);
                    if (val == null && !SafeOgnlEvaluator.hasPath(path, scope)) {
                        ctx.warnings.add("Unbound interpolation '${" + path + "}' rendered as empty string.");
                    }
                    rawStr = val == null ? "" : String.valueOf(val);
                }
                if (looksLikeSqlInjectionPayload(rawStr)) {
                    ctx.warnings.add("Value supplied for '${" + path + "}' contains SQL control characters (', ;, --, /*).");
                }
                out.appendBoth(rawStr);
                cursor = tok.end;
            }
        }
        out.appendBoth(text.substring(cursor));
    }

    private static boolean looksUnsafePlaceholderExpr(@NotNull String expr) {
        return SafeOgnlEvaluator.containsUnsafeMarkerOutsideStrings(expr)
                || SafeOgnlEvaluator.containsIdentifierOutsideStrings(expr, "new");
    }

    private static boolean isComplexOgnlPlaceholder(@NotNull String expr) {
        for (int i = 0; i < expr.length(); i++) {
            char c = expr.charAt(i);
            if (c == '(' || c == ')' || c == '[' || c == ']' || c == '+' || c == '-'
                    || c == '?' || c == ':' || c == '\'' || c == '"' || Character.isWhitespace(c)) {
                return true;
            }
        }
        return false;
    }

    private static boolean looksLikeSqlInjectionPayload(@NotNull String raw) {
        return raw.contains("'") || raw.contains(";") || raw.contains("--")
                || raw.contains("/*") || raw.contains("*/")
                || SQL_INJECTION_KEYWORD_PATTERN.matcher(raw).find();
    }

    @NotNull
    static String formatJavaValueAsSql(@Nullable Object value) {
        if (value == null) return "NULL";
        if (value instanceof Boolean) return ((Boolean) value) ? "TRUE" : "FALSE";
        if (value instanceof Number) return value.toString();
        return MyBatisLogConverter.quoteSqlString(String.valueOf(value));
    }

    @NotNull
    private static List<String> runOfflineSchemaCheck(@NotNull XmlTag statementTag,
                                                      @NotNull SqlAnalyzer.AnalysisResult analysis) {
        List<String> diags = new ArrayList<>();
        Project project = statementTag.getProject();
        XmlTag mapperRoot = statementTag.getParentTag();
        String namespace = mapperRoot != null ? mapperRoot.getAttributeValue("namespace") : null;
        DatabaseMetadataModel.CatalogResolution res = DataSourceRegistry.getInstance(project)
                .resolveForNamespace(namespace);
        if (res.ambiguous) {
            diags.add(res.ambiguityReason != null ? res.ambiguityReason : "Ambiguous offline data source.");
            return diags;
        }
        if (res.catalog == null || res.catalog.isEmpty()) {
            return diags;
        }
        for (SqlAnalyzer.TableRef tr : analysis.tableRefs) {
            if (tr.dynamicName || SqlAnalyzer.isSystemTable(tr.qualifiedOrSimpleName())
                    || analysis.cteNames.contains(org.mybatis.openhelper.sql.LocalSchemaModel.normalizeIdentifier(tr.tableName))) {
                continue;
            }
            DatabaseMetadataModel.TableMetadata tm = res.catalog.findTable(tr.qualifiedOrSimpleName());
            if (tm == null) {
                diags.add("Unknown table '" + tr.qualifiedOrSimpleName() + "' in offline schema '"
                        + res.catalog.descriptor.displayName + "'.");
            }
        }
        return diags;
    }

    private static List<Map.Entry<Object, Object>> toIterableEntries(@Nullable Object val) {
        List<Map.Entry<Object, Object>> out = new ArrayList<>();
        if (val == null) return out;
        if (val instanceof Map) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) val).entrySet()) {
                out.add(new AbstractMap.SimpleImmutableEntry<>(e.getKey(), e.getValue()));
            }
            return out;
        }
        if (val instanceof Iterable) {
            int i = 0;
            for (Object item : (Iterable<?>) val) {
                out.add(new AbstractMap.SimpleImmutableEntry<>(i++, item));
            }
            return out;
        }
        if (val.getClass().isArray()) {
            int len = java.lang.reflect.Array.getLength(val);
            for (int i = 0; i < len; i++) {
                out.add(new AbstractMap.SimpleImmutableEntry<>(i, java.lang.reflect.Array.get(val, i)));
            }
            return out;
        }
        return out;
    }

    private static String applyStringTrim(@NotNull String raw,
                                          @NotNull List<String> prefixOverrides,
                                          @NotNull List<String> suffixOverrides,
                                          boolean wordBoundary) {
        String s = raw.trim();
        if (s.isEmpty()) return s;
        if (!prefixOverrides.isEmpty()) {
            String up = s.toUpperCase(Locale.ROOT);
            for (String ov : prefixOverrides) {
                if (ov.isEmpty()) continue;
                boolean requiresTrailingWhitespace = Character.isWhitespace(ov.charAt(ov.length() - 1));
                String core = requiresTrailingWhitespace ? ov.stripTrailing() : ov;
                if (core.isEmpty()) continue;
                String coreUp = core.toUpperCase(Locale.ROOT);
                if (up.startsWith(coreUp)) {
                    int after = core.length();
                    if (requiresTrailingWhitespace) {
                        if (after >= s.length() || !Character.isWhitespace(s.charAt(after))) {
                            continue;
                        }
                    } else if (wordBoundary && Character.isLetterOrDigit(core.charAt(core.length() - 1))) {
                        if (after < s.length() && !Character.isWhitespace(s.charAt(after)) && s.charAt(after) != '(') {
                            continue;
                        }
                    }
                    s = s.substring(after).stripLeading();
                    break;
                }
            }
        }
        if (!suffixOverrides.isEmpty() && !s.isEmpty()) {
            String up = s.toUpperCase(Locale.ROOT);
            for (String ov : suffixOverrides) {
                String ovTrim = ov.trim();
                if (ovTrim.isEmpty()) continue;
                String ovUp = ovTrim.toUpperCase(Locale.ROOT);
                if (up.endsWith(ovUp)) {
                    int before = s.length() - ovTrim.length();
                    if (Character.isLetterOrDigit(ovTrim.charAt(0)) && before > 0
                            && !Character.isWhitespace(s.charAt(before - 1))) {
                        continue;
                    }
                    s = s.substring(0, before).stripTrailing();
                    break;
                }
            }
        }
        return s;
    }

    private static List<String> splitOverrides(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (String p : raw.split("\\|")) {
            String t = p.stripLeading();
            if (!t.isEmpty()) out.add(t);
        }
        return out;
    }

    private static String decodeXmlAndCdata(@NotNull String raw) {
        StringBuilder sb = new StringBuilder(raw.length());
        int n = raw.length();
        int i = 0;
        while (i < n) {
            if (raw.startsWith("<![CDATA[", i)) {
                int end = raw.indexOf("]]>", i + 9);
                if (end < 0) {
                    sb.append(raw, i + 9, n);
                    break;
                }
                sb.append(raw, i + 9, end);
                i = end + 3;
            } else {
                int next = raw.indexOf("<![CDATA[", i);
                int limit = next >= 0 ? next : n;
                String chunk = raw.substring(i, limit)
                        .replace("&lt;", "<")
                        .replace("&gt;", ">")
                        .replace("&amp;", "&")
                        .replace("&quot;", "\"")
                        .replace("&apos;", "'");
                sb.append(chunk);
                i = limit;
            }
        }
        return sb.toString();
    }

    private static String substituteProps(@NotNull String text, @NotNull Map<String, String> props) {
        if (props.isEmpty() || !text.contains("${")) return text;
        String res = text;
        for (Map.Entry<String, String> e : props.entrySet()) {
            res = res.replace("${" + e.getKey() + "}", e.getValue());
        }
        return res;
    }

    private static String extractPlaceholderPath(@NotNull String inner) {
        int comma = inner.indexOf(',');
        return (comma >= 0 ? inner.substring(0, comma) : inner).trim();
    }

    @Nullable
    private static String extractJdbcType(@NotNull String inner) {
        int comma = inner.indexOf(',');
        if (comma < 0) return null;
        String[] opts = inner.substring(comma + 1).split(",");
        for (String opt : opts) {
            int eq = opt.indexOf('=');
            if (eq > 0 && "jdbcType".equalsIgnoreCase(opt.substring(0, eq).trim())) {
                return opt.substring(eq + 1).trim();
            }
        }
        return null;
    }

    private static String rootSegment(@NotNull String path) {
        int dot = path.indexOf('.');
        int bracket = path.indexOf('[');
        int cut = -1;
        if (dot >= 0 && bracket >= 0) cut = Math.min(dot, bracket);
        else if (dot >= 0) cut = dot;
        else if (bracket >= 0) cut = bracket;
        return (cut >= 0 ? path.substring(0, cut) : path).trim();
    }

    private static String normalizeWhitespace(@NotNull String sql) {
        return sql.replaceAll("\\s+", " ").trim();
    }

    /**
     * Strictly safe, zero-reflection, zero-code-execution OGNL subset evaluator for MyBatis dynamic tags.
     * Supports boolean logic (short-circuiting), ternary {@code ? :}, comparisons, {@code in}/{@code not in}
     * with {@code {...}} / {@code [...]} list literals, null checks, arithmetic ({@code + - * / %}) and
     * string concatenation, dotted property lookup and bracket indexing ({@code list[0]}, {@code map['k']}),
     * intrinsic read-only properties ({@code .length}, {@code .size}, {@code .empty}), and a bounded
     * allowlist of pure read-only helper methods.
     * Rejects {@code new}, static {@code @Class@method}, {@code #context}, excessive nesting, and arbitrary calls.
     */
    static final class SafeOgnlEvaluator {
        private static final int MAX_EXPR_DEPTH = 32;

        static final class EvalOutcome {
            final @Nullable Object value;
            final @Nullable String warning;

            EvalOutcome(@Nullable Object value, @Nullable String warning) {
                this.value = value;
                this.warning = warning;
            }
        }

        enum TokKind {
            IDENT, NUMBER, STRING, OP, LPAREN, RPAREN, LBRACKET, RBRACKET, LBRACE, RBRACE,
            QUESTION, COLON, COMMA, DOT, EOF
        }

        static final class Tok {
            final TokKind kind;
            final String text;

            Tok(TokKind kind, String text) {
                this.kind = kind;
                this.text = text;
            }
        }

        private static final Set<String> ALLOWLISTED_METHODS = Set.of(
                "size", "length", "isempty", "isblank", "equals", "equalsignorecase",
                "contains", "containskey", "containsvalue", "startswith", "endswith",
                "trim", "touppercase", "tolowercase", "get", "indexof", "substring"
        );

        static boolean containsUnsafeMarkerOutsideStrings(@NotNull String s) {
            char quote = 0;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (quote != 0) {
                    if (c == '\\' && i + 1 < s.length()) {
                        i++;
                    } else if (c == quote) {
                        quote = 0;
                    }
                    continue;
                }
                if (c == '\'' || c == '"') {
                    quote = c;
                } else if (c == '@' || c == '#') {
                    return true;
                }
            }
            return false;
        }

        static boolean containsIdentifierOutsideStrings(@NotNull String s, @NotNull String ident) {
            char quote = 0;
            int n = s.length();
            for (int i = 0; i < n; i++) {
                char c = s.charAt(i);
                if (quote != 0) {
                    if (c == '\\' && i + 1 < n) {
                        i++;
                    } else if (c == quote) {
                        quote = 0;
                    }
                    continue;
                }
                if (c == '\'' || c == '"') {
                    quote = c;
                    continue;
                }
                if (Character.isLetter(c) || c == '_') {
                    int start = i;
                    while (i + 1 < n && (Character.isLetterOrDigit(s.charAt(i + 1)) || s.charAt(i + 1) == '_')) {
                        i++;
                    }
                    if (s.substring(start, i + 1).equals(ident)) return true;
                }
            }
            return false;
        }

        static EvalOutcome evaluate(@NotNull String expr, @NotNull Map<String, Object> scope) {
            String decoded = expr.replace("&amp;", "&").replace("&lt;", "<")
                    .replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").trim();
            if (decoded.isEmpty()) return new EvalOutcome(Boolean.FALSE, "Empty OGNL expression");
            if (containsUnsafeMarkerOutsideStrings(decoded)) {
                return new EvalOutcome(Boolean.FALSE,
                        "Unsupported/unsafe OGNL construct (@/#) declined and evaluated conservatively as false");
            }
            try {
                List<Tok> toks = tokenize(decoded);
                Parser p = new Parser(toks, scope);
                Object val = p.parseExpression();
                if (p.peek().kind != TokKind.EOF) {
                    return new EvalOutcome(Boolean.FALSE,
                            "Unparsed OGNL tail '" + p.peek().text + "' evaluated conservatively as false");
                }
                return new EvalOutcome(val, p.warning);
            } catch (IllegalArgumentException e) {
                return new EvalOutcome(Boolean.FALSE, e.getMessage());
            }
        }

        static boolean isTruthy(@Nullable Object v) {
            if (v == null) return false;
            if (v instanceof Boolean) return (Boolean) v;
            if (v instanceof Number) return ((Number) v).doubleValue() != 0.0;
            if (v instanceof String) return !((String) v).isEmpty();
            if (v instanceof Collection) return !((Collection<?>) v).isEmpty();
            if (v instanceof Map) return !((Map<?, ?>) v).isEmpty();
            if (v.getClass().isArray()) return java.lang.reflect.Array.getLength(v) > 0;
            return true;
        }

        @Nullable
        static Object resolvePath(@NotNull String path, @NotNull Map<String, Object> scope) {
            if (scope.containsKey(path)) return scope.get(path);
            if (path.indexOf('[') >= 0) {
                EvalOutcome out = evaluate(path, scope);
                return out.warning == null ? out.value : null;
            }
            String[] parts = path.split("\\.");
            Object curr = scope;
            for (String part : parts) {
                if (curr instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) curr;
                    if (!m.containsKey(part)) return null;
                    curr = m.get(part);
                } else {
                    return null;
                }
            }
            return curr;
        }

        static boolean hasPath(@NotNull String path, @NotNull Map<String, Object> scope) {
            if (scope.containsKey(path)) return true;
            if (path.indexOf('[') >= 0) {
                String root = rootSegment(path);
                if (!scope.containsKey(root)) return false;
                return resolvePath(path, scope) != null;
            }
            String[] parts = path.split("\\.");
            Object curr = scope;
            for (String part : parts) {
                if (curr instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) curr;
                    if (!m.containsKey(part)) return false;
                    curr = m.get(part);
                } else {
                    return false;
                }
            }
            return true;
        }

        static List<Tok> tokenize(String s) {
            List<Tok> out = new ArrayList<>();
            int n = s.length();
            int i = 0;
            while (i < n) {
                char c = s.charAt(i);
                if (Character.isWhitespace(c)) {
                    i++;
                    continue;
                }
                if (c == '(') { out.add(new Tok(TokKind.LPAREN, "(")); i++; continue; }
                if (c == ')') { out.add(new Tok(TokKind.RPAREN, ")")); i++; continue; }
                if (c == '[') { out.add(new Tok(TokKind.LBRACKET, "[")); i++; continue; }
                if (c == ']') { out.add(new Tok(TokKind.RBRACKET, "]")); i++; continue; }
                if (c == '{') { out.add(new Tok(TokKind.LBRACE, "{")); i++; continue; }
                if (c == '}') { out.add(new Tok(TokKind.RBRACE, "}")); i++; continue; }
                if (c == '?') { out.add(new Tok(TokKind.QUESTION, "?")); i++; continue; }
                if (c == ':') { out.add(new Tok(TokKind.COLON, ":")); i++; continue; }
                if (c == ',') { out.add(new Tok(TokKind.COMMA, ",")); i++; continue; }
                if (c == '.') { out.add(new Tok(TokKind.DOT, ".")); i++; continue; }
                if (c == '\'' || c == '"') {
                    char q = c;
                    StringBuilder sb = new StringBuilder();
                    i++;
                    boolean closed = false;
                    while (i < n) {
                        char ch = s.charAt(i++);
                        if (ch == '\\' && i < n) {
                            sb.append(s.charAt(i++));
                        } else if (ch == q) {
                            closed = true;
                            break;
                        } else {
                            sb.append(ch);
                        }
                    }
                    if (!closed) throw new IllegalArgumentException("Unclosed string literal in OGNL expression");
                    out.add(new Tok(TokKind.STRING, sb.toString()));
                    continue;
                }
                if (i + 1 < n) {
                    String two = s.substring(i, i + 2);
                    if (two.equals("==") || two.equals("!=") || two.equals("<=") || two.equals(">=")
                            || two.equals("&&") || two.equals("||")) {
                        out.add(new Tok(TokKind.OP, two));
                        i += 2;
                        continue;
                    }
                }
                if (c == '!' || c == '<' || c == '>' || c == '+' || c == '-'
                        || c == '*' || c == '/' || c == '%') {
                    out.add(new Tok(TokKind.OP, String.valueOf(c)));
                    i++;
                    continue;
                }
                if (Character.isDigit(c)) {
                    int start = i++;
                    boolean hasDot = false;
                    while (i < n && (Character.isDigit(s.charAt(i)) || s.charAt(i) == '.')) {
                        if (s.charAt(i) == '.') {
                            if (hasDot) {
                                throw new IllegalArgumentException("Malformed numeric literal in OGNL expression");
                            }
                            hasDot = true;
                        }
                        i++;
                    }
                    String numText = s.substring(start, i);
                    // Support Java/OGNL integer long suffix (e.g. 0L, 100l)
                    if (!hasDot && i < n && (s.charAt(i) == 'L' || s.charAt(i) == 'l')
                            && (i + 1 >= n || !Character.isLetterOrDigit(s.charAt(i + 1)))) {
                        i++;
                    }
                    out.add(new Tok(TokKind.NUMBER, numText));
                    continue;
                }
                if (Character.isLetter(c) || c == '_') {
                    int start = i++;
                    while (i < n && (Character.isLetterOrDigit(s.charAt(i)) || s.charAt(i) == '_')) i++;
                    out.add(new Tok(TokKind.IDENT, s.substring(start, i)));
                    continue;
                }
                throw new IllegalArgumentException("Unsupported OGNL character '" + c + "'");
            }
            out.add(new Tok(TokKind.EOF, ""));
            return out;
        }

        private static final class Parser {
            final List<Tok> toks;
            final Map<String, Object> scope;
            int pos = 0;
            int depth = 0;
            int unaryDepth = 0;
            boolean evaluating = true;
            @Nullable String warning;

            Parser(List<Tok> toks, Map<String, Object> scope) {
                this.toks = toks;
                this.scope = scope;
            }

            Tok peek() { return toks.get(pos); }
            Tok peekNext() { return pos + 1 < toks.size() ? toks.get(pos + 1) : toks.get(toks.size() - 1); }
            Tok next() { return toks.get(pos++); }

            private void enterDepth() {
                if (++depth > MAX_EXPR_DEPTH) {
                    throw new IllegalArgumentException("OGNL expression nesting depth exceeds safe limit (" + MAX_EXPR_DEPTH + ")");
                }
            }

            private void leaveDepth() {
                depth--;
            }

            Object parseExpression() {
                enterDepth();
                try {
                    return parseTernary();
                } finally {
                    leaveDepth();
                }
            }

            Object parseTernary() {
                Object cond = parseOr();
                if (peek().kind == TokKind.QUESTION) {
                    next();
                    boolean condTrue = evaluating && isTruthy(cond);
                    boolean prevEval = evaluating;
                    evaluating = prevEval && condTrue;
                    Object trueBranch = parseExpression();
                    if (peek().kind != TokKind.COLON) {
                        evaluating = prevEval;
                        throw new IllegalArgumentException("Missing ':' in ternary OGNL expression");
                    }
                    next();
                    evaluating = prevEval && !condTrue;
                    Object falseBranch = parseExpression();
                    evaluating = prevEval;
                    return prevEval ? (condTrue ? trueBranch : falseBranch) : null;
                }
                return cond;
            }

            Object parseOr() {
                Object left = parseAnd();
                while (isOp("||") || isWord("or")) {
                    next();
                    boolean prevEval = evaluating;
                    boolean leftTrue = prevEval && isTruthy(left);
                    evaluating = prevEval && !leftTrue;
                    Object right = parseAnd();
                    evaluating = prevEval;
                    left = prevEval && (leftTrue || isTruthy(right));
                }
                return left;
            }

            Object parseAnd() {
                Object left = parseEquality();
                while (isOp("&&") || isWord("and")) {
                    next();
                    boolean prevEval = evaluating;
                    boolean leftTrue = prevEval && isTruthy(left);
                    evaluating = prevEval && leftTrue;
                    Object right = parseEquality();
                    evaluating = prevEval;
                    left = prevEval && (leftTrue && isTruthy(right));
                }
                return left;
            }

            Object parseEquality() {
                Object left = parseRelational();
                while (isOp("==") || isOp("!=") || isWord("eq") || isWord("neq")) {
                    String op = next().text.toLowerCase(Locale.ROOT);
                    Object right = parseRelational();
                    if (evaluating) {
                        boolean eq = valuesEqual(left, right);
                        left = (op.equals("==") || op.equals("eq")) ? eq : !eq;
                    } else {
                        left = null;
                    }
                }
                return left;
            }

            Object parseRelational() {
                Object left = parseAdditive();
                while (true) {
                    if (isOp("<") || isOp("<=") || isOp(">") || isOp(">=")
                            || isWord("lt") || isWord("lte") || isWord("gt") || isWord("gte")) {
                        String op = next().text.toLowerCase(Locale.ROOT);
                        Object right = parseAdditive();
                        left = evaluating ? compareValues(left, right, op) : null;
                    } else if (isWord("in")) {
                        next();
                        Object right = parseAdditive();
                        left = evaluating ? evaluateIn(left, right) : null;
                    } else if (isWord("not") && peekNext().kind == TokKind.IDENT
                            && "in".equalsIgnoreCase(peekNext().text)) {
                        next(); // consume 'not'
                        next(); // consume 'in'
                        Object right = parseAdditive();
                        left = evaluating ? !evaluateIn(left, right) : null;
                    } else {
                        break;
                    }
                }
                return left;
            }

            Object parseAdditive() {
                Object left = parseMultiplicative();
                while (isOp("+") || isOp("-")) {
                    String op = next().text;
                    Object right = parseMultiplicative();
                    if (!evaluating) {
                        left = null;
                        continue;
                    }
                    if ("+".equals(op)) {
                        if (left instanceof String || right instanceof String) {
                            left = (left == null ? "" : left.toString()) + (right == null ? "" : right.toString());
                        } else if (left instanceof Number && right instanceof Number) {
                            left = addNumbers((Number) left, (Number) right);
                        } else {
                            left = null;
                        }
                    } else {
                        if (left instanceof Number && right instanceof Number) {
                            left = subtractNumbers((Number) left, (Number) right);
                        } else {
                            left = null;
                        }
                    }
                }
                return left;
            }

            Object parseMultiplicative() {
                Object left = parseUnary();
                while (isOp("*") || isOp("/") || isOp("%")) {
                    String op = next().text;
                    Object right = parseUnary();
                    if (!evaluating) {
                        left = null;
                        continue;
                    }
                    if (!(left instanceof Number) || !(right instanceof Number)) {
                        left = null;
                        continue;
                    }
                    if ("*".equals(op)) {
                        left = multiplyNumbers((Number) left, (Number) right);
                    } else {
                        BigDecimal bdRight = toBigDecimal((Number) right);
                        if (bdRight.compareTo(BigDecimal.ZERO) == 0) {
                            if (warning == null) {
                                warning = "Division/modulo by zero in OGNL expression evaluated conservatively as null";
                            }
                            left = null;
                        } else if ("/".equals(op)) {
                            left = divideNumbers((Number) left, (Number) right);
                        } else {
                            left = moduloNumbers((Number) left, (Number) right);
                        }
                    }
                }
                return left;
            }

            Object parseUnary() {
                if (++unaryDepth > MAX_EXPR_DEPTH) {
                    unaryDepth--;
                    throw new IllegalArgumentException("OGNL unary operator nesting depth exceeds safe limit (" + MAX_EXPR_DEPTH + ")");
                }
                try {
                    if (isOp("!") || isWord("not")) {
                        next();
                        Object v = parseUnary();
                        return evaluating ? !isTruthy(v) : null;
                    }
                    if (isOp("-")) {
                        next();
                        Object v = parseUnary();
                        if (!evaluating) return null;
                        if (v instanceof Number) return negateNumber((Number) v);
                        return null;
                    }
                    if (isOp("+")) {
                        next();
                        Object v = parseUnary();
                        return evaluating && v instanceof Number ? v : null;
                    }
                    return parsePostfix(parsePrimary());
                } finally {
                    unaryDepth--;
                }
            }

            Object parsePrimary() {
                Tok t = peek();
                if (t.kind == TokKind.LPAREN) {
                    next();
                    Object v = parseExpression();
                    if (peek().kind != TokKind.RPAREN) {
                        throw new IllegalArgumentException("Missing ')' in OGNL expression");
                    }
                    next();
                    return v;
                }
                if (t.kind == TokKind.LBRACE || t.kind == TokKind.LBRACKET) {
                    TokKind closeKind = t.kind == TokKind.LBRACE ? TokKind.RBRACE : TokKind.RBRACKET;
                    String closeText = t.kind == TokKind.LBRACE ? "}" : "]";
                    next();
                    List<Object> items = new ArrayList<>();
                    if (peek().kind != closeKind) {
                        items.add(parseExpression());
                        while (peek().kind == TokKind.COMMA) {
                            next();
                            if (items.size() >= MAX_FOREACH_ITEMS) {
                                throw new IllegalArgumentException("OGNL list literal exceeds safe item limit");
                            }
                            items.add(parseExpression());
                        }
                    }
                    if (peek().kind != closeKind) {
                        throw new IllegalArgumentException("Missing '" + closeText + "' in OGNL list literal");
                    }
                    next();
                    return evaluating ? items : null;
                }
                if (t.kind == TokKind.STRING) {
                    next();
                    return t.text;
                }
                if (t.kind == TokKind.NUMBER) {
                    next();
                    return t.text.contains(".") ? new BigDecimal(t.text) : Long.parseLong(t.text);
                }
                if (t.kind == TokKind.IDENT) {
                    String w = next().text;
                    if ("null".equals(w)) return null;
                    if ("true".equals(w)) return Boolean.TRUE;
                    if ("false".equals(w)) return Boolean.FALSE;
                    if ("new".equals(w)) {
                        throw new IllegalArgumentException("Object instantiation ('new') is forbidden in offline OGNL evaluation");
                    }
                    return evaluating ? scope.get(w) : null;
                }
                throw new IllegalArgumentException("Unexpected OGNL token '" + t.text + "'");
            }

            Object parsePostfix(@Nullable Object base) {
                Object curr = base;
                while (true) {
                    if (peek().kind == TokKind.DOT) {
                        next();
                        Tok member = next();
                        if (member.kind != TokKind.IDENT) {
                            throw new IllegalArgumentException("Expected identifier after '.' in OGNL expression");
                        }
                        if (peek().kind == TokKind.LPAREN) {
                            next(); // consume '('
                            List<Object> args = new ArrayList<>();
                            if (peek().kind != TokKind.RPAREN) {
                                args.add(parseExpression());
                                while (peek().kind == TokKind.COMMA) {
                                    next();
                                    args.add(parseExpression());
                                }
                            }
                            if (peek().kind != TokKind.RPAREN) {
                                throw new IllegalArgumentException("Missing ')' in OGNL method call");
                            }
                            next();
                            curr = invokeSafeMethod(curr, member.text, args);
                        } else if (evaluating) {
                            curr = resolveProperty(curr, member.text);
                        }
                    } else if (peek().kind == TokKind.LBRACKET) {
                        next();
                        Object idx = parseExpression();
                        if (peek().kind != TokKind.RBRACKET) {
                            throw new IllegalArgumentException("Missing ']' in OGNL index expression");
                        }
                        next();
                        if (evaluating) {
                            curr = resolveIndex(curr, idx);
                        }
                    } else {
                        break;
                    }
                }
                return curr;
            }

            @Nullable
            private Object resolveProperty(@Nullable Object receiver, @NotNull String prop) {
                if (receiver == null) return null;
                if (receiver instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) receiver;
                    if (m.containsKey(prop)) {
                        return m.get(prop);
                    }
                }
                String lower = prop.toLowerCase(Locale.ROOT);
                switch (lower) {
                    case "length":
                        if (receiver instanceof String) return ((String) receiver).length();
                        if (receiver instanceof Collection) return ((Collection<?>) receiver).size();
                        if (receiver.getClass().isArray()) return java.lang.reflect.Array.getLength(receiver);
                        return null;
                    case "size":
                        if (receiver instanceof Collection) return ((Collection<?>) receiver).size();
                        if (receiver instanceof Map) return ((Map<?, ?>) receiver).size();
                        if (receiver instanceof String) return ((String) receiver).length();
                        if (receiver.getClass().isArray()) return java.lang.reflect.Array.getLength(receiver);
                        return null;
                    case "empty":
                    case "isempty":
                        if (receiver instanceof String) return ((String) receiver).isEmpty();
                        if (receiver instanceof Collection) return ((Collection<?>) receiver).isEmpty();
                        if (receiver instanceof Map) return ((Map<?, ?>) receiver).isEmpty();
                        if (receiver.getClass().isArray()) return java.lang.reflect.Array.getLength(receiver) == 0;
                        return Boolean.FALSE;
                    default:
                        return null;
                }
            }

            @Nullable
            private Object resolveIndex(@Nullable Object receiver, @Nullable Object index) {
                if (receiver == null || index == null) return null;
                if (receiver instanceof Map) {
                    Map<?, ?> m = (Map<?, ?>) receiver;
                    if (m.containsKey(index)) return m.get(index);
                    return m.get(String.valueOf(index));
                }
                if (index instanceof Number) {
                    int i = ((Number) index).intValue();
                    if (i < 0) return null;
                    if (receiver instanceof List) {
                        List<?> list = (List<?>) receiver;
                        return i < list.size() ? list.get(i) : null;
                    }
                    if (receiver.getClass().isArray()) {
                        int len = java.lang.reflect.Array.getLength(receiver);
                        return i < len ? java.lang.reflect.Array.get(receiver, i) : null;
                    }
                    if (receiver instanceof String) {
                        String str = (String) receiver;
                        return i < str.length() ? String.valueOf(str.charAt(i)) : null;
                    }
                }
                return null;
            }

            @Nullable
            private Object invokeSafeMethod(@Nullable Object receiver, @NotNull String methodName,
                                            @NotNull List<Object> args) {
                String lower = methodName.toLowerCase(Locale.ROOT);
                if (!ALLOWLISTED_METHODS.contains(lower)) {
                    throw new IllegalArgumentException(
                            "Method call '." + methodName + "(...)' is not in the safe offline OGNL allowlist");
                }
                if (!evaluating || receiver == null) return null;
                switch (lower) {
                    case "size":
                        if (receiver instanceof Collection) return ((Collection<?>) receiver).size();
                        if (receiver instanceof Map) return ((Map<?, ?>) receiver).size();
                        if (receiver instanceof String) return ((String) receiver).length();
                        if (receiver.getClass().isArray()) return java.lang.reflect.Array.getLength(receiver);
                        return 0;
                    case "length":
                        if (receiver instanceof String) return ((String) receiver).length();
                        if (receiver instanceof Collection) return ((Collection<?>) receiver).size();
                        if (receiver.getClass().isArray()) return java.lang.reflect.Array.getLength(receiver);
                        return 0;
                    case "isempty":
                        if (receiver instanceof String) return ((String) receiver).isEmpty();
                        if (receiver instanceof Collection) return ((Collection<?>) receiver).isEmpty();
                        if (receiver instanceof Map) return ((Map<?, ?>) receiver).isEmpty();
                        if (receiver.getClass().isArray()) return java.lang.reflect.Array.getLength(receiver) == 0;
                        return Boolean.FALSE;
                    case "isblank":
                        return receiver instanceof String && ((String) receiver).isBlank();
                    case "equals":
                        return args.size() == 1 && valuesEqual(receiver, args.get(0));
                    case "equalsignorecase":
                        return args.size() == 1 && receiver instanceof String && args.get(0) != null
                                && ((String) receiver).equalsIgnoreCase(String.valueOf(args.get(0)));
                    case "contains":
                        if (args.size() != 1) return Boolean.FALSE;
                        if (receiver instanceof String && args.get(0) != null) {
                            return ((String) receiver).contains(String.valueOf(args.get(0)));
                        }
                        if (receiver instanceof Collection) {
                            for (Object elem : (Collection<?>) receiver) {
                                if (valuesEqual(elem, args.get(0))) return Boolean.TRUE;
                            }
                            return Boolean.FALSE;
                        }
                        if (receiver instanceof Map) {
                            return ((Map<?, ?>) receiver).containsKey(args.get(0));
                        }
                        return Boolean.FALSE;
                    case "containskey":
                        return args.size() == 1 && receiver instanceof Map
                                && ((Map<?, ?>) receiver).containsKey(args.get(0));
                    case "containsvalue":
                        if (args.size() != 1 || !(receiver instanceof Map)) return Boolean.FALSE;
                        for (Object val : ((Map<?, ?>) receiver).values()) {
                            if (valuesEqual(val, args.get(0))) return Boolean.TRUE;
                        }
                        return Boolean.FALSE;
                    case "startswith":
                        return args.size() == 1 && receiver instanceof String && args.get(0) != null
                                && ((String) receiver).startsWith(String.valueOf(args.get(0)));
                    case "endswith":
                        return args.size() == 1 && receiver instanceof String && args.get(0) != null
                                && ((String) receiver).endsWith(String.valueOf(args.get(0)));
                    case "trim":
                        return receiver instanceof String ? ((String) receiver).trim() : null;
                    case "touppercase":
                        return receiver instanceof String ? ((String) receiver).toUpperCase(Locale.ROOT) : null;
                    case "tolowercase":
                        return receiver instanceof String ? ((String) receiver).toLowerCase(Locale.ROOT) : null;
                    case "get":
                        return args.size() == 1 ? resolveIndex(receiver, args.get(0)) : null;
                    case "indexof":
                        if (args.size() != 1) return -1;
                        if (receiver instanceof String && args.get(0) != null) {
                            return ((String) receiver).indexOf(String.valueOf(args.get(0)));
                        }
                        if (receiver instanceof List) {
                            List<?> list = (List<?>) receiver;
                            for (int i = 0; i < list.size(); i++) {
                                if (valuesEqual(list.get(i), args.get(0))) return i;
                            }
                        }
                        return -1;
                    case "substring":
                        if (!(receiver instanceof String) || args.isEmpty() || args.size() > 2) return null;
                        if (!(args.get(0) instanceof Number)) return null;
                        String s = (String) receiver;
                        int begin = Math.max(0, Math.min(s.length(), ((Number) args.get(0)).intValue()));
                        if (args.size() == 1) return s.substring(begin);
                        if (!(args.get(1) instanceof Number)) return null;
                        int end = Math.max(begin, Math.min(s.length(), ((Number) args.get(1)).intValue()));
                        return s.substring(begin, end);
                    default:
                        return null;
                }
            }

            private boolean evaluateIn(@Nullable Object left, @Nullable Object right) {
                if (right == null) return false;
                if (right instanceof Collection) {
                    for (Object elem : (Collection<?>) right) {
                        if (valuesEqual(left, elem)) return true;
                    }
                    return false;
                }
                if (right instanceof Map) {
                    return ((Map<?, ?>) right).containsKey(left);
                }
                if (right.getClass().isArray()) {
                    int len = java.lang.reflect.Array.getLength(right);
                    for (int i = 0; i < len; i++) {
                        if (valuesEqual(left, java.lang.reflect.Array.get(right, i))) return true;
                    }
                    return false;
                }
                if (right instanceof String && left != null) {
                    return ((String) right).contains(String.valueOf(left));
                }
                return false;
            }

            private boolean isOp(String op) {
                return peek().kind == TokKind.OP && op.equals(peek().text);
            }

            private boolean isWord(String w) {
                return peek().kind == TokKind.IDENT && w.equalsIgnoreCase(peek().text);
            }
        }

        private static boolean isIntegral(@NotNull Number n) {
            return n instanceof Long || n instanceof Integer || n instanceof Short || n instanceof Byte;
        }

        private static Number addNumbers(@NotNull Number a, @NotNull Number b) {
            if (isIntegral(a) && isIntegral(b)) {
                try {
                    return Math.addExact(a.longValue(), b.longValue());
                } catch (ArithmeticException ignored) {}
            }
            return toBigDecimal(a).add(toBigDecimal(b));
        }

        private static Number subtractNumbers(@NotNull Number a, @NotNull Number b) {
            if (isIntegral(a) && isIntegral(b)) {
                try {
                    return Math.subtractExact(a.longValue(), b.longValue());
                } catch (ArithmeticException ignored) {}
            }
            return toBigDecimal(a).subtract(toBigDecimal(b));
        }

        private static Number multiplyNumbers(@NotNull Number a, @NotNull Number b) {
            if (isIntegral(a) && isIntegral(b)) {
                try {
                    return Math.multiplyExact(a.longValue(), b.longValue());
                } catch (ArithmeticException ignored) {}
            }
            return toBigDecimal(a).multiply(toBigDecimal(b));
        }

        private static Number divideNumbers(@NotNull Number a, @NotNull Number b) {
            if (isIntegral(a) && isIntegral(b)) {
                return a.longValue() / b.longValue();
            }
            return toBigDecimal(a).divide(toBigDecimal(b), 6, RoundingMode.HALF_UP).stripTrailingZeros();
        }

        private static Number moduloNumbers(@NotNull Number a, @NotNull Number b) {
            if (isIntegral(a) && isIntegral(b)) {
                return a.longValue() % b.longValue();
            }
            return toBigDecimal(a).remainder(toBigDecimal(b));
        }

        private static Number negateNumber(@NotNull Number n) {
            if (isIntegral(n)) {
                try {
                    return Math.negateExact(n.longValue());
                } catch (ArithmeticException ignored) {}
            }
            return toBigDecimal(n).negate();
        }

        private static boolean valuesEqual(@Nullable Object a, @Nullable Object b) {
            if (a == b) return true;
            if (a == null || b == null) return false;
            if (a instanceof Number && b instanceof Number) {
                return toBigDecimal((Number) a).compareTo(toBigDecimal((Number) b)) == 0;
            }
            return Objects.equals(a.toString(), b.toString()) && a.getClass().equals(b.getClass());
        }

        private static boolean compareValues(@Nullable Object a, @Nullable Object b, @NotNull String op) {
            if (a == null || b == null) return false;
            int cmp;
            if (a instanceof Number && b instanceof Number) {
                cmp = toBigDecimal((Number) a).compareTo(toBigDecimal((Number) b));
            } else {
                cmp = a.toString().compareTo(b.toString());
            }
            switch (op) {
                case "<": case "lt": return cmp < 0;
                case "<=": case "lte": return cmp <= 0;
                case ">": case "gt": return cmp > 0;
                case ">=": case "gte": return cmp >= 0;
                default: return false;
            }
        }

        private static BigDecimal toBigDecimal(Number n) {
            if (n instanceof BigDecimal) return (BigDecimal) n;
            return new BigDecimal(n.toString());
        }
    }
}
