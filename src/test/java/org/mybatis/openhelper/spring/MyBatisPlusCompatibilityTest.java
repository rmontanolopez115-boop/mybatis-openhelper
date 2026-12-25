package org.mybatis.openhelper.spring;

import com.intellij.codeInsight.daemon.impl.HighlightInfo;
import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.codeInsight.lookup.LookupElement;
import com.intellij.psi.PsiClass;
import com.intellij.psi.PsiFile;
import com.intellij.psi.PsiMethod;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.codegen.ClassToDdlGenerator;
import org.mybatis.openhelper.codegen.CodegenSupport;
import org.mybatis.openhelper.codegen.GenerationPlan;
import org.mybatis.openhelper.db.DatabaseConsistencyChecker;
import org.mybatis.openhelper.db.MyBatisEntitySchemaInspection;
import org.mybatis.openhelper.navigation.MissingMapperStatementInspection;
import org.mybatis.openhelper.navigation.PaginationGenerator;
import org.mybatis.openhelper.settings.MyBatisSettingsState;
import org.mybatis.openhelper.sql.MyBatisSqlInspection;
import org.mybatis.openhelper.testing.StandaloneMapperTestGenerator;

import java.util.*;

public class MyBatisPlusCompatibilityTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.io; public interface Serializable {}");
        myFixture.addClass("package java.util; public interface List<E> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package com.baomidou.mybatisplus.core.mapper; "
                + "public interface BaseMapper<T> { T selectById(java.io.Serializable id); int insert(T entity); }");
        myFixture.addClass("package com.baomidou.mybatisplus.core.metadata; public interface IPage<T> {}");
        myFixture.addClass("package com.baomidou.mybatisplus.extension.plugins.pagination; "
                + "import com.baomidou.mybatisplus.core.metadata.IPage; public class Page<T> implements IPage<T> {}");
        myFixture.addClass("package com.baomidou.mybatisplus.core.conditions; public abstract class Wrapper<T> {}");
        myFixture.addClass("package com.baomidou.mybatisplus.core.conditions.query; "
                + "import com.baomidou.mybatisplus.core.conditions.Wrapper; public class QueryWrapper<T> extends Wrapper<T> {}");
        myFixture.addClass("package com.baomidou.mybatisplus.core.toolkit; "
                + "public interface Constants { String WRAPPER = \"ew\"; }");
        myFixture.addClass("package com.baomidou.mybatisplus.annotation; public enum IdType { AUTO, ASSIGN_ID, INPUT }");
        myFixture.addClass("package com.baomidou.mybatisplus.annotation; "
                + "public @interface TableName { String value() default \"\"; }");
        myFixture.addClass("package com.baomidou.mybatisplus.annotation; "
                + "public @interface TableId { String value() default \"\"; IdType type() default IdType.AUTO; }");
        myFixture.addClass("package com.baomidou.mybatisplus.annotation; "
                + "public @interface TableField { String value() default \"\"; boolean exist() default true; }");
    }

    public void testBaseMapperCoverageIPageUnwrapAndSingleArgRule() {
        myFixture.enableInspections(MissingMapperStatementInspection.class);
        myFixture.addClass("package demo; public class User { private Long id; private String name; }");

        // Pure BaseMapper<User> with no custom methods must NOT falsely warn about missing XML
        PsiFile pureMp = myFixture.addFileToProject("demo/PureMpMapper.java",
                "package demo;\n"
                        + "import com.baomidou.mybatisplus.core.mapper.BaseMapper;\n"
                        + "public interface PureMpMapper extends BaseMapper<User> {}\n");
        myFixture.configureFromExistingVirtualFile(pureMp.getVirtualFile());
        assertTrue("BaseMapper without custom methods must not warn about missing XML",
                myFixture.doHighlighting().stream().noneMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("PureMpMapper")));

        // BaseMapper with custom IPage<User> method
        PsiFile customMapperFile = myFixture.addFileToProject("demo/CustomMpMapper.java",
                "package demo;\n"
                        + "import com.baomidou.mybatisplus.core.mapper.BaseMapper;\n"
                        + "import com.baomidou.mybatisplus.core.metadata.IPage;\n"
                        + "import org.apache.ibatis.annotations.Param;\n"
                        + "public interface CustomMpMapper extends BaseMapper<User> {\n"
                        + "    IPage<User> selectActivePage(IPage<User> page, @Param(\"status\") String status);\n"
                        + "    IPage<User> selectByFilter(IPage<User> page, User filter);\n"
                        + "}\n");
        PsiFile xml = myFixture.addFileToProject("CustomMpMapper.xml",
                "<mapper namespace='demo.CustomMpMapper'>\n"
                        + "  <select id='selectByFilter' resultType='demo.User'>SELECT * FROM users WHERE name = #{name}</select>\n"
                        + "</mapper>\n");

        // Create statement for selectActivePage: resultType must unwrap IPage<User> -> demo.User!
        myFixture.configureFromExistingVirtualFile(customMapperFile.getVirtualFile());
        int methodOffset = customMapperFile.getText().indexOf("selectActivePage");
        myFixture.getEditor().getCaretModel().moveToOffset(methodOffset + 2);
        IntentionAction createStmt = myFixture.findSingleIntention("Create MyBatis XML statement");
        assertNotNull(createStmt);
        myFixture.launchAction(createStmt);
        assertTrue("IPage<User> return type must unwrap to resultType=\"demo.User\"",
                xml.getText().contains("id=\"selectActivePage\"") && xml.getText().contains("resultType=\"demo.User\""));

        PsiClass customMapper = myFixture.findClass("demo.CustomMpMapper");
        // PaginationGenerator must decline when method already uses MyBatis-Plus IPage
        PsiMethod pageMethod = customMapper.findMethodsByName("selectActivePage", false)[0];
        assertFalse("PaginationGenerator must decline methods with IPage parameter",
                PaginationGenerator.canPaginateMethod(pageMethod));

        // AddParamIntention on selectByFilter(IPage<User>, User): IPage is skipped, so only 1 bindable param -> declined!
        int filterOffset = customMapperFile.getText().indexOf("selectByFilter");
        myFixture.getEditor().getCaretModel().moveToOffset(filterOffset + 2);
        List<IntentionAction> intentions = myFixture.filterAvailableIntentions("Add MyBatis @Param annotations");
        assertTrue("Single bindable argument alongside IPage must NOT offer @Param intention", intentions.isEmpty());

        // StandaloneMapperTestGenerator recognizes BaseMapper without @Mapper
        GenerationPlan testPlan = StandaloneMapperTestGenerator.planForMapper(customMapper, pageMethod,
                StandaloneMapperTestGenerator.TestFramework.JUNIT5, null);
        assertTrue("StandaloneMapperTestGenerator should accept BaseMapper interface", testPlan.isApplicable());
    }

    public void testParamConstantsWrapperCompletionDiagnosticsAndSafeSqlSegment() {
        myFixture.enableInspections(MyBatisSqlInspection.class);
        myFixture.addClass("package demo; public class User { public Long id; public String name; }");
        myFixture.addClass("package demo;\n"
                + "import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;\n"
                + "import com.baomidou.mybatisplus.core.toolkit.Constants;\n"
                + "import org.apache.ibatis.annotations.Param;\n"
                + "public interface WrapperMapper {\n"
                + "    java.util.List<User> queryCustom(@Param(Constants.WRAPPER) QueryWrapper<User> wrapper,\n"
                + "                                     @Param(\"rawOrder\") String rawOrder);\n"
                + "}\n");

        // 1. Completion on ${ew.<caret>} resolves Constants.WRAPPER -> "ew" and suggests customSqlSegment
        myFixture.configureByText("WrapperComp.xml",
                "<mapper namespace='demo.WrapperMapper'>\n"
                        + "  <select id='queryCustom' resultType='demo.User'>SELECT * FROM users ${ew.<caret>}</select>\n"
                        + "</mapper>\n");
        LookupElement[] items = myFixture.completeBasic();
        Set<String> names = new LinkedHashSet<>();
        if (items != null) {
            for (LookupElement item : items) names.add(item.getLookupString());
        }
        assertTrue("Expected customSqlSegment completion on MyBatis-Plus Wrapper, got: " + names,
                names.contains("customSqlSegment"));
        assertTrue("Expected sqlSegment completion on MyBatis-Plus Wrapper", names.contains("sqlSegment"));

        // 2. Highlighting: ${ew.customSqlSegment} produces ZERO SQL injection warning and ZERO unknown-param warning,
        // while ${rawOrder} STILL triggers raw SQL warning and #{typo} STILL triggers unknown-param warning!
        PsiFile xml = myFixture.addFileToProject("WrapperMapper.xml",
                "<mapper namespace='demo.WrapperMapper'>\n"
                        + "  <select id='queryCustom' resultType='demo.User'>\n"
                        + "    SELECT * FROM users ${ew.customSqlSegment} ORDER BY ${rawOrder}\n"
                        + "  </select>\n"
                        + "</mapper>\n");
        myFixture.configureFromExistingVirtualFile(xml.getVirtualFile());
        List<HighlightInfo> highlights = myFixture.doHighlighting();
        assertFalse("Verified ${ew.customSqlSegment} must NOT trigger SQL injection warning",
                highlights.stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("customSqlSegment")));
        assertTrue("Unrelated ${rawOrder} must STILL trigger SQL interpolation warning",
                highlights.stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("rawOrder")));

        // Unknown root #{typo} is still caught because all params have @Param (including Constants.WRAPPER)
        PsiFile badXml = myFixture.addFileToProject("WrapperTypo.xml",
                "<mapper namespace='demo.WrapperMapper'>\n"
                        + "  <select id='queryCustom' resultType='demo.User'>SELECT * FROM users WHERE id = #{typo}</select>\n"
                        + "</mapper>\n");
        myFixture.configureFromExistingVirtualFile(badXml.getVirtualFile());
        assertTrue("Unknown placeholder root must still be diagnosed alongside @Param(Constants.WRAPPER)",
                myFixture.doHighlighting().stream().anyMatch(h -> h.getDescription() != null
                        && h.getDescription().contains("typo")));
    }

    public void testTableFieldExistFalseTableIdAndGlobalTablePrefix() {
        myFixture.enableInspections(MyBatisEntitySchemaInspection.class);

        myFixture.addFileToProject("application.yml",
                "mybatis-plus:\n"
                        + "  global-config:\n"
                        + "    db-config:\n"
                        + "      table-prefix: mp_\n");

        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE mp_account (\n"
                        + "    acct_id BIGINT PRIMARY KEY AUTO_INCREMENT,\n"
                        + "    full_name VARCHAR(100)\n"
                        + ");\n");

        PsiClass entity = myFixture.addClass(
                "package demo;\n"
                        + "import com.baomidou.mybatisplus.annotation.IdType;\n"
                        + "import com.baomidou.mybatisplus.annotation.TableField;\n"
                        + "import com.baomidou.mybatisplus.annotation.TableId;\n"
                        + "public class Account {\n"
                        + "    @TableId(value = \"acct_id\", type = IdType.AUTO)\n"
                        + "    private Long acctId;\n"
                        + "    @TableField(\"full_name\")\n"
                        + "    private String name;\n"
                        + "    @TableField(exist = false)\n"
                        + "    private String transientBadge;\n"
                        + "}\n");

        // 1. Global table-prefix: Account -> mp_account
        assertEquals("mp_account", CodegenSupport.inferTableName(entity));

        // 2. Entity consistency check matches mp_account, resolves acct_id/full_name, ignores exist=false!
        List<DatabaseConsistencyChecker.ConsistencyIssue> issues = DatabaseConsistencyChecker.checkEntityClass(entity);
        assertTrue("Expected zero consistency issues for valid MyBatis-Plus entity, got: " + issues, issues.isEmpty());

        // 3. ClassToDdlGenerator uses mp_account, acct_id PK, full_name, and excludes transientBadge
        GenerationPlan ddlPlan = ClassToDdlGenerator.planCreateDdlFile(entity, MyBatisSettingsState.PaginationDialect.MYSQL);
        assertTrue(ddlPlan.isApplicable());
        String ddl = ddlPlan.changes.get(0).afterContent;
        assertTrue("Expected mp_account in DDL: " + ddl, ddl.contains("mp_account"));
        assertTrue(ddl.contains("acct_id"));
        assertTrue(ddl.contains("full_name"));
        assertFalse("@TableField(exist = false) must be excluded from generated DDL", ddl.contains("transient_badge"));

        // 4. Insert missing resultMap properties skips exist=false, uses @TableId <id> and @TableField column names!
        PsiFile rmXml = myFixture.addFileToProject("AccountMapper.xml",
                "<mapper namespace='demo.AccountMapper'>\n"
                        + "  <resultMap id='BaseMap' type='demo.Account'>\n"
                        + "  <caret></resultMap>\n"
                        + "</mapper>\n");
        myFixture.configureFromExistingVirtualFile(rmXml.getVirtualFile());
        IntentionAction insertProps = myFixture.findSingleIntention("Insert missing MyBatis resultMap properties");
        assertNotNull(insertProps);
        myFixture.launchAction(insertProps);
        String updatedXml = rmXml.getText();
        assertTrue("Expected <id> for @TableId field", updatedXml.contains("<id property=\"acctId\" column=\"acct_id\""));
        assertTrue("Expected <result> with @TableField column name",
                updatedXml.contains("<result property=\"name\" column=\"full_name\""));
        assertFalse("Must skip @TableField(exist = false) field", updatedXml.contains("transientBadge"));
    }
}
