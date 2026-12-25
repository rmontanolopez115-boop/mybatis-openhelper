package org.mybatis.openhelper.db;

import com.intellij.openapi.Disposable;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.project.DumbServiceImpl;
import com.intellij.openapi.project.IndexNotReadyException;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.testFramework.PlatformTestUtil;
import com.intellij.testFramework.fixtures.LightJavaCodeInsightFixtureTestCase;
import com.intellij.ui.content.Content;
import com.intellij.ui.content.ContentFactory;
import com.intellij.ui.content.ContentManager;
import org.mybatis.openhelper.db.MyBatisSchemaToolWindowFactory.SchemaToolWindowPanel;
import org.mybatis.openhelper.db.MyBatisSchemaToolWindowFactory.SchemaTreeController;

import javax.swing.*;
import javax.swing.event.TreeModelEvent;
import javax.swing.event.TreeModelListener;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeModel;
import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Tests smart-mode automatic recovery, lifecycle/disposal safety, deduplication,
 * cancellation handling, and bounded retry guarantees for {@link MyBatisSchemaToolWindowFactory}.
 */
public class MyBatisSchemaToolWindowRecoveryTest extends LightJavaCodeInsightFixtureTestCase {

    @Override
    protected void tearDown() throws Exception {
        try {
            DumbServiceImpl dumbService = DumbServiceImpl.getInstance(getProject());
            if (dumbService.isDumb()) {
                dumbService.setDumb(false);
            }
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
            DataSourceRegistry.getInstance(getProject()).clearAllCustomAndMockDataSources();
        } finally {
            super.tearDown();
        }
    }

    public void testRestoredPanelInDumbModeAutoRecoversWhenSmart() {
        myFixture.addFileToProject("db/orders.sql",
                "CREATE TABLE t_orders (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  order_no VARCHAR(64) NOT NULL\n"
                        + ");\n");

        DumbServiceImpl dumbService = DumbServiceImpl.getInstance(getProject());
        dumbService.setDumb(true);
        SchemaToolWindowPanel panel;
        try {
            panel = MyBatisSchemaToolWindowFactory.createPanel(getProject(), getTestRootDisposable());
            assertSingleChildText(panel.getRootNode(), MyBatisSchemaToolWindowFactory.INDEXING_MESSAGE);
            assertTrue("Panel opened in dumb mode must await smart-mode recovery", panel.isAwaitingSmartRefresh());
            assertTrue("Panel opened in dumb mode must schedule one smart-mode refresh", panel.isSmartRefreshScheduled());

            AtomicInteger reloadEventsWhileDumb = new AtomicInteger();
            panel.getTreeModel().addTreeModelListener(countingListener(reloadEventsWhileDumb));

            // Pumping EDT while still dumb must NOT spin or mutate tree repeatedly
            for (int i = 0; i < 5; i++) {
                PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
            }
            assertEquals("Must not spin or reload tree while still in dumb mode", 0, reloadEventsWhileDumb.get());
            assertSingleChildText(panel.getRootNode(), MyBatisSchemaToolWindowFactory.INDEXING_MESSAGE);
        } finally {
            dumbService.setDumb(false);
        }

        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();

        assertFalse("Pending smart refresh flag must clear after recovery", panel.isAwaitingSmartRefresh());
        assertFalse("Scheduled smart refresh flag must clear after recovery", panel.isSmartRefreshScheduled());
        assertTrue("Schema tree must automatically load t_orders once indexing finishes",
                containsTable(panel.getRootNode(), "t_orders"));
    }

