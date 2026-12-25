package org.mybatis.openhelper.navigation;

import com.intellij.openapi.project.Project;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.*;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlTag;
import org.mybatis.openhelper.spring.SpringMapperModel;

import java.util.*;
import java.util.regex.Pattern;

/** Only bindings independent of useActualParamName and compiler flags. */
final class ParameterModel {
    static final String PARAM = "org.apache.ibatis.annotations.Param";
    static final String NAME = "[a-zA-Z_][a-zA-Z_0-9]*";
    static final String PATH = NAME + "(?:[.]" + NAME + ")*";
    static final String PLACEHOLDER_INDEX = "\\[(?:[0-9]+|[a-zA-Z_][a-zA-Z_0-9_-]*)\\]";
    static final String PLACEHOLDER_PATH = NAME + "(?:" + PLACEHOLDER_INDEX + ")?(?:[.]" + NAME + "(?:" + PLACEHOLDER_INDEX + ")?)*";
    static final Pattern PLACEHOLDER = Pattern.compile("(?<!\\\\)#\\{\\s*(" + PLACEHOLDER_PATH + ")\\s*(?:,[^{}]*)?}");
    static final Set<String> DYNAMIC = Set.of("if", "choose", "when", "otherwise", "trim", "where", "set", "foreach", "bind");

    static String placeholderRoot(String path) {
        if (path == null) return "";
        int n = path.length();
        int i = 0;
        while (i < n && path.charAt(i) != '.' && path.charAt(i) != '[') i++;
        return path.substring(0, i);
    }

    static final class Binding {
        final PsiElement target;
        final PsiType type;

        Binding(PsiElement target, PsiType type) {
            this.target = target;
            this.type = type;
        }
    }

    static final class IncludeProp {
        final String name;
        final String resolvedValue;
        final XmlAttributeValue declaration;

        IncludeProp(String name, String resolvedValue, XmlAttributeValue declaration) {
            this.name = name;
            this.resolvedValue = resolvedValue;
            this.declaration = declaration;
        }
    }

    static final class ResolvedSegment {
        final OgnlParser.Segment segment;
        final PsiType ownerType;
        final boolean checkableOwner;
        final Binding binding;

        ResolvedSegment(OgnlParser.Segment segment, PsiType ownerType, boolean checkableOwner, Binding binding) {
            this.segment = segment;
            this.ownerType = ownerType;
            this.checkableOwner = checkableOwner;
            this.binding = binding;
        }
    }

    static final class SqlExpr {
        final boolean dollar;
        final int openStart;
        final int contentStart;
        final int contentEnd;
        final int closeEnd;
        final boolean closed;

        SqlExpr(boolean dollar, int openStart, int contentStart, int contentEnd, int closeEnd, boolean closed) {
            this.dollar = dollar;
            this.openStart = openStart;
            this.contentStart = contentStart;
            this.contentEnd = contentEnd;
            this.closeEnd = closeEnd;
            this.closed = closed;
        }
    }

    static final class Scope {
        final List<ParameterModel> models;
        final boolean inFragment;
        final boolean hasUntrustedCaller;
        final boolean hasCycle;
        final PsiMethod exclusiveMethod;

        Scope(List<ParameterModel> models, boolean inFragment, boolean hasUntrustedCaller,
              boolean hasCycle, PsiMethod exclusiveMethod) {
            this.models = models;
            this.inFragment = inFragment;
            this.hasUntrustedCaller = hasUntrustedCaller;
            this.hasCycle = hasCycle;
            this.exclusiveMethod = exclusiveMethod;
        }

        boolean allCallersKnown() {
            if (models.isEmpty() || hasUntrustedCaller || hasCycle) return false;
            for (ParameterModel m : models) {
                if (m.hasOpaqueTags) return false;
            }
            return true;
        }
    }

    final Map<String, Binding> roots = new LinkedHashMap<>();
    final Map<String, IncludeProp> includeProperties = new LinkedHashMap<>();
    final List<PsiParameter> parameters = new ArrayList<>();
    final Map<PsiParameter, PsiLiteralExpression> aliases = new LinkedHashMap<>();
    final Set<String> conditionalBinds = new LinkedHashSet<>();
    PsiType singleMapValueType;
    boolean fullyNamed;
    boolean loop;
    boolean hasOpaqueTags;

    ParameterModel copy() {
        ParameterModel c = new ParameterModel();
        c.roots.putAll(this.roots);
        c.includeProperties.putAll(this.includeProperties);
        c.parameters.addAll(this.parameters);
        c.aliases.putAll(this.aliases);
        c.conditionalBinds.addAll(this.conditionalBinds);
        c.singleMapValueType = this.singleMapValueType;
        c.fullyNamed = this.fullyNamed;
        c.loop = this.loop;
        c.hasOpaqueTags = this.hasOpaqueTags;
        return c;
    }

    static boolean applyForeachLocals(ParameterModel model, XmlTag foreachTag, Project project) {
        XmlAttribute collection = foreachTag.getAttribute("collection");
        if (collection == null || Objects.equals(foreachTag.getAttributeValue("item"), foreachTag.getAttributeValue("index"))) {
            return false;
        }
        PsiType sourceType = evaluateAttributeType(model, collection, project);
        PsiType itemType = foreachItemType(sourceType);
        PsiType indexType = foreachIndexType(sourceType);
        if (!model.local(foreachTag, "item", itemType) || !model.local(foreachTag, "index", indexType)) {
            return false;
        }
        model.loop = true;
        return true;
    }

