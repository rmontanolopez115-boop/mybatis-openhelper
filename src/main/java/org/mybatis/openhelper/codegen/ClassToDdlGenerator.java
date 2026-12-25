package org.mybatis.openhelper.codegen;

import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiDirectory;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiModifier;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.LocalSchemaModel;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Generates dialect-aware {@code CREATE TABLE} SQL DDL from a Java entity/POJO class.
 * Produces a dry-run {@link GenerationPlan} and never blindly overwrites existing SQL files.
 */
public final class ClassToDdlGenerator {
    private ClassToDdlGenerator() {}

    public static boolean canGenerate(@Nullable PsiClass cls) {
        if (!CodegenSupport.isProjectEntityClass(cls)) return false;
        if (cls.hasModifierProperty(PsiModifier.ABSTRACT) || CodegenSupport.hasPsiErrors(cls)) return false;
        for (CodegenSupport.EntityFieldInfo fi : CodegenSupport.inspectEntityFields(cls)) {
            if (fi.scalarMappable) return true;
        }
        return false;
    }

    public static boolean canCreateDdlFile(@Nullable PsiClass entityClass) {
        if (!canGenerate(entityClass)) return false;
        PsiDirectory targetDir = CodegenSupport.resolveResourceOrSiblingDirectory(entityClass);
        if (targetDir == null) return false;
        String fileName = CodegenSupport.inferTableName(entityClass) + ".sql";
        return targetDir.findFile(fileName) == null && targetDir.getVirtualFile().findChild(fileName) == null;
    }

    /**
     * Plans creating a new {@code <table_name>.sql} file under the module's resource root
     * (falling back to the class's containing directory). Refuses if the target file already exists.
     */
    @NotNull
    public static GenerationPlan planCreateDdlFile(@NotNull PsiClass entityClass,
                                                   @Nullable MyBatisSettingsState.PaginationDialect dialectOverride) {
        String title = "Generate SQL DDL from " + (entityClass.getName() != null ? entityClass.getName() : "class");
        if (!canGenerate(entityClass)) {
            return GenerationPlan.refused(title,
                    "Class must be a concrete project entity with at least one mappable scalar field");
        }
        MyBatisSettingsState.PaginationDialect dialect = dialectOverride != null
                ? dialectOverride
                : MyBatisSettingsState.getInstance().paginationDialect;
        if (dialect == null) dialect = MyBatisSettingsState.PaginationDialect.MYSQL;

        PsiDirectory targetDir = CodegenSupport.resolveResourceOrSiblingDirectory(entityClass);
        if (targetDir == null) {
            return GenerationPlan.refused(title, "Cannot resolve target directory for DDL file");
        }
        String tableName = CodegenSupport.inferTableName(entityClass);
        String fileName = tableName + ".sql";
        if (targetDir.findFile(fileName) != null || targetDir.getVirtualFile().findChild(fileName) != null) {
            return GenerationPlan.refused(title, "Refusing to overwrite existing DDL file: " + fileName);
        }

        List<String> warnings = new ArrayList<>();
        String ddl = renderCreateTableDdl(entityClass, tableName, dialect, warnings);
        GenerationPlan.FileChange change = GenerationPlan.FileChange.createFile(
                targetDir, fileName, ddl, "Create " + dialect.name() + " DDL for table '" + tableName + "'");
        return GenerationPlan.ready(
                title,
                "Generate CREATE TABLE " + tableName + " (" + dialect.name() + ")",
                Collections.singletonList(change), warnings);
    }

    /**
     * Plans safely appending a {@code CREATE TABLE} statement into an existing {@code .sql} file,
     * refusing if that table is already defined in the file.
     */
    @NotNull
    public static GenerationPlan planAppendToDdlFile(@NotNull PsiClass entityClass,
                                                     @NotNull PsiFile existingSqlFile,
                                                     @Nullable MyBatisSettingsState.PaginationDialect dialectOverride) {
        String title = "Append SQL DDL for " + (entityClass.getName() != null ? entityClass.getName() : "class");
        if (!canGenerate(entityClass)) {
            return GenerationPlan.refused(title,
                    "Class must be a concrete project entity with at least one mappable scalar field");
        }
        VirtualFile vf = existingSqlFile.getVirtualFile();
        if (vf == null || !vf.isValid()) {
            return GenerationPlan.refused(title, "Target SQL file is not backed by a VirtualFile");
        }
        String tableName = CodegenSupport.inferTableName(entityClass);
        String before = existingSqlFile.getText();
        LocalSchemaModel.LocalSchema parsed = LocalSchemaModel.parseSingleDdl(vf, before);
        if (parsed.findTable(tableName) != null) {
            return GenerationPlan.refused(title,
                    "Table '" + tableName + "' is already defined in " + existingSqlFile.getName());
        }

        MyBatisSettingsState.PaginationDialect dialect = dialectOverride != null
                ? dialectOverride
                : MyBatisSettingsState.getInstance().paginationDialect;
        if (dialect == null) dialect = MyBatisSettingsState.PaginationDialect.MYSQL;

        List<String> warnings = new ArrayList<>();
        String ddl = renderCreateTableDdl(entityClass, tableName, dialect, warnings);
        String separator = before.isEmpty() ? "" : (before.endsWith("\n\n") ? "" : (before.endsWith("\n") ? "\n" : "\n\n"));
        String after = before + separator + ddl;

        GenerationPlan.FileChange change = GenerationPlan.FileChange.modifyFile(
                vf, before, after, "Append CREATE TABLE '" + tableName + "' to " + existingSqlFile.getName());
        return GenerationPlan.ready(
                title,
                "Append CREATE TABLE " + tableName + " (" + dialect.name() + ")",
                Collections.singletonList(change), warnings);
    }