    public void testCreateToolWindowContentAutoRecoversAndBindsDisposalToContent() {
        myFixture.addFileToProject("db/customers.sql",
                "CREATE TABLE t_customers (\n"
                        + "  id BIGINT PRIMARY KEY,\n"
                        + "  name VARCHAR(64) NOT NULL\n"
                        + ");\n");

        MyBatisSchemaToolWindowFactory factory = new MyBatisSchemaToolWindowFactory();
        DumbServiceImpl dumbService = DumbServiceImpl.getInstance(getProject());

        ContentFactory contentFactory = ApplicationManager.getApplication().getService(ContentFactory.class);
        assertNotNull(contentFactory);

        // Case 1: Content remains alive through dumb -> smart and auto-recovers
        ContentManager liveContentManager = contentFactory.createContentManager(false, getProject());
        Disposer.register(getTestRootDisposable(), liveContentManager);
        ToolWindow liveToolWindow = proxyToolWindow(liveContentManager);

        dumbService.setDumb(true);
        SchemaToolWindowPanel livePanel;
        try {
            factory.createToolWindowContent(getProject(), liveToolWindow);
            Content content = liveContentManager.getContent(0);
            assertNotNull("Factory must register tool window Content", content);
            assertTrue(content.getComponent() instanceof SchemaToolWindowPanel);
            livePanel = (SchemaToolWindowPanel) content.getComponent();
            assertSingleChildText(livePanel.getRootNode(), MyBatisSchemaToolWindowFactory.INDEXING_MESSAGE);
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
        } finally {
            dumbService.setDumb(false);
        }

        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
        assertTrue("Restored tool window content must auto-recover t_customers after smart mode",
                containsTable(livePanel.getRootNode(), "t_customers"));

        // Case 2: Content is disposed before smart mode arrives -> no post-disposal reload
        ContentManager closingContentManager = contentFactory.createContentManager(false, getProject());
        Disposer.register(getTestRootDisposable(), closingContentManager);
        ToolWindow closingToolWindow = proxyToolWindow(closingContentManager);

        dumbService.setDumb(true);
        SchemaToolWindowPanel disposedPanel;
        AtomicInteger reloadsAfterDispose = new AtomicInteger();
        try {
            factory.createToolWindowContent(getProject(), closingToolWindow);
            Content content = closingContentManager.getContent(0);
            assertNotNull(content);
            disposedPanel = (SchemaToolWindowPanel) content.getComponent();
            assertSingleChildText(disposedPanel.getRootNode(), MyBatisSchemaToolWindowFactory.INDEXING_MESSAGE);
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();

            disposedPanel.getTreeModel().addTreeModelListener(countingListener(reloadsAfterDispose));
            closingContentManager.removeContent(content, true);
        } finally {
            dumbService.setDumb(false);
        }

        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
        assertEquals("Disposed Content must not mutate tree after smart mode", 0, reloadsAfterDispose.get());
        assertSingleChildText(disposedPanel.getRootNode(), MyBatisSchemaToolWindowFactory.INDEXING_MESSAGE);
    }

    public void testSmartModeOpenDoesNotScheduleSmartRefresh() {
        myFixture.addFileToProject("db/smart_ready.sql",
                "CREATE TABLE t_smart_ready (id BIGINT PRIMARY KEY);\n");

        DefaultMutableTreeNode root = new DefaultMutableTreeNode("Offline Data Sources");
        DefaultTreeModel model = new DefaultTreeModel(root);
        AtomicInteger scheduleCount = new AtomicInteger();
        AtomicInteger loadCount = new AtomicInteger();

        SchemaTreeController controller = new SchemaTreeController(
                getProject(), root, model,
                () -> {
                    loadCount.incrementAndGet();
                    return List.of(new DefaultMutableTreeNode("loaded-node"));
                },
                runnable -> scheduleCount.incrementAndGet());
        Disposer.register(getTestRootDisposable(), controller);

        controller.refresh();
        assertEquals("Smart-mode refresh must load immediately once", 1, loadCount.get());
        assertEquals("Smart-mode refresh must NOT schedule any smart-mode callback", 0, scheduleCount.get());
        assertFalse(controller.isAwaitingSmartRefresh());
        assertFalse(controller.isSmartRefreshScheduled());
        assertSingleChildText(root, "loaded-node");
    }

