package org.mybatis.openhelper.codegen;

import com.intellij.lang.xml.XMLLanguage;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.module.ModuleUtilCore;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ModuleRootManager;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.codeStyle.CodeStyleManager;
import com.intellij.psi.javadoc.PsiDocComment;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.util.InheritanceUtil;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.util.PsiUtil;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.jetbrains.jps.model.java.JavaResourceRootType;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.LocalSchemaModel;
import org.mybatis.openhelper.sql.ResultColumnModel;

import java.util.*;

/**
 * Shared naming, SQL/Java type mapping, entity/table inspection, and non-destructive
 * in-memory PSI transformation helpers for Phase 5 code generators.
 */
public final class CodegenSupport {
    public static final String PARAM_ANNOTATION = "org.apache.ibatis.annotations.Param";

    private static final Set<String> TABLE_ANNOTATIONS = Set.of(
            "javax.persistence.Table",
            "jakarta.persistence.Table",
            "com.baomidou.mybatisplus.annotation.TableName",
            "org.springframework.data.relational.core.mapping.Table"
    );

    private static final Set<String> COLUMN_ANNOTATIONS = Set.of(
            "javax.persistence.Column",
            "jakarta.persistence.Column",
            "com.baomidou.mybatisplus.annotation.TableField",
            "org.springframework.data.relational.core.mapping.Column"
    );

    private static final Set<String> ID_ANNOTATIONS = Set.of(
            "javax.persistence.Id",
            "jakarta.persistence.Id",
            "com.baomidou.mybatisplus.annotation.TableId",
            "org.springframework.data.annotation.Id"
    );

    private static final Set<String> TRANSIENT_ANNOTATIONS = Set.of(
            "javax.persistence.Transient",
            "jakarta.persistence.Transient",
            "org.springframework.data.annotation.Transient"
    );

    private static final Set<String> NOT_NULL_ANNOTATIONS = Set.of(
            "javax.validation.constraints.NotNull",
            "jakarta.validation.constraints.NotNull",
            "javax.validation.constraints.NotBlank",
            "jakarta.validation.constraints.NotEmpty",
            "org.jetbrains.annotations.NotNull",
            "lombok.NonNull"
    );

    private static final Set<String> SIZE_ANNOTATIONS = Set.of(
            "javax.validation.constraints.Size",
            "jakarta.validation.constraints.Size"
    );

    private static final Set<String> SIMPLE_JAVA_TYPES = Set.of(
            "java.lang.String",
            "java.lang.Boolean", "java.lang.Byte", "java.lang.Short", "java.lang.Integer",
            "java.lang.Long", "java.lang.Float", "java.lang.Double", "java.lang.Character",
            "java.math.BigDecimal", "java.math.BigInteger",
            "java.util.Date", "java.sql.Date", "java.sql.Time", "java.sql.Timestamp",
            "java.time.LocalDate", "java.time.LocalTime", "java.time.LocalDateTime",
            "java.time.Instant", "java.time.OffsetDateTime", "java.time.ZonedDateTime",
            "java.util.UUID"
    );

    public static final class JavaTypeSpec {
        public final String fqn;
        public final String simpleName;
        public final boolean needsImport;

        public JavaTypeSpec(@NotNull String fqn, @NotNull String simpleName, boolean needsImport) {
            this.fqn = fqn;
            this.simpleName = simpleName;
            this.needsImport = needsImport;
        }
    }

    public static final class EntityFieldInfo {
        public final PsiField field;
        public final String fieldName;
        public final String columnName;
        public final PsiType psiType;
        public final boolean primaryKey;
        public final boolean notNull;
        public final @Nullable Integer length;
        public final @Nullable Integer precision;
        public final @Nullable Integer scale;
        public final @Nullable String comment;
        public final boolean scalarMappable;

        public EntityFieldInfo(@NotNull PsiField field, @NotNull String fieldName, @NotNull String columnName,
                               @NotNull PsiType psiType, boolean primaryKey, boolean notNull,
                               @Nullable Integer length, @Nullable Integer precision, @Nullable Integer scale,
                               @Nullable String comment, boolean scalarMappable) {
            this.field = field;
            this.fieldName = fieldName;
            this.columnName = columnName;
            this.psiType = psiType;
            this.primaryKey = primaryKey;
            this.notNull = notNull;
            this.length = length;
            this.precision = precision;
            this.scale = scale;
            this.comment = comment;
            this.scalarMappable = scalarMappable;
        }
    }

    private CodegenSupport() {}

    @NotNull
    public static String toSnakeCase(@NotNull String camel) {
        return ResultColumnModel.toSnakeCase(camel);
    }

