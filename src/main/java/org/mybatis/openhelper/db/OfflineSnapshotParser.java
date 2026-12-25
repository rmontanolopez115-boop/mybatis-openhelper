package org.mybatis.openhelper.db;

import com.intellij.openapi.vfs.VirtualFile;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.settings.MyBatisSettingsState;

import java.util.*;

/**
 * Pure JDK 11 parser and serializer for offline database metadata snapshot JSON files.
 * Strictly refuses any snapshot containing credential or live connection keys.
 */
public final class OfflineSnapshotParser {
    private static final Set<String> FORBIDDEN_KEYS = Set.of(
            "password", "passwd", "pwd", "secret", "token", "credential", "credentials",
            "jdbcurl", "jdbc_url", "connectionstring", "connection_string", "username", "apikey", "api_key"
    );

    public static final class ParseResult {
        public final @Nullable DatabaseMetadataModel.SchemaCatalog catalog;
        public final List<String> errors;

        private ParseResult(@Nullable DatabaseMetadataModel.SchemaCatalog catalog, @NotNull List<String> errors) {
            this.catalog = catalog;
            this.errors = Collections.unmodifiableList(new ArrayList<>(errors));
        }

        public boolean isOk() {
            return catalog != null && errors.isEmpty();
        }
    }

    private OfflineSnapshotParser() {}