    public void testDuplicateRefreshesInDumbModeAndManualRefreshBeforeCallbackCoalesceCleanly() {
        DefaultMutableTreeNode root = new DefaultMutableTreeNode("Offline Data Sources");
        DefaultTreeModel model = new DefaultTreeModel(root);
        Deque<Runnable> queuedCallbacks = new ArrayDeque<>();
        AtomicInteger scheduleCount = new AtomicInteger();
        AtomicInteger loadCount = new AtomicInteger();

        SchemaTreeController controller = new SchemaTreeController(
                getProject(), root, model,
                () -> {
                    loadCount.incrementAndGet();
                    return List.of(new DefaultMutableTreeNode("schema-v" + loadCount.get()));
                },
                runnable -> {
                    scheduleCount.incrementAndGet();
                    queuedCallbacks.add(runnable);
                });
        Disposer.register(getTestRootDisposable(), controller);

        DumbServiceImpl dumbService = DumbServiceImpl.getInstance(getProject());
        dumbService.setDumb(true);
        try {
            // Repeated refreshes while dumb must only schedule a single smart callback
            for (int i = 0; i < 5; i++) {
                controller.refresh();
            }
            assertEquals("Duplicate refreshes in dumb mode must coalesce to 1 smart callback", 1, scheduleCount.get());
            assertEquals(1, queuedCallbacks.size());
            assertEquals(0, loadCount.get());
            assertSingleChildText(root, MyBatisSchemaToolWindowFactory.INDEXING_MESSAGE);
        } finally {
            dumbService.setDumb(false);
        }

        // Manual refresh succeeds after smart mode BEFORE the queued callback fires
        controller.refresh();
        assertEquals("Manual refresh must load schema once", 1, loadCount.get());
        assertSingleChildText(root, "schema-v1");
        assertFalse(controller.isAwaitingSmartRefresh());

        // Now the previously queued callback fires -> must be a clean no-op
        Runnable staleCallback = queuedCallbacks.poll();
        assertNotNull(staleCallback);
        staleCallback.run();

        assertEquals("Stale smart callback after successful manual refresh must not trigger duplicate load",
                1, loadCount.get());
        assertEquals(1, scheduleCount.get());
        assertSingleChildText(root, "schema-v1");
    }

    public void testDisposalAndDisposedProjectCancelPendingSmartRefreshSafely() {
        DefaultMutableTreeNode root = new DefaultMutableTreeNode("Offline Data Sources");
        DefaultTreeModel model = new DefaultTreeModel(root);
        Deque<Runnable> queuedCallbacks = new ArrayDeque<>();
        AtomicInteger loadCount = new AtomicInteger();
        AtomicInteger treeMutationsAfterDispose = new AtomicInteger();

        Disposable parent = Disposer.newDisposable("schema-disposal-test");
        SchemaTreeController controller = new SchemaTreeController(
                getProject(), root, model,
                () -> {
                    loadCount.incrementAndGet();
                    return List.of(new DefaultMutableTreeNode("should-never-load"));
                },
                queuedCallbacks::add);
        Disposer.register(parent, controller);

        DumbServiceImpl dumbService = DumbServiceImpl.getInstance(getProject());
        dumbService.setDumb(true);
        try {
            controller.refresh();
            assertEquals(1, queuedCallbacks.size());
            assertSingleChildText(root, MyBatisSchemaToolWindowFactory.INDEXING_MESSAGE);

            model.addTreeModelListener(countingListener(treeMutationsAfterDispose));
            Disposer.dispose(parent);
            assertTrue(controller.isDisposed());
        } finally {
            dumbService.setDumb(false);
        }

        Runnable callback = queuedCallbacks.poll();
        assertNotNull(callback);
        callback.run();

        assertEquals("Disposed controller must not invoke schema loader", 0, loadCount.get());
        assertEquals("Disposed controller must not mutate tree model", 0, treeMutationsAfterDispose.get());
        assertSingleChildText(root, MyBatisSchemaToolWindowFactory.INDEXING_MESSAGE);

        // Simulated closed/disposed project must safely no-op without throwing
        AtomicBoolean fakeDisposed = new AtomicBoolean(true);
        Project disposedProject = (Project) Proxy.newProxyInstance(
                Project.class.getClassLoader(),
                new Class<?>[]{Project.class},
                (proxy, method, args) -> {
                    if ("isDisposed".equals(method.getName())) {
                        return fakeDisposed.get();
                    }
                    throw new AssertionError("Unexpected call on disposed project: " + method.getName());
                });

        DefaultMutableTreeNode closedRoot = new DefaultMutableTreeNode("Offline Data Sources");
        DefaultTreeModel closedModel = new DefaultTreeModel(closedRoot);
        AtomicInteger closedScheduleCount = new AtomicInteger();
        SchemaTreeController closedController = new SchemaTreeController(
                disposedProject, closedRoot, closedModel,
                () -> {
                    throw new AssertionError("Loader must not run on disposed project");
                },
                r -> closedScheduleCount.incrementAndGet());
        closedController.refresh();
        assertEquals(0, closedScheduleCount.get());
        assertEquals(0, closedRoot.getChildCount());
    }