    @NotNull
    public static String toCamelCase(@NotNull String raw) {
        String cleaned = LocalSchemaModel.stripQuotes(raw.trim());
        if (cleaned.isEmpty()) return "value";
        if (!cleaned.contains("_") && !cleaned.contains("-") && !cleaned.contains(" ")) {
            // Preserve existing camelCase while lowercasing leading uppercase char.
            if (Character.isUpperCase(cleaned.charAt(0))) {
                if (cleaned.equals(cleaned.toUpperCase(Locale.ROOT))) {
                    return cleaned.toLowerCase(Locale.ROOT);
                }
                return Character.toLowerCase(cleaned.charAt(0)) + cleaned.substring(1);
            }
            return cleaned;
        }
        StringBuilder sb = new StringBuilder(cleaned.length());
        boolean upperNext = false;
        for (int i = 0; i < cleaned.length(); i++) {
            char c = cleaned.charAt(i);
            if (c == '_' || c == '-' || c == ' ') {
                if (sb.length() > 0) upperNext = true;
            } else if (upperNext) {
                sb.append(Character.toUpperCase(c));
                upperNext = false;
            } else {
                sb.append(Character.toLowerCase(c));
            }
        }
        if (sb.length() == 0) return "value";
        if (!Character.isJavaIdentifierStart(sb.charAt(0))) {
            sb.insert(0, "col");
        }
        return sb.toString();
    }

    @NotNull
    public static String toPascalCase(@NotNull String raw) {
        String camel = toCamelCase(raw);
        if (camel.isEmpty()) return "GeneratedModel";
        return Character.toUpperCase(camel.charAt(0)) + camel.substring(1);
    }

    @NotNull
    public static String escapeXml(@NotNull String text) {
        return text.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;");
    }

    @NotNull
    public static JavaTypeSpec sqlTypeToJavaType(@Nullable String sqlTypeRaw) {
        if (sqlTypeRaw == null || sqlTypeRaw.isBlank()) {
            return new JavaTypeSpec("java.lang.Object", "Object", false);
        }
        String up = sqlTypeRaw.trim().toUpperCase(Locale.ROOT);
        // Extract base type name before '('
        int paren = up.indexOf('(');
        String base = paren > 0 ? up.substring(0, paren).trim() : up;
        String args = paren > 0 && up.endsWith(")") ? up.substring(paren + 1, up.length() - 1).trim() : "";

        if (base.startsWith("BIGINT") || base.equals("BIGSERIAL") || base.equals("INT8") || base.equals("SERIAL8")) {
            return new JavaTypeSpec("java.lang.Long", "Long", false);
        }
        if (base.equals("TINYINT") && "1".equals(args)) {
            return new JavaTypeSpec("java.lang.Boolean", "Boolean", false);
        }
        if (base.equals("BOOLEAN") || base.equals("BOOL") || base.equals("BIT")) {
            return new JavaTypeSpec("java.lang.Boolean", "Boolean", false);
        }
        if (base.equals("INT") || base.equals("INTEGER") || base.equals("SERIAL") || base.equals("INT4")
                || base.equals("SERIAL4") || base.equals("MEDIUMINT") || base.equals("SMALLINT")
                || base.equals("SMALLSERIAL") || base.equals("TINYINT") || base.equals("INT2")) {
            return new JavaTypeSpec("java.lang.Integer", "Integer", false);
        }
        if (base.startsWith("DECIMAL") || base.startsWith("NUMERIC") || base.equals("MONEY")) {
            return new JavaTypeSpec("java.math.BigDecimal", "BigDecimal", true);
        }
        if (base.equals("NUMBER")) {
            if (args.contains(",")) {
                return new JavaTypeSpec("java.math.BigDecimal", "BigDecimal", true);
            }
            if ("1".equals(args)) {
                return new JavaTypeSpec("java.lang.Boolean", "Boolean", false);
            }
            try {
                int p = Integer.parseInt(args);
                if (p <= 9) return new JavaTypeSpec("java.lang.Integer", "Integer", false);
                if (p <= 19) return new JavaTypeSpec("java.lang.Long", "Long", false);
            } catch (NumberFormatException ignored) {}
            return new JavaTypeSpec("java.math.BigDecimal", "BigDecimal", true);
        }
        if (base.startsWith("DOUBLE")) {
            return new JavaTypeSpec("java.lang.Double", "Double", false);
        }
        if (base.equals("FLOAT") || base.equals("REAL")) {
            return new JavaTypeSpec("java.lang.Float", "Float", false);
        }
        if (base.equals("DATE")) {
            return new JavaTypeSpec("java.time.LocalDate", "LocalDate", true);
        }
        if (base.equals("TIME") || base.startsWith("TIME ")) {
            return new JavaTypeSpec("java.time.LocalTime", "LocalTime", true);
        }
        if (base.startsWith("DATETIME") || base.startsWith("TIMESTAMP")) {
            return new JavaTypeSpec("java.time.LocalDateTime", "LocalDateTime", true);
        }
        if (base.contains("BLOB") || base.contains("BINARY") || base.equals("BYTEA") || base.equals("RAW")) {
            return new JavaTypeSpec("byte[]", "byte[]", false);
        }
        if (base.contains("CHAR") || base.contains("TEXT") || base.contains("CLOB")
                || base.equals("JSON") || base.equals("JSONB") || base.equals("UUID") || base.equals("ENUM")) {
            return new JavaTypeSpec("java.lang.String", "String", false);
        }
        return new JavaTypeSpec("java.lang.Object", "Object", false);
    }

