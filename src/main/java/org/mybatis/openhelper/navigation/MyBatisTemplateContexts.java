package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.template.TemplateActionContext;
import com.intellij.codeInsight.template.TemplateContextType;
import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.tree.IElementType;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.*;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

/**
 * Live Template context types scoped strictly to MyBatis {@code <mapper>} XML files.
 */
public final class MyBatisTemplateContexts {
    private MyBatisTemplateContexts() {}

    public static final class SqlContext extends TemplateContextType {
        public static final String ID = "MYBATIS_XML_SQL";

        public SqlContext() {
            super(ID, "MyBatis XML SQL");
        }

        @Override
        public boolean isInContext(@NotNull TemplateActionContext templateActionContext) {
            return isInsideSqlTag(templateActionContext.getFile(), templateActionContext.getStartOffset());
        }
    }

    public static final class ResultMapContext extends TemplateContextType {
        public static final String ID = "MYBATIS_XML_RESULT_MAP";

        public ResultMapContext() {
            super(ID, "MyBatis XML ResultMap");
        }

        @Override
        public boolean isInContext(@NotNull TemplateActionContext templateActionContext) {
            return isInsideResultMapContainer(templateActionContext.getFile(), templateActionContext.getStartOffset());
        }
    }

    static boolean isInsideSqlTag(@NotNull PsiFile file, int offset) {
        XmlTag enclosing = validContentTag(file, offset);
        if (enclosing == null) return false;
        XmlTag mapper = XmlIdReferences.mapperRoot(enclosing, false);
        if (mapper == null) return false;
        XmlTag top = topLevelMapperChild(enclosing, mapper);
        return top != null && (MapperStatements.isStatement(top) || "sql".equals(top.getName()));
    }

    static boolean isInsideResultMapContainer(@NotNull PsiFile file, int offset) {
        XmlTag enclosing = validContentTag(file, offset);
        if (enclosing == null) return false;
        return ResultMapModel.isContainerTag(enclosing);
    }

    static boolean isInsideCdata(@Nullable PsiElement element) {
        PsiElement cur = element;
        while (cur != null && !(cur instanceof XmlTag)) {
            if (cur.getNode() != null) {
                IElementType type = cur.getNode().getElementType();
                if (type == XmlElementType.XML_CDATA
                        || type == XmlTokenType.XML_CDATA_START
                        || type == XmlTokenType.XML_CDATA_END) {
                    return true;
                }
            }
            cur = cur.getParent();
        }
        return false;
    }

    @Nullable
    private static XmlTag validContentTag(@NotNull PsiFile file, int offset) {
        if (!(file instanceof XmlFile) || file.getFileType() != XmlFileType.INSTANCE) return null;
        int len = file.getTextLength();
        if (len == 0) return null;
        int probe = Math.max(0, Math.min(offset, len - 1));
        PsiElement element = file.findElementAt(probe);
        if (element == null && offset > 0) {
            element = file.findElementAt(offset - 1);
        }
        if (element == null) return null;
        if (PsiTreeUtil.getParentOfType(element, XmlAttribute.class, false) != null) return null;
        if (PsiTreeUtil.getParentOfType(element, XmlComment.class, false) != null) return null;
        if (isInsideCdata(element)) return null;
        if (element instanceof XmlToken) {
            IElementType tt = ((XmlToken) element).getTokenType();
            if (tt == XmlTokenType.XML_START_TAG_START
                    || tt == XmlTokenType.XML_TAG_NAME
                    || tt == XmlTokenType.XML_END_TAG_START
                    || tt == XmlTokenType.XML_NAME
                    || tt == XmlTokenType.XML_EQ
                    || tt == XmlTokenType.XML_ATTRIBUTE_VALUE_TOKEN) {
                // Allow right before closing tag '</select>' when caret sits at the '<' of end tag.
                if (tt != XmlTokenType.XML_END_TAG_START || offset != element.getTextRange().getStartOffset()) {
                    return null;
                }
            }
        }
        return PsiTreeUtil.getParentOfType(element, XmlTag.class, false);
    }

    @Nullable
    private static XmlTag topLevelMapperChild(@NotNull XmlTag tag, @NotNull XmlTag mapper) {
        XmlTag cur = tag;
        while (cur != null && cur != mapper) {
            if (cur.getParentTag() == mapper) return cur;
            cur = cur.getParentTag();
        }
        return null;
    }
}