    static boolean reserved(String name) {
        return name == null || !name.matches(NAME) || name.matches("param[0-9]+|arg[0-9]+|_parameter|_databaseId|__frch_.*");
    }

    static boolean isOgnlAttribute(XmlAttribute attribute) {
        if (attribute == null || !attribute.getNamespace().isEmpty()) return false;
        XmlTag tag = attribute.getParent();
        if (!MapperStatements.isMapperTag(tag)) return false;
        String tagName = tag.getName();
        String attrName = attribute.getName();
        return ("test".equals(attrName) && ("if".equals(tagName) || "when".equals(tagName)))
                || ("value".equals(attrName) && "bind".equals(tagName))
                || ("collection".equals(attrName) && "foreach".equals(tagName));
    }

    static boolean isLocalAliasAttribute(XmlAttribute attribute) {
        if (attribute == null || !attribute.getNamespace().isEmpty()) return false;
        XmlTag tag = attribute.getParent();
        if (!MapperStatements.isMapperTag(tag)) return false;
        String tagName = tag.getName();
        String attrName = attribute.getName();
        return ("foreach".equals(tagName) && ("item".equals(attrName) || "index".equals(attrName)))
                || ("bind".equals(tagName) && "name".equals(attrName));
    }

    static List<SqlExpr> scanSqlExpressions(CharSequence sql) {
        List<SqlExpr> out = new ArrayList<>();
        int n = sql.length();
        int i = 0;
        while (i + 1 < n) {
            char c = sql.charAt(i);
            if ((c == '#' || c == '$') && sql.charAt(i + 1) == '{' && (i == 0 || sql.charAt(i - 1) != '\\')) {
                boolean dollar = c == '$';
                int openStart = i;
                int contentStart = i + 2;
                int j = contentStart;
                if (!dollar) {
                    boolean closed = false;
                    while (j < n) {
                        char ch = sql.charAt(j);
                        if (ch == '}') {
                            closed = true;
                            break;
                        }
                        if (ch == '{') break;
                        j++;
                    }
                    out.add(new SqlExpr(false, openStart, contentStart, j, closed ? j + 1 : j, closed));
                    i = closed ? j + 1 : contentStart;
                } else {
                    int depth = 1;
                    char quote = 0;
                    boolean closed = false;
                    while (j < n) {
                        char ch = sql.charAt(j);
                        if (quote != 0) {
                            if (ch == '\\' && j + 1 < n) {
                                j += 2;
                                continue;
                            }
                            if (ch == quote) quote = 0;
                            j++;
                            continue;
                        }
                        if (ch == '\'' || ch == '"') {
                            quote = ch;
                        } else if (ch == '{') {
                            depth++;
                        } else if (ch == '}') {
                            depth--;
                            if (depth == 0) {
                                closed = true;
                                break;
                            }
                        }
                        j++;
                    }
                    out.add(new SqlExpr(true, openStart, contentStart, j, closed ? j + 1 : j, closed));
                    i = closed ? j + 1 : contentStart;
                }
            } else {
                i++;
            }
        }
        return out;
    }

    static ParameterModel forMethod(PsiMethod method) {
        if (!method.getManager().isInProject(method) || method.hasModifierProperty(PsiModifier.DEFAULT)
                || method.isVarArgs() || PsiTreeUtil.hasErrorElements(method.getParameterList())) return null;
        ParameterModel model = new ParameterModel();
        PsiConstantEvaluationHelper evaluator = JavaPsiFacade.getInstance(method.getProject()).getConstantEvaluationHelper();
        int namedCount = 0;
        for (PsiParameter p : method.getParameterList().getParameters()) {
            PsiType type = p.getType();
            if (InheritanceUtil.isInheritor(type, "org.apache.ibatis.session.RowBounds")
                    || InheritanceUtil.isInheritor(type, "org.apache.ibatis.session.ResultHandler")) continue;
            // MyBatis-Plus IPage/Page parameters act as special pagination holders unless explicitly annotated with @Param.
            if (SpringMapperModel.isMyBatisPlusPageType(type) && p.getAnnotation(PARAM) == null) continue;
            PsiType component = type.getDeepComponentType();
            if (component instanceof PsiClassType && ((PsiClassType) component).resolve() == null) return null;
            model.parameters.add(p);
            boolean hasParamOnThis = false;
            for (PsiAnnotation a : p.getAnnotations()) {
                if (!PARAM.equals(a.getQualifiedName())) {
                    if (a.getNameReferenceElement() != null && "Param".equals(a.getNameReferenceElement().getReferenceName())) return null;
                    continue;
                }
                if (a.resolveAnnotationType() == null || hasParamOnThis) return null;
                PsiAnnotationMemberValue v = a.findDeclaredAttributeValue("value");
                if (v == null) return null;
                if (v instanceof PsiLiteralExpression) {
                    PsiLiteralExpression literal = (PsiLiteralExpression) v;
                    Object key = literal.getValue();
                    if (!(key instanceof String) || reserved((String) key) || !literal.getText().equals("\"" + key + "\"")) return null;
                    if (model.roots.put((String) key, new Binding(literal, type)) != null) return null;
                    model.aliases.put(p, literal);
                    hasParamOnThis = true;
                    namedCount++;
                } else {
                    // Support constant references such as MyBatis-Plus @Param(Constants.WRAPPER) -> "ew".
                    // Intentionally omitted from model.aliases so rename fails closed on constant references.
                    Object key = evaluator.computeConstantExpression(v);
                    if (!(key instanceof String) || reserved((String) key)) return null;
                    if (model.roots.put((String) key, new Binding(v, type)) != null) return null;
                    hasParamOnThis = true;
                    namedCount++;
                }
            }
        }
        if (model.parameters.isEmpty()) return null;
        model.fullyNamed = namedCount == model.parameters.size();
        if (model.parameters.size() == 1 && namedCount == 0) {
            PsiParameter p = model.parameters.get(0);
            Binding only = new Binding(p, p.getType());
            if (only.type instanceof PsiArrayType) model.roots.put("array", only);
            else if (InheritanceUtil.isInheritor(only.type, "java.util.Collection")) {
                model.roots.put("collection", only);
                if (InheritanceUtil.isInheritor(only.type, "java.util.List")) model.roots.put("list", only);
            } else if (InheritanceUtil.isInheritor(only.type, "java.util.Map")) {
                model.singleMapValueType = mapDotValueType(only.type);
            } else model.roots.putAll(properties(only.type));
        } else {
            int i = 0;
            for (PsiParameter p : model.parameters) {
                boolean isNamed = model.aliases.containsKey(p) || p.getAnnotation(PARAM) != null;
                if (!isNamed && (reserved(p.getName()) || model.roots.containsKey(p.getName()))) return null;
                model.roots.put("param" + (++i), new Binding(p, p.getType()));
            }
        }
        return model;
    }