    @NotNull
    public static String javaTypeToSqlType(@NotNull PsiType type,
                                           @Nullable Integer length,
                                           @Nullable Integer precision,
                                           @Nullable Integer scale,
                                           boolean primaryKey,
                                           @NotNull MyBatisSettingsState.PaginationDialect dialect) {
        if (type instanceof PsiArrayType) {
            PsiType comp = ((PsiArrayType) type).getComponentType();
            if (PsiType.BYTE.equals(comp)) {
                if (dialect == MyBatisSettingsState.PaginationDialect.POSTGRESQL) return "BYTEA";
                if (dialect == MyBatisSettingsState.PaginationDialect.ORACLE) return "BLOB";
                return "BLOB";
            }
        }

        String canonical = boxedCanonicalName(type);
        if ("java.lang.Long".equals(canonical)) {
            if (dialect == MyBatisSettingsState.PaginationDialect.POSTGRESQL && primaryKey) return "BIGSERIAL";
            if (dialect == MyBatisSettingsState.PaginationDialect.ORACLE) return "NUMBER(19)";
            return "BIGINT";
        }
        if ("java.lang.Integer".equals(canonical)) {
            if (dialect == MyBatisSettingsState.PaginationDialect.POSTGRESQL && primaryKey) return "SERIAL";
            if (dialect == MyBatisSettingsState.PaginationDialect.ORACLE) return "NUMBER(10)";
            return dialect == MyBatisSettingsState.PaginationDialect.MYSQL ? "INT" : "INTEGER";
        }
        if ("java.lang.Short".equals(canonical)) {
            return dialect == MyBatisSettingsState.PaginationDialect.ORACLE ? "NUMBER(5)" : "SMALLINT";
        }
        if ("java.lang.Byte".equals(canonical)) {
            if (dialect == MyBatisSettingsState.PaginationDialect.MYSQL) return "TINYINT";
            if (dialect == MyBatisSettingsState.PaginationDialect.ORACLE) return "NUMBER(3)";
            return "SMALLINT";
        }
        if ("java.lang.Boolean".equals(canonical)) {
            if (dialect == MyBatisSettingsState.PaginationDialect.MYSQL) return "TINYINT(1)";
            if (dialect == MyBatisSettingsState.PaginationDialect.ORACLE) return "NUMBER(1)";
            return "BOOLEAN";
        }
        if ("java.lang.Float".equals(canonical)) {
            return dialect == MyBatisSettingsState.PaginationDialect.POSTGRESQL ? "REAL" : "FLOAT";
        }
        if ("java.lang.Double".equals(canonical)) {
            return dialect == MyBatisSettingsState.PaginationDialect.MYSQL ? "DOUBLE" : "DOUBLE PRECISION";
        }
        if ("java.math.BigDecimal".equals(canonical)) {
            int p = precision != null && precision > 0 ? precision : 19;
            int s = scale != null && scale >= 0 ? scale : 2;
            String kw = dialect == MyBatisSettingsState.PaginationDialect.ORACLE ? "NUMBER" : "DECIMAL";
            return kw + "(" + p + ", " + s + ")";
        }
        if ("java.math.BigInteger".equals(canonical)) {
            return dialect == MyBatisSettingsState.PaginationDialect.ORACLE ? "NUMBER(38)" : "DECIMAL(38, 0)";
        }
        if ("java.time.LocalDate".equals(canonical) || "java.sql.Date".equals(canonical)) {
            return "DATE";
        }
        if ("java.time.LocalTime".equals(canonical) || "java.sql.Time".equals(canonical)) {
            return "TIME";
        }
        if ("java.time.LocalDateTime".equals(canonical) || "java.util.Date".equals(canonical)
                || "java.sql.Timestamp".equals(canonical) || "java.time.Instant".equals(canonical)
                || "java.time.OffsetDateTime".equals(canonical) || "java.time.ZonedDateTime".equals(canonical)) {
            return dialect == MyBatisSettingsState.PaginationDialect.MYSQL ? "DATETIME" : "TIMESTAMP";
        }
        if ("java.util.UUID".equals(canonical)) {
            if (dialect == MyBatisSettingsState.PaginationDialect.POSTGRESQL) return "UUID";
            return dialect == MyBatisSettingsState.PaginationDialect.ORACLE ? "VARCHAR2(36)" : "VARCHAR(36)";
        }
        PsiClass resolved = PsiUtil.resolveClassInType(type);
        if (resolved != null && resolved.isEnum()) {
            int len = length != null && length > 0 ? length : 64;
            return (dialect == MyBatisSettingsState.PaginationDialect.ORACLE ? "VARCHAR2(" : "VARCHAR(") + len + ")";
        }
        int len = length != null && length > 0 ? length : 255;
        return (dialect == MyBatisSettingsState.PaginationDialect.ORACLE ? "VARCHAR2(" : "VARCHAR(") + len + ")";
    }

    @NotNull
    public static String boxedCanonicalName(@NotNull PsiType type) {
        if (type instanceof PsiPrimitiveType) {
            String boxed = ((PsiPrimitiveType) type).getBoxedTypeName();
            if (boxed != null) return boxed;
        }
        PsiClass cls = PsiUtil.resolveClassInType(type);
        if (cls != null && cls.getQualifiedName() != null) {
            return cls.getQualifiedName();
        }
        return type.getCanonicalText();
    }

