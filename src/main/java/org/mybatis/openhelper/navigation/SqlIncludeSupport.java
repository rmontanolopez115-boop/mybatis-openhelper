package org.mybatis.openhelper.navigation;

import com.intellij.ide.highlighter.JavaFileType;
import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiElement;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiMethod;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.*;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Resolves static {@code <sql>} / {@code <include>} call sites (same-file and cross-file,
 * short and qualified names, static nesting, cycle truncation) for parameter scoping,
 * conservative diagnostics, and all-or-nothing alias refactoring.
 */
final class SqlIncludeSupport {
    static final int MAX_INCLUDE_DEPTH = 16;
    static final int MAX_CALL_CHAINS = 64;
    private static final String PROPERTY_NAME_PATTERN = "[a-zA-Z_][a-zA-Z_0-9_-]*(?:\\.[a-zA-Z_][a-zA-Z_0-9_-]*)*";

    static final class IncludeProperty {
        final String name;
        final String rawValue;
        final XmlAttributeValue declaration;

        IncludeProperty(String name, String rawValue, XmlAttributeValue declaration) {
            this.name = name;
            this.rawValue = rawValue;
            this.declaration = declaration;
        }
    }

    static final class StaticInclude {
        final XmlTag targetSql;
        final Map<String, IncludeProperty> properties;

        StaticInclude(XmlTag targetSql, Map<String, IncludeProperty> properties) {
            this.targetSql = targetSql;
            this.properties = properties;
        }
    }

    static final class CallHop {
        final XmlTag container;
        final XmlTag includeTag;

        CallHop(XmlTag container, XmlTag includeTag) {
            this.container = container;
            this.includeTag = includeTag;
        }
    }

    static final class CallChain {
        final XmlTag statement;
        final PsiMethod method;
        final List<CallHop> hops;

        CallChain(XmlTag statement, PsiMethod method, List<CallHop> hops) {
            this.statement = statement;
            this.method = method;
            this.hops = hops;
        }
    }

    static final class FragmentCallAnalysis {
        final List<CallChain> chains = new ArrayList<>();
        final Set<XmlTag> directCallers = new LinkedHashSet<>();
        final Set<XmlTag> callerStatements = new LinkedHashSet<>();
        final Set<PsiMethod> callerMethods = new LinkedHashSet<>();
        boolean hasUntrustedCaller;
        boolean hasCycle;

        boolean allCallersKnown() {
            return !chains.isEmpty() && !hasUntrustedCaller && !hasCycle;
        }

        @Nullable
        PsiMethod exclusiveMethod() {
            return allCallersKnown() && callerMethods.size() == 1 ? callerMethods.iterator().next() : null;
        }
    }

    private SqlIncludeSupport() {}

    static boolean isTopLevelSql(@Nullable XmlTag tag) {
        return MapperStatements.isMapperTag(tag) && "sql".equals(tag.getName())
                && MapperStatements.isMapper(tag.getParentTag());
    }

    static boolean isIncludeTag(@Nullable XmlTag tag) {
        return MapperStatements.isMapperTag(tag) && "include".equals(tag.getName());
    }

    static boolean isIncludePropertyValueAttribute(@Nullable XmlAttribute attribute) {
        if (attribute == null || !"value".equals(attribute.getName()) || !attribute.getNamespace().isEmpty()) {
            return false;
        }
        XmlTag tag = attribute.getParent();
        if (tag == null || !"property".equals(tag.getName()) || !MapperStatements.isMapperTag(tag)) return false;
        return isIncludeTag(tag.getParentTag());
    }

    private static final java.util.regex.Pattern PROPERTY_REFERENCE =
            java.util.regex.Pattern.compile("\\$\\{([a-zA-Z_][a-zA-Z_0-9.-]*)}");

    /**
     * Returns true only when every property declared on the include is referenced as {@code ${name}}
     * somewhere in the included fragment (including nested static includes). Used as a fail-closed
     * guard so unreferenced property declarations stay declined for alias insertion.
     */
    static boolean propertiesUsedInSubtree(@NotNull XmlTag root, @NotNull Set<String> requiredNames,
                                           @NotNull Map<String, ParameterModel.IncludeProp> activeProps) {
        if (requiredNames.isEmpty()) return true;
        Set<String> found = new HashSet<>();
        Set<String> stack = new HashSet<>();
        String rootKey = sqlKey(root);
        if (rootKey != null) stack.add(rootKey);
        if (!scanPropertyUses(root, activeProps, stack, found, 0)) return false;
        return found.containsAll(requiredNames);
    }

