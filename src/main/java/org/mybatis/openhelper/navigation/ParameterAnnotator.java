package org.mybatis.openhelper.navigation;

import com.intellij.lang.annotation.AnnotationHolder;
import com.intellij.lang.annotation.Annotator;
import com.intellij.lang.annotation.HighlightSeverity;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.ElementManipulators;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiType;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlText;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;

public final class ParameterAnnotator implements Annotator {
    @Override
    public void annotate(@NotNull PsiElement element, @NotNull AnnotationHolder holder) {
        if (DumbService.isDumb(element.getProject())) return;

        if (element instanceof XmlText) {
            annotateXmlText((XmlText) element, holder);
        } else if (element instanceof XmlAttributeValue && element.getParent() instanceof XmlAttribute) {
            XmlAttribute attr = (XmlAttribute) element.getParent();
            if (ParameterModel.isOgnlAttribute(attr)) {
                annotateOgnlAttribute((XmlAttributeValue) element, holder);
            } else if (KeyPropertySupport.isKeyPropertyAttribute(attr)) {
                KeyPropertySupport.annotate(attr, (XmlAttributeValue) element, holder);
            }
        }
    }

    private static void annotateXmlText(XmlText element, AnnotationHolder holder) {
        String text = element.getText();
        boolean hasHash = text.contains("#{");
        boolean hasDollar = text.contains("${");
        if (!hasHash && !hasDollar) return;

        XmlSqlTextSupport.ChunkList chunkList = XmlSqlTextSupport.parseChunks(element);
        if (chunkList.malformed || chunkList.hasSplitBoundary) return;

        ParameterModel.Scope scope = ParameterModel.scopeAt(element);
        if (scope == null || !scope.allCallersKnown()) return;

        int xmlTextStart = element.getTextRange().getStartOffset();

        for (XmlSqlTextSupport.Chunk chunk : chunkList.chunks) {
            String sql = chunk.decoded.text;
            int chunkBase = xmlTextStart + chunk.rawStartInXmlText;

            if (hasHash && sql.contains("#{")) {
                Matcher matcher = ParameterModel.PLACEHOLDER.matcher(sql);
                while (matcher.find()) {
                    OgnlParser.DecodedText subDecoded = XmlSqlTextSupport.sliceDecoded(
                            chunk.decoded, matcher.start(1), matcher.end(1));
                    OgnlParser.PathRef path = OgnlParser.parsePlaceholderPath(subDecoded);
                    if (path != null) {
                        checkPath(scope, path, false, chunkBase, holder);
                    }
                }
            }

            if (hasDollar && sql.contains("${")) {
                for (ParameterModel.SqlExpr expr : ParameterModel.scanSqlExpressions(sql)) {
                    if (!expr.dollar || !expr.closed) continue;
                    String inner = sql.substring(expr.contentStart, expr.contentEnd);
                    if (isIncludePropertyInAnyModel(scope, inner)) continue;
                    OgnlParser.DecodedText subDecoded = XmlSqlTextSupport.sliceDecoded(
                            chunk.decoded, expr.contentStart, expr.contentEnd);
                    OgnlParser.ParseResult parsed = OgnlParser.parse(subDecoded);
                    if (!parsed.valid) continue;
                    for (OgnlParser.PathRef path : parsed.paths) {
                        checkPath(scope, path, true, chunkBase, holder);
                    }
                }
            }
        }
    }

    private static boolean isIncludePropertyInAnyModel(ParameterModel.Scope scope, String key) {
        for (ParameterModel model : scope.models) {
            if (model.includeProperties.containsKey(key)) return true;
        }
        return false;
    }

