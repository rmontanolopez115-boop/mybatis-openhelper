package org.mybatis.openhelper.settings;

import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.components.PersistentStateComponent;
import com.intellij.openapi.components.State;
import com.intellij.openapi.components.Storage;
import com.intellij.util.xmlb.XmlSerializerUtil;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;

/**
 * Persistent application-level settings for MyBatis OpenHelper.
 */
@State(
        name = "MyBatisOpenHelperSettings",
        storages = @Storage("mybatisOpenHelper.xml")
)
public final class MyBatisSettingsState implements PersistentStateComponent<MyBatisSettingsState> {
    public enum IconPreset {
        OPENHELPER("OpenHelper (Blue / Green)"),
        PLATFORM("IntelliJ Platform Default"),
        MINIMAL("Minimal Monochrome"),
        CUSTOM("Custom Icon Files");

        private final String label;

        IconPreset(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    public enum PaginationDialect {
        MYSQL("MySQL (LIMIT offset, limit)"),
        POSTGRESQL("PostgreSQL (LIMIT limit OFFSET offset)"),
        SQL_STANDARD("SQL Standard (OFFSET ... FETCH NEXT)"),
        ORACLE("Oracle (ROWNUM subquery)");

        private final String label;

        PaginationDialect(String label) {
            this.label = label;
        }

        @Override
        public String toString() {
            return label;
        }
    }

    public boolean gutterIconsEnabled = true;
    public IconPreset iconPreset = IconPreset.OPENHELPER;
    public String customJavaIconPath = "";
    public String customXmlIconPath = "";
    public PaginationDialect paginationDialect = PaginationDialect.MYSQL;
    public boolean formatSqlInMapperXml = true;

    @NotNull
    public static MyBatisSettingsState getInstance() {
        return ApplicationManager.getApplication().getService(MyBatisSettingsState.class);
    }

    @Override
    public @Nullable MyBatisSettingsState getState() {
        return this;
    }

    @Override
    public void loadState(@NotNull MyBatisSettingsState state) {
        XmlSerializerUtil.copyBean(state, this);
        if (this.iconPreset == null) this.iconPreset = IconPreset.OPENHELPER;
        if (this.customJavaIconPath == null) this.customJavaIconPath = "";
        if (this.customXmlIconPath == null) this.customXmlIconPath = "";
        if (this.paginationDialect == null) this.paginationDialect = PaginationDialect.MYSQL;
    }

    @NotNull
    public Icon resolveJavaIcon() {
        if (iconPreset == IconPreset.CUSTOM) {
            Icon custom = MyBatisIcons.loadCustomIcon(customJavaIconPath);
            if (custom != null) return custom;
        }
        return MyBatisIcons.presetJavaIcon(iconPreset);
    }

    @NotNull
    public Icon resolveXmlIcon() {
        if (iconPreset == IconPreset.CUSTOM) {
            Icon custom = MyBatisIcons.loadCustomIcon(customXmlIconPath);
            if (custom != null) return custom;
        }
        return MyBatisIcons.presetXmlIcon(iconPreset);
    }
}
