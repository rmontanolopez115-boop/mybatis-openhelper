package org.mybatis.openhelper.navigation;

import com.intellij.ide.highlighter.JavaFileType;
import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectRootModificationTracker;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.util.ModificationTracker;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.PsiSearchHelper;
import com.intellij.psi.search.UsageSearchContext;
import com.intellij.psi.search.searches.AnnotatedElementsSearch;
import com.intellij.psi.search.searches.ClassInheritorsSearch;
import com.intellij.psi.util.*;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlDocument;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Conservative usage analysis for MyBatis mapper XML statements, {@code <resultMap>} definitions,
 * and {@code <sql>} fragments. Fails closed on syntax errors, dynamic/uncertain references,
 * duplicate definitions, {@code databaseId} variants, uncommitted edits, ambiguous namespaces,
 * nested XML {@code select} references ({@code association}/{@code collection}/{@code arg}/{@code idArg}),
 * Java {@code @ResultMap}, or {@code SqlSession} string-literal invocations.
 */
final class MapperUsageAnalyzer {
    private static final String RESULT_MAP_ANNOTATION = "org.apache.ibatis.annotations.ResultMap";
    private static final Set<String> NESTED_RESULT_MAP_HOLDERS = Set.of("association", "collection", "case");
    private static final Key<CachedValue<UsageSnapshot>> USAGE_CACHE = Key.create("mybatis.openhelper.usageSnapshot");

    enum UnusedKind {
        STATEMENT("statement"),
        RESULT_MAP("resultMap"),
        SQL_FRAGMENT("sql fragment");

        final String label;

        UnusedKind(String label) {
            this.label = label;
        }
    }

    private static final class UsageSnapshot {
        final Set<String> usedResultMaps = new HashSet<>();
        final Set<String> usedSqlFragments = new HashSet<>();
        final Set<String> usedStatements = new HashSet<>();
        final Set<String> usedStatementShortNames = new HashSet<>();
        final Set<String> unsafeStatements = new HashSet<>();
        final Set<String> unsafeResultMaps = new HashSet<>();
        final Set<String> unsafeSqlFragments = new HashSet<>();
        boolean globallyUnsafeResultMaps;
        boolean globallyUnsafeSql;
        boolean globallyUnsafeStatements;

        void markAllGloballyUnsafe() {
            globallyUnsafeResultMaps = true;
            globallyUnsafeSql = true;
            globallyUnsafeStatements = true;
        }
    }

    private MapperUsageAnalyzer() {}

    @Nullable
    static UnusedKind classifyUnused(@Nullable XmlTag tag) {
        if (!MapperStatements.isMapperTag(tag)) return null;
        PsiFile containingFile = tag.getContainingFile();
        if (!(containingFile instanceof XmlFile) || PsiTreeUtil.hasErrorElements(containingFile)) return null;
        XmlTag mapper = tag.getParentTag();
        if (!MapperStatements.isMapper(mapper)) return null;
        if (PsiTreeUtil.hasErrorElements(mapper)) return null;

        Project project = tag.getProject();
        if (hasUncommittedDocument(project, containingFile)) return null;

        String namespace = mapper.getAttributeValue("namespace");
        if (namespace == null || namespace.isBlank() || containsDynamicExpr(namespace)) return null;
        namespace = namespace.trim();

        XmlAttribute idAttr = tag.getAttribute("id");
        if (idAttr == null || idAttr.getValue() == null || idAttr.getValueElement() == null) return null;
        String id = idAttr.getValue();
        if (id.isBlank() || containsDynamicExpr(id) || !id.trim().equals(id)) return null;

        if (MapperStatements.isStatement(tag)) {
            return isUnusedStatement(tag, project, namespace, id) ? UnusedKind.STATEMENT : null;
        }
        if ("resultMap".equals(tag.getName())) {
            if (id.contains(".")) return null;
            UsageSnapshot snapshot = usageSnapshot(project);
            String key = namespace + "." + id;
            if (snapshot.globallyUnsafeResultMaps || snapshot.unsafeResultMaps.contains(key)) return null;
            return snapshot.usedResultMaps.contains(key) ? null : UnusedKind.RESULT_MAP;
        }
        if ("sql".equals(tag.getName())) {
            if (id.contains(".") || tag.getAttribute("databaseId") != null) return null;
            UsageSnapshot snapshot = usageSnapshot(project);
            String key = namespace + "." + id;
            if (snapshot.globallyUnsafeSql || snapshot.unsafeSqlFragments.contains(key)) return null;
            return snapshot.usedSqlFragments.contains(key) ? null : UnusedKind.SQL_FRAGMENT;
        }
        return null;
    }

