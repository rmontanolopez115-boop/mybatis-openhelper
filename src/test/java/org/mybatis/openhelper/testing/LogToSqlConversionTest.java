package org.mybatis.openhelper.testing;

import com.intellij.execution.filters.ConsoleFilterProvider;
import com.intellij.execution.filters.Filter;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.psi.PsiFile;
import com.intellij.testFramework.TestActionEvent;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import org.mybatis.openhelper.sql.SqlAnalyzer;

/**
 * IDEA 2021.1 fixture tests for offline MyBatis log-to-SQL conversion,
 * registered {@link MyBatisLogConsoleFilterProvider}, and registered {@link MyBatisTestingActions.ConvertMyBatisLogAction}.
 */
public class LogToSqlConversionTest extends LightJavaCodeInsightFixtureTestCase {

    public void testStandardTrickyParametersEscapingAndComments() {
        String log = "2026-12-20 10:00:01.000 [main] DEBUG demo.UserMapper.findUsers - ==>  Preparing: "
                + "SELECT id, name, '?' AS literal_q /* ? */ FROM t_user WHERE name = ? AND note = ? AND age >= ? AND active = ? AND deleted_at IS ? AND tag = ? -- ?\n"
                + "2026-12-20 10:00:01.005 [main] DEBUG demo.UserMapper.findUsers - ==> Parameters: "
                + "O'Brien(String), hello, (world)(String), 21(Integer), true(Boolean), null, null(String)\n"
                + "2026-12-20 10:00:01.009 [main] DEBUG demo.UserMapper.findUsers - <==      Total: 3\n";

        MyBatisLogConverter.ConversionResult result = MyBatisLogConverter.convert(log);
        assertEquals(1, result.entries.size());
        MyBatisLogConverter.ConvertedEntry entry = result.entries.get(0);

        assertTrue("Expected complete conversion: " + entry.warnings, entry.complete);
        assertTrue("Single SELECT must be readOnlySafe", entry.readOnlySafe);
        assertFalse(entry.multiStatement);
        assertEquals(SqlAnalyzer.StatementKind.SELECT, entry.statementKind);
        assertEquals("demo.UserMapper.findUsers", entry.mapperOrLogger);
        assertEquals(Integer.valueOf(3), entry.reportedRows);
        assertEquals(6, entry.parameters.size());

        String sql = entry.executablePreviewSql;
        assertTrue("String literal '?' must stay untouched: " + sql, sql.contains("'?' AS literal_q"));
        assertTrue("Block comment ? must stay untouched: " + sql, sql.contains("/* ? */"));
        assertTrue("Single quotes must be escaped: " + sql, sql.contains("name = 'O''Brien'"));
        assertTrue("Commas and parens inside value preserved: " + sql, sql.contains("note = 'hello, (world)'"));
        assertTrue("Numeric parameter unquoted: " + sql, sql.contains("age >= 21"));
        assertTrue("Boolean parameter unquoted: " + sql, sql.contains("active = TRUE"));
        assertTrue("SQL null unquoted: " + sql, sql.contains("deleted_at IS NULL"));
        assertTrue("String 'null' quoted: " + sql, sql.contains("tag = 'null'"));
        assertTrue("Line comment ? must stay untouched: " + sql, sql.contains("-- ?"));
        assertTrue("Formatted report must state preview-only mode", entry.formatReport().contains("OFFLINE PREVIEW ONLY"));
    }

    public void testMultilineSqlInterleavedThreadsAndZeroParams() {
        String log = "2026-12-20 10:01:00.001 [http-1] DEBUG demo.OrderMapper.findById - ==>  Preparing: SELECT id, total\n"
                + "  FROM t_order\n"
                + "  WHERE id = ?\n"
                + "2026-12-20 10:01:00.002 [http-2] DEBUG demo.UserMapper.countAll - ==>  Preparing: SELECT COUNT(*) FROM t_user\n"
                + "2026-12-20 10:01:00.003 [http-2] DEBUG demo.UserMapper.countAll - ==> Parameters: \n"
                + "2026-12-20 10:01:00.004 [http-1] DEBUG demo.OrderMapper.findById - ==> Parameters: 99(Long)\n";

        MyBatisLogConverter.ConversionResult result = MyBatisLogConverter.convert(log);
        assertEquals(2, result.entries.size());

        MyBatisLogConverter.ConvertedEntry first = result.entries.get(0);
        assertTrue(first.complete);
        assertEquals("SELECT id, total FROM t_order WHERE id = 99", first.executablePreviewSql);

        MyBatisLogConverter.ConvertedEntry second = result.entries.get(1);
        assertTrue(second.complete);
        assertTrue(second.parameters.isEmpty());
        assertEquals("SELECT COUNT(*) FROM t_user", second.executablePreviewSql);
    }