    public void testMultiWaveDumbModeRecoversCleanlyWithoutLooping() {
        DefaultMutableTreeNode root = new DefaultMutableTreeNode("Offline Data Sources");
        DefaultTreeModel model = new DefaultTreeModel(root);
        Deque<Runnable> queuedCallbacks = new ArrayDeque<>();
        AtomicInteger loadCount = new AtomicInteger();

        SchemaTreeController controller = new SchemaTreeController(
                getProject(), root, model,
                () -> {
                    loadCount.incrementAndGet();
                    return List.of(new DefaultMutableTreeNode("recovered-after-two-waves"));
                },
                queuedCallbacks::add);
        Disposer.register(getTestRootDisposable(), controller);

        DumbServiceImpl dumbService = DumbServiceImpl.getInstance(getProject());
        dumbService.setDumb(true);
        try {
            // Wave 1 dumb
            controller.refresh();
            assertEquals(1, queuedCallbacks.size());
            assertSingleChildText(root, MyBatisSchemaToolWindowFactory.INDEXING_MESSAGE);

            // Wave 1 callback fires while Wave 2 dumb is active
            Runnable wave1 = queuedCallbacks.poll();
            assertNotNull(wave1);
            wave1.run();
            assertEquals("Wave 2 dumb must schedule one follow-up callback", 1, queuedCallbacks.size());
            assertEquals(0, loadCount.get());
            assertSingleChildText(root, MyBatisSchemaToolWindowFactory.INDEXING_MESSAGE);
        } finally {
            dumbService.setDumb(false);
        }

        // Wave 2 finishes -> smart mode recovers once and stops scheduling
        Runnable wave2 = queuedCallbacks.poll();
        assertNotNull(wave2);
        wave2.run();
        assertEquals(1, loadCount.get());
        assertTrue("No further callbacks should be queued after recovery", queuedCallbacks.isEmpty());
        assertSingleChildText(root, "recovered-after-two-waves");
    }

    public void testPersistentIndexNotReadyOrDumbFlickerStopsAtCapWithoutInfiniteLoop() {
        // Case A: Persistent IndexNotReadyException while !isDumb stops after bounded smart-mode retry cap
        DefaultMutableTreeNode rootA = new DefaultMutableTreeNode("Offline Data Sources");
        DefaultTreeModel modelA = new DefaultTreeModel(rootA);
        Deque<Runnable> queueA = new ArrayDeque<>();
        AtomicInteger loaderCallsA = new AtomicInteger();

        SchemaTreeController controllerA = new SchemaTreeController(
                getProject(), rootA, modelA,
                () -> {
                    loaderCallsA.incrementAndGet();
                    throw IndexNotReadyException.create();
                },
                queueA::add);
        Disposer.register(getTestRootDisposable(), controllerA);

        controllerA.refresh();
        int executedCallbacksA = 0;
        while (!queueA.isEmpty() && executedCallbacksA < 20) {
            queueA.poll().run();
            executedCallbacksA++;
        }

        assertTrue("Queue must drain completely with no infinite loop", queueA.isEmpty());
        assertEquals("At most MAX_SMART_MODE_INDEX_NOT_READY_RETRIES automatic retry when !isDumb",
                MyBatisSchemaToolWindowFactory.MAX_SMART_MODE_INDEX_NOT_READY_RETRIES, executedCallbacksA);
        assertEquals(1 + MyBatisSchemaToolWindowFactory.MAX_SMART_MODE_INDEX_NOT_READY_RETRIES, loaderCallsA.get());
        assertFalse(controllerA.isAwaitingSmartRefresh());
        assertFalse(controllerA.isSmartRefreshScheduled());
        assertSingleChildText(rootA, MyBatisSchemaToolWindowFactory.INDEX_RETRY_EXHAUSTED_MESSAGE);

        // Case B: Endless dumb-mode retries stop at MAX_AUTO_SMART_RETRIES and recover on manual refresh
        DefaultMutableTreeNode rootB = new DefaultMutableTreeNode("Offline Data Sources");
        DefaultTreeModel modelB = new DefaultTreeModel(rootB);
        Deque<Runnable> queueB = new ArrayDeque<>();
        AtomicInteger loaderCallsB = new AtomicInteger();

        SchemaTreeController controllerB = new SchemaTreeController(
                getProject(), rootB, modelB,
                () -> {
                    loaderCallsB.incrementAndGet();
                    return List.of(new DefaultMutableTreeNode("manual-recovery-ok"));
                },
                queueB::add);
        Disposer.register(getTestRootDisposable(), controllerB);

        DumbServiceImpl dumbService = DumbServiceImpl.getInstance(getProject());
        dumbService.setDumb(true);
        int executedCallbacksB = 0;
        try {
            controllerB.refresh();
            while (!queueB.isEmpty() && executedCallbacksB < 50) {
                queueB.poll().run();
                executedCallbacksB++;
            }
            assertTrue("Dumb-mode auto-retry queue must terminate at bounded cap", queueB.isEmpty());
            assertEquals("Auto-retries must stop after MAX_AUTO_SMART_RETRIES + 1 failing smart checks",
                    MyBatisSchemaToolWindowFactory.MAX_AUTO_SMART_RETRIES + 1, executedCallbacksB);
            assertSingleChildText(rootB, MyBatisSchemaToolWindowFactory.INDEX_RETRY_EXHAUSTED_MESSAGE);
            assertFalse(controllerB.isAwaitingSmartRefresh());
        } finally {
            dumbService.setDumb(false);
        }

        // Manual refresh resets retry budget and succeeds once smart
        controllerB.refresh();
        assertEquals(1, loaderCallsB.get());
        assertSingleChildText(rootB, "manual-recovery-ok");
    }

