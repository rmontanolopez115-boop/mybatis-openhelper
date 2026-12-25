package org.mybatis.openhelper.navigation;

import com.intellij.ide.highlighter.XmlFileType;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ModuleRootManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.codeStyle.CodeStyleManager;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.jps.model.java.JavaResourceRootType;
import org.mybatis.openhelper.spring.SpringMapperModel;

import java.util.*;

/**
 * Semantic analysis and safe creation helpers for missing MyBatis mapper XML files and statements.
 */
final class MapperCoverage {
    private static final Set<String> SQL_ANNOTATIONS = Set.of(
            "org.apache.ibatis.annotations.Select",
            "org.apache.ibatis.annotations.Insert",
            "org.apache.ibatis.annotations.Update",
            "org.apache.ibatis.annotations.Delete",
            "org.apache.ibatis.annotations.SelectProvider",
            "org.apache.ibatis.annotations.InsertProvider",
            "org.apache.ibatis.annotations.UpdateProvider",
            "org.apache.ibatis.annotations.DeleteProvider",
            "org.apache.ibatis.annotations.Select.List",
            "org.apache.ibatis.annotations.Insert.List",
            "org.apache.ibatis.annotations.Update.List",
            "org.apache.ibatis.annotations.Delete.List",
            "org.apache.ibatis.annotations.SelectProvider.List",
            "org.apache.ibatis.annotations.InsertProvider.List",
            "org.apache.ibatis.annotations.UpdateProvider.List",
            "org.apache.ibatis.annotations.DeleteProvider.List"
    );

    private static final Set<String> MAPPER_ANNOTATIONS = Set.of(
            "org.apache.ibatis.annotations.Mapper",
            "org.apache.ibatis.annotations.CacheNamespace",
            "org.apache.ibatis.annotations.CacheNamespaceRef"
    );

    private static final Set<String> OBJECT_METHODS = Set.of(
            "toString", "equals", "hashCode", "getClass", "notify", "notifyAll", "wait", "clone", "finalize"
    );

    private static final Map<PsiType, String> PRIMITIVE_RESULT_TYPES = Map.of(
            PsiType.BOOLEAN, "java.lang.Boolean",
            PsiType.BYTE, "java.lang.Byte",
            PsiType.SHORT, "java.lang.Short",
            PsiType.INT, "java.lang.Integer",
            PsiType.LONG, "java.lang.Long",
            PsiType.FLOAT, "java.lang.Float",
            PsiType.DOUBLE, "java.lang.Double",
            PsiType.CHAR, "java.lang.Character"
    );

    private MapperCoverage() {}

    static boolean hasSqlAnnotation(@Nullable PsiMethod method) {
        if (method == null) return false;
        for (PsiAnnotation annotation : method.getAnnotations()) {
            String qName = annotation.getQualifiedName();
            if (qName != null && SQL_ANNOTATIONS.contains(qName)) {
                return true;
            }
        }
        return false;
    }

    static boolean hasMapperAnnotation(@Nullable PsiClass cls) {
        if (cls == null) return false;
        for (PsiAnnotation annotation : cls.getAnnotations()) {
            String qName = annotation.getQualifiedName();
            if (qName != null && MAPPER_ANNOTATIONS.contains(qName)) {
                return true;
            }
        }
        return false;
    }

    static boolean isMappableInterface(@Nullable PsiClass cls) {
        if (cls == null || !cls.isInterface() || cls.isAnnotationType() || cls instanceof PsiAnonymousClass) {
            return false;
        }
        if (cls.getName() == null || cls.getQualifiedName() == null || !cls.getManager().isInProject(cls)) {
            return false;
        }
        // Fail closed if duplicate classes share the same FQN within the module dependency scope.
        return MapperStatements.findMapper(cls, cls.getQualifiedName()) == cls;
    }

    static boolean isKnownMapper(@Nullable PsiClass cls) {
        if (!isMappableInterface(cls)) return false;
        String qName = cls.getQualifiedName();
        return !MapperIndex.mapperRoots(cls.getProject(), qName).isEmpty()
                || hasMapperAnnotation(cls)
                || SpringMapperModel.isMyBatisPlusMapper(cls)
                || SpringMapperModel.isSpringManagedMapper(cls);
    }