    private static boolean scanPropertyUses(@NotNull XmlTag container,
                                            @NotNull Map<String, ParameterModel.IncludeProp> activeProps,
                                            @NotNull Set<String> stack, @NotNull Set<String> found, int depth) {
        if (depth > MAX_INCLUDE_DEPTH) return false;
        for (PsiElement child = container.getFirstChild(); child != null; child = child.getNextSibling()) {
            ProgressManager.checkCanceled();
            if (child instanceof XmlText) {
                collectPropertyNames(child.getText(), found);
                continue;
            }
            if (!(child instanceof XmlTag)) continue;
            XmlTag tag = (XmlTag) child;
            if (!MapperStatements.isMapperTag(tag)) return false;
            if (isIncludeTag(tag)) {
                for (XmlAttribute attr : tag.getAttributes()) {
                    if (attr.getValue() != null) collectPropertyNames(attr.getValue(), found);
                }
                for (XmlTag prop : tag.getSubTags()) {
                    if (!"property".equals(prop.getName())) continue;
                    for (XmlAttribute attr : prop.getAttributes()) {
                        if (attr.getValue() != null) collectPropertyNames(attr.getValue(), found);
                    }
                }
                StaticInclude staticInc = resolveStaticInclude(tag);
                if (staticInc == null) return false;
                Map<String, ParameterModel.IncludeProp> nextProps =
                        overlayProperties(activeProps, staticInc.properties);
                if (nextProps == null) return false;
                XmlTag target = staticInc.targetSql;
                String key = sqlKey(target);
                if (key == null || !stack.add(key)) return false;
                try {
                    if (!scanPropertyUses(target, nextProps, stack, found, depth + 1)) return false;
                } finally {
                    stack.remove(key);
                }
            } else if (ParameterModel.DYNAMIC.contains(tag.getName()) || KeyPropertySupport.isSelectKeyTag(tag)) {
                for (XmlAttribute attr : tag.getAttributes()) {
                    if (attr.getValue() != null) collectPropertyNames(attr.getValue(), found);
                }
                if (!scanPropertyUses(tag, activeProps, stack, found, depth)) return false;
            } else {
                return false;
            }
        }
        return true;
    }

    private static void collectPropertyNames(String text, Set<String> found) {
        if (text == null || !text.contains("${")) return;
        java.util.regex.Matcher matcher = PROPERTY_REFERENCE.matcher(text);
        while (matcher.find()) {
            found.add(matcher.group(1));
        }
    }

    static boolean hasIncludePropertyOrSubtags(@NotNull XmlTag includeTag) {
        return includeTag.getSubTags().length > 0;
    }

    @Nullable
    static String sqlKey(@Nullable XmlTag sqlTag) {
        if (!isTopLevelSql(sqlTag)) return null;
        XmlTag mapper = sqlTag.getParentTag();
        String ns = mapper == null ? null : mapper.getAttributeValue("namespace");
        if (ns == null || ns.isBlank() || ns.contains("${") || ns.contains("#{")) return null;
        String id = sqlTag.getAttributeValue("id");
        if (id == null || id.isBlank() || id.contains(".") || id.contains("${") || id.contains("#{")
                || !id.trim().equals(id)) {
            return null;
        }
        return ns.trim() + "." + id;
    }

    static boolean isSameSqlDefinition(@Nullable XmlTag a, @Nullable XmlTag b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        String keyA = sqlKey(a);
        String keyB = sqlKey(b);
        if (keyA == null || !keyA.equals(keyB)) return false;
        PsiFile fa = a.getContainingFile();
        PsiFile fb = b.getContainingFile();
        if (fa == null || fb == null || fa.getOriginalFile() != fb.getOriginalFile()) return false;
        return countSqlById(a.getParentTag(), a.getAttributeValue("id")) == 1
                && countSqlById(b.getParentTag(), b.getAttributeValue("id")) == 1;
    }

