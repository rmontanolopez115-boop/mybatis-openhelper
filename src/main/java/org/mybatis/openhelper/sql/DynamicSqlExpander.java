package org.mybatis.openhelper.sql;

import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.xml.*;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.navigation.MapperXmlSupport;

import java.util.*;

/**
 * Expands MyBatis dynamic SQL tags ({@code <include>}, {@code <where>}, {@code <set>},
 * {@code <trim>}, {@code <if>}, {@code <choose>/<when>/<otherwise>}, {@code <foreach>},
 * {@code <bind>}) into an analyzable SQL string with character-accurate source mapping
 * back to the original XML PSI elements, plus structural diagnostics and preview rendering.
 */
public final class DynamicSqlExpander {
    private static final int MAX_INCLUDE_DEPTH = 16;

    public enum DiagnosticKind {
        UNRESOLVED_INCLUDE,
        CYCLIC_INCLUDE,
        MISSING_REQUIRED_ATTR,
        INVALID_CHOOSE,
        REDUNDANT_WHERE,
        REDUNDANT_SET,
        DYNAMIC_WHERE_MAY_BE_EMPTY,
        DYNAMIC_SET_MAY_BE_EMPTY
    }

    public static final class Diagnostic {
        public final DiagnosticKind kind;
        public final String message;
        public final PsiElement element;
        public final @Nullable TextRange rangeInFile;

        public Diagnostic(@NotNull DiagnosticKind kind, @NotNull String message,
                          @NotNull PsiElement element, @Nullable TextRange rangeInFile) {
            this.kind = kind;
            this.message = message;
            this.element = element;
            this.rangeInFile = rangeInFile;
        }
    }

    public static final class SourceSpan {
        public final int expandedStart;
        public final int expandedEnd;
        public final PsiElement sourceElement;
        public final @Nullable TextRange sourceFileRange;
        public final boolean fromInclude;
        public final boolean synthetic;

        public SourceSpan(int expandedStart, int expandedEnd, @NotNull PsiElement sourceElement,
                          @Nullable TextRange sourceFileRange, boolean fromInclude, boolean synthetic) {
            this.expandedStart = expandedStart;
            this.expandedEnd = expandedEnd;
            this.sourceElement = sourceElement;
            this.sourceFileRange = sourceFileRange;
            this.fromInclude = fromInclude;
            this.synthetic = synthetic;
        }
    }

    public enum DynamicBranchKind {
        IF,
        CHOOSE,
        FOREACH
    }

    public static final class DynamicBranchSpan {
        public final int expandedStart;
        public final int expandedEnd;
        public final DynamicBranchKind kind;
        public final boolean dropsAlternateBranches;

        public DynamicBranchSpan(int expandedStart, int expandedEnd,
                                 @NotNull DynamicBranchKind kind, boolean dropsAlternateBranches) {
            this.expandedStart = expandedStart;
            this.expandedEnd = expandedEnd;
            this.kind = kind;
            this.dropsAlternateBranches = dropsAlternateBranches;
        }
    }

    public static final class ExpandedSql {
        public final @Nullable XmlTag rootTag;
        public final String sql;
        public final List<SourceSpan> spans;
        public final List<DynamicBranchSpan> dynamicBranches;
        public final List<Diagnostic> diagnostics;
        public final boolean hasUnresolvedInclude;
        public final boolean hasAmbiguousInclude;
        public final boolean hasDynamicTags;
        public final boolean hasForeach;
        public final boolean hasDynamicWhereTag;
        public final boolean dynamicWhereMayBeEmpty;
        public final @Nullable XmlTag dynamicWhereTag;
        public final boolean dynamicSetMayBeEmpty;
        public final @Nullable XmlTag dynamicSetTag;
        public final int expandedIncludeCount;

        ExpandedSql(@Nullable XmlTag rootTag, @NotNull String sql, @NotNull List<SourceSpan> spans,
                    @NotNull List<DynamicBranchSpan> dynamicBranches,
                    @NotNull List<Diagnostic> diagnostics, boolean hasUnresolvedInclude,
                    boolean hasAmbiguousInclude, boolean hasDynamicTags, boolean hasForeach,
                    boolean hasDynamicWhereTag, boolean dynamicWhereMayBeEmpty, @Nullable XmlTag dynamicWhereTag,
                    boolean dynamicSetMayBeEmpty, @Nullable XmlTag dynamicSetTag, int expandedIncludeCount) {
            this.rootTag = rootTag;
            this.sql = sql;
            this.spans = Collections.unmodifiableList(spans);
            this.dynamicBranches = Collections.unmodifiableList(dynamicBranches);
            this.diagnostics = Collections.unmodifiableList(diagnostics);
            this.hasUnresolvedInclude = hasUnresolvedInclude;
            this.hasAmbiguousInclude = hasAmbiguousInclude;
            this.hasDynamicTags = hasDynamicTags;
            this.hasForeach = hasForeach;
            this.hasDynamicWhereTag = hasDynamicWhereTag;
            this.dynamicWhereMayBeEmpty = dynamicWhereMayBeEmpty;
            this.dynamicWhereTag = dynamicWhereTag;
            this.dynamicSetMayBeEmpty = dynamicSetMayBeEmpty;
            this.dynamicSetTag = dynamicSetTag;
            this.expandedIncludeCount = expandedIncludeCount;
        }