    @NotNull
    public static ParseResult parse(@NotNull DatabaseMetadataModel.DataSourceDescriptor descriptor,
                                    @NotNull String jsonText,
                                    @Nullable VirtualFile sourceFile) {
        List<String> errors = new ArrayList<>();
        Object parsed;
        try {
            JsonParser parser = new JsonParser(jsonText);
            parsed = parser.parseValue();
            parser.expectEnd();
        } catch (IllegalArgumentException e) {
            return new ParseResult(null, Collections.singletonList("Invalid metadata snapshot JSON: " + e.getMessage()));
        }

        if (!(parsed instanceof Map)) {
            return new ParseResult(null, Collections.singletonList("Metadata snapshot root must be a JSON object"));
        }

        @SuppressWarnings("unchecked")
        Map<String, Object> root = (Map<String, Object>) parsed;
        checkForbiddenKeys(root, errors);
        if (!errors.isEmpty()) {
            return new ParseResult(null, errors);
        }

        String defaultSchema = stringOrNull(root.get("schema"));
        if (defaultSchema == null) defaultSchema = descriptor.schemaName;

        MyBatisSettingsState.PaginationDialect dialect = parseDialect(stringOrNull(root.get("dialect")), descriptor.dialect);
        DatabaseMetadataModel.DataSourceDescriptor effectiveDesc = dialect == descriptor.dialect
                ? descriptor
                : new DatabaseMetadataModel.DataSourceDescriptor(
                        descriptor.id, descriptor.displayName, descriptor.kind, dialect,
                        defaultSchema, descriptor.pathPatterns, descriptor.namespacePrefixes, descriptor.enabled);

        Object tablesObj = root.get("tables");
        if (!(tablesObj instanceof List)) {
            return new ParseResult(null, Collections.singletonList("Metadata snapshot must contain a 'tables' array"));
        }

        List<DatabaseMetadataModel.TableMetadata> tables = new ArrayList<>();
        @SuppressWarnings("unchecked")
        List<Object> tableItems = (List<Object>) tablesObj;
        for (Object item : tableItems) {
            if (!(item instanceof Map)) {
                errors.add("Each entry in 'tables' must be a JSON object");
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> tMap = (Map<String, Object>) item;
            String tableName = stringOrNull(tMap.get("name"));
            if (tableName == null || tableName.isBlank()) {
                errors.add("Table entry is missing 'name'");
                continue;
            }
            String tableSchema = stringOrNull(tMap.get("schema"));
            if (tableSchema == null) tableSchema = defaultSchema;
            String tableComment = stringOrNull(tMap.get("comment"));

            List<DatabaseMetadataModel.ColumnMetadata> columns = new ArrayList<>();
            Object colsObj = tMap.get("columns");
            if (colsObj instanceof List) {
                @SuppressWarnings("unchecked")
                List<Object> colList = (List<Object>) colsObj;
                for (Object co : colList) {
                    if (!(co instanceof Map)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> cMap = (Map<String, Object>) co;
                    String colName = stringOrNull(cMap.get("name"));
                    String colType = stringOrNull(cMap.get("type"));
                    if (colName == null || colName.isBlank()) continue;
                    if (colType == null) colType = "";
                    boolean pk = boolVal(cMap.get("primaryKey"));
                    boolean notNull = boolVal(cMap.get("notNull")) || pk;
                    String defVal = stringOrNull(cMap.get("defaultValue"));
                    boolean hasDef = boolVal(cMap.get("hasDefault")) || defVal != null;
                    boolean autoGen = boolVal(cMap.get("autoGenerated"));
                    String colComment = stringOrNull(cMap.get("comment"));
                    columns.add(new DatabaseMetadataModel.ColumnMetadata(
                            colName, colType, pk, notNull, hasDef, defVal, autoGen, colComment, null));
                }
            }

            List<DatabaseMetadataModel.ForeignKeyMetadata> fks = new ArrayList<>();
            Object fksObj = tMap.get("foreignKeys");
            if (fksObj instanceof List) {
                @SuppressWarnings("unchecked")
                List<Object> fkList = (List<Object>) fksObj;
                for (Object fo : fkList) {
                    if (!(fo instanceof Map)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> fMap = (Map<String, Object>) fo;
                    String col = stringOrNull(fMap.get("column"));
                    String refTable = stringOrNull(fMap.get("referencedTable"));
                    String refCol = stringOrNull(fMap.get("referencedColumn"));
                    if (col != null && refTable != null && refCol != null) {
                        fks.add(new DatabaseMetadataModel.ForeignKeyMetadata(col, refTable, refCol));
                    }
                }
            }

            List<DatabaseMetadataModel.IndexMetadata> indexes = new ArrayList<>();
            Object idxObj = tMap.get("indexes");
            if (idxObj instanceof List) {
                @SuppressWarnings("unchecked")
                List<Object> idxList = (List<Object>) idxObj;
                for (Object io : idxList) {
                    if (!(io instanceof Map)) continue;
                    @SuppressWarnings("unchecked")
                    Map<String, Object> iMap = (Map<String, Object>) io;
                    String idxName = stringOrNull(iMap.get("name"));
                    boolean unique = boolVal(iMap.get("unique"));
                    List<String> idxCols = new ArrayList<>();
                    Object ic = iMap.get("columns");
                    if (ic instanceof List) {
                        for (Object colName : (List<?>) ic) {
                            if (colName instanceof String && !((String) colName).isBlank()) {
                                idxCols.add((String) colName);
                            }
                        }
                    }
                    if (idxName != null && !idxCols.isEmpty()) {
                        indexes.add(new DatabaseMetadataModel.IndexMetadata(idxName, idxCols, unique));
                    }
                }
            }

            tables.add(new DatabaseMetadataModel.TableMetadata(
                    effectiveDesc.id, tableSchema, tableName, tableComment,
                    columns, fks, indexes, false, null));
        }

        List<VirtualFile> files = sourceFile != null ? Collections.singletonList(sourceFile) : Collections.emptyList();
        return new ParseResult(new DatabaseMetadataModel.SchemaCatalog(effectiveDesc, tables, files, errors), errors);
    }

    @NotNull
    public static String toJson(@NotNull DatabaseMetadataModel.SchemaCatalog catalog) {
        StringBuilder sb = new StringBuilder();
        sb.append("{\n");
        sb.append("  \"dialect\": \"").append(escapeJson(catalog.descriptor.dialect.name())).append("\",\n");
        if (catalog.descriptor.schemaName != null) {
            sb.append("  \"schema\": \"").append(escapeJson(catalog.descriptor.schemaName)).append("\",\n");
        }
        sb.append("  \"tables\": [\n");
        List<DatabaseMetadataModel.TableMetadata> tables = new ArrayList<>(catalog.allTables());
        for (int ti = 0; ti < tables.size(); ti++) {
            DatabaseMetadataModel.TableMetadata t = tables.get(ti);
            sb.append("    {\n");
            sb.append("      \"name\": \"").append(escapeJson(t.tableName)).append("\",\n");
            if (t.schemaName != null) {
                sb.append("      \"schema\": \"").append(escapeJson(t.schemaName)).append("\",\n");
            }
            if (t.comment != null) {
                sb.append("      \"comment\": \"").append(escapeJson(t.comment)).append("\",\n");
            }
            sb.append("      \"columns\": [\n");
            List<DatabaseMetadataModel.ColumnMetadata> cols = new ArrayList<>(t.allColumns());
            for (int ci = 0; ci < cols.size(); ci++) {
                DatabaseMetadataModel.ColumnMetadata c = cols.get(ci);
                sb.append("        { \"name\": \"").append(escapeJson(c.name))
                        .append("\", \"type\": \"").append(escapeJson(c.sqlType))
                        .append("\", \"primaryKey\": ").append(c.primaryKey)
                        .append(", \"notNull\": ").append(c.notNull)
                        .append(", \"hasDefault\": ").append(c.hasDefault)
                        .append(", \"autoGenerated\": ").append(c.autoGenerated);
                if (c.defaultValue != null) {
                    sb.append(", \"defaultValue\": \"").append(escapeJson(c.defaultValue)).append("\"");
                }
                if (c.comment != null) {
                    sb.append(", \"comment\": \"").append(escapeJson(c.comment)).append("\"");
                }
                sb.append(" }").append(ci + 1 < cols.size() ? ",\n" : "\n");
            }
            sb.append("      ]");
            if (!t.foreignKeys.isEmpty()) {
                sb.append(",\n      \"foreignKeys\": [\n");
                for (int fi = 0; fi < t.foreignKeys.size(); fi++) {
                    DatabaseMetadataModel.ForeignKeyMetadata fk = t.foreignKeys.get(fi);
                    sb.append("        { \"column\": \"").append(escapeJson(fk.columnName))
                            .append("\", \"referencedTable\": \"").append(escapeJson(fk.referencedTable))
                            .append("\", \"referencedColumn\": \"").append(escapeJson(fk.referencedColumn))
                            .append("\" }").append(fi + 1 < t.foreignKeys.size() ? ",\n" : "\n");
                }
                sb.append("      ]");
            }
            if (!t.indexes.isEmpty()) {
                sb.append(",\n      \"indexes\": [\n");
                for (int ii = 0; ii < t.indexes.size(); ii++) {
                    DatabaseMetadataModel.IndexMetadata idx = t.indexes.get(ii);
                    sb.append("        { \"name\": \"").append(escapeJson(idx.name))
                            .append("\", \"unique\": ").append(idx.unique)
                            .append(", \"columns\": [");
                    for (int k = 0; k < idx.columns.size(); k++) {
                        if (k > 0) sb.append(", ");
                        sb.append("\"").append(escapeJson(idx.columns.get(k))).append("\"");
                    }
                    sb.append("] }").append(ii + 1 < t.indexes.size() ? ",\n" : "\n");
                }
                sb.append("      ]");
            }
            sb.append("\n    }").append(ti + 1 < tables.size() ? ",\n" : "\n");
        }
        sb.append("  ]\n");
        sb.append("}\n");
        return sb.toString();
    }

    private static void checkForbiddenKeys(Object node, List<String> errors) {
        if (node instanceof Map) {
            for (Map.Entry<?, ?> entry : ((Map<?, ?>) node).entrySet()) {
                String key = String.valueOf(entry.getKey()).toLowerCase(Locale.ROOT);
                if (FORBIDDEN_KEYS.contains(key)) {
                    errors.add("Refusing offline metadata snapshot containing forbidden credential/connection key: '"
                            + entry.getKey() + "'");
                }
                checkForbiddenKeys(entry.getValue(), errors);
            }
        } else if (node instanceof List) {
            for (Object child : (List<?>) node) {
                checkForbiddenKeys(child, errors);
            }
        }
    }

    @Nullable
    private static String stringOrNull(@Nullable Object o) {
        return o instanceof String ? (String) o : null;
    }

    private static boolean boolVal(@Nullable Object o) {
        return o instanceof Boolean && (Boolean) o;
    }

    private static MyBatisSettingsState.PaginationDialect parseDialect(
            @Nullable String raw, @NotNull MyBatisSettingsState.PaginationDialect fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return MyBatisSettingsState.PaginationDialect.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return fallback;
        }
    }

    private static String escapeJson(@NotNull String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': sb.append("\\\""); break;
                case '\\': sb.append("\\\\"); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default: sb.append(c); break;
            }
        }
        return sb.toString();
    }