    static boolean isMappableMethod(@Nullable PsiMethod method) {
        if (method == null || method.isConstructor()) return false;
        PsiClass owner = method.getContainingClass();
        if (owner == null || !owner.isInterface()) return false;
        if (method.hasModifierProperty(PsiModifier.STATIC)
                || method.hasModifierProperty(PsiModifier.PRIVATE)
                || method.hasModifierProperty(PsiModifier.DEFAULT)) {
            return false;
        }
        return !OBJECT_METHODS.contains(method.getName());
    }

    static boolean isMissingStatement(@Nullable PsiMethod method) {
        if (!isMappableMethod(method)) return false;
        PsiClass owner = method.getContainingClass();
        if (!isKnownMapper(owner)) return false;
        if (hasSqlAnnotation(method)) return false;
        String qName = owner.getQualifiedName();
        return qName != null && !MapperIndex.contains(method.getProject(), qName, method.getName());
    }

    static boolean isOverloadedInMapper(@NotNull PsiClass owner, @NotNull PsiMethod method) {
        Set<PsiMethod> visible = MapperStatements.visibleMethods(owner, method.getName());
        return visible.size() != 1 || !visible.contains(method);
    }

    static boolean hasAnnotatedOverload(@NotNull PsiClass owner, @NotNull String methodName) {
        for (PsiMethod visible : MapperStatements.visibleMethods(owner, methodName)) {
            if (hasSqlAnnotation(visible)) return true;
        }
        return false;
    }

    @Nullable
    static XmlTag uniqueMapperRoot(@NotNull PsiClass owner) {
        String qName = owner.getQualifiedName();
        if (qName == null) return null;
        List<XmlTag> roots = MapperIndex.mapperRoots(owner.getProject(), qName);
        if (roots.isEmpty()) return null;
        if (roots.size() > 1) {
            // In multi-module projects, isolate XML files that resolve uniquely to this module's owner.
            List<XmlTag> matched = new ArrayList<>();
            for (XmlTag r : roots) {
                if (r.isValid() && MapperStatements.findMapper(r, qName) == owner) {
                    matched.add(r);
                }
            }
            if (matched.size() != 1) return null;
            roots = matched;
        }
        XmlTag root = roots.get(0);
        if (!root.isValid() || !root.getManager().isInProject(root)) return null;
        if (PsiTreeUtil.hasErrorElements(root)) return null;
        return root;
    }

    static boolean canCreateStatement(@Nullable PsiMethod method) {
        if (!isMappableMethod(method)) return false;
        PsiClass owner = method.getContainingClass();
        if (!isMappableInterface(owner)) return false;
        if (hasSqlAnnotation(method)) return false;
        if (isOverloadedInMapper(owner, method)) return false;
        if (hasAnnotatedOverload(owner, method.getName())) return false;
        String qName = owner.getQualifiedName();
        if (qName == null || MapperIndex.contains(method.getProject(), qName, method.getName())) return false;
        return uniqueMapperRoot(owner) != null;
    }

    @Nullable
    static XmlTag createStatement(@NotNull PsiMethod method) {
        if (!canCreateStatement(method)) return null;
        PsiClass owner = method.getContainingClass();
        if (owner == null) return null;
        XmlTag root = uniqueMapperRoot(owner);
        if (root == null || !root.isWritable()) return null;

        String kind = inferStatementKind(method.getName());
        XmlTag tag = root.createChildTag(kind, root.getNamespace(), "\n", false);
        tag.setAttribute("id", method.getName());
        if ("select".equals(kind)) {
            String resultType = inferResultType(method.getReturnType());
            if (resultType != null) {
                tag.setAttribute("resultType", resultType);
            }
        }
        XmlTag added = root.addSubTag(tag, false);
        CodeStyleManager.getInstance(method.getProject()).reformat(added);
        return added;
    }

    static boolean isMissingMapperXml(@Nullable PsiClass cls) {
        if (!isMappableInterface(cls)) return false;
        if (!hasMapperAnnotation(cls)
                && !SpringMapperModel.isMyBatisPlusMapper(cls)
                && !SpringMapperModel.isSpringManagedMapper(cls)) {
            return false;
        }
        String qName = cls.getQualifiedName();
        if (qName == null || !MapperIndex.mapperRoots(cls.getProject(), qName).isEmpty()) return false;
        for (PsiMethod method : cls.getMethods()) {
            if (isMappableMethod(method) && !hasSqlAnnotation(method)) {
                return true;
            }
        }
        return false;
    }

