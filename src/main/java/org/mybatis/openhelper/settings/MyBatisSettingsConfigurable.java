package org.mybatis.openhelper.settings;

import com.intellij.codeInsight.daemon.DaemonCodeAnalyzer;
import com.intellij.openapi.options.SearchableConfigurable;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.ui.ComboBox;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBTextField;
import org.jetbrains.annotations.Nls;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.swing.*;
import java.awt.*;
import java.util.Objects;

/**
 * Settings UI for configuring gutter icons, pagination SQL dialect, and XML SQL formatting.
 */
public final class MyBatisSettingsConfigurable implements SearchableConfigurable {
    public static final String ID = "org.mybatis.openhelper.settings";

    private JPanel panel;
    private JBCheckBox gutterIconsCheckBox;
    private ComboBox<MyBatisSettingsState.IconPreset> iconPresetCombo;
    private JBTextField customJavaIconField;
    private JBTextField customXmlIconField;
    private JBLabel javaPreviewLabel;
    private JBLabel xmlPreviewLabel;
    private ComboBox<MyBatisSettingsState.PaginationDialect> dialectCombo;
    private JBCheckBox formatSqlCheckBox;

    @Override
    public @NotNull String getId() {
        return ID;
    }

    @Override
    public @Nls(capitalization = Nls.Capitalization.Title) String getDisplayName() {
        return "MyBatis OpenHelper";
    }

    @Override
    public @Nullable JComponent createComponent() {
        panel = new JPanel(new GridBagLayout());
        GridBagConstraints gc = new GridBagConstraints();
        gc.insets = new Insets(4, 4, 4, 4);
        gc.anchor = GridBagConstraints.WEST;
        gc.fill = GridBagConstraints.HORIZONTAL;

        gutterIconsCheckBox = new JBCheckBox("Enable Mapper / XML gutter navigation icons");
        iconPresetCombo = new ComboBox<>(MyBatisSettingsState.IconPreset.values());
        customJavaIconField = new JBTextField(30);
        customXmlIconField = new JBTextField(30);
        javaPreviewLabel = new JBLabel("Java -> XML");
        xmlPreviewLabel = new JBLabel("XML -> Java");
        dialectCombo = new ComboBox<>(MyBatisSettingsState.PaginationDialect.values());
        formatSqlCheckBox = new JBCheckBox("Format SQL clauses during Reformat Code in mapper XML");

        int row = 0;
        gc.gridx = 0;
        gc.gridy = row++;
        gc.gridwidth = 2;
        panel.add(gutterIconsCheckBox, gc);

        gc.gridwidth = 1;
        gc.gridx = 0;
        gc.gridy = row;
        panel.add(new JBLabel("Gutter icon style:"), gc);
        gc.gridx = 1;
        panel.add(iconPresetCombo, gc);
        row++;

        gc.gridx = 0;
        gc.gridy = row;
        panel.add(new JBLabel("Custom Java icon path (.svg/.png):"), gc);
        gc.gridx = 1;
        panel.add(customJavaIconField, gc);
        row++;

        gc.gridx = 0;
        gc.gridy = row;
        panel.add(new JBLabel("Custom XML icon path (.svg/.png):"), gc);
        gc.gridx = 1;
        panel.add(customXmlIconField, gc);
        row++;

        JPanel previewPanel = new JPanel(new FlowLayout(FlowLayout.LEFT, 12, 0));
        previewPanel.add(javaPreviewLabel);
        previewPanel.add(xmlPreviewLabel);
        gc.gridx = 0;
        gc.gridy = row;
        panel.add(new JBLabel("Icon preview:"), gc);
        gc.gridx = 1;
        panel.add(previewPanel, gc);
        row++;

        gc.gridx = 0;
        gc.gridy = row;
        panel.add(new JBLabel("Pagination SQL dialect:"), gc);
        gc.gridx = 1;
        panel.add(dialectCombo, gc);
        row++;

        gc.gridx = 0;
        gc.gridy = row++;
        gc.gridwidth = 2;
        panel.add(formatSqlCheckBox, gc);

        gc.gridx = 0;
        gc.gridy = row;
        gc.weighty = 1.0;
        gc.weightx = 1.0;
        panel.add(Box.createVerticalGlue(), gc);

        gutterIconsCheckBox.addActionListener(e -> updateControls());
        iconPresetCombo.addActionListener(e -> updateControls());

        reset();
        return panel;
    }