    public void testNegativeCasesMismatchWriteGuardInjectionAndCredentials() {
        // 1. Placeholder count mismatch + malformed numeric injection + credential warning
        String tricky = "jdbc:mysql://localhost/db password=secret\n"
                + "==>  Preparing: UPDATE t_user SET age = ?, name = ? WHERE id = ?\n"
                + "==> Parameters: 1 OR 1=1(Integer), Alice(String)\n";
        MyBatisLogConverter.ConversionResult res = MyBatisLogConverter.convert(tricky);
        assertEquals(1, res.entries.size());
        assertFalse("Credential marker must emit global warning", res.globalWarnings.isEmpty());

        MyBatisLogConverter.ConvertedEntry e = res.entries.get(0);
        assertFalse("Mismatch must mark complete=false", e.complete);
        assertFalse("UPDATE must never be readOnlySafe", e.readOnlySafe);
        assertEquals(SqlAnalyzer.StatementKind.UPDATE, e.statementKind);
        assertTrue("Malformed numeric injection must be quoted safely: " + e.executablePreviewSql,
                e.executablePreviewSql.contains("age = '1 OR 1=1'"));
        assertTrue("Unmatched third '?' must remain intact: " + e.executablePreviewSql,
                e.executablePreviewSql.contains("WHERE id = ?"));
        assertTrue("Expected count mismatch warning: " + e.warnings,
                e.warnings.stream().anyMatch(w -> w.contains("does not match")));

        // 2. Multi-statement SQL must be rejected from readOnlySafe
        String multi = "==>  Preparing: SELECT 1; DROP TABLE t_user\n==> Parameters: \n";
        MyBatisLogConverter.ConversionResult multiRes = MyBatisLogConverter.convert(multi);
        assertEquals(1, multiRes.entries.size());
        assertTrue(multiRes.entries.get(0).multiStatement);
        assertFalse(multiRes.entries.get(0).readOnlySafe);

        // 3. Empty input fails gracefully
        MyBatisLogConverter.ConversionResult empty = MyBatisLogConverter.convert("   ");
        assertTrue(empty.isEmpty());
        assertFalse(empty.globalWarnings.isEmpty());
    }

    public void testRegisteredConsoleFilterAndEditorAction() {
        // Verify ConsoleFilterProvider extension point registration
        boolean providerRegistered = false;
        Filter myBatisFilter = null;
        for (ConsoleFilterProvider provider : ConsoleFilterProvider.FILTER_PROVIDERS.getExtensions()) {
            if (provider instanceof MyBatisLogConsoleFilterProvider) {
                providerRegistered = true;
                Filter[] filters = provider.getDefaultFilters(getProject());
                assertEquals(1, filters.length);
                myBatisFilter = filters[0];
            }
        }
        assertTrue("MyBatisLogConsoleFilterProvider must be registered in plugin.xml", providerRegistered);
        assertNotNull(myBatisFilter);

        String line1 = "2026-12-20 11:00:00 [main] DEBUG demo.UserMapper.findById - ==>  Preparing: SELECT id FROM t_user WHERE id = ?\n";
        String line2 = "2026-12-20 11:00:00 [main] DEBUG demo.UserMapper.findById - ==> Parameters: 42(Long)\n";
        assertNull(myBatisFilter.applyFilter(line1, line1.length()));
        Filter.Result filterResult = myBatisFilter.applyFilter(line2, line1.length() + line2.length());
        assertNotNull("Parameters line must produce clickable hyperlink", filterResult);
        assertNotNull(filterResult.getFirstHyperlinkInfo());
        filterResult.getFirstHyperlinkInfo().navigate(getProject());

        MyBatisLogConverter.ConversionResult fromConsole = MyBatisLogConsoleFilterProvider.getLastConversion(getProject());
        assertNotNull(fromConsole);
        assertEquals(1, fromConsole.entries.size());
        assertEquals("SELECT id FROM t_user WHERE id = 42", fromConsole.entries.get(0).executablePreviewSql);

        // Verify registered ConvertMyBatisLogAction on an editor file
        AnAction action = ActionManager.getInstance().getAction("org.mybatis.openhelper.testing.ConvertMyBatisLog");
        assertNotNull("ConvertMyBatisLogAction must be registered", action);

        PsiFile logFile = myFixture.configureByText("mybatis.log",
                "==>  Preparing: SELECT name FROM t_user WHERE status = ?\n"
                        + "==> Parameters: ACTIVE(String)\n");
        myFixture.openFileInEditor(logFile.getVirtualFile());
        TestActionEvent event = new TestActionEvent(action);
        action.update(event);
        assertTrue(event.getPresentation().isEnabledAndVisible());
        action.actionPerformed(event);

        MyBatisLogConverter.ConversionResult fromAction = MyBatisLogConsoleFilterProvider.getLastConversion(getProject());
        assertNotNull(fromAction);
        assertEquals("SELECT name FROM t_user WHERE status = 'ACTIVE'",
                fromAction.entries.get(0).executablePreviewSql);
    }