    static boolean safeDelete(@Nullable XmlTag tag) {
        if (tag == null || !tag.isValid() || !tag.isWritable() || !tag.getManager().isInProject(tag)) {
            return false;
        }
        if (classifyUnused(tag) == null) return false;
        tag.delete();
        return true;
    }

    private static boolean isUnusedStatement(@NotNull XmlTag tag, @NotNull Project project,
                                             @NotNull String namespace, @NotNull String id) {
        if (id.contains(".")) return false;
        if (tag.getAttribute("databaseId") != null) return false;

        UsageSnapshot snapshot = usageSnapshot(project);
        String qualifiedId = namespace + "." + id;
        if (snapshot.globallyUnsafeStatements || snapshot.unsafeStatements.contains(qualifiedId)) {
            return false;
        }
        if (snapshot.usedStatements.contains(qualifiedId) || snapshot.usedStatementShortNames.contains(id)) {
            return false;
        }

        PsiClass owner = MapperStatements.findMapper(tag, namespace);
        if (owner == null) {
            // Fail closed when namespace does not uniquely resolve to a project Java interface.
            return false;
        }
        PsiFile ownerFile = owner.getContainingFile();
        if (ownerFile == null || PsiTreeUtil.hasErrorElements(ownerFile) || hasUncommittedDocument(project, ownerFile)) {
            return false;
        }
        if (!MapperStatements.visibleMethods(owner, id).isEmpty()) {
            return false;
        }
        // Protect PageHelper custom count statements (<baseId>_COUNT) when PageHelper is available
        // and the companion base statement is mapped to a visible method on owner.
        if (id.endsWith("_COUNT") && id.length() > "_COUNT".length()
                && PaginationGenerator.isPageHelperAvailable(owner)) {
            String baseId = id.substring(0, id.length() - "_COUNT".length());
            if (!MapperStatements.visibleMethods(owner, baseId).isEmpty()
                    && MapperIndex.contains(project, namespace, baseId)) {
                return false;
            }
        }
        return !hasJavaStringReference(project, namespace, id, owner.getName());
    }

    private static boolean hasUncommittedDocument(@NotNull Project project, @NotNull PsiFile file) {
        VirtualFile vf = file.getVirtualFile();
        if (vf == null) return false;
        Document doc = FileDocumentManager.getInstance().getCachedDocument(vf);
        return doc != null && PsiDocumentManager.getInstance(project).isUncommited(doc);
    }

