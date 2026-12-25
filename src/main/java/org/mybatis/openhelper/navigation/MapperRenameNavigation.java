package org.mybatis.openhelper.navigation;

import com.intellij.codeInsight.navigation.actions.GotoDeclarationHandler;
import com.intellij.codeInsight.template.Template;
import com.intellij.codeInsight.template.TemplateEditingAdapter;
import com.intellij.codeInsight.template.TemplateManagerListener;
import com.intellij.codeInsight.template.impl.TemplateState;
import com.intellij.ide.IdeEventQueue;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.IdeActions;
import com.intellij.openapi.actionSystem.KeyboardShortcut;
import com.intellij.openapi.actionSystem.Shortcut;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.keymap.KeymapManager;
import com.intellij.openapi.util.Disposer;
import kotlin.jvm.functions.Function1;

import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.AWTEvent;
import java.awt.Window;
import java.awt.event.KeyEvent;
import com.intellij.openapi.project.DumbService;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.util.TextRange;
import com.intellij.psi.*;
import com.intellij.psi.util.PsiTreeUtil;
import com.intellij.psi.xml.XmlAttributeValue;
import com.intellij.psi.xml.XmlFile;
import com.intellij.refactoring.rename.inplace.InplaceRefactoring;
import com.intellij.refactoring.rename.inplace.MemberInplaceRenamer;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Newer IDEs may finish the XML template before scheduling the Java rename.
 * Keep navigation to the exact original method during that gap. Never expose
 * the temporary target to usages, inspections or another refactoring.
 */
public final class MapperRenameNavigation implements TemplateManagerListener, GotoDeclarationHandler {
    private static final Key<Pending> PENDING = Key.create("mybatis.openhelper.pendingRename");

    private static final class Pending {
        final SmartPsiElementPointer<PsiMethod> method;
        final String oldName;
        final int start;
        final long stamp;
        final long created = System.nanoTime();

        Pending(SmartPsiElementPointer<PsiMethod> method, String oldName, int start, long stamp) {
            this.method = method;
            this.oldName = oldName;
            this.start = start;
            this.stamp = stamp;
        }
    }

    @Override
    public void templateStarted(@NotNull TemplateState state) {
        Editor editor = state.getEditor();
        if (editor == null) return;
        editor.putUserData(PENDING, null);
        Project project = editor.getProject();
        InplaceRefactoring rename = InplaceRefactoring.getActiveInplaceRenamer(editor);
        if (project == null || !(rename instanceof MemberInplaceRenamer) || DumbService.isDumb(project)) return;
        PsiFile file = PsiDocumentManager.getInstance(project).getPsiFile(editor.getDocument());
        TextRange variable = state.getCurrentVariableRange();
        if (!(file instanceof XmlFile) || variable == null) return;
        int offset = variable.getStartOffset();
        XmlAttributeValue id = PsiTreeUtil.getParentOfType(file.findElementAt(offset), XmlAttributeValue.class);
        PsiMethod method = MapperStatements.uniqueMethod(id);
        if (method == null || !method.equals(((MemberInplaceRenamer) rename).getSubstituted())) return;
        int start = id.getTextRange().getStartOffset() + ElementManipulators.getValueTextRange(id).getStartOffset();
        if (start != offset || variable.getLength() != method.getName().length()) return;
        String original = method.getName();
        SmartPsiElementPointer<PsiMethod> pointer = SmartPointerManager.createPointer(method);
        state.addTemplateStateListener(new TemplateEditingAdapter() {
            @Override
            public void templateFinished(@NotNull Template template, boolean brokenOff) {
                if (!brokenOff && !editor.isDisposed()) {
                    Pending pending = new Pending(pointer, original, start, editor.getDocument().getModificationStamp());
                    editor.putUserData(PENDING, pending);
                    watchNavigation(editor, project, pending);
                }
            }
        });
    }

    // During asynchronous rename, IDEA can discard a queued shortcut before
    // GotoDeclarationAction is dispatched. Observe only the configured single
    // stroke for this window. Never consume input or synthesize key events.
    private static void watchNavigation(Editor editor, Project project, Pending pending) {
        Window window = SwingUtilities.getWindowAncestor(editor.getContentComponent());
        if (window == null || !editor.getContentComponent().isFocusOwner()) return;
        Shortcut[] shortcuts = KeymapManager.getInstance().getActiveKeymap().getShortcuts(IdeActions.ACTION_GOTO_DECLARATION);
        int caret = editor.getCaretModel().getOffset();
        Disposable lifetime = Disposer.newDisposable();
        Function1<AWTEvent, Boolean> observer = event -> {
            // The posting thread must not read PSI or editor state.
            if (event instanceof KeyEvent && event.getSource() == window
                    && System.nanoTime() - pending.created < TimeUnit.MILLISECONDS.toNanos(700)
                    && matchesShortcut((KeyEvent) event, shortcuts)) {
                ApplicationManager.getApplication().invokeLater(() -> {
                    if (project.isDisposed() || editor.isDisposed() || editor.getUserData(PENDING) != pending) return;
                    scheduleNavigation(editor, project, pending, caret, 4);
                });
            }
            return false;
        };
        try {
            // 211 takes PostEventHook. The newer overload is optional.
            IdeEventQueue.class.getMethod("addPostEventListener", Function1.class, Disposable.class)
                    .invoke(IdeEventQueue.getInstance(), observer, lifetime);
        } catch (ReflectiveOperationException unavailable) {
            Disposer.dispose(lifetime);
            return;
        }
        Timer cleanup = new Timer(750, ignored -> Disposer.dispose(lifetime));
        cleanup.setRepeats(false);
        cleanup.start();
    }

