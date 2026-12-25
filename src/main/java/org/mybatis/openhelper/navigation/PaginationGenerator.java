package org.mybatis.openhelper.navigation;

import com.intellij.lang.ASTNode;
import com.intellij.lang.xml.XMLLanguage;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.codeStyle.CodeStyleManager;
import com.intellij.psi.codeStyle.JavaCodeStyleManager;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import com.intellij.psi.xml.XmlTokenType;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.codegen.CodegenSupport;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.codegen.SafeChangeApplier;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.SqlLexer;
import org.mybatis.openhelper.spring.SpringMapperModel;

import java.util.*;

/**
 * Generates companion paginated and semantic-preserving count MyBatis queries (Java methods + XML
 * {@code <select>} statements) while preserving the original method, original XML statement,
 * and dynamic SQL tags without data loss.
 * <p>
 * Supports three modes:
 * <ul>
 *   <li>{@link PaginationMode#STANDARD_SQL}: always available; generates dialect-aware {@code *Page}
 *       and conservative {@code count*} queries.</li>
 *   <li>{@link PaginationMode#PAGE_HELPER}: offered ONLY when {@code com.github.pagehelper.PageHelper}
 *       and {@code com.github.pagehelper.PageInfo} are confirmed available in the mapper's module;
 *       generates a companion {@code default PageInfo<T> *Page(...)} method delegating to the untouched
 *       original method plus a PageHelper {@code <id>_COUNT} XML statement.</li>
 *   <li>{@link PaginationMode#MYBATIS_PLUS_PAGE}: offered ONLY when MyBatis-Plus {@code Page<T>} is
 *       confirmed available in the mapper's module; generates a companion {@code Page<T> *Page(Page<T>, ...)}
 *       method + XML statement without manual {@code LIMIT}, plus a companion conservative {@code count*}
 *       query when the source SQL is complex.</li>
 * </ul>
 */
public final class PaginationGenerator {
    public static final String PAGE_HELPER_CLASS = "com.github.pagehelper.PageHelper";
    public static final String PAGE_HELPER_INFO_CLASS = "com.github.pagehelper.PageInfo";
    public static final String MYBATIS_PLUS_PAGE_3 = "com.baomidou.mybatisplus.extension.plugins.pagination.Page";
    public static final String MYBATIS_PLUS_PAGE_2 = "com.baomidou.mybatisplus.plugins.Page";

    private static final String ROW_BOUNDS = "org.apache.ibatis.session.RowBounds";
    private static final String RESULT_HANDLER = "org.apache.ibatis.session.ResultHandler";

    private static final Set<String> DYNAMIC_SQL_ATTRIBUTES = Set.of(
            "prefix", "suffix", "open", "close", "separator", "prefixOverrides", "suffixOverrides"
    );

    private static final Set<String> UNSAFE_DYNAMIC_SQL_TOKENS = Set.of(
            "LIMIT", "OFFSET", "FETCH", "FOR", "LOCK", "UNION", "INTERSECT", "EXCEPT", "MINUS",
            "INTO", "OPTION", "RETURNING", "PROCEDURE",
            "SELECT", "INSERT", "UPDATE", "DELETE", "MERGE", "CREATE", "ALTER", "DROP",
            "TRUNCATE", "CALL", "EXEC", "EXECUTE", "GRANT", "REVOKE"
    );

    public enum PaginationMode {
        STANDARD_SQL,
        PAGE_HELPER,
        MYBATIS_PLUS_PAGE
    }

    static final class Plan {
        final PaginationMode mode;
        final PsiClass mapperInterface;
        final PsiMethod sourceMethod;
        final XmlTag mapperRoot;
        final XmlTag sourceSelect;
        final String pageName;
        final @Nullable String countMethodName;
        final @Nullable String countXmlId;
        final @Nullable String offsetParam;
        final @Nullable String limitParam;
        final @Nullable String pageNumParam;
        final @Nullable String pageSizeParam;
        final @Nullable String mpPageParam;
        final @Nullable String mpPageFqn;
        final @Nullable String elementTypeText;
        final boolean pageHelperHasClearPage;
        final String innerXmlBody;
        final CountSqlBuilder.CountResult countResult;

        Plan(@NotNull PaginationMode mode,
             @NotNull PsiClass mapperInterface,
             @NotNull PsiMethod sourceMethod,
             @NotNull XmlTag mapperRoot,
             @NotNull XmlTag sourceSelect,
             @NotNull String pageName,
             @Nullable String countMethodName,
             @Nullable String countXmlId,
             @Nullable String offsetParam,
             @Nullable String limitParam,
             @Nullable String pageNumParam,
             @Nullable String pageSizeParam,
             @Nullable String mpPageParam,
             @Nullable String mpPageFqn,
             @Nullable String elementTypeText,
             boolean pageHelperHasClearPage,
             @NotNull String innerXmlBody,
             @NotNull CountSqlBuilder.CountResult countResult) {
            this.mode = mode;
            this.mapperInterface = mapperInterface;
            this.sourceMethod = sourceMethod;
            this.mapperRoot = mapperRoot;
            this.sourceSelect = sourceSelect;
            this.pageName = pageName;
            this.countMethodName = countMethodName;
            this.countXmlId = countXmlId;
            this.offsetParam = offsetParam;
            this.limitParam = limitParam;
            this.pageNumParam = pageNumParam;
            this.pageSizeParam = pageSizeParam;
            this.mpPageParam = mpPageParam;
            this.mpPageFqn = mpPageFqn;
            this.elementTypeText = elementTypeText;
            this.pageHelperHasClearPage = pageHelperHasClearPage;
            this.innerXmlBody = innerXmlBody;
            this.countResult = countResult;
        }
    }

    private PaginationGenerator() {}

    @NotNull
    private static GlobalSearchScope dependencyScope(@NotNull PsiClass owner) {
        Module module = ModuleUtilCore.findModuleForPsiElement(owner);
        if (module != null && !module.isDisposed()) {
            PsiFile file = owner.getContainingFile();
            VirtualFile vf = file != null ? file.getVirtualFile() : null;
            boolean inTests = vf != null && ProjectFileIndex.getInstance(owner.getProject()).isInTestSourceContent(vf);
            return GlobalSearchScope.moduleWithDependenciesAndLibrariesScope(module, inTests);
        }
        return GlobalSearchScope.allScope(owner.getProject());
    }

    @Nullable
    private static PsiClass findPageHelperClass(@NotNull PsiClass owner) {
        return JavaPsiFacade.getInstance(owner.getProject())
                .findClass(PAGE_HELPER_CLASS, dependencyScope(owner));
    }