    public static boolean isScalarMappableType(@Nullable PsiType type) {
        if (type == null || PsiType.VOID.equals(type)) return false;
        if (type instanceof PsiPrimitiveType) return true;
        if (type instanceof PsiArrayType) {
            PsiType comp = ((PsiArrayType) type).getComponentType();
            return PsiType.BYTE.equals(comp);
        }
        PsiClass cls = PsiUtil.resolveClassInType(type);
        if (cls == null) return false;
        if (cls.isEnum()) return true;
        String qn = cls.getQualifiedName();
        return qn != null && SIMPLE_JAVA_TYPES.contains(qn);
    }

    public static boolean hasParamAnnotationOnClasspath(@NotNull Project project) {
        PsiClass cls = JavaPsiFacade.getInstance(project)
                .findClass(PARAM_ANNOTATION, GlobalSearchScope.allScope(project));
        return cls != null && cls.isAnnotationType();
    }

    @NotNull
    public static String inferTableName(@NotNull PsiClass entityClass) {
        for (PsiAnnotation ann : entityClass.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (qn == null || !TABLE_ANNOTATIONS.contains(qn)) continue;
            String name = readStringAttribute(ann, "name");
            if (name != null && !name.isBlank()) return LocalSchemaModel.stripQuotes(name.trim());
            String val = readStringAttribute(ann, "value");
            if (val != null && !val.isBlank()) return LocalSchemaModel.stripQuotes(val.trim());
        }
        String simple = entityClass.getName();
        String base = simple != null ? toSnakeCase(simple) : "entity";
        List<String> prefixes = org.mybatis.openhelper.spring.SpringMapperModel.tablePrefixesForEntity(entityClass);
        if (prefixes.size() == 1 && !prefixes.get(0).isBlank()) {
            String prefix = prefixes.get(0).trim();
            if (!base.toLowerCase(Locale.ROOT).startsWith(prefix.toLowerCase(Locale.ROOT))) {
                return prefix + base;
            }
        }
        return base;
    }

    @Nullable
    public static LocalSchemaModel.SchemaTable resolveTableForEntity(@NotNull PsiClass entityClass,
                                                                     @NotNull LocalSchemaModel.LocalSchema schema) {
        if (schema.isEmpty()) return null;
        String annotatedOrSnake = inferTableName(entityClass);
        LocalSchemaModel.SchemaTable exact = schema.findTable(annotatedOrSnake);
        if (exact != null) return exact;

        String simple = entityClass.getName();
        if (simple == null) return null;
        String snake = toSnakeCase(simple);
        List<LocalSchemaModel.SchemaTable> candidates = new ArrayList<>();
        for (String prefix : org.mybatis.openhelper.spring.SpringMapperModel.tablePrefixesForEntity(entityClass)) {
            LocalSchemaModel.SchemaTable pTable = schema.findTable(prefix + snake);
            if (pTable != null && !candidates.contains(pTable)) candidates.add(pTable);
        }
        LocalSchemaModel.SchemaTable plainSnake = schema.findTable(snake);
        if (plainSnake != null && !candidates.contains(plainSnake)) candidates.add(plainSnake);
        LocalSchemaModel.SchemaTable prefixed = schema.findTable("t_" + snake);
        if (prefixed != null && !candidates.contains(prefixed)) candidates.add(prefixed);
        LocalSchemaModel.SchemaTable plural = schema.findTable(snake + "s");
        if (plural != null && !candidates.contains(plural)) candidates.add(plural);
        return candidates.size() == 1 ? candidates.get(0) : null;
    }

    public static boolean isNonExistentTableField(@NotNull PsiField field) {
        PsiAnnotation tf = field.getAnnotation("com.baomidou.mybatisplus.annotation.TableField");
        if (tf == null) return false;
        PsiAnnotationMemberValue existVal = tf.findDeclaredAttributeValue("exist");
        if (existVal == null) return false;
        Object evaluated = JavaPsiFacade.getInstance(field.getProject())
                .getConstantEvaluationHelper().computeConstantExpression(existVal);
        return Boolean.FALSE.equals(evaluated);
    }

    @NotNull
    public static List<EntityFieldInfo> inspectEntityFields(@NotNull PsiClass entityClass) {
        List<EntityFieldInfo> result = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (PsiField field : entityClass.getAllFields()) {
            if (field.hasModifierProperty(PsiModifier.STATIC) || field.hasModifierProperty(PsiModifier.TRANSIENT)) {
                continue;
            }
            PsiClass declaring = field.getContainingClass();
            if (declaring != null && "java.lang.Object".equals(declaring.getQualifiedName())) continue;
            if ("serialVersionUID".equals(field.getName())) continue;
            if (hasAnyAnnotation(field, TRANSIENT_ANNOTATIONS)) continue;
            if (isNonExistentTableField(field)) continue;
            if (!seen.add(field.getName())) continue;

            boolean pk = hasAnyAnnotation(field, ID_ANNOTATIONS) || "id".equals(field.getName());
            String colName = extractColumnName(field);
            if (colName == null || colName.isBlank()) {
                colName = toSnakeCase(field.getName());
            }
            boolean notNull = pk || field.getType() instanceof PsiPrimitiveType
                    || hasAnyAnnotation(field, NOT_NULL_ANNOTATIONS)
                    || isColumnNotNull(field);
            Integer length = extractColumnIntAttr(field, "length");
            if (length == null) length = extractSizeMax(field);
            Integer precision = extractColumnIntAttr(field, "precision");
            Integer scale = extractColumnIntAttr(field, "scale");
            String comment = extractFirstJavadocLine(field.getDocComment());
            boolean scalar = isScalarMappableType(field.getType());

            result.add(new EntityFieldInfo(field, field.getName(), colName, field.getType(),
                    pk, notNull, length, precision, scale, comment, scalar));
        }
        return result;
    }

