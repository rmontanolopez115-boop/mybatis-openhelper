package org.mybatis.openhelper.spring;

import com.intellij.openapi.application.WriteAction;
import com.intellij.openapi.module.JavaModuleType;
import com.intellij.openapi.module.Module;
import com.intellij.openapi.roots.ModuleRootModificationUtil;
import com.intellij.openapi.vfs.VfsUtil;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.*;
import com.intellij.psi.search.GlobalSearchScope;
import com.intellij.psi.xml.XmlAttribute;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import com.intellij.testFramework.PsiTestUtil;
import com.intellij.testFramework.fixtures.JavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.navigation.MapperXmlSupport;
import org.mybatis.openhelper.navigation.PaginationGenerator;
import org.mybatis.openhelper.sql.LocalSchemaIndex;
import org.mybatis.openhelper.sql.LocalSchemaModel;
import org.mybatis.openhelper.testing.StandaloneMapperTestGenerator;

import java.nio.charset.StandardCharsets;
import java.util.Set;

/**
 * Heavy multi-module IDEA Community 2021.1 fixture verifying real cross-module dependencies
 * and independent-module isolation across Mapper navigation, Spring {@code @MapperScan},
 * local DDL schemas, and duplicate-FQN isolation.
 */
public class MultiModuleSupportTest extends JavaCodeInsightFixtureTestCase {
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