    private static void annotateOgnlAttribute(XmlAttributeValue value, AnnotationHolder holder) {
        ParameterModel.Scope scope = ParameterModel.scopeAt(value);
        if (scope == null || !scope.allCallersKnown()) return;
        TextRange valueRange = ElementManipulators.getValueTextRange(value);
        if (valueRange.isEmpty()) return;
        String rawInner = valueRange.substring(value.getText());
        if (rawInner.isBlank()) return;
        OgnlParser.ParseResult parsed = OgnlParser.parseAttribute(rawInner);
        if (!parsed.valid) return;
        int baseOffset = value.getTextRange().getStartOffset() + valueRange.getStartOffset();
        for (OgnlParser.PathRef path : parsed.paths) {
            checkPath(scope, path, true, baseOffset, holder);
        }
    }

    private static void checkPath(ParameterModel.Scope scope, OgnlParser.PathRef path,
                                  boolean ognl, int baseOffset, AnnotationHolder holder) {
        if (path == null || path.segments.isEmpty()) return;
        List<List<ParameterModel.ResolvedSegment>> perModel = new ArrayList<>(scope.models.size());
        for (ParameterModel model : scope.models) {
            List<ParameterModel.ResolvedSegment> resolved = model.resolvePath(path, ognl);
            if (resolved.isEmpty()) return;
            perModel.add(resolved);
        }

        // Segment 0 (root): warn only when EVERY call site is fullyNamed and NO call site binds or conditionally binds it.
        OgnlParser.Segment rootSeg = path.segments.get(0);
        String root = rootSeg.name;
        boolean anyBound = false;
        boolean allBound = true;
        boolean allFullyNamed = true;
        boolean anyConditional = false;
        for (int i = 0; i < scope.models.size(); i++) {
            ParameterModel model = scope.models.get(i);
            ParameterModel.ResolvedSegment first = perModel.get(i).get(0);
            if (first.binding != null) {
                anyBound = true;
            } else {
                allBound = false;
            }
            if (!model.fullyNamed) allFullyNamed = false;
            if (model.conditionalBinds.contains(root)) anyConditional = true;
        }
        if (!anyBound) {
            if (allFullyNamed && !ParameterModel.reserved(root) && !anyConditional) {
                holder.newAnnotation(HighlightSeverity.WEAK_WARNING, "No explicit MyBatis parameter named '" + root + "'")
                        .range(rootSeg.range(baseOffset)).create();
            }
            return;
        }
        if (!allBound) {
            // Bound in some call sites of a shared fragment and absent in others: stay conservatively silent.
            return;
        }

        // Deeper segments: warn only when EVERY call site reaches a checkable bean owner and NONE resolves the property.
        for (int idx = 1; idx < path.segments.size(); idx++) {
            boolean allReached = true;
            boolean anyResolved = false;
            boolean allResolved = true;
            boolean allCheckable = true;
            PsiType firstOwner = null;
            for (List<ParameterModel.ResolvedSegment> resolved : perModel) {
                if (idx >= resolved.size()) {
                    allReached = false;
                    break;
                }
                ParameterModel.ResolvedSegment seg = resolved.get(idx);
                if (seg.binding != null) {
                    anyResolved = true;
                } else {
                    allResolved = false;
                }
                if (seg.segment.methodCall || seg.segment.indexed || !seg.checkableOwner || seg.ownerType == null) {
                    allCheckable = false;
                }
                if (firstOwner == null) firstOwner = seg.ownerType;
            }
            if (!allReached) return;
            if (!anyResolved) {
                if (allCheckable && firstOwner != null) {
                    OgnlParser.Segment seg = path.segments.get(idx);
                    PsiClass ownerClass = PsiUtil.resolveClassInType(firstOwner);
                    String ownerName = ownerClass != null && ownerClass.getQualifiedName() != null
                            ? ownerClass.getQualifiedName() : firstOwner.getPresentableText();
                    holder.newAnnotation(HighlightSeverity.WEAK_WARNING,
                                    "Unknown MyBatis property '" + seg.name + "' in " + ownerName)
                            .range(seg.range(baseOffset)).create();
                }
                return;
            }
            if (!allResolved) {
                return;
            }
        }
    }
}