    /**
     * Resolves the unique target domain entity class for a mapper interface using:
     * 1) Generic superinterface parameter (e.g. BaseMapper&lt;User&gt;),
     * 2) Unique &lt;resultMap type&gt; in the mapper's XML,
     * 3) Unique project entity referenced by existing mapper method return/param types,
     * 4) Unique naming convention match (&lt;Entity&gt;Mapper / &lt;Entity&gt;Dao) in same or sibling model/entity packages.
     * Fails closed (returns null) if ambiguous or unresolvable.
     */
    @Nullable
    public static PsiClass resolveTargetEntityForMapper(@NotNull PsiClass mapperInterface) {
        Project project = mapperInterface.getProject();

        // 1. Generic superinterface argument (e.g., BaseMapper<User>)
        Set<PsiClass> genericEntities = new LinkedHashSet<>();
        for (PsiClassType superType : mapperInterface.getExtendsListTypes()) {
            for (PsiType param : superType.getParameters()) {
                PsiClass candidate = unwrapEntityClass(param);
                if (isProjectEntityClass(candidate)) {
                    genericEntities.add(candidate);
                }
            }
        }
        if (genericEntities.size() == 1) return genericEntities.iterator().next();

        // 2. Mapper XML <resultMap type="..."> or <select resultType="...">
        XmlTag mapperRoot = MapperXmlSupport.uniqueMapperRoot(mapperInterface);
        if (mapperRoot != null) {
            Set<PsiClass> xmlEntities = new LinkedHashSet<>();
            for (XmlTag sub : mapperRoot.getSubTags()) {
                if (!MapperXmlSupport.isMapperTag(sub)) continue;
                String rawType = null;
                if ("resultMap".equals(sub.getName())) {
                    rawType = sub.getAttributeValue("type");
                } else if ("select".equals(sub.getName())) {
                    rawType = sub.getAttributeValue("resultType");
                }
                if (rawType != null && !rawType.isBlank()) {
                    PsiClass resolved = MapperXmlSupport.resolveUniqueClass(project, rawType, true);
                    if (isProjectEntityClass(resolved)) {
                        xmlEntities.add(resolved);
                    }
                }
            }
            if (xmlEntities.size() == 1) return xmlEntities.iterator().next();
        }

        // 3. Existing mapper methods' return types
        Set<PsiClass> methodEntities = new LinkedHashSet<>();
        for (PsiMethod m : mapperInterface.getMethods()) {
            PsiClass retEntity = unwrapEntityClass(m.getReturnType());
            if (isProjectEntityClass(retEntity)) {
                methodEntities.add(retEntity);
            }
        }
        if (methodEntities.size() == 1) return methodEntities.iterator().next();

        // 4. Naming convention: UserMapper / UserDao -> User in same or sibling entity/model/domain/pojo package
        String name = mapperInterface.getName();
        if (name == null) return null;
        String baseName = null;
        for (String suffix : new String[]{"Mapper", "Dao", "Repository"}) {
            if (name.endsWith(suffix) && name.length() > suffix.length()) {
                baseName = name.substring(0, name.length() - suffix.length());
                break;
            }
        }
        if (baseName == null) return null;

        PsiFile file = mapperInterface.getContainingFile();
        String pkg = file instanceof PsiJavaFile ? ((PsiJavaFile) file).getPackageName() : "";
        String parentPkg = pkg.contains(".") ? pkg.substring(0, pkg.lastIndexOf('.')) : pkg;

        List<String> candidatePackages = new ArrayList<>();
        if (!pkg.isEmpty()) candidatePackages.add(pkg);
        for (String sub : new String[]{"entity", "model", "domain", "pojo", "dto"}) {
            if (!pkg.isEmpty()) candidatePackages.add(pkg + "." + sub);
            if (!parentPkg.isEmpty() && !parentPkg.equals(pkg)) candidatePackages.add(parentPkg + "." + sub);
        }
        if (!parentPkg.isEmpty() && !parentPkg.equals(pkg)) candidatePackages.add(parentPkg);

        JavaPsiFacade facade = JavaPsiFacade.getInstance(project);
        GlobalSearchScope scope = GlobalSearchScope.projectScope(project);
        Set<PsiClass> matches = new LinkedHashSet<>();
        for (String p : candidatePackages) {
            String fqn = p.isEmpty() ? baseName : p + "." + baseName;
            for (PsiClass c : facade.findClasses(fqn, scope)) {
                if (isProjectEntityClass(c)) matches.add(c);
            }
        }
        return matches.size() == 1 ? matches.iterator().next() : null;
    }