    @Nullable
    private static PsiClass findPageHelperInfoClass(@NotNull PsiClass owner) {
        return JavaPsiFacade.getInstance(owner.getProject())
                .findClass(PAGE_HELPER_INFO_CLASS, dependencyScope(owner));
    }

    @Nullable
    private static PsiClass findMyBatisPlusPageClass(@NotNull PsiClass owner) {
        JavaPsiFacade facade = JavaPsiFacade.getInstance(owner.getProject());
        GlobalSearchScope scope = dependencyScope(owner);
        PsiClass mp3 = facade.findClass(MYBATIS_PLUS_PAGE_3, scope);
        if (mp3 != null) return mp3;
        return facade.findClass(MYBATIS_PLUS_PAGE_2, scope);
    }

    /**
     * Returns whether PageHelper ({@code PageHelper} + {@code PageInfo}) is confirmed available
     * in {@code owner}'s module scope.
     */
    public static boolean isPageHelperAvailable(@Nullable PsiClass owner) {
        if (owner == null || !owner.isValid()) return false;
        return findPageHelperClass(owner) != null && findPageHelperInfoClass(owner) != null;
    }

    /**
     * Returns whether MyBatis-Plus {@code Page<T>} is confirmed available in {@code owner}'s module scope.
     */
    public static boolean isMyBatisPlusPageAvailable(@Nullable PsiClass owner) {
        if (owner == null || !owner.isValid()) return false;
        return findMyBatisPlusPageClass(owner) != null;
    }

    @Nullable
    static Plan analyzeFromMethod(@Nullable PsiMethod method) {
        return analyzeFromMethod(method, PaginationMode.STANDARD_SQL);
    }

    @Nullable
    static Plan analyzeFromMethod(@Nullable PsiMethod method, @NotNull PaginationMode mode) {
        if (!MapperCoverage.isMappableMethod(method)) return null;
        if (MapperCoverage.hasSqlAnnotation(method)) return null;
        PsiClass owner = method.getContainingClass();
        if (!MapperCoverage.isMappableInterface(owner)) return null;
        if (MapperCoverage.isOverloadedInMapper(owner, method)) return null;
        XmlTag root = MapperCoverage.uniqueMapperRoot(owner);
        if (root == null) return null;

        XmlTag uniqueSelect = findUniqueSelect(root, method.getName());
        if (uniqueSelect == null) return null;
        return buildPlan(owner, method, root, uniqueSelect, mode);
    }

    @Nullable
    static Plan analyzeFromXmlTag(@Nullable XmlTag tag) {
        return analyzeFromXmlTag(tag, PaginationMode.STANDARD_SQL);
    }

    @Nullable
    static Plan analyzeFromXmlTag(@Nullable XmlTag tag, @NotNull PaginationMode mode) {
        if (!MapperStatements.isMapperTag(tag)) return null;
        if (!"select".equals(tag.getName())) return null;
        XmlTag root = tag.getParentTag();
        if (!MapperStatements.isMapper(root) || PsiTreeUtil.hasErrorElements(root)) return null;

        String namespace = root.getAttributeValue("namespace");
        if (namespace == null || namespace.isBlank()) return null;
        namespace = namespace.trim();

        Project project = tag.getProject();
        PsiClass owner = MapperStatements.findMapper(root, namespace);
        if (!MapperCoverage.isMappableInterface(owner)) return null;
        if (MapperCoverage.uniqueMapperRoot(owner) != root) return null;

        String id = tag.getAttributeValue("id");
        if (id == null || id.isBlank()) return null;
        if (findUniqueSelect(root, id) != tag) return null;

        Set<PsiMethod> visible = MapperStatements.visibleMethods(owner, id);
        if (visible.size() != 1) return null;
        PsiMethod method = visible.iterator().next();
        // Do not mutate a parent interface when invoked from a child mapper XML.
        if (method.getContainingClass() != owner) return null;
        if (!MapperCoverage.isMappableMethod(method) || MapperCoverage.hasSqlAnnotation(method)) return null;
        return buildPlan(owner, method, root, tag, mode);
    }

