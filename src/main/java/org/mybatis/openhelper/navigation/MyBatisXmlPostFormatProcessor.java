package org.mybatis.openhelper.navigation;

import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.codeStyle.CodeStyleSettings;
import com.intellij.psi.codeStyle.CommonCodeStyleSettings;
import com.intellij.psi.impl.source.codeStyle.PostFormatProcessor;
import com.intellij.psi.xml.XmlDocument;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.mybatis.openhelper.settings.MyBatisSettingsState;

import java.util.List;

/**
 * Integrates MyBatis mapper XML formatting into IntelliJ's Reformat Code pipeline.
 * Strictly scoped to valid MyBatis {@code <mapper>} XML files; leaves all other XML files untouched.
 */
public final class MyBatisXmlPostFormatProcessor implements PostFormatProcessor {
    @Override
    public @NotNull PsiElement processElement(@NotNull PsiElement source, @NotNull CodeStyleSettings settings) {
        PsiFile file = source.getContainingFile();
        if (!(file instanceof XmlFile)) return source;
        TextRange range = source.getTextRange();
        if (range == null) return source;
        processText(file, range, settings);
        return source;
    }

    @Override
    public @NotNull TextRange processText(@NotNull PsiFile source, @NotNull TextRange rangeToReformat,
                                          @NotNull CodeStyleSettings settings) {
        MyBatisXmlFormatter.PreFormatSnapshot snapshot = source.getUserData(MyBatisXmlFormatter.PRE_FORMAT_SNAPSHOT_KEY);
        source.putUserData(MyBatisXmlFormatter.PRE_FORMAT_SNAPSHOT_KEY, null);
        String brokenOriginal = source.getUserData(MyBatisXmlFormatter.BROKEN_FILE_ORIGINAL_TEXT_KEY);
        source.putUserData(MyBatisXmlFormatter.BROKEN_FILE_ORIGINAL_TEXT_KEY, null);
        if (brokenOriginal != null) {
            return restoreBrokenFile(source, brokenOriginal, rangeToReformat);
        }

        if (!(source instanceof XmlFile) || source.getFileType() != XmlFileType.INSTANCE) {
            return rangeToReformat;
        }
        XmlDocument xmlDoc = ((XmlFile) source).getDocument();
        XmlTag root = xmlDoc != null ? xmlDoc.getRootTag() : null;
        if (!MapperStatements.isMapper(root)) {
            return rangeToReformat;
        }

        Project project = source.getProject();
        PsiDocumentManager docManager = PsiDocumentManager.getInstance(project);
        Document document = docManager.getDocument(source);
        if (document == null || !document.isWritable()) {
            return rangeToReformat;
        }

        docManager.doPostponedOperationsAndUnblockDocument(document);
        if (!docManager.isCommitted(document)) {
            docManager.commitDocument(document);
        }

        xmlDoc = ((XmlFile) source).getDocument();
        root = xmlDoc != null ? xmlDoc.getRootTag() : null;
        if (!MapperStatements.isMapper(root)) {
            return rangeToReformat;
        }

        String indentUnit = resolveIndentUnit(source, settings);
        boolean formatSql = MyBatisSettingsState.getInstance().formatSqlInMapperXml;
        List<MyBatisXmlFormatter.Edit> edits = MyBatisXmlFormatter.collectEdits(
                root, rangeToReformat, indentUnit, formatSql, snapshot);
        if (edits.isEmpty()) {
            return rangeToReformat;
        }

        int delta = 0;
        for (MyBatisXmlFormatter.Edit edit : edits) {
            if (edit.start >= 0 && edit.end <= document.getTextLength() && edit.start <= edit.end) {
                document.replaceString(edit.start, edit.end, edit.replacement);
                delta += edit.replacement.length() - (edit.end - edit.start);
            }
        }
        docManager.commitDocument(document);

        int newEnd = Math.max(rangeToReformat.getStartOffset(),
                Math.min(document.getTextLength(), rangeToReformat.getEndOffset() + delta));
        return TextRange.create(rangeToReformat.getStartOffset(), newEnd);
    }

    /** Syntax-broken mapper: discard whatever whitespace changes the platform formatter made. */
    private static @NotNull TextRange restoreBrokenFile(@NotNull PsiFile source, @NotNull String original,
                                                        @NotNull TextRange range) {
        PsiDocumentManager docManager = PsiDocumentManager.getInstance(source.getProject());
        Document document = docManager.getDocument(source);
        if (document == null || !document.isWritable()) return range;
        docManager.doPostponedOperationsAndUnblockDocument(document);
        if (!document.getText().equals(original)) {
            document.replaceString(0, document.getTextLength(), original);
            docManager.commitDocument(document);
        }
        int end = Math.min(range.getEndOffset(), document.getTextLength());
        return TextRange.create(Math.min(range.getStartOffset(), end), end);
    }

    private static String resolveIndentUnit(@NotNull PsiFile file, @NotNull CodeStyleSettings settings) {
        CommonCodeStyleSettings.IndentOptions indentOptions = settings.getIndentOptionsByFile(file);
        if (indentOptions.USE_TAB_CHARACTER) {
            return "\t";
        }
        int size = indentOptions.INDENT_SIZE > 0 ? indentOptions.INDENT_SIZE : 4;
        return " ".repeat(size);
    }
}
