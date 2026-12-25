package org.mybatis.openhelper.spring;

import com.intellij.codeInsight.daemon.GutterMark;
import com.intellij.codeInsight.daemon.impl.HighlightInfo;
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

import java.util.List;

/**
 * Heavy multi-module IDEA Community 2021.1 fixture verifying cross-module Spring registration,
 * sibling isolation, shared core auto-config visibility, and multi-definition {@code @MapperScan}/{@code @Alias}
 * indexing across independent modules.
 */
public class MultiModuleCrossVisibilityTest extends JavaCodeInsightFixtureTestCase {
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

    public void testCrossModuleCoreAutoConfigTransitiveServiceSiblingIsolationAndMultiJarAnnotations() throws Exception {
        myFixture.enableInspections(SpringMapperInjectionInspection.class);

        VirtualFile baseDir = myFixture.getTempDirFixture().findOrCreateDir("multi-mod-cross-vis");
        assertNotNull(baseDir);

        VirtualFile coreRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-core"));
        VirtualFile daoRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-dao"));
        VirtualFile svcRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-service"));
        VirtualFile appARoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-app-a"));
        VirtualFile appBRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-app-b"));
        VirtualFile isoRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-iso"));

        Module coreMod = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-core", coreRoot);
        Module daoMod = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-dao", daoRoot);
        Module svcMod = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-service", svcRoot);
        Module appAMod = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-app-a", appARoot);
        Module appBMod = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-app-b", appBRoot);
        PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-iso", isoRoot);

        // Dependency graph:
        // mod-service -> mod-dao
        // mod-app-a -> mod-core, mod-service, mod-dao
        // mod-app-b -> mod-dao (sibling of mod-app-a, NO dependency on mod-core or mod-app-a)
        // mod-iso -> independent (own stubs simulating separate library jars)
        ModuleRootModificationUtil.addDependency(svcMod, daoMod);
        ModuleRootModificationUtil.addDependency(appAMod, coreMod);
        ModuleRootModificationUtil.addDependency(appAMod, svcMod);
        ModuleRootModificationUtil.addDependency(appAMod, daoMod);
        ModuleRootModificationUtil.addDependency(appBMod, daoMod);

        for (VirtualFile root : new VirtualFile[]{daoRoot, coreRoot, isoRoot}) {
            createFile(root, "org/mybatis/spring/annotation/MapperScan.java",
                    "package org.mybatis.spring.annotation; public @interface MapperScan { String[] value() default {}; }");
            createFile(root, "org/apache/ibatis/type/Alias.java",
                    "package org.apache.ibatis.type; public @interface Alias { String value(); }");
            createFile(root, "org/springframework/beans/factory/annotation/Autowired.java",
                    "package org.springframework.beans.factory.annotation; public @interface Autowired { boolean required() default true; }");
            createFile(root, "org/springframework/stereotype/Service.java",
                    "package org.springframework.stereotype; public @interface Service {}");
            createFile(root, "org/springframework/context/annotation/Configuration.java",
                    "package org.springframework.context.annotation; public @interface Configuration {}");
            createFile(root, "org/springframework/context/annotation/Profile.java",
                    "package org.springframework.context.annotation; public @interface Profile { String[] value(); }");
        }

        // mod-core: shared auto-config scanning downstream app mappers + conditional @Profile("dev") scan
        createFile(coreRoot, "com/demo/core/CoreAutoConfig.java",
                "package com.demo.core;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@Configuration @MapperScan(\"com.demo.app.mapper\")\n"
                        + "public class CoreAutoConfig {}\n");
        createFile(coreRoot, "com/demo/core/CoreDevConfig.java",
                "package com.demo.core;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "import org.springframework.context.annotation.Profile;\n"
                        + "@Configuration @Profile(\"dev\") @MapperScan(\"com.demo.app.cond\")\n"
                        + "public class CoreDevConfig {}\n");

        // mod-dao: SharedMapper + @Alias("daoTag") entity + XML
        createFile(daoRoot, "com/demo/dao/SharedMapper.java",
                "package com.demo.dao; public interface SharedMapper { void find(); }\n");
        createFile(daoRoot, "com/demo/dao/SharedMapper.xml",
                "<mapper namespace='com.demo.dao.SharedMapper'><select id='find' resultType='daoTag'>SELECT 1</select></mapper>\n");
        VirtualFile daoTaggedVf = createFile(daoRoot, "com/demo/dao/DaoTagged.java",
                "package com.demo.dao; import org.apache.ibatis.type.Alias; @Alias(\"daoTag\") public class DaoTagged {}\n");
        VirtualFile daoXmlVf = daoRoot.findFileByRelativePath("com/demo/dao/SharedMapper.xml");

        // mod-service (depends on mod-dao, depended on by mod-app-a): injects SharedMapper
        VirtualFile svcFileVf = createFile(svcRoot, "com/demo/svc/OrderService.java",
                "package com.demo.svc;\n"
                        + "import com.demo.dao.SharedMapper;\n"
                        + "import org.springframework.beans.factory.annotation.Autowired;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "@Service public class OrderService { @Autowired private SharedMapper sharedMapper; }\n");

        // mod-app-a: scans com.demo.dao, defines AppMapper (covered by mod-core) and CondMapper (covered by mod-core @Profile)
        createFile(appARoot, "com/demo/app/AppAConfig.java",
                "package com.demo.app;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "@MapperScan(\"com.demo.dao\")\n"
                        + "public class AppAConfig {}\n");
        createFile(appARoot, "com/demo/app/mapper/AppMapper.java",
                "package com.demo.app.mapper; public interface AppMapper { void run(); }\n");
        createFile(appARoot, "com/demo/app/mapper/AppMapper.xml",
                "<mapper namespace='com.demo.app.mapper.AppMapper'><select id='run'>SELECT 1</select></mapper>\n");
        createFile(appARoot, "com/demo/app/cond/CondMapper.java",
                "package com.demo.app.cond; public interface CondMapper { void run(); }\n");
        createFile(appARoot, "com/demo/app/cond/CondMapper.xml",
                "<mapper namespace='com.demo.app.cond.CondMapper'><select id='run'>SELECT 1</select></mapper>\n");
        VirtualFile appASvcVf = createFile(appARoot, "com/demo/app/AppAService.java",
                "package com.demo.app;\n"
                        + "import com.demo.app.cond.CondMapper;\n"
                        + "import com.demo.app.mapper.AppMapper;\n"
                        + "import com.demo.dao.SharedMapper;\n"
                        + "import org.springframework.beans.factory.annotation.Autowired;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "@Service\n"
                        + "public class AppAService {\n"
                        + "    @Autowired private AppMapper appMapper;\n"
                        + "    @Autowired private CondMapper condMapper;\n"
                        + "    @Autowired private SharedMapper sharedMapper;\n"
                        + "}\n");

        // mod-app-b (sibling depending ONLY on mod-dao, NO @MapperScan!): injects SharedMapper
        VirtualFile appBSvcVf = createFile(appBRoot, "com/demo/appb/SiblingService.java",
                "package com.demo.appb;\n"
                        + "import com.demo.dao.SharedMapper;\n"
                        + "import org.springframework.beans.factory.annotation.Autowired;\n"
                        + "import org.springframework.stereotype.Service;\n"
                        + "@Service\n"
                        + "public class SiblingService {\n"
                        + "    @Autowired private SharedMapper sharedMapper;\n"
                        + "}\n");

        // mod-iso (independent, own MapperScan & Alias classes): scans com.demo.iso and defines @Alias("isoTag")
        createFile(isoRoot, "com/demo/iso/IsoConfig.java",
                "package com.demo.iso;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "@MapperScan(\"com.demo.iso\")\n"
                        + "public class IsoConfig {}\n");
        VirtualFile isoMapperVf = createFile(isoRoot, "com/demo/iso/IsoMapper.java",
                "package com.demo.iso; public interface IsoMapper { void run(); }\n");
        VirtualFile isoXmlVf = createFile(isoRoot, "com/demo/iso/IsoMapper.xml",
                "<mapper namespace='com.demo.iso.IsoMapper'>\n"
                        + "  <select id='run' resultType='isoTag'>SELECT 1</select>\n"
                        + "  <select id='leak' resultType='daoTag'>SELECT 1</select>\n"
                        + "</mapper>\n");
        VirtualFile isoTaggedVf = createFile(isoRoot, "com/demo/iso/IsoTagged.java",
                "package com.demo.iso; import org.apache.ibatis.type.Alias; @Alias(\"isoTag\") public class IsoTagged {}\n");

        PsiManager psiManager = PsiManager.getInstance(getProject());

        // 1. mod-app-a: AppMapper registered by upstream mod-core; CondMapper silenced by mod-core @Profile; SharedMapper registered by AppAConfig
        myFixture.configureFromExistingVirtualFile(appASvcVf);
        List<HighlightInfo> appAHighlights = myFixture.doHighlighting();
        assertFalse("mod-core @MapperScan must register mod-app-a AppMapper (no false positive)",
                appAHighlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("AppMapper")));
        assertFalse("mod-core @Profile @MapperScan must silence mod-app-a CondMapper (no false positive)",
                appAHighlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("CondMapper")));
        assertFalse("mod-app-a @MapperScan must register SharedMapper",
                appAHighlights.stream().anyMatch(h -> h.getDescription() != null && h.getDescription().contains("SharedMapper")));
        List<GutterMark> appAGutters = myFixture.findAllGutters();
        assertTrue(appAGutters.stream().anyMatch(g -> g.getTooltipText() != null && g.getTooltipText().contains("AppMapper")));
        assertFalse("Conditional CondMapper must not show registered gutter",
                appAGutters.stream().anyMatch(g -> g.getTooltipText() != null && g.getTooltipText().contains("CondMapper")));

        // 2. mod-service (transitive between mod-app-a and mod-dao): NO false positive for SharedMapper!
        myFixture.configureFromExistingVirtualFile(svcFileVf);
        assertFalse("mod-app-a @MapperScan must prevent false positive in depended-on mod-service",
                myFixture.doHighlighting().stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("SharedMapper")));

        // 3. mod-app-b (unrelated sibling depending on mod-dao): MUST NOT inherit mod-app-a's @MapperScan!
        myFixture.configureFromExistingVirtualFile(appBSvcVf);
        assertTrue("Unrelated sibling mod-app-b without @MapperScan must still warn on SharedMapper",
                myFixture.doHighlighting().stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("SharedMapper")));
        assertTrue("Unrelated sibling mod-app-b must not show registered gutter from mod-app-a",
                myFixture.findAllGutters().stream().noneMatch(g -> g.getTooltipText() != null
                        && g.getTooltipText().contains("SharedMapper")));

