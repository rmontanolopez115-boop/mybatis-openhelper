package org.mybatis.openhelper.navigation;

import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.*;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.*;

import java.util.*;
import java.util.regex.Matcher;

/** Fail closed if any known statement or included fragment needs an expression or binding we cannot model. */
final class ParameterEdits {
    private ParameterEdits() {}

    /**
     * Preflight check for {@link AddParamIntention}: proves that adding {@code @Param} with {@code addedNames}
     * preserves all existing bindings across static and statically verified dynamic SQL (including clean static
     * {@code <include>} fragments). Rejects uncertain/implicit names, {@code _parameter}, {@code argN},
     * unmodeled OGNL, CDATA/encoded SQL text, dynamic/ambiguous/cyclic/property includes, and local collisions.
     */
    static boolean safeForAddParam(PsiMethod method, ParameterModel baseModel, Set<String> addedNames) {
        if (method == null || baseModel == null || addedNames == null || addedNames.isEmpty()) return false;
        Project project = method.getProject();
        if (SqlIncludeSupport.hasUncommittedProjectXmlOrJava(project)) return false;
        if (hasMyBatisMethodAnnotation(method)) return false;

        List<XmlAttributeValue> ids = MapperIndex.targets(method);
        if (ids.isEmpty()) return false;
        for (XmlAttributeValue id : ids) {
            if (!MapperStatements.methods(id).equals(Collections.singleton(method))) return false;
            XmlTag statement = PsiTreeUtil.getParentOfType(id, XmlTag.class);
            if (statement == null
                    || statement.getAttribute("lang") != null
                    || PsiTreeUtil.hasErrorElements(statement)) {
                return false;
            }
            XmlAttribute keyProp = statement.getAttribute("keyProperty");
            if (keyProp != null && !KeyPropertySupport.safeForAddParam(keyProp, baseModel, addedNames)) {
                return false;
            }
            ParameterModel working = baseModel.copy();
            if (!checkContainerNodesForAddParam(statement, method, baseModel, working, addedNames, project, new HashSet<>(), 0, false)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Preflight check for statically safe {@code @Param} alias rename across all mapped statements
     * and any exclusively-called, statically verified {@code <include>} fragments.
     */
    static boolean safe(PsiMethod method, ParameterModel model, String destination) {
        if (destination == null) {
            return safeForAddParam(method, model, Collections.emptySet());
        }
        if (!method.isWritable()) return false;
        if (SqlIncludeSupport.hasUncommittedProjectXmlOrJava(method.getProject())) return false;
        if (hasMyBatisMethodAnnotation(method)) return false;

        List<XmlAttributeValue> ids = MapperIndex.targets(method);
        if (ids.isEmpty()) return false;
        Set<XmlTag> validatedSqls = new HashSet<>();
        for (XmlAttributeValue id : ids) {
            if (!MapperStatements.methods(id).equals(Collections.singleton(method))) return false;
            XmlTag statement = PsiTreeUtil.getParentOfType(id, XmlTag.class);
            if (statement == null || !statement.isWritable()
                    || statement.getAttribute("lang") != null
                    || PsiTreeUtil.hasErrorElements(statement)) {
                return false;
            }
            XmlAttribute keyProp = statement.getAttribute("keyProperty");
            if (keyProp != null && !KeyPropertySupport.safeForParamRename(keyProp, model, destination)) {
                return false;
            }
            if (!checkContainerForParamRename(statement, method, model, destination, Collections.emptyMap(),
                    validatedSqls, new HashSet<>(), 0)) {
                return false;
            }
        }
        return true;
    }

    private static boolean hasMyBatisMethodAnnotation(PsiMethod method) {
        for (PsiAnnotation a : method.getAnnotations()) {
            String q = a.getQualifiedName();
            if (q == null || q.startsWith("org.apache.ibatis.annotations.")) return true;
        }
        return false;
    }

    private static boolean checkContainerNodesForAddParam(XmlTag container, PsiMethod method, ParameterModel baseModel,
                                                          ParameterModel currentScope,
                                                          Set<String> addedNames, Project project,
                                                          Set<String> visitedSqlKeys, int depth,
                                                          boolean inDynamicTag) {
        if (depth > SqlIncludeSupport.MAX_INCLUDE_DEPTH) return false;
        for (PsiElement child = container.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof XmlText) {
                if (!checkXmlTextForAddParam((XmlText) child, currentScope, inDynamicTag)) return false;
            } else if (child instanceof XmlTag) {
                XmlTag tag = (XmlTag) child;
                if (!MapperStatements.isMapperTag(tag)) return false;
                if (SqlIncludeSupport.isIncludeTag(tag)) {
                    SqlIncludeSupport.StaticInclude staticInc = SqlIncludeSupport.resolveStaticInclude(tag);
                    if (staticInc == null || PsiTreeUtil.hasErrorElements(staticInc.targetSql)) return false;
                    XmlTag targetSql = staticInc.targetSql;
                    Map<String, ParameterModel.IncludeProp> nextProps = SqlIncludeSupport.overlayProperties(
                            currentScope.includeProperties, staticInc.properties);
                    if (nextProps == null) return false;
                    if (!staticInc.properties.isEmpty()
                            && !SqlIncludeSupport.propertiesUsedInSubtree(targetSql,
                            new LinkedHashSet<>(staticInc.properties.keySet()), nextProps)) {
                        return false;
                    }
                    SqlIncludeSupport.FragmentCallAnalysis callers = SqlIncludeSupport.analyzeFragmentCallers(targetSql);
                    if (callers.exclusiveMethod() != method) return false;
                    String key = SqlIncludeSupport.sqlKey(targetSql);
                    if (key == null || !visitedSqlKeys.add(key)) return false;
                    ParameterModel fragmentScope = currentScope.copy();
                    fragmentScope.includeProperties.clear();
                    fragmentScope.includeProperties.putAll(nextProps);
                    boolean ok = checkContainerNodesForAddParam(targetSql, method, baseModel, fragmentScope,
                            addedNames, project, visitedSqlKeys, depth + 1, inDynamicTag);
                    visitedSqlKeys.remove(key);
                    if (!ok) return false;
                    // Top-level <bind> declarations in an included fragment are visible to following siblings.
                    currentScope.roots.clear();
                    currentScope.roots.putAll(fragmentScope.roots);
                } else if (KeyPropertySupport.isSelectKeyTag(tag)) {
                    XmlAttribute kpAttr = tag.getAttribute("keyProperty");
                    if (kpAttr == null || !KeyPropertySupport.safeForAddParam(kpAttr, baseModel, addedNames)) {
                        return false;
                    }
                    for (XmlAttribute attr : tag.getAttributes()) {
                        if (!"keyProperty".equals(attr.getName())
                                && (attr.getText().contains("#{") || attr.getText().contains("${"))) {
                            return false;
                        }
                    }
                    if (!checkContainerNodesForAddParam(tag, method, baseModel, currentScope.copy(), addedNames, project, visitedSqlKeys, depth, true)) {
                        return false;
                    }
                } else if (ParameterModel.DYNAMIC.contains(tag.getName())) {
                    if (!checkDynamicTagForAddParam(tag, method, baseModel, currentScope, addedNames, project, visitedSqlKeys, depth)) {
                        return false;
                    }
                } else {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean checkDynamicTagForAddParam(XmlTag tag, PsiMethod method, ParameterModel baseModel,
                                                      ParameterModel currentScope,
                                                      Set<String> addedNames, Project project,
                                                      Set<String> visitedSqlKeys, int depth) {
        String tagName = tag.getName();
        if ("foreach".equals(tagName)) {
            if (tag.getAttribute("collection") == null || tag.getAttribute("collection").getValueElement() == null) {
                return false;
            }
            String item = tag.getAttributeValue("item");
            String index = tag.getAttributeValue("index");
            if (Objects.equals(item, index)) return false;
            if (item != null && (!item.matches(ParameterModel.NAME) || addedNames.contains(item))) return false;
            if (index != null && (!index.matches(ParameterModel.NAME) || addedNames.contains(index))) return false;
        } else if ("bind".equals(tagName)) {
            XmlAttribute nameAttr = tag.getAttribute("name");
            XmlAttribute valAttr = tag.getAttribute("value");
            if (nameAttr == null || nameAttr.getValueElement() == null
                    || valAttr == null || valAttr.getValueElement() == null
                    || tag.getSubTags().length > 0) {
                return false;
            }
            String bindName = nameAttr.getValue();
            if (bindName == null || ParameterModel.reserved(bindName) || addedNames.contains(bindName)) return false;
        } else if ("if".equals(tagName) || "when".equals(tagName)) {
            if (tag.getAttribute("test") == null || tag.getAttribute("test").getValueElement() == null) return false;
        }

        for (XmlAttribute attr : tag.getAttributes()) {
            if (ParameterModel.isOgnlAttribute(attr)) {
                XmlAttributeValue val = attr.getValueElement();
                if (val == null || !checkOgnlAttributeForAddParam(val, currentScope)) return false;
            } else if (!isSafeNonOgnlAttribute(attr, currentScope.includeProperties)) {
                return false;
            }
        }

        if ("bind".equals(tagName)) {
            ParameterModel.applyBind(currentScope, tag, project);
            return true;
        }
        if ("foreach".equals(tagName)) {
            ParameterModel loopScope = currentScope.copy();
            if (!ParameterModel.applyForeachLocals(loopScope, tag, project)) return false;
            return checkContainerNodesForAddParam(tag, method, baseModel, loopScope, addedNames, project, visitedSqlKeys, depth, true);
        }
        ParameterModel branchScope = currentScope.copy();
        return checkContainerNodesForAddParam(tag, method, baseModel, branchScope, addedNames, project, visitedSqlKeys, depth, true);
    }

    private static boolean isSafeNonOgnlAttribute(XmlAttribute attr, Map<String, ParameterModel.IncludeProp> activeProps) {
        String text = attr.getText();
        if (text.contains("#{")) return false;
        if (!text.contains("${")) return true;
        if (ParameterModel.isLocalAliasAttribute(attr)) return false;
        String val = attr.getValue();
        if (val == null) return false;
        return SqlIncludeSupport.resolveStaticPropertyValue(val, activeProps) != null;
    }

    private static boolean checkOgnlAttributeForAddParam(XmlAttributeValue value, ParameterModel scope) {
        TextRange valueRange = ElementManipulators.getValueTextRange(value);
        if (valueRange.isEmpty()) return false;
        String rawInner = valueRange.substring(value.getText());
        if (rawInner.contains("${") || rawInner.contains("#{")) return false;
        OgnlParser.ParseResult parsed = OgnlParser.parseAttribute(rawInner);
        if (!parsed.valid || !parsed.renameSafe) return false;
        for (OgnlParser.PathRef path : parsed.paths) {
            if (!isSafeAddParamRoot(scope, path.root().name)) return false;
        }
        return true;
    }

    private static boolean checkXmlTextForAddParam(XmlText text, ParameterModel scope, boolean inDynamicTag) {
        XmlSqlTextSupport.ChunkList chunkList = XmlSqlTextSupport.parseChunks(text);
        if (!chunkList.isCleanForEdits()) return false;
        for (XmlSqlTextSupport.Chunk chunk : chunkList.chunks) {
            String sql = chunk.decoded.text;
            boolean hasExpr = sql.contains("#{") || sql.contains("${");
            if (!hasExpr) continue;
            if (chunk.cdata && inDynamicTag) return false;
            List<ParameterModel.SqlExpr> exprs = ParameterModel.scanSqlExpressions(sql);
            for (ParameterModel.SqlExpr expr : exprs) {
                if (!expr.closed) return false;
                if (!expr.dollar) {
                    if (chunk.decoded.hasEncodedChar(expr.openStart, expr.closeEnd)) return false;
                    String slice = sql.substring(expr.openStart, expr.closeEnd);
                    Matcher m = ParameterModel.PLACEHOLDER.matcher(slice);
                    if (!m.matches()) return false;
                    String root = ParameterModel.placeholderRoot(m.group(1));
                    if (!isSafeAddParamRoot(scope, root)) return false;
                } else {
                    String inner = sql.substring(expr.contentStart, expr.contentEnd);
                    if (scope.includeProperties.containsKey(inner)) {
                        if (chunk.decoded.hasEncodedChar(expr.openStart, expr.closeEnd)) return false;
                        continue;
                    }
                    OgnlParser.DecodedText subDecoded = XmlSqlTextSupport.sliceDecoded(
                            chunk.decoded, expr.contentStart, expr.contentEnd);
                    OgnlParser.ParseResult parsed = OgnlParser.parse(subDecoded);
                    if (!parsed.valid || !parsed.renameSafe) return false;
                    for (OgnlParser.PathRef path : parsed.paths) {
                        if (!isSafeAddParamRoot(scope, path.root().name)) return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean isSafeAddParamRoot(ParameterModel scope, String root) {
        // _databaseId is independent of parameters; _parameter exposes ParamMap keys and must fail closed.
        if ("_databaseId".equals(root)) return true;
        return scope.roots.containsKey(root);
    }

    private static boolean checkContainerForParamRename(XmlTag container, PsiMethod method, ParameterModel model,
                                                        String destination,
                                                        Map<String, ParameterModel.IncludeProp> activeProps,
                                                        Set<XmlTag> validatedSqls, Set<String> stack, int depth) {
        if (depth > SqlIncludeSupport.MAX_INCLUDE_DEPTH) return false;
        for (PsiElement child = container.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof XmlText) {
                if (!checkXmlTextForParamRename((XmlText) child)) return false;
            } else if (child instanceof XmlTag) {
                XmlTag tag = (XmlTag) child;
                if (!MapperStatements.isMapperTag(tag)) return false;
                if (SqlIncludeSupport.isIncludeTag(tag)) {
                    SqlIncludeSupport.StaticInclude staticInc = SqlIncludeSupport.resolveStaticInclude(tag);
                    if (staticInc == null || !staticInc.targetSql.isWritable()
                            || PsiTreeUtil.hasErrorElements(staticInc.targetSql)) {
                        return false;
                    }
                    Map<String, ParameterModel.IncludeProp> nextProps = SqlIncludeSupport.overlayProperties(
                            activeProps, staticInc.properties);
                    if (nextProps == null || nextProps.containsKey(destination)) {
                        return false;
                    }
                    XmlTag targetSql = staticInc.targetSql;
                    String key = SqlIncludeSupport.sqlKey(targetSql);
                    if (key == null || !stack.add(key)) return false;
                    SqlIncludeSupport.FragmentCallAnalysis callers = SqlIncludeSupport.analyzeFragmentCallers(targetSql);
                    if (callers.exclusiveMethod() != method) {
                        stack.remove(key);
                        return false;
                    }
                    boolean ok = true;
                    if (validatedSqls.add(targetSql)) {
                        ok = checkContainerForParamRename(targetSql, method, model, destination,
                                nextProps, validatedSqls, stack, depth + 1);
                    }
                    stack.remove(key);
                    if (!ok) return false;
                } else if (KeyPropertySupport.isSelectKeyTag(tag)) {
                    XmlAttribute kpAttr = tag.getAttribute("keyProperty");
                    if (kpAttr == null || !KeyPropertySupport.safeForParamRename(kpAttr, model, destination)) {
                        return false;
                    }
                    for (XmlAttribute attr : tag.getAttributes()) {
                        if (!"keyProperty".equals(attr.getName())
                                && (attr.getText().contains("#{") || attr.getText().contains("${"))) {
                            return false;
                        }
                    }
                    if (!checkContainerForParamRename(tag, method, model, destination, activeProps, validatedSqls, stack, depth)) {
                        return false;
                    }
                } else if (ParameterModel.DYNAMIC.contains(tag.getName())) {
                    if (!checkDynamicTagForParamRename(tag, destination, activeProps)) return false;
                    if (!checkContainerForParamRename(tag, method, model, destination, activeProps, validatedSqls, stack, depth)) {
                        return false;
                    }
                } else {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean checkDynamicTagForParamRename(XmlTag tag, String destination,
                                                         Map<String, ParameterModel.IncludeProp> activeProps) {
        if (!MapperStatements.isMapperTag(tag) || !ParameterModel.DYNAMIC.contains(tag.getName())) return false;
        String tagName = tag.getName();
        if ("foreach".equals(tagName)) {
            if (tag.getAttribute("collection") == null || tag.getAttribute("collection").getValueElement() == null) {
                return false;
            }
            String item = tag.getAttributeValue("item");
            String index = tag.getAttributeValue("index");
            if (Objects.equals(item, index)) return false;
            if (item != null && (!item.matches(ParameterModel.NAME) || destination.equals(item))) return false;
            if (index != null && (!index.matches(ParameterModel.NAME) || destination.equals(index))) return false;
        } else if ("bind".equals(tagName)) {
            XmlAttribute nameAttr = tag.getAttribute("name");
            XmlAttribute valAttr = tag.getAttribute("value");
            if (nameAttr == null || nameAttr.getValueElement() == null || valAttr == null || valAttr.getValueElement() == null) {
                return false;
            }
            String bindName = nameAttr.getValue();
            if (bindName == null || ParameterModel.reserved(bindName) || destination.equals(bindName)) return false;
        } else if ("if".equals(tagName) || "when".equals(tagName)) {
            if (tag.getAttribute("test") == null || tag.getAttribute("test").getValueElement() == null) return false;
        }

        for (XmlAttribute attribute : tag.getAttributes()) {
            if (ParameterModel.isOgnlAttribute(attribute)) {
                XmlAttributeValue value = attribute.getValueElement();
                if (value == null || !checkOgnlAttribute(value, null, null)) return false;
            } else if (!isSafeNonOgnlAttribute(attribute, activeProps)) {
                return false;
            }
        }
        return true;
    }

    private static boolean checkXmlTextForParamRename(XmlText text) {
        String raw = text.getText();
        if (!raw.contains("#{") && !raw.contains("${") && !raw.contains("<![CDATA[") && !raw.contains("&")) return true;
        XmlSqlTextSupport.ChunkList chunkList = XmlSqlTextSupport.parseChunks(text);
        if (!chunkList.isCleanForEdits()) return false;
        ParameterModel.Scope scope = ParameterModel.scopeAt(text);
        if (scope == null || !scope.allCallersKnown()) return false;
        for (XmlSqlTextSupport.Chunk chunk : chunkList.chunks) {
            String sql = chunk.decoded.text;
            if (!sql.contains("#{") && !sql.contains("${")) continue;
            List<ParameterModel.SqlExpr> exprs = ParameterModel.scanSqlExpressions(sql);
            for (ParameterModel.SqlExpr expr : exprs) {
                if (!expr.closed) return false;
                if (!expr.dollar) {
                    if (chunk.decoded.hasEncodedChar(expr.openStart, expr.closeEnd)) return false;
                    String slice = sql.substring(expr.openStart, expr.closeEnd);
                    Matcher m = ParameterModel.PLACEHOLDER.matcher(slice);
                    if (!m.matches()) return false;
                    String root = ParameterModel.placeholderRoot(m.group(1));
                    int rawRootStart = chunk.rawStartInXmlText + chunk.decoded.rawStart(expr.openStart + m.start(1));
                    if (!boundRoot(scope, root, text, rawRootStart)) return false;
                } else {
                    String inner = sql.substring(expr.contentStart, expr.contentEnd);
                    int propCount = countIncludePropertyMatches(scope, inner);
                    if (propCount == scope.models.size()) {
                        if (chunk.decoded.hasEncodedChar(expr.openStart, expr.closeEnd)) return false;
                        continue;
                    }
                    if (propCount > 0) return false;
                    OgnlParser.DecodedText subDecoded = XmlSqlTextSupport.sliceDecoded(
                            chunk.decoded, expr.contentStart, expr.contentEnd);
                    OgnlParser.ParseResult parsed = OgnlParser.parse(subDecoded);
                    if (!parsed.valid || !parsed.renameSafe) return false;
                    for (OgnlParser.PathRef path : parsed.paths) {
                        OgnlParser.Segment root = path.root();
                        if (root.encoded) return false;
                        if (!boundRoot(scope, root.name, text, chunk.rawStartInXmlText + root.rawStart)) return false;
                    }
                }
            }
        }
        return true;
    }

    private static int countIncludePropertyMatches(ParameterModel.Scope scope, String key) {
        int count = 0;
        for (ParameterModel model : scope.models) {
            if (model.includeProperties.containsKey(key)) count++;
        }
        return count;
    }

    /** Preflight check for statically safe rename of a local foreach item/index or bind name. */
    static boolean safeLocalAlias(XmlAttributeValue declaration, String destination) {
        if (declaration == null || !declaration.isWritable() || ParameterModel.reserved(destination)) return false;
        if (SqlIncludeSupport.hasUncommittedProjectXmlOrJava(declaration.getProject())) return false;
        if (!(declaration.getParent() instanceof XmlAttribute)) return false;
        XmlAttribute declAttr = (XmlAttribute) declaration.getParent();
        if (!ParameterModel.isLocalAliasAttribute(declAttr)) return false;
        String oldName = declAttr.getValue();
        if (oldName == null || ParameterModel.reserved(oldName)) return false;

        XmlTag declTag = declAttr.getParent();
        XmlTag top = SqlIncludeSupport.enclosingStatementOrSql(declTag);
        if (top == null || !top.isWritable() || PsiTreeUtil.hasErrorElements(top)) return false;
        if (MapperStatements.isStatement(top) && top.getAttribute("keyProperty") != null
                && !KeyPropertySupport.safeForLocalRename(top.getAttribute("keyProperty"), destination)) {
            return false;
        }

        ParameterModel.Scope declScope = ParameterModel.scopeAt(declaration);
        if (declScope == null || !declScope.allCallersKnown() || declScope.exclusiveMethod == null) return false;
        for (ParameterModel m : declScope.models) {
            if (m.includeProperties.containsKey(destination)) return false;
        }
        PsiMethod exclusiveMethod = declScope.exclusiveMethod;
        Map<String, ParameterModel.IncludeProp> baseProps = declScope.models.isEmpty()
                ? Collections.emptyMap()
                : declScope.models.get(0).includeProperties;

        List<PsiElement> scopeNodes = new ArrayList<>();
        if ("foreach".equals(declTag.getName())) {
            String otherAttr = "item".equals(declAttr.getName()) ? "index" : "item";
            if (destination.equals(declTag.getAttributeValue(otherAttr))) return false;
            for (PsiElement child = declTag.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child instanceof XmlTag || child instanceof XmlText) {
                    scopeNodes.add(child);
                }
            }
        } else if ("bind".equals(declTag.getName())) {
            for (PsiElement sib = declTag.getNextSibling(); sib != null; sib = sib.getNextSibling()) {
                if (sib instanceof XmlTag || sib instanceof XmlText) {
                    scopeNodes.add(sib);
                }
            }
            // Top-level <bind> inside a <sql> fragment also propagates to following siblings after every <include> of this fragment.
            if (declTag.getParentTag() == top && SqlIncludeSupport.isTopLevelSql(top)) {
                if (!collectCallerFollowingSiblings(top, exclusiveMethod, destination, scopeNodes, new HashSet<>(), 0)) {
                    return false;
                }
            }
        } else {
            return false;
        }

        Set<XmlTag> reachableSqls = new LinkedHashSet<>();
        for (PsiElement node : scopeNodes) {
            if (node instanceof XmlTag) {
                XmlTag t = (XmlTag) node;
                if (SqlIncludeSupport.isIncludeTag(t)) {
                    SqlIncludeSupport.StaticInclude inc = SqlIncludeSupport.resolveStaticInclude(t);
                    if (inc == null) return false;
                    Map<String, ParameterModel.IncludeProp> nextProps = SqlIncludeSupport.overlayProperties(baseProps, inc.properties);
                    if (nextProps == null || nextProps.containsKey(destination)) return false;
                    reachableSqls.add(inc.targetSql);
                    if (!SqlIncludeSupport.collectTransitiveStaticSqlFragments(inc.targetSql, reachableSqls, nextProps)) return false;
                } else {
                    if (!SqlIncludeSupport.collectTransitiveStaticSqlFragments(t, reachableSqls, baseProps)) return false;
                }
            }
        }
        for (XmlTag sql : reachableSqls) {
            if (!sql.isWritable() || PsiTreeUtil.hasErrorElements(sql)) return false;
            SqlIncludeSupport.FragmentCallAnalysis callers = SqlIncludeSupport.analyzeFragmentCallers(sql);
            if (callers.exclusiveMethod() != exclusiveMethod) return false;
            for (XmlTag directCaller : callers.directCallers) {
                if (!isInsideScope(directCaller, scopeNodes, reachableSqls)) return false;
            }
        }

        Set<XmlTag> validatedSqls = new HashSet<>();
        for (PsiElement node : scopeNodes) {
            if (node instanceof XmlText) {
                if (!checkXmlTextForLocalRename((XmlText) node, declaration, destination)) return false;
            } else if (node instanceof XmlTag) {
                if (!checkSubtreeForLocalRename((XmlTag) node, declaration, destination, baseProps, validatedSqls)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean collectCallerFollowingSiblings(XmlTag sqlTag, PsiMethod exclusiveMethod, String destination,
                                                          List<PsiElement> scopeNodes, Set<String> visitedKeys, int depth) {
        if (depth > SqlIncludeSupport.MAX_INCLUDE_DEPTH) return false;
        String key = SqlIncludeSupport.sqlKey(sqlTag);
        if (key == null || !visitedKeys.add(key)) return false;

        SqlIncludeSupport.FragmentCallAnalysis analysis = SqlIncludeSupport.analyzeFragmentCallers(sqlTag);
        if (analysis.exclusiveMethod() != exclusiveMethod) return false;
        for (XmlTag stmt : analysis.callerStatements) {
            if (!stmt.isWritable() || PsiTreeUtil.hasErrorElements(stmt)) {
                return false;
            }
            if (stmt.getAttribute("keyProperty") != null
                    && !KeyPropertySupport.safeForLocalRename(stmt.getAttribute("keyProperty"), destination)) {
                return false;
            }
        }
        for (XmlTag inc : analysis.directCallers) {
            XmlTag parent = inc.getParentTag();
            if (parent == null || !parent.isWritable() || PsiTreeUtil.hasErrorElements(parent)) return false;
            // Fail closed if a top-level <bind> fragment is included inside a conditional/nested dynamic tag.
            if (!MapperStatements.isStatement(parent) && !SqlIncludeSupport.isTopLevelSql(parent)) {
                return false;
            }
            for (PsiElement sib = inc.getNextSibling(); sib != null; sib = sib.getNextSibling()) {
                if (sib instanceof XmlTag || sib instanceof XmlText) {
                    scopeNodes.add(sib);
                }
            }
            if (SqlIncludeSupport.isTopLevelSql(parent)) {
                if (!collectCallerFollowingSiblings(parent, exclusiveMethod, destination, scopeNodes, visitedKeys, depth + 1)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean checkSubtreeForLocalRename(XmlTag tag, XmlAttributeValue declaration, String destination,
                                                      Map<String, ParameterModel.IncludeProp> activeProps,
                                                      Set<XmlTag> validatedSqls) {
        if (!MapperStatements.isMapperTag(tag)) return false;
        if (SqlIncludeSupport.isIncludeTag(tag)) {
            SqlIncludeSupport.StaticInclude inc = SqlIncludeSupport.resolveStaticInclude(tag);
            if (inc == null) return false;
            Map<String, ParameterModel.IncludeProp> nextProps = SqlIncludeSupport.overlayProperties(activeProps, inc.properties);
            if (nextProps == null || nextProps.containsKey(destination)) return false;
            XmlTag targetSql = inc.targetSql;
            if (validatedSqls.add(targetSql)) {
                for (PsiElement child = targetSql.getFirstChild(); child != null; child = child.getNextSibling()) {
                    if (child instanceof XmlText) {
                        if (!checkXmlTextForLocalRename((XmlText) child, declaration, destination)) return false;
                    } else if (child instanceof XmlTag) {
                        if (!checkSubtreeForLocalRename((XmlTag) child, declaration, destination, nextProps, validatedSqls)) {
                            return false;
                        }
                    }
                }
            }
            return true;
        }
        if (KeyPropertySupport.isSelectKeyTag(tag)) {
            XmlAttribute kpAttr = tag.getAttribute("keyProperty");
            if (kpAttr == null || !KeyPropertySupport.safeForLocalRename(kpAttr, destination)) return false;
            for (XmlAttribute attr : tag.getAttributes()) {
                if (!"keyProperty".equals(attr.getName())
                        && (attr.getText().contains("#{") || attr.getText().contains("${"))) {
                    return false;
                }
            }
            for (PsiElement child = tag.getFirstChild(); child != null; child = child.getNextSibling()) {
                if (child instanceof XmlText) {
                    if (!checkXmlTextForLocalRename((XmlText) child, declaration, destination)) return false;
                } else if (child instanceof XmlTag) {
                    if (!checkSubtreeForLocalRename((XmlTag) child, declaration, destination, activeProps, validatedSqls)) {
                        return false;
                    }
                }
            }
            return true;
        }
        if (!ParameterModel.DYNAMIC.contains(tag.getName())) return false;
        if ("foreach".equals(tag.getName())) {
            if (destination.equals(tag.getAttributeValue("item")) || destination.equals(tag.getAttributeValue("index"))) {
                return false;
            }
        } else if ("bind".equals(tag.getName())) {
            if (destination.equals(tag.getAttributeValue("name"))) return false;
        }
        for (XmlAttribute attr : tag.getAttributes()) {
            if (ParameterModel.isOgnlAttribute(attr)) {
                XmlAttributeValue val = attr.getValueElement();
                if (val == null || !checkOgnlAttribute(val, declaration, destination)) return false;
            } else if (!isSafeNonOgnlAttribute(attr, activeProps)) {
                return false;
            }
        }
        for (PsiElement child = tag.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof XmlText) {
                if (!checkXmlTextForLocalRename((XmlText) child, declaration, destination)) return false;
            } else if (child instanceof XmlTag) {
                if (!checkSubtreeForLocalRename((XmlTag) child, declaration, destination, activeProps, validatedSqls)) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean isInsideScope(XmlTag includeTag, List<PsiElement> rootScopeNodes, Set<XmlTag> validatedSqls) {
        for (PsiElement node : rootScopeNodes) {
            if (PsiTreeUtil.isAncestor(node, includeTag, false)) return true;
        }
        for (XmlTag sql : validatedSqls) {
            if (PsiTreeUtil.isAncestor(sql, includeTag, false)) return true;
        }
        return false;
    }

    private static boolean checkOgnlAttribute(XmlAttributeValue value, XmlAttributeValue localDecl, String localDest) {
        TextRange valueRange = ElementManipulators.getValueTextRange(value);
        if (valueRange.isEmpty()) return false;
        String rawInner = valueRange.substring(value.getText());
        if (rawInner.contains("${") || rawInner.contains("#{")) return false;
        OgnlParser.ParseResult parsed = OgnlParser.parseAttribute(rawInner);
        if (!parsed.valid || !parsed.renameSafe) return false;
        ParameterModel.Scope scope = ParameterModel.scopeAt(value);
        if (scope == null || !scope.allCallersKnown()) return false;
        for (OgnlParser.PathRef path : parsed.paths) {
            OgnlParser.Segment root = path.root();
            int offsetInAttr = valueRange.getStartOffset() + root.rawStart;
            if (localDecl == null) {
                if (!boundRoot(scope, root.name, value, offsetInAttr)) return false;
            } else {
                if (!checkLocalUsageOrCapture(scope, root.name, value, offsetInAttr, localDecl, localDest)) return false;
            }
        }
        return true;
    }

    private static boolean checkXmlTextForLocalRename(XmlText text, XmlAttributeValue localDecl, String localDest) {
        String raw = text.getText();
        if (!raw.contains("#{") && !raw.contains("${") && !raw.contains("<![CDATA[") && !raw.contains("&")) return true;
        XmlSqlTextSupport.ChunkList chunkList = XmlSqlTextSupport.parseChunks(text);
        if (!chunkList.isCleanForEdits()) return false;
        ParameterModel.Scope scope = ParameterModel.scopeAt(text);
        if (scope == null || !scope.allCallersKnown()) return false;
        for (XmlSqlTextSupport.Chunk chunk : chunkList.chunks) {
            String sql = chunk.decoded.text;
            if (!sql.contains("#{") && !sql.contains("${")) continue;
            for (ParameterModel.SqlExpr expr : ParameterModel.scanSqlExpressions(sql)) {
                if (!expr.closed) return false;
                if (!expr.dollar) {
                    if (chunk.decoded.hasEncodedChar(expr.openStart, expr.closeEnd)) return false;
                    String slice = sql.substring(expr.openStart, expr.closeEnd);
                    Matcher m = ParameterModel.PLACEHOLDER.matcher(slice);
                    if (!m.matches()) return false;
                    String root = ParameterModel.placeholderRoot(m.group(1));
                    int rawRootStart = chunk.rawStartInXmlText + chunk.decoded.rawStart(expr.openStart + m.start(1));
                    if (!checkLocalUsageOrCapture(scope, root, text, rawRootStart, localDecl, localDest)) {
                        return false;
                    }
                } else {
                    String inner = sql.substring(expr.contentStart, expr.contentEnd);
                    int propCount = countIncludePropertyMatches(scope, inner);
                    if (propCount == scope.models.size()) {
                        if (chunk.decoded.hasEncodedChar(expr.openStart, expr.closeEnd)) return false;
                        continue;
                    }
                    if (propCount > 0) return false;
                    OgnlParser.DecodedText subDecoded = XmlSqlTextSupport.sliceDecoded(
                            chunk.decoded, expr.contentStart, expr.contentEnd);
                    OgnlParser.ParseResult parsed = OgnlParser.parse(subDecoded);
                    if (!parsed.valid || !parsed.renameSafe) return false;
                    for (OgnlParser.PathRef path : parsed.paths) {
                        OgnlParser.Segment root = path.root();
                        if (root.encoded) return false;
                        if (!checkLocalUsageOrCapture(scope, root.name, text, chunk.rawStartInXmlText + root.rawStart,
                                localDecl, localDest)) {
                            return false;
                        }
                    }
                }
            }
        }
        return true;
    }

    private static boolean checkLocalUsageOrCapture(ParameterModel.Scope scope, String root, PsiElement host, int start,
                                                    XmlAttributeValue localDecl, String localDest) {
        boolean anyIsLocal = false;
        boolean allAreLocal = true;
        for (ParameterModel model : scope.models) {
            ParameterModel.Binding binding = model.roots.get(root);
            // Prevent renaming local alias to a name already referenced in scope (which would capture that binding).
            if (root.equals(localDest) && (binding == null || binding.target != localDecl)) {
                return false;
            }
            if (binding != null && binding.target == localDecl) {
                anyIsLocal = true;
            } else {
                allAreLocal = false;
            }
        }
        if (anyIsLocal) {
            if (!allAreLocal) return false;
            PsiReference ref = host.getContainingFile().findReferenceAt(host.getTextRange().getStartOffset() + start);
            return ref instanceof ParameterReferences.BindingReference
                    && ref.resolve() == localDecl
                    && ref.getRangeInElement().getLength() == root.length();
        }
        return true;
    }

    // Require an actual registered single-target reference for each explicit alias before changing any file.
    private static boolean boundRoot(ParameterModel.Scope scope, String root, PsiElement host, int start) {
        if ("_parameter".equals(root) || "_databaseId".equals(root)) return true;
        if (scope == null || !scope.allCallersKnown() || scope.models.isEmpty()) return false;
        PsiLiteralExpression commonLiteral = null;
        boolean sawLiteral = false;
        boolean sawNonLiteral = false;
        for (ParameterModel model : scope.models) {
            ParameterModel.Binding binding = model.roots.get(root);
            if (binding == null) return false;
            if (binding.target instanceof PsiLiteralExpression) {
                PsiLiteralExpression lit = (PsiLiteralExpression) binding.target;
                if (sawLiteral && commonLiteral != lit) return false;
                commonLiteral = lit;
                sawLiteral = true;
            } else {
                sawNonLiteral = true;
            }
        }
        if (sawLiteral && sawNonLiteral) return false;
        if (!sawLiteral) return true;
        PsiReference ref = host.getContainingFile().findReferenceAt(host.getTextRange().getStartOffset() + start);
        return ref instanceof ParameterReferences.BindingReference
                && ref.resolve() == commonLiteral
                && ref.getRangeInElement().getLength() == root.length();
    }
}