    public void testComplexMultiThreadedPairingBatchMultilineParamsAndOfflineReplay() {
        myFixture.addFileToProject("schema.sql",
                "CREATE TABLE t_order (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  note VARCHAR(255),\n"
                        + "  status VARCHAR(32)\n"
                        + ");\n");
        myFixture.addFileToProject("demo/OrderMapper.xml",
                "<mapper namespace=\"demo.OrderMapper\">\n"
                        + "  <select id=\"findOrders\" resultType=\"long\">SELECT * FROM t_order WHERE status = #{status}</select>\n"
                        + "</mapper>\n");

        // 1. Spring Boot 3 with app + thread + trace brackets, Log4j2 [thread] after level, abbreviated logger,
        //    interleaved Total attribution, orphan Parameters on another thread (must NOT steal!),
        //    batch repeated Parameters, and multi-line String parameter value.
        String complexLog = ""
                // Spring Boot 3 with [app] [thread] [trace,span]
                + "2026-12-20T10:05:00.001+08:00 DEBUG 1001 --- [order-svc] [http-nio-8080-exec-1] [abc123,def456] com.example.demo.OrderMapper.findOrders : ==>  Preparing: SELECT * FROM t_order WHERE status = ?\n"
                // Log4j2 format: LEVEL [thread] logger
                + "2026-12-20 10:05:00.002 DEBUG [pool-2-thread-7] demo.OrderMapper.insertNote - ==>  Preparing: INSERT INTO t_order(id, note) VALUES (?, ?)\n"
                // Orphan Parameters on [http-nio-8080-exec-9]: MUST NOT steal exec-1's or pool-2's Preparing!
                + "2026-12-20T10:05:00.003+08:00 DEBUG 1001 --- [order-svc] [http-nio-8080-exec-9] [zzz999,yyy888] com.example.demo.OrderMapper.findOrders : ==> Parameters: STALE(String)\n"
                // Matching Parameters for exec-1 with abbreviated logger c.e.d.OrderMapper.findOrders
                + "2026-12-20T10:05:00.004+08:00 DEBUG 1001 --- [order-svc] [http-nio-8080-exec-1] [abc123,def456] c.e.d.OrderMapper.findOrders : ==> Parameters: OPEN(String)\n"
                // Multi-line parameter value for pool-2-thread-7 (row 1)
                + "2026-12-20 10:05:00.005 DEBUG [pool-2-thread-7] demo.OrderMapper.insertNote - ==> Parameters: 10(Long), first line\n"
                + "second line(String)\n"
                // Batch repeated Parameters for pool-2-thread-7 (row 2 reusing same Preparing!)
                + "2026-12-20 10:05:00.006 DEBUG [pool-2-thread-7] demo.OrderMapper.insertNote - ==> Parameters: 11(Long), second row(String)\n"
                // Interleaved Totals: pool-2 finishes first, exec-1 finishes second -> must NOT cross-attribute!
                + "2026-12-20 10:05:00.007 DEBUG [pool-2-thread-7] demo.OrderMapper.insertNote - <==    Updates: 2\n"
                + "2026-12-20T10:05:00.008+08:00 DEBUG 1001 --- [order-svc] [http-nio-8080-exec-1] [abc123,def456] c.e.d.OrderMapper.findOrders : <==      Total: 42\n";

        MyBatisLogConverter.ConversionResult conv = MyBatisLogConverter.convert(complexLog);
        assertEquals("Expected 3 converted entries (1 select + 2 batch inserts)", 3, conv.entries.size());
        assertTrue("Orphan Parameters on exec-9 must emit warning without stealing: " + conv.globalWarnings,
                conv.globalWarnings.stream().anyMatch(w -> w.contains("http-nio-8080-exec-9")));

        MyBatisLogConverter.ConvertedEntry q1 = conv.entries.get(0);
        assertTrue("exec-1 query must pair cleanly with abbreviated logger", q1.complete && q1.readOnlySafe);
        assertEquals("http-nio-8080-exec-1", q1.threadName);
        assertEquals("SELECT * FROM t_order WHERE status = 'OPEN'", q1.executablePreviewSql);
        assertEquals("Interleaved Total: 42 must be attributed to exec-1", Integer.valueOf(42), q1.reportedRows);

        MyBatisLogConverter.ConvertedEntry ins1 = conv.entries.get(1);
        assertTrue("Multi-line parameter insert must be complete", ins1.complete);
        assertFalse("INSERT must fail readOnlySafe", ins1.readOnlySafe);
        assertEquals("pool-2-thread-7", ins1.threadName);
        assertEquals("INSERT INTO t_order(id, note) VALUES (10, 'first line\nsecond line')", ins1.executablePreviewSql);
        assertEquals(Integer.valueOf(2), ins1.reportedRows);

        MyBatisLogConverter.ConvertedEntry ins2 = conv.entries.get(2);
        assertTrue("Batch repeated Parameters must clone Preparing cleanly", ins2.complete && ins2.batchRepeated);
        assertEquals("INSERT INTO t_order(id, note) VALUES (11, 'second row')", ins2.executablePreviewSql);

        // 2. Reliable offline replay audit & safe read-only replay script (zero DB execution!)
        MyBatisLogConverter.OfflineReplayReport replay = MyBatisLogConverter.buildOfflineReplay(getProject(), conv);
        assertFalse("Offline replay must NEVER execute against a database", replay.executedAgainstDatabase);
        assertEquals(3, replay.steps.size());
        assertEquals(1, replay.readyCount);
        assertEquals(2, replay.blockedCount);
        assertEquals(0, replay.incompleteCount);

        MyBatisLogConverter.ReplayStep s1 = replay.steps.get(0);
        assertEquals(MyBatisLogConverter.ReplayEligibility.READY_READ_ONLY, s1.eligibility);
        assertNotNull("Offline replay should attach offline slow-SQL diagnosis", s1.offlineDiagnosis);
        assertTrue("Offline diagnosis should catch SELECT *",
                s1.offlineDiagnosis.findings.stream()
                        .anyMatch(f -> f.code == ExecutionPlanAndSlowSqlAnalyzer.RuleCode.SELECT_STAR));

        MyBatisLogConverter.ReplayStep s2 = replay.steps.get(1);
        assertEquals(MyBatisLogConverter.ReplayEligibility.BLOCKED_WRITE_OR_DDL, s2.eligibility);
        assertNotNull(s2.blockedReason);

        String script = replay.buildSafeReplayScript();
        assertTrue("Safe replay script must include ready SELECT", script.contains("SELECT *"));
        assertTrue("Safe replay script must guard/comment out INSERT writes",
                script.contains("-- [GUARDED:") && script.contains("-- INSERT INTO t_order"));
    }