    private void updateControls() {
        boolean enabled = gutterIconsCheckBox.isSelected();
        iconPresetCombo.setEnabled(enabled);
        MyBatisSettingsState.IconPreset preset = (MyBatisSettingsState.IconPreset) iconPresetCombo.getSelectedItem();
        boolean custom = enabled && preset == MyBatisSettingsState.IconPreset.CUSTOM;
        customJavaIconField.setEnabled(custom);
        customXmlIconField.setEnabled(custom);

        Icon javaIcon = custom ? MyBatisIcons.loadCustomIcon(customJavaIconField.getText()) : null;
        Icon xmlIcon = custom ? MyBatisIcons.loadCustomIcon(customXmlIconField.getText()) : null;
        javaPreviewLabel.setIcon(javaIcon != null ? javaIcon : MyBatisIcons.presetJavaIcon(preset));
        xmlPreviewLabel.setIcon(xmlIcon != null ? xmlIcon : MyBatisIcons.presetXmlIcon(preset));
    }

    @Override
    public boolean isModified() {
        MyBatisSettingsState state = MyBatisSettingsState.getInstance();
        return gutterIconsCheckBox.isSelected() != state.gutterIconsEnabled
                || !Objects.equals(iconPresetCombo.getSelectedItem(), state.iconPreset)
                || !Objects.equals(customJavaIconField.getText().trim(), state.customJavaIconPath)
                || !Objects.equals(customXmlIconField.getText().trim(), state.customXmlIconPath)
                || !Objects.equals(dialectCombo.getSelectedItem(), state.paginationDialect)
                || formatSqlCheckBox.isSelected() != state.formatSqlInMapperXml;
    }

    @Override
    public void apply() {
        MyBatisSettingsState state = MyBatisSettingsState.getInstance();
        state.gutterIconsEnabled = gutterIconsCheckBox.isSelected();
        MyBatisSettingsState.IconPreset selectedPreset = (MyBatisSettingsState.IconPreset) iconPresetCombo.getSelectedItem();
        state.iconPreset = selectedPreset != null ? selectedPreset : MyBatisSettingsState.IconPreset.OPENHELPER;
        state.customJavaIconPath = customJavaIconField.getText().trim();
        state.customXmlIconPath = customXmlIconField.getText().trim();
        MyBatisSettingsState.PaginationDialect selectedDialect =
                (MyBatisSettingsState.PaginationDialect) dialectCombo.getSelectedItem();
        state.paginationDialect = selectedDialect != null ? selectedDialect : MyBatisSettingsState.PaginationDialect.MYSQL;
        state.formatSqlInMapperXml = formatSqlCheckBox.isSelected();
        updateControls();

        for (Project project : ProjectManager.getInstance().getOpenProjects()) {
            if (!project.isDisposed()) {
                DaemonCodeAnalyzer.getInstance(project).restart();
            }
        }
    }

    @Override
    public void reset() {
        MyBatisSettingsState state = MyBatisSettingsState.getInstance();
        gutterIconsCheckBox.setSelected(state.gutterIconsEnabled);
        iconPresetCombo.setSelectedItem(state.iconPreset != null ? state.iconPreset : MyBatisSettingsState.IconPreset.OPENHELPER);
        customJavaIconField.setText(state.customJavaIconPath != null ? state.customJavaIconPath : "");
        customXmlIconField.setText(state.customXmlIconPath != null ? state.customXmlIconPath : "");
        dialectCombo.setSelectedItem(state.paginationDialect != null ? state.paginationDialect : MyBatisSettingsState.PaginationDialect.MYSQL);
        formatSqlCheckBox.setSelected(state.formatSqlInMapperXml);
        updateControls();
    }

    @Override
    public void disposeUIResources() {
        panel = null;
        gutterIconsCheckBox = null;
        iconPresetCombo = null;
        customJavaIconField = null;
        customXmlIconField = null;
        javaPreviewLabel = null;
        xmlPreviewLabel = null;
        dialectCombo = null;
        formatSqlCheckBox = null;
    }
}