    public void testCrossModuleMapperScanNavigationAndIndependentModuleIsolation() throws Exception {
        VirtualFile baseDir = myFixture.getTempDirFixture().findOrCreateDir("multi-mod-root");
        assertNotNull(baseDir);

        VirtualFile daoRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-dao"));
        VirtualFile appRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-app"));
        VirtualFile isoRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-isolated"));

        Module daoModule = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-dao", daoRoot);
        Module appModule = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-app", appRoot);
        Module isoModule = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-isolated", isoRoot);

        // mod-app depends on mod-dao; mod-isolated is completely independent!
        ModuleRootModificationUtil.addDependency(appModule, daoModule);

        // Shared Spring/MyBatis annotation stubs in mod-dao (visible to mod-app) and mod-isolated
        String mapperScanStub = "package org.mybatis.spring.annotation; "
                + "public @interface MapperScan { String[] value() default {}; String[] basePackages() default {}; }";
        createFile(daoRoot, "org/mybatis/spring/annotation/MapperScan.java", mapperScanStub);
        createFile(isoRoot, "org/mybatis/spring/annotation/MapperScan.java", mapperScanStub);

        // mod-dao: com.demo.dao.UserMapper (NO @Mapper), UserMapper.xml, schema.sql (has column 'dao_name')
        VirtualFile daoMapperVf = createFile(daoRoot, "com/demo/dao/UserMapper.java",
                "package com.demo.dao;\npublic interface UserMapper { String findById(long id); }\n");
        VirtualFile daoXmlVf = createFile(daoRoot, "com/demo/dao/UserMapper.xml",
                "<mapper namespace='com.demo.dao.UserMapper'>\n"
                        + "  <select id='findById'>SELECT dao_name FROM users WHERE id = #{id}</select>\n"
                        + "</mapper>\n");
        createFile(daoRoot, "schema.sql",
                "CREATE TABLE users (id BIGINT PRIMARY KEY, dao_name VARCHAR(64));\n");

        // mod-app (depends on mod-dao): @MapperScan("com.demo.dao") + application.yml
        createFile(appRoot, "com/demo/app/AppConfig.java",
                "package com.demo.app;\n"
                        + "import org.mybatis.spring.annotation.MapperScan;\n"
                        + "@MapperScan(\"com.demo.dao\")\n"
                        + "public class AppConfig {}\n");

        // mod-isolated (independent!): SAME FQN com.demo.dao.UserMapper + its own XML + its own schema.sql ('iso_email')
        VirtualFile isoMapperVf = createFile(isoRoot, "com/demo/dao/UserMapper.java",
                "package com.demo.dao;\npublic interface UserMapper { String findById(long id); }\n");
        VirtualFile isoXmlVf = createFile(isoRoot, "com/demo/dao/UserMapper.xml",
                "<mapper namespace='com.demo.dao.UserMapper'>\n"
                        + "  <select id='findById'>SELECT iso_email FROM users WHERE id = #{id}</select>\n"
                        + "</mapper>\n");
        createFile(isoRoot, "schema.sql",
                "CREATE TABLE users (id BIGINT PRIMARY KEY, iso_email VARCHAR(128));\n");

        PsiManager psiManager = PsiManager.getInstance(getProject());
        PsiJavaFile daoMapperFile = (PsiJavaFile) psiManager.findFile(daoMapperVf);
        PsiJavaFile isoMapperFile = (PsiJavaFile) psiManager.findFile(isoMapperVf);
        XmlFile daoXml = (XmlFile) psiManager.findFile(daoXmlVf);
        XmlFile isoXml = (XmlFile) psiManager.findFile(isoXmlVf);
        assertNotNull(daoMapperFile);
        assertNotNull(isoMapperFile);
        assertNotNull(daoXml);
        assertNotNull(isoXml);

        PsiClass daoMapper = daoMapperFile.getClasses()[0];
        PsiClass isoMapper = isoMapperFile.getClasses()[0];
        PsiMethod daoMethod = daoMapper.findMethodsByName("findById", false)[0];
        PsiMethod isoMethod = isoMapper.findMethodsByName("findById", false)[0];

        // 1. Cross-module @MapperScan in mod-app registers mod-dao's UserMapper,
        //    and does NOT leak into independent mod-isolated's UserMapper!
        assertTrue("mod-app @MapperScan must register mod-dao UserMapper",
                SpringMapperModel.isSpringManagedMapper(daoMapper));
        assertFalse("mod-app @MapperScan must NOT leak into independent mod-isolated UserMapper",
                SpringMapperModel.isSpringManagedMapper(isoMapper));

        // 2. Duplicate FQN isolation: each module's XML resolves cleanly to its OWN UserMapper method!
        XmlTag daoSelect = daoXml.getRootTag().findFirstSubTag("select");
        XmlTag isoSelect = isoXml.getRootTag().findFirstSubTag("select");
        assertNotNull(daoSelect);
        assertNotNull(isoSelect);

        Set<PsiMethod> daoResolvedMethods = MapperXmlSupport.statementMethods(daoSelect.getAttribute("id").getValueElement());
        Set<PsiMethod> isoResolvedMethods = MapperXmlSupport.statementMethods(isoSelect.getAttribute("id").getValueElement());
        assertEquals("mod-dao XML must resolve uniquely to mod-dao method", Set.of(daoMethod), daoResolvedMethods);
        assertEquals("mod-isolated XML must resolve uniquely to mod-isolated method", Set.of(isoMethod), isoResolvedMethods);

        PsiReference daoRef = daoXml.findReferenceAt(daoXml.getText().indexOf("findById") + 2);
        assertNotNull(daoRef);
        assertTrue(daoRef.isReferenceTo(daoMethod));
        assertFalse("Same FQN in another module is not a usage", daoRef.isReferenceTo(isoMethod));

        // And reverse Java -> XML navigation isolates each module's XML statement!
        assertEquals(1, MapperXmlSupport.statementTargets(daoMethod).size());
        assertEquals(daoSelect, MapperXmlSupport.statementTargets(daoMethod).get(0));
        assertEquals(1, MapperXmlSupport.statementTargets(isoMethod).size());
        assertEquals(isoSelect, MapperXmlSupport.statementTargets(isoMethod).get(0));

        // 3. Module-scoped DDL isolation: mod-dao sees 'dao_name' (no duplicate table conflict!),
        //    mod-isolated sees 'iso_email' (no duplicate table conflict!)
        LocalSchemaModel.LocalSchema daoSchema = LocalSchemaIndex.getSchemaForTag(daoSelect);
        LocalSchemaModel.SchemaTable daoUsers = daoSchema.findTable("users");
        assertNotNull(daoUsers);
        assertFalse("mod-dao users table must not be marked duplicate across isolated modules", daoUsers.duplicateDefinition);
        assertNotNull(daoUsers.findColumn("dao_name"));
        assertNull(daoUsers.findColumn("iso_email"));

        LocalSchemaModel.LocalSchema isoSchema = LocalSchemaIndex.getSchemaForTag(isoSelect);
        LocalSchemaModel.SchemaTable isoUsers = isoSchema.findTable("users");
        assertNotNull(isoUsers);
        assertFalse("mod-isolated users table must not be marked duplicate across isolated modules", isoUsers.duplicateDefinition);
        assertNotNull(isoUsers.findColumn("iso_email"));
        assertNull(isoUsers.findColumn("dao_name"));

        // 4. Cross-module DDL visibility: a file in mod-app (depending on mod-dao) sees mod-dao's schema.sql!
        LocalSchemaModel.LocalSchema appSchema = LocalSchemaIndex.getModuleLocalDdlSchema(appModule);
        LocalSchemaModel.SchemaTable appUsers = appSchema.findTable("users");
        assertNotNull("mod-app should inherit mod-dao DDL schema via module dependency", appUsers);
        assertNotNull(appUsers.findColumn("dao_name"));

        // Rename only the declaration from mod-dao, even when both modules use identical FQNs.
        String otherMapper = isoMapperFile.getText();
        String otherXml = isoXml.getText();
        new com.intellij.refactoring.rename.RenameProcessor(getProject(), daoMethod,
                "lookupById", false, false).run();
        assertTrue(daoMapperFile.getText(), daoMapperFile.getText().contains("lookupById("));
        assertEquals("lookupById", daoXml.getRootTag().findFirstSubTag("select").getAttributeValue("id"));
        assertEquals(otherMapper, isoMapperFile.getText());
        assertEquals(otherXml, isoXml.getText());
    }