    public void testInterleavedBatchThreadIsolationSpanChangeParentheticalStringsAndSensitiveRedaction() {
        // 1. Interleaved concurrent batch across worker-1 and worker-2 + orphan on worker-3
        //    + worker-1 starting a new Preparing (must clear worker-1's old batch template WITHOUT breaking worker-2!)
        //    + Spring Boot 3 Micrometer span change on the same thread + parenthetical capitalized string & custom enum
        String log = ""
                + "2026-12-20 11:00:00.001 [worker-1] DEBUG demo.AlphaMapper.insertRow - ==>  Preparing: INSERT INTO t_alpha(id, label) VALUES (?, ?)\n"
                + "2026-12-20 11:00:00.002 [worker-2] DEBUG demo.BetaMapper.findByOrg - ==>  Preparing: SELECT id FROM t_beta WHERE org = ? AND state = ?\n"
                + "2026-12-20 11:00:00.003 [worker-1] DEBUG demo.AlphaMapper.insertRow - ==> Parameters: 1(Long), a1(String)\n"
                + "2026-12-20 11:00:00.004 [worker-2] DEBUG demo.BetaMapper.findByOrg - ==> Parameters: Acme (US), Inc.(String), ACTIVE(OrderStatus)\n"
                + "2026-12-20 11:00:00.005 [worker-1] DEBUG demo.AlphaMapper.insertRow - ==> Parameters: 2(Long), a2(String)\n"
                + "2026-12-20 11:00:00.006 [worker-3] DEBUG demo.BetaMapper.findByOrg - ==> Parameters: Rogue(String), CLOSED(OrderStatus)\n"
                + "2026-12-20 11:00:00.007 [worker-1] DEBUG demo.AlphaMapper.findOne - ==>  Preparing: SELECT id FROM t_alpha WHERE id = ?\n"
                + "2026-12-20 11:00:00.008 [worker-1] DEBUG demo.AlphaMapper.insertRow - ==> Parameters: 3(Long), stale_batch(String)\n"
                + "2026-12-20 11:00:00.009 [worker-1] DEBUG demo.AlphaMapper.findOne - ==> Parameters: 99(Long)\n"
                + "2026-12-20 11:00:00.010 [worker-2] DEBUG demo.BetaMapper.findByOrg - ==> Parameters: Globex (EU), Ltd.(String), PENDING(OrderStatus)\n"
                + "2026-12-20T11:00:00.011+08:00 DEBUG 3001 --- [svc] [http-nio-8080-exec-4] [traceA,span1] demo.AuthMapper.checkLogin : ==>  Preparing: SELECT id FROM t_user WHERE username = ? AND password = ?\n"
                + "2026-12-20T11:00:00.012+08:00 DEBUG 3001 --- [svc] [http-nio-8080-exec-4] [traceA,span2] demo.AuthMapper.checkLogin : ==> Parameters: alice(String), TopSecret!99(String)\n"
                + "2026-12-20 11:00:00.013 [worker-5] DEBUG demo.TokenMapper.save - ==>  Preparing: INSERT INTO t_token(owner, api_key, note) VALUES (?, ?, ?)\n"
                + "2026-12-20 11:00:00.014 [worker-5] DEBUG demo.TokenMapper.save - ==> Parameters: bob(String), sk_live_secret_12345(String), Bearer eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.abcdef1234(String)\n";

        MyBatisLogConverter.ConversionResult res = MyBatisLogConverter.convert(log);
        // Expected entries:
        // 0: worker-1 insertRow (1, a1)
        // 1: worker-2 findByOrg (Acme (US), Inc., ACTIVE)
        // 2: worker-1 insertRow batch (2, a2)
        // 3: worker-1 findOne (99)
        // 4: worker-2 findByOrg batch (Globex (EU), Ltd., PENDING)
        // 5: exec-4 AuthMapper.checkLogin (alice, TopSecret!99) - same thread across span1->span2!
        // 6: worker-5 TokenMapper.save
        assertEquals("Unexpected entry count: " + res.formatAll(), 7, res.entries.size());

        // Orphan worker-3 and stale worker-1 batch after new Preparing must both warn without cross-thread/stale mismatch
        assertTrue("Orphan worker-3 Parameters must warn: " + res.globalWarnings,
                res.globalWarnings.stream().anyMatch(w -> w.contains("worker-3")));
        assertTrue("Stale worker-1 batch after new Preparing must NOT reuse old template: " + res.globalWarnings,
                res.globalWarnings.stream().anyMatch(w -> w.contains("worker-1")));

        // Parenthetical capitalized '(US)' and custom enum 'OrderStatus' parsed cleanly
        MyBatisLogConverter.ConvertedEntry beta1 = res.entries.get(1);
        assertTrue("Acme (US), Inc. + ACTIVE(OrderStatus) must parse cleanly: " + beta1.warnings, beta1.complete);
        assertEquals("SELECT id FROM t_beta WHERE org = 'Acme (US), Inc.' AND state = 'ACTIVE'",
                beta1.executablePreviewSql);

        // worker-2 batch template survived worker-1's new Preparing!
        MyBatisLogConverter.ConvertedEntry beta2 = res.entries.get(4);
        assertTrue("worker-2 batch row must survive worker-1's new Preparing", beta2.complete && beta2.batchRepeated);
        assertEquals("SELECT id FROM t_beta WHERE org = 'Globex (EU), Ltd.' AND state = 'PENDING'",
                beta2.executablePreviewSql);

        // Same-thread span change paired cleanly AND detected sensitive password column
        MyBatisLogConverter.ConvertedEntry auth = res.entries.get(5);
        assertTrue("Same-thread Micrometer span change must pair cleanly", auth.complete && auth.readOnlySafe);
        assertTrue("Password column binding must flag sensitiveDataDetected", auth.sensitiveDataDetected);
        assertTrue("Sensitive param #2 must be recorded", auth.sensitiveParameterIndices.contains(2));
        assertFalse("Non-sensitive param #1 (username) must NOT be redacted", auth.sensitiveParameterIndices.contains(1));
        assertTrue("Redacted SQL must preserve username and mask password: " + auth.buildRedactedSql(),
                auth.buildRedactedSql().contains("username = 'alice'")
                        && auth.buildRedactedSql().contains("password = '***REDACTED***'")
                        && !auth.buildRedactedSql().contains("TopSecret!99"));

        // INSERT positional sensitive column (api_key) + Bearer/JWT value detection
        MyBatisLogConverter.ConvertedEntry tok = res.entries.get(6);
        assertTrue("INSERT api_key + Bearer/JWT must flag sensitiveDataDetected", tok.sensitiveDataDetected);
        assertTrue("Expected params #2 and #3 marked sensitive: " + tok.sensitiveParameterIndices,
                tok.sensitiveParameterIndices.contains(2) && tok.sensitiveParameterIndices.contains(3));
        assertFalse(tok.buildRedactedSql().contains("sk_live_secret_12345"));
        assertFalse(tok.buildRedactedSql().contains("eyJhbGciOiJIUzI1NiJ9"));
        assertTrue(tok.buildRedactedSql().contains("'bob'"));

        // Offline replay automatically redacts sensitive literals by default and never executes DB queries
        MyBatisLogConverter.OfflineReplayReport replay = MyBatisLogConverter.buildOfflineReplay(getProject(), res);
        assertFalse(replay.executedAgainstDatabase);
        assertTrue(replay.hasSensitiveData);
        String safeScript = replay.buildSafeReplayScript();
        assertFalse("Default safe replay script must redact password literal", safeScript.contains("TopSecret!99"));
        assertFalse("Default safe replay script must redact api_key literal", safeScript.contains("sk_live_secret_12345"));
        assertTrue("Safe replay script must contain redaction marker", safeScript.contains("'***REDACTED***'"));
        assertTrue("Safe replay script must warn about sensitive data", safeScript.contains("Sensitive parameter/credential data detected"));
        String auditReport = replay.formatReport();
        assertFalse("Audit report must also redact sensitive values", auditReport.contains("TopSecret!99"));
        assertTrue(auditReport.contains("[SENSITIVE_REDACTED]"));
    }

