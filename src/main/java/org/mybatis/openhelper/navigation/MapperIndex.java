package org.mybatis.openhelper.navigation;

import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectRootModificationTracker;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.search.PsiSearchHelper;
import com.intellij.psi.search.UsageSearchContext;
import com.intellij.psi.util.CachedValue;
import com.intellij.psi.util.CachedValueProvider;
import com.intellij.psi.util.CachedValuesManager;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.*;

import java.util.*;

final class MapperIndex {
    static final class ExplicitAlias {
        final String alias;
        final String type;
        final Module sourceModule;

        ExplicitAlias(String alias, String type, Module sourceModule) {
            this.alias = alias;
            this.type = type;
            this.sourceModule = sourceModule;
        }
    }

    static final class AliasPackage {
        final String packageName;
        final Module sourceModule;

        AliasPackage(String packageName, Module sourceModule) {
            this.packageName = packageName;
            this.sourceModule = sourceModule;
        }
    }

    private MapperIndex() {}

    // Statement id -> namespace -> XML attribute values. Resolve Java hierarchy against live PSI.
    private static final Key<CachedValue<MapperIndex>> INDEX = Key.create("mybatis.openhelper.mapperIndex");

    private final Map<String, Map<String, List<XmlAttributeValue>>> statements = new HashMap<>();
    private final Map<String, Map<String, List<XmlAttributeValue>>> ids = new HashMap<>();
    private final Map<String, List<XmlTag>> mappersByNamespace = new LinkedHashMap<>();
    private final List<XmlTag> allMapperRoots = new ArrayList<>();
    private final List<ExplicitAlias> explicitAliases = new ArrayList<>();
    private final List<AliasPackage> aliasPackages = new ArrayList<>();
    private final Map<String, List<XmlTag>> includesByTargetKey = new HashMap<>();
    private boolean hasDynamicOrInvalidInclude;
    private boolean hasMalformedMapperXml;

    static Map<String, List<XmlAttributeValue>> definitions(Project project, String kind) {
        return mapperIndex(project).ids.getOrDefault(kind, Collections.emptyMap());
    }

    static List<XmlTag> includesForKey(Project project, String key) {
        if (key == null || key.isBlank()) return Collections.emptyList();
        return mapperIndex(project).includesByTargetKey.getOrDefault(key, Collections.emptyList());
    }

    static boolean hasDynamicOrInvalidInclude(Project project) {
        return mapperIndex(project).hasDynamicOrInvalidInclude;
    }

    static boolean hasMalformedMapperXml(Project project) {
        return mapperIndex(project).hasMalformedMapperXml;
    }

    static List<XmlTag> mapperRoots(Project project, String namespace) {
        if (namespace == null || namespace.isBlank()) return Collections.emptyList();
        return mapperIndex(project).mappersByNamespace.getOrDefault(namespace, Collections.emptyList());
    }

    static List<XmlTag> allMapperRoots(Project project) {
        return mapperIndex(project).allMapperRoots;
    }

    static List<ExplicitAlias> explicitAliases(Project project) {
        return mapperIndex(project).explicitAliases;
    }

    static List<AliasPackage> aliasPackages(Project project) {
        return mapperIndex(project).aliasPackages;
    }

    static List<XmlAttributeValue> targets(PsiMethod method) {
        PsiClass owner = method.getContainingClass();
        if (owner == null || !owner.isInterface() || owner.getQualifiedName() == null)
            return Collections.emptyList();
        Project project = method.getProject();
        Map<String, List<XmlAttributeValue>> namespaces = mapperIndex(project).statements.get(method.getName());
        if (namespaces == null) return Collections.emptyList();

        List<XmlAttributeValue> targets = new ArrayList<>();
        for (Map.Entry<String, List<XmlAttributeValue>> entry : namespaces.entrySet()) {
            ProgressManager.checkCanceled();
            PsiClass uniqueProjectMapper = MapperStatements.findMapper(project, entry.getKey());
            if (uniqueProjectMapper != null) {
                if ((uniqueProjectMapper.equals(owner) || uniqueProjectMapper.isInheritor(owner, true))
                        && MapperStatements.visibleMethods(uniqueProjectMapper, method.getName()).contains(method)) {
                    targets.addAll(entry.getValue());
                }
                continue;
            }
            // Multi-module fallback: when multiple independent modules declare the same mapper FQN,
            // match each XML statement against its module-scoped mapper interface.
            for (XmlAttributeValue candidate : entry.getValue()) {
                PsiClass scopedMapper = MapperStatements.findMapper(candidate, entry.getKey());
                if (scopedMapper != null && (scopedMapper.equals(owner) || scopedMapper.isInheritor(owner, true))
                        && MapperStatements.visibleMethods(scopedMapper, method.getName()).contains(method)) {
                    targets.add(candidate);
                }
            }
        }
        return targets;
    }

    static boolean contains(Project project, String namespace, String id) {
        return mapperIndex(project).statements.getOrDefault(id, Collections.emptyMap()).containsKey(namespace);
    }

    private static MapperIndex mapperIndex(Project project) {
        return CachedValuesManager.getManager(project).getCachedValue(project, INDEX,
                () -> CachedValueProvider.Result.create(buildIndex(project),
                        PsiManager.getInstance(project).getModificationTracker()
                                .forLanguage(com.intellij.lang.xml.XMLLanguage.INSTANCE),
                        ProjectRootModificationTracker.getInstance(project)), false);
    }

