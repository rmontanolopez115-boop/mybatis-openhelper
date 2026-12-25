package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.intention.PsiElementBaseIntentionAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.SelectionModel;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlTag;
import com.intellij.psi.xml.XmlText;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Safely wraps plain SQL text (or the current selection within a single {@link XmlText})
 * inside a MyBatis statement or {@code <sql>} fragment in {@code <![CDATA[...]]>}.
 * Refuses existing CDATA sections, tag-crossing selections, and text containing {@code ]]>}.
 */
public final class WrapWithCdataIntention extends PsiElementBaseIntentionAction {
    public static final String TEXT = "Wrap SQL in MyBatis CDATA";

    @Override
    public @NotNull String getFamilyName() {
        return TEXT;
    }

    @Override
    public @NotNull String getText() {
        return TEXT;
    }

    @Override
    public boolean isAvailable(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (DumbService.isDumb(project) || editor == null) return false;
        return resolveTargetRange(editor, element) != null;
    }

    @Override
    public void invoke(@NotNull Project project, Editor editor, @NotNull PsiElement element) {
        if (editor == null) return;
        TextRange range = resolveTargetRange(editor, element);
        if (range == null) return;
        Document document = editor.getDocument();
        String raw = document.getText(range);
        if (raw.contains("]]>")) return;
        String decoded = decodeBasicXmlEntities(raw);
        if (decoded.contains("]]>")) return;
        document.replaceString(range.getStartOffset(), range.getEndOffset(), "<![CDATA[" + decoded + "]]>");
        PsiDocumentManager.getInstance(project).commitDocument(document);
    }

    @Nullable
    private static TextRange resolveTargetRange(@NotNull Editor editor, @NotNull PsiElement element) {
        PsiFile file = element.getContainingFile();
        if (file == null || !element.getManager().isInProject(element)) return null;
        if (!MyBatisTemplateContexts.isInsideSqlTag(file, element.getTextOffset())) return null;
        if (MyBatisTemplateContexts.isInsideCdata(element)) return null;

        XmlTag tag = PsiTreeUtil.getParentOfType(element, XmlTag.class, false);
        if (tag == null || PsiTreeUtil.hasErrorElements(tag)) return null;

        SelectionModel selection = editor.getSelectionModel();
        if (selection.hasSelection()) {
            int start = selection.getSelectionStart();
            int end = selection.getSelectionEnd();
            if (start >= end) return null;
            PsiElement startEl = file.findElementAt(start);
            PsiElement endEl = file.findElementAt(end - 1);
            if (startEl == null || endEl == null) return null;
            if (MyBatisTemplateContexts.isInsideCdata(startEl) || MyBatisTemplateContexts.isInsideCdata(endEl)) {
                return null;
            }
            XmlText startText = PsiTreeUtil.getParentOfType(startEl, XmlText.class, false);
            XmlText endText = PsiTreeUtil.getParentOfType(endEl, XmlText.class, false);
            if (startText == null || startText != endText) return null;
            if (containsCdataNode(startText)) return null;

            String selected = editor.getDocument().getText(TextRange.create(start, end));
            if (selected.isBlank() || selected.contains("]]>") || decodeBasicXmlEntities(selected).contains("]]>")) {
                return null;
            }
            return TextRange.create(start, end);
        }

        XmlText xmlText = PsiTreeUtil.getParentOfType(element, XmlText.class, false);
        if (xmlText == null || containsCdataNode(xmlText)) return null;
        TextRange textRange = xmlText.getTextRange();
        String text = xmlText.getText();
        int s = 0;
        int e = text.length();
        while (s < e && Character.isWhitespace(text.charAt(s))) s++;
        while (e > s && Character.isWhitespace(text.charAt(e - 1))) e--;
        if (s >= e) return null;
        String trimmed = text.substring(s, e);
        if (trimmed.contains("]]>") || decodeBasicXmlEntities(trimmed).contains("]]>")) return null;
        return TextRange.create(textRange.getStartOffset() + s, textRange.getStartOffset() + e);
    }

    private static boolean containsCdataNode(@NotNull XmlText xmlText) {
        return xmlText.getText().contains("<![CDATA[");
    }

    static String decodeBasicXmlEntities(@NotNull String raw) {
        return raw.replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&amp;", "&");
    }
}
