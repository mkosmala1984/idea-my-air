import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.DiffManager;
import com.intellij.diff.DiffRequestPanel;
import com.intellij.diff.EditorDiffViewer;
import com.intellij.diff.impl.DiffRequestPanelImpl;
import com.intellij.diff.impl.DiffRequestProcessor;
import com.intellij.diff.impl.DiffSettingsHolder.DiffSettings;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionUiKind;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.CommonDataKeys;
import com.intellij.openapi.actionSystem.impl.SimpleDataContext;
import com.intellij.openapi.application.WriteAction;
import com.intellij.openapi.editor.Editor;
import com.intellij.openapi.editor.impl.EditorComponentImpl;
import com.intellij.openapi.fileTypes.FileType;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.util.ui.UIUtil;
import dev.myair.remarks.FileNow;
import dev.myair.remarks.Remark;
import dev.myair.remarks.RemarkKt;
import dev.myair.remarks.RemarkViewerKt;
import dev.myair.remarks.RemarkedFile;
import dev.myair.remarks.RemarkedSession;
import dev.myair.remarks.Remarks;
import dev.myair.remarks.RemarksBar;
import dev.myair.sessionpage.SessionView;
import dev.myair.sessionpage.SessionViewTab;
import dev.myair.store.ProfileStore;
import java.awt.Component;
import java.awt.Container;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.util.List;
import javax.swing.AbstractButton;
import javax.swing.JComponent;
import javax.swing.text.JTextComponent;

/** Remarks on lines of a turn's diff: written, edited and kept in all three viewers, and brought below a draft. */
class RemarksScenario extends HeadlessCheck {
    private static final String SESSION = "headless-remarks";
    private static final String BEFORE = "fun main() {\n    val old = 1\n    println(old)\n}\n";
    private static final String AFTER = "fun main() {\n    val first = 1\n    val second = 2\n    println(first + second)\n}\n";

    static void run(Project project) throws Exception {
        Files.deleteIfExists(out.resolve("home/.my-air/remarks/" + SESSION + ".json"));
        RemarkedSession session = new RemarkedSession(projectDir, SESSION);
        sideBySide(project, session);
        newFile(project, session);
        unified(project, session);
        intoTheField(project, session);
    }

    private static void sideBySide(Project project, RemarkedSession session) throws Exception {
        Diff diff = new Diff(project, session, "side", BEFORE, true, "SimpleDiffTool");
        diff.remark(1, 1, 2, "Why two?\nOne is enough, and the sum never changes, so please make it a single constant whose name says what it is.");
        diff.remark(0, 1, 1, "Why removed?");
        diff.shots("side-by-side");
        check(diff.inlays(1).stream().allMatch(c -> c.getMinimumSize().width < 50), "a remark gets narrower with its editor");
        check(places("side").equals(List.of("lines 2-3", "removed line 2")), "both sides take remarks: " + places("side"));
        diff.click(0, "Edit");
        diff.write(0, "Edited");
        diff.click(0, "Save Remark");
        check(all().get(1).getText().equals("Edited"), "an edited remark is saved");
        diff.request(1, 4, 4);
        diff.write(1, "Half typed");
        diff.close();
        check(all().size() == 3 && all().get(2).getText().equals("Half typed"), "what is being typed is kept when the diff closes");
        Diff again = new Diff(project, session, "side", BEFORE, true, "SimpleDiffTool");
        check(text(again.editor(1).getComponent()).contains("Half typed") && text(again.editor(0).getComponent()).contains("Edited"), "remarks stand in a diff opened again");
        again.click(0, "Delete");
        check(places("side").equals(List.of("lines 2-3", "line 5")), "a deleted remark is gone");
        again.close();
    }

    private static void newFile(Project project, RemarkedSession session) throws Exception {
        Diff diff = new Diff(project, session, "parts", null, false, "SimpleDiffTool");
        diff.remark(0, 0, 1, "In parts");
        check(places("parts").equals(List.of("lines")), "the parts of a file give no numbers");
        diff.close();
    }

    private static void unified(Project project, RemarkedSession session) throws Exception {
        Diff diff = new Diff(project, session, "unified", BEFORE, true, "fragmented.UnifiedDiffTool");
        check(diff.viewer.getEditors().size() == 1, "one editor shows both sides");
        diff.remark(0, 1, 2, "On the old side");
        diff.remark(0, 3, 3, "On the new side");
        diff.shots("unified");
        check(places("unified").equals(List.of("removed lines 2-3", "line 2")), "the unified view tells the sides apart: " + places("unified"));
        diff.close();
    }

