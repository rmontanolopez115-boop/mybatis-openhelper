package org.mybatis.openhelper.navigation;

import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.util.TextRange;
import com.intellij.patterns.PlatformPatterns;
import com.intellij.psi.*;
import com.intellij.psi.xml.*;
import com.intellij.util.ProcessingContext;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;

public final class ParameterReferences extends PsiReferenceContributor {
    static final class BindingReference extends PsiReferenceBase.Immediate<PsiElement> {
        BindingReference(PsiElement element, TextRange range, PsiElement target) {
            super(element, range, true, target);
        }
    }

    static final class PolyBindingReference extends PsiPolyVariantReferenceBase<PsiElement> {
        private final List<PsiElement> targets;

        PolyBindingReference(PsiElement element, TextRange range, List<PsiElement> targets) {
            super(element, range, true);
            this.targets = targets;
        }

        @Override
        public ResolveResult @NotNull [] multiResolve(boolean incompleteCode) {
            ResolveResult[] results = new ResolveResult[targets.size()];
            for (int i = 0; i < targets.size(); i++) {
                results[i] = new PsiElementResolveResult(targets.get(i));
            }
            return results;
        }
    }

    @Override
    public void registerReferenceProviders(@NotNull PsiReferenceRegistrar registrar) {
        PsiReferenceProvider provider = new PsiReferenceProvider() {
            @Override
            public PsiReference @NotNull [] getReferencesByElement(@NotNull PsiElement element, @NotNull ProcessingContext context) {
                if (DumbService.isDumb(element.getProject())) return PsiReference.EMPTY_ARRAY;
                if (element instanceof PsiLiteralExpression) {
                    if (ParameterRenameProcessor.method(element) == null) return PsiReference.EMPTY_ARRAY;
                    return new PsiReference[]{PsiReferenceBase.createSelfReference(element,
                            ElementManipulators.getValueTextRange(element), element)};
                }
                List<PsiReference> refs = new ArrayList<>();
                if (XmlSqlTextSupport.isSqlDataToken(element)) {
                    XmlText xmlText = XmlSqlTextSupport.enclosingXmlText(element);
                    if (xmlText != null) {
                        addXmlTextReferences(refs, (XmlToken) element, xmlText);
                    }
                } else if (element instanceof XmlAttributeValue && element.getParent() instanceof XmlAttribute) {
                    XmlAttribute a = (XmlAttribute) element.getParent();
                    XmlAttributeValue val = (XmlAttributeValue) element;
                    if (ParameterModel.isOgnlAttribute(a)) {
                        addAttributeOgnlReferences(refs, val);
                    } else if (SqlIncludeSupport.isIncludePropertyValueAttribute(a)) {
                        addIncludePropertyValueReferences(refs, val);
                    } else if (KeyPropertySupport.isKeyPropertyAttribute(a)) {
                        KeyPropertySupport.addReferences(refs, a, val);
                    } else if (ParameterModel.isLocalAliasAttribute(a)) {
                        addLocalAliasSelfReference(refs, val);
                    }
                }
                return refs.toArray(PsiReference.EMPTY_ARRAY);
            }
        };
        registrar.registerReferenceProvider(PlatformPatterns.psiElement(PsiLiteralExpression.class), provider);
        registrar.registerReferenceProvider(PlatformPatterns.psiElement(XmlToken.class), provider);
        registrar.registerReferenceProvider(PlatformPatterns.psiElement(XmlAttributeValue.class), provider);
    }