    static boolean canCreateMapperXml(@Nullable PsiClass cls) {
        if (!isMappableInterface(cls)) return false;
        String qName = cls.getQualifiedName();
        if (qName == null || !MapperIndex.mapperRoots(cls.getProject(), qName).isEmpty()) return false;
        TargetLocation loc = resolveTargetLocation(cls);
        return loc != null && !loc.fileAlreadyExists();
    }

    @Nullable
    static XmlFile createMapperXml(@NotNull PsiClass cls, boolean openInEditor) {
        if (!canCreateMapperXml(cls)) return null;
        TargetLocation loc = resolveTargetLocation(cls);
        if (loc == null || loc.fileAlreadyExists()) return null;

        PsiDirectory targetDir = loc.ensureDirectory();
        if (targetDir == null || !targetDir.isWritable() || targetDir.findFile(loc.fileName) != null) {
            return null;
        }

        String content = buildMapperXmlContent(cls);
        Project project = cls.getProject();
        PsiFile raw = PsiFileFactory.getInstance(project)
                .createFileFromText(loc.fileName, XmlFileType.INSTANCE, content);
        PsiElement added = targetDir.add(raw);
        if (!(added instanceof XmlFile)) return null;
        XmlFile created = (XmlFile) added;
        CodeStyleManager.getInstance(project).reformat(created);
        if (openInEditor) {
            VirtualFile vf = created.getVirtualFile();
            if (vf != null) {
                FileEditorManager.getInstance(project).openFile(vf, true);
            }
        }
        return created;
    }

    static String inferStatementKind(@NotNull String methodName) {
        String lower = methodName.toLowerCase(Locale.ROOT);
        if (lower.startsWith("insert") || lower.startsWith("add") || lower.startsWith("save")
                || lower.startsWith("create") || lower.startsWith("batchinsert")) {
            return "insert";
        }
        if (lower.startsWith("update") || lower.startsWith("modify") || lower.startsWith("edit")
                || lower.startsWith("change") || lower.startsWith("patch") || lower.startsWith("batchupdate")) {
            return "update";
        }
        if (lower.startsWith("delete") || lower.startsWith("remove") || lower.startsWith("drop")
                || lower.startsWith("clear") || lower.startsWith("batchdelete")) {
            return "delete";
        }
        return "select";
    }

    @Nullable
    static String inferResultType(@Nullable PsiType returnType) {
        if (returnType == null || PsiType.VOID.equals(returnType)) return null;
        PsiType target = unwrapResultType(returnType);
        if (target == null || PsiType.VOID.equals(target)) return null;
        if (target instanceof PsiPrimitiveType) {
            return PRIMITIVE_RESULT_TYPES.get(target);
        }
        PsiClass cls = PsiUtil.resolveClassInType(target);
        if (cls == null || cls instanceof PsiTypeParameter) return null;
        String qName = cls.getQualifiedName();
        if (qName == null || "java.lang.Object".equals(qName) || "java.lang.Void".equals(qName)) {
            return null;
        }
        return qName;
    }

    @Nullable
    private static PsiType unwrapResultType(@NotNull PsiType type) {
        if (type instanceof PsiArrayType) {
            PsiType comp = ((PsiArrayType) type).getComponentType();
            if (PsiType.BYTE.equals(comp)) return null;
            PsiClass cls = PsiUtil.resolveClassInType(comp);
            if (cls != null && "java.lang.Byte".equals(cls.getQualifiedName())) return null;
            return comp;
        }
        if (InheritanceUtil.isInheritor(type, "java.lang.Iterable")) {
            return PsiUtil.substituteTypeParameter(type, "java.lang.Iterable", 0, false);
        }
        for (String mpPage : SpringMapperModel.MYBATIS_PLUS_PAGE_TYPES) {
            if (InheritanceUtil.isInheritor(type, mpPage)) {
                PsiType elem = PsiUtil.substituteTypeParameter(type, mpPage, 0, false);
                if (elem != null) return elem;
            }
        }
        PsiClass cls = PsiUtil.resolveClassInType(type);
        if (cls != null && "java.util.Optional".equals(cls.getQualifiedName())) {
            return PsiUtil.substituteTypeParameter(type, "java.util.Optional", 0, false);
        }
        return type;
    }