    private static int countSqlById(@Nullable XmlTag mapper, @Nullable String id) {
        if (mapper == null || id == null) return 0;
        int count = 0;
        for (XmlTag sub : mapper.getSubTags()) {
            if ("sql".equals(sub.getName()) && MapperStatements.isMapperTag(sub) && id.equals(sub.getAttributeValue("id"))) {
                count++;
            }
        }
        return count;
    }

    static boolean isUniqueSqlFragment(@Nullable XmlTag sqlTag) {
        if (sqlTag == null || !sqlTag.isValid()) return false;
        if (sqlTag.getAttribute("lang") != null || sqlTag.getAttribute("databaseId") != null
                || PsiTreeUtil.hasErrorElements(sqlTag)) {
            return false;
        }
        String key = sqlKey(sqlTag);
        if (key == null) return false;
        String id = sqlTag.getAttributeValue("id");
        if (countSqlById(sqlTag.getParentTag(), id) != 1) return false;
        List<XmlAttributeValue> targets = XmlIdReferences.resolveIdTargets(sqlTag, "sql", id);
        if (targets.size() != 1) return false;
        XmlTag resolved = XmlIdReferences.tagOf(targets.get(0));
        return isSameSqlDefinition(resolved, sqlTag);
    }

    /**
     * Resolves a statically verifiable {@code <include refid="...">} with zero or more static
     * {@code <property name="..." value="..."/>} children to a unique valid {@code <sql>} fragment.
     * Fails closed on non-property subtags, non-whitespace text children, duplicate/malformed properties,
     * {@code #{...}} inside property values, dynamic {@code refid}, or ambiguous/invalid targets.
     */
    @Nullable
    static StaticInclude resolveStaticInclude(@Nullable XmlTag includeTag) {
        if (!isIncludeTag(includeTag) || !includeTag.isValid()) return null;
        if (PsiTreeUtil.hasErrorElements(includeTag)) return null;
        for (XmlAttribute attr : includeTag.getAttributes()) {
            if (!"refid".equals(attr.getName())
                    && (attr.getText().contains("#{") || attr.getText().contains("${"))) {
                return null;
            }
        }
        Map<String, IncludeProperty> properties = extractStaticProperties(includeTag);
        if (properties == null) return null;

        String refid = includeTag.getAttributeValue("refid");
        if (refid == null || refid.isBlank() || refid.contains("${") || refid.contains("#{")) return null;
        List<XmlAttributeValue> targets = XmlIdReferences.resolveIdTargets(includeTag, "sql", refid);
        if (targets.size() != 1) return null;
        XmlTag target = XmlIdReferences.tagOf(targets.get(0));
        if (!isTopLevelSql(target)) return null;

        // During completion IDEA operates on a dummy copy of the active file; map same-file target to the live copy.
        PsiFile incFile = includeTag.getContainingFile();
        if (incFile != null && incFile != incFile.getOriginalFile()
                && target.getContainingFile() == incFile.getOriginalFile()) {
            XmlTag liveTarget = findUniqueSqlInFile(incFile, target.getAttributeValue("id"));
            if (liveTarget != null) {
                target = liveTarget;
            }
        }
        return isUniqueSqlFragment(target) ? new StaticInclude(target, properties) : null;
    }

    @Nullable
    static XmlTag resolveCleanStaticInclude(@Nullable XmlTag includeTag) {
        StaticInclude resolved = resolveStaticInclude(includeTag);
        return resolved == null ? null : resolved.targetSql;
    }

