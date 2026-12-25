package org.mybatis.openhelper.sql;

import com.intellij.lang.documentation.AbstractDocumentationProvider;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.navigation.MapperXmlSupport;

import java.util.List;
import java.util.Objects;

/**
 * Quick Documentation provider showing:
 * <ul>
 *   <li>Expanded dynamic SQL preview and analysis notes on MyBatis statements, {@code <sql>} fragments, and {@code <include>}</li>
 *   <li>Local DDL table/column details when inspecting resolved {@link LocalSchemaModel.SchemaNavigationElement} targets</li>
 * </ul>
 */
public final class MyBatisSqlDocumentationProvider extends AbstractDocumentationProvider {
    @Override
    public @Nullable PsiElement getCustomDocumentationElement(@NotNull Editor editor,
                                                              @NotNull PsiFile file,
                                                              @Nullable PsiElement contextElement,
                                                              int targetOffset) {
        if (contextElement == null) return null;
        XmlTag tag = PsiTreeUtil.getParentOfType(contextElement, XmlTag.class, false);
        if (MapperXmlSupport.isMapperTag(tag)) {
            if ("include".equals(tag.getName()) && MapperXmlSupport.mapperRoot(tag, true) != null) {
                return tag;
            }
            if ((MapperXmlSupport.isStatement(tag) || "sql".equals(tag.getName()))
                    && MapperXmlSupport.isMapper(tag.getParentTag())) {
                // Only hijack quick doc when cursor is on the statement tag header/id attribute, not inside SQL identifiers
                XmlAttributeValue attrVal = PsiTreeUtil.getParentOfType(contextElement, XmlAttributeValue.class, false);
                if (attrVal != null && attrVal.getParent() instanceof XmlAttribute
                        && "id".equals(((XmlAttribute) attrVal.getParent()).getName())) {
                    return tag;
                }
                int offset = contextElement.getTextRange().getStartOffset();
                int headerEnd = tag.getTextRange().getStartOffset() + tag.getName().length() + 2;
                if (offset <= headerEnd) {
                    return tag;
                }
            }
        }
        return null;
    }

    @Override
    public @Nullable String generateDoc(PsiElement element, @Nullable PsiElement originalElement) {
        if (element instanceof LocalSchemaModel.SchemaNavigationElement) {
            return renderSchemaElementDoc((LocalSchemaModel.SchemaNavigationElement) element);
        }

        XmlTag targetTag = resolveSqlTargetTag(element);
        if (targetTag == null) return null;

        DynamicSqlExpander.ExpandedSql expanded = DynamicSqlExpander.expand(targetTag);
        SqlAnalyzer.AnalysisResult analysis = SqlAnalyzer.analyze(expanded);
        List<String> notes = MyBatisSqlPreviewIntention.collectNotes(targetTag, expanded, analysis);

        StringBuilder html = new StringBuilder();
        html.append("<div class='definition'><pre>");
        html.append("<b>MyBatis &lt;").append(StringUtil.escapeXmlEntities(targetTag.getName())).append("&gt;");
        String id = targetTag.getAttributeValue("id");
        if (id != null && !id.isBlank()) {
            html.append(" id=&quot;").append(StringUtil.escapeXmlEntities(id)).append("&quot;");
        }
        html.append("</b></pre></div>");

        html.append("<div class='content'>");
        html.append("<p><b>Expanded SQL Preview:</b></p>");
        html.append("<pre>").append(StringUtil.escapeXmlEntities(expanded.formatPreview())).append("</pre>");

        if (!analysis.tableRefs.isEmpty()) {
            html.append("<p><b>Tables:</b> ");
            for (int i = 0; i < analysis.tableRefs.size(); i++) {
                if (i > 0) html.append(", ");
                html.append("<code>").append(StringUtil.escapeXmlEntities(analysis.tableRefs.get(i).qualifiedOrSimpleName())).append("</code>");
            }
            html.append("</p>");
        }

        if (!notes.isEmpty()) {
            html.append("<p><b>Static Analysis:</b></p><ul>");
            for (String note : notes) {
                html.append("<li>").append(StringUtil.escapeXmlEntities(note)).append("</li>");
            }
            html.append("</ul>");
        }
        html.append("</div>");
        return html.toString();
    }

    @Nullable
    private static XmlTag resolveSqlTargetTag(@Nullable PsiElement element) {
        if (element instanceof XmlTag) {
            XmlTag tag = (XmlTag) element;
            if (!MapperXmlSupport.isMapperTag(tag)) return null;
            if ("include".equals(tag.getName())) {
                String refid = tag.getAttributeValue("refid");
                if (refid == null || refid.isBlank()) return null;
                List<XmlAttributeValue> targets = MapperXmlSupport.resolveIdTargets(tag, "sql", refid.trim());
                return targets.size() == 1 ? MapperXmlSupport.tagOf(targets.get(0)) : null;
            }
            if ((MapperXmlSupport.isStatement(tag) || "sql".equals(tag.getName()))
                    && MapperXmlSupport.isMapper(tag.getParentTag())) {
                return tag;
            }
        } else if (element instanceof XmlAttributeValue) {
            XmlTag tag = MapperXmlSupport.tagOf((XmlAttributeValue) element);
            if (MapperXmlSupport.isMapperTag(tag) && "sql".equals(tag.getName())
                    && MapperXmlSupport.isMapper(tag.getParentTag())) {
                return tag;
            }
        }
        return null;
    }