    public void testBackslashEscapeThreadIdentityIsolationAndSensitiveRedactionBoundaries() {
        // 1. Backslash escaping boundary: trailing backslash and MySQL-style backslash-quote injection stay inside the literal
        String backslashLog = ""
                + "2026-12-20 13:00:00.001 [main] DEBUG demo.FileMapper.find - ==>  Preparing: SELECT id FROM t_file WHERE path = ? AND name = ?\n"
                + "2026-12-20 13:00:00.002 [main] DEBUG demo.FileMapper.find - ==> Parameters: C:\\(String), C:\\' OR 1=1 --(String)\n";
        MyBatisLogConverter.ConversionResult backslashRes = MyBatisLogConverter.convert(backslashLog);
        assertEquals(1, backslashRes.entries.size());
        MyBatisLogConverter.ConvertedEntry bs = backslashRes.entries.get(0);
        assertTrue("Backslash values must stay complete: " + bs.warnings, bs.complete);
        assertTrue("Backslash values must remain a closed safe SELECT: " + bs.warnings, bs.readOnlySafe);
        assertTrue("Trailing backslash literal must be doubled: " + bs.executablePreviewSql,
                bs.executablePreviewSql.contains("path = 'C:\\\\'"));
        assertTrue("Backslash-quote must stay escaped inside the literal: " + bs.executablePreviewSql,
                bs.executablePreviewSql.contains("name = 'C:\\\\'' OR 1=1 --'"));
        assertTrue("No unclosed literal warning expected: " + bs.warnings,
                bs.warnings.stream().noneMatch(w -> w.contains("unclosed")));

        // 2. Spring Boot 3 app bracket containing 'exec' must never shadow the real per-thread identity
        String threadLog = ""
                + "2026-12-20T13:10:00.001+08:00 DEBUG 1001 --- [exec-svc] [worker-1] [traceA,span1] demo.JobMapper.run : ==>  Preparing: SELECT id FROM t_job WHERE a = ? AND b = ?\n"
                + "2026-12-20T13:10:00.002+08:00 DEBUG 1001 --- [exec-svc] [worker-2] [traceB,span2] demo.JobMapper.run : ==> Parameters: 1(Long), 2(Long)\n"
                + "2026-12-20T13:10:00.003+08:00 DEBUG 1001 --- [exec-svc] [worker-1] [traceA,span1] demo.JobMapper.run : ==> Parameters: 10(Long), 20(Long)\n";
        MyBatisLogConverter.ConversionResult threadRes = MyBatisLogConverter.convert(threadLog);
        assertEquals("worker-2 parameters must not be paired as a second batch for worker-1",
                1, threadRes.entries.size());
        MyBatisLogConverter.ConvertedEntry worker1 = threadRes.entries.get(0);
        assertEquals("worker-1", worker1.threadName);
        assertFalse("Must be a real pairing, not a batch replay", worker1.batchRepeated);
        assertEquals("SELECT id FROM t_job WHERE a = 10 AND b = 20", worker1.executablePreviewSql);
        assertTrue("Orphaned worker-2 parameters must warn: " + threadRes.globalWarnings,
                threadRes.globalWarnings.stream().anyMatch(w -> w.contains("worker-2")));

        // 3. Sensitive warning sanitization + redacted default reports/clean copy
        String sensitiveLog = ""
                + "2026-12-20 13:20:00.001 [main] DEBUG demo.AuthMapper.update - ==>  Preparing: UPDATE t_user SET access_token = ? WHERE id = ?\n"
                + "2026-12-20 13:20:00.002 [main] DEBUG demo.AuthMapper.update - ==> Parameters: abc123secret(Long), 7(Long)\n";
        MyBatisLogConverter.ConversionResult sensitiveRes = MyBatisLogConverter.convert(sensitiveLog);
        MyBatisLogConverter.ConvertedEntry tokenEntry = sensitiveRes.entries.get(0);
        assertTrue(tokenEntry.sensitiveDataDetected);
        assertTrue(tokenEntry.warnings.stream().noneMatch(w -> w.contains("abc123secret")));
        assertTrue("Redacted warning must preserve context with marker: " + tokenEntry.warnings,
                tokenEntry.warnings.stream().anyMatch(w -> w.contains("***REDACTED***")));
        assertFalse(tokenEntry.formatReport().contains("abc123secret"));
        assertTrue(tokenEntry.formatReport().contains("'***REDACTED***'"));
        assertFalse(sensitiveRes.formatAll().contains("abc123secret"));
        assertFalse(sensitiveRes.formatCleanSql().contains("abc123secret"));
        assertTrue(sensitiveRes.formatCleanSql().contains("'***REDACTED***'"));

        // 4. Sensitive select alias is tracked and redacted
        String aliasLog = ""
                + "2026-12-20 13:21:00.001 [main] DEBUG demo.AuthMapper.findAlias - ==>  Preparing: SELECT u.password AS pwd_alias FROM t_user u WHERE pwd_alias = ?\n"
                + "2026-12-20 13:21:00.002 [main] DEBUG demo.AuthMapper.findAlias - ==> Parameters: SuperSecretAlias(String)\n";
        MyBatisLogConverter.ConvertedEntry aliasEntry =
                MyBatisLogConverter.convert(aliasLog).entries.get(0);
        assertTrue("Sensitive select alias must be detected", aliasEntry.sensitiveDataDetected);
        assertTrue(aliasEntry.sensitiveParameterIndices.contains(1));
        assertFalse(aliasEntry.buildRedactedSql().contains("SuperSecretAlias"));
        assertTrue(aliasEntry.buildRedactedSql().contains("pwd_alias = '***REDACTED***'"));
    }