    /**
     * Minimal RFC 8259 recursive-descent JSON parser using pure JDK 11 APIs.
     */
    private static final class JsonParser {
        private final String input;
        private int pos;

        JsonParser(@NotNull String input) {
            this.input = input;
        }

        Object parseValue() {
            skipWs();
            if (pos >= input.length()) {
                throw new IllegalArgumentException("Unexpected end of JSON");
            }
            char c = input.charAt(pos);
            switch (c) {
                case '{': return parseObject();
                case '[': return parseArray();
                case '"': return parseString();
                case 't': return parseLiteral("true", Boolean.TRUE);
                case 'f': return parseLiteral("false", Boolean.FALSE);
                case 'n': return parseLiteral("null", null);
                default:
                    if (c == '-' || Character.isDigit(c)) return parseNumber();
                    throw new IllegalArgumentException("Unexpected character '" + c + "' at offset " + pos);
            }
        }

        void expectEnd() {
            skipWs();
            if (pos != input.length()) {
                throw new IllegalArgumentException("Trailing content at offset " + pos);
            }
        }

        private Map<String, Object> parseObject() {
            pos++; // '{'
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (pos < input.length() && input.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (true) {
                skipWs();
                if (pos >= input.length() || input.charAt(pos) != '"') {
                    throw new IllegalArgumentException("Expected string key at offset " + pos);
                }
                String key = parseString();
                skipWs();
                if (pos >= input.length() || input.charAt(pos) != ':') {
                    throw new IllegalArgumentException("Expected ':' after key at offset " + pos);
                }
                pos++;
                Object val = parseValue();
                map.put(key, val);
                skipWs();
                if (pos < input.length() && input.charAt(pos) == ',') {
                    pos++;
                } else if (pos < input.length() && input.charAt(pos) == '}') {
                    pos++;
                    return map;
                } else {
                    throw new IllegalArgumentException("Expected ',' or '}' at offset " + pos);
                }
            }
        }

        private List<Object> parseArray() {
            pos++; // '['
            List<Object> list = new ArrayList<>();
            skipWs();
            if (pos < input.length() && input.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (true) {
                list.add(parseValue());
                skipWs();
                if (pos < input.length() && input.charAt(pos) == ',') {
                    pos++;
                } else if (pos < input.length() && input.charAt(pos) == ']') {
                    pos++;
                    return list;
                } else {
                    throw new IllegalArgumentException("Expected ',' or ']' at offset " + pos);
                }
            }
        }

        private String parseString() {
            pos++; // '"'
            StringBuilder sb = new StringBuilder();
            while (pos < input.length()) {
                char c = input.charAt(pos++);
                if (c == '"') return sb.toString();
                if (c == '\\') {
                    if (pos >= input.length()) throw new IllegalArgumentException("Unterminated escape sequence");
                    char esc = input.charAt(pos++);
                    switch (esc) {
                        case '"': sb.append('"'); break;
                        case '\\': sb.append('\\'); break;
                        case '/': sb.append('/'); break;
                        case 'b': sb.append('\b'); break;
                        case 'f': sb.append('\f'); break;
                        case 'n': sb.append('\n'); break;
                        case 'r': sb.append('\r'); break;
                        case 't': sb.append('\t'); break;
                        case 'u':
                            if (pos + 4 > input.length()) throw new IllegalArgumentException("Invalid unicode escape");
                            String hex = input.substring(pos, pos + 4);
                            sb.append((char) Integer.parseInt(hex, 16));
                            pos += 4;
                            break;
                        default:
                            throw new IllegalArgumentException("Invalid escape '\\" + esc + "'");
                    }
                } else {
                    sb.append(c);
                }
            }
            throw new IllegalArgumentException("Unterminated string literal");
        }

        private Object parseLiteral(String expected, Object value) {
            if (!input.startsWith(expected, pos)) {
                throw new IllegalArgumentException("Unexpected literal at offset " + pos);
            }
            pos += expected.length();
            return value;
        }

        private Number parseNumber() {
            int start = pos;
            if (input.charAt(pos) == '-') pos++;
            while (pos < input.length() && Character.isDigit(input.charAt(pos))) pos++;
            boolean floating = false;
            if (pos < input.length() && input.charAt(pos) == '.') {
                floating = true;
                pos++;
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) pos++;
            }
            if (pos < input.length() && (input.charAt(pos) == 'e' || input.charAt(pos) == 'E')) {
                floating = true;
                pos++;
                if (pos < input.length() && (input.charAt(pos) == '+' || input.charAt(pos) == '-')) pos++;
                while (pos < input.length() && Character.isDigit(input.charAt(pos))) pos++;
            }
            String num = input.substring(start, pos);
            try {
                return floating ? Double.parseDouble(num) : Long.parseLong(num);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Invalid number: " + num);
            }
        }

        private void skipWs() {
            while (pos < input.length() && Character.isWhitespace(input.charAt(pos))) pos++;
        }
    }
}