    @Nullable
    private static String renderSchemaElementDoc(@NotNull LocalSchemaModel.SchemaNavigationElement nav) {
        LocalSchemaModel.LocalSchema schema = LocalSchemaIndex.getSchema(nav.getProject());
        LocalSchemaModel.SchemaTable table = schema.findTable(nav.getName());
        if (table != null && matchesAnyLocation(table.allLocations, nav)) {
            StringBuilder html = new StringBuilder();
            html.append("<div class='definition'><pre><b>Local DDL Table: ")
                    .append(StringUtil.escapeXmlEntities(table.name)).append("</b></pre></div>");
            html.append("<div class='content'><ul>");
            for (LocalSchemaModel.SchemaColumn col : table.allColumns()) {
                html.append("<li><code>").append(StringUtil.escapeXmlEntities(col.name)).append("</code>");
                if (!col.typeName.isEmpty()) {
                    html.append(" : ").append(StringUtil.escapeXmlEntities(col.typeName));
                }
                if (col.primaryKey) html.append(" <b>PK</b>");
                if (col.notNull) html.append(" NOT NULL");
                html.append("</li>");
            }
            html.append("</ul></div>");
            return html.toString();
        }

        LocalSchemaModel.SchemaView view = schema.findViewAt(nav.getLocation());
        if (view != null) {
            StringBuilder html = new StringBuilder();
            html.append("<div class='definition'><pre><b>Local DDL View: ")
                    .append(StringUtil.escapeXmlEntities(view.name)).append("</b></pre></div>");
            SqlScopeResolver.ViewOutput viewOut = view.duplicateDefinition
                    ? SqlScopeResolver.ViewOutput.UNANALYZABLE
                    : SqlScopeResolver.resolveViewOutput(view, schema);
            html.append("<div class='content'>");
            if (viewOut.analyzable && !viewOut.orderedColumns.isEmpty()) {
                html.append("<ul>");
                for (SqlScopeResolver.ResolvedColumn col : viewOut.orderedColumns) {
                    html.append("<li><code>").append(StringUtil.escapeXmlEntities(col.exposedName)).append("</code>");
                    String typeInfo = col.presentableType(true);
                    if (!typeInfo.isEmpty()) {
                        html.append(" : ").append(StringUtil.escapeXmlEntities(typeInfo));
                    }
                    html.append("</li>");
                }
                html.append("</ul>");
            }
            html.append("</div>");
            return html.toString();
        }

        // Column lookup across tables by matching location file and range
        for (LocalSchemaModel.SchemaTable t : schema.allTables()) {
            LocalSchemaModel.SchemaColumn col = t.findColumn(nav.getName());
            if (col != null && matchesLocation(col.location, nav)) {
                StringBuilder html = new StringBuilder();
                html.append("<div class='definition'><pre><b>Local DDL Column: ")
                        .append(StringUtil.escapeXmlEntities(t.name)).append(".")
                        .append(StringUtil.escapeXmlEntities(col.name)).append("</b></pre></div>");
                html.append("<div class='content'><p>Type: <code>")
                        .append(StringUtil.escapeXmlEntities(col.typeName)).append("</code>");
                if (col.primaryKey) html.append(" | <b>PRIMARY KEY</b>");
                if (col.notNull) html.append(" | NOT NULL");
                if (col.hasDefault) html.append(" | HAS DEFAULT");
                if (col.autoGenerated) html.append(" | AUTO");
                html.append("</p>");
                if (col.comment != null && !col.comment.isBlank()) {
                    html.append("<p>").append(StringUtil.escapeXmlEntities(col.comment)).append("</p>");
                }
                html.append("</div>");
                return html.toString();
            }
        }
        return null;
    }

    private static boolean matchesLocation(@Nullable LocalSchemaModel.Location loc,
                                           @NotNull LocalSchemaModel.SchemaNavigationElement nav) {
        if (loc == null) return false;
        LocalSchemaModel.Location navLoc = nav.getLocation();
        return Objects.equals(loc.file, navLoc.file) && loc.range.equals(navLoc.range);
    }

    private static boolean matchesAnyLocation(@NotNull List<LocalSchemaModel.Location> locs,
                                              @NotNull LocalSchemaModel.SchemaNavigationElement nav) {
        for (LocalSchemaModel.Location loc : locs) {
            if (matchesLocation(loc, nav)) return true;
        }
        return false;
    }
}