    public void testNonSpringBootBracketThreadIsolationAndShortSensitiveValueRedaction() {
        // 1. Same logical thread with MDC requestId changing between Preparing and Parameters must still pair
        String mdcChangeLog = ""
                + "[worker-1] [req-1] DEBUG demo.JobMapper.run - ==>  Preparing: SELECT id FROM t_job WHERE id = ?\n"
                + "[worker-1] [req-2] DEBUG demo.JobMapper.run - ==> Parameters: 42(Long)\n";
        MyBatisLogConverter.ConversionResult mdcChangeRes = MyBatisLogConverter.convert(mdcChangeLog);
        assertEquals(1, mdcChangeRes.entries.size());
        MyBatisLogConverter.ConvertedEntry mdcEntry = mdcChangeRes.entries.get(0);
        assertTrue("Same-thread MDC change must pair cleanly: " + mdcEntry.warnings, mdcEntry.complete);
        assertEquals("worker-1", mdcEntry.threadName);
        assertEquals("SELECT id FROM t_job WHERE id = 42", mdcEntry.executablePreviewSql);

        // 2. Different threads sharing the same MDC value must never steal each other's Preparing
        String sharedMdcLog = ""
                + "[worker-1] [shared-req] DEBUG demo.JobMapper.run - ==>  Preparing: SELECT id FROM t_job WHERE id = ?\n"
                + "[worker-2] [shared-req] DEBUG demo.JobMapper.run - ==> Parameters: 99(Long)\n"
                + "[worker-1] [shared-req] DEBUG demo.JobMapper.run - ==> Parameters: 10(Long)\n";
        MyBatisLogConverter.ConversionResult sharedMdcRes = MyBatisLogConverter.convert(sharedMdcLog);
        assertEquals("worker-2 parameters must not pair with worker-1 Preparing", 1, sharedMdcRes.entries.size());
        MyBatisLogConverter.ConvertedEntry sharedEntry = sharedMdcRes.entries.get(0);
        assertEquals("worker-1", sharedEntry.threadName);
        assertFalse(sharedEntry.batchRepeated);
        assertEquals("SELECT id FROM t_job WHERE id = 10", sharedEntry.executablePreviewSql);
        assertTrue("Orphaned worker-2 parameters must warn: " + sharedMdcRes.globalWarnings,
                sharedMdcRes.globalWarnings.stream().anyMatch(w -> w.contains("worker-2")));

        // 3. Short sensitive values (1-2 chars) must also be redacted in warnings and reports
        String shortSensitiveLog = ""
                + "2026-12-20 13:30:00.001 [main] DEBUG demo.AuthMapper.update - ==>  Preparing: UPDATE t_user SET password = ? WHERE id = ?\n"
                + "2026-12-20 13:30:00.002 [main] DEBUG demo.AuthMapper.update - ==> Parameters: ab(Long), 7(Long)\n";
        MyBatisLogConverter.ConversionResult shortRes = MyBatisLogConverter.convert(shortSensitiveLog);
        MyBatisLogConverter.ConvertedEntry shortEntry = shortRes.entries.get(0);
        assertTrue(shortEntry.sensitiveDataDetected);
        assertTrue(shortEntry.sensitiveParameterIndices.contains(1));
        assertTrue("Short sensitive warning value must be redacted: " + shortEntry.warnings,
                shortEntry.warnings.stream().noneMatch(w -> w.contains("'ab'")));
        assertTrue("Redacted short-warning marker must remain: " + shortEntry.warnings,
                shortEntry.warnings.stream().anyMatch(w -> w.contains("'***REDACTED***'")));
        assertFalse(shortEntry.formatReport().contains("'ab'"));
        assertTrue(shortEntry.formatReport().contains("'***REDACTED***'"));
        assertFalse(shortRes.formatAll().contains("'ab'"));
        assertFalse(shortRes.formatCleanSql().contains("'ab'"));

        String shortStringLog = ""
                + "2026-12-20 13:31:00.001 [main] DEBUG demo.AuthMapper.update - ==>  Preparing: UPDATE t_user SET password = ? WHERE id = ?\n"
                + "2026-12-20 13:31:00.002 [main] DEBUG demo.AuthMapper.update - ==> Parameters: 12(String), 7(Long)\n";
        MyBatisLogConverter.ConversionResult shortStringRes = MyBatisLogConverter.convert(shortStringLog);
        MyBatisLogConverter.ConvertedEntry shortStringEntry = shortStringRes.entries.get(0);
        assertTrue(shortStringEntry.sensitiveDataDetected);
        assertFalse(shortStringEntry.formatReport().contains("'12'"));
        assertTrue(shortStringEntry.formatReport().contains("'***REDACTED***'"));
        assertFalse(shortStringRes.formatCleanSql().contains("'12'"));
    }
}