    @Nullable
    private static Map<String, IncludeProperty> extractStaticProperties(@NotNull XmlTag includeTag) {
        for (PsiElement child = includeTag.getFirstChild(); child != null; child = child.getNextSibling()) {
            if (child instanceof XmlText && !child.getText().isBlank()) {
                return null;
            }
        }
        XmlTag[] subTags = includeTag.getSubTags();
        if (subTags.length == 0) return Collections.emptyMap();
        Map<String, IncludeProperty> props = new LinkedHashMap<>();
        for (XmlTag sub : subTags) {
            if (!"property".equals(sub.getName()) || !MapperStatements.isMapperTag(sub)) return null;
            if (sub.getSubTags().length > 0 || PsiTreeUtil.hasErrorElements(sub)) return null;
            for (PsiElement c = sub.getFirstChild(); c != null; c = c.getNextSibling()) {
                if (c instanceof XmlText && !c.getText().isBlank()) return null;
            }
            XmlAttribute nameAttr = sub.getAttribute("name");
            XmlAttribute valAttr = sub.getAttribute("value");
            if (nameAttr == null || nameAttr.getValueElement() == null || valAttr == null || valAttr.getValue() == null) {
                return null;
            }
            for (XmlAttribute attr : sub.getAttributes()) {
                String attrName = attr.getName();
                if (!"name".equals(attrName) && !"value".equals(attrName)
                        && (attr.getText().contains("#{") || attr.getText().contains("${"))) {
                    return null;
                }
            }
            XmlAttributeValue nameValElem = nameAttr.getValueElement();
            String rawNameInner = com.intellij.psi.ElementManipulators.getValueTextRange(nameValElem)
                    .substring(nameValElem.getText());
            String name = nameAttr.getValue();
            if (name == null || !name.equals(rawNameInner) || !name.matches(PROPERTY_NAME_PATTERN)) {
                return null;
            }
            String rawVal = valAttr.getValue();
            if (rawVal.contains("#{")) return null;
            if (props.put(name, new IncludeProperty(name, rawVal, nameValElem)) != null) {
                return null; // duplicate property declaration on the same <include>
            }
        }
        return props;
    }

    /**
     * Overlays {@code declared} static {@code <property>} definitions onto {@code parentProps},
     * expanding any {@code ${outerProp}} references strictly from {@code parentProps}.
     * Returns {@code null} if any property value has an unresolved/dynamic {@code ${...}},
     * {@code #{...}}, or stray brace syntax.
     */
    @Nullable
    static Map<String, ParameterModel.IncludeProp> overlayProperties(
            @NotNull Map<String, ParameterModel.IncludeProp> parentProps,
            @NotNull Map<String, IncludeProperty> declared) {
        // Callers replace their current scope in place, even for an include with no local properties.
        Map<String, ParameterModel.IncludeProp> next = new LinkedHashMap<>(parentProps);
        for (IncludeProperty prop : declared.values()) {
            String resolved = resolveStaticPropertyValue(prop.rawValue, parentProps);
            if (resolved == null) return null;
            next.put(prop.name, new ParameterModel.IncludeProp(prop.name, resolved, prop.declaration));
        }
        return next;
    }

    @Nullable
    static String resolveStaticPropertyValue(@Nullable String rawValue,
                                             @NotNull Map<String, ParameterModel.IncludeProp> parentProps) {
        if (rawValue == null || rawValue.contains("#{")) return null;
        StringBuilder out = new StringBuilder(rawValue.length());
        int n = rawValue.length();
        int i = 0;
        while (i < n) {
            char c = rawValue.charAt(i);
            if (c == '$' && i + 1 < n && rawValue.charAt(i + 1) == '{') {
                int close = rawValue.indexOf('}', i + 2);
                if (close < 0) return null;
                String key = rawValue.substring(i + 2, close);
                if (key.isEmpty() || key.contains("{") || key.contains("$")) return null;
                ParameterModel.IncludeProp parent = parentProps.get(key);
                if (parent == null) return null;
                out.append(parent.resolvedValue);
                i = close + 1;
            } else if (c == '{' || c == '}') {
                return null;
            } else {
                out.append(c);
                i++;
            }
        }
        String result = out.toString();
        if (result.contains("#{") || result.contains("${") || result.contains("{") || result.contains("}")) {
            return null;
        }
        return result;
    }

    private static boolean verifyChainProperties(@NotNull List<CallHop> hops) {
        Map<String, ParameterModel.IncludeProp> props = Collections.emptyMap();
        for (CallHop hop : hops) {
            StaticInclude staticInc = resolveStaticInclude(hop.includeTag);
            if (staticInc == null) return false;
            props = overlayProperties(props, staticInc.properties);
            if (props == null) return false;
        }
        return true;
    }

    @Nullable
    private static XmlTag findUniqueSqlInFile(@NotNull PsiFile file, @Nullable String id) {
        if (!(file instanceof XmlFile) || id == null) return null;
        XmlDocument doc = ((XmlFile) file).getDocument();
        XmlTag root = doc == null ? null : doc.getRootTag();
        if (!MapperStatements.isMapper(root)) return null;
        XmlTag found = null;
        for (XmlTag sub : root.getSubTags()) {
            if ("sql".equals(sub.getName()) && MapperStatements.isMapperTag(sub) && id.equals(sub.getAttributeValue("id"))) {
                if (found != null) return null;
                found = sub;
            }
        }
        return found;
    }