    private static String buildMapperXmlContent(@NotNull PsiClass cls) {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n");
        sb.append("<!DOCTYPE mapper PUBLIC \"-//mybatis.org//DTD Mapper 3.0//EN\"\n");
        sb.append("        \"http://mybatis.org/dtd/mybatis-3-mapper.dtd\">\n");
        sb.append("<mapper namespace=\"").append(cls.getQualifiedName()).append("\">\n");

        Set<String> emitted = new HashSet<>();
        for (PsiMethod method : cls.getMethods()) {
            if (!isMappableMethod(method)) continue;
            if (hasSqlAnnotation(method)) continue;
            if (isOverloadedInMapper(cls, method)) continue;
            if (hasAnnotatedOverload(cls, method.getName())) continue;
            if (!emitted.add(method.getName())) continue;

            String kind = inferStatementKind(method.getName());
            sb.append("    <").append(kind).append(" id=\"").append(method.getName()).append("\"");
            if ("select".equals(kind)) {
                String resultType = inferResultType(method.getReturnType());
                if (resultType != null) {
                    sb.append(" resultType=\"").append(resultType).append("\"");
                }
            }
            sb.append(">\n\n    </").append(kind).append(">\n");
        }
        sb.append("</mapper>\n");
        return sb.toString();
    }

    private static final class TargetLocation {
        final PsiDirectory baseDir;
        final List<String> subDirs;
        final String fileName;

        TargetLocation(PsiDirectory baseDir, List<String> subDirs, String fileName) {
            this.baseDir = baseDir;
            this.subDirs = subDirs;
            this.fileName = fileName;
        }

        boolean fileAlreadyExists() {
            PsiDirectory dir = baseDir;
            for (String segment : subDirs) {
                if (dir == null) return false;
                dir = dir.findSubdirectory(segment);
            }
            return dir != null && dir.findFile(fileName) != null;
        }

        @Nullable
        PsiDirectory ensureDirectory() {
            PsiDirectory dir = baseDir;
            for (String segment : subDirs) {
                if (dir == null) return null;
                PsiDirectory next = dir.findSubdirectory(segment);
                if (next == null) {
                    if (!dir.isWritable()) return null;
                    next = dir.createSubdirectory(segment);
                }
                dir = next;
            }
            return dir;
        }
    }

    @Nullable
    private static TargetLocation resolveTargetLocation(@NotNull PsiClass cls) {
        String simpleName = cls.getName();
        if (simpleName == null || simpleName.isBlank()) return null;
        String fileName = simpleName + ".xml";

        PsiFile containingFile = cls.getContainingFile();
        if (!(containingFile instanceof PsiJavaFile)) return null;
        String pkg = ((PsiJavaFile) containingFile).getPackageName();
        List<String> pkgSegments = pkg.isEmpty() ? Collections.emptyList() : Arrays.asList(pkg.split("\\."));

        Project project = cls.getProject();
        Module module = ModuleUtilCore.findModuleForPsiElement(cls);
        List<String> configuredSubDir = SpringMapperModel.resolveConfiguredMapperSubDir(cls);
        List<String> resourceSubDirs = configuredSubDir != null ? configuredSubDir : pkgSegments;
        if (module != null) {
            List<VirtualFile> resourceRoots = ModuleRootManager.getInstance(module)
                    .getSourceRoots(JavaResourceRootType.RESOURCE);
            for (VirtualFile root : resourceRoots) {
                if (root != null && root.isValid()) {
                    PsiDirectory psiRoot = PsiManager.getInstance(project).findDirectory(root);
                    if (psiRoot != null) {
                        return new TargetLocation(psiRoot, resourceSubDirs, fileName);
                    }
                }
            }
        }

        PsiDirectory javaDir = containingFile.getContainingDirectory();
        if (javaDir != null) {
            return new TargetLocation(javaDir, Collections.emptyList(), fileName);
        }
        return null;
    }
}