    private static boolean hasJavaStringReference(@NotNull Project project, @NotNull String namespace,
                                                  @NotNull String id, @Nullable String mapperSimpleName) {
        GlobalSearchScope projectScope = GlobalSearchScope.projectScope(project);
        GlobalSearchScope javaScope = GlobalSearchScope.getScopeRestrictedByFileTypes(
                projectScope, JavaFileType.INSTANCE);
        Set<VirtualFile> files = new LinkedHashSet<>();
        PsiSearchHelper.getInstance(project).processCandidateFilesForText(
                javaScope, UsageSearchContext.IN_STRINGS, true, id, vf -> {
                    files.add(vf);
                    return true;
                });

        FileDocumentManager fdm = FileDocumentManager.getInstance();
        PsiDocumentManager psiDocManager = PsiDocumentManager.getInstance(project);
        PsiFileFactory fileFactory = PsiFileFactory.getInstance(project);
        Set<VirtualFile> uncommittedHandled = new HashSet<>();

        String qualifiedId = namespace + "." + id;
        String suffix = "." + id;
        PsiConstantEvaluationHelper evaluator = JavaPsiFacade.getInstance(project).getConstantEvaluationHelper();

        for (Document doc : fdm.getUnsavedDocuments()) {
            ProgressManager.checkCanceled();
            VirtualFile vf = fdm.getFile(doc);
            if (vf == null || !vf.isValid() || vf.getFileType() != JavaFileType.INSTANCE
                    || !projectScope.contains(vf)) {
                continue;
            }
            if (psiDocManager.isUncommited(doc)) {
                uncommittedHandled.add(vf);
                String text = doc.getText();
                if (!text.contains(id)) continue;
                PsiFile parsed = fileFactory.createFileFromText(vf.getName(), JavaFileType.INSTANCE, text);
                if (!(parsed instanceof PsiJavaFile) || PsiTreeUtil.hasErrorElements(parsed)) {
                    // Fail closed when an uncommitted Java file mentioning the statement id has syntax errors.
                    return true;
                }
                if (javaFileReferencesStatement((PsiJavaFile) parsed, text, qualifiedId, id, suffix,
                        mapperSimpleName, evaluator)) {
                    return true;
                }
            } else if (doc.getText().contains(id)) {
                files.add(vf);
            }
        }

        if (files.isEmpty()) return false;

        PsiManager psiManager = PsiManager.getInstance(project);
        for (VirtualFile vf : files) {
            ProgressManager.checkCanceled();
            if (uncommittedHandled.contains(vf)) continue;
            PsiFile file = psiManager.findFile(vf);
            if (!(file instanceof PsiJavaFile)) continue;
            if (javaFileReferencesStatement((PsiJavaFile) file, file.getText(), qualifiedId, id, suffix,
                    mapperSimpleName, evaluator)) {
                return true;
            }
        }
        return false;
    }

    private static boolean javaFileReferencesStatement(@NotNull PsiJavaFile file, @NotNull String text,
                                                       @NotNull String qualifiedId, @NotNull String id,
                                                       @NotNull String suffix, @Nullable String mapperSimpleName,
                                                       @NotNull PsiConstantEvaluationHelper evaluator) {
        boolean sqlSessionLike = text.contains("SqlSession")
                || text.contains("@One")
                || text.contains("@Many")
                || (mapperSimpleName != null && text.contains(mapperSimpleName));

        Collection<PsiLiteralExpression> literals = PsiTreeUtil.findChildrenOfType(file, PsiLiteralExpression.class);
        for (PsiLiteralExpression literal : literals) {
            Object value = literal.getValue();
            if (!(value instanceof String)) continue;
            String s = (String) value;
            if (qualifiedId.equals(s)) return true;
            if (sqlSessionLike && (id.equals(s) || s.endsWith(suffix))) return true;
        }
        if (sqlSessionLike) {
            Collection<PsiPolyadicExpression> polyadics =
                    PsiTreeUtil.findChildrenOfType(file, PsiPolyadicExpression.class);
            for (PsiPolyadicExpression poly : polyadics) {
                Object evaluated = evaluator.computeConstantExpression(poly);
                if (evaluated instanceof String) {
                    String s = (String) evaluated;
                    if (qualifiedId.equals(s) || s.endsWith(suffix)) return true;
                }
            }
        }
        return false;
    }