    static boolean hasUncommittedProjectXmlOrJava(@NotNull Project project) {
        if (project.isDisposed()) return true;
        FileDocumentManager fdm = FileDocumentManager.getInstance();
        PsiDocumentManager psiDocManager = PsiDocumentManager.getInstance(project);
        GlobalSearchScope projectScope = GlobalSearchScope.projectScope(project);
        for (Document doc : fdm.getUnsavedDocuments()) {
            VirtualFile vf = fdm.getFile(doc);
            if (vf == null || !vf.isValid()) continue;
            if (vf.getFileType() != XmlFileType.INSTANCE && vf.getFileType() != JavaFileType.INSTANCE) continue;
            if (!projectScope.contains(vf)) continue;
            if (psiDocManager.isUncommited(doc)) return true;
        }
        return false;
    }

    /**
     * Collects all transitively included static {@code <sql>} fragments reachable from {@code root}.
     * Returns {@code true} only if every {@code <include>} encountered is clean, static, unique, and acyclic.
     */
    static boolean collectTransitiveStaticSqlFragments(@Nullable XmlTag root, @NotNull Set<XmlTag> out) {
        return collectTransitiveStaticSqlFragments(root, out, Collections.emptyMap());
    }

    static boolean collectTransitiveStaticSqlFragments(@Nullable XmlTag root, @NotNull Set<XmlTag> out,
                                                       @NotNull Map<String, ParameterModel.IncludeProp> activeProps) {
        if (root == null) return false;
        Set<String> stack = new HashSet<>();
        String rootKey = sqlKey(root);
        if (rootKey != null) stack.add(rootKey);
        return collectTransitiveRec(root, out, activeProps, stack, 0);
    }

    private static boolean collectTransitiveRec(@NotNull XmlTag container, @NotNull Set<XmlTag> out,
                                                @NotNull Map<String, ParameterModel.IncludeProp> activeProps,
                                                @NotNull Set<String> stack, int depth) {
        if (depth > MAX_INCLUDE_DEPTH) return false;
        boolean allClean = true;
        for (XmlTag tag : container.getSubTags()) {
            ProgressManager.checkCanceled();
            if (isIncludeTag(tag)) {
                StaticInclude resolved = resolveStaticInclude(tag);
                if (resolved == null) {
                    allClean = false;
                    continue;
                }
                Map<String, ParameterModel.IncludeProp> nextProps = overlayProperties(activeProps, resolved.properties);
                if (nextProps == null) {
                    allClean = false;
                    continue;
                }
                XmlTag target = resolved.targetSql;
                String key = sqlKey(target);
                if (key == null || !stack.add(key)) {
                    allClean = false;
                    continue;
                }
                out.add(target);
                if (!collectTransitiveRec(target, out, nextProps, stack, depth + 1)) {
                    allClean = false;
                }
                stack.remove(key);
            } else if (MapperStatements.isMapperTag(tag)
                    && (ParameterModel.DYNAMIC.contains(tag.getName()) || KeyPropertySupport.isSelectKeyTag(tag))) {
                if (!collectTransitiveRec(tag, out, activeProps, stack, depth)) {
                    allClean = false;
                }
            }
        }
        return allClean;
    }

    @NotNull
    static FragmentCallAnalysis analyzeFragmentCallers(@NotNull XmlTag sqlTag) {
        FragmentCallAnalysis analysis = new FragmentCallAnalysis();
        if (!isUniqueSqlFragment(sqlTag)) {
            analysis.hasUntrustedCaller = true;
            return analysis;
        }
        Project project = sqlTag.getProject();
        if (MapperIndex.hasDynamicOrInvalidInclude(project)
                || MapperIndex.hasMalformedMapperXml(project)
                || hasUncommittedProjectXmlOrJava(project)) {
            analysis.hasUntrustedCaller = true;
        }

        PsiFile contextFile = sqlTag.getContainingFile();
        if (contextFile != null && contextFile != contextFile.getOriginalFile()) {
            if (PsiTreeUtil.hasErrorElements(contextFile) || hasDynamicOrInvalidIncludeInFile(contextFile)) {
                analysis.hasUntrustedCaller = true;
            }
        }

        String rootKey = sqlKey(sqlTag);
        if (rootKey == null) {
            analysis.hasUntrustedCaller = true;
            return analysis;
        }
        Set<String> visitedKeys = new HashSet<>();
        visitedKeys.add(rootKey);
        Deque<CallHop> suffix = new ArrayDeque<>();
        traceCallers(sqlTag, rootKey, contextFile, visitedKeys, suffix, 0, analysis, true);
        return analysis;
    }