    public void testProcessCanceledExceptionDuringAutoSmartRefreshStopsCleanlyWithoutLoop() {
        DefaultMutableTreeNode root = new DefaultMutableTreeNode("Offline Data Sources");
        DefaultTreeModel model = new DefaultTreeModel(root);
        Deque<Runnable> queuedCallbacks = new ArrayDeque<>();
        AtomicBoolean throwCancel = new AtomicBoolean(true);

        SchemaTreeController controller = new SchemaTreeController(
                getProject(), root, model,
                () -> {
                    if (throwCancel.get()) {
                        throw new ProcessCanceledException();
                    }
                    return List.of(new DefaultMutableTreeNode("after-manual-retry"));
                },
                queuedCallbacks::add);
        Disposer.register(getTestRootDisposable(), controller);

        DumbServiceImpl dumbService = DumbServiceImpl.getInstance(getProject());
        dumbService.setDumb(true);
        try {
            controller.refresh();
            assertEquals(1, queuedCallbacks.size());
        } finally {
            dumbService.setDumb(false);
        }

        // Auto-refresh hits ProcessCanceledException -> must not leak PCE or reschedule loop
        Runnable callback = queuedCallbacks.poll();
        assertNotNull(callback);
        callback.run();

        assertTrue("Cancelled auto-refresh must not reschedule endlessly", queuedCallbacks.isEmpty());
        assertFalse(controller.isAwaitingSmartRefresh());
        assertFalse(controller.isSmartRefreshScheduled());
        assertSingleChildText(root, MyBatisSchemaToolWindowFactory.CANCELLED_MESSAGE);

        // User clicking manual Refresh recovers cleanly
        throwCancel.set(false);
        controller.refresh();
        assertSingleChildText(root, "after-manual-retry");
    }

    public void testLaterManualRefreshInDumbModeRecoversWhenSmart() {
        myFixture.addFileToProject("db/initial.sql",
                "CREATE TABLE t_initial (id BIGINT PRIMARY KEY);\n");

        SchemaToolWindowPanel panel = MyBatisSchemaToolWindowFactory.createPanel(getProject(), getTestRootDisposable());
        assertTrue(containsTable(panel.getRootNode(), "t_initial"));
        assertFalse(panel.isAwaitingSmartRefresh());

        myFixture.addFileToProject("db/added.sql",
                "CREATE TABLE t_added (id BIGINT PRIMARY KEY);\n");

        DumbServiceImpl dumbService = DumbServiceImpl.getInstance(getProject());
        dumbService.setDumb(true);
        try {
            panel.refresh();
            assertSingleChildText(panel.getRootNode(), MyBatisSchemaToolWindowFactory.INDEXING_MESSAGE);
            assertTrue(panel.isAwaitingSmartRefresh());
            PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
        } finally {
            dumbService.setDumb(false);
        }

        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();
        assertTrue("Manual refresh triggered during dumb mode must auto-recover new DDL when smart",
                containsTable(panel.getRootNode(), "t_added"));
        assertFalse(panel.isAwaitingSmartRefresh());
    }