    @NotNull
    public static String renderCreateTableDdl(@NotNull PsiClass entityClass,
                                              @NotNull String tableName,
                                              @NotNull MyBatisSettingsState.PaginationDialect dialect,
                                              @NotNull List<String> warnings) {
        List<CodegenSupport.EntityFieldInfo> allFields = CodegenSupport.inspectEntityFields(entityClass);
        List<CodegenSupport.EntityFieldInfo> columns = new ArrayList<>();
        List<String> pkCols = new ArrayList<>();

        for (CodegenSupport.EntityFieldInfo fi : allFields) {
            if (!fi.scalarMappable) {
                warnings.add("Skipped non-scalar field '" + fi.fieldName + "' (" + fi.psiType.getPresentableText() + ")");
                continue;
            }
            columns.add(fi);
            if (fi.primaryKey) pkCols.add(fi.columnName);
        }

        StringBuilder sb = new StringBuilder();
        String classComment = CodegenSupport.extractFirstJavadocLine(entityClass.getDocComment());
        if (classComment != null) {
            sb.append("-- ").append(classComment).append('\n');
        }
        sb.append("CREATE TABLE ");
        if (dialect != MyBatisSettingsState.PaginationDialect.ORACLE) {
            sb.append("IF NOT EXISTS ");
        }
        sb.append(quoteIdent(tableName, dialect)).append(" (\n");

        boolean singlePk = pkCols.size() == 1;
        for (int i = 0; i < columns.size(); i++) {
            CodegenSupport.EntityFieldInfo col = columns.get(i);
            String sqlType = CodegenSupport.javaTypeToSqlType(
                    col.psiType, col.length, col.precision, col.scale, col.primaryKey && singlePk, dialect);
            sb.append("    ").append(quoteIdent(col.columnName, dialect)).append(' ').append(sqlType);

            boolean isSerialPk = dialect == MyBatisSettingsState.PaginationDialect.POSTGRESQL
                    && (sqlType.equals("BIGSERIAL") || sqlType.equals("SERIAL"));

            if (col.notNull && !isSerialPk) {
                sb.append(" NOT NULL");
            }
            if (col.primaryKey && singlePk && isIntegerLike(col.psiType)) {
                if (dialect == MyBatisSettingsState.PaginationDialect.MYSQL) {
                    sb.append(" AUTO_INCREMENT");
                } else if (dialect == MyBatisSettingsState.PaginationDialect.SQL_STANDARD
                        || dialect == MyBatisSettingsState.PaginationDialect.ORACLE) {
                    sb.append(" GENERATED BY DEFAULT AS IDENTITY");
                }
            }
            if (col.comment != null && !col.comment.isBlank() && dialect == MyBatisSettingsState.PaginationDialect.MYSQL) {
                sb.append(" COMMENT '").append(col.comment.replace("'", "''")).append('\'');
            }

            boolean hasMore = (i < columns.size() - 1) || !pkCols.isEmpty();
            if (hasMore) sb.append(',');
            if (col.comment != null && !col.comment.isBlank() && dialect != MyBatisSettingsState.PaginationDialect.MYSQL) {
                sb.append(" -- ").append(col.comment);
            }
            sb.append('\n');
        }

        if (!pkCols.isEmpty()) {
            sb.append("    PRIMARY KEY (");
            for (int i = 0; i < pkCols.size(); i++) {
                if (i > 0) sb.append(", ");
                sb.append(quoteIdent(pkCols.get(i), dialect));
            }
            sb.append(")\n");
        }
        sb.append(")");
        if (dialect == MyBatisSettingsState.PaginationDialect.MYSQL && classComment != null) {
            sb.append(" COMMENT='").append(classComment.replace("'", "''")).append('\'');
        }
        sb.append(";\n");
        return sb.toString();
    }

    private static boolean isIntegerLike(@NotNull com.intellij.psi.PsiType type) {
        String boxed = CodegenSupport.boxedCanonicalName(type);
        return "java.lang.Long".equals(boxed) || "java.lang.Integer".equals(boxed);
    }

    private static String quoteIdent(@NotNull String name, @NotNull MyBatisSettingsState.PaginationDialect dialect) {
        if (dialect == MyBatisSettingsState.PaginationDialect.MYSQL) {
            return "`" + name + "`";
        }
        return name;
    }
}