    private static void traceCallers(@NotNull XmlTag currentSql, @NotNull String currentKey,
                                     @Nullable PsiFile contextFile, @NotNull Set<String> visitedKeys,
                                     @NotNull Deque<CallHop> suffix, int depth,
                                     @NotNull FragmentCallAnalysis analysis, boolean direct) {
        ProgressManager.checkCanceled();
        List<XmlTag> candidates = findIncludeCallers(currentSql, currentKey, contextFile);
        for (XmlTag inc : candidates) {
            ProgressManager.checkCanceled();
            if (!inc.isValid()) continue;
            String refid = inc.getAttributeValue("refid");
            List<XmlAttributeValue> targets = XmlIdReferences.resolveIdTargets(inc, "sql", refid);
            if (targets.size() > 1) {
                analysis.hasUntrustedCaller = true;
                continue;
            }
            if (targets.isEmpty()) continue;
            XmlTag resolved = XmlIdReferences.tagOf(targets.get(0));
            if (!isSameSqlDefinition(resolved, currentSql)) {
                // Belongs to a different module's <sql> with the same key.
                continue;
            }

            if (direct) {
                analysis.directCallers.add(inc);
            }
            if (resolveStaticInclude(inc) == null) {
                analysis.hasUntrustedCaller = true;
                continue;
            }

            XmlTag top = enclosingStatementOrSqlForInclude(inc);
            if (top == null) {
                analysis.hasUntrustedCaller = true;
                continue;
            }

            if (MapperStatements.isStatement(top)) {
                if (top.getAttribute("lang") != null || !MapperStatements.isMapper(top.getParentTag())
                        || PsiTreeUtil.hasErrorElements(top)) {
                    analysis.hasUntrustedCaller = true;
                    continue;
                }
                XmlAttribute idAttr = top.getAttribute("id");
                if (idAttr == null || idAttr.getValueElement() == null) {
                    analysis.hasUntrustedCaller = true;
                    continue;
                }
                Set<PsiMethod> methods = MapperStatements.methods(idAttr.getValueElement());
                if (methods.size() != 1) {
                    analysis.hasUntrustedCaller = true;
                    continue;
                }
                PsiMethod method = methods.iterator().next();
                if (ParameterModel.forMethod(method) == null) {
                    analysis.hasUntrustedCaller = true;
                    continue;
                }
                if (analysis.chains.size() >= MAX_CALL_CHAINS) {
                    analysis.hasUntrustedCaller = true;
                    return;
                }
                List<CallHop> hops = new ArrayList<>(suffix.size() + 1);
                hops.add(new CallHop(top, inc));
                hops.addAll(suffix);
                if (!verifyChainProperties(hops)) {
                    analysis.hasUntrustedCaller = true;
                    continue;
                }
                analysis.chains.add(new CallChain(top, method, hops));
                analysis.callerStatements.add(top);
                analysis.callerMethods.add(method);
            } else if (isTopLevelSql(top)) {
                if (!isUniqueSqlFragment(top)) {
                    analysis.hasUntrustedCaller = true;
                    continue;
                }
                String outerKey = sqlKey(top);
                if (outerKey == null) {
                    analysis.hasUntrustedCaller = true;
                    continue;
                }
                if (depth >= MAX_INCLUDE_DEPTH || !visitedKeys.add(outerKey)) {
                    analysis.hasCycle = true;
                    continue;
                }
                int chainsBefore = analysis.chains.size();
                boolean cycleBefore = analysis.hasCycle;
                suffix.addFirst(new CallHop(top, inc));
                traceCallers(top, outerKey, contextFile, visitedKeys, suffix, depth + 1, analysis, false);
                suffix.removeFirst();
                visitedKeys.remove(outerKey);
                if (analysis.chains.size() == chainsBefore && analysis.hasCycle == cycleBefore) {
                    // Unreferenced outer <sql> fragment calls this fragment; fail closed as unknown caller.
                    analysis.hasUntrustedCaller = true;
                }
            } else {
                analysis.hasUntrustedCaller = true;
            }
        }
    }

