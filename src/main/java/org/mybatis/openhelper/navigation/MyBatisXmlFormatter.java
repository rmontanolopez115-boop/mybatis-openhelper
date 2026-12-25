package org.mybatis.openhelper.navigation;

import com.intellij.lang.xml.XMLLanguage;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiWhiteSpace;
import com.intellij.psi.XmlElementFactory;
import com.intellij.psi.codeStyle.CodeStyleManager;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.*;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Pure, conservative MyBatis mapper XML formatting engine.
 * Preserves CDATA sections, XML entities, SQL string literals, quoted identifiers,
 * SQL comments, {@code #{...}} / {@code ${...}} placeholders, and dynamic SQL tags verbatim.
 * Abandons formatting whenever SQL cannot be tokenized or verified safely.
 */
final class MyBatisXmlFormatter {
    static final Key<PreFormatSnapshot> PRE_FORMAT_SNAPSHOT_KEY =
            Key.create("mybatis.openhelper.xmlPreFormatSnapshot");
    /** Original full text of a syntactically broken mapper file; the formatter result is discarded for it. */
    static final Key<String> BROKEN_FILE_ORIGINAL_TEXT_KEY =
            Key.create("mybatis.openhelper.brokenMapperOriginalText");

    private static final List<String[]> MULTI_WORD_CLAUSES = List.of(
            new String[]{"LEFT", "OUTER", "JOIN"},
            new String[]{"RIGHT", "OUTER", "JOIN"},
            new String[]{"FULL", "OUTER", "JOIN"},
            new String[]{"INSERT", "INTO"},
            new String[]{"DELETE", "FROM"},
            new String[]{"LEFT", "JOIN"},
            new String[]{"RIGHT", "JOIN"},
            new String[]{"INNER", "JOIN"},
            new String[]{"CROSS", "JOIN"},
            new String[]{"GROUP", "BY"},
            new String[]{"ORDER", "BY"},
            new String[]{"UNION", "ALL"},
            new String[]{"FETCH", "NEXT"},
            new String[]{"FETCH", "FIRST"}
    );

    private static final Set<String> SINGLE_WORD_CLAUSES = Set.of(
            "SELECT", "FROM", "WHERE", "SET", "VALUES", "HAVING", "LIMIT", "OFFSET", "JOIN", "UNION", "UPDATE"
    );

    static final class Edit {
        final int start;
        final int end;
        final String replacement;

        Edit(int start, int end, String replacement) {
            this.start = start;
            this.end = end;
            this.replacement = replacement;
        }
    }

    /**
     * Read-only snapshot of SQL {@code XmlText} nodes captured before IDEA's built-in XML formatter runs,
     * indexed by structural path from the root tag.
     */
    static final class PreFormatSnapshot {
        private final Map<String, String> rawTexts;

        private PreFormatSnapshot(@NotNull Map<String, String> rawTexts) {
            this.rawTexts = rawTexts;
        }

        boolean isEmpty() {
            return rawTexts.isEmpty();
        }

        /** Union of two snapshots taken from the same untouched document (earlier entries win). */
        @NotNull
        PreFormatSnapshot mergedWith(@Nullable PreFormatSnapshot other) {
            if (other == null || other.rawTexts.isEmpty()) return this;
            Map<String, String> merged = new HashMap<>(other.rawTexts);
            merged.putAll(rawTexts);
            return new PreFormatSnapshot(merged);
        }

        @Nullable
        String lookupVerified(@NotNull String pathKey, @NotNull String currentText) {
            String saved = rawTexts.get(pathKey);
            if (saved == null) return null;
            return stripAllWhitespace(saved).equals(stripAllWhitespace(currentText)) ? saved : null;
        }
    }

    private enum TokenKind {
        WORD,
        LITERAL,
        PLACEHOLDER,
        LINE_COMMENT,
        BLOCK_COMMENT,
        ENTITY,
        PUNCT,
        WHITESPACE
    }

    private static final class Token {
        final TokenKind kind;
        final String text;

        Token(TokenKind kind, String text) {
            this.kind = kind;
            this.text = text;
        }

        boolean isProtected() {
            return kind == TokenKind.LITERAL
                    || kind == TokenKind.PLACEHOLDER
                    || kind == TokenKind.BLOCK_COMMENT
                    || kind == TokenKind.LINE_COMMENT;
        }
    }

    private MyBatisXmlFormatter() {}

    @NotNull
    static PreFormatSnapshot captureSnapshot(@NotNull XmlTag mapperRoot, @NotNull TextRange scopeRange) {
        Map<String, String> map = new HashMap<>();
        if (!MapperStatements.isMapper(mapperRoot) || PsiTreeUtil.hasErrorElements(mapperRoot)) {
            return new PreFormatSnapshot(map);
        }
        XmlTag[] subs = mapperRoot.getSubTags();
        for (int i = 0; i < subs.length; i++) {
            XmlTag sub = subs[i];
            if (!MapperStatements.isMapperTag(sub)) continue;
            if (!MapperStatements.isStatement(sub) && !"sql".equals(sub.getName())) continue;
            if (!sub.getTextRange().intersects(scopeRange)) continue;
            captureTagXmlTexts(sub, String.valueOf(i), scopeRange, map);
        }
        return new PreFormatSnapshot(map);
    }

    @NotNull
    private static PreFormatSnapshot captureSingleTagSnapshot(@NotNull XmlTag tag) {
        Map<String, String> map = new HashMap<>();
        TextRange full = tag.getTextRange();
        if (full != null) {
            captureTagXmlTexts(tag, "0", full, map);
        }
        return new PreFormatSnapshot(map);
    }

    private static void captureTagXmlTexts(@NotNull XmlTag tag, @NotNull String pathPrefix,
                                           @NotNull TextRange scopeRange, @NotNull Map<String, String> out) {
        XmlTagChild[] children = tag.getValue().getChildren();
        int childTagOrdinal = 0;
        int xmlTextOrdinal = 0;
        for (XmlTagChild child : children) {
            if (child instanceof XmlTag) {
                XmlTag nested = (XmlTag) child;
                if (MapperStatements.isMapperTag(nested) && nested.getTextRange().intersects(scopeRange)) {
                    captureTagXmlTexts(nested, pathPrefix + "/t" + childTagOrdinal, scopeRange, out);
                }
                childTagOrdinal++;
            } else if (child instanceof XmlText) {
                if (child.getTextRange().intersects(scopeRange)) {
                    String raw = child.getText();
                    if (!raw.isBlank()) {
                        out.put(pathPrefix + "/x" + xmlTextOrdinal, raw);
                    }
                }
                xmlTextOrdinal++;
            }
        }
    }

    /**
     * Safely formats a single newly inserted or replaced XML tag (e.g. inside an in-memory preview copy)
     * without ever reformatting sibling tags in the enclosing file. Preserves consecutive spaces inside
     * SQL quotes, comments, placeholders, and CDATA; abandons formatting if the tag cannot be safely formatted.
     */
    @NotNull
    static XmlTag safeReformatXmlTag(@NotNull Project project, @NotNull XmlTag tag) {
        if (!tag.isValid() || PsiTreeUtil.hasErrorElements(tag)) {
            return tag;
        }
        boolean isSqlTag = MapperStatements.isMapperTag(tag)
                && (MapperStatements.isStatement(tag) || "sql".equals(tag.getName()));
        if (!isSqlTag) {
            CodeStyleManager.getInstance(project).reformat(tag);
            return tag;
        }

        PreFormatSnapshot beforeSnap = captureSingleTagSnapshot(tag);
        for (String raw : beforeSnap.rawTexts.values()) {
            if (!isSafeToFormatSql(raw)) {
                // Unsafe/unparseable SQL (unbalanced quotes, comments, placeholders, XML-escaped quotes):
                // abandon formatting completely rather than risk corrupting SQL text.
                return tag;
            }
        }

        String originalTagText = tag.getText();
        PsiElement formattedElem = CodeStyleManager.getInstance(project).reformat(tag);
        XmlTag formattedTag = formattedElem instanceof XmlTag && formattedElem.isValid()
                ? (XmlTag) formattedElem : tag;
        if (!formattedTag.isValid() || PsiTreeUtil.hasErrorElements(formattedTag)) {
            return restoreTagVerbatim(project, formattedTag, originalTagText);
        }

        if (beforeSnap.isEmpty()) {
            return formattedTag;
        }

        // Verify every XmlText node inside the formatted tag preserved all protected tokens;
        // repair any whitespace collapsed by IDEA's XML formatter inside quotes/comments/placeholders.
        int tagStart = formattedTag.getTextRange().getStartOffset();
        List<Edit> repairEdits = new ArrayList<>();
        boolean[] repairFailed = new boolean[1];
        collectSingleTagRepairs(formattedTag, "0", tagStart, beforeSnap, repairEdits, repairFailed);
        if (repairFailed[0]) {
            return restoreTagVerbatim(project, formattedTag, originalTagText);
        }

        XmlTag resultTag = formattedTag;
        if (!repairEdits.isEmpty()) {
            repairEdits.sort((a, b) -> Integer.compare(b.start, a.start));
            StringBuilder rebuiltText = new StringBuilder(formattedTag.getText());
            for (Edit e : deduplicateNonOverlapping(repairEdits)) {
                if (e.start < 0 || e.end > rebuiltText.length() || e.start > e.end) {
                    return restoreTagVerbatim(project, formattedTag, originalTagText);
                }
                rebuiltText.replace(e.start, e.end, e.replacement);
            }
            XmlTag rebuilt = XmlElementFactory.getInstance(project)
                    .createTagFromText(rebuiltText.toString(), XMLLanguage.INSTANCE);
            if (PsiTreeUtil.hasErrorElements(rebuilt)) {
                return restoreTagVerbatim(project, formattedTag, originalTagText);
            }
            PsiElement replaced = formattedTag.replace(rebuilt);
            resultTag = replaced instanceof XmlTag && replaced.isValid() ? (XmlTag) replaced : formattedTag;
        }

        // Final safety post-check: every XmlText must preserve all protected tokens byte-for-byte.
        if (!verifyAllProtectedTokensPreserved(resultTag, "0", beforeSnap)) {
            return restoreTagVerbatim(project, resultTag, originalTagText);
        }
        return resultTag;
    }

    @NotNull
    private static XmlTag restoreTagVerbatim(@NotNull Project project, @NotNull XmlTag currentTag,
                                             @NotNull String originalTagText) {
        if (!currentTag.isValid()) return currentTag;
        if (originalTagText.equals(currentTag.getText())) return currentTag;
        XmlTag fallback = XmlElementFactory.getInstance(project)
                .createTagFromText(originalTagText, XMLLanguage.INSTANCE);
        PsiElement replaced = currentTag.replace(fallback);
        return replaced instanceof XmlTag && replaced.isValid() ? (XmlTag) replaced : currentTag;
    }

    private static void collectSingleTagRepairs(@NotNull XmlTag tag, @NotNull String pathPrefix, int tagStart,
                                                @NotNull PreFormatSnapshot beforeSnap,
                                                @NotNull List<Edit> edits, boolean[] failed) {
        if (failed[0]) return;
        XmlTagChild[] children = tag.getValue().getChildren();
        int childTagOrdinal = 0;
        int xmlTextOrdinal = 0;
        for (XmlTagChild child : children) {
            if (child instanceof XmlTag) {
                collectSingleTagRepairs((XmlTag) child, pathPrefix + "/t" + childTagOrdinal, tagStart,
                        beforeSnap, edits, failed);
                childTagOrdinal++;
            } else if (child instanceof XmlText) {
                String currentText = child.getText();
                if (!currentText.isBlank()) {
                    String pathKey = pathPrefix + "/x" + xmlTextOrdinal;
                    String savedRaw = beforeSnap.lookupVerified(pathKey, currentText);
                    if (savedRaw == null) {
                        failed[0] = true;
                        return;
                    }
                    if (!protectedTokensPreserved(savedRaw, currentText)) {
                        String repaired = restoreProtectedTokens(savedRaw, currentText);
                        if (repaired == null || !protectedTokensPreserved(savedRaw, repaired)) {
                            failed[0] = true;
                            return;
                        }
                        if (!repaired.equals(currentText)) {
                            TextRange r = child.getTextRange();
                            edits.add(new Edit(r.getStartOffset() - tagStart, r.getEndOffset() - tagStart, repaired));
                        }
                    }
                }
                xmlTextOrdinal++;
            }
        }
    }

    private static boolean verifyAllProtectedTokensPreserved(@NotNull XmlTag tag, @NotNull String pathPrefix,
                                                             @NotNull PreFormatSnapshot beforeSnap) {
        XmlTagChild[] children = tag.getValue().getChildren();
        int childTagOrdinal = 0;
        int xmlTextOrdinal = 0;
        for (XmlTagChild child : children) {
            if (child instanceof XmlTag) {
                if (!verifyAllProtectedTokensPreserved((XmlTag) child, pathPrefix + "/t" + childTagOrdinal, beforeSnap)) {
                    return false;
                }
                childTagOrdinal++;
            } else if (child instanceof XmlText) {
                String currentText = child.getText();
                if (!currentText.isBlank()) {
                    String pathKey = pathPrefix + "/x" + xmlTextOrdinal;
                    String savedRaw = beforeSnap.lookupVerified(pathKey, currentText);
                    if (savedRaw == null || !protectedTokensPreserved(savedRaw, currentText)) {
                        return false;
                    }
                }
                xmlTextOrdinal++;
            }
        }
        return true;
    }

    static List<Edit> collectEdits(@NotNull XmlTag mapperRoot, @NotNull TextRange scopeRange,
                                   @NotNull String indentUnit, boolean formatSqlClauses) {
        return collectEdits(mapperRoot, scopeRange, indentUnit, formatSqlClauses, null);
    }

    static List<Edit> collectEdits(@NotNull XmlTag mapperRoot, @NotNull TextRange scopeRange,
                                   @NotNull String indentUnit, boolean formatSqlClauses,
                                   @Nullable PreFormatSnapshot snapshot) {
        if (!MapperStatements.isMapper(mapperRoot) || PsiTreeUtil.hasErrorElements(mapperRoot)) {
            return Collections.emptyList();
        }
        List<Edit> edits = new ArrayList<>();
        collectTopLevelSpacingEdits(mapperRoot, scopeRange, indentUnit, edits);
        XmlTag[] subs = mapperRoot.getSubTags();
        for (int i = 0; i < subs.length; i++) {
            XmlTag sub = subs[i];
            if (!MapperStatements.isMapperTag(sub)) continue;
            if (!MapperStatements.isStatement(sub) && !"sql".equals(sub.getName())) continue;
            if (!sub.getTextRange().intersects(scopeRange)) continue;
            if (formatSqlClauses || (snapshot != null && !snapshot.isEmpty())) {
                collectSqlTagEdits(sub, 2, String.valueOf(i), scopeRange, indentUnit, formatSqlClauses, snapshot, edits);
            }
        }
        // Sort descending by start offset and verify non-overlapping before applying.
        edits.sort((a, b) -> Integer.compare(b.start, a.start));
        return deduplicateNonOverlapping(edits);
    }

    private static void collectTopLevelSpacingEdits(@NotNull XmlTag mapperRoot, @NotNull TextRange scopeRange,
                                                    @NotNull String indentUnit, @NotNull List<Edit> edits) {
        XmlTag[] subTags = mapperRoot.getSubTags();
        if (subTags.length < 2) return;
        for (int i = 1; i < subTags.length; i++) {
            XmlTag prev = subTags[i - 1];
            XmlTag curr = subTags[i];
            if (!curr.getTextRange().intersects(scopeRange) && !prev.getTextRange().intersects(scopeRange)) {
                continue;
            }
            // Keep leading XML comments attached to 'curr' by inserting blank line before the first leading comment.
            PsiElement anchor = curr;
            PsiElement cursor = curr.getPrevSibling();
            while (cursor != null && cursor != prev) {
                if (cursor instanceof XmlComment) {
                    anchor = cursor;
                    cursor = cursor.getPrevSibling();
                } else if (cursor instanceof PsiWhiteSpace || isBlankXmlText(cursor)) {
                    cursor = cursor.getPrevSibling();
                } else {
                    break;
                }
            }
            PsiElement gap = anchor.getPrevSibling();
            if (gap == null) continue;
            if (gap instanceof PsiWhiteSpace || isBlankXmlText(gap)) {
                TextRange gapRange = gap.getTextRange();
                if (!scopeRange.contains(gapRange)) continue;
                String expected = "\n\n" + indentUnit;
                if (!expected.equals(gap.getText())) {
                    edits.add(new Edit(gapRange.getStartOffset(), gapRange.getEndOffset(), expected));
                }
            }
        }
    }

    private static void collectSqlTagEdits(@NotNull XmlTag tag, int contentDepth, @NotNull String pathPrefix,
                                           @NotNull TextRange scopeRange, @NotNull String indentUnit,
                                           boolean formatSqlClauses, @Nullable PreFormatSnapshot snapshot,
                                           @NotNull List<Edit> edits) {
        String contentIndent = repeat(indentUnit, contentDepth);
        String closingIndent = repeat(indentUnit, Math.max(0, contentDepth - 1));
        XmlTagChild[] children = tag.getValue().getChildren();
        int childTagOrdinal = 0;
        int xmlTextOrdinal = 0;
        for (int i = 0; i < children.length; i++) {
            XmlTagChild child = children[i];
            if (child instanceof XmlTag) {
                XmlTag nested = (XmlTag) child;
                if (MapperStatements.isMapperTag(nested) && nested.getTextRange().intersects(scopeRange)) {
                    collectSqlTagEdits(nested, contentDepth + 1, pathPrefix + "/t" + childTagOrdinal,
                            scopeRange, indentUnit, formatSqlClauses, snapshot, edits);
                }
                childTagOrdinal++;
            } else if (child instanceof XmlText) {
                XmlText xmlText = (XmlText) child;
                TextRange range = xmlText.getTextRange();
                String currentRaw = xmlText.getText();
                String pathKey = pathPrefix + "/x" + xmlTextOrdinal;
                xmlTextOrdinal++;
                if (currentRaw.isBlank()) continue;
                if (!range.intersects(scopeRange)) continue;

                String preFormatRaw = snapshot != null ? snapshot.lookupVerified(pathKey, currentRaw) : null;
                String sourceRaw = preFormatRaw != null ? preFormatRaw : currentRaw;

                if (!isSafeToFormatSql(sourceRaw)) {
                    // Fail closed: abandon formatting and restore pre-format text if XML formatter altered it.
                    if (preFormatRaw != null && !preFormatRaw.equals(currentRaw)) {
                        edits.add(new Edit(range.getStartOffset(), range.getEndOffset(), preFormatRaw));
                    }
                    continue;
                }

                if (formatSqlClauses && scopeRange.contains(range)) {
                    boolean hasPrevTag = hasAdjacentSiblingTag(children, i, -1);
                    boolean hasNextTag = hasAdjacentSiblingTag(children, i, 1);
                    String formatted = formatSqlTextWithCdata(sourceRaw, contentIndent, closingIndent, hasPrevTag, hasNextTag);
                    if (formatted != null && protectedTokensPreserved(sourceRaw, formatted)) {
                        if (!formatted.equals(currentRaw)) {
                            edits.add(new Edit(range.getStartOffset(), range.getEndOffset(), formatted));
                        }
                    } else if (preFormatRaw != null && !preFormatRaw.equals(currentRaw)) {
                        // Cannot safely format -> restore exact pre-format text.
                        edits.add(new Edit(range.getStartOffset(), range.getEndOffset(), preFormatRaw));
                    }
                } else if (preFormatRaw != null && !preFormatRaw.equals(currentRaw)
                        && !protectedTokensPreserved(preFormatRaw, currentRaw)) {
                    // SQL clause formatting disabled or partial range: preserve XML indentation outside quotes,
                    // while restoring exact consecutive spaces inside SQL quotes/comments/placeholders.
                    String repaired = restoreProtectedTokens(preFormatRaw, currentRaw);
                    String target = (repaired != null && protectedTokensPreserved(preFormatRaw, repaired))
                            ? repaired : preFormatRaw;
                    if (!target.equals(currentRaw)) {
                        edits.add(new Edit(range.getStartOffset(), range.getEndOffset(), target));
                    }
                }
            }
        }
    }

    static boolean isSafeToFormatSql(@NotNull String raw) {
        return extractProtectedTokens(raw) != null;
    }

    static boolean protectedTokensPreserved(@NotNull String beforeRaw, @NotNull String afterRaw) {
        List<String> beforeTokens = extractProtectedTokens(beforeRaw);
        List<String> afterTokens = extractProtectedTokens(afterRaw);
        return beforeTokens != null && beforeTokens.equals(afterTokens);
    }

    @Nullable
    private static List<String> extractProtectedTokens(@NotNull String raw) {
        List<String> parts = new ArrayList<>();
        List<Boolean> isCdata = new ArrayList<>();
        if (!splitAroundCdata(raw, parts, isCdata)) {
            return null;
        }
        List<String> protectedTokens = new ArrayList<>();
        for (int p = 0; p < parts.size(); p++) {
            String part = parts.get(p);
            if (isCdata.get(p)) {
                protectedTokens.add("CDATA:" + part);
            } else {
                List<Token> tokens = tokenize(part);
                if (tokens == null) return null;
                for (Token tok : tokens) {
                    if (tok.isProtected()) {
                        String normalized = tok.kind == TokenKind.LINE_COMMENT ? tok.text.trim() : tok.text;
                        protectedTokens.add(tok.kind.name() + ":" + normalized);
                    }
                }
            }
        }
        return protectedTokens;
    }

    /**
     * Restores exact pre-format text for protected tokens (quoted SQL literals, comments, placeholders,
     * CDATA) while keeping whitespace changes introduced outside those tokens (e.g. XML indentation).
     * Returns {@code null} if token structures do not align 1-to-1.
     */
    @Nullable
    static String restoreProtectedTokens(@NotNull String originalRaw, @NotNull String currentText) {
        List<String> origParts = new ArrayList<>();
        List<Boolean> origCdata = new ArrayList<>();
        List<String> currParts = new ArrayList<>();
        List<Boolean> currCdata = new ArrayList<>();
        if (!splitAroundCdata(originalRaw, origParts, origCdata)
                || !splitAroundCdata(currentText, currParts, currCdata)) {
            return null;
        }
        if (origParts.size() != currParts.size()) return null;

        StringBuilder out = new StringBuilder(Math.max(originalRaw.length(), currentText.length()));
        for (int p = 0; p < origParts.size(); p++) {
            if (!origCdata.get(p).equals(currCdata.get(p))) return null;
            if (origCdata.get(p)) {
                if (!origParts.get(p).equals(currParts.get(p))) return null;
                out.append(origParts.get(p));
                continue;
            }
            List<Token> origTokens = tokenize(origParts.get(p));
            List<Token> currTokens = tokenize(currParts.get(p));
            if (origTokens == null || currTokens == null) return null;

            List<Token> origNonWs = new ArrayList<>();
            for (Token t : origTokens) {
                if (t.kind != TokenKind.WHITESPACE) origNonWs.add(t);
            }
            int nonWsIdx = 0;
            for (Token ct : currTokens) {
                if (ct.kind == TokenKind.WHITESPACE) {
                    out.append(ct.text);
                    continue;
                }
                if (nonWsIdx >= origNonWs.size()) return null;
                Token ot = origNonWs.get(nonWsIdx++);
                if (ot.kind != ct.kind) return null;
                if (ot.isProtected()) {
                    if (!stripAllWhitespace(ot.text).equals(stripAllWhitespace(ct.text))) {
                        return null;
                    }
                    out.append(ot.text);
                } else {
                    if (!ot.text.equals(ct.text)) return null;
                    out.append(ct.text);
                }
            }
            if (nonWsIdx != origNonWs.size()) return null;
        }
        return out.toString();
    }

    private static boolean splitAroundCdata(@NotNull String raw, @NotNull List<String> parts,
                                            @NotNull List<Boolean> isCdata) {
        if (!raw.contains("<![CDATA[") && !raw.contains("]]>")) {
            parts.add(raw);
            isCdata.add(false);
            return true;
        }
        int idx = 0;
        int n = raw.length();
        while (idx < n) {
            int start = raw.indexOf("<![CDATA[", idx);
            if (start < 0) {
                String tail = raw.substring(idx);
                if (tail.contains("]]>")) return false;
                parts.add(tail);
                isCdata.add(false);
                break;
            }
            if (start > idx) {
                String seg = raw.substring(idx, start);
                if (seg.contains("]]>")) return false;
                parts.add(seg);
                isCdata.add(false);
            }
            int end = raw.indexOf("]]>", start + 9);
            if (end < 0) return false; // Unterminated CDATA: fail closed.
            parts.add(raw.substring(start, end + 3));
            isCdata.add(true);
            idx = end + 3;
        }
        return true;
    }

    @Nullable
    private static String formatSqlTextWithCdata(@NotNull String raw, @NotNull String contentIndent,
                                                 @NotNull String closingIndent,
                                                 boolean hasPrevTag, boolean hasNextTag) {
        if (!raw.contains("<![CDATA[") && !raw.contains("]]>")) {
            return formatSqlText(raw, contentIndent, closingIndent, hasPrevTag, hasNextTag);
        }
        // Split around <![CDATA[...]]> blocks so CDATA content stays byte-for-byte intact
        // while surrounding plain SQL segments are cleanly indented and formatted.
        List<String> parts = new ArrayList<>();
        List<Boolean> isCdata = new ArrayList<>();
        if (!splitAroundCdata(raw, parts, isCdata)) {
            return null;
        }

        StringBuilder out = new StringBuilder(raw.length() + 32);
        boolean anyNonBlank = false;
        for (int p = 0; p < parts.size(); p++) {
            String part = parts.get(p);
            if (isCdata.get(p)) {
                out.append('\n').append(contentIndent).append(part);
                anyNonBlank = true;
            } else if (!part.isBlank()) {
                String body = formatSqlCore(part, contentIndent);
                if (body == null) return null;
                out.append('\n').append(body);
                anyNonBlank = true;
            }
        }
        if (!anyNonBlank) return null;
        out.append('\n').append(hasNextTag ? contentIndent : closingIndent);
        return out.toString();
    }

    private static boolean hasAdjacentSiblingTag(XmlTagChild[] children, int idx, int step) {
        for (int j = idx + step; j >= 0 && j < children.length; j += step) {
            XmlTagChild c = children[j];
            if (c instanceof XmlTag) return true;
            if (c instanceof XmlText && !c.getText().isBlank()) return false;
        }
        return false;
    }

    @Nullable
    static String formatSqlText(@NotNull String raw, @NotNull String contentIndent, @NotNull String closingIndent,
                                boolean hasPrevTag, boolean hasNextTag) {
        String formattedCore = formatSqlCore(raw, contentIndent);
        if (formattedCore == null) return null;
        String prefix = "\n";
        String suffix = hasNextTag ? "\n" + contentIndent : "\n" + closingIndent;
        return prefix + formattedCore + suffix;
    }

    @Nullable
    private static String formatSqlCore(@NotNull String raw, @NotNull String contentIndent) {
        List<Token> tokens = tokenize(raw);
        if (tokens == null) return null; // Unbalanced quotes/comments/placeholders: fail closed.

        // Strip leading/trailing whitespace tokens.
        int start = 0;
        int end = tokens.size();
        while (start < end && tokens.get(start).kind == TokenKind.WHITESPACE) start++;
        while (end > start && tokens.get(end - 1).kind == TokenKind.WHITESPACE) end--;
        if (start >= end) return null;

        List<Token> core = tokens.subList(start, end);
        StringBuilder body = new StringBuilder(raw.length() + 32);
        int parenDepth = 0;
        boolean atLineStart = true;

        int i = 0;
        while (i < core.size()) {
            Token tok = core.get(i);
            if (tok.kind == TokenKind.WHITESPACE) {
                if (!atLineStart && body.length() > 0 && body.charAt(body.length() - 1) != ' ') {
                    body.append(' ');
                }
                i++;
                continue;
            }

            if (tok.kind == TokenKind.LINE_COMMENT) {
                trimTrailingSpace(body);
                if (!atLineStart) {
                    body.append(' ');
                } else {
                    body.append(contentIndent);
                }
                body.append(tok.text.trim()).append('\n');
                atLineStart = true;
                i++;
                continue;
            }

            // Check multi-word or single-word SQL clause breaks at top level (parenDepth == 0).
            if (parenDepth == 0 && tok.kind == TokenKind.WORD) {
                int clauseTokens = matchClause(core, i);
                if (clauseTokens > 0) {
                    if (!atLineStart) {
                        trimTrailingSpace(body);
                        body.append('\n');
                        atLineStart = true;
                    }
                    body.append(contentIndent);
                    int appended = 0;
                    while (appended < clauseTokens && i < core.size()) {
                        Token ct = core.get(i++);
                        if (ct.kind == TokenKind.WHITESPACE) continue;
                        if (appended > 0) body.append(' ');
                        body.append(ct.text);
                        appended++;
                    }
                    atLineStart = false;
                    continue;
                }
            }

            boolean lineStartedHere = atLineStart;
            if (atLineStart) {
                body.append(contentIndent);
                atLineStart = false;
            }

            if (tok.kind == TokenKind.PUNCT) {
                String p = tok.text;
                if (!lineStartedHere && (",".equals(p) || ")".equals(p) || ".".equals(p) || ";".equals(p))) {
                    trimTrailingSpace(body);
                }
                body.append(p);
                if ("(".equals(p)) {
                    parenDepth++;
                } else if (")".equals(p)) {
                    if (parenDepth > 0) parenDepth--;
                }
            } else {
                if (body.length() > 0 && body.charAt(body.length() - 1) == ',') {
                    body.append(' ');
                }
                body.append(tok.text);
            }
            i++;
        }

        trimTrailingSpace(body);
        while (body.length() > 0 && body.charAt(body.length() - 1) == '\n') {
            body.setLength(body.length() - 1);
        }
        return body.toString();
    }

    private static int matchClause(@NotNull List<Token> tokens, int startIndex) {
        for (String[] pattern : MULTI_WORD_CLAUSES) {
            if (matchesWords(tokens, startIndex, pattern)) {
                return pattern.length;
            }
        }
        Token first = tokens.get(startIndex);
        if (first.kind == TokenKind.WORD && SINGLE_WORD_CLAUSES.contains(first.text.toUpperCase(Locale.ROOT))) {
            return 1;
        }
        return 0;
    }

    private static boolean matchesWords(@NotNull List<Token> tokens, int startIndex, @NotNull String[] words) {
        int idx = startIndex;
        for (String expected : words) {
            while (idx < tokens.size() && tokens.get(idx).kind == TokenKind.WHITESPACE) idx++;
            if (idx >= tokens.size()) return false;
            Token t = tokens.get(idx);
            if (t.kind != TokenKind.WORD || !expected.equalsIgnoreCase(t.text)) return false;
            idx++;
        }
        return true;
    }

    /**
     * Tokenizes SQL text preserving literals, placeholders, XML entities, and comments atomically.
     * Returns {@code null} if quotes, block comments, XML-escaped quotes, or {@code #{...}}/${...}
     * placeholders are unbalanced or ambiguous.
     */
    @Nullable
    private static List<Token> tokenize(@NotNull String sql) {
        // Fail closed on XML-escaped quotes (&apos;/&quot;) since quote boundaries would be ambiguous.
        if (sql.contains("&apos;") || sql.contains("&quot;")) {
            return null;
        }
        List<Token> out = new ArrayList<>();
        int n = sql.length();
        int i = 0;
        while (i < n) {
            char c = sql.charAt(i);
            if (Character.isWhitespace(c)) {
                int j = i + 1;
                while (j < n && Character.isWhitespace(sql.charAt(j))) j++;
                out.add(new Token(TokenKind.WHITESPACE, sql.substring(i, j)));
                i = j;
                continue;
            }
            if ((c == '#' || c == '$') && i + 1 < n && sql.charAt(i + 1) == '{') {
                int j = i + 2;
                int depth = 1;
                boolean inStr = false;
                char quote = 0;
                while (j < n && depth > 0) {
                    char ch = sql.charAt(j);
                    if (inStr) {
                        if (ch == '\\' && j + 1 < n) {
                            j += 2;
                            continue;
                        }
                        if (ch == quote) inStr = false;
                    } else if (ch == '\'' || ch == '"') {
                        inStr = true;
                        quote = ch;
                    } else if (ch == '{') {
                        depth++;
                    } else if (ch == '}') {
                        depth--;
                    }
                    j++;
                }
                if (depth != 0 || inStr) return null;
                out.add(new Token(TokenKind.PLACEHOLDER, sql.substring(i, j)));
                i = j;
                continue;
            }
            if (c == '\'' || c == '"' || c == '`') {
                int j = i + 1;
                boolean closed = false;
                while (j < n) {
                    char ch = sql.charAt(j);
                    if (ch == c) {
                        if (j + 1 < n && sql.charAt(j + 1) == c) {
                            j += 2;
                            continue;
                        }
                        j++;
                        closed = true;
                        break;
                    }
                    if (ch == '\\' && j + 1 < n && c != '`') {
                        j += 2;
                        continue;
                    }
                    j++;
                }
                if (!closed) return null;
                out.add(new Token(TokenKind.LITERAL, sql.substring(i, j)));
                i = j;
                continue;
            }
            if (c == '-' && i + 1 < n && sql.charAt(i + 1) == '-') {
                int j = i + 2;
                while (j < n && sql.charAt(j) != '\n') j++;
                out.add(new Token(TokenKind.LINE_COMMENT, sql.substring(i, j)));
                i = j;
                continue;
            }
            if (c == '/' && i + 1 < n && sql.charAt(i + 1) == '*') {
                int j = i + 2;
                boolean closed = false;
                while (j + 1 < n) {
                    if (sql.charAt(j) == '*' && sql.charAt(j + 1) == '/') {
                        j += 2;
                        closed = true;
                        break;
                    }
                    j++;
                }
                if (!closed) return null;
                out.add(new Token(TokenKind.BLOCK_COMMENT, sql.substring(i, j)));
                i = j;
                continue;
            }
            if (c == '&') {
                int semi = sql.indexOf(';', i + 1);
                if (semi > i + 1 && semi - i <= 12 && isXmlEntityBody(sql, i + 1, semi)) {
                    out.add(new Token(TokenKind.ENTITY, sql.substring(i, semi + 1)));
                    i = semi + 1;
                    continue;
                }
            }
            if (Character.isLetter(c) || c == '_') {
                int j = i + 1;
                while (j < n && (Character.isLetterOrDigit(sql.charAt(j)) || sql.charAt(j) == '_')) j++;
                out.add(new Token(TokenKind.WORD, sql.substring(i, j)));
                i = j;
                continue;
            }
            if (Character.isDigit(c)) {
                int j = i + 1;
                while (j < n && (Character.isDigit(sql.charAt(j)) || sql.charAt(j) == '.')) j++;
                out.add(new Token(TokenKind.LITERAL, sql.substring(i, j)));
                i = j;
                continue;
            }
            out.add(new Token(TokenKind.PUNCT, String.valueOf(c)));
            i++;
        }
        return out;
    }

    private static String stripAllWhitespace(@NotNull String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!Character.isWhitespace(c)) sb.append(c);
        }
        return sb.toString();
    }

    private static boolean isXmlEntityBody(@NotNull String s, int start, int end) {
        for (int i = start; i < end; i++) {
            char c = s.charAt(i);
            if (!(Character.isLetterOrDigit(c) || c == '#')) return false;
        }
        return true;
    }

    private static boolean isBlankXmlText(@NotNull PsiElement element) {
        return element instanceof XmlText && element.getText().isBlank();
    }

    private static void trimTrailingSpace(@NotNull StringBuilder sb) {
        while (sb.length() > 0 && sb.charAt(sb.length() - 1) == ' ') {
            sb.setLength(sb.length() - 1);
        }
    }

    private static String repeat(@NotNull String s, int count) {
        StringBuilder sb = new StringBuilder(s.length() * count);
        for (int i = 0; i < count; i++) sb.append(s);
        return sb.toString();
    }

    private static List<Edit> deduplicateNonOverlapping(@NotNull List<Edit> sortedDesc) {
        List<Edit> result = new ArrayList<>(sortedDesc.size());
        int lastStart = Integer.MAX_VALUE;
        for (Edit edit : sortedDesc) {
            if (edit.end <= lastStart && edit.start <= edit.end) {
                result.add(edit);
                lastStart = edit.start;
            }
        }
        return result;
    }
}