    private static UsageSnapshot usageSnapshot(@NotNull Project project) {
        return CachedValuesManager.getManager(project).getCachedValue(project, USAGE_CACHE,
                () -> {
                    ModificationTracker liveUnsavedTracker = () -> computeLiveUnsavedStamp(project);
                    return CachedValueProvider.Result.create(buildUsageSnapshot(project),
                            PsiModificationTracker.MODIFICATION_COUNT,
                            ProjectRootModificationTracker.getInstance(project),
                            liveUnsavedTracker);
                }, false);
    }

    private static long computeLiveUnsavedStamp(@NotNull Project project) {
        if (project.isDisposed()) return 0L;
        FileDocumentManager fdm = FileDocumentManager.getInstance();
        PsiDocumentManager psiDocManager = PsiDocumentManager.getInstance(project);
        long stamp = 17L;
        for (Document doc : fdm.getUnsavedDocuments()) {
            VirtualFile vf = fdm.getFile(doc);
            if (vf == null || !vf.isValid()) continue;
            if (vf.getFileType() != XmlFileType.INSTANCE && vf.getFileType() != JavaFileType.INSTANCE) continue;
            stamp = 31L * stamp + vf.getPath().hashCode();
            stamp = 31L * stamp + doc.getModificationStamp();
            stamp = 31L * stamp + (psiDocManager.isUncommited(doc) ? 1L : 0L);
        }
        return stamp;
    }

    private static UsageSnapshot buildUsageSnapshot(@NotNull Project project) {
        UsageSnapshot snapshot = new UsageSnapshot();
        Map<String, List<XmlTag>> resultMapDefs = new HashMap<>();
        Map<String, Integer> statementDefCounts = new HashMap<>();
        Map<String, Integer> sqlDefCounts = new HashMap<>();

        List<XmlTag> mappersToScan = collectLiveProjectMapperRoots(project, snapshot);

        for (XmlTag mapper : mappersToScan) {
            ProgressManager.checkCanceled();
            if (!mapper.isValid()) continue;
            PsiFile mapperFile = mapper.getContainingFile();
            if (PsiTreeUtil.hasErrorElements(mapper)
                    || (mapperFile != null && PsiTreeUtil.hasErrorElements(mapperFile))) {
                snapshot.markAllGloballyUnsafe();
                continue;
            }
            String nsAttr = mapper.getAttributeValue("namespace");
            if (nsAttr == null || nsAttr.isBlank() || containsDynamicExpr(nsAttr)) {
                snapshot.markAllGloballyUnsafe();
                continue;
            }
            String namespace = nsAttr.trim();

            for (XmlTag sub : mapper.getSubTags()) {
                if (!MapperStatements.isMapperTag(sub)) continue;
                String tagName = sub.getName();
                String selfId = sub.getAttributeValue("id");
                String selfKey = (selfId != null && !selfId.isBlank() && !selfId.contains("."))
                        ? namespace + "." + selfId.trim() : null;

                if (MapperStatements.isStatement(sub)) {
                    if (selfKey != null) {
                        int count = statementDefCounts.merge(selfKey, 1, Integer::sum);
                        if (count > 1 || sub.getAttribute("databaseId") != null) {
                            snapshot.unsafeStatements.add(selfKey);
                        }
                    }
                    if ("select".equals(tagName)) {
                        String rm = sub.getAttributeValue("resultMap");
                        if (rm != null && !rm.isBlank()) {
                            for (String part : rm.split(",")) {
                                String trimmed = part.trim();
                                if (trimmed.isEmpty()) continue;
                                if (containsDynamicExpr(trimmed)) {
                                    snapshot.globallyUnsafeResultMaps = true;
                                } else {
                                    snapshot.usedResultMaps.add(qualify(namespace, trimmed));
                                }
                            }
                        }
                    }
                } else if ("resultMap".equals(tagName)) {
                    if (selfKey != null) {
                        List<XmlTag> defs = resultMapDefs.computeIfAbsent(selfKey, k -> new ArrayList<>());
                        defs.add(sub);
                        if (defs.size() > 1) {
                            snapshot.unsafeResultMaps.add(selfKey);
                        }
                    }
                    String ext = sub.getAttributeValue("extends");
                    if (ext != null && !ext.isBlank()) {
                        if (containsDynamicExpr(ext)) {
                            snapshot.globallyUnsafeResultMaps = true;
                        } else {
                            String targetKey = qualify(namespace, ext.trim());
                            if (targetKey.equals(selfKey)) {
                                snapshot.unsafeResultMaps.add(selfKey);
                            } else {
                                snapshot.usedResultMaps.add(targetKey);
                            }
                        }
                    }
                    collectNestedResultMapRefs(sub, namespace, selfKey, snapshot);
                } else if ("sql".equals(tagName)) {
                    if (selfKey != null) {
                        int count = sqlDefCounts.merge(selfKey, 1, Integer::sum);
                        if (count > 1 || sub.getAttribute("databaseId") != null) {
                            snapshot.unsafeSqlFragments.add(selfKey);
                        }
                    }
                }

                // Collect nested XML select="..." references (association, collection, arg, idArg, etc.).
                collectNestedSelectRefs(sub, namespace, snapshot);

                // Collect <include refid="..."> inside statements, <sql>, or any top-level tag.
                String enclosingSqlKey = "sql".equals(tagName) ? selfKey : null;
                collectIncludeRefs(sub, namespace, enclosingSqlKey, snapshot);
            }
        }

        markCyclicResultMaps(resultMapDefs, snapshot);
        collectJavaResultMapAnnotations(project, snapshot);
        return snapshot;
    }

