import com.google.gson.JsonObject;
import com.intellij.notification.Notification;
import com.intellij.notification.Notifications;
import com.intellij.openapi.fileEditor.FileEditor;
import com.intellij.openapi.fileEditor.ex.FileEditorProviderManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.vfs.VirtualFile;
import dev.myair.sessionpage.NewSessionPoint;
import dev.myair.sessionpage.PageRequest;
import dev.myair.sessionpage.SessionImageFile;
import dev.myair.sessionpage.SessionImageFileKt;
import dev.myair.sessionpage.SessionView;
import dev.myair.sessionpage.SessionViewTab;
import dev.myair.sessionview.OpenedImage;
import dev.myair.sessionview.SessionHost;
import dev.myair.sessionview.ToolImage;
import dev.myair.sessionview.ToolItem;
import dev.myair.sessionview.Turn;
import dev.myair.store.Profile;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import kotlin.Unit;

/**
 * Opens the images of tool results in the IDE's image viewer, and asks for one that is gone as the page does. The transcript is
 * RECORDING, that of the tests' tool-images, or TRANSCRIPT, a real one, of which nothing is printed but how many opened.
 */
public class ImagesScenario {
    private static final List<String> told = new ArrayList<>();

    static void run(Project project) throws Exception {
        project.getMessageBus().connect().subscribe(Notifications.TOPIC, new Notifications() {
            @Override public void notify(Notification notification) { if (notification.getGroupId().equals("My Air")) told.add(notification.getContent()); }
        });
        String own = System.getenv("TRANSCRIPT");
        Path transcript = HeadlessCheck.out.resolve("transcript.jsonl");
        Files.copy(own != null ? Path.of(own) : Path.of(System.getenv("RECORDING")), transcript, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        AtomicReference<SessionView> view = new AtomicReference<>();
        AtomicReference<SessionHost> host = new AtomicReference<>();
        HeadlessCheck.edt(() -> view.set(new SessionView(new Tab(project, transcript), "session")));
        host.set(new SessionHost(view.get(), (problem, cause) -> { HeadlessCheck.say("problem: " + problem); return Unit.INSTANCE; }));
        host.get().load(transcript, null);
        HeadlessCheck.edt(() -> view.get().attach(host.get(), "session", true));

        int images = 0;
        Turn answered = null;
        ToolItem last = null;
        for (Turn turn : host.get().getTurns()) for (var item : turn.getItems()) {
            if (!(item instanceof ToolItem tool)) continue;
            for (int i = 0; i < tool.getImages().size(); i++) {
                ToolImage image = new ToolImage(tool.getId(), i, tool.getImages().size());
                OpenedImage read = host.get().openImage(image, () -> List.of(transcript));
                VirtualFile file = new SessionImageFile(SessionImageFileKt.imageName(turn, tool, i, read.getExtension(), ZoneId.systemDefault()), image, read);
                String shot = own == null ? "image-" + images : null;
                view(project, file, shot);
                images++;
                answered = turn;
                last = tool;
            }
        }
        HeadlessCheck.check(images > 0, images + " images open in the viewer");

        Files.writeString(transcript, "");
        ask(view.get(), answered, last, 0);
        for (int i = 0; i < 100 && told.isEmpty(); i++) Thread.sleep(50);
        HeadlessCheck.check(told.size() == 1, "one that is gone says so: " + told);
        HeadlessCheck.edt(() -> Disposer.dispose(view.get()));
    }

    /** Without windows the IDE has a stand-in for its editors that knows text only, so the viewer is made by hand. */
    private static void view(Project project, VirtualFile file, String shot) throws Exception {
        FileEditor[] made = {null};
        BufferedImage[] image = {null};
        HeadlessCheck.edt(() -> made[0] = FileEditorProviderManager.getInstance().getProviderList(project, file).getFirst().createEditor(project, file));
        FileEditor editor = made[0];
        // The viewer reads the file in the background.
        for (int i = 0; i < 100 && image[0] == null; i++) {
            HeadlessCheck.edt(() -> image[0] = (BufferedImage) call(call(call(editor, "getImageEditor"), "getDocument"), "getValue"));
            if (image[0] == null) Thread.sleep(20);
        }
        if (image[0] == null) throw new IllegalStateException("the viewer shows nothing");
        if (shot != null) {
            HeadlessCheck.say(file.getName() + ": " + image[0].getWidth() + " x " + image[0].getHeight() + " in " + editor.getName() + ", writable " + file.isWritable() + ", on disk " + file.isInLocalFileSystem());
            HeadlessCheck.edt(() -> editor.getComponent().setSize(500, 300));
            HeadlessCheck.shot(editor.getComponent(), shot);
        }
        HeadlessCheck.edt(() -> Disposer.dispose(editor));
    }

    /** What the page's message comes to. */
    private static void ask(SessionView view, Turn turn, ToolItem tool, int index) throws Exception {
        JsonObject message = new JsonObject();
        message.addProperty("type", "openImage");
        message.addProperty("turn", turn.getId());
        message.addProperty("item", tool.getId());
        message.addProperty("index", index);
        PageRequest request = PageRequest.Companion.parse(message.toString());
        var requested = SessionView.class.getDeclaredMethod("requested", PageRequest.class);
        requested.setAccessible(true);
        HeadlessCheck.edt(() -> requested.invoke(view, request));
    }

    /** The image viewer is in a module of the IDE this scenario is not compiled against. */
    private static Object call(Object target, String method) throws Exception {
        for (Class<?> type = target.getClass(); type != null; type = type.getSuperclass()) for (var declared : type.getDeclaredMethods()) {
            if (!declared.getName().equals(method) || declared.getParameterCount() != 0) continue;
            declared.setAccessible(true);
            return declared.invoke(target);
        }
        throw new NoSuchMethodException(target.getClass() + "." + method);
    }

    private record Tab(Project project, Path transcript) implements SessionViewTab {
        @Override public Project getProject() { return project; }
        @Override public Path getDir() { return HeadlessCheck.projectDir; }
        @Override public List<Path> transcripts() { return List.of(transcript); }
        @Override public Profile getProfile() { return new Profile("default", Path.of(System.getProperty("user.home"), ".claude")); }
        @Override public void startAgain() {}
        @Override public void trust() {}
        @Override public void openInTerminal() {}
        @Override public void modelChanged() {}
        @Override public void sessionChanged(String id) {}
        @Override public void startFrom(NewSessionPoint point) {}
    }
}
