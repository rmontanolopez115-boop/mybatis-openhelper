package org.mybatis.openhelper.navigation;

import com.intellij.lang.ASTNode;
import com.intellij.psi.PsiElement;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlElementType;
import com.intellij.psi.xml.XmlText;
import com.intellij.psi.xml.XmlToken;
import com.intellij.psi.xml.XmlTokenType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * Decomposes {@link XmlText} into plain-text and {@code <![CDATA[...]]>} chunks with exact
 * raw offset tracking, supporting entity decoding outside CDATA and literal scanning inside CDATA.
 */
final class XmlSqlTextSupport {
    static final class Chunk {
        final boolean cdata;
        final int rawStartInXmlText;
        final int rawEndInXmlText;
        final String rawText;
        final OgnlParser.DecodedText decoded;

        Chunk(boolean cdata, int rawStartInXmlText, int rawEndInXmlText, String rawText,
              OgnlParser.DecodedText decoded) {
            this.cdata = cdata;
            this.rawStartInXmlText = rawStartInXmlText;
            this.rawEndInXmlText = rawEndInXmlText;
            this.rawText = rawText;
            this.decoded = decoded;
        }
    }

    static final class ChunkList {
        final List<Chunk> chunks;
        final boolean malformed;
        final boolean hasSplitBoundary;
        final boolean hasUnrecognizedEntity;

        ChunkList(List<Chunk> chunks, boolean malformed, boolean hasSplitBoundary, boolean hasUnrecognizedEntity) {
            this.chunks = chunks;
            this.malformed = malformed;
            this.hasSplitBoundary = hasSplitBoundary;
            this.hasUnrecognizedEntity = hasUnrecognizedEntity;
        }

        boolean isCleanForEdits() {
            return !malformed && !hasSplitBoundary && !hasUnrecognizedEntity;
        }

        @Nullable
        Chunk chunkAtXmlTextOffset(int relOffset) {
            for (Chunk chunk : chunks) {
                if (relOffset >= chunk.rawStartInXmlText && relOffset <= chunk.rawEndInXmlText) {
                    return chunk;
                }
            }
            return null;
        }
    }

    private XmlSqlTextSupport() {}

    static boolean isSqlDataToken(@Nullable PsiElement element) {
        if (!(element instanceof XmlToken)) return false;
        XmlToken token = (XmlToken) element;
        if (token.getTokenType() != XmlTokenType.XML_DATA_CHARACTERS) return false;
        PsiElement parent = token.getParent();
        if (parent instanceof XmlText) return true;
        return parent != null && parent.getNode() != null
                && parent.getNode().getElementType() == XmlElementType.XML_CDATA
                && parent.getParent() instanceof XmlText;
    }

    @Nullable
    static XmlText enclosingXmlText(@Nullable PsiElement element) {
        if (element instanceof XmlText) return (XmlText) element;
        if (element == null) return null;
        PsiElement parent = element.getParent();
        if (parent instanceof XmlText) return (XmlText) parent;
        if (parent != null && parent.getNode() != null
                && parent.getNode().getElementType() == XmlElementType.XML_CDATA
                && parent.getParent() instanceof XmlText) {
            return (XmlText) parent.getParent();
        }
        return null;
    }

    static int startOffsetInXmlText(@NotNull PsiElement token, @NotNull XmlText xmlText) {
        return token.getTextRange().getStartOffset() - xmlText.getTextRange().getStartOffset();
    }