    @Nullable
    private static Plan buildPlan(@NotNull PsiClass owner,
                                  @NotNull PsiMethod method,
                                  @NotNull XmlTag mapperRoot,
                                  @NotNull XmlTag selectTag,
                                  @NotNull PaginationMode mode) {
        if (PsiTreeUtil.hasErrorElements(owner) || PsiTreeUtil.hasErrorElements(mapperRoot)) return null;

        Project project = owner.getProject();
        if (hasUncommittedDocument(project, owner.getContainingFile())
                || hasUncommittedDocument(project, mapperRoot.getContainingFile())) {
            return null;
        }

        String namespace = owner.getQualifiedName();
        if (namespace == null) return null;

        if (method.hasTypeParameters() || method.getThrowsList().getReferencedTypes().length > 0) {
            return null;
        }

        String stmtType = selectTag.getAttributeValue("statementType");
        if (stmtType != null && "CALLABLE".equalsIgnoreCase(stmtType.trim())) {
            return null;
        }

        PsiParameter[] params = method.getParameterList().getParameters();
        for (PsiParameter param : params) {
            if (param.isVarArgs()) return null;
            String typeName = canonicalTypeName(param.getType());
            if (ROW_BOUNDS.equals(typeName) || RESULT_HANDLER.equals(typeName)
                    || SpringMapperModel.isMyBatisPlusPageType(param.getType())) {
                return null;
            }
        }

        String innerBody = extractInnerXmlBody(selectTag);
        if (innerBody == null || innerBody.isBlank()) return null;
        if (CountSqlBuilder.containsMultipleTopLevelStatements(innerBody)) return null;
        if (CountSqlBuilder.hasUnclosedLexicalTokens(innerBody)) return null;
        if (CountSqlBuilder.hasNonPaginatableTopLevelStructure(innerBody)) return null;
        if (CountSqlBuilder.containsTopLevelPagination(innerBody)) return null;
        // Raw ${...} interpolation may inject arbitrary trailing clauses (ORDER BY/LIMIT/locks/semicolons).
        if (CountSqlBuilder.containsDollarInterpolation(innerBody)) return null;
        if (hasUnsafeDynamicSqlAttributes(selectTag)) return null;

        // Resolve static <include> fragments. Dynamic/unresolved/ambiguous includes fail closed; every
        // reachable static fragment must also be free of injected locks/pagination/statements/raw ${...}.
        Set<XmlTag> includedFragments = new LinkedHashSet<>();
        if (!SqlIncludeSupport.collectTransitiveStaticSqlFragments(selectTag, includedFragments)) return null;
        for (XmlTag fragment : includedFragments) {
            if (fragment == null || !fragment.isValid()) return null;
            String fragText = fragment.getText();
            if (CountSqlBuilder.containsDollarInterpolation(fragText)) return null;
            if (CountSqlBuilder.hasUnclosedLexicalTokens(fragText)) return null;
            if (CountSqlBuilder.containsMultipleTopLevelStatements(fragText)) return null;
            if (CountSqlBuilder.hasNonPaginatableTopLevelStructure(fragText)) return null;
            if (CountSqlBuilder.containsTopLevelPagination(fragText)) return null;
            if (CountSqlBuilder.containsTopLevelLockingClause(fragText)) return null;
            if (hasUnsafeDynamicSqlAttributes(fragment)) return null;
        }

        // A locking clause combined with a set operation cannot be safely paginated across dialects
        // (e.g. PostgreSQL rejects FOR UPDATE with UNION; MySQL locking placement differs).
        if (CountSqlBuilder.containsTopLevelLockingClause(innerBody)
                && CountSqlBuilder.containsTopLevelSetOperation(innerBody)) {
            return null;
        }
        if (mode == PaginationMode.STANDARD_SQL) {
            MyBatisSettingsState.PaginationDialect dialect = currentDialect();
            if (dialect == MyBatisSettingsState.PaginationDialect.ORACLE) {
                // Oracle forbids FOR UPDATE / row-locking clauses on ROWNUM inline views (ORA-02014),
                // and cannot wrap an unhoistable WITH CTE inside FROM (WITH ...).
                if (CountSqlBuilder.containsTopLevelLockingClause(innerBody)) {
                    return null;
                }
                if (CountSqlBuilder.startsWithLeadingWith(innerBody)
                        && CountSqlBuilder.splitLeadingWithCte(innerBody) == null) {
                    return null;
                }
            } else if (CountSqlBuilder.containsTopLevelLockingClause(innerBody)
                    && CountSqlBuilder.findTrailingLockingClauseOffset(innerBody) <= 0) {
                // Locking clause exists inside dynamic XML/CDATA/attributes where pagination cannot safely be inserted before it.
                return null;
            }
        }

        CountSqlBuilder.CountResult countResult = CountSqlBuilder.build(innerBody);
        String baseName = method.getName();
        String pageName = baseName + "Page";
        String countMethodName = "count" + Character.toUpperCase(baseName.charAt(0)) + baseName.substring(1);

        switch (mode) {
            case PAGE_HELPER:
                return buildPageHelperPlan(owner, method, mapperRoot, selectTag, namespace, baseName, pageName,
                        innerBody, countResult);
            case MYBATIS_PLUS_PAGE:
                return buildMyBatisPlusPlan(owner, method, mapperRoot, selectTag, namespace, pageName, countMethodName,
                        innerBody, countResult, includedFragments);
            case STANDARD_SQL:
            default:
                return buildStandardPlan(owner, method, mapperRoot, selectTag, namespace, pageName, countMethodName,
                        innerBody, countResult, includedFragments);
        }
    }