    @NotNull
    private static List<XmlTag> collectLiveProjectMapperRoots(@NotNull Project project,
                                                              @NotNull UsageSnapshot snapshot) {
        GlobalSearchScope projectScope = GlobalSearchScope.projectScope(project);
        FileDocumentManager fdm = FileDocumentManager.getInstance();
        PsiDocumentManager psiDocManager = PsiDocumentManager.getInstance(project);
        PsiManager psiManager = PsiManager.getInstance(project);
        PsiFileFactory fileFactory = PsiFileFactory.getInstance(project);

        List<XmlTag> roots = new ArrayList<>();
        Set<VirtualFile> handledFiles = new HashSet<>();

        for (Document doc : fdm.getUnsavedDocuments()) {
            ProgressManager.checkCanceled();
            VirtualFile vf = fdm.getFile(doc);
            if (vf == null || !vf.isValid() || vf.getFileType() != XmlFileType.INSTANCE
                    || !projectScope.contains(vf)) {
                continue;
            }
            if (psiDocManager.isUncommited(doc)) {
                handledFiles.add(vf);
                String liveText = doc.getText();
                PsiFile parsed = fileFactory.createFileFromText(vf.getName(), XmlFileType.INSTANCE, liveText);
                if (parsed instanceof XmlFile) {
                    XmlDocument xmlDoc = ((XmlFile) parsed).getDocument();
                    XmlTag root = xmlDoc != null ? xmlDoc.getRootTag() : null;
                    if (PsiTreeUtil.hasErrorElements(parsed)) {
                        if (MapperStatements.isMapper(root) || liveText.contains("<mapper")) {
                            snapshot.markAllGloballyUnsafe();
                        }
                    } else if (MapperStatements.isMapper(root)) {
                        roots.add(root);
                    }
                }
            } else {
                PsiFile pf = psiManager.findFile(vf);
                if (pf instanceof XmlFile) {
                    XmlDocument xmlDoc = ((XmlFile) pf).getDocument();
                    XmlTag root = xmlDoc != null ? xmlDoc.getRootTag() : null;
                    if (PsiTreeUtil.hasErrorElements(pf)) {
                        if (MapperStatements.isMapper(root) || pf.getText().contains("<mapper")) {
                            snapshot.markAllGloballyUnsafe();
                            handledFiles.add(vf);
                        }
                    } else if (MapperStatements.isMapper(root)) {
                        roots.add(root);
                        handledFiles.add(vf);
                    }
                }
            }
        }

        for (XmlTag indexedRoot : MapperIndex.allMapperRoots(project)) {
            ProgressManager.checkCanceled();
            if (!indexedRoot.isValid()) continue;
            PsiFile file = indexedRoot.getContainingFile();
            VirtualFile vf = file != null ? file.getVirtualFile() : null;
            if (vf != null && handledFiles.contains(vf)) continue;
            roots.add(indexedRoot);
        }
        return roots;
    }