    public static boolean isProjectEntityClass(@Nullable PsiClass cls) {
        if (cls == null || cls.isInterface() || cls.isAnnotationType() || cls.isEnum()
                || cls instanceof PsiTypeParameter || cls instanceof PsiAnonymousClass) {
            return false;
        }
        String qn = cls.getQualifiedName();
        if (qn == null || qn.startsWith("java.") || qn.startsWith("javax.") || qn.startsWith("org.apache.ibatis.")) {
            return false;
        }
        return cls.getManager().isInProject(cls);
    }

    @Nullable
    public static PsiClass unwrapEntityClass(@Nullable PsiType type) {
        if (type == null || PsiType.VOID.equals(type)) return null;
        if (type instanceof PsiArrayType) {
            return PsiUtil.resolveClassInType(((PsiArrayType) type).getComponentType());
        }
        if (InheritanceUtil.isInheritor(type, "java.lang.Iterable")) {
            PsiType elem = PsiUtil.substituteTypeParameter(type, "java.lang.Iterable", 0, false);
            return PsiUtil.resolveClassInType(elem);
        }
        for (String mpPage : org.mybatis.openhelper.spring.SpringMapperModel.MYBATIS_PLUS_PAGE_TYPES) {
            if (InheritanceUtil.isInheritor(type, mpPage)) {
                PsiType elem = PsiUtil.substituteTypeParameter(type, mpPage, 0, false);
                PsiClass resolved = PsiUtil.resolveClassInType(elem);
                if (resolved != null) return resolved;
            }
        }
        PsiClass cls = PsiUtil.resolveClassInType(type);
        if (cls != null && "java.util.Optional".equals(cls.getQualifiedName())) {
            PsiType elem = PsiUtil.substituteTypeParameter(type, "java.util.Optional", 0, false);
            return PsiUtil.resolveClassInType(elem);
        }
        return cls;
    }

    /**
     * Resolves a target directory under the module's Java resource root (e.g. {@code sql/}),
     * falling back to the element's containing directory when no resource root exists.
     */
    @Nullable
    public static PsiDirectory resolveResourceOrSiblingDirectory(@NotNull PsiElement contextElement) {
        Project project = contextElement.getProject();
        Module module = ModuleUtilCore.findModuleForPsiElement(contextElement);
        if (module != null) {
            List<VirtualFile> resourceRoots = ModuleRootManager.getInstance(module)
                    .getSourceRoots(JavaResourceRootType.RESOURCE);
            for (VirtualFile root : resourceRoots) {
                if (root != null && root.isValid()) {
                    PsiDirectory psiRoot = PsiManager.getInstance(project).findDirectory(root);
                    if (psiRoot != null) return psiRoot;
                }
            }
        }
        PsiFile file = contextElement.getContainingFile();
        return file != null ? file.getContainingDirectory() : null;
    }

    /**
     * Computes updated Java file text by appending one or more method declarations to a mapper interface
     * and adding any missing imports on an in-memory PSI copy (without touching the real file).
     */
    @Nullable
    public static String previewJavaAddMethods(@NotNull PsiClass mapperInterface,
                                               @NotNull List<String> methodDeclarations,
                                               @NotNull Collection<String> requiredImports) {
        PsiFile origFile = mapperInterface.getContainingFile();
        if (!(origFile instanceof PsiJavaFile)) return null;
        Project project = mapperInterface.getProject();

        PsiJavaFile copyFile = (PsiJavaFile) origFile.copy();
        PsiClass copyClass = findMatchingClass(copyFile, mapperInterface.getQualifiedName());
        if (copyClass == null) return null;

        List<PsiElement> addedImports = addMissingImportsCollecting(project, copyFile, requiredImports);
        PsiElementFactory factory = JavaPsiFacade.getInstance(project).getElementFactory();
        List<PsiElement> addedMethods = new ArrayList<>();
        for (String decl : methodDeclarations) {
            PsiMethod method = factory.createMethodFromText(decl, copyClass);
            addedMethods.add(copyClass.add(method));
        }
        CodeStyleManager codeStyle = CodeStyleManager.getInstance(project);
        for (PsiElement imp : addedImports) {
            if (imp.isValid()) codeStyle.reformat(imp);
        }
        for (PsiElement added : addedMethods) {
            if (added.isValid()) codeStyle.reformat(added);
        }
        return copyFile.getText();
    }

    /**
     * Computes updated Java file text by replacing a specific method signature in a mapper interface
     * on an in-memory PSI copy (preserving existing annotations/comments on other methods).
     */
    @Nullable
    public static String previewJavaReplaceMethod(@NotNull PsiMethod originalMethod,
                                                  @NotNull String newMethodDeclaration,
                                                  @NotNull Collection<String> requiredImports) {
        PsiClass owner = originalMethod.getContainingClass();
        if (owner == null) return null;
        PsiFile origFile = owner.getContainingFile();
        if (!(origFile instanceof PsiJavaFile)) return null;
        Project project = owner.getProject();

        int methodIndex = -1;
        PsiMethod[] origMethods = owner.getMethods();
        for (int i = 0; i < origMethods.length; i++) {
            if (origMethods[i] == originalMethod) {
                methodIndex = i;
                break;
            }
        }
        if (methodIndex < 0) return null;

        PsiJavaFile copyFile = (PsiJavaFile) origFile.copy();
        PsiClass copyClass = findMatchingClass(copyFile, owner.getQualifiedName());
        if (copyClass == null) return null;
        PsiMethod[] copyMethods = copyClass.getMethods();
        if (methodIndex >= copyMethods.length) return null;

        List<PsiElement> addedImports = addMissingImportsCollecting(project, copyFile, requiredImports);
        PsiElementFactory factory = JavaPsiFacade.getInstance(project).getElementFactory();
        PsiMethod replacement = factory.createMethodFromText(newMethodDeclaration, copyClass);
        PsiElement replaced = copyMethods[methodIndex].replace(replacement);
        CodeStyleManager codeStyle = CodeStyleManager.getInstance(project);
        for (PsiElement imp : addedImports) {
            if (imp.isValid()) codeStyle.reformat(imp);
        }
        if (replaced.isValid()) {
            codeStyle.reformat(replaced);
        }
        return copyFile.getText();
    }