    private static MapperIndex buildIndex(Project project) {
        MapperIndex index = new MapperIndex();
        GlobalSearchScope scope = GlobalSearchScope.getScopeRestrictedByFileTypes(
                GlobalSearchScope.projectScope(project), XmlFileType.INSTANCE);
        PsiSearchHelper searchHelper = PsiSearchHelper.getInstance(project);
        Set<VirtualFile> files = new LinkedHashSet<>();
        for (String word : new String[]{"mapper", "typeAliases", "typeAlias"}) {
            searchHelper.processCandidateFilesForText(scope, UsageSearchContext.ANY, true, word, vf -> {
                files.add(vf);
                return true;
            });
        }
        for (VirtualFile file : files) {
            ProgressManager.checkCanceled();
            PsiFile psi = PsiManager.getInstance(project).findFile(file);
            if (!(psi instanceof XmlFile)) continue;
            XmlDocument document = ((XmlFile) psi).getDocument();
            XmlTag root = document == null ? null : document.getRootTag();
            if (root != null && "configuration".equals(root.getName()) && root.getNamespace().isEmpty()) {
                Module module = ModuleUtilCore.findModuleForFile(file, project);
                index.addAliases(root, module);
                continue;
            }
            if (!MapperStatements.isMapper(root)) {
                if (PsiTreeUtil.hasErrorElements(psi) && psi.getText().contains("<mapper")) {
                    index.hasMalformedMapperXml = true;
                }
                continue;
            }
            if (PsiTreeUtil.hasErrorElements(psi)) {
                index.hasMalformedMapperXml = true;
            }
            index.allMapperRoots.add(root);
            String namespace = root.getAttributeValue("namespace");
            if (namespace != null && !namespace.isBlank() && !namespace.contains("${") && !namespace.contains("#{")) {
                String trimmed = namespace.trim();
                index.mappersByNamespace.computeIfAbsent(trimmed, k -> new ArrayList<>()).add(root);
                index.addDefinitions(trimmed, root);
            } else {
                index.scanIncludesWithoutNamespace(root);
            }
        }
        return index;
    }

    private void addAliases(XmlTag config, Module sourceModule) {
        for (XmlTag group : config.findSubTags("typeAliases")) {
            if (!group.getNamespace().isEmpty()) continue;
            for (XmlTag entry : group.findSubTags("typeAlias")) {
                if (!entry.getNamespace().isEmpty()) continue;
                String type = entry.getAttributeValue("type");
                String name = entry.getAttributeValue("alias");
                if (type != null && !type.isBlank() && !type.contains("${")) {
                    String alias = (name != null && !name.isBlank() && !name.contains("${")) ? name.trim() : null;
                    explicitAliases.add(new ExplicitAlias(alias, type.trim(), sourceModule));
                }
            }
            for (XmlTag pkg : group.findSubTags("package")) {
                if (!pkg.getNamespace().isEmpty()) continue;
                String name = pkg.getAttributeValue("name");
                if (name != null && !name.isBlank() && !name.contains("${")) {
                    aliasPackages.add(new AliasPackage(name.trim(), sourceModule));
                }
            }
        }
    }

    private void addDefinitions(String namespace, XmlTag mapper) {
        for (XmlTag tag : mapper.getSubTags()) {
            if (!MapperStatements.isMapperTag(tag)) continue;
            XmlAttribute id = tag.getAttribute("id");
            if (id != null && id.getValue() != null && id.getValueElement() != null) {
                String name = id.getValue();
                if (MapperStatements.isStatement(tag)) {
                    statements.computeIfAbsent(name, k -> new HashMap<>())
                            .computeIfAbsent(namespace, k -> new ArrayList<>()).add(id.getValueElement());
                } else if (("resultMap".equals(tag.getName()) || "sql".equals(tag.getName()))
                        && !name.isBlank() && !name.contains(".") && !name.contains("${") && !name.contains("#{")
                        && name.trim().equals(name)) {
                    ids.computeIfAbsent(tag.getName(), k -> new TreeMap<>())
                            .computeIfAbsent(namespace + "." + name, k -> new ArrayList<>()).add(id.getValueElement());
                }
            }
            collectIncludes(namespace, tag);
        }
    }

    private void scanIncludesWithoutNamespace(XmlTag mapper) {
        for (XmlTag tag : PsiTreeUtil.findChildrenOfType(mapper, XmlTag.class)) {
            if ("include".equals(tag.getName()) && MapperStatements.isMapperTag(tag)) {
                hasDynamicOrInvalidInclude = true;
                return;
            }
        }
    }

    private void collectIncludes(String namespace, XmlTag topTag) {
        for (XmlTag tag : PsiTreeUtil.findChildrenOfType(topTag, XmlTag.class)) {
            if (!"include".equals(tag.getName()) || !MapperStatements.isMapperTag(tag)) continue;
            String refid = tag.getAttributeValue("refid");
            if (refid == null || refid.isBlank() || refid.contains("${") || refid.contains("#{")) {
                hasDynamicOrInvalidInclude = true;
                continue;
            }
            String trimmed = refid.trim();
            String key = trimmed.contains(".") ? trimmed : namespace + "." + trimmed;
            includesByTargetKey.computeIfAbsent(key, k -> new ArrayList<>()).add(tag);
        }
    }
}