    private static void intoTheField(Project project, RemarkedSession session) throws Exception {
        SessionViewTab tab = (SessionViewTab) Proxy.newProxyInstance(SessionViewTab.class.getClassLoader(), new Class<?>[]{SessionViewTab.class}, (self, method, args) -> switch (method.getName()) {
            case "getProject" -> project;
            case "getDir" -> projectDir;
            case "getProfile" -> ProfileStore.Companion.getInstance().getDefault();
            default -> throw new UnsupportedOperationException(method.getName());
        });
        SessionView[] view = {null};
        edt(() -> { view[0] = new SessionView(tab, SESSION); view[0].setSize(900, 700); });
        Thread.sleep(700);
        check(bar(view[0]).isVisible() && text(bar(view[0])).contains("5 remarks"), "the session's view counts its remarks");
        String message = RemarkKt.remarksMessage(all(), remark -> FileNow.CHANGED);
        say(message);
        edt(() -> {
            JTextComponent field = (JTextComponent) UIUtil.uiTraverser(view[0]).filter(c -> c instanceof JTextComponent t && t.isEditable()).traverse().first();
            field.setText("My draft");
            field.selectAll();
            view[0].append(message);
            check(field.getText().equals("My draft\n\n" + message), "the message stands below a selected draft");
        });
        shot(view[0], "field");
        Remarks.Companion.getInstance().written(SESSION, all()).get();
        Thread.sleep(500);
        check(!bar(view[0]).isVisible() && !Files.exists(out.resolve("home/.my-air/remarks/" + SESSION + ".json")), "nothing is left once they are in the message");
    }

    private static Component bar(SessionView view) { return UIUtil.uiTraverser(view).filter(c -> c instanceof RemarksBar).traverse().first(); }

    private static List<Remark> all() { return Remarks.Companion.getInstance().of(SESSION).getValue(); }

    private static List<String> places(String turn) { return all().stream().filter(r -> r.getTurn().equals(turn)).map(Remark::getPlace).toList(); }

    /** An open diff of a file of [turn]. */
    private static class Diff {
        private final Project project;
        private final Disposable parent = Disposer.newDisposable();
        EditorDiffViewer viewer;

        Diff(Project project, RemarkedSession session, String turn, String before, boolean whole, String tool) throws Exception {
            this.project = project;
            DiffRequestPanel[] panel = {null};
            edt(() -> {
                DiffSettings.getSettings().setDiffToolsOrder(List.of("com.intellij.diff.tools." + (tool.contains(".") ? "" : "simple.") + tool));
                DiffContentFactory contents = DiffContentFactory.getInstance();
                FileType type = FileTypeManager.getInstance().getFileTypeByFileName("a.kt");
                SimpleDiffRequest request = new SimpleDiffRequest("a.kt", before == null ? contents.createEmpty() : contents.create(project, before, type), contents.create(project, AFTER, type), "Before", "After");
                RemarkViewerKt.takeRemarks(request, project, session, new RemarkedFile(turn, projectDir.resolve("a.kt").toString(), "a.kt", before, AFTER, whole));
                panel[0] = DiffManager.getInstance().createRequestPanel(project, parent, null);
                panel[0].getComponent().setSize(1200, 500);
                panel[0].getComponent().addNotify();
                panel[0].setRequest(request);
            });
            Thread.sleep(1500);
            var processor = DiffRequestPanelImpl.class.getDeclaredField("myProcessor");
            processor.setAccessible(true);
            viewer = (EditorDiffViewer) ((DiffRequestProcessor) processor.get(panel[0])).getActiveViewer();
            edt(() -> layOut(panel[0].getComponent()));
        }

        Editor editor(int side) { return viewer.getEditors().get(side); }

        /** What the shortcut and the menu item do on lines [from] to [to] of an editor, counted from 0. */
        void request(int side, int from, int to) throws Exception {
            edt(() -> {
                Editor editor = editor(side);
                editor.getCaretModel().moveToOffset(editor.getDocument().getLineStartOffset(from));
                if (to > from) editor.getSelectionModel().setSelection(editor.getDocument().getLineStartOffset(from), editor.getDocument().getLineEndOffset(to));
                AnAction action = ActionManager.getInstance().getAction("Code.Review.Editor.New.Comment");
                var context = SimpleDataContext.builder().add(CommonDataKeys.EDITOR, editor).add(CommonDataKeys.PROJECT, project).build();
                AnActionEvent event = AnActionEvent.createEvent(action, context, null, "headless", ActionUiKind.NONE, null);
                action.update(event);
                check(event.getPresentation().isEnabledAndVisible(), "'" + event.getPresentation().getText() + "' on lines " + from + " to " + to);
                action.actionPerformed(event);
                editor.getSelectionModel().removeSelection();
            });
            Thread.sleep(400);
        }

        void remark(int side, int from, int to, String text) throws Exception {
            request(side, from, to);
            write(side, text);
            click(side, "Add Remark");
        }

        void write(int side, String text) throws Exception {
            edt(() -> {
                Editor field = ((EditorComponentImpl) UIUtil.uiTraverser(editor(side).getComponent()).filter(c -> c instanceof EditorComponentImpl e && e.getEditor() != editor(side)).traverse().first()).getEditor();
                WriteAction.run(() -> field.getDocument().setText(text));
            });
            Thread.sleep(200);
        }

        void click(int side, String label) throws Exception {
            edt(() -> ((AbstractButton) UIUtil.uiTraverser(editor(side).getComponent()).filter(c -> c instanceof AbstractButton b && label.equals(b.getText())).traverse().first()).doClick());
            Thread.sleep(400);
        }

        List<Component> inlays(int side) {
            return List.of(((Container) UIUtil.uiTraverser(editor(side).getComponent()).filter(c -> c.getClass().getSimpleName().equals("ComponentInlaysContainer")).traverse().first()).getComponents());
        }

        void shots(String name) throws Exception {
            for (int i = 0; i < viewer.getEditors().size(); i++) shot((JComponent) editor(i).getComponent(), name + "-" + i);
        }

        void close() throws Exception { edt(() -> Disposer.dispose(parent)); }
    }
}