    @Nullable
    private static XmlTag enclosingStatementOrSqlForInclude(@NotNull XmlTag includeTag) {
        XmlTag tag = includeTag.getParentTag();
        while (tag != null && !MapperStatements.isStatement(tag) && !isTopLevelSql(tag)) {
            if (!MapperStatements.isMapperTag(tag)
                    || (!ParameterModel.DYNAMIC.contains(tag.getName()) && !KeyPropertySupport.isSelectKeyTag(tag))) {
                return null;
            }
            tag = tag.getParentTag();
        }
        return tag;
    }

    @NotNull
    private static List<XmlTag> findIncludeCallers(@NotNull XmlTag sqlTag, @NotNull String key,
                                                   @Nullable PsiFile contextFile) {
        Project project = sqlTag.getProject();
        List<XmlTag> indexed = MapperIndex.includesForKey(project, key);
        if (contextFile == null || contextFile == contextFile.getOriginalFile()) {
            return indexed;
        }
        PsiFile origFile = contextFile.getOriginalFile();
        List<XmlTag> combined = new ArrayList<>(indexed.size() + 2);
        for (XmlTag inc : indexed) {
            if (inc.isValid() && inc.getContainingFile() != origFile) {
                combined.add(inc);
            }
        }
        if (contextFile instanceof XmlFile) {
            XmlDocument doc = ((XmlFile) contextFile).getDocument();
            XmlTag root = doc == null ? null : doc.getRootTag();
            if (MapperStatements.isMapper(root)) {
                String ns = root.getAttributeValue("namespace");
                if (ns != null && !ns.isBlank() && !ns.contains("${") && !ns.contains("#{")) {
                    String trimmedNs = ns.trim();
                    for (XmlTag tag : PsiTreeUtil.findChildrenOfType(root, XmlTag.class)) {
                        if (!isIncludeTag(tag)) continue;
                        String refid = tag.getAttributeValue("refid");
                        if (refid == null || refid.isBlank() || refid.contains("${") || refid.contains("#{")) continue;
                        String trimmed = refid.trim();
                        String incKey = trimmed.contains(".") ? trimmed : trimmedNs + "." + trimmed;
                        if (key.equals(incKey)) {
                            combined.add(tag);
                        }
                    }
                }
            }
        }
        return combined;
    }

    private static boolean hasDynamicOrInvalidIncludeInFile(@NotNull PsiFile file) {
        if (!(file instanceof XmlFile)) return false;
        XmlDocument doc = ((XmlFile) file).getDocument();
        XmlTag root = doc == null ? null : doc.getRootTag();
        if (!MapperStatements.isMapper(root)) return false;
        for (XmlTag tag : PsiTreeUtil.findChildrenOfType(root, XmlTag.class)) {
            if (!isIncludeTag(tag)) continue;
            String refid = tag.getAttributeValue("refid");
            if (refid == null || refid.isBlank() || refid.contains("${") || refid.contains("#{")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Checks whether {@code position} sits inside a valid top-level statement or {@code <sql>} fragment
     * (walking only through supported MyBatis dynamic tags).
     */
    @Nullable
    static XmlTag enclosingStatementOrSql(@Nullable PsiElement position) {
        XmlTag tag = PsiTreeUtil.getParentOfType(position, XmlTag.class, false);
        while (tag != null && !MapperStatements.isStatement(tag) && !isTopLevelSql(tag)) {
            if (!MapperStatements.isMapperTag(tag)
                    || (!ParameterModel.DYNAMIC.contains(tag.getName()) && !KeyPropertySupport.isSelectKeyTag(tag))) {
                return null;
            }
            tag = tag.getParentTag();
        }
        if (tag == null || tag.getAttribute("lang") != null || !MapperStatements.isMapper(tag.getParentTag())) {
            return null;
        }
        return tag;
    }
}