    private static void addXmlTextReferences(List<PsiReference> refs, XmlToken token, XmlText text) {
        String rawText = text.getText();
        boolean hasHash = rawText.contains("#{");
        boolean hasDollar = rawText.contains("${");
        if (!hasHash && !hasDollar) return;

        ParameterModel.Scope scope = ParameterModel.scopeAt(token);
        if (scope == null || scope.models.isEmpty() || scope.hasUntrustedCaller) return;

        int tokenStart = XmlSqlTextSupport.startOffsetInXmlText(token, text);
        int tokenEnd = tokenStart + token.getTextLength();

        XmlSqlTextSupport.ChunkList chunkList = XmlSqlTextSupport.parseChunks(text);
        for (XmlSqlTextSupport.Chunk chunk : chunkList.chunks) {
            if (chunk.rawEndInXmlText <= tokenStart || chunk.rawStartInXmlText >= tokenEnd) continue;
            String sql = chunk.decoded.text;

            if (hasHash && sql.contains("#{")) {
                Matcher matcher = ParameterModel.PLACEHOLDER.matcher(sql);
                while (matcher.find()) {
                    if (chunk.decoded.hasEncodedChar(matcher.start(1), matcher.end(1))) continue;
                    OgnlParser.DecodedText subDecoded = XmlSqlTextSupport.sliceDecoded(
                            chunk.decoded, matcher.start(1), matcher.end(1));
                    OgnlParser.PathRef path = OgnlParser.parsePlaceholderPath(subDecoded);
                    if (path != null) {
                        addPathReferences(refs, token, scope, path, false, chunk.rawStartInXmlText, tokenStart, tokenEnd);
                    }
                }
            }

            if (hasDollar && sql.contains("${")) {
                for (ParameterModel.SqlExpr expr : ParameterModel.scanSqlExpressions(sql)) {
                    if (!expr.dollar || !expr.closed) continue;
                    int rawContentStart = chunk.rawStartInXmlText + chunk.decoded.rawStart(expr.contentStart);
                    int rawContentEnd = chunk.rawStartInXmlText + chunk.decoded.rawEnd(expr.contentEnd);
                    if (rawContentEnd <= tokenStart || rawContentStart >= tokenEnd) continue;

                    String inner = sql.substring(expr.contentStart, expr.contentEnd);
                    if (handleIncludePropertyReference(refs, token, scope, chunk, expr, inner,
                            rawContentStart, rawContentEnd, tokenStart, tokenEnd)) {
                        continue;
                    }
                    OgnlParser.DecodedText subDecoded = XmlSqlTextSupport.sliceDecoded(
                            chunk.decoded, expr.contentStart, expr.contentEnd);
                    OgnlParser.ParseResult parsed = OgnlParser.parse(subDecoded);
                    for (OgnlParser.PathRef path : parsed.paths) {
                        addPathReferences(refs, token, scope, path, true, chunk.rawStartInXmlText, tokenStart, tokenEnd);
                    }
                }
            }
        }
    }

    private static boolean handleIncludePropertyReference(List<PsiReference> refs, XmlToken token,
                                                          ParameterModel.Scope scope,
                                                          XmlSqlTextSupport.Chunk chunk,
                                                          ParameterModel.SqlExpr expr, String inner,
                                                          int rawContentStart, int rawContentEnd,
                                                          int tokenStart, int tokenEnd) {
        boolean anyProp = false;
        boolean allProp = true;
        Set<PsiElement> targets = new LinkedHashSet<>();
        for (ParameterModel model : scope.models) {
            ParameterModel.IncludeProp prop = model.includeProperties.get(inner);
            if (prop != null && prop.declaration != null) {
                anyProp = true;
                targets.add(prop.declaration);
            } else {
                allProp = false;
            }
        }
        if (!anyProp) return false;
        if (allProp && !targets.isEmpty()
                && !chunk.decoded.hasEncodedChar(expr.contentStart, expr.contentEnd)
                && rawContentStart >= tokenStart && rawContentEnd <= tokenEnd) {
            emitReference(refs, token, new TextRange(rawContentStart - tokenStart, rawContentEnd - tokenStart), targets);
        }
        return true;
    }

