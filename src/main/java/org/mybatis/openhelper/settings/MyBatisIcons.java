package org.mybatis.openhelper.settings;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.util.IconLoader;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Icon loader and preset definitions for MyBatis OpenHelper gutter markers.
 */
public final class MyBatisIcons {
    public static final Icon OPENHELPER_JAVA = IconLoader.getIcon("/icons/mapperJava.svg", MyBatisIcons.class);
    public static final Icon OPENHELPER_XML = IconLoader.getIcon("/icons/mapperXml.svg", MyBatisIcons.class);
    public static final Icon MINIMAL_JAVA = IconLoader.getIcon("/icons/minimalJava.svg", MyBatisIcons.class);
    public static final Icon MINIMAL_XML = IconLoader.getIcon("/icons/minimalXml.svg", MyBatisIcons.class);
    public static final Icon PLATFORM_JAVA = AllIcons.Gutter.ImplementedMethod;
    public static final Icon PLATFORM_XML = AllIcons.Gutter.ImplementingMethod;

    private static final long MAX_CUSTOM_ICON_BYTES = 1024 * 1024;
    private static final int TARGET_ICON_SIZE = 16;

    private MyBatisIcons() {}

    @NotNull
    public static Icon presetJavaIcon(@Nullable MyBatisSettingsState.IconPreset preset) {
        if (preset == null) return OPENHELPER_JAVA;
        switch (preset) {
            case PLATFORM:
                return PLATFORM_JAVA;
            case MINIMAL:
                return MINIMAL_JAVA;
            case OPENHELPER:
            case CUSTOM:
            default:
                return OPENHELPER_JAVA;
        }
    }

    @NotNull
    public static Icon presetXmlIcon(@Nullable MyBatisSettingsState.IconPreset preset) {
        if (preset == null) return OPENHELPER_XML;
        switch (preset) {
            case PLATFORM:
                return PLATFORM_XML;
            case MINIMAL:
                return MINIMAL_XML;
            case OPENHELPER:
            case CUSTOM:
            default:
                return OPENHELPER_XML;
        }
    }

    /**
     * Safely loads a user-supplied custom icon from a local file path (.svg/.png/.jpg/.gif).
     * Returns {@code null} on any invalid path, oversized file, unsupported extension, or parse error.
     */
    @Nullable
    public static Icon loadCustomIcon(@Nullable String rawPath) {
        if (rawPath == null || rawPath.isBlank()) return null;
        try {
            File file = new File(rawPath.trim());
            Path path = file.toPath();
            if (!Files.isRegularFile(path) || !Files.isReadable(path)) return null;
            long size = Files.size(path);
            if (size <= 0 || size > MAX_CUSTOM_ICON_BYTES) return null;

            String lower = file.getName().toLowerCase(Locale.ROOT);
            if (lower.endsWith(".svg")) {
                String content = Files.readString(path);
                if (!content.contains("<svg")) return null;
                Icon loaded = IconLoader.findIcon(file.toURI().toURL());
                return loaded != null && loaded.getIconWidth() > 0 && loaded.getIconHeight() > 0 ? loaded : null;
            }
            if (lower.endsWith(".png") || lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".gif")) {
                BufferedImage img = ImageIO.read(file);
                if (img == null || img.getWidth() <= 0 || img.getHeight() <= 0) return null;
                if (img.getWidth() == TARGET_ICON_SIZE && img.getHeight() == TARGET_ICON_SIZE) {
                    return new ImageIcon(img);
                }
                Image scaled = img.getScaledInstance(TARGET_ICON_SIZE, TARGET_ICON_SIZE, Image.SCALE_SMOOTH);
                return new ImageIcon(scaled);
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