    /**
     * Dynamic tag SQL-code attributes ({@code prefix/suffix/open/close/separator/*Overrides}) are not
     * tokenized as SQL text and can inject row locks, LIMIT/ORDER, set operations or multiple statements.
     * Fail closed when any such attribute carries a dangerous clause, statement separator, or comment.
     */
    private static boolean hasUnsafeDynamicSqlAttributes(@NotNull XmlTag root) {
        List<XmlTag> tags = new ArrayList<>();
        tags.add(root);
        tags.addAll(PsiTreeUtil.findChildrenOfType(root, XmlTag.class));
        for (XmlTag tag : tags) {
            if (tag == null || !tag.isValid()) continue;
            for (XmlAttribute attr : tag.getAttributes()) {
                if (!DYNAMIC_SQL_ATTRIBUTES.contains(attr.getName())) continue;
                String value = attr.getValue();
                if (value == null || value.isBlank()) continue;
                if (value.contains(";") || value.contains("--") || value.contains("/*")) return true;
                SqlLexer.LexResult lex = SqlLexer.lex(value);
                if (lex.hasUnclosedLiteralOrComment) return true;
                for (SqlLexer.Token tok : lex.significantTokens) {
                    if (tok.kind == SqlLexer.Kind.WORD && UNSAFE_DYNAMIC_SQL_TOKENS.contains(tok.upper())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static void collectXmlAliasesAndPlaceholders(@NotNull XmlTag tag, @NotNull Set<String> names) {
        collectLocalXmlAliases(tag, names);
        CountSqlBuilder.collectPlaceholderRoots(tag.getText(), names);
    }

    @Nullable
    private static Plan buildStandardPlan(@NotNull PsiClass owner,
                                          @NotNull PsiMethod method,
                                          @NotNull XmlTag mapperRoot,
                                          @NotNull XmlTag selectTag,
                                          @NotNull String namespace,
                                          @NotNull String pageName,
                                          @NotNull String countName,
                                          @NotNull String innerBody,
                                          @NotNull CountSqlBuilder.CountResult countResult,
                                          @NotNull Set<XmlTag> includedFragments) {
        if (!isCollectionReturnType(method.getReturnType())) return null;

        // Require @Param in module scope so added offset/limit bindings are compiler-flag independent.
        PsiClass paramAnn = JavaPsiFacade.getInstance(owner.getProject())
                .findClass(ParameterModel.PARAM, dependencyScope(owner));
        if (paramAnn == null || !paramAnn.isAnnotationType()) return null;

        Set<String> usedParamNames = new HashSet<>();
        Set<String> usedAliases = new HashSet<>();
        for (PsiParameter param : method.getParameterList().getParameters()) {
            String alias = extractParamLiteral(param);
            if (alias == null || ParameterModel.reserved(alias) || !usedAliases.add(alias)) {
                return null;
            }
            usedParamNames.add(alias);
            if (param.getName() != null && !param.getName().isBlank()) {
                usedParamNames.add(param.getName());
            }
        }

        collectLocalXmlAliases(selectTag, usedParamNames);
        CountSqlBuilder.collectPlaceholderRoots(innerBody, usedParamNames);
        for (XmlTag fragment : includedFragments) {
            collectXmlAliasesAndPlaceholders(fragment, usedParamNames);
        }

        String offsetParam;
        String limitParam;
        if (!usedParamNames.contains("offset") && !usedParamNames.contains("limit")) {
            offsetParam = "offset";
            limitParam = "limit";
        } else if (!usedParamNames.contains("pageOffset") && !usedParamNames.contains("pageLimit")) {
            offsetParam = "pageOffset";
            limitParam = "pageLimit";
        } else {
            return null;
        }

        if (nameExists(owner, namespace, pageName) || nameExists(owner, namespace, countName)) {
            return null;
        }

        return new Plan(PaginationMode.STANDARD_SQL, owner, method, mapperRoot, selectTag,
                pageName, countName, countName, offsetParam, limitParam,
                null, null, null, null, null, false, innerBody, countResult);
    }

    @Nullable
    private static Plan buildPageHelperPlan(@NotNull PsiClass owner,
                                            @NotNull PsiMethod method,
                                            @NotNull XmlTag mapperRoot,
                                            @NotNull XmlTag selectTag,
                                            @NotNull String namespace,
                                            @NotNull String baseName,
                                            @NotNull String pageName,
                                            @NotNull String innerBody,
                                            @NotNull CountSqlBuilder.CountResult countResult) {
        PsiClass pageHelperClass = findPageHelperClass(owner);
        PsiClass pageInfoClass = findPageHelperInfoClass(owner);
        if (pageHelperClass == null || pageInfoClass == null) return null;

        // PageInfo<T> requires a List<T> return type with concrete element type T.
        String elemTypeText = extractListElementTypeText(method.getReturnType());
        if (elemTypeText == null) return null;

        Set<String> existingJavaParamNames = new HashSet<>();
        for (PsiParameter p : method.getParameterList().getParameters()) {
            String pName = p.getName();
            if (pName == null || pName.isBlank()) return null;
            existingJavaParamNames.add(pName);
        }

        String pageNumParam;
        String pageSizeParam;
        if (!existingJavaParamNames.contains("pageNum") && !existingJavaParamNames.contains("pageSize")) {
            pageNumParam = "pageNum";
            pageSizeParam = "pageSize";
        } else if (!existingJavaParamNames.contains("pageNumber") && !existingJavaParamNames.contains("pageLimit")) {
            pageNumParam = "pageNumber";
            pageSizeParam = "pageLimit";
        } else {
            return null;
        }

        String countXmlId = baseName + "_COUNT";
        if (nameExists(owner, namespace, pageName) || nameExists(owner, namespace, countXmlId)) {
            return null;
        }

        boolean hasClearPage = hasZeroArgStaticMethod(pageHelperClass, "clearPage");
        return new Plan(PaginationMode.PAGE_HELPER, owner, method, mapperRoot, selectTag,
                pageName, null, countXmlId, null, null,
                pageNumParam, pageSizeParam, null, null, elemTypeText, hasClearPage, innerBody, countResult);
    }

    @Nullable
    private static Plan buildMyBatisPlusPlan(@NotNull PsiClass owner,
                                             @NotNull PsiMethod method,
                                             @NotNull XmlTag mapperRoot,
                                             @NotNull XmlTag selectTag,
                                             @NotNull String namespace,
                                             @NotNull String pageName,
                                             @NotNull String countMethodName,
                                             @NotNull String innerBody,
                                             @NotNull CountSqlBuilder.CountResult countResult,
                                             @NotNull Set<XmlTag> includedFragments) {
        PsiClass mpPageClass = findMyBatisPlusPageClass(owner);
        if (mpPageClass == null || mpPageClass.getQualifiedName() == null) return null;

        String elemTypeText = extractCollectionElementTypeText(method.getReturnType());
        if (elemTypeText == null) return null;

        PsiParameter[] params = method.getParameterList().getParameters();
        Set<String> usedNames = new HashSet<>();
        if (params.length > 0) {
            PsiClass paramAnn = JavaPsiFacade.getInstance(owner.getProject())
                    .findClass(ParameterModel.PARAM, dependencyScope(owner));
            if (paramAnn == null || !paramAnn.isAnnotationType()) return null;
            for (PsiParameter param : params) {
                String alias = extractParamLiteral(param);
                if (alias == null || ParameterModel.reserved(alias) || !usedNames.add(alias)) {
                    return null;
                }
                if (param.getName() != null) usedNames.add(param.getName());
            }
        }
        collectLocalXmlAliases(selectTag, usedNames);
        CountSqlBuilder.collectPlaceholderRoots(innerBody, usedNames);
        for (XmlTag fragment : includedFragments) {
            collectXmlAliasesAndPlaceholders(fragment, usedNames);
        }

        String mpPageParam;
        if (!usedNames.contains("page")) {
            mpPageParam = "page";
        } else if (!usedNames.contains("mpPage")) {
            mpPageParam = "mpPage";
        } else if (!usedNames.contains("pageRequest")) {
            mpPageParam = "pageRequest";
        } else {
            return null;
        }

        boolean includeCompanionCount = countResult.complexQuery;
        if (nameExists(owner, namespace, pageName)) return null;
        if (includeCompanionCount && nameExists(owner, namespace, countMethodName)) return null;

        return new Plan(PaginationMode.MYBATIS_PLUS_PAGE, owner, method, mapperRoot, selectTag,
                pageName,
                includeCompanionCount ? countMethodName : null,
                includeCompanionCount ? countMethodName : null,
                null, null, null, null, mpPageParam, mpPageClass.getQualifiedName(),
                elemTypeText, false, innerBody, countResult);
    }

    public static boolean canPaginateMethod(@Nullable PsiMethod method) {
        return canPaginateMethod(method, PaginationMode.STANDARD_SQL);
    }

    public static boolean canPaginateMethod(@Nullable PsiMethod method, @NotNull PaginationMode mode) {
        return analyzeFromMethod(method, mode) != null;
    }

    public static boolean canPaginateXmlTag(@Nullable XmlTag tag) {
        return canPaginateXmlTag(tag, PaginationMode.STANDARD_SQL);
    }

    public static boolean canPaginateXmlTag(@Nullable XmlTag tag, @NotNull PaginationMode mode) {
        return analyzeFromXmlTag(tag, mode) != null;
    }

    @NotNull
    public static GenerationPlan planFromMethod(@Nullable PsiMethod method) {
        return planFromMethod(method, PaginationMode.STANDARD_SQL);
    }

    @NotNull
    public static GenerationPlan planFromMethod(@Nullable PsiMethod method, @NotNull PaginationMode mode) {
        return buildGenerationPlan(analyzeFromMethod(method, mode), mode);
    }

    @NotNull
    public static GenerationPlan planFromXmlTag(@Nullable XmlTag tag) {
        return planFromXmlTag(tag, PaginationMode.STANDARD_SQL);
    }

    @NotNull
    public static GenerationPlan planFromXmlTag(@Nullable XmlTag tag, @NotNull PaginationMode mode) {
        return buildGenerationPlan(analyzeFromXmlTag(tag, mode), mode);
    }

    @NotNull
    static GenerationPlan buildGenerationPlan(@Nullable Plan plan) {
        return buildGenerationPlan(plan, plan != null ? plan.mode : PaginationMode.STANDARD_SQL);
    }

    @NotNull
    static GenerationPlan buildGenerationPlan(@Nullable Plan plan, @NotNull PaginationMode requestedMode) {
        String title = titleForMode(requestedMode);
        if (plan == null) {
            String reason;
            if (requestedMode == PaginationMode.PAGE_HELPER) {
                reason = "PageHelper pagination is unavailable (requires com.github.pagehelper.PageHelper + PageInfo in module scope and a safe List<T> statement)";
            } else if (requestedMode == PaginationMode.MYBATIS_PLUS_PAGE) {
                reason = "MyBatis-Plus Page<T> pagination is unavailable (requires MyBatis-Plus Page<T> in module scope and a safe typed collection statement)";
            } else {
                reason = "Pagination generation is not applicable or declined for safety";
            }
            return GenerationPlan.refused(title, reason);
        }
        VirtualFile javaVf = plan.mapperInterface.getContainingFile().getVirtualFile();
        VirtualFile xmlVf = plan.mapperRoot.getContainingFile().getVirtualFile();
        if (javaVf == null || xmlVf == null) {
            return GenerationPlan.refused(title, "Mapper Java/XML files must be backed by VirtualFiles");
        }

        Project project = plan.mapperInterface.getProject();
        String beforeJava = plan.mapperInterface.getContainingFile().getText();
        String afterJava = computePaginatedJavaCopy(project, plan);
        String beforeXml = plan.mapperRoot.getContainingFile().getText();
        String afterXml = computePaginatedXmlCopy(project, plan);
        if (afterJava == null || afterXml == null) {
            return GenerationPlan.refused(title, "Failed to compute pagination diff preview");
        }

        List<String> warnings = new ArrayList<>(plan.countResult.notes);
        if (plan.mode == PaginationMode.STANDARD_SQL
                && currentDialect() == MyBatisSettingsState.PaginationDialect.SQL_STANDARD
                && !CountSqlBuilder.hasTopLevelOrderBy(plan.innerXmlBody)) {
            warnings.add("SQL_STANDARD OFFSET ... FETCH NEXT without an ORDER BY clause may have non-deterministic paging or require ORDER BY on dialects such as SQL Server.");
        }
        if (plan.mode == PaginationMode.MYBATIS_PLUS_PAGE && plan.countXmlId != null) {
            warnings.add("Complex SQL detected: generated companion '" + plan.countXmlId
                    + "' count statement; wire via page.setCountId(\"" + plan.countXmlId
                    + "\") or page.setSearchCount(false) if MyBatis-Plus auto-count is insufficient.");
        }

        List<GenerationPlan.FileChange> changes = Arrays.asList(
                GenerationPlan.FileChange.modifyFile(javaVf, beforeJava, afterJava, describeJavaChange(plan)),
                GenerationPlan.FileChange.modifyFile(xmlVf, beforeXml, afterXml, describeXmlChange(plan))
        );
        return GenerationPlan.ready(title, describePlanSummary(plan), changes, warnings);
    }

    private static String titleForMode(@NotNull PaginationMode mode) {
        switch (mode) {
            case PAGE_HELPER:
                return "Generate PageHelper pagination query";
            case MYBATIS_PLUS_PAGE:
                return "Generate MyBatis-Plus Page<T> pagination query";
            case STANDARD_SQL:
            default:
                return "Generate MyBatis pagination query";
        }
    }

    private static String describeJavaChange(@NotNull Plan plan) {
        switch (plan.mode) {
            case PAGE_HELPER:
                return "Add default PageHelper method " + plan.pageName;
            case MYBATIS_PLUS_PAGE:
                return plan.countMethodName != null
                        ? "Add MyBatis-Plus Page<T> method " + plan.pageName + " and " + plan.countMethodName
                        : "Add MyBatis-Plus Page<T> method " + plan.pageName;
            case STANDARD_SQL:
            default:
                return "Add " + plan.pageName + " and " + plan.countMethodName + " methods";
        }
    }

    private static String describeXmlChange(@NotNull Plan plan) {
        switch (plan.mode) {
            case PAGE_HELPER:
                return "Add PageHelper custom count <select id=\"" + plan.countXmlId + "\">";
            case MYBATIS_PLUS_PAGE:
                return plan.countXmlId != null
                        ? "Add MyBatis-Plus <select id=\"" + plan.pageName + "\"> and <select id=\"" + plan.countXmlId + "\">"
                        : "Add MyBatis-Plus <select id=\"" + plan.pageName + "\">";
            case STANDARD_SQL:
            default:
                MyBatisSettingsState.PaginationDialect dialect = currentDialect();
                return "Add <select id=\"" + plan.pageName + "\"> (" + dialect.name()
                        + ") and <select id=\"" + plan.countXmlId + "\">";
        }
    }

    private static String describePlanSummary(@NotNull Plan plan) {
        switch (plan.mode) {
            case PAGE_HELPER:
                return "Generate PageHelper default " + plan.pageName + " and " + plan.countXmlId
                        + " (" + plan.countResult.strategy.name() + ")";
            case MYBATIS_PLUS_PAGE:
                return plan.countMethodName != null
                        ? "Generate MyBatis-Plus Page<T> " + plan.pageName + " and " + plan.countMethodName
                        : "Generate MyBatis-Plus Page<T> " + plan.pageName;
            case STANDARD_SQL:
            default:
                return "Generate companion " + plan.pageName + " and " + plan.countMethodName
                        + " (" + currentDialect().name() + ", " + plan.countResult.strategy.name() + ")";
        }
    }

    @NotNull
    private static MyBatisSettingsState.PaginationDialect currentDialect() {
        MyBatisSettingsState.PaginationDialect dialect = MyBatisSettingsState.getInstance().paginationDialect;
        return dialect != null ? dialect : MyBatisSettingsState.PaginationDialect.MYSQL;
    }

    @Nullable
    private static String computePaginatedJavaCopy(@NotNull Project project, @NotNull Plan plan) {
        PsiFile origFile = plan.mapperInterface.getContainingFile();
        if (!(origFile instanceof PsiJavaFile)) return null;
        int methodIdx = -1;
        PsiMethod[] origMethods = plan.mapperInterface.getMethods();
        for (int i = 0; i < origMethods.length; i++) {
            if (origMethods[i] == plan.sourceMethod) {
                methodIdx = i;
                break;
            }
        }
        if (methodIdx < 0) return null;

        PsiJavaFile copyFile = (PsiJavaFile) origFile.copy();
        PsiClass copyClass = CodegenSupport.findMatchingClass(copyFile, plan.mapperInterface.getQualifiedName());
        if (copyClass == null) return null;
        PsiMethod[] copyMethods = copyClass.getMethods();
        if (methodIdx >= copyMethods.length) return null;

        PsiElementFactory javaFactory = JavaPsiFacade.getInstance(project).getElementFactory();
        JavaCodeStyleManager javaCodeStyle = JavaCodeStyleManager.getInstance(project);
        CodeStyleManager codeStyle = CodeStyleManager.getInstance(project);

        PsiElement anchor = copyMethods[methodIdx];

        if (plan.mode == PaginationMode.PAGE_HELPER) {
            String methodText = buildPageHelperJavaMethodText(plan);
            PsiMethod phMethod = javaFactory.createMethodFromText(methodText, copyClass);
            PsiElement inserted = copyClass.addAfter(phMethod, anchor);
            javaCodeStyle.shortenClassReferences(inserted);
            codeStyle.reformat(inserted);
            return copyFile.getText();
        }

        if (plan.mode == PaginationMode.MYBATIS_PLUS_PAGE) {
            String existingParamsText = buildParameterListText(plan.sourceMethod);
            String mpPageType = plan.mpPageFqn + "<" + plan.elementTypeText + ">";
            String pageParamsText = existingParamsText.isEmpty()
                    ? mpPageType + " " + plan.mpPageParam
                    : mpPageType + " " + plan.mpPageParam + ", " + existingParamsText;

            PsiMethod pageMethod = javaFactory.createMethodFromText(
                    mpPageType + " " + plan.pageName + "(" + pageParamsText + ");", copyClass);
            PsiElement insertedPage = copyClass.addAfter(pageMethod, anchor);
            javaCodeStyle.shortenClassReferences(insertedPage);
            codeStyle.reformat(insertedPage);

            if (plan.countMethodName != null) {
                PsiMethod countMethod = javaFactory.createMethodFromText(
                        "long " + plan.countMethodName + "(" + existingParamsText + ");", copyClass);
                PsiElement insertedCount = copyClass.addAfter(countMethod, insertedPage);
                javaCodeStyle.shortenClassReferences(insertedCount);
                codeStyle.reformat(insertedCount);
            }
            return copyFile.getText();
        }

        // STANDARD_SQL
        String existingParamsText = buildParameterListText(plan.sourceMethod);
        String pageParamsText = existingParamsText.isEmpty()
                ? "@" + ParameterModel.PARAM + "(\"" + plan.offsetParam + "\") long " + plan.offsetParam
                + ", @" + ParameterModel.PARAM + "(\"" + plan.limitParam + "\") int " + plan.limitParam
                : existingParamsText
                + ", @" + ParameterModel.PARAM + "(\"" + plan.offsetParam + "\") long " + plan.offsetParam
                + ", @" + ParameterModel.PARAM + "(\"" + plan.limitParam + "\") int " + plan.limitParam;

        PsiTypeElement returnTypeElement = plan.sourceMethod.getReturnTypeElement();
        String returnTypeText = returnTypeElement != null
                ? returnTypeElement.getText()
                : (plan.sourceMethod.getReturnType() != null ? plan.sourceMethod.getReturnType().getCanonicalText() : "java.util.List");

        PsiMethod pageMethod = javaFactory.createMethodFromText(
                returnTypeText + " " + plan.pageName + "(" + pageParamsText + ");", copyClass);
        PsiMethod countMethod = javaFactory.createMethodFromText(
                "long " + plan.countMethodName + "(" + existingParamsText + ");", copyClass);

        PsiElement insertedPage = copyClass.addAfter(pageMethod, anchor);
        PsiElement insertedCount = copyClass.addAfter(countMethod, insertedPage);
        javaCodeStyle.shortenClassReferences(insertedPage);
        javaCodeStyle.shortenClassReferences(insertedCount);
        codeStyle.reformat(insertedPage);
        codeStyle.reformat(insertedCount);
        return copyFile.getText();
    }

    @NotNull
    private static String buildPageHelperJavaMethodText(@NotNull Plan plan) {
        PsiParameter[] params = plan.sourceMethod.getParameterList().getParameters();
        StringBuilder sigParams = new StringBuilder();
        StringBuilder callArgs = new StringBuilder();
        for (int i = 0; i < params.length; i++) {
            if (i > 0) {
                sigParams.append(", ");
                callArgs.append(", ");
            }
            PsiTypeElement typeEl = params[i].getTypeElement();
            String typeText = typeEl != null ? typeEl.getText() : params[i].getType().getCanonicalText();
            String pName = params[i].getName();
            sigParams.append(typeText).append(' ').append(pName);
            callArgs.append(pName);
        }
        if (sigParams.length() > 0) sigParams.append(", ");
        sigParams.append("int ").append(plan.pageNumParam).append(", int ").append(plan.pageSizeParam);

        String startCall = PAGE_HELPER_CLASS + ".startPage(" + plan.pageNumParam + ", " + plan.pageSizeParam + ");";
        String returnStmt = "return new " + PAGE_HELPER_INFO_CLASS + "<>("
                + plan.sourceMethod.getName() + "(" + callArgs + "));";
        String body;
        if (plan.pageHelperHasClearPage) {
            body = "try {\n" + startCall + "\n" + returnStmt + "\n} finally {\n"
                    + PAGE_HELPER_CLASS + ".clearPage();\n}";
        } else {
            body = startCall + "\n" + returnStmt;
        }
        return "default " + PAGE_HELPER_INFO_CLASS + "<" + plan.elementTypeText + "> "
                + plan.pageName + "(" + sigParams + ") {\n" + body + "\n}";
    }

    @Nullable
    private static String computePaginatedXmlCopy(@NotNull Project project, @NotNull Plan plan) {
        PsiFile origFile = plan.mapperRoot.getContainingFile();
        if (!(origFile instanceof XmlFile)) return null;
        int selectIdx = -1;
        XmlTag[] origSubs = plan.mapperRoot.getSubTags();
        for (int i = 0; i < origSubs.length; i++) {
            if (origSubs[i] == plan.sourceSelect) {
                selectIdx = i;
                break;
            }
        }
        if (selectIdx < 0) return null;

        XmlFile copyFile = (XmlFile) origFile.copy();
        XmlTag copyRoot = copyFile.getRootTag();
        if (copyRoot == null) return null;
        XmlTag[] copySubs = copyRoot.getSubTags();
        if (selectIdx >= copySubs.length) return null;

        XmlElementFactory xmlFactory = XmlElementFactory.getInstance(project);
        List<XmlTag> addedTags = new ArrayList<>();
        XmlTag anchor = copySubs[selectIdx];

        if (plan.mode == PaginationMode.STANDARD_SQL) {
            XmlTag pageTag = xmlFactory.createTagFromText(buildPageSelectXml(plan, currentDialect()), XMLLanguage.INSTANCE);
            XmlTag countTag = xmlFactory.createTagFromText(buildCountSelectXml(plan), XMLLanguage.INSTANCE);
            XmlTag addedPage = (XmlTag) copyRoot.addAfter(pageTag, anchor);
            XmlTag addedCount = (XmlTag) copyRoot.addAfter(countTag, addedPage);
            addedPage = MyBatisXmlFormatter.safeReformatXmlTag(project, addedPage);
            addedCount = MyBatisXmlFormatter.safeReformatXmlTag(project, addedCount);
            addedTags.add(addedPage);
            addedTags.add(addedCount);
        } else if (plan.mode == PaginationMode.PAGE_HELPER) {
            XmlTag countTag = xmlFactory.createTagFromText(buildCountSelectXml(plan), XMLLanguage.INSTANCE);
            XmlTag addedCount = (XmlTag) copyRoot.addAfter(countTag, anchor);
            addedCount = MyBatisXmlFormatter.safeReformatXmlTag(project, addedCount);
            addedTags.add(addedCount);
        } else {
            // MYBATIS_PLUS_PAGE
            XmlTag pageTag = xmlFactory.createTagFromText(buildMyBatisPlusPageSelectXml(plan), XMLLanguage.INSTANCE);
            XmlTag addedPage = (XmlTag) copyRoot.addAfter(pageTag, anchor);
            addedPage = MyBatisXmlFormatter.safeReformatXmlTag(project, addedPage);
            addedTags.add(addedPage);
            if (plan.countXmlId != null) {
                XmlTag countTag = xmlFactory.createTagFromText(buildCountSelectXml(plan), XMLLanguage.INSTANCE);
                XmlTag addedCount = (XmlTag) copyRoot.addAfter(countTag, addedPage);
                addedCount = MyBatisXmlFormatter.safeReformatXmlTag(project, addedCount);
                addedTags.add(addedCount);
            }
        }

        boolean formatSql = MyBatisSettingsState.getInstance().formatSqlInMapperXml;
        com.intellij.openapi.util.TextRange formatRange = com.intellij.openapi.util.TextRange.create(
                addedTags.get(0).getTextRange().getStartOffset(),
                addedTags.get(addedTags.size() - 1).getTextRange().getEndOffset());
        List<MyBatisXmlFormatter.Edit> edits = MyBatisXmlFormatter.collectEdits(
                copyRoot, formatRange, "    ", formatSql);
        if (edits.isEmpty()) {
            return copyFile.getText();
        }
        StringBuilder formatted = new StringBuilder(copyFile.getText());
        for (MyBatisXmlFormatter.Edit edit : edits) {
            if (edit.start >= 0 && edit.end <= formatted.length() && edit.start <= edit.end) {
                formatted.replace(edit.start, edit.end, edit.replacement);
            }
        }
        return formatted.toString();
    }

    static boolean generate(@Nullable Plan plan) {
        if (plan == null) return false;
        Project project = plan.mapperInterface.getProject();
        return SafeChangeApplier.previewAndApply(project, buildGenerationPlan(plan, plan.mode)).applied;
    }

    private static String buildPageSelectXml(@NotNull Plan plan,
                                             @NotNull MyBatisSettingsState.PaginationDialect dialect) {
        StringBuilder attrs = new StringBuilder();
        attrs.append("id=\"").append(plan.pageName).append("\"");
        appendAttrIfPresent(attrs, plan.sourceSelect, "resultMap");
        appendAttrIfPresent(attrs, plan.sourceSelect, "resultType");
        appendAttrIfPresent(attrs, plan.sourceSelect, "databaseId");

        String body;
        switch (dialect) {
            case POSTGRESQL:
                body = appendPaginationBeforeLock(
                        plan.innerXmlBody,
                        "LIMIT #{" + plan.limitParam + "} OFFSET #{" + plan.offsetParam + "}");
                break;
            case SQL_STANDARD:
                body = appendPaginationBeforeLock(
                        plan.innerXmlBody,
                        "OFFSET #{" + plan.offsetParam + "} ROWS FETCH NEXT #{" + plan.limitParam + "} ROWS ONLY");
                break;
            case ORACLE: {
                CountSqlBuilder.WithSplit withSplit = CountSqlBuilder.splitLeadingWithCte(plan.innerXmlBody);
                String coreQuery = withSplit != null ? withSplit.mainBody : plan.innerXmlBody;
                String wrappedOracle = "SELECT * FROM (SELECT tmp_page_.*, ROWNUM row_id_ FROM (\n"
                        + coreQuery
                        + "\n) tmp_page_ WHERE ROWNUM &lt;= #{" + plan.offsetParam + "} + #{" + plan.limitParam
                        + "}) WHERE row_id_ &gt; #{" + plan.offsetParam + "}";
                body = withSplit != null ? withSplit.ctePrefix + "\n" + wrappedOracle : wrappedOracle;
                break;
            }
            case MYSQL:
            default:
                body = appendPaginationBeforeLock(
                        plan.innerXmlBody,
                        "LIMIT #{" + plan.offsetParam + "}, #{" + plan.limitParam + "}");
                break;
        }
        return "<select " + attrs + ">\n" + body + "\n</select>";
    }

    @NotNull
    private static String appendPaginationBeforeLock(@NotNull String sqlBody, @NotNull String paginationClause) {
        int lockOffset = CountSqlBuilder.findTrailingLockingClauseOffset(sqlBody);
        if (lockOffset > 0 && lockOffset < sqlBody.length()) {
            String beforeLock = sqlBody.substring(0, lockOffset).trim();
            String lockClause = sqlBody.substring(lockOffset).trim();
            if (!beforeLock.isEmpty() && !lockClause.isEmpty()) {
                return beforeLock + "\n" + paginationClause + "\n" + lockClause;
            }
        }
        return sqlBody + "\n" + paginationClause;
    }

    private static String buildMyBatisPlusPageSelectXml(@NotNull Plan plan) {
        StringBuilder attrs = new StringBuilder();
        attrs.append("id=\"").append(plan.pageName).append("\"");
        appendAttrIfPresent(attrs, plan.sourceSelect, "resultMap");
        appendAttrIfPresent(attrs, plan.sourceSelect, "resultType");
        appendAttrIfPresent(attrs, plan.sourceSelect, "databaseId");
        return "<select " + attrs + ">\n" + plan.innerXmlBody + "\n</select>";
    }

    private static String buildCountSelectXml(@NotNull Plan plan) {
        StringBuilder attrs = new StringBuilder();
        attrs.append("id=\"").append(plan.countXmlId).append("\" resultType=\"java.lang.Long\"");
        appendAttrIfPresent(attrs, plan.sourceSelect, "databaseId");
        return "<select " + attrs + ">\n"
                + plan.countResult.sql
                + "\n</select>";
    }

    private static void appendAttrIfPresent(@NotNull StringBuilder sb, @NotNull XmlTag source, @NotNull String name) {
        XmlAttribute attr = source.getAttribute(name);
        if (attr != null && attr.getValue() != null && !attr.getValue().isBlank()) {
            String escaped = attr.getValue()
                    .replace("&", "&amp;")
                    .replace("\"", "&quot;")
                    .replace("<", "&lt;")
                    .replace(">", "&gt;");
            sb.append(' ').append(name).append("=\"").append(escaped).append('"');
        }
    }

    private static String buildParameterListText(@NotNull PsiMethod method) {
        PsiParameter[] params = method.getParameterList().getParameters();
        if (params.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < params.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(params[i].getText());
        }
        return sb.toString();
    }

    @Nullable
    private static XmlTag findUniqueSelect(@NotNull XmlTag root, @NotNull String id) {
        XmlTag found = null;
        for (XmlTag sub : root.getSubTags()) {
            if (!MapperStatements.isMapperTag(sub)) continue;
            if (!MapperStatements.isStatement(sub)) continue;
            if (!id.equals(sub.getAttributeValue("id"))) continue;
            if (!"select".equals(sub.getName()) || found != null) return null;
            found = sub;
        }
        return found;
    }

    private static boolean nameExists(@NotNull PsiClass owner, @NotNull String namespace, @NotNull String name) {
        if (!MapperStatements.visibleMethods(owner, name).isEmpty()) return true;
        if (owner.findMethodsByName(name, true).length > 0) return true;
        return MapperIndex.contains(owner.getProject(), namespace, name);
    }

    private static boolean hasUncommittedDocument(@NotNull Project project, @Nullable PsiFile file) {
        if (file == null) return false;
        VirtualFile vf = file.getVirtualFile();
        if (vf == null) return false;
        Document doc = FileDocumentManager.getInstance().getCachedDocument(vf);
        return doc != null && PsiDocumentManager.getInstance(project).isUncommited(doc);
    }

    private static boolean hasZeroArgStaticMethod(@NotNull PsiClass cls, @NotNull String name) {
        for (PsiMethod m : cls.findMethodsByName(name, true)) {
            if (m.hasModifierProperty(PsiModifier.STATIC) && m.getParameterList().getParametersCount() == 0) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCollectionReturnType(@Nullable PsiType type) {
        if (type == null || PsiType.VOID.equals(type)) return false;
        if (type instanceof PsiArrayType) {
            PsiType comp = ((PsiArrayType) type).getComponentType();
            if (PsiType.BYTE.equals(comp)) return false;
            PsiClass cls = PsiUtil.resolveClassInType(comp);
            return cls == null || !"java.lang.Byte".equals(cls.getQualifiedName());
        }
        return InheritanceUtil.isInheritor(type, "java.lang.Iterable");
    }

    @Nullable
    private static String extractListElementTypeText(@Nullable PsiType returnType) {
        if (returnType == null || !InheritanceUtil.isInheritor(returnType, "java.util.List")) {
            return null;
        }
        PsiType elem = PsiUtil.substituteTypeParameter(returnType, "java.util.List", 0, false);
        return concreteTypeArgumentText(elem);
    }

    @Nullable
    private static String extractCollectionElementTypeText(@Nullable PsiType returnType) {
        if (!isCollectionReturnType(returnType) || returnType == null) return null;
        PsiType elem;
        if (returnType instanceof PsiArrayType) {
            elem = ((PsiArrayType) returnType).getComponentType();
        } else {
            elem = PsiUtil.substituteTypeParameter(returnType, "java.lang.Iterable", 0, false);
        }
        return concreteTypeArgumentText(elem);
    }

    @Nullable
    private static String concreteTypeArgumentText(@Nullable PsiType elem) {
        if (elem == null || elem instanceof PsiWildcardType || elem instanceof PsiPrimitiveType) {
            return null;
        }
        PsiClass resolved = PsiUtil.resolveClassInType(elem);
        if (resolved == null) return null;
        String canonical = elem.getCanonicalText();
        return canonical != null && !canonical.isBlank() ? canonical : null;
    }

    @Nullable
    private static String canonicalTypeName(@Nullable PsiType type) {
        PsiClass cls = PsiUtil.resolveClassInType(type);
        return cls != null ? cls.getQualifiedName() : null;
    }

    @Nullable
    private static String extractParamLiteral(@NotNull PsiParameter parameter) {
        PsiAnnotation ann = parameter.getAnnotation(ParameterModel.PARAM);
        if (ann == null) return null;
        PsiAnnotationMemberValue val = ann.findDeclaredAttributeValue("value");
        if (val == null) return null;
        Object evaluated = JavaPsiFacade.getInstance(parameter.getProject())
                .getConstantEvaluationHelper().computeConstantExpression(val);
        if (evaluated instanceof String && !((String) evaluated).isBlank()) {
            return ((String) evaluated).trim();
        }
        return null;
    }

    private static void collectLocalXmlAliases(@NotNull XmlTag selectTag, @NotNull Set<String> names) {
        for (XmlTag tag : PsiTreeUtil.findChildrenOfType(selectTag, XmlTag.class)) {
            if (!MapperStatements.isMapperTag(tag)) continue;
            if ("foreach".equals(tag.getName())) {
                String item = tag.getAttributeValue("item");
                String index = tag.getAttributeValue("index");
                if (item != null && !item.isBlank()) names.add(item.trim());
                if (index != null && !index.isBlank()) names.add(index.trim());
            } else if ("bind".equals(tag.getName())) {
                String name = tag.getAttributeValue("name");
                if (name != null && !name.isBlank()) names.add(name.trim());
            }
        }
    }

    @Nullable
    private static String extractInnerXmlBody(@NotNull XmlTag selectTag) {
        ASTNode node = selectTag.getNode();
        ASTNode startEnd = node.findChildByType(XmlTokenType.XML_TAG_END);
        ASTNode endStart = node.findChildByType(XmlTokenType.XML_END_TAG_START);
        if (startEnd == null || endStart == null) return null;
        int tagOffset = selectTag.getTextRange().getStartOffset();
        int from = startEnd.getTextRange().getEndOffset() - tagOffset;
        int to = endStart.getTextRange().getStartOffset() - tagOffset;
        String full = selectTag.getText();
        if (from < 0 || to <= from || to > full.length()) return null;
        String inner = full.substring(from, to).trim();
        return CountSqlBuilder.stripTrailingSemicolon(inner);
    }
}