    private static void addIncludePropertyValueReferences(List<PsiReference> refs, XmlAttributeValue value) {
        XmlAttribute attr = (XmlAttribute) value.getParent();
        XmlTag propertyTag = attr.getParent();
        XmlTag includeTag = propertyTag == null ? null : propertyTag.getParentTag();
        if (includeTag == null) return;
        ParameterModel.Scope scope = ParameterModel.scopeAtIncludeSite(includeTag);
        if (scope == null || scope.models.isEmpty() || scope.hasUntrustedCaller) return;
        TextRange valueRange = ElementManipulators.getValueTextRange(value);
        if (valueRange.isEmpty()) return;
        String rawInner = valueRange.substring(value.getText());
        OgnlParser.DecodedText decoded = OgnlParser.decodeXml(rawInner);
        String text = decoded.text;
        for (int i = 0; i + 2 < text.length(); i++) {
            if (text.charAt(i) != '$' || text.charAt(i + 1) != '{') continue;
            if (i > 0 && text.charAt(i - 1) == '\\') continue;
            int close = text.indexOf('}', i + 2);
            if (close < 0) break;
            String key = text.substring(i + 2, close);
            if (key.matches("[a-zA-Z_][a-zA-Z_0-9.-]*")
                    && !decoded.hasEncodedChar(i + 2, close)) {
                boolean allHave = true;
                Set<PsiElement> targets = new LinkedHashSet<>();
                for (ParameterModel model : scope.models) {
                    ParameterModel.IncludeProp prop = model.includeProperties.get(key);
                    if (prop == null || prop.declaration == null) {
                        allHave = false;
                        break;
                    }
                    targets.add(prop.declaration);
                }
                if (allHave && !targets.isEmpty()) {
                    int rawStart = valueRange.getStartOffset() + decoded.rawStart(i + 2);
                    int rawEnd = valueRange.getStartOffset() + decoded.rawEnd(close);
                    emitReference(refs, value, new TextRange(rawStart, rawEnd), targets);
                }
            }
            i = close;
        }
    }

    private static void addAttributeOgnlReferences(List<PsiReference> refs, XmlAttributeValue value) {
        ParameterModel.Scope scope = ParameterModel.scopeAt(value);
        if (scope == null || scope.models.isEmpty() || scope.hasUntrustedCaller) return;
        TextRange valueRange = ElementManipulators.getValueTextRange(value);
        if (valueRange.isEmpty()) return;
        String rawInner = valueRange.substring(value.getText());
        OgnlParser.ParseResult parsed = OgnlParser.parseAttribute(rawInner);
        for (OgnlParser.PathRef path : parsed.paths) {
            addPathReferences(refs, value, scope, path, true, valueRange.getStartOffset(), 0, Integer.MAX_VALUE);
        }
    }

    private static void addLocalAliasSelfReference(List<PsiReference> refs, XmlAttributeValue value) {
        if (!ParameterRenameProcessor.isLocalAliasDeclaration(value)) return;
        TextRange valueRange = ElementManipulators.getValueTextRange(value);
        if (valueRange.isEmpty()) return;
        refs.add(PsiReferenceBase.createSelfReference(value, valueRange, value));
    }

    private static void addPathReferences(List<PsiReference> refs, PsiElement element, ParameterModel.Scope scope,
                                          OgnlParser.PathRef path, boolean ognl,
                                          int exprBaseOffset, int clipStart, int clipEnd) {
        List<List<ParameterModel.ResolvedSegment>> perModel = new ArrayList<>(scope.models.size());
        for (ParameterModel model : scope.models) {
            perModel.add(model.resolvePath(path, ognl));
        }
        for (int segIdx = 0; segIdx < path.segments.size(); segIdx++) {
            OgnlParser.Segment seg = path.segments.get(segIdx);
            Set<PsiElement> targets = new LinkedHashSet<>();
            boolean allResolved = true;
            boolean allHaveTarget = !seg.indexed;
            for (List<ParameterModel.ResolvedSegment> resolved : perModel) {
                if (segIdx >= resolved.size()) {
                    allResolved = false;
                    break;
                }
                ParameterModel.Binding b = resolved.get(segIdx).binding;
                if (b == null) {
                    allResolved = false;
                    break;
                }
                if (b.target == null) {
                    allHaveTarget = false;
                } else {
                    targets.add(b.target);
                }
            }
            if (!allResolved) break;
            if (!allHaveTarget || targets.isEmpty()) continue;
            int segStart = exprBaseOffset + seg.rawStart;
            int segEnd = exprBaseOffset + seg.rawEnd;
            if (segStart >= clipStart && segEnd <= clipEnd) {
                TextRange range = new TextRange(segStart - clipStart, segEnd - clipStart);
                emitReference(refs, element, range, targets);
            }
        }
    }

    private static void emitReference(List<PsiReference> refs, PsiElement element, TextRange range,
                                      Set<PsiElement> targets) {
        if (targets.size() == 1) {
            refs.add(new BindingReference(element, range, targets.iterator().next()));
        } else {
            refs.add(new PolyBindingReference(element, range, new ArrayList<>(targets)));
        }
    }
}