    private static void collectNestedSelectRefs(@NotNull XmlTag topLevel, @NotNull String namespace,
                                                @NotNull UsageSnapshot snapshot) {
        for (XmlTag tag : PsiTreeUtil.findChildrenOfType(topLevel, XmlTag.class)) {
            if (!MapperStatements.isMapperTag(tag)) continue;
            XmlAttribute selectAttr = tag.getAttribute("select");
            if (selectAttr == null) continue;
            String raw = selectAttr.getValue();
            if (raw == null || raw.isBlank()) {
                snapshot.globallyUnsafeStatements = true;
                continue;
            }
            String trimmed = raw.trim();
            if (containsDynamicExpr(trimmed) || isMalformedStatementRef(trimmed)) {
                snapshot.globallyUnsafeStatements = true;
                continue;
            }
            if (trimmed.contains(".")) {
                snapshot.usedStatements.add(trimmed);
            } else {
                snapshot.usedStatements.add(namespace + "." + trimmed);
                snapshot.usedStatementShortNames.add(trimmed);
            }
        }
    }

    private static boolean isMalformedStatementRef(@NotNull String ref) {
        if (ref.startsWith(".") || ref.endsWith(".") || ref.contains("..")) return true;
        for (int i = 0; i < ref.length(); i++) {
            if (Character.isWhitespace(ref.charAt(i))) return true;
        }
        return false;
    }

    private static void collectNestedResultMapRefs(@NotNull XmlTag rootResultMap, @NotNull String namespace,
                                                   @Nullable String selfKey, @NotNull UsageSnapshot snapshot) {
        for (XmlTag tag : PsiTreeUtil.findChildrenOfType(rootResultMap, XmlTag.class)) {
            if (!MapperStatements.isMapperTag(tag)) continue;
            if (!NESTED_RESULT_MAP_HOLDERS.contains(tag.getName())) continue;
            String rm = tag.getAttributeValue("resultMap");
            if (rm == null || rm.isBlank()) continue;
            String trimmed = rm.trim();
            if (containsDynamicExpr(trimmed)) {
                snapshot.globallyUnsafeResultMaps = true;
            } else {
                String targetKey = qualify(namespace, trimmed);
                if (!targetKey.equals(selfKey)) {
                    snapshot.usedResultMaps.add(targetKey);
                }
            }
        }
    }

    private static void collectIncludeRefs(@NotNull XmlTag current,
                                           @NotNull String namespace, @Nullable String enclosingSqlKey,
                                           @NotNull UsageSnapshot snapshot) {
        for (XmlTag tag : PsiTreeUtil.findChildrenOfType(current, XmlTag.class)) {
            if (!MapperStatements.isMapperTag(tag) || !"include".equals(tag.getName())) continue;
            String refid = tag.getAttributeValue("refid");
            if (refid == null || refid.isBlank()) continue;
            String trimmed = refid.trim();
            if (containsDynamicExpr(trimmed)) {
                snapshot.globallyUnsafeSql = true;
            } else {
                String targetKey = qualify(namespace, trimmed);
                if (targetKey.equals(enclosingSqlKey)) {
                    snapshot.unsafeSqlFragments.add(enclosingSqlKey);
                } else {
                    snapshot.usedSqlFragments.add(targetKey);
                }
            }
        }
    }