    /**
     * Computes updated XML file text by appending one or more XML tags into a mapper root
     * on an in-memory PSI copy (without touching the real file or reformatting existing sibling tags).
     */
    @Nullable
    public static String previewXmlAppendTags(@NotNull XmlTag mapperRoot, @NotNull List<String> tagTexts) {
        PsiFile origFile = mapperRoot.getContainingFile();
        if (!(origFile instanceof XmlFile)) return null;
        Project project = mapperRoot.getProject();

        XmlFile copyFile = (XmlFile) origFile.copy();
        XmlTag copyRoot = copyFile.getRootTag();
        if (copyRoot == null) return null;

        XmlElementFactory xmlFactory = XmlElementFactory.getInstance(project);
        for (String tagText : tagTexts) {
            XmlTag tag = xmlFactory.createTagFromText(tagText, XMLLanguage.INSTANCE);
            XmlTag added = copyRoot.addSubTag(tag, false);
            MapperXmlSupport.safeReformatXmlTag(project, added);
        }
        return copyFile.getText();
    }

    /**
     * Computes updated XML file text by inserting tags right before a target statement tag
     * and optionally updating attributes on that target statement tag (on an in-memory PSI copy,
     * without reformatting existing statements or altering existing SQL text).
     */
    @Nullable
    public static String previewXmlInsertBeforeAndUpdate(@NotNull XmlTag targetStatement,
                                                         @NotNull List<String> tagsBefore,
                                                         @Nullable String setResultMapAttr,
                                                         boolean removeResultTypeAttr) {
        PsiFile origFile = targetStatement.getContainingFile();
        XmlTag origRoot = targetStatement.getParentTag();
        if (!(origFile instanceof XmlFile) || origRoot == null) return null;

        int subIndex = -1;
        XmlTag[] origSubs = origRoot.getSubTags();
        for (int i = 0; i < origSubs.length; i++) {
            if (origSubs[i] == targetStatement) {
                subIndex = i;
                break;
            }
        }
        if (subIndex < 0) return null;

        Project project = targetStatement.getProject();
        XmlFile copyFile = (XmlFile) origFile.copy();
        XmlTag copyRoot = copyFile.getRootTag();
        if (copyRoot == null) return null;
        XmlTag[] copySubs = copyRoot.getSubTags();
        if (subIndex >= copySubs.length) return null;

        XmlTag copyTarget = copySubs[subIndex];
        XmlElementFactory xmlFactory = XmlElementFactory.getInstance(project);
        List<XmlTag> inserted = new ArrayList<>();
        for (String tagText : tagsBefore) {
            XmlTag tag = xmlFactory.createTagFromText(tagText, XMLLanguage.INSTANCE);
            PsiElement added = copyRoot.addBefore(tag, copyTarget);
            if (added instanceof XmlTag) {
                inserted.add((XmlTag) added);
            }
        }
        if (removeResultTypeAttr && copyTarget.getAttribute("resultType") != null) {
            copyTarget.setAttribute("resultType", null);
        }
        if (setResultMapAttr != null && !setResultMapAttr.isBlank()) {
            copyTarget.setAttribute("resultMap", setResultMapAttr);
        }
        for (XmlTag added : inserted) {
            if (added.isValid()) {
                MapperXmlSupport.safeReformatXmlTag(project, added);
            }
        }
        return copyFile.getText();
    }

    public static void addMissingImports(@NotNull Project project,
                                         @NotNull PsiJavaFile javaFile,
                                         @NotNull Collection<String> fqns) {
        addMissingImportsCollecting(project, javaFile, fqns);
    }

