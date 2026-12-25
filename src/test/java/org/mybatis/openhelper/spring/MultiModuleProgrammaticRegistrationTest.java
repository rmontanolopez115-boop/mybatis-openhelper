package org.mybatis.openhelper.spring;

import com.intellij.openapi.application.WriteAction;
import com.intellij.openapi.module.JavaModuleType;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.roots.ModuleRootModificationUtil;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.xml.XmlFile;
import com.intellij.testFramework.PsiTestUtil;
import com.intellij.testFramework.fixtures.JavaCodeInsightFixtureTestCase;

/**
 * Heavy multi-module IDEA Community 2021.1 fixture verifying cross-module visibility and
 * independent-module isolation for programmatic {@code TypeAliasRegistry}, {@code MapperScannerConfigurer},
 * {@code MapperFactoryBean} {@code @Bean}, and module-scoped dynamic/conditional fail-closed inspection.
 */
public class MultiModuleProgrammaticRegistrationTest extends JavaCodeInsightFixtureTestCase {
    private VirtualFile createFile(VirtualFile dir, String relativePath, String content) throws Exception {
        return WriteAction.computeAndWait(() -> {
            String[] parts = relativePath.split("/");
            VirtualFile current = dir;
            for (int i = 0; i < parts.length - 1; i++) {
                VirtualFile next = current.findChild(parts[i]);
                if (next == null) {
                    next = current.createChildDirectory(this, parts[i]);
                }
                current = next;
            }
            VirtualFile file = current.createChildData(this, parts[parts.length - 1]);
            VfsUtil.saveText(file, content);
            return file;
        });
    }

