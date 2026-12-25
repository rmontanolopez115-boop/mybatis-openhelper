package org.mybatis.openhelper.db;

import com.intellij.psi.PsiDirectory;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.settings.MyBatisSettingsState;

/**
 * Configuration for offline database-metadata-to-CRUD generation and incremental safe merge.
 */
public final class CrudGenerationConfig {
    public final String entityPackage;
    public final String mapperPackage;
    public final @Nullable String xmlRelativeDir;
    public final @Nullable String tablePrefix;
    public final @Nullable String entityNameOverride;
    public final @Nullable String mapperNameOverride;
    public final @Nullable PsiDirectory javaSourceRoot;
    public final @Nullable PsiDirectory xmlResourceRoot;
    public final boolean generateJpaAnnotations;
    public final boolean generateMapperAnnotation;
    public final boolean allowIncrementalMerge;
    public final @Nullable MyBatisSettingsState.PaginationDialect dialect;

    private CrudGenerationConfig(Builder b) {
        this.entityPackage = b.entityPackage != null ? b.entityPackage.trim() : "";
        this.mapperPackage = b.mapperPackage != null ? b.mapperPackage.trim() : "";
        this.xmlRelativeDir = b.xmlRelativeDir != null && !b.xmlRelativeDir.isBlank() ? b.xmlRelativeDir.trim() : null;
        this.tablePrefix = b.tablePrefix != null && !b.tablePrefix.isBlank() ? b.tablePrefix.trim() : null;
        this.entityNameOverride = b.entityNameOverride != null && !b.entityNameOverride.isBlank() ? b.entityNameOverride.trim() : null;
        this.mapperNameOverride = b.mapperNameOverride != null && !b.mapperNameOverride.isBlank() ? b.mapperNameOverride.trim() : null;
        this.javaSourceRoot = b.javaSourceRoot;
        this.xmlResourceRoot = b.xmlResourceRoot;
        this.generateJpaAnnotations = b.generateJpaAnnotations;
        this.generateMapperAnnotation = b.generateMapperAnnotation;
        this.allowIncrementalMerge = b.allowIncrementalMerge;
        this.dialect = b.dialect;
    }

    @NotNull
    public static Builder builder(@NotNull String entityPackage, @NotNull String mapperPackage) {
        return new Builder(entityPackage, mapperPackage);
    }

    public static final class Builder {
        private final String entityPackage;
        private final String mapperPackage;
        private String xmlRelativeDir;
        private String tablePrefix;
        private String entityNameOverride;
        private String mapperNameOverride;
        private PsiDirectory javaSourceRoot;
        private PsiDirectory xmlResourceRoot;
        private boolean generateJpaAnnotations = false;
        private boolean generateMapperAnnotation = true;
        private boolean allowIncrementalMerge = true;
        private MyBatisSettingsState.PaginationDialect dialect;

        private Builder(@NotNull String entityPackage, @NotNull String mapperPackage) {
            this.entityPackage = entityPackage;
            this.mapperPackage = mapperPackage;
        }

        public Builder xmlRelativeDir(@Nullable String dir) {
            this.xmlRelativeDir = dir;
            return this;
        }

        public Builder tablePrefix(@Nullable String prefix) {
            this.tablePrefix = prefix;
            return this;
        }

        public Builder entityNameOverride(@Nullable String name) {
            this.entityNameOverride = name;
            return this;
        }

        public Builder mapperNameOverride(@Nullable String name) {
            this.mapperNameOverride = name;
            return this;
        }

        public Builder javaSourceRoot(@Nullable PsiDirectory root) {
            this.javaSourceRoot = root;
            return this;
        }

        public Builder xmlResourceRoot(@Nullable PsiDirectory root) {
            this.xmlResourceRoot = root;
            return this;
        }

        public Builder generateJpaAnnotations(boolean enabled) {
            this.generateJpaAnnotations = enabled;
            return this;
        }

        public Builder generateMapperAnnotation(boolean enabled) {
            this.generateMapperAnnotation = enabled;
            return this;
        }

        public Builder allowIncrementalMerge(boolean enabled) {
            this.allowIncrementalMerge = enabled;
            return this;
        }

        public Builder dialect(@Nullable MyBatisSettingsState.PaginationDialect dialect) {
            this.dialect = dialect;
            return this;
        }

        @NotNull
        public CrudGenerationConfig build() {
            return new CrudGenerationConfig(this);
        }
    }
}