    static XmlTag enclosingStatement(PsiElement position) {
        XmlTag tag = PsiTreeUtil.getParentOfType(position, XmlTag.class, false);
        while (tag != null && !MapperStatements.isStatement(tag)) {
            if (!MapperStatements.isMapperTag(tag)
                    || (!DYNAMIC.contains(tag.getName()) && !KeyPropertySupport.isSelectKeyTag(tag))) return null;
            tag = tag.getParentTag();
        }
        if (tag == null || tag.getAttribute("lang") != null || !MapperStatements.isMapper(tag.getParentTag())) return null;
        return tag;
    }

    static XmlTag enclosingStatementOrSql(PsiElement position) {
        return SqlIncludeSupport.enclosingStatementOrSql(position);
    }

    static ParameterModel at(PsiElement position) {
        Scope scope = scopeAt(position);
        if (scope == null || scope.models.size() != 1 || scope.hasUntrustedCaller) return null;
        return scope.models.get(0);
    }

    static Scope scopeAt(PsiElement position) {
        XmlTag top = SqlIncludeSupport.enclosingStatementOrSql(position);
        if (top == null) return null;
        if (MapperStatements.isStatement(top)) {
            return statementScopeAt(top, position);
        }
        if (SqlIncludeSupport.isTopLevelSql(top)) {
            return fragmentScopeAt(top, position);
        }
        return null;
    }

    /**
     * Scope active at an {@code <include>} call site, i.e. the properties inherited from enclosing
     * static includes (excluding the include's own {@code <property>} declarations). Used for
     * {@code ${outerProperty}} completion/references inside nested {@code <property value>}.
     */
    static Scope scopeAtIncludeSite(XmlTag includeTag) {
        if (!SqlIncludeSupport.isIncludeTag(includeTag)) return null;
        XmlTag parent = includeTag.getParentTag();
        if (parent == null) return null;
        XmlTag top = SqlIncludeSupport.enclosingStatementOrSql(parent);
        if (top == null) return null;
        if (MapperStatements.isStatement(top)) {
            return statementScopeAt(top, includeTag);
        }
        if (SqlIncludeSupport.isTopLevelSql(top)) {
            return fragmentScopeAt(top, includeTag);
        }
        return null;
    }

    private static Scope statementScopeAt(XmlTag statement, PsiElement position) {
        XmlAttribute id = statement.getAttribute("id");
        if (id == null || id.getValueElement() == null) return null;
        Set<PsiMethod> methods = MapperStatements.methods(id.getValueElement());
        if (methods.size() != 1) return null;
        PsiMethod method = methods.iterator().next();
        ParameterModel model = forMethod(method);
        if (model == null) return null;

        Project project = position.getProject();
        if (!applyContainerScope(model, statement, position, project, new HashSet<>())) {
            return null;
        }
        Set<String> opaqueVisited = new HashSet<>();
        if (hasOpaqueOrUncleanTags(statement, Collections.emptyMap(), opaqueVisited, 0)) {
            model.hasOpaqueTags = true;
        }
        boolean untrusted = model.hasOpaqueTags;
        return new Scope(Collections.singletonList(model), false, false, false, untrusted ? null : method);
    }