    static boolean matchesShortcut(KeyEvent key, Shortcut[] shortcuts) {
        if (key.getID() != KeyEvent.KEY_PRESSED) return false;
        for (Shortcut shortcut : shortcuts) {
            if (!(shortcut instanceof KeyboardShortcut)) continue;
            KeyboardShortcut keyboard = (KeyboardShortcut) shortcut;
            if (keyboard.getSecondKeyStroke() == null
                    && keyboard.getFirstKeyStroke().equals(KeyStroke.getKeyStrokeForEvent(key))) return true;
        }
        return false;
    }

    private static void scheduleNavigation(Editor editor, Project project, Pending pending, int caret, int retries) {
        Timer retry = new Timer(150, ignored -> ApplicationManager.getApplication().invokeLater(() -> {
            if (project.isDisposed() || editor.isDisposed() || editor.getUserData(PENDING) != pending
                    || System.nanoTime() - pending.created > TimeUnit.SECONDS.toNanos(3)
                    || !editor.getContentComponent().isFocusOwner() || editor.getCaretModel().getOffset() != caret
                    || FileEditorManager.getInstance(project).getSelectedTextEditor() != editor
                    || DumbService.isDumb(project)) return;
            PsiDocumentManager manager = PsiDocumentManager.getInstance(project);
            PsiMethod method = pending.method.getElement();
            if (method == null) return;
            if (!manager.isCommitted(editor.getDocument()) || method.getName().equals(pending.oldName)) {
                // Only wait for an unfinished rename, never retry a mismatched target.
                if (retries > 0) scheduleNavigation(editor, project, pending, caret, retries - 1);
                return;
            }
            PsiFile file = manager.getPsiFile(editor.getDocument());
            if (!(file instanceof XmlFile)) return;
            XmlAttributeValue id = PsiTreeUtil.getParentOfType(file.findElementAt(pending.start), XmlAttributeValue.class);
            if (!method.equals(MapperStatements.uniqueMethod(id))
                    || id.getTextRange().getStartOffset() + 1 != pending.start
                    || caret < pending.start || caret > pending.start + id.getValue().length()) return;
            editor.putUserData(PENDING, null);
            method.navigate(true);
        }));
        retry.setRepeats(false);
        retry.start();
    }

    @Override
    public PsiElement @Nullable [] getGotoDeclarationTargets(@Nullable PsiElement source, int offset,
                                                              @NotNull Editor editor) {
        Pending pending = editor.getUserData(PENDING);
        if (pending == null) return null;
        if (pending.stamp != editor.getDocument().getModificationStamp()
                || System.nanoTime() - pending.created > TimeUnit.SECONDS.toNanos(3)) {
            editor.putUserData(PENDING, null);
            return null;
        }
        Project project = editor.getProject();
        if (project == null || offset < pending.start || DumbService.isDumb(project)) return null;
        PsiFile file = PsiDocumentManager.getInstance(project).getPsiFile(editor.getDocument());
        if (!(file instanceof XmlFile) || (source != null && source.getContainingFile() != file)) return null;
        // When a name grows the new caret can already be outside the old PSI
        // token. Locate the original attribute by its fixed start and check
        // the actual value in the same, unchanged editor document.
        XmlAttributeValue id = PsiTreeUtil.getParentOfType(file.findElementAt(pending.start), XmlAttributeValue.class);
        if (!MapperStatements.isStatementId(id)
                || id.getTextRange().getStartOffset() + 1 != pending.start) return null;
        CharSequence text = editor.getDocument().getImmutableCharSequence();
        int end = pending.start;
        while (end < text.length() && Character.isJavaIdentifierPart(text.charAt(end))) end++;
        if (end >= text.length() || offset > end || text.charAt(end) != text.charAt(pending.start - 1)) return null;
        String name = text.subSequence(pending.start, end).toString();
        if (name.equals(pending.oldName) || !PsiNameHelper.getInstance(project).isIdentifier(name)) return null;
        PsiMethod method = pending.method.getElement();
        if (method == null || !pending.oldName.equals(method.getName())) return null;
        PsiClass owner = MapperStatements.owner(id);
        if (owner == null || !MapperStatements.visibleMethods(owner, name).isEmpty()
                || !MapperStatements.visibleMethods(owner, pending.oldName).equals(Set.of(method))) return null;
        return new PsiElement[]{method};
    }
}
