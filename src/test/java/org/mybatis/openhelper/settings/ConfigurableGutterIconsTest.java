package org.mybatis.openhelper.settings;

import com.intellij.codeInsight.daemon.GutterMark;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

public class ConfigurableGutterIconsTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void tearDown() throws Exception {
        try {
            MyBatisSettingsState state = MyBatisSettingsState.getInstance();
            state.gutterIconsEnabled = true;
            state.iconPreset = MyBatisSettingsState.IconPreset.OPENHELPER;
            state.customJavaIconPath = "";
            state.customXmlIconPath = "";
            state.paginationDialect = MyBatisSettingsState.PaginationDialect.MYSQL;
            state.formatSqlInMapperXml = true;
        } finally {
            super.tearDown();
        }
    }

    public void testGutterIconsRespectPresetsToggleAndCustomFilesWithSafeFallback() throws Exception {
        PsiFile javaFile = myFixture.addFileToProject("demo/IconMapper.java",
                "package demo; public interface IconMapper { void ping(); }");
        PsiFile xmlFile = myFixture.addFileToProject("IconMapper.xml",
                "<mapper namespace='demo.IconMapper'><select id='ping'>SELECT 1</select></mapper>");

        MyBatisSettingsState state = MyBatisSettingsState.getInstance();

        // Default preset (OPENHELPER): distinct non-null Java and XML icons.
        state.gutterIconsEnabled = true;
        state.iconPreset = MyBatisSettingsState.IconPreset.OPENHELPER;
        Icon openHelperJava = singleMarkerIcon(javaFile, "ping");
        Icon openHelperXml = singleMarkerIcon(xmlFile, "ping");
        assertNotNull(openHelperJava);
        assertNotNull(openHelperXml);
        assertEquals(MyBatisIcons.OPENHELPER_JAVA, openHelperJava);
        assertEquals(MyBatisIcons.OPENHELPER_XML, openHelperXml);
        assertNotSame(openHelperJava, openHelperXml);

        // Switching to PLATFORM preset changes emitted gutter icons.
        state.iconPreset = MyBatisSettingsState.IconPreset.PLATFORM;
        assertEquals(MyBatisIcons.PLATFORM_JAVA, singleMarkerIcon(javaFile, "ping"));
        assertEquals(MyBatisIcons.PLATFORM_XML, singleMarkerIcon(xmlFile, "ping"));

        // Switching to MINIMAL preset changes emitted gutter icons.
        state.iconPreset = MyBatisSettingsState.IconPreset.MINIMAL;
        assertEquals(MyBatisIcons.MINIMAL_JAVA, singleMarkerIcon(javaFile, "ping"));
        assertEquals(MyBatisIcons.MINIMAL_XML, singleMarkerIcon(xmlFile, "ping"));

        // Disabling gutter icons suppresses markers on both Java and XML.
        state.gutterIconsEnabled = false;
        assertEmpty(markers(javaFile, "ping"));
        assertEmpty(markers(xmlFile, "ping"));

        // Custom preset with valid PNG and SVG files loads custom icons; invalid path safely falls back.
        state.gutterIconsEnabled = true;
        state.iconPreset = MyBatisSettingsState.IconPreset.CUSTOM;
        Path tempDir = Files.createTempDirectory("mybatis-openhelper-icon-test");
        try {
            File pngFile = tempDir.resolve("customJava.png").toFile();
            BufferedImage img = new BufferedImage(16, 16, BufferedImage.TYPE_INT_ARGB);
            assertTrue(ImageIO.write(img, "png", pngFile));

            Path badFile = tempDir.resolve("corrupt.svg");
            Files.writeString(badFile, "not valid svg content");

            state.customJavaIconPath = pngFile.getAbsolutePath();
            state.customXmlIconPath = badFile.toAbsolutePath().toString();

            Icon customJava = singleMarkerIcon(javaFile, "ping");
            Icon fallbackXml = singleMarkerIcon(xmlFile, "ping");
            assertNotNull(customJava);
            assertNotSame(MyBatisIcons.OPENHELPER_JAVA, customJava);
            assertEquals(16, customJava.getIconWidth());
            // Corrupt SVG falls back cleanly to default preset icon without throwing.
            assertEquals(MyBatisIcons.OPENHELPER_XML, fallbackXml);

            // Missing file path also falls back safely.
            state.customJavaIconPath = tempDir.resolve("missing.png").toAbsolutePath().toString();
            assertEquals(MyBatisIcons.OPENHELPER_JAVA, singleMarkerIcon(javaFile, "ping"));
        } finally {
            Files.walk(tempDir)
                    .sorted((a, b) -> b.compareTo(a))
                    .map(Path::toFile)
                    .forEach(File::delete);
        }
    }

    public void testSettingsConfigurableLifecycleAndStatePersistence() {
        MyBatisSettingsState state = MyBatisSettingsState.getInstance();
        MyBatisSettingsState copy = new MyBatisSettingsState();
        copy.gutterIconsEnabled = false;
        copy.iconPreset = MyBatisSettingsState.IconPreset.MINIMAL;
        copy.paginationDialect = MyBatisSettingsState.PaginationDialect.POSTGRESQL;
        copy.formatSqlInMapperXml = false;
        state.loadState(copy);

        assertFalse(state.gutterIconsEnabled);
        assertEquals(MyBatisSettingsState.IconPreset.MINIMAL, state.iconPreset);
        assertEquals(MyBatisSettingsState.PaginationDialect.POSTGRESQL, state.paginationDialect);
        assertFalse(state.formatSqlInMapperXml);

        MyBatisSettingsConfigurable configurable = new MyBatisSettingsConfigurable();
        assertEquals(MyBatisSettingsConfigurable.ID, configurable.getId());
        assertEquals("MyBatis OpenHelper", configurable.getDisplayName());
        JComponent ui = configurable.createComponent();
        assertNotNull(ui);
        assertFalse(configurable.isModified());
        configurable.apply();
        configurable.reset();
        configurable.disposeUIResources();
    }

    private Icon singleMarkerIcon(PsiFile file, String token) {
        List<GutterMark> result = markers(file, token);
        assertEquals(1, result.size());
        return result.get(0).getIcon();
    }

    private List<GutterMark> markers(PsiFile file, String token) {
        myFixture.openFileInEditor(file.getVirtualFile());
        int offset = file.getText().indexOf(token);
        assertTrue(offset >= 0);
        myFixture.getEditor().getCaretModel().moveToOffset(offset);
        return myFixture.findGuttersAtCaret().stream()
                .filter(mark -> String.valueOf(mark.getTooltipText()).startsWith("Navigate to MyBatis "))
                .collect(java.util.stream.Collectors.toList());
    }
}
