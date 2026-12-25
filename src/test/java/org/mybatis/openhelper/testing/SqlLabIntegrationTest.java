package org.mybatis.openhelper.testing;

import com.intellij.codeInsight.intention.IntentionAction;
import com.intellij.execution.filters.ConsoleFilterProvider;
import com.intellij.execution.filters.Filter;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.application.Application;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.editor.Document;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.IndexNotReadyException;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Segment;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.psi.PsiDocumentManager;
import com.intellij.psi.PsiFile;
import com.intellij.psi.SmartPsiElementPointer;
import com.intellij.psi.xml.XmlFile;
import com.intellij.psi.xml.XmlTag;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.TestActionEvent;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mybatis.openhelper.db.DataSourceRegistry;

import java.awt.*;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import javax.swing.*;

/**
 * End-to-end IDEA 2021.1 fixture tests exercising the offline SQL Lab workflow:
 * <ul>
 *   <li>Parameterized SQL intention/action -&gt; SQL Lab Tab 1 binding editor -&gt; live re-evaluation
 *       after user binding edits and unsaved XML edits -&gt; clean SQL copy -&gt; handoff to Tab 2 Slow SQL diagnosis</li>
 *   <li>Spring Boot log format, parenthetical lowercase text in string values, console filter
 *       single-entry isolation in multi-query/interleaved streams -&gt; SQL Lab Tab 0 -&gt; clean SQL copy
 *       &amp; handoff to Tab 2 Slow SQL diagnosis</li>
 *   <li>Negative guards: uncommitted XML edit warning, deleted statement safety, write/DML read-only guard,
 *       unsafe OGNL, and credential marker warnings</li>
 * </ul>
 */
public class SqlLabIntegrationTest extends LightJavaCodeInsightFixtureTestCase {
    @Override
    protected void setUp() throws Exception {
        super.setUp();
        myFixture.addClass("package java.lang; public class Object {}");
        myFixture.addClass("package java.lang; public final class String {}");
        myFixture.addClass("package java.lang; public final class Long {}");
        myFixture.addClass("package java.lang; public final class Boolean {}");
        myFixture.addClass("package java.util; public interface Iterable<T> {}");
        myFixture.addClass("package java.util; public interface Collection<E> extends Iterable<E> {}");
        myFixture.addClass("package java.util; public interface List<E> extends Collection<E> {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Mapper {}");
        myFixture.addClass("package org.apache.ibatis.annotations; public @interface Param { String value(); }");
        myFixture.addClass("package com.baomidou.mybatisplus.core.toolkit; public interface Constants { String WRAPPER = \"ew\"; }");
    }

    @Override
    protected void tearDown() throws Exception {
        try {
            TestParameterizedSqlIntention.setTestBindingsOverride(getProject(), null);
            getProject().putUserData(MyBatisSqlLabToolWindowFactory.SQL_LAB_PANEL_KEY, null);
            DataSourceRegistry.getInstance(getProject()).clearAllCustomAndMockDataSources();
        } finally {
            super.tearDown();
        }
    }

    public void testParameterizedSqlLabLiveEditingUnsavedXmlReevaluationAndExplainHandoff() {
        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE t_customer (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  name VARCHAR(64) NOT NULL,\n"
                        + "  email VARCHAR(128),\n"
                        + "  status VARCHAR(16)\n"
                        + ");\n");
        myFixture.addClass("package demo;\n"
                + "import java.util.List;\n"
                + "import org.apache.ibatis.annotations.*;\n"
                + "import com.baomidou.mybatisplus.core.toolkit.Constants;\n"
                + "@Mapper\n"
                + "public interface CustomerMapper {\n"
                + "  List<String> search(@Param(\"name\") String name, @Param(\"tags\") List<String> tags);\n"
                + "  List<String> queryWrapper(@Param(Constants.WRAPPER) Object ew);\n"
                + "}\n");

        PsiFile xmlFile = myFixture.configureByText("CustomerMapper.xml",
                "<mapper namespace=\"demo.CustomerMapper\">\n"
                        + "  <select id=\"search\" resultType=\"string\">\n"
                        + "    SELECT id, name FROM t_customer\n"
                        + "    <where>\n"
                        + "      <if test=\"onlyActive == true\">AND status = 'ACTIVE'</if>\n"
                        + "      <if test=\"name != null and name != ''\">AND name = <caret>#{name}</if>\n"
                        + "      <if test=\"tags != null and !tags.isEmpty()\">\n"
                        + "        AND email IN\n"
                        + "        <foreach collection=\"tags\" item=\"t\" open=\"(\" separator=\", \" close=\")\">#{t}</foreach>\n"
                        + "      </if>\n"
                        + "    </where>\n"
                        + "  </select>\n"
                        + "  <select id=\"queryWrapper\" resultType=\"string\">SELECT id FROM t_customer ${ew}</select>\n"
                        + "</mapper>\n");

        // Verify constant @Param(Constants.WRAPPER) parameter extraction
        XmlTag wrapperTag = ((XmlFile) xmlFile).getRootTag().getSubTags()[1];
        List<ParameterizedSqlTester.ParameterSpec> wrapperSpecs = ParameterizedSqlTester.extractParameters(wrapperTag);
        assertTrue("Expected resolved constant @Param(Constants.WRAPPER) -> 'ew'",
                wrapperSpecs.stream().anyMatch(s -> "ew".equals(s.name)));

        // Attach real SQL Lab panel to project
        MyBatisSqlLabToolWindowFactory.SqlLabPanel lab = MyBatisSqlLabToolWindowFactory.createPanel(getProject());

        // 1. Invoke registered TestParameterizedSqlIntention -> populates SQL Lab Tab 1 automatically!
        IntentionAction intention = myFixture.findSingleIntention("Test / preview parameterized MyBatis SQL (offline)");
        myFixture.launchAction(intention);

        assertEquals(MyBatisSqlLabToolWindowFactory.TAB_PARAMETERIZED, lab.getSelectedTabIndex());
        assertTrue(lab.getStatementLabel().getText().contains("search"));
        assertTrue(lab.getStatementLabel().getText().contains("demo.CustomerMapper"));
        assertTrue("XML-only OGNL flag 'onlyActive' must be discovered and shown in bindings editor:\n"
                        + lab.getBindingsArea().getText(),
                lab.getBindingsArea().getText().contains("onlyActive = true"));
        assertTrue(lab.getPreviewOutputArea().getText().contains("status = 'ACTIVE'"));

        // 2. Edit bindings in SQL Lab with single quotes and commas inside list items -> click Evaluate Preview!
        lab.getBindingsArea().setText(
                "# edited in SQL Lab\n"
                        + "onlyActive = false\n"
                        + "name = 'O''Neil'\n"
                        + "tags = ['a, b@demo.com', 'c''d@demo.com']\n");
        lab.getEvaluatePreviewButton().doClick();

        ParameterizedSqlTester.TestPreviewResult editedRes = lab.getCurrentPreviewResult();
        assertNotNull(editedRes);
        assertFalse(editedRes.executedAgainstDatabase);
        assertTrue(editedRes.readOnlySafe);
        assertFalse("onlyActive=false must omit status='ACTIVE' branch", editedRes.renderedSql.contains("ACTIVE"));
        assertTrue("Single quote in binding must be escaped in SQL: " + editedRes.renderedSql,
                editedRes.renderedSql.contains("name = 'O''Neil'"));
        assertTrue("Comma and escaped quote inside list item must survive round-trip: " + editedRes.renderedSql,
                editedRes.renderedSql.contains("'a, b@demo.com', 'c''d@demo.com'"));

        // 3. Copy rendered SQL & prepared SQL buttons
        lab.getCopyRenderedSqlButton().doClick();
        assertEquals(editedRes.formattedPreviewSql, lab.getLastCopiedText());
        lab.getCopyPreparedSqlButton().doClick();
        assertEquals(editedRes.preparedSql, lab.getLastCopiedText());

        // 4. Make a committed unsaved edit to the XML statement (add leading-wildcard LIKE) -> click Evaluate Preview!
        Document xmlDoc = FileDocumentManager.getInstance().getDocument(xmlFile.getVirtualFile());
        assertNotNull(xmlDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            String updated = xmlDoc.getText().replace(
                    "AND name = #{name}",
                    "AND name = #{name} AND email LIKE '%@demo.com'");
            xmlDoc.setText(updated);
            PsiDocumentManager.getInstance(getProject()).commitDocument(xmlDoc);
        });
        assertTrue(FileDocumentManager.getInstance().isDocumentUnsaved(xmlDoc));