        // 4. Separate per-module @MapperScan and @Alias classes (multi-jar / separate stubs) both work & stay isolated!
        PsiClass isoMapper = ((PsiJavaFile) psiManager.findFile(isoMapperVf)).getClasses()[0];
        assertTrue("Independent mod-iso @MapperScan with its own MapperScan class must register IsoMapper",
                SpringMapperModel.isSpringManagedMapper(isoMapper));

        PsiClass daoTagged = ((PsiJavaFile) psiManager.findFile(daoTaggedVf)).getClasses()[0];
        PsiClass isoTagged = ((PsiJavaFile) psiManager.findFile(isoTaggedVf)).getClasses()[0];
        XmlFile daoXml = (XmlFile) psiManager.findFile(daoXmlVf);
        XmlFile isoXml = (XmlFile) psiManager.findFile(isoXmlVf);
        assertEquals("mod-dao @Alias must resolve in mod-dao",
                daoTagged, daoXml.findReferenceAt(daoXml.getText().indexOf("resultType='daoTag'") + 12).resolve());
        assertEquals("mod-iso @Alias (separate Alias class) must resolve in mod-iso",
                isoTagged, isoXml.findReferenceAt(isoXml.getText().indexOf("resultType='isoTag'") + 12).resolve());
        assertNull("mod-dao @Alias must NOT leak into independent mod-iso",
                isoXml.findReferenceAt(isoXml.getText().indexOf("resultType='daoTag'") + 12).resolve());
    }
}