    public void testMultiModuleProgrammaticTypeAliasesAndMybatisTestIsolation() throws Exception {
        VirtualFile baseDir = myFixture.getTempDirFixture().findOrCreateDir("multi-mod-prog-root");
        assertNotNull(baseDir);

        VirtualFile daoRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-dao-2"));
        VirtualFile appRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-app-2"));
        VirtualFile isoRoot = WriteAction.computeAndWait(() -> baseDir.createChildDirectory(this, "mod-iso-2"));

        Module daoModule = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-dao-2", daoRoot);
        Module appModule = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-app-2", appRoot);
        Module isoModule = PsiTestUtil.addModule(getProject(), JavaModuleType.getModuleType(), "mod-iso-2", isoRoot);
        ModuleRootModificationUtil.addDependency(appModule, daoModule);

        String beanStub = "package org.springframework.context.annotation; public @interface Bean {}";
        String configStub = "package org.springframework.context.annotation; public @interface Configuration {}";
        String mapperAnnStub = "package org.apache.ibatis.annotations; public @interface Mapper {}";
        String factoryStub = "package org.mybatis.spring; "
                + "public class SqlSessionFactoryBean { public void setTypeAliasesPackage(String pkg) {} }";
        String mpFactoryStub = "package com.baomidou.mybatisplus.extension.spring; "
                + "public class MybatisSqlSessionFactoryBean { public void setTypeAliasesPackage(String pkg) {} }";
        String junit5Stub = "package org.junit.jupiter.api; public @interface Test {}";

        for (VirtualFile root : new VirtualFile[]{daoRoot, isoRoot}) {
            createFile(root, "org/springframework/context/annotation/Bean.java", beanStub);
            createFile(root, "org/springframework/context/annotation/Configuration.java", configStub);
            createFile(root, "org/apache/ibatis/annotations/Mapper.java", mapperAnnStub);
            createFile(root, "org/mybatis/spring/SqlSessionFactoryBean.java", factoryStub);
            createFile(root, "com/baomidou/mybatisplus/extension/spring/MybatisSqlSessionFactoryBean.java", mpFactoryStub);
            createFile(root, "org/junit/jupiter/api/Test.java", junit5Stub);
        }

        // Only mod-app-2 has @MybatisTest and @Autowired on its classpath!
        createFile(appRoot, "org/mybatis/spring/boot/test/autoconfigure/MybatisTest.java",
                "package org.mybatis.spring.boot.test.autoconfigure; public @interface MybatisTest {}");
        createFile(appRoot, "org/springframework/beans/factory/annotation/Autowired.java",
                "package org.springframework.beans.factory.annotation; public @interface Autowired {}");

        // mod-dao-2: User entity + UserMapper + UserMapper.xml using typeAlias 'user'
        VirtualFile daoUserVf = createFile(daoRoot, "com/demo/model/User.java",
                "package com.demo.model; public class User { public long daoId; }\n");
        createFile(daoRoot, "com/demo/dao/UserMapper.java",
                "package com.demo.dao; import org.apache.ibatis.annotations.Mapper; @Mapper public interface UserMapper { Object find(); }\n");
        VirtualFile daoXmlVf = createFile(daoRoot, "com/demo/dao/UserMapper.xml",
                "<mapper namespace='com.demo.dao.UserMapper'>\n"
                        + "  <select id='find' resultType='user'>SELECT 1</select>\n"
                        + "</mapper>\n");

        // mod-app-2 (depends on mod-dao-2): programmatic SqlSessionFactoryBean configuring com.demo.model + its own mapper
        createFile(appRoot, "com/demo/app/AppMyBatisConfig.java",
                "package com.demo.app;\n"
                        + "import org.mybatis.spring.SqlSessionFactoryBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@Configuration\n"
                        + "public class AppMyBatisConfig {\n"
                        + "  @Bean\n"
                        + "  public SqlSessionFactoryBean factory() {\n"
                        + "    SqlSessionFactoryBean f = new SqlSessionFactoryBean();\n"
                        + "    f.setTypeAliasesPackage(\"com.demo.model\");\n"
                        + "    return f;\n"
                        + "  }\n"
                        + "}\n");
        VirtualFile appMapperVf = createFile(appRoot, "com/demo/app/AppMapper.java",
                "package com.demo.app; import org.apache.ibatis.annotations.Mapper; @Mapper public interface AppMapper { long count(); }\n");

        // mod-iso-2 (independent): SAME package com.demo.model.User + its own UserMapper.xml, initially NO alias config
        VirtualFile isoUserVf = createFile(isoRoot, "com/demo/model/User.java",
                "package com.demo.model; public class User { public long isoId; }\n");
        VirtualFile isoMapperVf = createFile(isoRoot, "com/demo/dao/UserMapper.java",
                "package com.demo.dao; import org.apache.ibatis.annotations.Mapper; @Mapper public interface UserMapper { Object find(); }\n");
        VirtualFile isoXmlVf = createFile(isoRoot, "com/demo/dao/UserMapper.xml",
                "<mapper namespace='com.demo.dao.UserMapper'>\n"
                        + "  <select id='find' resultType='user'>SELECT 1</select>\n"
                        + "</mapper>\n");

        PsiManager psiManager = PsiManager.getInstance(getProject());
        PsiClass daoUser = ((PsiJavaFile) psiManager.findFile(daoUserVf)).getClasses()[0];
        PsiClass isoUser = ((PsiJavaFile) psiManager.findFile(isoUserVf)).getClasses()[0];
        XmlFile daoXml = (XmlFile) psiManager.findFile(daoXmlVf);
        XmlFile isoXml = (XmlFile) psiManager.findFile(isoXmlVf);
        PsiClass appMapper = ((PsiJavaFile) psiManager.findFile(appMapperVf)).getClasses()[0];
        PsiClass isoMapper = ((PsiJavaFile) psiManager.findFile(isoMapperVf)).getClasses()[0];

        // 1. mod-dao-2 resolves 'user' uniquely to mod-dao-2's User via mod-app-2's programmatic SqlSessionFactoryBean
        PsiReference daoRef = daoXml.findReferenceAt(daoXml.getText().indexOf("resultType='user'") + 12);
        assertNotNull(daoRef);
        assertEquals("mod-dao-2 must resolve alias 'user' uniquely to its own User", daoUser, daoRef.resolve());

        // 2. mod-iso-2 must NOT receive leaked alias from independent mod-app-2!
        PsiReference isoRefBefore = isoXml.findReferenceAt(isoXml.getText().indexOf("resultType='user'") + 12);
        assertNotNull(isoRefBefore);
        assertNull("Independent mod-iso-2 must not see mod-app-2's programmatic typeAlias", isoRefBefore.resolve());

        // 3. Adding programmatic MybatisSqlSessionFactoryBean in mod-iso-2 resolves 'user' uniquely to mod-iso-2's User
        createFile(isoRoot, "com/demo/iso/IsoMpConfig.java",
                "package com.demo.iso;\n"
                        + "import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;\n"
                        + "import org.springframework.context.annotation.Bean;\n"
                        + "import org.springframework.context.annotation.Configuration;\n"
                        + "@Configuration\n"
                        + "public class IsoMpConfig {\n"
                        + "  @Bean\n"
                        + "  public MybatisSqlSessionFactoryBean mpFactory() {\n"
                        + "    MybatisSqlSessionFactoryBean f = new MybatisSqlSessionFactoryBean();\n"
                        + "    f.setTypeAliasesPackage(\"com.demo.model\");\n"
                        + "    return f;\n"
                        + "  }\n"
                        + "}\n");

        PsiReference isoRefAfter = isoXml.findReferenceAt(isoXml.getText().indexOf("resultType='user'") + 12);
        assertNotNull(isoRefAfter);
        assertEquals("mod-iso-2 must resolve 'user' uniquely to mod-iso-2's User", isoUser, isoRefAfter.resolve());
        PsiReference daoRefAfter = daoXml.findReferenceAt(daoXml.getText().indexOf("resultType='user'") + 12);
        assertEquals("mod-dao-2 must still resolve 'user' uniquely to mod-dao-2's User", daoUser, daoRefAfter.resolve());

        // 4. Module-scoped @MybatisTest dependency availability: available in mod-app-2, NOT in mod-iso-2!
        assertTrue("mod-app-2 has @MybatisTest + @Autowired + JUnit 5 -> available",
                StandaloneMapperTestGenerator.isSpringBootMybatisTestAvailable(appMapper));
        assertFalse("Independent mod-iso-2 lacks @MybatisTest -> must NOT leak from mod-app-2",
                StandaloneMapperTestGenerator.isSpringBootMybatisTestAvailable(isoMapper));
        assertFalse(StandaloneMapperTestGenerator.planForMapper(
                isoMapper, null, StandaloneMapperTestGenerator.TestMode.SPRING_BOOT_MYBATIS_TEST, null, null).isApplicable());

        // 5. Module-scoped PageHelper & MyBatis-Plus Page<T> pagination dependency isolation:
        //    add PageHelper + MyBatis-Plus Page ONLY in mod-app-2 -> available in mod-app-2, NOT in mod-iso-2!
        assertFalse(PaginationGenerator.isPageHelperAvailable(appMapper));
        assertFalse(PaginationGenerator.isMyBatisPlusPageAvailable(appMapper));

        createFile(appRoot, "com/github/pagehelper/PageHelper.java",
                "package com.github.pagehelper; public class PageHelper { public static void startPage(int a, int b) {} }");
        createFile(appRoot, "com/github/pagehelper/PageInfo.java",
                "package com.github.pagehelper; public class PageInfo<T> {}");
        createFile(appRoot, "com/baomidou/mybatisplus/extension/plugins/pagination/Page.java",
                "package com.baomidou.mybatisplus.extension.plugins.pagination; public class Page<T> {}");

        assertTrue("mod-app-2 has PageHelper + PageInfo -> available",
                PaginationGenerator.isPageHelperAvailable(appMapper));
        assertTrue("mod-app-2 has MyBatis-Plus Page -> available",
                PaginationGenerator.isMyBatisPlusPageAvailable(appMapper));
        assertFalse("Independent mod-iso-2 lacks PageHelper -> must NOT leak from mod-app-2",
                PaginationGenerator.isPageHelperAvailable(isoMapper));
        assertFalse("Independent mod-iso-2 lacks MyBatis-Plus Page -> must NOT leak from mod-app-2",
                PaginationGenerator.isMyBatisPlusPageAvailable(isoMapper));
    }
}