        lab.getEvaluatePreviewButton().doClick();
        assertNotNull(lab.getCurrentPreviewResult());
        assertTrue("Re-evaluation in SQL Lab must pick up live unsaved XML edit: "
                        + lab.getCurrentPreviewResult().renderedSql,
                lab.getCurrentPreviewResult().renderedSql.contains("email LIKE '%@demo.com'"));

        // 5. Handoff to Tab 2 (EXPLAIN & Slow SQL) -> automatically diagnoses leading-wildcard LIKE!
        lab.getSendPreviewToExplainButton().doClick();
        assertEquals(MyBatisSqlLabToolWindowFactory.TAB_EXPLAIN, lab.getSelectedTabIndex());
        assertNotNull(lab.getCurrentSlowSqlReport());
        assertTrue("Slow SQL diagnosis should flag leading wildcard LIKE: " + lab.getExplainOutputArea().getText(),
                lab.getExplainOutputArea().getText().contains("LEADING_WILDCARD_LIKE"));
        lab.getCopyExplainSqlButton().doClick();
        assertTrue(lab.getLastCopiedText() != null && lab.getLastCopiedText().startsWith("EXPLAIN"));

        // 6. Reset Defaults restores discovered bindings
        lab.selectTab(MyBatisSqlLabToolWindowFactory.TAB_PARAMETERIZED);
        lab.getResetBindingsButton().doClick();
        assertTrue(lab.getBindingsArea().getText().contains("onlyActive = true"));