    public void testImmediateDumbToSmartAndOffEdtRefreshUpdateTreeOnlyOnEdt() throws Exception {
        myFixture.addFileToProject("db/pooled_recover.sql",
                "CREATE TABLE t_pooled_recover (id BIGINT PRIMARY KEY);\n");

        DefaultMutableTreeNode root = new DefaultMutableTreeNode("Offline Data Sources");
        DefaultTreeModel model = new DefaultTreeModel(root);
        AtomicInteger edtMutations = new AtomicInteger();
        AtomicInteger offEdtMutations = new AtomicInteger();
        model.addTreeModelListener(new TreeModelListener() {
            private void record() {
                if (SwingUtilities.isEventDispatchThread()) {
                    edtMutations.incrementAndGet();
                } else {
                    offEdtMutations.incrementAndGet();
                }
            }
            @Override public void treeNodesChanged(TreeModelEvent e) { record(); }
            @Override public void treeNodesInserted(TreeModelEvent e) { record(); }
            @Override public void treeNodesRemoved(TreeModelEvent e) { record(); }
            @Override public void treeStructureChanged(TreeModelEvent e) { record(); }
        });

        SchemaTreeController controller = new SchemaTreeController(getProject(), root, model);
        Disposer.register(getTestRootDisposable(), controller);

        DumbServiceImpl dumbService = DumbServiceImpl.getInstance(getProject());
        dumbService.setDumb(true);
        try {
            Future<?> future = ApplicationManager.getApplication().executeOnPooledThread(controller::refresh);
            future.get(10, TimeUnit.SECONDS);
            // Immediately exit dumb mode before EDT drains the queued indexing/smart callbacks
        } finally {
            dumbService.setDumb(false);
        }

        PlatformTestUtil.dispatchAllInvocationEventsInIdeEventQueue();

        assertEquals("Tree model must never be mutated off EDT", 0, offEdtMutations.get());
        assertTrue("Tree model must reload on EDT", edtMutations.get() >= 1);
        assertTrue("Off-EDT dumb refresh must auto-recover t_pooled_recover when smart",
                containsTable(root, "t_pooled_recover"));
        assertFalse(controller.isAwaitingSmartRefresh());
        assertFalse(controller.isSmartRefreshScheduled());
    }

    private static ToolWindow proxyToolWindow(ContentManager contentManager) {
        return (ToolWindow) Proxy.newProxyInstance(
                ToolWindow.class.getClassLoader(),
                new Class<?>[]{ToolWindow.class},
                (proxy, method, args) -> {
                    if ("getContentManager".equals(method.getName())) {
                        return contentManager;
                    }
                    if ("getDisposable".equals(method.getName())) {
                        return contentManager;
                    }
                    throw new UnsupportedOperationException("Unexpected ToolWindow method: " + method.getName());
                });
    }

    private static TreeModelListener countingListener(AtomicInteger counter) {
        return new TreeModelListener() {
            private void inc() {
                if (SwingUtilities.isEventDispatchThread()) {
                    counter.incrementAndGet();
                } else {
                    counter.incrementAndGet();
                }
            }
            @Override public void treeNodesChanged(TreeModelEvent e) { inc(); }
            @Override public void treeNodesInserted(TreeModelEvent e) { inc(); }
            @Override public void treeNodesRemoved(TreeModelEvent e) { inc(); }
            @Override public void treeStructureChanged(TreeModelEvent e) { inc(); }
        };
    }

    private static void assertSingleChildText(DefaultMutableTreeNode root, String expected) {
        assertEquals("Expected single status child under root", 1, root.getChildCount());
        DefaultMutableTreeNode child = (DefaultMutableTreeNode) root.getChildAt(0);
        assertEquals(expected, String.valueOf(child.getUserObject()));
    }

    private static boolean containsTable(DefaultMutableTreeNode root, String tableName) {
        for (int i = 0; i < root.getChildCount(); i++) {
            DefaultMutableTreeNode dsNode = (DefaultMutableTreeNode) root.getChildAt(i);
            for (int j = 0; j < dsNode.getChildCount(); j++) {
                DefaultMutableTreeNode tableNode = (DefaultMutableTreeNode) dsNode.getChildAt(j);
                if (String.valueOf(tableNode.getUserObject()).startsWith(tableName)) {
                    return true;
                }
            }
        }
        return false;
    }
}