    private static Scope fragmentScopeAt(XmlTag sqlTag, PsiElement position) {
        SqlIncludeSupport.FragmentCallAnalysis analysis = SqlIncludeSupport.analyzeFragmentCallers(sqlTag);
        if (analysis.chains.isEmpty()) {
            return new Scope(Collections.emptyList(), true, true, analysis.hasCycle, null);
        }
        Project project = position.getProject();
        String selfKey = SqlIncludeSupport.sqlKey(sqlTag);

        List<ParameterModel> models = new ArrayList<>(analysis.chains.size());
        boolean hasUntrusted = analysis.hasUntrustedCaller;
        for (SqlIncludeSupport.CallChain chain : analysis.chains) {
            ParameterModel model = forMethod(chain.method);
            if (model == null) {
                hasUntrusted = true;
                continue;
            }
            if (hasOpaqueOrUncleanTags(chain.statement, Collections.emptyMap(), new HashSet<>(), 0)) {
                model.hasOpaqueTags = true;
            }
            boolean ok = true;
            Set<String> bindVisited = new HashSet<>();
            for (SqlIncludeSupport.CallHop hop : chain.hops) {
                String hopKey = SqlIncludeSupport.sqlKey(hop.container);
                if (hopKey != null) bindVisited.add(hopKey);
                if (!applyContainerScope(model, hop.container, hop.includeTag, project, bindVisited)) {
                    ok = false;
                    break;
                }
                SqlIncludeSupport.StaticInclude staticInc = SqlIncludeSupport.resolveStaticInclude(hop.includeTag);
                if (staticInc == null) {
                    ok = false;
                    break;
                }
                Map<String, IncludeProp> nextProps = SqlIncludeSupport.overlayProperties(
                        model.includeProperties, staticInc.properties);
                if (nextProps == null) {
                    ok = false;
                    break;
                }
                model.includeProperties.clear();
                model.includeProperties.putAll(nextProps);
            }
            if (ok) {
                Set<String> selfVisited = selfKey != null
                        ? new HashSet<>(Collections.singleton(selfKey))
                        : new HashSet<>();
                if (hasOpaqueOrUncleanTags(sqlTag, model.includeProperties, selfVisited, 0)) {
                    model.hasOpaqueTags = true;
                }
                if (selfKey != null) bindVisited.add(selfKey);
                if (!applyContainerScope(model, sqlTag, position, project, bindVisited)) {
                    ok = false;
                }
            }
            if (ok) {
                models.add(model);
            } else {
                hasUntrusted = true;
            }
        }
        PsiMethod exclusive = (!hasUntrusted && !analysis.hasCycle && analysis.callerMethods.size() == 1
                && !models.isEmpty())
                ? analysis.callerMethods.iterator().next()
                : null;
        return new Scope(models, true, hasUntrusted, analysis.hasCycle, exclusive);
    }

    static boolean applyContainerScope(ParameterModel model, XmlTag topContainer, PsiElement stopPosition,
                                       Project project, Set<String> visitedSqlKeys) {
        XmlTag current;
        if (stopPosition instanceof XmlTag && SqlIncludeSupport.isIncludeTag((XmlTag) stopPosition)) {
            current = ((XmlTag) stopPosition).getParentTag();
        } else {
            current = PsiTreeUtil.getParentOfType(stopPosition, XmlTag.class, false);
        }
        List<XmlTag> chain = new ArrayList<>();
        while (current != null && current != topContainer) {
            if (!MapperStatements.isMapperTag(current)
                    || (!DYNAMIC.contains(current.getName()) && !KeyPropertySupport.isSelectKeyTag(current))) {
                return false;
            }
            chain.add(current);
            current = current.getParentTag();
        }
        if (current != topContainer) return false;
        chain.add(topContainer);
        Collections.reverse(chain);

        for (int i = 0; i < chain.size(); i++) {
            XmlTag container = chain.get(i);
            XmlTag nextChild = (i + 1 < chain.size()) ? chain.get(i + 1) : null;

            if ("foreach".equals(container.getName())) {
                XmlAttribute collection = container.getAttribute("collection");
                if (collection == null || Objects.equals(container.getAttributeValue("item"), container.getAttributeValue("index"))) {
                    return false;
                }
                XmlAttribute itemAttr = container.getAttribute("item");
                XmlAttribute indexAttr = container.getAttribute("index");
                boolean onHeaderAttr = PsiTreeUtil.isAncestor(collection, stopPosition, false)
                        || (itemAttr != null && PsiTreeUtil.isAncestor(itemAttr, stopPosition, false))
                        || (indexAttr != null && PsiTreeUtil.isAncestor(indexAttr, stopPosition, false));
                if (onHeaderAttr) {
                    break;
                }
                PsiType sourceType = evaluateAttributeType(model, collection, project);
                PsiType itemType = foreachItemType(sourceType);
                PsiType indexType = foreachIndexType(sourceType);
                if (!model.local(container, "item", itemType) || !model.local(container, "index", indexType)) {
                    return false;
                }
                model.loop = true;
            }

            if ("bind".equals(container.getName())) {
                // Inside <bind name="..." value="..."/>: evaluated in scope prior to this <bind>.
                break;
            }

            int posStart = stopPosition.getTextRange().getStartOffset();
            for (XmlTag sub : container.getSubTags()) {
                if (nextChild != null) {
                    if (sub == nextChild) break;
                } else {
                    if (sub == stopPosition || sub.getTextRange().getStartOffset() >= posStart) break;
                }
                if (!MapperStatements.isMapperTag(sub)) {
                    model.hasOpaqueTags = true;
                    continue;
                }
                if ("bind".equals(sub.getName())) {
                    applyBind(model, sub, project);
                } else if (SqlIncludeSupport.isIncludeTag(sub)) {
                    applyIncludedBinds(model, sub, project, visitedSqlKeys, 0);
                } else if (DYNAMIC.contains(sub.getName())) {
                    collectConditionalBinds(sub, model, model.includeProperties, visitedSqlKeys, 0);
                } else if (KeyPropertySupport.isSelectKeyTag(sub)) {
                    // <selectKey> executes in its own scope and does not leak local binds to sibling SQL.
                } else {
                    model.hasOpaqueTags = true;
                }
            }
        }
        return true;
    }