    public void testMultiModuleTypeAliasRegistryMapperBeansAndDynamicFailClosedIsolation() throws Exception {
        VirtualFile baseDir = myFixture.getTempDirFixture().findOrCreateDir("multi-mod-reg-root");
        assertNotNull(baseDir);

        VirtualFile daoRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-dao"));
        VirtualFile appRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-app"));
        VirtualFile isoRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-iso"));

        Module daoModule = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-dao", daoRoot);
        Module appModule = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-app", appRoot);
        Module isoModule = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-iso", isoRoot);
        ModuleRootModificationUtil.addDependency(appModule, daoModule);

        // Stubs in both mod-dao (visible to mod-app) and mod-iso
        for (VirtualFile root : new VirtualFile[]{daoRoot, isoRoot}) {
            createFile(root, "org/springframework/context/annotation/Bean.java",
                    "package org.springframework.context.annotation; public @interface Bean {}");
            createFile(root, "org/springframework/context/annotation/Configuration.java",
                    "package org.springframework.context.annotation; public @interface Configuration {}");
            createFile(root, "org/springframework/stereotype/Component.java",
                    "package org.springframework.stereotype; public @interface Component {}");
            createFile(root, "org/apache/ibatis/type/TypeAliasRegistry.java",
                    "package org.apache.ibatis.type; public class TypeAliasRegistry { "
                            + "public void registerAlias(String a, Class<?> c) {} "
                            + "public void registerAliases(String p) {} }");
            createFile(root, "org/apache/ibatis/session/Configuration.java",
                    "package org.apache.ibatis.session; import org.apache.ibatis.type.TypeAliasRegistry; "
                            + "public class Configuration { public TypeAliasRegistry getTypeAliasRegistry() { return null; } }");
            createFile(root, "org/mybatis/spring/boot/autoconfigure/ConfigurationCustomizer.java",
                    "package org.mybatis.spring.boot.autoconfigure; import org.apache.ibatis.session.Configuration; "
                            + "public interface ConfigurationCustomizer { void customize(Configuration c); }");
            createFile(root, "org/mybatis/spring/mapper/MapperScannerConfigurer.java",
                    "package org.mybatis.spring.mapper; public class MapperScannerConfigurer { public void setBasePackage(String p) {} }");
            createFile(root, "org/mybatis/spring/mapper/MapperFactoryBean.java",
                    "package org.mybatis.spring.mapper; public class MapperFactoryBean<T> { "
                            + "public MapperFactoryBean() {} public MapperFactoryBean(Class<T> c) {} "
                            + "public void setMapperInterface(Class<T> c) {} }");
            createFile(root, "org/mybatis/spring/annotation/MapperScan.java",
                    "package org.mybatis.spring.annotation; public @interface MapperScan { String[] value() default {}; }");
        }

        // mod-dao: User model + ScannedMapper + FactoryMapper + UnregMapper + XML
        VirtualFile daoUserVf = createFile(daoRoot, "com/demo/model/User.java",
                "package com.demo.model; public class User { public long daoId; }\n");
        VirtualFile daoScannedVf = createFile(daoRoot, "com/demo/scan/ScannedMapper.java",
                "package com.demo.scan; public interface ScannedMapper { Object find(); }\n");
        VirtualFile daoFactoryVf = createFile(daoRoot, "com/demo/fb/FactoryMapper.java",
                "package com.demo.fb; public interface FactoryMapper { Object find(); }\n");
        VirtualFile daoUnregVf = createFile(daoRoot, "com/demo/unreg/UnregMapper.java",
                "package com.demo.unreg; public interface UnregMapper { Object find(); }\n");
        VirtualFile daoXmlVf = createFile(daoRoot, "com/demo/scan/ScannedMapper.xml",
                "<mapper namespace='com.demo.scan.ScannedMapper'>\n"
                        + "  <select id='find' resultType='appUser'>SELECT 1</select>\n"
                        + "</mapper>\n");

        // mod-app (depends on mod-dao): TypeAliasRegistry + MapperScannerConfigurer @Bean + MapperFactoryBean @Bean
        createFile(appRoot, "com/demo/app/AppRegistrationConfig.java",
                "package com.demo.app;\n"
                        + "import com.demo.fb.FactoryMapper;\n"
                        + "import com.demo.model.User;\n"
                        + "import org.apache.ibatis.session.Configuration;\n"
                        + "import org.mybatis.spring.mapper.MapperFactoryBean;\n"
                        + "import org.mybatis.spring.mapper.MapperScannerConfigurer;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "@org.springframework.context.annotation.Configuration\n"
                        + "public class AppRegistrationConfig {\n"
                        + "    @Bean\n"
                        + "    public Configuration mybatisConfig() {\n"
                        + "        Configuration c = new Configuration();\n"
                        + "        c.getTypeAliasRegistry().registerAlias(\"appUser\", User.class);\n"
                        + "        return c;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public static MapperScannerConfigurer daoScanner() {\n"
                        + "        MapperScannerConfigurer cfg = new MapperScannerConfigurer();\n"
                        + "        cfg.setBasePackage(\"com.demo.scan\");\n"
                        + "        return cfg;\n"
                        + "    }\n"
                        + "    @Bean\n"
                        + "    public MapperFactoryBean<FactoryMapper> factoryMapper() {\n"
                        + "        return new MapperFactoryBean<>(FactoryMapper.class);\n"
                        + "    }\n"
                        + "}\n");

        // mod-iso (independent!): SAME FQNs + dynamic @MapperScan("${iso.pkg}")
        VirtualFile isoUserVf = createFile(isoRoot, "com/demo/model/User.java",
                "package com.demo.model; public class User { public long isoId; }\n");
        VirtualFile isoScannedVf = createFile(isoRoot, "com/demo/scan/ScannedMapper.java",
                "package com.demo.scan; public interface ScannedMapper { Object find(); }\n");
        VirtualFile isoFactoryVf = createFile(isoRoot, "com/demo/fb/FactoryMapper.java",
                "package com.demo.fb; public interface FactoryMapper { Object find(); }\n");
        VirtualFile isoXmlVf = createFile(isoRoot, "com/demo/scan/ScannedMapper.xml",
                "<mapper namespace='com.demo.scan.ScannedMapper'>\n"
                        + "  <select id='find' resultType='appUser'>SELECT 1</select>\n"
                        + "</mapper>\n");
        createFile(isoRoot, "com/demo/iso/IsoDynamicConfig.java",
                "package com.demo.iso;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "@MapperScan(\"${iso.mappers}\")\n"
                        + "public class IsoDynamicConfig {}\n");

        PsiManager psiManager = PsiManager.getInstance(getProject());
        PsiClass daoUser = ((PsiJavaFile) psiManager.findFile(daoUserVf)).getClasses()[0];
        PsiClass isoUser = ((PsiJavaFile) psiManager.findFile(isoUserVf)).getClasses()[0];
        PsiClass daoScanned = ((PsiJavaFile) psiManager.findFile(daoScannedVf)).getClasses()[0];
        PsiClass isoScanned = ((PsiJavaFile) psiManager.findFile(isoScannedVf)).getClasses()[0];
        PsiClass daoFactory = ((PsiJavaFile) psiManager.findFile(daoFactoryVf)).getClasses()[0];
        PsiClass isoFactory = ((PsiJavaFile) psiManager.findFile(isoFactoryVf)).getClasses()[0];
        PsiClass daoUnreg = ((PsiJavaFile) psiManager.findFile(daoUnregVf)).getClasses()[0];
        XmlFile daoXml = (XmlFile) psiManager.findFile(daoXmlVf);
        XmlFile isoXml = (XmlFile) psiManager.findFile(isoXmlVf);

        // 1. TypeAliasRegistry in mod-app resolves uniquely in mod-dao and NEVER leaks to mod-iso
        PsiReference daoAliasRef = daoXml.findReferenceAt(daoXml.getText().indexOf("resultType='appUser'") + 12);
        assertNotNull(daoAliasRef);
        assertEquals("mod-dao must resolve appUser to mod-dao User", daoUser, daoAliasRef.resolve());

        PsiReference isoAliasRef = isoXml.findReferenceAt(isoXml.getText().indexOf("resultType='appUser'") + 12);
        assertNotNull(isoAliasRef);
        assertNull("Independent mod-iso must NOT see mod-app TypeAliasRegistry alias", isoAliasRef.resolve());

        // 2. MapperScannerConfigurer & MapperFactoryBean @Bean in mod-app register mod-dao mappers ONLY
        assertTrue("mod-app MapperScannerConfigurer @Bean must register mod-dao ScannedMapper",
                SpringMapperModel.isSpringManagedMapper(daoScanned));
        assertFalse("mod-app MapperScannerConfigurer @Bean must NOT leak to mod-iso ScannedMapper",
                SpringMapperModel.isSpringManagedMapper(isoScanned));

        assertTrue("mod-app MapperFactoryBean @Bean must register mod-dao FactoryMapper",
                SpringMapperModel.isSpringManagedMapper(daoFactory));
        assertFalse("mod-app MapperFactoryBean @Bean must NOT leak to mod-iso FactoryMapper",
                SpringMapperModel.isSpringManagedMapper(isoFactory));

        // 3. Dynamic scan in mod-iso fails closed ONLY for mod-iso, NOT leaking to mod-dao!
        assertTrue("mod-iso dynamic @MapperScan must fail closed for mod-iso mappers",
                SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(isoScanned));
        assertFalse("mod-iso dynamic @MapperScan must NOT silence unregistered mappers in mod-dao",
                SpringMapperModel.hasPossibleConditionalOrDynamicRegistration(daoUnreg));

        // 4. Independent @Component ConfigurationCustomizer in mod-iso resolves mod-iso's User without disturbing mod-dao
        createFile(isoRoot, "com/demo/iso/IsoCustomizer.java",
                "package com.demo.iso;\n"
                        + "import com.demo.model.User;\n"
                        + "import org.apache.ibatis.session.Configuration;\n"
                        + "import org.mybatis.spring.boot.autoconfigure.ConfigurationCustomizer;\n"
                        + "import org.springframework.stereotype.Component;\n"
                        + "@Component\n"
                        + "public class IsoCustomizer implements ConfigurationCustomizer {\n"
                        + "    @Override\n"
                        + "    public void customize(Configuration c) {\n"
                        + "        c.getTypeAliasRegistry().registerAlias(\"appUser\", User.class);\n"
                        + "    }\n"
                        + "}\n");

        assertEquals("mod-iso resolves appUser uniquely to mod-iso User",
                isoUser, isoXml.findReferenceAt(isoXml.getText().indexOf("resultType='appUser'") + 12).resolve());
        assertEquals("mod-dao still resolves appUser uniquely to mod-dao User (no cross-module ambiguity)",
                daoUser, daoXml.findReferenceAt(daoXml.getText().indexOf("resultType='appUser'") + 12).resolve());
    }
}