    private static void markCyclicResultMaps(@NotNull Map<String, List<XmlTag>> defs,
                                             @NotNull UsageSnapshot snapshot) {
        for (Map.Entry<String, List<XmlTag>> entry : defs.entrySet()) {
            String startKey = entry.getKey();
            for (XmlTag tag : entry.getValue()) {
                Set<String> visitedKeys = new HashSet<>();
                String curKey = startKey;
                XmlTag cur = tag;
                while (cur != null && curKey != null) {
                    if (!visitedKeys.add(curKey)) {
                        snapshot.unsafeResultMaps.addAll(visitedKeys);
                        break;
                    }
                    String ext = cur.getAttributeValue("extends");
                    if (ext == null || ext.isBlank() || containsDynamicExpr(ext)) break;
                    XmlTag curMapper = cur.getParentTag();
                    String curNs = curMapper != null ? curMapper.getAttributeValue("namespace") : null;
                    if (curNs == null || curNs.isBlank()) break;
                    String nextKey = qualify(curNs.trim(), ext.trim());
                    List<XmlTag> nextList = defs.get(nextKey);
                    if (nextList == null || nextList.size() != 1) break;
                    curKey = nextKey;
                    cur = nextList.get(0);
                }
            }
        }
    }

    private static void collectJavaResultMapAnnotations(@NotNull Project project, @NotNull UsageSnapshot snapshot) {
        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        GlobalSearchScope allScope = GlobalSearchScope.allScope(project);
        PsiClass annotationClass = facade.findClass(RESULT_MAP_ANNOTATION, allScope);
        if (annotationClass == null || !annotationClass.isAnnotationType()) return;

        GlobalSearchScope projectScope = GlobalSearchScope.projectScope(project);
        PsiConstantEvaluationHelper evaluator = facade.getConstantEvaluationHelper();

        AnnotatedElementsSearch.searchPsiMethods(annotationClass, projectScope).forEach(method -> {
            ProgressManager.checkCanceled();
            PsiAnnotation annotation = method.getAnnotation(RESULT_MAP_ANNOTATION);
            if (annotation == null) return true;
            PsiAnnotationMemberValue value = annotation.findDeclaredAttributeValue("value");
            if (value == null) {
                snapshot.globallyUnsafeResultMaps = true;
                return true;
            }
            List<PsiAnnotationMemberValue> items = value instanceof PsiArrayInitializerMemberValue
                    ? Arrays.asList(((PsiArrayInitializerMemberValue) value).getInitializers())
                    : Collections.singletonList(value);
            if (items.isEmpty()) {
                snapshot.globallyUnsafeResultMaps = true;
                return true;
            }
            PsiClass owner = method.getContainingClass();
            for (PsiAnnotationMemberValue item : items) {
                Object evaluated = evaluator.computeConstantExpression(item);
                if (!(evaluated instanceof String)) {
                    snapshot.globallyUnsafeResultMaps = true;
                    continue;
                }
                String raw = ((String) evaluated).trim();
                if (raw.isEmpty()) continue;
                if (raw.contains(".")) {
                    snapshot.usedResultMaps.add(raw);
                } else if (owner != null && owner.getQualifiedName() != null) {
                    snapshot.usedResultMaps.add(owner.getQualifiedName() + "." + raw);
                    ClassInheritorsSearch.search(owner, projectScope, true).forEach(inheritor -> {
                        String subName = inheritor.getQualifiedName();
                        if (subName != null) {
                            snapshot.usedResultMaps.add(subName + "." + raw);
                        }
                        return true;
                    });
                } else {
                    snapshot.globallyUnsafeResultMaps = true;
                }
            }
            return true;
        });
    }

    private static String qualify(@NotNull String namespace, @NotNull String ref) {
        return ref.contains(".") ? ref : namespace + "." + ref;
    }

    private static boolean containsDynamicExpr(@NotNull String value) {
        return value.contains("${") || value.contains("#{");
    }
}