        @NotNull
        public static ExpandedSql fromRawSql(@NotNull String rawSql) {
            return new ExpandedSql(null, rawSql, Collections.emptyList(), Collections.emptyList(),
                    Collections.emptyList(),
                    false, false, false, false, false, false, null, false, null, 0);
        }

        public boolean hasDynamicBranchOverlapping(int startOffset, int endOffset) {
            if (startOffset > endOffset) return false;
            for (DynamicBranchSpan span : dynamicBranches) {
                if (span.expandedStart == span.expandedEnd) {
                    if (startOffset <= span.expandedStart && span.expandedStart < endOffset) {
                        return true;
                    }
                } else if (span.expandedEnd > startOffset && span.expandedStart < endOffset) {
                    return true;
                }
            }
            return false;
        }

        public boolean isInsideDynamicBranch(int startOffset, int endOffset) {
            if (startOffset > endOffset) return false;
            for (DynamicBranchSpan span : dynamicBranches) {
                if (span.expandedStart <= startOffset && endOffset <= span.expandedEnd
                        && span.expandedStart < span.expandedEnd) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Maps an offset range in {@link #sql} back to the originating XML element and file range
         * when the token originated from direct (non-synthetic, non-included) text in the current file.
         */
        @Nullable
        public SourceSpan findSourceSpan(int expandedStart, int expandedEnd) {
            for (SourceSpan span : spans) {
                if (span.expandedStart <= expandedStart && span.expandedEnd >= expandedEnd) {
                    return span;
                }
            }
            for (SourceSpan span : spans) {
                if (span.expandedEnd > expandedStart && span.expandedStart < expandedEnd) {
                    return span;
                }
            }
            return null;
        }

        @Nullable
        public TextRange mapToDirectFileRange(int expandedStart, int expandedEnd) {
            SourceSpan span = findSourceSpan(expandedStart, expandedEnd);
            if (span == null || span.fromInclude || span.synthetic || span.sourceFileRange == null) {
                return null;
            }
            if (span.sourceElement.getContainingFile() != rootTag.getContainingFile()) {
                return null;
            }
            int spanLen = span.expandedEnd - span.expandedStart;
            int fileLen = span.sourceFileRange.getLength();
            if (spanLen == fileLen && expandedStart >= span.expandedStart && expandedEnd <= span.expandedEnd) {
                int deltaStart = expandedStart - span.expandedStart;
                int deltaEnd = expandedEnd - span.expandedStart;
                return new TextRange(
                        span.sourceFileRange.getStartOffset() + deltaStart,
                        span.sourceFileRange.getStartOffset() + deltaEnd
                );
            }
            return span.sourceFileRange;
        }

        @NotNull
        public String formatPreview() {
            String normalized = normalizePreviewWhitespace(sql);
            return normalized.isEmpty() ? "(empty SQL)" : normalized;
        }
    }

    private static final class Buffer {
        final StringBuilder text = new StringBuilder();
        final List<SourceSpan> spans = new ArrayList<>();
        final List<DynamicBranchSpan> dynamicBranches = new ArrayList<>();

        void appendDirect(@NotNull String s, @NotNull PsiElement source, @Nullable TextRange fileRange,
                          boolean fromInclude, boolean synthetic) {
            if (s.isEmpty()) return;
            int start = text.length();
            text.append(s);
            int end = text.length();
            spans.add(new SourceSpan(start, end, source, fileRange, fromInclude, synthetic));
        }

        void appendBuffer(@NotNull Buffer other) {
            int offset = text.length();
            text.append(other.text);
            for (SourceSpan span : other.spans) {
                spans.add(new SourceSpan(span.expandedStart + offset, span.expandedEnd + offset,
                        span.sourceElement, span.sourceFileRange, span.fromInclude, span.synthetic));
            }
            for (DynamicBranchSpan branch : other.dynamicBranches) {
                dynamicBranches.add(new DynamicBranchSpan(
                        branch.expandedStart + offset, branch.expandedEnd + offset,
                        branch.kind, branch.dropsAlternateBranches));
            }
        }

        void appendSpaceIfNeeded(@NotNull PsiElement source) {
            if (text.length() == 0) return;
            char last = text.charAt(text.length() - 1);
            if (!Character.isWhitespace(last)) {
                appendDirect(" ", source, null, false, true);
            }
        }

        boolean hasNonCommentSqlContent() {
            SqlLexer.LexResult lex = SqlLexer.lex(text.toString());
            return !lex.significantTokens.isEmpty();
        }

        Buffer slice(int from, int to) {
            Buffer out = new Buffer();
            if (from >= to || from < 0 || to > text.length()) return out;
            out.text.append(text, from, to);
            for (SourceSpan span : spans) {
                int s = Math.max(span.expandedStart, from);
                int e = Math.min(span.expandedEnd, to);
                if (s < e) {
                    TextRange adjustedRange = span.sourceFileRange;
                    if (adjustedRange != null && (span.expandedEnd - span.expandedStart) == adjustedRange.getLength()) {
                        int dStart = s - span.expandedStart;
                        int dEnd = e - span.expandedStart;
                        adjustedRange = new TextRange(
                                adjustedRange.getStartOffset() + dStart,
                                adjustedRange.getStartOffset() + dEnd
                        );
                    }
                    out.spans.add(new SourceSpan(s - from, e - from, span.sourceElement,
                            adjustedRange, span.fromInclude, span.synthetic));
                }
            }
            for (DynamicBranchSpan branch : dynamicBranches) {
                if (branch.expandedStart == branch.expandedEnd) {
                    if (from <= branch.expandedStart && branch.expandedStart <= to) {
                        out.dynamicBranches.add(new DynamicBranchSpan(
                                branch.expandedStart - from, branch.expandedEnd - from,
                                branch.kind, branch.dropsAlternateBranches));
                    }
                } else {
                    int s = Math.max(branch.expandedStart, from);
                    int e = Math.min(branch.expandedEnd, to);
                    if (s < e) {
                        out.dynamicBranches.add(new DynamicBranchSpan(
                                s - from, e - from, branch.kind, branch.dropsAlternateBranches));
                    }
                }
            }
            return out;
        }
    }

    private static final class Context {
        final XmlTag rootTag;
        final List<Diagnostic> diagnostics = new ArrayList<>();
        final Deque<XmlTag> includeStack = new ArrayDeque<>();
        XmlTag topLevelInclude;
        boolean hasUnresolvedInclude;
        boolean hasAmbiguousInclude;
        boolean hasDynamicTags;
        boolean hasForeach;
        boolean hasDynamicWhereTag;
        boolean dynamicWhereMayBeEmpty;
        XmlTag dynamicWhereTag;
        boolean dynamicSetMayBeEmpty;
        XmlTag dynamicSetTag;
        int expandedIncludeCount;

        Context(@NotNull XmlTag rootTag) {
            this.rootTag = rootTag;
            this.includeStack.push(rootTag);
        }
    }

    private DynamicSqlExpander() {}

    @NotNull
    public static ExpandedSql expand(@NotNull XmlTag statementOrSqlTag) {
        Context ctx = new Context(statementOrSqlTag);
        Buffer buf = new Buffer();
        expandChildren(statementOrSqlTag, buf, ctx, Collections.emptyMap(), false);
        return new ExpandedSql(
                statementOrSqlTag,
                buf.text.toString(),
                buf.spans,
                buf.dynamicBranches,
                ctx.diagnostics,
                ctx.hasUnresolvedInclude,
                ctx.hasAmbiguousInclude,
                ctx.hasDynamicTags,
                ctx.hasForeach,
                ctx.hasDynamicWhereTag,
                ctx.dynamicWhereMayBeEmpty,
                ctx.dynamicWhereTag,
                ctx.dynamicSetMayBeEmpty,
                ctx.dynamicSetTag,
                ctx.expandedIncludeCount
        );
    }

    private static void expandChildren(@NotNull XmlTag parent, @NotNull Buffer out, @NotNull Context ctx,
                                       @NotNull Map<String, String> properties, boolean fromInclude) {
        for (XmlTagChild child : parent.getValue().getChildren()) {
            if (child instanceof XmlText) {
                appendXmlText((XmlText) child, out, properties, fromInclude);
            } else if (child instanceof XmlTag) {
                expandTag((XmlTag) child, out, ctx, properties, fromInclude);
            }
        }
    }

    private static void expandTag(@NotNull XmlTag tag, @NotNull Buffer out, @NotNull Context ctx,
                                  @NotNull Map<String, String> properties, boolean fromInclude) {
        if (!MapperXmlSupport.isMapperTag(tag)) return;
        String name = tag.getName();

        switch (name) {
            case "selectKey":
                return;
            case "bind":
                ctx.hasDynamicTags = true;
                if (!fromInclude) {
                    checkRequiredAttr(tag, "name", ctx);
                    checkRequiredAttr(tag, "value", ctx);
                }
                return;
            case "include":
                expandInclude(tag, out, ctx, properties, fromInclude);
                return;
            case "where":
                ctx.hasDynamicTags = true;
                expandWhere(tag, out, ctx, properties, fromInclude);
                return;
            case "set":
                ctx.hasDynamicTags = true;
                expandSet(tag, out, ctx, properties, fromInclude);
                return;
            case "trim":
                ctx.hasDynamicTags = true;
                expandTrim(tag, out, ctx, properties, fromInclude);
                return;
            case "if":
                ctx.hasDynamicTags = true;
                if (!fromInclude) {
                    checkRequiredAttr(tag, "test", ctx);
                }
                out.appendSpaceIfNeeded(tag);
                int ifStart = out.text.length();
                expandChildren(tag, out, ctx, properties, fromInclude);
                int ifEnd = out.text.length();
                out.dynamicBranches.add(new DynamicBranchSpan(ifStart, ifEnd, DynamicBranchKind.IF, false));
                return;
            case "choose":
                ctx.hasDynamicTags = true;
                expandChoose(tag, out, ctx, properties, fromInclude);
                return;
            case "foreach":
                ctx.hasDynamicTags = true;
                ctx.hasForeach = true;
                expandForeach(tag, out, ctx, properties, fromInclude);
                return;
            default:
                // Unknown/other nested tags: expand children conservatively.
                expandChildren(tag, out, ctx, properties, fromInclude);
        }
    }

    private static void expandInclude(@NotNull XmlTag includeTag, @NotNull Buffer out, @NotNull Context ctx,
                                      @NotNull Map<String, String> parentProps, boolean fromInclude) {
        String refid = includeTag.getAttributeValue("refid");
        if (refid == null || refid.isBlank()) {
            ctx.hasUnresolvedInclude = true;
            if (!fromInclude) {
                ctx.diagnostics.add(new Diagnostic(DiagnosticKind.MISSING_REQUIRED_ATTR,
                        "<include> is missing required attribute 'refid'",
                        includeTag, tagNameRange(includeTag)));
            }
            return;
        }
        String resolvedRefid = substituteProperties(refid.trim(), parentProps);
        if (resolvedRefid.contains("${") || resolvedRefid.contains("#{")) {
            ctx.hasUnresolvedInclude = true;
            return;
        }
        List<XmlAttributeValue> targets = MapperXmlSupport.resolveIdTargets(includeTag, "sql", resolvedRefid);
        if (targets.isEmpty()) {
            ctx.hasUnresolvedInclude = true;
            if (!fromInclude) {
                XmlAttribute attr = includeTag.getAttribute("refid");
                TextRange range = attr != null && attr.getValueElement() != null
                        ? attr.getValueElement().getTextRange() : tagNameRange(includeTag);
                ctx.diagnostics.add(new Diagnostic(DiagnosticKind.UNRESOLVED_INCLUDE,
                        "Unresolved <include> fragment '" + resolvedRefid + "'",
                        attr != null && attr.getValueElement() != null ? attr.getValueElement() : includeTag,
                        range));
            }
            return;
        }
        if (targets.size() > 1) {
            ctx.hasAmbiguousInclude = true;
            return;
        }
        XmlTag targetSql = MapperXmlSupport.tagOf(targets.get(0));
        if (targetSql == null) {
            ctx.hasUnresolvedInclude = true;
            return;
        }
        if (ctx.includeStack.contains(targetSql) || ctx.includeStack.size() >= MAX_INCLUDE_DEPTH) {
            ctx.hasUnresolvedInclude = true;
            XmlTag reportTag = !fromInclude ? includeTag : ctx.topLevelInclude;
            if (reportTag != null && reportTag.getContainingFile() == ctx.rootTag.getContainingFile()) {
                ctx.diagnostics.add(new Diagnostic(DiagnosticKind.CYCLIC_INCLUDE,
                        "Cyclic <include> reference involving '" + resolvedRefid + "'",
                        reportTag, tagNameRange(reportTag)));
            }
            return;
        }

        Map<String, String> childProps = new LinkedHashMap<>(parentProps);
        for (XmlTag propTag : includeTag.findSubTags("property")) {
            if (!MapperXmlSupport.isMapperTag(propTag)) continue;
            String k = propTag.getAttributeValue("name");
            String v = propTag.getAttributeValue("value");
            if (k != null && !k.isBlank() && v != null) {
                childProps.put(k.trim(), substituteProperties(v, parentProps));
            }
        }

        ctx.expandedIncludeCount++;
        XmlTag prevTop = ctx.topLevelInclude;
        if (!fromInclude) {
            ctx.topLevelInclude = includeTag;
        }
        ctx.includeStack.push(targetSql);
        try {
            out.appendSpaceIfNeeded(includeTag);
            expandChildren(targetSql, out, ctx, childProps, true);
        } finally {
            ctx.includeStack.pop();
            ctx.topLevelInclude = prevTop;
        }
    }

    private static void expandWhere(@NotNull XmlTag whereTag, @NotNull Buffer out, @NotNull Context ctx,
                                    @NotNull Map<String, String> properties, boolean fromInclude) {
        Buffer inner = new Buffer();
        expandChildren(whereTag, inner, ctx, properties, fromInclude);

        boolean guaranteed = hasGuaranteedSqlContent(whereTag, new HashSet<>());
        if (!ctx.hasDynamicWhereTag) {
            ctx.hasDynamicWhereTag = true;
            ctx.dynamicWhereTag = whereTag;
            ctx.dynamicWhereMayBeEmpty = !guaranteed;
        } else if (guaranteed) {
            ctx.dynamicWhereMayBeEmpty = false;
        }

        if (!inner.hasNonCommentSqlContent()) {
            return;
        }

        // Check if body already starts with redundant WHERE keyword.
        if (!fromInclude && startsWithKeyword(inner.text.toString(), "WHERE")) {
            ctx.diagnostics.add(new Diagnostic(DiagnosticKind.REDUNDANT_WHERE,
                    "Redundant 'WHERE' keyword inside <where> tag will produce 'WHERE WHERE'",
                    whereTag, tagNameRange(whereTag)));
        }

        Buffer trimmed = applyTrim(inner, List.of("AND", "OR"), Collections.emptyList(), true);
        out.appendSpaceIfNeeded(whereTag);
        out.appendDirect("WHERE ", whereTag, null, fromInclude, true);
        out.appendBuffer(trimmed);
    }

    private static void expandSet(@NotNull XmlTag setTag, @NotNull Buffer out, @NotNull Context ctx,
                                  @NotNull Map<String, String> properties, boolean fromInclude) {
        Buffer inner = new Buffer();
        expandChildren(setTag, inner, ctx, properties, fromInclude);

        boolean guaranteed = hasGuaranteedSqlContent(setTag, new HashSet<>());
        if (!guaranteed && ctx.dynamicSetTag == null) {
            ctx.dynamicSetMayBeEmpty = true;
            ctx.dynamicSetTag = setTag;
        }

        if (!inner.hasNonCommentSqlContent()) {
            return;
        }

        if (!fromInclude && startsWithKeyword(inner.text.toString(), "SET")) {
            ctx.diagnostics.add(new Diagnostic(DiagnosticKind.REDUNDANT_SET,
                    "Redundant 'SET' keyword inside <set> tag will produce 'SET SET'",
                    setTag, tagNameRange(setTag)));
        }

        Buffer trimmed = applyTrim(inner, List.of(","), List.of(","), false);
        out.appendSpaceIfNeeded(setTag);
        out.appendDirect("SET ", setTag, null, fromInclude, true);
        out.appendBuffer(trimmed);
    }

    private static void expandTrim(@NotNull XmlTag trimTag, @NotNull Buffer out, @NotNull Context ctx,
                                   @NotNull Map<String, String> properties, boolean fromInclude) {
        Buffer inner = new Buffer();
        expandChildren(trimTag, inner, ctx, properties, fromInclude);

        String prefix = trimTag.getAttributeValue("prefix");
        String suffix = trimTag.getAttributeValue("suffix");
        String prefixOverrides = trimTag.getAttributeValue("prefixOverrides");
        String suffixOverrides = trimTag.getAttributeValue("suffixOverrides");

        if (prefix != null && prefix.trim().equalsIgnoreCase("WHERE")) {
            boolean guaranteed = hasGuaranteedSqlContent(trimTag, new HashSet<>());
            if (!ctx.hasDynamicWhereTag) {
                ctx.hasDynamicWhereTag = true;
                ctx.dynamicWhereTag = trimTag;
                ctx.dynamicWhereMayBeEmpty = !guaranteed;
            } else if (guaranteed) {
                ctx.dynamicWhereMayBeEmpty = false;
            }
        } else if (prefix != null && prefix.trim().equalsIgnoreCase("SET")) {
            boolean guaranteed = hasGuaranteedSqlContent(trimTag, new HashSet<>());
            if (!guaranteed && ctx.dynamicSetTag == null) {
                ctx.dynamicSetMayBeEmpty = true;
                ctx.dynamicSetTag = trimTag;
            }
        }

        if (!inner.hasNonCommentSqlContent()) {
            return;
        }

        List<String> prefList = splitOverrides(prefixOverrides);
        List<String> suffList = splitOverrides(suffixOverrides);
        Buffer trimmed = applyTrim(inner, prefList, suffList, false);

        out.appendSpaceIfNeeded(trimTag);
        if (prefix != null && !prefix.isEmpty()) {
            out.appendDirect(prefix, trimTag, null, fromInclude, true);
            if (!Character.isWhitespace(prefix.charAt(prefix.length() - 1))) {
                out.appendDirect(" ", trimTag, null, fromInclude, true);
            }
        }
        out.appendBuffer(trimmed);
        if (suffix != null && !suffix.isEmpty()) {
            out.appendDirect(suffix, trimTag, null, fromInclude, true);
        }
    }

    private static void expandChoose(@NotNull XmlTag chooseTag, @NotNull Buffer out, @NotNull Context ctx,
                                     @NotNull Map<String, String> properties, boolean fromInclude) {
        int whenCount = 0;
        int otherwiseCount = 0;
        XmlTag firstBranch = null;

        for (XmlTag sub : chooseTag.getSubTags()) {
            if (!MapperXmlSupport.isMapperTag(sub)) continue;
            if ("when".equals(sub.getName())) {
                whenCount++;
                if (!fromInclude) {
                    checkRequiredAttr(sub, "test", ctx);
                }
                if (firstBranch == null) firstBranch = sub;
            } else if ("otherwise".equals(sub.getName())) {
                otherwiseCount++;
                if (otherwiseCount > 1 && !fromInclude) {
                    ctx.diagnostics.add(new Diagnostic(DiagnosticKind.INVALID_CHOOSE,
                            "Duplicate <otherwise> branch inside <choose>",
                            sub, tagNameRange(sub)));
                }
                if (firstBranch == null) firstBranch = sub;
            }
        }

        if (whenCount == 0 && !fromInclude) {
            ctx.diagnostics.add(new Diagnostic(DiagnosticKind.INVALID_CHOOSE,
                    "<choose> must contain at least one <when> branch",
                    chooseTag, tagNameRange(chooseTag)));
        }

        // Expand the first branch so the resulting SQL stays syntactically valid for preview & analysis.
        boolean dropsAlternates = (whenCount + otherwiseCount > 1) || (otherwiseCount == 0);
        if (firstBranch != null) {
            out.appendSpaceIfNeeded(firstBranch);
            int chooseStart = out.text.length();
            expandChildren(firstBranch, out, ctx, properties, fromInclude);
            int chooseEnd = out.text.length();
            out.dynamicBranches.add(new DynamicBranchSpan(chooseStart, chooseEnd, DynamicBranchKind.CHOOSE, dropsAlternates));
        } else {
            int pos = out.text.length();
            out.dynamicBranches.add(new DynamicBranchSpan(pos, pos, DynamicBranchKind.CHOOSE, true));
        }
    }

    private static void expandForeach(@NotNull XmlTag foreachTag, @NotNull Buffer out, @NotNull Context ctx,
                                      @NotNull Map<String, String> properties, boolean fromInclude) {
        if (!fromInclude) {
            checkRequiredAttr(foreachTag, "collection", ctx);
            checkRequiredAttr(foreachTag, "item", ctx);
        }
        String open = foreachTag.getAttributeValue("open");
        String close = foreachTag.getAttributeValue("close");
        out.appendSpaceIfNeeded(foreachTag);
        int foreachStart = out.text.length();
        if (open != null && !open.isEmpty()) {
            out.appendDirect(open, foreachTag, null, fromInclude, true);
        }
        expandChildren(foreachTag, out, ctx, properties, fromInclude);
        if (close != null && !close.isEmpty()) {
            out.appendDirect(close, foreachTag, null, fromInclude, true);
        }
        int foreachEnd = out.text.length();
        out.dynamicBranches.add(new DynamicBranchSpan(foreachStart, foreachEnd, DynamicBranchKind.FOREACH, false));
    }

    /**
     * Checks whether a dynamic container tag ({@code <where>}, {@code <set>}, {@code <trim>})
     * is statically guaranteed to emit at least some SQL content regardless of runtime condition values.
     */
    private static boolean hasGuaranteedSqlContent(@NotNull XmlTag container, @NotNull Set<XmlTag> visited) {
        if (!visited.add(container)) return false;
        for (XmlTagChild child : container.getValue().getChildren()) {
            if (child instanceof XmlText) {
                String decoded = decodeXmlTextForCheck(child.getText());
                if (!SqlLexer.lex(decoded).significantTokens.isEmpty()) {
                    return true;
                }
            } else if (child instanceof XmlTag) {
                XmlTag sub = (XmlTag) child;
                if (!MapperXmlSupport.isMapperTag(sub)) continue;
                String name = sub.getName();
                if ("if".equals(name) || "foreach".equals(name) || "bind".equals(name) || "selectKey".equals(name)) {
                    continue;
                }
                if ("choose".equals(name)) {
                    XmlTag[] otherwiseTags = sub.findSubTags("otherwise");
                    if (otherwiseTags.length > 0 && hasGuaranteedSqlContent(otherwiseTags[0], visited)) {
                        return true;
                    }
                    continue;
                }
                if ("include".equals(name)) {
                    String refid = sub.getAttributeValue("refid");
                    if (refid != null && !refid.isBlank()) {
                        List<XmlAttributeValue> targets = MapperXmlSupport.resolveIdTargets(sub, "sql", refid.trim());
                        if (targets.size() == 1) {
                            XmlTag sqlTag = MapperXmlSupport.tagOf(targets.get(0));
                            if (sqlTag != null && hasGuaranteedSqlContent(sqlTag, visited)) {
                                return true;
                            }
                        }
                    }
                    continue;
                }
                if ("trim".equals(name) || "where".equals(name) || "set".equals(name)) {
                    if (hasGuaranteedSqlContent(sub, visited)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static String decodeXmlTextForCheck(@NotNull String raw) {
        String s = raw.replace("<![CDATA[", " ").replace("]]>", " ");
        return s.replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
                .replace("&quot;", "\"").replace("&apos;", "'");
    }

    private static Buffer applyTrim(@NotNull Buffer inner, @NotNull List<String> prefixOverrides,
                                    @NotNull List<String> suffixOverrides, boolean wordBoundaryPrefix) {
        String s = inner.text.toString();
        int len = s.length();
        int start = 0;
        int end = len;
        while (start < end && Character.isWhitespace(s.charAt(start))) start++;
        while (end > start && Character.isWhitespace(s.charAt(end - 1))) end--;

        if (start < end && !prefixOverrides.isEmpty()) {
            String upperHead = s.substring(start, end).toUpperCase(Locale.ROOT);
            for (String ov : prefixOverrides) {
                if (ov.isEmpty()) continue;
                String ovUpper = ov.toUpperCase(Locale.ROOT);
                if (upperHead.startsWith(ovUpper)) {
                    int after = start + ov.length();
                    if (wordBoundaryPrefix && isAlphaNumeric(ov.charAt(ov.length() - 1))) {
                        if (after < end && !Character.isWhitespace(s.charAt(after)) && s.charAt(after) != '(') {
                            continue;
                        }
                    }
                    start = after;
                    while (start < end && Character.isWhitespace(s.charAt(start))) start++;
                    break;
                }
            }
        }

        if (start < end && !suffixOverrides.isEmpty()) {
            String upperTail = s.substring(start, end).toUpperCase(Locale.ROOT);
            for (String ov : suffixOverrides) {
                if (ov.isEmpty()) continue;
                String ovTrim = ov.trim();
                if (ovTrim.isEmpty()) continue;
                String ovUpper = ovTrim.toUpperCase(Locale.ROOT);
                if (upperTail.endsWith(ovUpper)) {
                    int before = end - ovTrim.length();
                    if (isAlphaNumeric(ovTrim.charAt(0)) && before > start
                            && !Character.isWhitespace(s.charAt(before - 1))) {
                        continue;
                    }
                    end = before;
                    while (end > start && Character.isWhitespace(s.charAt(end - 1))) end--;
                    break;
                }
            }
        }

        return inner.slice(start, end);
    }

    private static List<String> splitOverrides(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        String[] parts = raw.split("\\|");
        List<String> out = new ArrayList<>(parts.length);
        for (String p : parts) {
            String trimmed = p.stripLeading();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    private static boolean startsWithKeyword(@NotNull String sql, @NotNull String keyword) {
        SqlLexer.LexResult lex = SqlLexer.lex(sql);
        return !lex.significantTokens.isEmpty() && lex.significantTokens.get(0).isKeyword(keyword);
    }

    private static void checkRequiredAttr(@NotNull XmlTag tag, @NotNull String attrName, @NotNull Context ctx) {
        String val = tag.getAttributeValue(attrName);
        if (val == null || val.isBlank()) {
            ctx.diagnostics.add(new Diagnostic(DiagnosticKind.MISSING_REQUIRED_ATTR,
                    "<" + tag.getName() + "> is missing required attribute '" + attrName + "'",
                    tag, tagNameRange(tag)));
        }
    }

    /**
     * Appends {@link XmlText} into the buffer, stripping {@code <![CDATA[...]]>} wrappers,
     * decoding standard XML entities, and substituting {@code <include><property>} variables
     * while preserving exact original document ranges for un-substituted spans.
     */
    private static void appendXmlText(@NotNull XmlText xmlText, @NotNull Buffer out,
                                      @NotNull Map<String, String> properties, boolean fromInclude) {
        String raw = xmlText.getText();
        int baseOffset = xmlText.getTextRange().getStartOffset();
        int n = raw.length();
        int i = 0;

        while (i < n) {
            if (raw.startsWith("<![CDATA[", i)) {
                int end = raw.indexOf("]]>", i + 9);
                int bodyStart = i + 9;
                int bodyEnd = end >= 0 ? end : n;
                appendPlainChunk(raw, bodyStart, bodyEnd, baseOffset, xmlText, out, properties, fromInclude);
                i = end >= 0 ? end + 3 : n;
                continue;
            }
            int nextCdata = raw.indexOf("<![CDATA[", i);
            int limit = nextCdata >= 0 ? nextCdata : n;
            appendEntityDecodedChunk(raw, i, limit, baseOffset, xmlText, out, properties, fromInclude);
            i = limit;
        }
    }

    private static void appendPlainChunk(@NotNull String raw, int start, int end, int baseOffset,
                                         @NotNull XmlText xmlText, @NotNull Buffer out,
                                         @NotNull Map<String, String> properties, boolean fromInclude) {
        if (start >= end) return;
        String chunk = raw.substring(start, end);
        if (properties.isEmpty() || !chunk.contains("${")) {
            out.appendDirect(chunk, xmlText, new TextRange(baseOffset + start, baseOffset + end), fromInclude, false);
            return;
        }
        String substituted = substituteProperties(chunk, properties);
        out.appendDirect(substituted, xmlText, new TextRange(baseOffset + start, baseOffset + end),
                fromInclude, !substituted.equals(chunk));
    }

    private static void appendEntityDecodedChunk(@NotNull String raw, int start, int end, int baseOffset,
                                                 @NotNull XmlText xmlText, @NotNull Buffer out,
                                                 @NotNull Map<String, String> properties, boolean fromInclude) {
        int segStart = start;
        int i = start;
        while (i < end) {
            if (raw.charAt(i) == '&') {
                String decoded = matchXmlEntity(raw, i, end);
                if (decoded != null) {
                    int semi = raw.indexOf(';', i + 1);
                    if (i > segStart) {
                        appendPlainChunk(raw, segStart, i, baseOffset, xmlText, out, properties, fromInclude);
                    }
                    out.appendDirect(decoded, xmlText,
                            new TextRange(baseOffset + i, baseOffset + semi + 1), fromInclude, false);
                    i = semi + 1;
                    segStart = i;
                    continue;
                }
            }
            i++;
        }
        if (end > segStart) {
            appendPlainChunk(raw, segStart, end, baseOffset, xmlText, out, properties, fromInclude);
        }
    }

    @Nullable
    private static String matchXmlEntity(@NotNull String raw, int ampIndex, int limit) {
        int semi = raw.indexOf(';', ampIndex + 1);
        if (semi < 0 || semi >= limit || semi - ampIndex > 10) return null;
        String entity = raw.substring(ampIndex + 1, semi);
        switch (entity) {
            case "lt": return "<";
            case "gt": return ">";
            case "amp": return "&";
            case "quot": return "\"";
            case "apos": return "'";
            default: return null;
        }
    }

    private static String substituteProperties(@NotNull String text, @NotNull Map<String, String> properties) {
        if (properties.isEmpty() || !text.contains("${")) return text;
        String result = text;
        for (Map.Entry<String, String> e : properties.entrySet()) {
            result = result.replace("${" + e.getKey() + "}", e.getValue());
        }
        return result;
    }

    private static boolean isAlphaNumeric(char c) {
        return Character.isLetterOrDigit(c) || c == '_';
    }

    @NotNull
    private static TextRange tagNameRange(@NotNull XmlTag tag) {
        TextRange full = tag.getTextRange();
        int nameLen = tag.getName().length();
        int end = Math.min(full.getEndOffset(), full.getStartOffset() + 1 + nameLen);
        return new TextRange(full.getStartOffset(), Math.max(full.getStartOffset() + 1, end));
    }

    private static String normalizePreviewWhitespace(@NotNull String sql) {
        String[] lines = sql.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            if (sb.length() > 0) sb.append('\n');
            sb.append(trimmed.replaceAll("[ \\t]+", " "));
        }
        return sb.toString();
    }
}
