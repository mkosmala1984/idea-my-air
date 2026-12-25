import com.intellij.ide.impl.OpenProjectTask;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ApplicationStarter;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ex.ProjectManagerEx;
import com.intellij.util.ui.UIUtil;
import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics;
import java.awt.image.BufferedImage;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import javax.imageio.ImageIO;
import javax.swing.AbstractButton;
import javax.swing.JComponent;
import javax.swing.JLabel;
import javax.swing.text.JTextComponent;

/** Runs the scenario run.sh was given in an IDE without a screen, and has what scenarios share. */
public class HeadlessCheck implements ApplicationStarter {
    interface Step { void run() throws Exception; }

    static Path out;
    static Path projectDir;
    private static PrintStream log;

    @Override public int getRequiredModality() { return ApplicationStarter.NOT_IN_EDT; }

    @Override public void main(List<String> args) {
        int code = 1;
        try {
            out = Path.of(args.get(2));
            projectDir = Files.createDirectories(out.resolve("project"));
            log = new PrintStream(Files.newOutputStream(out.resolve("log.txt")), true, "UTF-8");
            Project project = ProjectManagerEx.getInstanceEx().openProject(projectDir, OpenProjectTask.build());
            Class.forName(args.get(1)).getDeclaredMethod("run", Project.class).invoke(null, project);
            code = 0;
        } catch (Throwable e) {
            e.printStackTrace(log == null ? System.err : log);
        } finally {
            // The IDE's own exit waits for indexing and asks questions.
            Runtime.getRuntime().halt(code);
        }
    }

    static void say(String text) { log.println(text); }

    static void check(boolean ok, String what) {
        say((ok ? "ok   " : "FAIL ") + what);
        if (!ok) throw new IllegalStateException(what);
    }

    /** On the EDT, waiting for it, with its exception. */
    static void edt(Step step) throws Exception {
        Throwable[] thrown = {null};
        ApplicationManager.getApplication().invokeAndWait(() -> { try { step.run(); } catch (Throwable e) { thrown[0] = e; } });
        if (thrown[0] != null) throw new RuntimeException(thrown[0]);
    }

    /** Nothing validates a tree that no window shows; a few rounds, as wrapped text knows its height only once it has a width. */
    static void layOut(Component component) {
        for (int i = 0; i < 4; i++) for (Component c : UIUtil.uiTraverser(component)) if (c instanceof Container k) k.doLayout();
    }

    static void shot(JComponent component, String name) throws Exception {
        edt(() -> {
            layOut(component);
            BufferedImage image = new BufferedImage(component.getWidth(), component.getHeight(), BufferedImage.TYPE_INT_RGB);
            Graphics g = image.createGraphics();
            component.printAll(g);
            g.dispose();
            ImageIO.write(image, "png", out.resolve(name + ".png").toFile());
        });
    }

    /** The texts of labels, buttons and text components, one after the other. */
    static String text(Component component) {
        StringBuilder text = new StringBuilder();
        for (Component c : UIUtil.uiTraverser(component)) {
            if (c instanceof JLabel label && label.getText() != null) text.append('[').append(label.getText()).append(']');
            if (c instanceof AbstractButton button && button.getText() != null) text.append('<').append(button.getText()).append('>');
            if (c instanceof JTextComponent area) text.append('{').append(area.getText()).append('}');
        }
        return text.toString();
    }
}