    @NotNull
    public static List<PsiElement> addMissingImportsCollecting(@NotNull Project project,
                                                               @NotNull PsiJavaFile javaFile,
                                                               @NotNull Collection<String> fqns) {
        List<PsiElement> added = new ArrayList<>();
        PsiImportList importList = javaFile.getImportList();
        if (importList == null) return added;
        String currentPkg = javaFile.getPackageName();
        PsiElementFactory factory = JavaPsiFacade.getInstance(project).getElementFactory();

        Set<String> existing = new HashSet<>();
        for (PsiImportStatement stmt : importList.getImportStatements()) {
            String qn = stmt.getQualifiedName();
            if (qn != null) existing.add(qn);
        }

        for (String fqn : fqns) {
            if (fqn == null || fqn.isBlank() || fqn.startsWith("java.lang.") || !fqn.contains(".")) continue;
            String pkg = fqn.substring(0, fqn.lastIndexOf('.'));
            if (pkg.equals(currentPkg)) continue;
            if (!existing.add(fqn)) continue;
            PsiClass resolved = JavaPsiFacade.getInstance(project)
                    .findClass(fqn, GlobalSearchScope.allScope(project));
            if (resolved != null) {
                added.add(importList.add(factory.createImportStatement(resolved)));
            } else {
                // Fallback for types not yet created or outside current index: parse dummy file import.
                PsiJavaFile dummy = (PsiJavaFile) PsiFileFactory.getInstance(project)
                        .createFileFromText("Dummy.java", com.intellij.ide.highlighter.JavaFileType.INSTANCE,
                                "import " + fqn + ";\nclass Dummy {}");
                PsiImportList dummyList = dummy.getImportList();
                if (dummyList != null && dummyList.getImportStatements().length == 1) {
                    added.add(importList.add(dummyList.getImportStatements()[0]));
                }
            }
        }
        return added;
    }

    @Nullable
    public static PsiClass findMatchingClass(@NotNull PsiJavaFile javaFile, @Nullable String fqn) {
        if (fqn == null) return null;
        for (PsiClass cls : javaFile.getClasses()) {
            if (fqn.equals(cls.getQualifiedName())) return cls;
        }
        return null;
    }

    public static boolean xmlHasElementId(@NotNull XmlTag mapperRoot, @NotNull String id) {
        for (XmlTag sub : mapperRoot.getSubTags()) {
            if (!MapperXmlSupport.isMapperTag(sub)) continue;
            if (id.equals(sub.getAttributeValue("id"))) return true;
        }
        return false;
    }

    public static boolean hasAnyAnnotation(@NotNull PsiModifierListOwner owner, @NotNull Set<String> fqns) {
        for (PsiAnnotation ann : owner.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (qn != null && fqns.contains(qn)) return true;
        }
        return false;
    }

    @Nullable
    public static String extractColumnName(@NotNull PsiField field) {
        for (PsiAnnotation ann : field.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (qn == null || (!COLUMN_ANNOTATIONS.contains(qn) && !ID_ANNOTATIONS.contains(qn))) continue;
            String name = readStringAttribute(ann, "name");
            if (name != null && !name.isBlank()) return LocalSchemaModel.stripQuotes(name.trim());
            String value = readStringAttribute(ann, "value");
            if (value != null && !value.isBlank()) return LocalSchemaModel.stripQuotes(value.trim());
        }
        return null;
    }

    private static boolean isColumnNotNull(@NotNull PsiField field) {
        for (PsiAnnotation ann : field.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (qn == null || !COLUMN_ANNOTATIONS.contains(qn)) continue;
            PsiAnnotationMemberValue val = ann.findDeclaredAttributeValue("nullable");
            if (val != null && "false".equals(val.getText().trim())) return true;
        }
        return false;
    }

    @Nullable
    private static Integer extractColumnIntAttr(@NotNull PsiField field, @NotNull String attr) {
        for (PsiAnnotation ann : field.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (qn == null || !COLUMN_ANNOTATIONS.contains(qn)) continue;
            Integer v = readIntAttribute(ann, attr);
            if (v != null) return v;
        }
        return null;
    }

    @Nullable
    private static Integer extractSizeMax(@NotNull PsiField field) {
        for (PsiAnnotation ann : field.getAnnotations()) {
            String qn = ann.getQualifiedName();
            if (qn == null || !SIZE_ANNOTATIONS.contains(qn)) continue;
            Integer v = readIntAttribute(ann, "max");
            if (v != null) return v;
        }
        return null;
    }

    @Nullable
    public static String readStringAttribute(@NotNull PsiAnnotation ann, @NotNull String attrName) {
        PsiAnnotationMemberValue val = ann.findDeclaredAttributeValue(attrName);
        if (val == null) return null;
        Object evaluated = JavaPsiFacade.getInstance(ann.getProject())
                .getConstantEvaluationHelper().computeConstantExpression(val);
        return evaluated instanceof String ? (String) evaluated : null;
    }

    @Nullable
    private static Integer readIntAttribute(@NotNull PsiAnnotation ann, @NotNull String attrName) {
        PsiAnnotationMemberValue val = ann.findDeclaredAttributeValue(attrName);
        if (val == null) return null;
        Object evaluated = JavaPsiFacade.getInstance(ann.getProject())
                .getConstantEvaluationHelper().computeConstantExpression(val);
        return evaluated instanceof Number ? ((Number) evaluated).intValue() : null;
    }

    @Nullable
    public static String extractFirstJavadocLine(@Nullable PsiDocComment doc) {
        if (doc == null) return null;
        StringBuilder sb = new StringBuilder();
        for (PsiElement el : doc.getDescriptionElements()) {
            String t = el.getText().replace('\n', ' ').trim();
            if (!t.isEmpty()) {
                if (sb.length() > 0) sb.append(' ');
                sb.append(t);
            }
        }
        String res = sb.toString().replaceAll("\\s+", " ").trim();
        return res.isEmpty() ? null : res;
    }

    public static boolean hasPsiErrors(@Nullable PsiElement element) {
        return element == null || PsiTreeUtil.hasErrorElements(element);
    }
}