        // 7. Uncommitted XML edit emits explicit warning when evaluated directly
        XmlTag liveSearchTag = ((XmlFile) xmlFile).getRootTag().findFirstSubTag("select");
        assertNotNull(liveSearchTag);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            xmlDoc.insertString(0, "<!-- uncommitted -->\n");
            // Intentionally do NOT commit!
        });
        assertTrue(PsiDocumentManager.getInstance(getProject()).isUncommited(xmlDoc));
        ParameterizedSqlTester.TestPreviewResult uncommittedRes =
                ParameterizedSqlTester.evaluateAndRender(liveSearchTag, Map.of("name", "Alice", "onlyActive", true));
        assertTrue("Uncommitted edit must surface a clear warning: " + uncommittedRes.warnings,
                uncommittedRes.warnings.stream().anyMatch(w -> w.contains("uncommitted")));

        // Re-evaluating via SQL Lab button commits and stays valid; deleting the statement fails gracefully
        lab.getEvaluatePreviewButton().doClick();
        assertFalse(PsiDocumentManager.getInstance(getProject()).isUncommited(xmlDoc));
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            xmlDoc.setText("<mapper namespace=\"demo.CustomerMapper\"></mapper>\n");
            PsiDocumentManager.getInstance(getProject()).commitDocument(xmlDoc);
        });
        lab.getResetBindingsButton().doClick();
        assertTrue(lab.getPreviewStatusLabel().getText().contains("unavailable"));
    }

    public void testLogConverterSpringBootFormatParentheticalStringsConsoleIsolationAndSqlLabHandoff() {
        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE t_order (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  note VARCHAR(255),\n"
                        + "  status VARCHAR(32)\n"
                        + ");\n");

        MyBatisSqlLabToolWindowFactory.SqlLabPanel lab = MyBatisSqlLabToolWindowFactory.createPanel(getProject());

        // 1. Spring Boot 3 log format + parenthetical lowercase text in string value + interleaved threads
        String sbLog = "2026-12-20T10:00:01.001+08:00 DEBUG 24680 --- [http-nio-8080-exec-1] demo.OrderMapper.findOrders : ==>  Preparing: "
                + "SELECT * FROM t_order WHERE note = ? AND status = ?\n"
                + "2026-12-20T10:00:01.002+08:00 DEBUG 24680 --- [http-nio-8080-exec-2] demo.OrderMapper.updateStatus : ==>  Preparing: "
                + "UPDATE t_order SET status = ? WHERE id = ?\n"
                + "2026-12-20T10:00:01.003+08:00 DEBUG 24680 --- [http-nio-8080-exec-1] demo.OrderMapper.findOrders : ==> Parameters: "
                + "hello (note), world (v1)(String), OPEN(String)\n"
                + "2026-12-20T10:00:01.004+08:00 DEBUG 24680 --- [http-nio-8080-exec-2] demo.OrderMapper.updateStatus : ==> Parameters: "
                + "CLOSED(String), 99(Long)\n";

        MyBatisLogConverter.ConversionResult fullRes = MyBatisLogConverter.convert(sbLog);
        assertEquals(2, fullRes.entries.size());
        MyBatisLogConverter.ConvertedEntry e1 = fullRes.entries.get(0);
        assertEquals("demo.OrderMapper.findOrders", e1.mapperOrLogger);
        assertEquals("demo.OrderMapper", e1.inferMapperNamespace());
        assertTrue("Parenthetical '(note)' inside string must NOT falsely split parameters: " + e1.executablePreviewSql,
                e1.complete && e1.parameters.size() == 2);
        assertEquals("SELECT * FROM t_order WHERE note = 'hello (note), world (v1)' AND status = 'OPEN'",
                e1.executablePreviewSql);
        assertTrue(e1.readOnlySafe);

        MyBatisLogConverter.ConvertedEntry e2 = fullRes.entries.get(1);
        assertEquals("demo.OrderMapper.updateStatus", e2.mapperOrLogger);
        assertEquals("UPDATE t_order SET status = 'CLOSED' WHERE id = 99", e2.executablePreviewSql);
        assertFalse("UPDATE must fail readOnlySafe", e2.readOnlySafe);

        // 2. Console filter single-entry isolation in a multi-query interleaved stream -> populates SQL Lab Tab 0!
        Filter myBatisFilter = null;
        for (ConsoleFilterProvider provider : ConsoleFilterProvider.FILTER_PROVIDERS.getExtensions()) {
            if (provider instanceof MyBatisLogConsoleFilterProvider) {
                myBatisFilter = provider.getDefaultFilters(getProject())[0];
            }
        }
        assertNotNull(myBatisFilter);

        String[] lines = sbLog.split("\n");
        int offset = 0;
        Filter.Result firstParamsResult = null;
        Filter.Result secondParamsResult = null;
        for (int i = 0; i < lines.length; i++) {
            String lineWithNl = lines[i] + "\n";
            offset += lineWithNl.length();
            Filter.Result r = myBatisFilter.applyFilter(lineWithNl, offset);
            if (i == 2) firstParamsResult = r;
            if (i == 3) secondParamsResult = r;
        }
        assertNotNull(firstParamsResult);
        assertNotNull(secondParamsResult);

        // Clicking hyperlink #1 restores ONLY query #1 (not query #2!) into SQL Lab Tab 0
        firstParamsResult.getFirstHyperlinkInfo().navigate(getProject());
        assertEquals(MyBatisSqlLabToolWindowFactory.TAB_LOG_TO_SQL, lab.getSelectedTabIndex());
        assertNotNull(lab.getCurrentLogResult());
        assertEquals("Console hyperlink must isolate ONLY the clicked query", 1, lab.getCurrentLogResult().entries.size());
        assertEquals("SELECT * FROM t_order WHERE note = 'hello (note), world (v1)' AND status = 'OPEN'",
                lab.getCurrentLogResult().entries.get(0).executablePreviewSql);
        assertTrue(lab.getLogOutputArea().getText().contains("demo.OrderMapper.findOrders"));

        // 3. Copy Clean SQL omits '-- Mode:' headers
        lab.getCopyLogSqlButton().doClick();
        assertNotNull(lab.getLastCopiedText());
        assertTrue(lab.getLastCopiedText().contains("SELECT *"));
        assertFalse("Clean SQL copy must not include report comment boilerplate",
                lab.getLastCopiedText().contains("OFFLINE PREVIEW ONLY"));

        // 4. Send restored SQL to EXPLAIN & Slow SQL tab -> catches SELECT * & unindexed columns!
        lab.getSendLogToExplainButton().doClick();
        assertEquals(MyBatisSqlLabToolWindowFactory.TAB_EXPLAIN, lab.getSelectedTabIndex());
        assertNotNull(lab.getCurrentSlowSqlReport());
        assertTrue("Slow SQL diagnosis should flag SELECT *: " + lab.getExplainOutputArea().getText(),
                lab.getExplainOutputArea().getText().contains("SELECT_STAR"));
        assertTrue(lab.getExplainStatusLabel().getText().contains("demo.OrderMapper"));

        // 5. Clicking hyperlink #2 (UPDATE) -> non-read-only guard & EXPLAIN blocked on handoff!
        secondParamsResult.getFirstHyperlinkInfo().navigate(getProject());
        assertEquals(1, lab.getCurrentLogResult().entries.size());
        assertFalse(lab.getCurrentLogResult().entries.get(0).readOnlySafe);
        lab.getSendLogToExplainButton().doClick();
        assertFalse("UPDATE must be refused for EXPLAIN preview",
                lab.getCurrentSlowSqlReport().explainPreview.allowed);

        // 6. Clear & Load Latest Console Log + ConvertMyBatisLogAction populates SQL Lab Tab 0
        lab.selectTab(MyBatisSqlLabToolWindowFactory.TAB_LOG_TO_SQL);
        lab.getClearLogButton().doClick();
        assertEquals("", lab.getLogInputArea().getText());
        assertNull(lab.getCurrentLogResult());
        lab.getLoadLatestLogButton().doClick();
        assertNotNull(lab.getCurrentLogResult());

        AnAction convertAction = ActionManager.getInstance().getAction("org.mybatis.openhelper.testing.ConvertMyBatisLog");
        assertNotNull(convertAction);
        PsiFile logFile = myFixture.configureByText("action.log",
                "jdbc:mysql://localhost/secret password=123\n"
                        + "==>  Preparing: SELECT id FROM t_order WHERE id = ?\n"
                        + "==> Parameters: 7(Long)\n");
        myFixture.openFileInEditor(logFile.getVirtualFile());
        TestActionEvent ev = new TestActionEvent(convertAction);
        convertAction.update(ev);
        assertTrue(ev.getPresentation().isEnabledAndVisible());
        convertAction.actionPerformed(ev);
        assertNotNull(lab.getCurrentLogResult());
        assertEquals("SELECT id FROM t_order WHERE id = 7", lab.getCurrentLogResult().entries.get(0).executablePreviewSql);
        assertFalse("Credential warning must be surfaced", lab.getCurrentLogResult().globalWarnings.isEmpty());
    }

    public void testJavaEntryPointParamNAliasSingleBindingReevaluationAndSqlLabLayoutVisibility() {
        String javaSrc = "package demo;\n"
                + "import org.apache.ibatis.annotations.Param;\n"
                + "public interface UserMapper {\n"
                + "  int lookupUser(@Param(\"id\") int id, @Param(\"status\") int status);\n"
                + "}\n";
        String xmlSrc = "<mapper namespace=\"demo.UserMapper\">\n"
                + "  <sql id=\"columns\">id, status</sql>\n"
                + "  <select id=\"lookupUser\" resultType=\"int\">"
                + "SELECT <include refid=\"columns\"/> FROM users WHERE id = #{param1} AND status = #{param2}"
                + "</select>\n"
                + "</mapper>\n";
        PsiFile javaFile = myFixture.addFileToProject("demo/UserMapper.java", javaSrc);
        PsiFile xmlFile = myFixture.addFileToProject("demo/UserMapper.xml", xmlSrc);

        MyBatisSqlLabToolWindowFactory.SqlLabPanel lab = MyBatisSqlLabToolWindowFactory.createPanel(getProject());

        // 1. Open Java mapper and invoke REAL Alt+Enter intention on lookupUser
        myFixture.configureFromExistingVirtualFile(javaFile.getVirtualFile());
        int methodOffset = javaFile.getText().indexOf("lookupUser");
        assertTrue(methodOffset > 0);
        myFixture.getEditor().getCaretModel().moveToOffset(methodOffset + 2);

        IntentionAction intention = myFixture.findSingleIntention("Test / preview parameterized MyBatis SQL (offline)");
        myFixture.launchAction(intention);

        assertEquals(MyBatisSqlLabToolWindowFactory.TAB_PARAMETERIZED, lab.getSelectedTabIndex());
        String initialBindings = lab.getBindingsArea().getText();
        Map<String, Object> parsedInitial = ParameterizedSqlTester.parseUserBindings(initialBindings);
        assertEquals("Must create only 2 bindings (id, status), not 4: " + initialBindings, 2, parsedInitial.size());
        assertEquals(1L, parsedInitial.get("id"));
        assertEquals(1L, parsedInitial.get("status"));
        assertFalse("Must not duplicate param1/param2 as 'sample' inputs:\n" + initialBindings,
                initialBindings.contains("'sample'"));
        assertTrue("First editable binding must be immediately at line 1:\n" + initialBindings,
                initialBindings.startsWith("id = 1\nstatus = 1"));

        ParameterizedSqlTester.TestPreviewResult initialRes = lab.getCurrentPreviewResult();
        assertNotNull(initialRes);
        assertFalse(initialRes.executedAgainstDatabase);
        assertEquals("SELECT id, status FROM users WHERE id = 1 AND status = 1", initialRes.renderedSql);
        assertEquals("SELECT id, status FROM users WHERE id = ? AND status = ?", initialRes.preparedSql);

        // 2. Forward re-evaluation in SQL Lab: id = 42, status = 7 -> numeric 42 and 7
        lab.getBindingsArea().setText("id = 42\nstatus = 7\n");
        lab.getEvaluatePreviewButton().doClick();
        ParameterizedSqlTester.TestPreviewResult forwardRes = lab.getCurrentPreviewResult();
        assertNotNull(forwardRes);
        assertFalse(forwardRes.executedAgainstDatabase);
        assertEquals("SELECT id, status FROM users WHERE id = 42 AND status = 7", forwardRes.renderedSql);

        // 3. Reverse re-evaluation in SQL Lab: param1 = 99, param2 = 3 -> numeric 99 and 3
        lab.getBindingsArea().setText("param1 = 99\nparam2 = 3\n");
        lab.getEvaluatePreviewButton().doClick();
        assertEquals("SELECT id, status FROM users WHERE id = 99 AND status = 3",
                lab.getCurrentPreviewResult().renderedSql);

        // 4. Reset Defaults restores 2 clean numeric inputs
        lab.getResetBindingsButton().doClick();
        assertEquals(2, ParameterizedSqlTester.parseUserBindings(lab.getBindingsArea().getText()).size());
        assertEquals("SELECT id, status FROM users WHERE id = 1 AND status = 1",
                lab.getCurrentPreviewResult().renderedSql);

        // 5. Real Action entry point from Java editor also works cleanly
        AnAction action = ActionManager.getInstance().getAction("org.mybatis.openhelper.testing.TestParameterizedSql");
        assertNotNull(action);
        TestActionEvent event = new TestActionEvent(action);
        action.update(event);
        assertTrue(event.getPresentation().isEnabledAndVisible());
        action.actionPerformed(event);
        assertEquals("SELECT id, status FROM users WHERE id = 1 AND status = 1",
                lab.getCurrentPreviewResult().renderedSql);

        // Strictly read-only: Java & XML declarations must NOT be modified by preview/re-evaluation
        assertEquals(javaSrc, javaFile.getText());
        assertEquals(xmlSrc, xmlFile.getText());

        // 6. Reverse direction after unsaved XML switch to #{id}/#{status} + live re-evaluation
        Document xmlDoc = FileDocumentManager.getInstance().getDocument(xmlFile.getVirtualFile());
        assertNotNull(xmlDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            xmlDoc.setText(xmlDoc.getText()
                    .replace("#{param1}", "#{id}")
                    .replace("#{param2}", "#{status}"));
            PsiDocumentManager.getInstance(getProject()).commitDocument(xmlDoc);
        });
        lab.getBindingsArea().setText("param1 = 42\nparam2 = 7\n");
        lab.getEvaluatePreviewButton().doClick();
        assertEquals("Reverse paramN binding must render #{id}/#{status} as numeric 42, 7",
                "SELECT id, status FROM users WHERE id = 42 AND status = 7",
                lab.getCurrentPreviewResult().renderedSql);

        // 7. Live unsaved Java @Param rename -> Reset Defaults & Evaluate Preview picks up new canonical name
        Document javaDoc = FileDocumentManager.getInstance().getDocument(javaFile.getVirtualFile());
        assertNotNull(javaDoc);
        WriteCommandAction.runWriteCommandAction(getProject(), () -> {
            xmlDoc.setText(xmlSrc);
            javaDoc.setText(javaSrc.replace("@Param(\"id\")", "@Param(\"userId\")"));
            PsiDocumentManager.getInstance(getProject()).commitAllDocuments();
        });
        lab.getResetBindingsButton().doClick();
        Map<String, Object> renamedDefaults = ParameterizedSqlTester.parseUserBindings(lab.getBindingsArea().getText());
        assertEquals(2, renamedDefaults.size());
        assertTrue(renamedDefaults.containsKey("userId"));
        assertTrue(renamedDefaults.containsKey("status"));
        lab.getBindingsArea().setText("userId = 42\nstatus = 7\n");
        lab.getEvaluatePreviewButton().doClick();
        assertEquals("SELECT id, status FROM users WHERE id = 42 AND status = 7",
                lab.getCurrentPreviewResult().renderedSql);

        // 8. Verify SQL Lab parameter input visibility & layout in realistic bottom (wide-short) and docked (narrow-tall) sizes
        lab.setSize(1200, 260);
        layoutRecursively(lab);
        lab.adjustParameterizedSplitLayout();
        layoutRecursively(lab);
        assertEquals("Bottom wide-short layout should place bindings side-by-side",
                JSplitPane.HORIZONTAL_SPLIT, lab.getParameterizedSplitPane().getOrientation());
        assertTrue(lab.getBindingsArea().isVisible());
        assertTrue(lab.getBindingsArea().isEditable());
        assertTrue("Bindings scroll pane width should be comfortably visible: " + lab.getBindingsScrollPane().getWidth(),
                lab.getBindingsScrollPane().getWidth() >= 220);
        assertTrue("Bindings scroll pane height should not be clipped in bottom tool window: "
                        + lab.getBindingsScrollPane().getHeight(),
                lab.getBindingsScrollPane().getHeight() >= 80);
        assertTrue("Preview scroll pane should remain visible: " + lab.getPreviewScrollPane().getWidth(),
                lab.getPreviewScrollPane().getWidth() >= 280);

        lab.setSize(420, 560);
        layoutRecursively(lab);
        lab.adjustParameterizedSplitLayout();
        layoutRecursively(lab);
        assertEquals("Narrow-tall layout should adapt to vertical split",
                JSplitPane.VERTICAL_SPLIT, lab.getParameterizedSplitPane().getOrientation());
        assertTrue("Bindings scroll pane height should remain visible in vertical layout: "
                        + lab.getBindingsScrollPane().getHeight(),
                lab.getBindingsScrollPane().getHeight() >= 100);
        assertTrue("Preview scroll pane height should remain visible in vertical layout: "
                        + lab.getPreviewScrollPane().getHeight(),
                lab.getPreviewScrollPane().getHeight() >= 100);
    }

    public void testSqlLabButtonPathsUseReadActionEdtUpdatesAndClearStaleResultOnFailure() throws Exception {
        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE users (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  status INT NOT NULL\n"
                        + ");\n");
        String javaSrc = "package demo;\n"
                + "import org.apache.ibatis.annotations.Param;\n"
                + "public interface UserMapper {\n"
                + "  int lookupUser(@Param(\"id\") int id, @Param(\"status\") int status);\n"
                + "}\n";
        String xmlSrc = "<mapper namespace=\"demo.UserMapper\">\n"
                + "  <select id=\"lookupUser\" resultType=\"int\">"
                + "SELECT id, status FROM users WHERE id = #{param1} AND status = #{param2}"
                + "</select>\n"
                + "</mapper>\n";
        PsiFile javaFile = myFixture.addFileToProject("demo/UserMapper.java", javaSrc);
        myFixture.addFileToProject("demo/UserMapper.xml", xmlSrc);

        MyBatisSqlLabToolWindowFactory.SqlLabPanel lab = MyBatisSqlLabToolWindowFactory.createPanel(getProject());
        myFixture.configureFromExistingVirtualFile(javaFile.getVirtualFile());
        int methodOffset = javaFile.getText().indexOf("lookupUser");
        myFixture.getEditor().getCaretModel().moveToOffset(methodOffset + 2);

        IntentionAction intention = myFixture.findSingleIntention("Test / preview parameterized MyBatis SQL (offline)");
        myFixture.launchAction(intention);

        assertNotNull(lab.getCurrentPreviewResult());
        assertEquals("SELECT id, status FROM users WHERE id = 1 AND status = 1",
                lab.getCurrentPreviewResult().renderedSql);

        SmartPsiElementPointer<XmlTag> realPointer = lab.getBoundStatementPointer();
        assertNotNull(realPointer);

        // Wrap pointer to verify dereference executes inside a ReadAction
        AtomicInteger pointerReadChecks = new AtomicInteger();
        lab.setBoundStatementPointerForTest(new DelegatingTagPointer(realPointer) {
            @Override
            public @Nullable XmlTag getElement() {
                assertTrue("Pointer dereference must occur inside a ReadAction",
                        ApplicationManager.getApplication().isReadAccessAllowed());
                pointerReadChecks.incrementAndGet();
                return super.getElement();
            }
        });

        // 1. Re-evaluate edited bindings (42, 7) from a non-EDT, non-read-action background thread
        lab.getBindingsArea().setText("id = 42\nstatus = 7\n");
        AtomicBoolean ranWithoutReadAccess = new AtomicBoolean(false);
        Future<?> evalFuture = ApplicationManager.getApplication().executeOnPooledThread(() -> {
            Application app = ApplicationManager.getApplication();
            ranWithoutReadAccess.set(!app.isDispatchThread() && !app.isReadAccessAllowed());
            lab.reevaluateBoundStatement(false);
        });
        evalFuture.get(10, TimeUnit.SECONDS);
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();

        assertTrue("Background test must start outside EDT and without read access", ranWithoutReadAccess.get());
        assertTrue("Pointer must have been dereferenced inside ReadAction", pointerReadChecks.get() >= 1);
        assertNotNull(lab.getCurrentPreviewResult());
        assertEquals("Re-evaluation must update from 1,1 to 42,7",
                "SELECT id, status FROM users WHERE id = 42 AND status = 7",
                lab.getCurrentPreviewResult().renderedSql);
        assertTrue(lab.getPreviewOutputArea().getText().contains("id = 42"));
        assertTrue(lab.getPreviewOutputArea().getText().contains("status = 7"));

        // 2. Reset Defaults from a non-EDT, non-read-action background thread
        int beforeResetChecks = pointerReadChecks.get();
        Future<?> resetFuture = ApplicationManager.getApplication().executeOnPooledThread(() -> {
            assertFalse(ApplicationManager.getApplication().isReadAccessAllowed());
            lab.reevaluateBoundStatement(true);
        });
        resetFuture.get(10, TimeUnit.SECONDS);
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();

        assertTrue("Reset Defaults must dereference pointer inside ReadAction",
                pointerReadChecks.get() > beforeResetChecks);
        assertNotNull(lab.getCurrentPreviewResult());
        assertEquals("SELECT id, status FROM users WHERE id = 1 AND status = 1",
                lab.getCurrentPreviewResult().renderedSql);
        assertTrue(lab.getBindingsArea().getText().startsWith("id = 1\nstatus = 1"));

        // 3. Slow SQL diagnosis (used by Send to EXPLAIN & Diagnose SQL buttons) from non-read-action thread
        Future<?> diagnoseFuture = ApplicationManager.getApplication().executeOnPooledThread(() -> {
            assertFalse(ApplicationManager.getApplication().isReadAccessAllowed());
            lab.runSlowSqlDiagnosis("SELECT * FROM users WHERE status = 7",
                    "SELECT * FROM users WHERE status = 7", "demo.UserMapper", true);
        });
        diagnoseFuture.get(10, TimeUnit.SECONDS);
        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();

        assertEquals(MyBatisSqlLabToolWindowFactory.TAB_EXPLAIN, lab.getSelectedTabIndex());
        assertNotNull(lab.getCurrentSlowSqlReport());
        assertTrue(lab.getExplainOutputArea().getText().contains("SELECT_STAR"));

        // 4. Unexpected runtime exception must NOT be swallowed AND must clear stale 1,1 preview result
        lab.selectTab(MyBatisSqlLabToolWindowFactory.TAB_PARAMETERIZED);
        lab.setBoundStatementPointerForTest(new DelegatingTagPointer(realPointer) {
            @Override
            public @Nullable XmlTag getElement() {
                throw new IllegalStateException("simulated PSI failure");
            }
        });
        lab.getBindingsArea().setText("id = 42\nstatus = 7\n");
        try {
            lab.getEvaluatePreviewButton().doClick();
            fail("Unexpected exception during Evaluate Preview must not be swallowed");
        } catch (IllegalStateException expected) {
            assertEquals("simulated PSI failure", expected.getMessage());
        }
        assertNull("Stale preview result must be cleared on failure", lab.getCurrentPreviewResult());
        assertFalse("Preview output must not retain misleading stale 1,1 SQL",
                lab.getPreviewOutputArea().getText().contains("id = 1 AND status = 1"));
        assertTrue(lab.getPreviewOutputArea().getText().contains("simulated PSI failure"));
        assertTrue(lab.getPreviewStatusLabel().getText().contains("failed"));

        // 5. IndexNotReadyException (dumb mode race) clears stale 1,1 result and shows indexing message
        lab.setBoundStatementPointerForTest(realPointer);
        lab.getResetBindingsButton().doClick();
        assertNotNull(lab.getCurrentPreviewResult());
        assertEquals("SELECT id, status FROM users WHERE id = 1 AND status = 1",
                lab.getCurrentPreviewResult().renderedSql);

        lab.setBoundStatementPointerForTest(new DelegatingTagPointer(realPointer) {
            @Override
            public @Nullable XmlTag getElement() {
                throw IndexNotReadyException.create();
            }
        });
        lab.getEvaluatePreviewButton().doClick();
        assertNull("Stale preview result must be cleared during indexing", lab.getCurrentPreviewResult());
        assertFalse("Preview output must not retain stale 1,1 SQL during indexing",
                lab.getPreviewOutputArea().getText().contains("id = 1 AND status = 1"));
        assertTrue(lab.getPreviewStatusLabel().getText().contains("Indexing in progress"));
    }

    public void testSqlLabEndToEndUiMultiThreadReplaySelectorDynamicOgnlAndNewExplainFormats() {
        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE t_order (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  status VARCHAR(16),\n"
                        + "  note VARCHAR(255)\n"
                        + ");\n");
        myFixture.addClass("package demo;\n"
                + "import org.apache.ibatis.annotations.*;\n"
                + "@Mapper\n"
                + "public interface OrderUiMapper {\n"
                + "  long findPaged(@Param(\"status\") String status, @Param(\"pageNo\") int pageNo, @Param(\"pageSize\") Integer pageSize);\n"
                + "}\n");
        PsiFile xmlFile = myFixture.configureByText("OrderUiMapper.xml",
                "<mapper namespace=\"demo.OrderUiMapper\">\n"
                        + "  <select id=\"findPaged\" resultType=\"long\">\n"
                        + "    <bind name=\"effSize\" value=\"pageSize != null ? pageSize : 25\"/>\n"
                        + "    <bind name=\"offset\" value=\"(pageNo - 1) * effSize\"/>\n"
                        + "    SELECT id FROM t_order\n"
                        + "    <where>\n"
                        + "      <if test=\"status in {'OPEN', 'PAID'}\">AND status = <caret>#{status}</if>\n"
                        + "    </where>\n"
                        + "    <choose>\n"
                        + "      <when test=\"_databaseId == 'postgresql'\">LIMIT #{effSize} OFFSET #{offset}</when>\n"
                        + "      <otherwise>LIMIT #{offset}, #{effSize}</otherwise>\n"
                        + "    </choose>\n"
                        + "  </select>\n"
                        + "</mapper>\n");

        MyBatisSqlLabToolWindowFactory.SqlLabPanel lab = MyBatisSqlLabToolWindowFactory.createPanel(getProject());

        // 1. Tab 1 UI: invoke real intention, edit bindings with ternary/arithmetic/in/_databaseId, click Evaluate Preview
        IntentionAction intention = myFixture.findSingleIntention("Test / preview parameterized MyBatis SQL (offline)");
        myFixture.launchAction(intention);
        assertEquals(MyBatisSqlLabToolWindowFactory.TAB_PARAMETERIZED, lab.getSelectedTabIndex());
        lab.getBindingsArea().setText("status = 'PAID'\npageNo = 4\npageSize = null\n_databaseId = 'postgresql'\n");
        lab.getEvaluatePreviewButton().doClick();
        assertNotNull(lab.getCurrentPreviewResult());
        assertEquals("SELECT id FROM t_order WHERE status = 'PAID' LIMIT 25 OFFSET 75",
                lab.getCurrentPreviewResult().renderedSql);
        assertTrue(lab.getPreviewOutputArea().getText().contains("LIMIT 25"));
        assertTrue(lab.getPreviewOutputArea().getText().contains("OFFSET 75"));

        // 2. Tab 0 UI: paste multi-threaded mixed SELECT + UPDATE log -> Convert -> select entry #2 -> Send to EXPLAIN
        //    -> back to Tab 0 -> Offline Replay Audit -> Copy Replay Script
        lab.selectTab(MyBatisSqlLabToolWindowFactory.TAB_LOG_TO_SQL);
        String mixedLog = ""
                + "2026-12-20T10:10:00.001+08:00 DEBUG 2001 --- [app] [http-exec-1] [t1,s1] demo.OrderUiMapper.findPaged : ==>  Preparing: SELECT id FROM t_order WHERE id = ?\n"
                + "2026-12-20T10:10:00.002+08:00 DEBUG 2001 --- [app] [http-exec-2] [t2,s2] demo.OrderUiMapper.updateNote : ==>  Preparing: UPDATE t_order SET note = ? WHERE id = ?\n"
                + "2026-12-20T10:10:00.003+08:00 DEBUG 2001 --- [app] [http-exec-1] [t1,s1] demo.OrderUiMapper.findPaged : ==> Parameters: 5(Long)\n"
                + "2026-12-20T10:10:00.004+08:00 DEBUG 2001 --- [app] [http-exec-2] [t2,s2] demo.OrderUiMapper.updateNote : ==> Parameters: hello(String), 5(Long)\n";
        lab.getLogInputArea().setText(mixedLog);
        lab.getConvertLogButton().doClick();

        assertEquals(2, lab.getLogEntrySelector().getItemCount());
        assertTrue(String.valueOf(lab.getLogEntrySelector().getItemAt(0)).contains("http-exec-1"));
        assertTrue(String.valueOf(lab.getLogEntrySelector().getItemAt(1)).contains("http-exec-2"));

        // Select entry #2 (UPDATE) and hand off to Tab 2 -> EXPLAIN must be blocked!
        lab.getLogEntrySelector().setSelectedIndex(1);
        lab.getSendLogToExplainButton().doClick();
        assertEquals(MyBatisSqlLabToolWindowFactory.TAB_EXPLAIN, lab.getSelectedTabIndex());
        assertNotNull(lab.getCurrentSlowSqlReport());
        assertFalse("Selected UPDATE entry must be blocked for EXPLAIN preview",
                lab.getCurrentSlowSqlReport().explainPreview.allowed);

        // Return to Tab 0 -> Offline Replay Audit & Copy Replay Script
        lab.selectTab(MyBatisSqlLabToolWindowFactory.TAB_LOG_TO_SQL);
        lab.getOfflineReplayButton().doClick();
        assertNotNull(lab.getCurrentReplayReport());
        assertFalse(lab.getCurrentReplayReport().executedAgainstDatabase);
        assertEquals(1, lab.getCurrentReplayReport().readyCount);
        assertEquals(1, lab.getCurrentReplayReport().blockedCount);
        assertTrue(lab.getLogStatusLabel().getText().contains("1 ready read-only, 1 blocked"));
        assertTrue(lab.getLogOutputArea().getText().contains("READY_READ_ONLY"));
        assertTrue(lab.getLogOutputArea().getText().contains("BLOCKED_WRITE_OR_DDL"));

        lab.getCopyReplayScriptButton().doClick();
        assertNotNull(lab.getLastCopiedText());
        assertTrue(lab.getLastCopiedText().contains("SELECT id"));
        assertTrue(lab.getLastCopiedText().contains("-- [GUARDED:"));

        // 3. Tab 2 UI: Paste PostgreSQL EXPLAIN JSON & Oracle DBMS_XPLAN -> click Analyze Pasted EXPLAIN
        lab.selectTab(MyBatisSqlLabToolWindowFactory.TAB_EXPLAIN);
        lab.getExplainInputArea().setText(
                "[{\"Plan\": {\"Node Type\": \"Seq Scan\", \"Relation Name\": \"t_order\", "
                        + "\"Total Cost\": 12000.0, \"Plan Rows\": 20000, \"Rows Removed by Filter\": 50000}}]");
        lab.getAnalyzeExplainButton().doClick();
        assertTrue(lab.getExplainStatusLabel().getText().contains("POSTGRESQL_JSON"));
        assertTrue(lab.getExplainOutputArea().getText().contains("PLAN_FULL_TABLE_SCAN"));
        assertTrue(lab.getExplainOutputArea().getText().contains("PLAN_HIGH_FILTER_DISCARD"));

        lab.getExplainInputArea().setText(
                "-------------------------------------------------------------------------\n"
                        + "| Id  | Operation          | Name    | Rows | Cost (%CPU)|\n"
                        + "-------------------------------------------------------------------------\n"
                        + "|   0 | SELECT STATEMENT   |         |  50K |  900 (1)   |\n"
                        + "|   1 |  TABLE ACCESS FULL | T_ORDER |  50K |  900 (1)   |\n"
                        + "-------------------------------------------------------------------------\n");
        lab.getAnalyzeExplainButton().doClick();
        assertTrue(lab.getExplainStatusLabel().getText().contains("ORACLE_XPLAN"));
        assertTrue(lab.getExplainOutputArea().getText().contains("PLAN_FULL_TABLE_SCAN"));
        assertNotNull(MyBatisTestingActions.getLastExplainReport(getProject()));
        assertEquals(ExecutionPlanAndSlowSqlAnalyzer.ExplainFormat.ORACLE_XPLAN,
                MyBatisTestingActions.getLastExplainReport(getProject()).format);
    }

    public void testSqlLabBindingValidationWarningsInterleavedBatchConsoleIsolationAndSensitiveReplay() {
        myFixture.addClass("package demo; public class BatchItem { private Long id; private String code; }");
        myFixture.addClass("package demo;\n"
                + "import java.util.List;\n"
                + "import org.apache.ibatis.annotations.*;\n"
                + "@Mapper\n"
                + "public interface BatchLabMapper {\n"
                + "  int insertItems(@Param(\"items\") List<BatchItem> items);\n"
                + "}\n");
        PsiFile xmlFile = myFixture.configureByText("BatchLabMapper.xml",
                "<mapper namespace=\"demo.BatchLabMapper\">\n"
                        + "  <insert id=\"insertItems\">\n"
                        + "    INSERT INTO t_item(id, code) VALUES\n"
                        + "    <foreach collection=\"items\" item=\"it\" separator=\", \">(#{it.id}, <caret>#{it.code})</foreach>\n"
                        + "  </insert>\n"
                        + "</mapper>\n");

        MyBatisSqlLabToolWindowFactory.SqlLabPanel lab = MyBatisSqlLabToolWindowFactory.createPanel(getProject());

        // 1. Tab 1: real intention populates List<BatchItem> default map literal; editing with valid list + malformed line surfaces warning without losing valid bindings
        myFixture.launchAction(myFixture.findSingleIntention("Test / preview parameterized MyBatis SQL (offline)"));
        assertEquals(MyBatisSqlLabToolWindowFactory.TAB_PARAMETERIZED, lab.getSelectedTabIndex());
        assertTrue("Expected List<BatchItem> map literal default: " + lab.getBindingsArea().getText(),
                lab.getBindingsArea().getText().contains("items = [{id: 1, code: 'sample'}]"));

        lab.getBindingsArea().setText("items = [{id: 7, code: 'A, B'}, {id: 8, code: 'C''D'}]\nbad_line_without_equals\n");
        lab.getEvaluatePreviewButton().doClick();
        assertNotNull(lab.getCurrentPreviewResult());
        assertEquals("INSERT INTO t_item(id, code) VALUES (7, 'A, B'), (8, 'C''D')",
                lab.getCurrentPreviewResult().renderedSql);
        assertTrue("Malformed binding line must warn cleanly in Tab 1: " + lab.getCurrentPreviewResult().warnings,
                lab.getCurrentPreviewResult().warnings.stream().anyMatch(w -> w.contains("malformed binding line")));

        // 2. Registered ConsoleFilter single-entry isolation on interleaved batch line (worker-1 batch #2 must NOT mix with worker-2!)
        Filter myBatisFilter = null;
        for (ConsoleFilterProvider provider : ConsoleFilterProvider.FILTER_PROVIDERS.getExtensions()) {
            if (provider instanceof MyBatisLogConsoleFilterProvider) {
                myBatisFilter = provider.getDefaultFilters(getProject())[0];
            }
        }
        assertNotNull(myBatisFilter);
        String[] batchLines = {
                "2026-12-20 12:00:00.001 [worker-1] DEBUG demo.BatchLabMapper.selectA - ==>  Preparing: SELECT id FROM t_a WHERE id = ?\n",
                "2026-12-20 12:00:00.002 [worker-1] DEBUG demo.BatchLabMapper.selectA - ==> Parameters: 10(Long)\n",
                "2026-12-20 12:00:00.003 [worker-2] DEBUG demo.BatchLabMapper.selectB - ==>  Preparing: SELECT id FROM t_b WHERE id = ?\n",
                "2026-12-20 12:00:00.004 [worker-2] DEBUG demo.BatchLabMapper.selectB - ==> Parameters: 20(Long)\n",
                "2026-12-20 12:00:00.005 [worker-1] DEBUG demo.BatchLabMapper.selectA - ==> Parameters: 11(Long)\n"
        };
        int off = 0;
        Filter.Result worker1Batch2Link = null;
        for (int i = 0; i < batchLines.length; i++) {
            off += batchLines[i].length();
            Filter.Result r = myBatisFilter.applyFilter(batchLines[i], off);
            if (i == 4) worker1Batch2Link = r;
        }
        assertNotNull(worker1Batch2Link);
        worker1Batch2Link.getFirstHyperlinkInfo().navigate(getProject());
        assertEquals(MyBatisSqlLabToolWindowFactory.TAB_LOG_TO_SQL, lab.getSelectedTabIndex());
        assertNotNull(lab.getCurrentLogResult());
        assertEquals(1, lab.getCurrentLogResult().entries.size());
        assertEquals("Clicking worker-1 batch #2 must isolate t_a with id=11, never t_b",
                "SELECT id FROM t_a WHERE id = 11", lab.getCurrentLogResult().entries.get(0).executablePreviewSql);

        // 3. Tab 0 Offline Replay Audit & Copy Replay Script with sensitive password binding redacts secrets in UI & clipboard
        lab.getLogInputArea().setText(
                "2026-12-20 12:01:00.001 [http-1] DEBUG demo.AuthMapper.login - ==>  Preparing: SELECT id FROM t_user WHERE username = ? AND password = ?\n"
                        + "2026-12-20 12:01:00.002 [http-1] DEBUG demo.AuthMapper.login - ==> Parameters: bob(String), SecretPass#99(String)\n");
        lab.getConvertLogButton().doClick();
        lab.getOfflineReplayButton().doClick();
        assertNotNull(lab.getCurrentReplayReport());
        assertTrue(lab.getCurrentReplayReport().hasSensitiveData);
        assertTrue(lab.getLogStatusLabel().getText().contains("sensitive data redacted"));
        assertFalse("Replay audit output must redact password", lab.getLogOutputArea().getText().contains("SecretPass#99"));
        assertTrue(lab.getLogOutputArea().getText().contains("'***REDACTED***'"));

        lab.getCopyReplayScriptButton().doClick();
        assertNotNull(lab.getLastCopiedText());
        assertFalse("Copied replay script must redact password", lab.getLastCopiedText().contains("SecretPass#99"));
        assertTrue(lab.getLastCopiedText().contains("'***REDACTED***'"));

        // 4. Tab 2 UI: Analyze Pasted EXPLAIN with PostgreSQL YAML & SQLite QUERY PLAN
        lab.selectTab(MyBatisSqlLabToolWindowFactory.TAB_EXPLAIN);
        lab.getExplainInputArea().setText("- Plan:\n    Node Type: \"Seq Scan\"\n    Relation Name: \"t_item\"\n    Total Cost: 15000.0\n    Plan Rows: 20000\n");
        lab.getAnalyzeExplainButton().doClick();
        assertTrue(lab.getExplainStatusLabel().getText().contains("POSTGRESQL_YAML"));
        assertTrue(lab.getExplainOutputArea().getText().contains("PLAN_FULL_TABLE_SCAN"));
    }

    private static class DelegatingTagPointer implements SmartPsiElementPointer<XmlTag> {
        private final SmartPsiElementPointer<XmlTag> delegate;

        DelegatingTagPointer(@NotNull SmartPsiElementPointer<XmlTag> delegate) {
            this.delegate = delegate;
        }

        @Override public @Nullable XmlTag getElement() { return delegate.getElement(); }
        @Override public @Nullable PsiFile getContainingFile() { return delegate.getContainingFile(); }
        @Override public @NotNull Project getProject() { return delegate.getProject(); }
        @Override public VirtualFile getVirtualFile() { return delegate.getVirtualFile(); }
        @Override public @Nullable Segment getRange() { return delegate.getRange(); }
        @Override public @Nullable Segment getPsiRange() { return delegate.getPsiRange(); }
    }

    private static void layoutRecursively(Container container) {
        container.doLayout();
        for (Component child : container.getComponents()) {
            if (child instanceof Container) {
                layoutRecursively((Container) child);
            }
        }
    }
}