    private static void applyIncludedBinds(ParameterModel model, XmlTag includeTag, Project project,
                                           Set<String> visitedSqlKeys, int depth) {
        if (depth > SqlIncludeSupport.MAX_INCLUDE_DEPTH) {
            model.hasOpaqueTags = true;
            return;
        }
        SqlIncludeSupport.StaticInclude staticInc = SqlIncludeSupport.resolveStaticInclude(includeTag);
        if (staticInc == null || (!staticInc.properties.isEmpty()
                && MapperIndex.hasDynamicOrInvalidInclude(project))) {
            model.hasOpaqueTags = true;
            return;
        }
        Map<String, IncludeProp> nextProps = SqlIncludeSupport.overlayProperties(
                model.includeProperties, staticInc.properties);
        if (nextProps == null) {
            model.hasOpaqueTags = true;
            return;
        }
        XmlTag targetSql = staticInc.targetSql;
        String key = SqlIncludeSupport.sqlKey(targetSql);
        if (key == null || !visitedSqlKeys.add(key)) {
            model.hasOpaqueTags = true;
            return;
        }
        Map<String, IncludeProp> savedProps = new LinkedHashMap<>(model.includeProperties);
        model.includeProperties.clear();
        model.includeProperties.putAll(nextProps);
        try {
            for (XmlTag sub : targetSql.getSubTags()) {
                if (!MapperStatements.isMapperTag(sub)) {
                    model.hasOpaqueTags = true;
                    continue;
                }
                if ("bind".equals(sub.getName())) {
                    applyBind(model, sub, project);
                } else if (SqlIncludeSupport.isIncludeTag(sub)) {
                    applyIncludedBinds(model, sub, project, visitedSqlKeys, depth + 1);
                } else if (DYNAMIC.contains(sub.getName())) {
                    collectConditionalBinds(sub, model, model.includeProperties, visitedSqlKeys, depth + 1);
                } else {
                    model.hasOpaqueTags = true;
                }
            }
        } finally {
            model.includeProperties.clear();
            model.includeProperties.putAll(savedProps);
            visitedSqlKeys.remove(key);
        }
    }

    static void applyBind(ParameterModel model, XmlTag bindTag, Project project) {
        XmlAttribute nameAttr = bindTag.getAttribute("name");
        if (nameAttr == null || nameAttr.getValue() == null || nameAttr.getValueElement() == null) return;
        String name = nameAttr.getValue().trim();
        if (!name.matches(NAME) || reserved(name)) return;
        PsiType type = evaluateAttributeType(model, bindTag.getAttribute("value"), project);
        model.roots.put(name, new Binding(nameAttr.getValueElement(), type));
    }

    private static void collectConditionalBinds(XmlTag tag, ParameterModel model,
                                                Map<String, IncludeProp> activeProps,
                                                Set<String> visitedSqlKeys, int depth) {
        if (depth > SqlIncludeSupport.MAX_INCLUDE_DEPTH) {
            model.hasOpaqueTags = true;
            return;
        }
        for (XmlTag child : tag.getSubTags()) {
            if (!MapperStatements.isMapperTag(child)) {
                model.hasOpaqueTags = true;
                continue;
            }
            if ("bind".equals(child.getName())) {
                String name = child.getAttributeValue("name");
                if (name != null && name.trim().matches(NAME)) {
                    model.conditionalBinds.add(name.trim());
                }
            } else if (SqlIncludeSupport.isIncludeTag(child)) {
                SqlIncludeSupport.StaticInclude staticInc = SqlIncludeSupport.resolveStaticInclude(child);
                if (staticInc == null) {
                    model.hasOpaqueTags = true;
                    continue;
                }
                Map<String, IncludeProp> nextProps = SqlIncludeSupport.overlayProperties(activeProps, staticInc.properties);
                if (nextProps == null) {
                    model.hasOpaqueTags = true;
                    continue;
                }
                XmlTag targetSql = staticInc.targetSql;
                String key = SqlIncludeSupport.sqlKey(targetSql);
                if (key == null || !visitedSqlKeys.add(key)) {
                    model.hasOpaqueTags = true;
                    continue;
                }
                try {
                    collectConditionalBinds(targetSql, model, nextProps, visitedSqlKeys, depth + 1);
                } finally {
                    visitedSqlKeys.remove(key);
                }
            } else if (DYNAMIC.contains(child.getName()) || KeyPropertySupport.isSelectKeyTag(child)) {
                collectConditionalBinds(child, model, activeProps, visitedSqlKeys, depth);
            } else {
                model.hasOpaqueTags = true;
            }
        }
    }

    private static boolean hasOpaqueOrUncleanTags(XmlTag root, Map<String, IncludeProp> activeProps,
                                                  Set<String> visitedSqlKeys, int depth) {
        if (depth > SqlIncludeSupport.MAX_INCLUDE_DEPTH) return true;
        for (XmlTag child : root.getSubTags()) {
            if (!MapperStatements.isMapperTag(child)) return true;
            if (SqlIncludeSupport.isIncludeTag(child)) {
                SqlIncludeSupport.StaticInclude staticInc = SqlIncludeSupport.resolveStaticInclude(child);
                if (staticInc == null) return true;
                Map<String, IncludeProp> nextProps = SqlIncludeSupport.overlayProperties(activeProps, staticInc.properties);
                if (nextProps == null) return true;
                XmlTag target = staticInc.targetSql;
                String key = SqlIncludeSupport.sqlKey(target);
                if (key == null || !visitedSqlKeys.add(key)) return true;
                try {
                    if (hasOpaqueOrUncleanTags(target, nextProps, visitedSqlKeys, depth + 1)) return true;
                } finally {
                    visitedSqlKeys.remove(key);
                }
            } else if (DYNAMIC.contains(child.getName()) || KeyPropertySupport.isSelectKeyTag(child)) {
                if (hasOpaqueOrUncleanTags(child, activeProps, visitedSqlKeys, depth)) return true;
            } else {
                return true;
            }
        }
        return false;
    }