    @NotNull
    static ChunkList parseChunks(@NotNull XmlText xmlText) {
        List<Chunk> chunks = new ArrayList<>();
        boolean malformed = PsiTreeUtil.hasErrorElements(xmlText);
        int textStart = xmlText.getTextRange().getStartOffset();

        StringBuilder plainBuf = new StringBuilder();
        int plainStart = -1;
        int plainEnd = -1;

        for (PsiElement child = xmlText.getFirstChild(); child != null; child = child.getNextSibling()) {
            ASTNode node = child.getNode();
            if (node != null && node.getElementType() == XmlElementType.XML_CDATA) {
                if (plainStart >= 0) {
                    String raw = plainBuf.toString();
                    chunks.add(new Chunk(false, plainStart, plainEnd, raw, OgnlParser.decodeXml(raw)));
                    plainBuf.setLength(0);
                    plainStart = -1;
                    plainEnd = -1;
                }
                boolean hasStart = false;
                boolean hasEnd = false;
                int bodyStart = -1;
                int bodyEnd = -1;
                StringBuilder cdataBody = new StringBuilder();
                for (PsiElement c = child.getFirstChild(); c != null; c = c.getNextSibling()) {
                    ASTNode cn = c.getNode();
                    if (cn == null) continue;
                    if (cn.getElementType() == XmlTokenType.XML_CDATA_START) {
                        hasStart = true;
                        bodyStart = c.getTextRange().getEndOffset() - textStart;
                        bodyEnd = bodyStart;
                    } else if (cn.getElementType() == XmlTokenType.XML_CDATA_END) {
                        hasEnd = true;
                    } else if (cn.getElementType() == XmlTokenType.XML_DATA_CHARACTERS
                            || cn.getElementType() == XmlTokenType.XML_WHITE_SPACE) {
                        int s = c.getTextRange().getStartOffset() - textStart;
                        int e = c.getTextRange().getEndOffset() - textStart;
                        if (bodyStart < 0) bodyStart = s;
                        bodyEnd = e;
                        cdataBody.append(c.getText());
                    } else {
                        malformed = true;
                    }
                }
                if (!hasStart || !hasEnd || bodyStart < 0) {
                    malformed = true;
                } else {
                    String rawBody = cdataBody.toString();
                    chunks.add(new Chunk(true, bodyStart, bodyEnd, rawBody, OgnlParser.rawIdentity(rawBody)));
                }
            } else {
                int s = child.getTextRange().getStartOffset() - textStart;
                int e = child.getTextRange().getEndOffset() - textStart;
                if (plainStart < 0) plainStart = s;
                plainEnd = e;
                plainBuf.append(child.getText());
            }
        }
        if (plainStart >= 0) {
            String raw = plainBuf.toString();
            chunks.add(new Chunk(false, plainStart, plainEnd, raw, OgnlParser.decodeXml(raw)));
        }

        // Detect expressions split across CDATA boundaries, e.g. #<![CDATA[{user.id}]]> or #{us<![CDATA[er.id]]>}.
        boolean hasSplitBoundary = false;
        StringBuilder reconstructed = new StringBuilder();
        for (int i = 0; i < chunks.size(); i++) {
            Chunk cur = chunks.get(i);
            reconstructed.append(cur.decoded.text);
            if (i + 1 < chunks.size()) {
                String a = cur.decoded.text;
                String b = chunks.get(i + 1).decoded.text;
                if (!a.isEmpty() && !b.isEmpty()) {
                    char last = a.charAt(a.length() - 1);
                    char first = b.charAt(0);
                    if ((last == '#' || last == '$') && first == '{') {
                        hasSplitBoundary = true;
                    }
                }
            }
        }
        boolean hasUnrecognizedEntity = !reconstructed.toString().equals(xmlText.getValue());
        return new ChunkList(chunks, malformed, hasSplitBoundary, hasUnrecognizedEntity);
    }

    /**
     * Slices a {@link OgnlParser.DecodedText} from {@code decStart} to {@code decEnd} (decoded indices),
     * preserving raw offsets relative to the chunk start.
     */
    @NotNull
    static OgnlParser.DecodedText sliceDecoded(@NotNull OgnlParser.DecodedText base, int decStart, int decEnd) {
        if (decStart < 0 || decEnd < decStart || decEnd > base.text.length()) {
            return OgnlParser.rawIdentity("");
        }
        String sub = base.text.substring(decStart, decEnd);
        int[] starts = Arrays.copyOfRange(base.rawStarts, decStart, decEnd);
        int[] ends = Arrays.copyOfRange(base.rawEnds, decStart, decEnd);
        return new OgnlParser.DecodedText(sub, starts, ends);
    }
}
