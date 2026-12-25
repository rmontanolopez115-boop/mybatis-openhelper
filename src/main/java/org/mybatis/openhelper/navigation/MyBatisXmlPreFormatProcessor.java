package org.mybatis.openhelper.navigation;

import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.lang.ASTNode;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.impl.source.codeStyle.PreFormatProcessor;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlDocument;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;

/**
 * Captures a read-only pre-format snapshot of SQL {@code XmlText} nodes inside valid MyBatis
 * {@code <mapper>} XML files before IntelliJ's built-in XML formatter runs, so
 * {@link MyBatisXmlPostFormatProcessor} can preserve consecutive spaces inside SQL quotes,
 * comments, placeholders, and unsafe/unparseable SQL fragments verbatim.
 */
public final class MyBatisXmlPreFormatProcessor implements PreFormatProcessor {
    @Override
    public @NotNull TextRange process(@NotNull ASTNode element, @NotNull TextRange range) {
        PsiElement psi = element.getPsi();
        if (psi == null || !psi.isValid()) return range;
        PsiFile file = psi.getContainingFile();
        if (!(file instanceof XmlFile) || file.getFileType() != XmlFileType.INSTANCE) {
            return range;
        }
        XmlDocument xmlDoc = ((XmlFile) file).getDocument();
        XmlTag root = xmlDoc != null ? xmlDoc.getRootTag() : null;
        if (PsiTreeUtil.hasErrorElements(file)) {
            // Syntax-broken mapper: statement/text boundaries are unreliable, so SQL whitespace cannot be
            // protected selectively. Remember the exact original text so the post processor can abandon
            // the (platform) formatting result instead of risking silently collapsed SQL spaces.
            boolean mapperLike = MapperStatements.isMapper(root) || file.getText().contains("<mapper");
            file.putUserData(MyBatisXmlFormatter.BROKEN_FILE_ORIGINAL_TEXT_KEY, mapperLike ? file.getText() : null);
            return range;
        }
        file.putUserData(MyBatisXmlFormatter.BROKEN_FILE_ORIGINAL_TEXT_KEY, null);
        if (!MapperStatements.isMapper(root)) {
            return range;
        }
        MyBatisXmlFormatter.PreFormatSnapshot snapshot = MyBatisXmlFormatter.captureSnapshot(root, range);
        if (!snapshot.isEmpty()) {
            MyBatisXmlFormatter.PreFormatSnapshot previous =
                    file.getUserData(MyBatisXmlFormatter.PRE_FORMAT_SNAPSHOT_KEY);
            file.putUserData(MyBatisXmlFormatter.PRE_FORMAT_SNAPSHOT_KEY, snapshot.mergedWith(previous));
        }
        return range;
    }

    @Override
    public boolean changesWhitespacesOnly() {
        return true;
    }
}