    private static PsiType evaluateAttributeType(ParameterModel model, XmlAttribute attr, Project project) {
        if (attr == null || attr.getValueElement() == null) return null;
        XmlAttributeValue value = attr.getValueElement();
        String rawInner = ElementManipulators.getValueTextRange(value).substring(value.getText());
        if (rawInner.isBlank()) return null;
        OgnlParser.ParseResult parsed = OgnlParser.parseAttribute(rawInner);
        if (!parsed.valid) return null;
        return model.inferExpressionType(parsed.rootExpr, project);
    }

    static PsiType unwrapWildcard(PsiType type) {
        if (type instanceof PsiWildcardType) {
            PsiWildcardType wildcard = (PsiWildcardType) type;
            return wildcard.isExtends() ? wildcard.getExtendsBound() : null;
        }
        return type;
    }

    private static boolean isStringCompatibleMapKey(PsiType keyType) {
        if (keyType == null) return true;
        if (keyType instanceof PsiWildcardType) {
            PsiWildcardType w = (PsiWildcardType) keyType;
            if (w.isSuper()) {
                PsiType superBound = w.getSuperBound();
                return superBound != null && superBound.equalsToText("java.lang.String");
            }
            return !w.isExtends() || isStringCompatibleMapKey(w.getExtendsBound());
        }
        if (!(keyType instanceof PsiClassType)) return false;
        PsiClass cls = ((PsiClassType) keyType).resolve();
        if (cls == null) return false;
        String qn = cls.getQualifiedName();
        return "java.lang.String".equals(qn)
                || "java.lang.Object".equals(qn)
                || "java.lang.CharSequence".equals(qn);
    }

    private static boolean isNumericCompatibleMapKey(PsiType keyType) {
        if (keyType == null) return true;
        if (keyType instanceof PsiWildcardType) {
            PsiWildcardType w = (PsiWildcardType) keyType;
            if (w.isSuper()) {
                PsiType superBound = w.getSuperBound();
                return superBound != null && (superBound.equalsToText("java.lang.Number")
                        || superBound.equalsToText("java.lang.Object"));
            }
            return !w.isExtends() || isNumericCompatibleMapKey(w.getExtendsBound());
        }
        if (!(keyType instanceof PsiClassType)) return false;
        PsiClass cls = ((PsiClassType) keyType).resolve();
        if (cls == null) return false;
        String qn = cls.getQualifiedName();
        return "java.lang.Integer".equals(qn)
                || "java.lang.Long".equals(qn)
                || "java.lang.Short".equals(qn)
                || "java.lang.Byte".equals(qn)
                || "java.lang.Double".equals(qn)
                || "java.lang.Float".equals(qn)
                || "java.lang.Number".equals(qn)
                || "java.lang.Object".equals(qn)
                || "java.math.BigInteger".equals(qn)
                || "java.math.BigDecimal".equals(qn);
    }

    static PsiType mapValueType(PsiType mapType) {
        if (mapType == null || !InheritanceUtil.isInheritor(mapType, "java.util.Map")) return null;
        return unwrapWildcard(PsiUtil.substituteTypeParameter(mapType, "java.util.Map", 1, false));
    }

    static PsiType mapDotValueType(PsiType mapType) {
        if (mapType == null || !InheritanceUtil.isInheritor(mapType, "java.util.Map")) return null;
        PsiType keyType = PsiUtil.substituteTypeParameter(mapType, "java.util.Map", 0, false);
        if (!isStringCompatibleMapKey(keyType)) return null;
        return unwrapWildcard(PsiUtil.substituteTypeParameter(mapType, "java.util.Map", 1, false));
    }

    static PsiType resolveIndexType(PsiType ownerType, boolean indexNumeric, boolean indexString,
                                    boolean fromPlaceholder) {
        if (ownerType == null) return null;
        if (ownerType instanceof PsiArrayType) {
            if (indexString) return null;
            if (fromPlaceholder && !indexNumeric) return null;
            return ((PsiArrayType) ownerType).getComponentType();
        }
        if (InheritanceUtil.isInheritor(ownerType, "java.util.List")) {
            if (indexString) return null;
            if (fromPlaceholder && !indexNumeric) return null;
            return unwrapWildcard(PsiUtil.substituteTypeParameter(ownerType, "java.util.List", 0, false));
        }
        if (InheritanceUtil.isInheritor(ownerType, "java.util.Map")) {
            PsiType keyType = PsiUtil.substituteTypeParameter(ownerType, "java.util.Map", 0, false);
            if (fromPlaceholder) {
                if (indexNumeric) {
                    if (!isStringCompatibleMapKey(keyType) && !isNumericCompatibleMapKey(keyType)) return null;
                } else {
                    if (!isStringCompatibleMapKey(keyType)) return null;
                }
            } else if (indexString) {
                if (!isStringCompatibleMapKey(keyType)) return null;
            } else if (indexNumeric) {
                if (!isNumericCompatibleMapKey(keyType)) return null;
            } else {
                if (!isStringCompatibleMapKey(keyType) && !isNumericCompatibleMapKey(keyType)) return null;
            }
            return mapValueType(ownerType);
        }
        return null;
    }

    static Binding resolvePropertyStep(PsiType ownerType, String propName, boolean ognl) {
        if (ownerType == null || propName == null) return null;
        if (ownerType instanceof PsiArrayType) {
            return ognl && "length".equals(propName) ? new Binding(null, PsiType.INT) : null;
        }
        if (InheritanceUtil.isInheritor(ownerType, "java.util.Map")) {
            if (ognl && OgnlParser.isOgnlMapProperty(propName)) {
                return resolveOgnlMapBuiltInProperty(ownerType, propName);
            }
            PsiType valType = mapDotValueType(ownerType);
            return valType == null ? null : new Binding(null, valType);
        }
        return properties(ownerType).get(propName);
    }

    private static Binding resolveOgnlMapBuiltInProperty(PsiType mapType, String propName) {
        switch (propName) {
            case "size":
                return new Binding(null, PsiType.INT);
            case "isEmpty":
                return new Binding(null, PsiType.BOOLEAN);
            case "values": {
                Binding m = resolveMethodCall(mapType, "values");
                return m == null ? null : new Binding(null, m.type);
            }
            case "keys": {
                Binding m = resolveMethodCall(mapType, "keySet");
                return m == null ? null : new Binding(null, m.type);
            }
            default:
                return null;
        }
    }

    private static PsiType foreachItemType(PsiType sourceType) {
        if (sourceType == null) return null;
        if (sourceType instanceof PsiArrayType) {
            return ((PsiArrayType) sourceType).getComponentType();
        }
        if (InheritanceUtil.isInheritor(sourceType, "java.lang.Iterable")) {
            return unwrapWildcard(PsiUtil.substituteTypeParameter(sourceType, "java.lang.Iterable", 0, false));
        }
        if (InheritanceUtil.isInheritor(sourceType, "java.util.Map")) {
            return unwrapWildcard(PsiUtil.substituteTypeParameter(sourceType, "java.util.Map", 1, false));
        }
        return null;
    }

    private static PsiType foreachIndexType(PsiType sourceType) {
        if (sourceType == null) return null;
        if (InheritanceUtil.isInheritor(sourceType, "java.util.Map")) {
            return unwrapWildcard(PsiUtil.substituteTypeParameter(sourceType, "java.util.Map", 0, false));
        }
        return PsiType.INT;
    }

    private boolean local(XmlTag each, String attribute, PsiType type) {
        XmlAttribute a = each.getAttribute(attribute);
        if (a == null) return true;
        if (a.getValue() == null || !a.getValue().matches(NAME) || a.getValueElement() == null) return false;
        roots.put(a.getValue(), new Binding(a.getValueElement(), type));
        return true;
    }

    private Binding resolveRoot(String name, boolean ognl) {
        Binding b = roots.get(name);
        if (b != null) return b;
        if (singleMapValueType != null && !reserved(name)) {
            if (ognl && OgnlParser.isOgnlMapProperty(name)) {
                return resolveOgnlMapBuiltInProperty(parameters.get(0).getType(), name);
            }
            return new Binding(null, singleMapValueType);
        }
        return null;
    }

    PsiType resolveQualifierType(List<OgnlParser.QualifierStep> steps, boolean ognl) {
        if (steps == null || steps.isEmpty()) return null;
        OgnlParser.QualifierStep first = steps.get(0);
        if (first.kind != OgnlParser.QualifierStep.Kind.PROPERTY) return null;
        Binding current = resolveRoot(first.name, ognl);
        PsiType type = current == null ? null : current.type;
        for (int i = 1; type != null && i < steps.size(); i++) {
            OgnlParser.QualifierStep step = steps.get(i);
            switch (step.kind) {
                case INDEX:
                    type = resolveIndexType(type, step.indexNumeric, step.indexString, !ognl);
                    break;
                case METHOD_CALL: {
                    Binding b = resolveMethodCall(type, step.name, step.argCount);
                    type = b == null ? null : b.type;
                    break;
                }
                case PROPERTY: {
                    Binding b = resolvePropertyStep(type, step.name, ognl);
                    type = b == null ? null : b.type;
                    break;
                }
            }
        }
        return type;
    }

    List<ResolvedSegment> resolvePath(OgnlParser.PathRef path) {
        return resolvePath(path, true);
    }

    List<ResolvedSegment> resolvePath(OgnlParser.PathRef path, boolean ognl) {
        if (path == null || path.segments.isEmpty()) return Collections.emptyList();
        List<ResolvedSegment> out = new ArrayList<>(path.segments.size());
        OgnlParser.Segment first = path.segments.get(0);
        Binding current = resolveRoot(first.name, ognl);
        out.add(new ResolvedSegment(first, null, false, current));
        for (int i = 1; i < path.segments.size(); i++) {
            if (current == null || current.type == null) break;
            OgnlParser.Segment seg = path.segments.get(i);
            PsiType ownerType = current.type;
            boolean checkable = !seg.indexed && !seg.methodCall && ResultMapModel.isCheckableBean(ownerType);
            Binding next;
            if (seg.indexed) {
                PsiType elemType = resolveIndexType(ownerType, seg.indexNumeric, seg.indexString, !ognl);
                next = elemType == null ? null : new Binding(null, elemType);
            } else if (seg.methodCall) {
                next = resolveMethodCall(ownerType, seg.name, seg.argCount);
            } else {
                next = resolvePropertyStep(ownerType, seg.name, ognl);
            }
            out.add(new ResolvedSegment(seg, ownerType, checkable, next));
            current = next;
        }
        return out;
    }

    PsiType inferExpressionType(OgnlParser.ExprInfo expr, Project project) {
        if (expr == null) return null;
        switch (expr.kind) {
            case STRING:
                return PsiType.getJavaLangString(PsiManager.getInstance(project), GlobalSearchScope.allScope(project));
            case BOOLEAN:
                return PsiType.BOOLEAN;
            case NUMBER:
                return PsiType.LONG;
            case PATH: {
                List<ResolvedSegment> resolved = resolvePath(expr.path, true);
                if (resolved.size() != expr.path.segments.size()) return null;
                Binding last = resolved.get(resolved.size() - 1).binding;
                return last == null ? null : last.type;
            }
            case INDEX:
                return resolveIndexType(inferExpressionType(expr.base, project), false, false, false);
            default:
                return null;
        }
    }

    private static Binding resolveMethodCall(PsiType ownerType, String methodName) {
        return resolveMethodCall(ownerType, methodName, -1);
    }

    private static Binding resolveMethodCall(PsiType ownerType, String methodName, int argCount) {
        if (!(ownerType instanceof PsiClassType)) return null;
        PsiClassType.ClassResolveResult resolved = ((PsiClassType) ownerType).resolveGenerics();
        PsiClass cls = resolved.getElement();
        if (cls == null) return null;
        List<PsiMethod> matches = new ArrayList<>();
        for (PsiMethod m : cls.findMethodsByName(methodName, true)) {
            if (m.hasModifierProperty(PsiModifier.STATIC)) continue;
            if (argCount >= 0 && !acceptsArgCount(m, argCount)) continue;
            boolean overridden = false;
            for (PsiMethod other : cls.findMethodsByName(methodName, true)) {
                if (other == m || other.hasModifierProperty(PsiModifier.STATIC)) continue;
                if (MethodSignatureUtil.isSuperMethod(m, other)
                        && (argCount < 0 || acceptsArgCount(other, argCount))) {
                    overridden = true;
                    break;
                }
            }
            if (!overridden) matches.add(m);
        }
        if (matches.isEmpty()) return null;
        PsiType commonReturn = null;
        boolean firstReturn = true;
        for (PsiMethod m : matches) {
            PsiSubstitutor sub = superSubstitutor(m.getContainingClass(), cls, resolved.getSubstitutor());
            PsiType ret = unwrapWildcard(sub.substitute(m.getReturnType()));
            if (PsiType.VOID.equals(ret)) ret = null;
            if (firstReturn) {
                commonReturn = ret;
                firstReturn = false;
            } else if (!Objects.equals(commonReturn, ret)) {
                commonReturn = null;
            }
        }
        // Overloaded candidates with differing return types are not provable; even with equal return types
        // keep the inferred type but never point references to an arbitrary overload.
        PsiMethod target = matches.size() == 1 ? matches.get(0) : null;
        return new Binding(target, commonReturn);
    }

    private static boolean acceptsArgCount(PsiMethod method, int argCount) {
        int count = method.getParameterList().getParametersCount();
        if (method.isVarArgs()) return argCount >= count - 1;
        return argCount == count;
    }

    static Map<String, Binding> properties(PsiType type) {
        if (!(type instanceof PsiClassType)) return Collections.emptyMap();
        PsiClassType.ClassResolveResult resolved = ((PsiClassType) type).resolveGenerics();
        PsiClass c = resolved.getElement();
        if (c == null || c instanceof PsiTypeParameter
                || InheritanceUtil.isInheritor(type, "java.util.Map") || InheritanceUtil.isInheritor(type, "java.lang.Iterable")
                || c.getQualifiedName() == null || c.getQualifiedName().startsWith("java.")) return Collections.emptyMap();
        PsiSubstitutor baseSub = resolved.getSubstitutor();
        Map<String, Binding> result = new LinkedHashMap<>();
        for (PsiField f : c.getAllFields()) {
            if (!f.hasModifierProperty(PsiModifier.STATIC)) {
                PsiSubstitutor sub = superSubstitutor(f.getContainingClass(), c, baseSub);
                result.putIfAbsent(f.getName(), new Binding(f, sub.substitute(f.getType())));
            }
        }
        for (PsiMethod m : c.getAllMethods()) {
            if (!m.hasModifierProperty(PsiModifier.STATIC) && PropertyUtilBase.isSimplePropertyGetter(m)) {
                String name = PropertyUtilBase.getPropertyNameByGetter(m);
                if (name != null && !"class".equals(name)) {
                    PsiSubstitutor sub = superSubstitutor(m.getContainingClass(), c, baseSub);
                    result.put(name, new Binding(m, sub.substitute(m.getReturnType())));
                }
            }
        }
        if (SpringMapperModel.isMyBatisPlusWrapperType(type)) {
            PsiType stringType = PsiType.getJavaLangString(c.getManager(), c.getResolveScope());
            for (String mpProp : new String[]{
                    "customSqlSegment", "sqlSegment", "sqlSelect", "sqlSet", "sqlComment", "sqlFirst"}) {
                result.putIfAbsent(mpProp, new Binding(c, stringType));
            }
            for (String mpBool : new String[]{
                    "emptyOfWhere", "nonEmptyOfWhere", "nonEmptyOfNormal", "nonEmptyOfEntity"}) {
                result.putIfAbsent(mpBool, new Binding(c, PsiType.BOOLEAN));
            }
            PsiType entityType = PsiUtil.substituteTypeParameter(type, "com.baomidou.mybatisplus.core.conditions.Wrapper", 0, false);
            result.putIfAbsent("entity", new Binding(c, entityType));
        }
        return result;
    }

    private static PsiSubstitutor superSubstitutor(PsiClass declaring, PsiClass derived, PsiSubstitutor derivedSub) {
        if (declaring == null || declaring.equals(derived)) return derivedSub;
        return TypeConversionUtil.getSuperClassSubstitutor(declaring, derived, derivedSub);
    }
}
