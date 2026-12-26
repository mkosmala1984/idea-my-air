import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import javax.accessibility.Accessible;
import javax.imageio.ImageIO;
import javax.swing.AbstractButton;
import javax.swing.JComboBox;
import javax.swing.JLabel;
import javax.swing.JList;
import javax.swing.JSpinner;
import javax.swing.JTree;
import javax.swing.TransferHandler;
import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;
import java.awt.Component;
import java.awt.Container;
import java.awt.Graphics2D;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.Transferable;
import java.awt.event.FocusEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.image.BufferedImage;
import java.io.File;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.net.URLClassLoader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Stream;

/**
 * Drives the sandbox IDE from inside its process, so a check neither moves the user's mouse nor takes the focus.
 * ui.sh loads it into the JVM of `runIde` only; it listens on 127.0.0.1 and ends with that IDE.
 */
public class SandboxUi {
    private static final String HEADER = "X-Sandbox-Ui";

    private record Target(Component component, Point at, String text) {}

    private interface Command {
        String run(Map<String, String> args) throws Exception;
    }

    /** Loads this class anew from its jar on every load, so that a changed driver needs no restart of the IDE. */
    public static class Agent {
        public static void agentmain(String args) throws Exception {
            var parts = args.split("=", 2);
            var loader = new URLClassLoader(new URL[]{new File(parts[1]).toURI().toURL()}, ClassLoader.getPlatformClassLoader());
            loader.loadClass("SandboxUi").getMethod("start", String.class).invoke(null, parts[0]);
        }
    }

    public static void start(String port) throws Exception {
        if (!System.getProperty("idea.config.path", "").contains("config_runIde")) throw new IllegalStateException("not a sandbox IDE");
        if (System.getProperties().get("sandbox-ui") instanceof HttpServer earlier) earlier.stop(0);
        var server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), Integer.parseInt(port)), 0);
        serve(server, "/windows", args -> onEdt(SandboxUi::windows));
        serve(server, "/tree", args -> onEdt(() -> tree(window(args))));
        serve(server, "/shot", args -> onEdt(() -> shot(window(args), args.get("file"))));
        serve(server, "/click", SandboxUi::click);
        serve(server, "/tip", args -> onEdt(() -> tip(find(window(args), args))));
        serve(server, "/key", args -> onEdt(() -> key(window(args), args.get("key"), args.getOrDefault("mods", ""))));
        serve(server, "/wheel", args -> onEdt(() -> wheel(window(args), args)));
        serve(server, "/hover", SandboxUi::hover);
        serve(server, "/type", args -> onEdt(() -> type(window(args), args.get("text"))));
        serve(server, "/drop", args -> onEdt(() -> drop(window(args), args)));
        serve(server, "/action", args -> onEdt(() -> action(window(args), args.get("id"))));
        serve(server, "/edit", SandboxUi::edit);
        serve(server, "/size", args -> onEdt(() -> {
            window(args).setSize(Integer.parseInt(args.get("width")), Integer.parseInt(args.get("height")));
            return "sized";
        }));
        serve(server, "/theme", args -> onEdt(() -> theme(args.get("name"))));
        serve(server, "/say", SandboxUi::say);
        serve(server, "/js", args -> onEdt(() -> js(window(args), Integer.parseInt(args.getOrDefault("nth", "0")), args.get("code"))));
        serve(server, "/folder", args -> onEdt(() -> folder(args.get("kind"), args.get("id"))));
        serve(server, "/cost", args -> cost(Double.parseDouble(args.getOrDefault("seconds", "5"))));
        serve(server, "/set", args -> onEdt(() -> set(window(args), args)));
        server.start();
        System.getProperties().put("sandbox-ui", server);
    }

    private static void serve(HttpServer server, String path, Command command) {
        server.createContext(path, exchange -> {
            String answer;
            int status = 200;
            try {
                // A web page can send a request here, but not this header without asking first.
                if (exchange.getRequestHeaders().getFirst(HEADER) == null) throw new IllegalArgumentException("no " + HEADER + " header: call it through ui.sh");
                answer = command.run(arguments(exchange));
            } catch (Throwable e) {
                answer = "ERROR " + (e.getCause() == null ? e : e.getCause());
                status = 400;
            }
            var bytes = (answer + "\n").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            try (var out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
    }

    private static Map<String, String> arguments(HttpExchange exchange) {
        var result = new HashMap<String, String>();
        var query = exchange.getRequestURI().getRawQuery();
        if (query == null) return result;
        for (var pair : query.split("&")) {
            var parts = pair.split("=", 2);
            result.put(parts[0], URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
        }
        return result;
    }

    /** What the IDE costs for some seconds: the processor time of the event thread and of the process, in shares of one core, and how long the event thread kept an event waiting. */
    private static String cost(double seconds) throws Exception {
        var threads = java.lang.management.ManagementFactory.getThreadMXBean();
        var process = (com.sun.management.OperatingSystemMXBean) java.lang.management.ManagementFactory.getOperatingSystemMXBean();
        long edt = onEdt(() -> Thread.currentThread().threadId());
        long begin = System.nanoTime(), edtBefore = threads.getThreadCpuTime(edt), processBefore = process.getProcessCpuTime();
        var waits = java.util.Collections.synchronizedList(new ArrayList<Long>());
        while (System.nanoTime() - begin < seconds * 1e9) {
            long posted = System.nanoTime();
            SwingUtilities.invokeLater(() -> waits.add(System.nanoTime() - posted));
            Thread.sleep(5);
        }
        double wall = System.nanoTime() - begin, edtShare = (threads.getThreadCpuTime(edt) - edtBefore) / wall, share = (process.getProcessCpuTime() - processBefore) / wall;
        onEdt(() -> null);
        var sorted = waits.stream().sorted().toList();
        return String.format(java.util.Locale.ROOT, "event thread %.1f%%, process %.1f%% of a core; an event waited %.1f ms (median), %.1f ms (99 of 100), %.1f ms (longest)",
            edtShare * 100, share * 100, sorted.get(sorted.size() / 2) / 1e6, sorted.get(sorted.size() * 99 / 100) / 1e6, sorted.getLast() / 1e6);
    }

    private static <T> T onEdt(Callable<T> work) throws Exception {
        var task = new FutureTask<>(work);
        SwingUtilities.invokeLater(task);
        return task.get(20, TimeUnit.SECONDS);
    }

    /** Showing windows, the newest last: a dialog or popup is the default target of every command. */
    private static List<Window> shown() {
        var result = new ArrayList<Window>();
        for (var w : Window.getWindows()) if (w.isShowing() && w.getWidth() > 1) result.add(w);
        return result;
    }

    private static Window window(Map<String, String> args) {
        var windows = shown();
        return windows.get(args.containsKey("w") ? Integer.parseInt(args.get("w")) : windows.size() - 1);
    }

    private static String windows() {
        var out = new StringBuilder();
        var all = shown();
        for (int i = 0; i < all.size(); i++) {
            var w = all.get(i);
            out.append(i).append(' ').append(w.getClass().getSimpleName()).append(' ').append(w.getWidth()).append('x').append(w.getHeight()).append(" '")
                .append(w instanceof java.awt.Frame f ? f.getTitle() : w instanceof java.awt.Dialog d ? d.getTitle() : "").append("'\n");
        }
        return out.toString();
    }

    /** What the component shows as text: a list or tree gives one target per row, any other component one. */
    private static List<Target> targets(Component c) {
        var result = new ArrayList<Target>();
        if (c instanceof JTree tree) {
            for (int i = 0; i < tree.getRowCount(); i++) {
                Rectangle r = tree.getRowBounds(i);
                var node = tree.getPathForRow(i).getLastPathComponent();
                var cell = tree.getCellRenderer().getTreeCellRendererComponent(tree, node, false, false, false, i, false);
                result.add(new Target(tree, new Point(r.x + Math.min(20, r.width / 2), r.y + r.height / 2), described(cell)));
            }
        } else if (c instanceof JList<?> list) {
            rows(list, result);
        } else {
            var text = described(c);
            if (!text.isBlank()) result.add(new Target(c, new Point(c.getWidth() / 2, c.getHeight() / 2), text));
        }
        return result;
    }

    private static <T> void rows(JList<T> list, List<Target> result) {
        for (int i = 0; i < list.getModel().getSize(); i++) {
            var value = list.getModel().getElementAt(i);
            var r = list.getCellBounds(i, i);
            var cell = list.getCellRenderer().getListCellRendererComponent(list, value, i, false, false);
            var text = allText(cell);
            result.add(new Target(list, new Point(r.x + r.width / 2, r.y + r.height / 2), text.isBlank() ? String.valueOf(value) : text));
        }
    }

    private static String allText(Component c) {
        var out = new StringBuilder(described(c));
        if (c instanceof Container box) for (var child : box.getComponents()) out.append(' ').append(allText(child));
        return out.toString().strip();
    }

    private static String described(Component c) {
        String text = switch (c) {
            case AbstractButton b -> b.getText();
            case JLabel l -> l.getText();
            case JTextComponent t -> t.getText();
            case JComboBox<?> b -> "[" + b.getSelectedItem() + "]";
            case JSpinner s -> "[" + s.getValue() + "]";
            default -> null;
        };
        if (text == null || text.isBlank()) text = c instanceof Accessible a && a.getAccessibleContext() != null ? a.getAccessibleContext().getAccessibleName() : null;
        if (text == null || text.isBlank()) text = c instanceof javax.swing.JComponent j ? j.getToolTipText() : null;
        return text == null ? "" : text.replaceAll("<[^>]+>", " ").replaceAll("\\s+", " ").strip();
    }

    private static void visit(Component c, List<Target> into) {
        if (!c.isShowing()) return;
        into.addAll(targets(c));
        if (c instanceof Container box) for (var child : box.getComponents()) visit(child, into);
    }

    private static List<Target> targetsIn(Window window) {
        var result = new ArrayList<Target>();
        for (var child : window.getComponents()) visit(child, result);
        return result;
    }

    private static String tree(Window window) {
        var out = new StringBuilder();
        for (var t : targetsIn(window)) {
            var at = SwingUtilities.convertPoint(t.component, t.at, window);
            var text = t.text.length() > 160 ? t.text.substring(0, 160) + "..." : t.text;
            out.append(at.x).append(',').append(at.y).append(' ').append(t.component.getClass().getSimpleName()).append(t.component.isEnabled() ? "" : " (disabled)").append(" | ").append(text).append('\n');
        }
        return out.toString();
    }

    private static String shot(Window window, String file) throws Exception {
        var image = new BufferedImage(window.getWidth(), window.getHeight(), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = image.createGraphics();
        window.paintAll(g);
        g.dispose();
        ImageIO.write(image, "png", new File(file));
        return image.getWidth() + "x" + image.getHeight();
    }

    /** text=<exact, else contained> [nth=0] or x=,y= in the window; button=right, count=2, drag=<pixels to the right between press and release>, dragDown=<pixels down>. The click is posted: a dialog it opens does not block the answer. */
    /** The tooltip of a component, a line per line of it. */
    private static String tip(Target target) {
        var text = target.component() instanceof javax.swing.JComponent c ? c.getToolTipText() : null;
        return text == null ? "no tooltip" : text.replace("<br>", "\n").replaceAll("<[^>]+>", "");
    }

    /** x=, y= in the window, or text= as for a click: the mouse comes there and stays, without a press. */
    private static String hover(Map<String, String> args) throws Exception {
        var target = onEdt(() -> listening(find(window(args), args)));
        var screen = onEdt(target.component::getLocationOnScreen);
        for (int type : new int[]{MouseEvent.MOUSE_ENTERED, MouseEvent.MOUSE_MOVED}) Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(event(target, screen, type, 0, 0, MouseEvent.NOBUTTON, false));
        return "over " + target.component.getClass().getSimpleName() + " '" + target.text + "'";
    }

    private static String click(Map<String, String> args) throws Exception {
        var first = onEdt(() -> listening(find(window(args), args)));
        var window = SwingUtilities.getWindowAncestor(first.component);
        var place = SwingUtilities.convertPoint(first.component, first.at, window);
        boolean right = "right".equals(args.get("button"));
        int count = Integer.parseInt(args.getOrDefault("count", "1"));
        var queue = Toolkit.getDefaultToolkit().getSystemEventQueue();
        int button = right ? MouseEvent.BUTTON3 : MouseEvent.BUTTON1;
        int drag = Integer.parseInt(args.getOrDefault("drag", "0"));
        int down = Integer.parseInt(args.getOrDefault("dragDown", "0"));
        int mask = right ? InputEvent.BUTTON3_DOWN_MASK : InputEvent.BUTTON1_DOWN_MASK;
        for (int n = 1; n <= count; n++) {
            // The click before may have put another component there, which a real mouse hits next.
            var target = n == 1 ? first : onEdt(() -> {
                var c = SwingUtilities.getDeepestComponentAt(window, place.x, place.y);
                return listening(new Target(c, SwingUtilities.convertPoint(window, place, c), first.text));
            });
            var screen = onEdt(() -> {
                // A popup's list takes its choice from the selection, which it moves only with a real mouse.
                if (!right && target.component instanceof JList<?> list) list.setSelectedIndex(list.locationToIndex(target.at));
                return target.component.getLocationOnScreen();
            });
            if (n == 1) for (int type : new int[]{MouseEvent.MOUSE_ENTERED, MouseEvent.MOUSE_MOVED}) queue.postEvent(event(target, screen, type, 0, 0, MouseEvent.NOBUTTON, false));
            queue.postEvent(event(target, screen, MouseEvent.MOUSE_PRESSED, mask, n, button, false));
            var end = new Target(target.component, new Point(target.at.x + drag, target.at.y + down), target.text);
            if (drag != 0 || down != 0) queue.postEvent(event(end, screen, MouseEvent.MOUSE_DRAGGED, mask, n, MouseEvent.NOBUTTON, false));
            queue.postEvent(event(end, screen, MouseEvent.MOUSE_RELEASED, 0, n, button, right));
            // As on Windows, where a press that moved further than the system's drag distance is no click.
            if (Math.abs(drag) <= 4 && Math.abs(down) <= 4) queue.postEvent(event(end, screen, MouseEvent.MOUSE_CLICKED, 0, n, button, false));
        }
        return "clicked " + first.component.getClass().getSimpleName() + " '" + first.text + "'";
    }

    /** The component a real click there reaches: the nearest one up that listens to the mouse. */
    private static Target listening(Target t) {
        Component c = t.component;
        while (c.getMouseListeners().length == 0 && !handlesMouseItself(c) && c.getParent() != null && !(c.getParent() instanceof Window)) c = c.getParent();
        return new Target(c, SwingUtilities.convertPoint(t.component, t.at, c), t.text);
    }

    /** The platform's link takes the mouse without a listener. */
    private static boolean handlesMouseItself(Component c) {
        for (Class<?> type = c.getClass(); type != null; type = type.getSuperclass()) if (type.getName().equals("com.intellij.ui.HyperlinkLabel")) return true;
        return false;
    }

    private static MouseEvent event(Target t, Point screen, int type, int modifiers, int count, int button, boolean popup) {
        return new MouseEvent(t.component, type, System.currentTimeMillis(), modifiers, t.at.x, t.at.y, screen.x + t.at.x, screen.y + t.at.y, count, popup, button);
    }

    private static Target find(Window window, Map<String, String> args) {
        if (args.containsKey("x")) {
            int x = Integer.parseInt(args.get("x")), y = Integer.parseInt(args.get("y"));
            var c = SwingUtilities.getDeepestComponentAt(window, x, y);
            return new Target(c, SwingUtilities.convertPoint(window, x, y, c), described(c));
        }
        var text = args.get("text");
        var all = targetsIn(window);
        var hits = all.stream().filter(t -> t.text.equals(text)).toList();
        if (hits.isEmpty()) hits = all.stream().filter(t -> t.text.contains(text)).toList();
        int nth = Integer.parseInt(args.getOrDefault("nth", "0"));
        if (nth >= hits.size()) throw new IllegalArgumentException("'" + text + "' is shown " + hits.size() + " times");
        var hit = hits.get(nth);
        if (hit.component instanceof javax.swing.JComponent j) j.scrollRectToVisible(new Rectangle(hit.at.x, hit.at.y, 1, 1));
        return hit;
    }

    /** key=<VK_ name without the prefix>, such as ESCAPE or ENTER, mods=<alt, ctrl, shift joined by +>, to what has the window's focus. */
    private static String key(Window window, String name, String mods) throws Exception {
        int held = 0;
        for (var mod : mods.split("\\+")) held |= switch (mod) {
            case "" -> 0;
            case "alt" -> InputEvent.ALT_DOWN_MASK;
            case "ctrl" -> InputEvent.CTRL_DOWN_MASK;
            case "shift" -> InputEvent.SHIFT_DOWN_MASK;
            default -> throw new IllegalArgumentException("no modifier " + mod);
        };
        int modifiers = held;
        // Past the IDE's shortcuts Swing pastes by itself, and that reads the clipboard of the machine, whatever stands in for it.
        if (held == InputEvent.CTRL_DOWN_MASK && name.equals("V") && !(window.getMostRecentFocusOwner() instanceof Component c && c.isFocusOwner()))
            throw new IllegalStateException("the window is not active, so Ctrl+V would paste the clipboard of the machine");
        int code = KeyEvent.class.getField("VK_" + name).getInt(null);
        char typed = code == KeyEvent.VK_ENTER || code == KeyEvent.VK_ESCAPE || code == KeyEvent.VK_DELETE ? (char) code : KeyEvent.CHAR_UNDEFINED;
        return keys(window, to -> List.of(
            scanned(new KeyEvent(to, KeyEvent.KEY_PRESSED, System.currentTimeMillis(), modifiers, code, typed)),
            scanned(new KeyEvent(to, KeyEvent.KEY_RELEASED, System.currentTimeMillis(), modifiers, code, typed))));
    }

    /** turns=<notches, up below 0> of the wheel over x, y of the window, mods as for a key; it goes the way of the real one, through the IDE's queue. */
    private static String wheel(Window window, Map<String, String> args) {
        int held = args.getOrDefault("mods", "").equals("ctrl") ? InputEvent.CTRL_DOWN_MASK : 0;
        int turns = Integer.parseInt(args.get("turns"));
        Toolkit.getDefaultToolkit().getSystemEventQueue().postEvent(new java.awt.event.MouseWheelEvent(window, MouseEvent.MOUSE_WHEEL, System.currentTimeMillis(), held,
            Integer.parseInt(args.get("x")), Integer.parseInt(args.get("y")), 0, false, java.awt.event.MouseWheelEvent.WHEEL_UNIT_SCROLL, 3, turns));
        return "turned " + turns;
    }

    /** A page in JCEF knows a key by the codes Windows gave it, which only events of the keyboard carry. */
    private static KeyEvent scanned(KeyEvent event) {
        int[] codes = Map.of(KeyEvent.VK_ESCAPE, new int[]{27, 1}, KeyEvent.VK_TAB, new int[]{9, 15}, KeyEvent.VK_ENTER, new int[]{13, 28},
            KeyEvent.VK_UP, new int[]{38, 72}, KeyEvent.VK_DOWN, new int[]{40, 80}, KeyEvent.VK_PAGE_UP, new int[]{33, 73}, KeyEvent.VK_PAGE_DOWN, new int[]{34, 81}).get(event.getKeyCode());
        if (codes == null) return event;
        set(event, "rawCode", codes[0]);
        set(event, "scancode", codes[1]);
        return event;
    }

    private static void set(KeyEvent event, String name, long value) {
        try {
            var field = KeyEvent.class.getDeclaredField(name);
            field.setAccessible(true);
            field.setLong(event, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** file=<path> dropped on the text field nth, as from a file manager; with as=text its text, which goes the way a paste does. The data only, no mouse and no clipboard. */
    private static String drop(Window window, Map<String, String> args) throws Exception {
        var fields = new ArrayList<Component>();
        fields(window, fields);
        var target = (javax.swing.JComponent) fields.get(Integer.parseInt(args.getOrDefault("nth", "0")));
        var file = new File(args.get("file"));
        if (!file.exists()) throw new IllegalArgumentException("no file " + file);
        Transferable data = "text".equals(args.get("as")) ? new java.awt.datatransfer.StringSelection(java.nio.file.Files.readString(file.toPath())) : new Transferable() {
            public DataFlavor[] getTransferDataFlavors() { return new DataFlavor[]{DataFlavor.javaFileListFlavor}; }
            public boolean isDataFlavorSupported(DataFlavor flavor) { return DataFlavor.javaFileListFlavor.equals(flavor); }
            public Object getTransferData(DataFlavor flavor) { return List.of(file); }
        };
        var support = new TransferHandler.TransferSupport(target, data);
        var handler = target.getTransferHandler();
        if (!handler.canImport(support)) throw new IllegalStateException(target.getClass().getSimpleName() + " does not take files");
        return "dropped: " + handler.importData(support);
    }

    /** id=<of an action of the IDE or a plugin>, run as if chosen in a menu of the window. */
    private static String action(Window window, String id) throws Exception {
        var type = Class.forName("com.intellij.openapi.actionSystem.ActionManager", true, ideLoader());
        var actionType = Class.forName("com.intellij.openapi.actionSystem.AnAction", true, ideLoader());
        var manager = type.getMethod("getInstance").invoke(null);
        var action = type.getMethod("getAction", String.class).invoke(manager, id);
        if (action == null) throw new IllegalArgumentException("no action " + id);
        Component from = window.getMostRecentFocusOwner() == null ? window : window.getMostRecentFocusOwner();
        type.getMethod("tryToExecute", actionType, InputEvent.class, Component.class, String.class, boolean.class).invoke(manager, action, null, from, "MainMenu", false);
        return "ran " + id;
    }

    /** file=<path, or a jar:// address> opened in a code editor with lines=<first-last> selected up to the start of the line after them; without lines the selection goes. project=<number> of the open project, 0 without it. */
    private static String edit(Map<String, String> args) throws Exception {
        var address = args.get("file").contains("://") ? args.get("file") : "file://" + args.get("file").replace('\\', '/');
        var files = ide("vfs.VirtualFileManager");
        // Off the EDT, where the IDE would log it as a slow operation.
        var file = files.getMethod("refreshAndFindFileByUrl", String.class).invoke(files.getMethod("getInstance").invoke(null), address);
        if (file == null) throw new IllegalArgumentException("no file " + address);
        return onEdt(() -> "opened " + address + edit(file, args));
    }

    private static String edit(Object file, Map<String, String> args) throws Exception {
        var managerType = ide("project.ProjectManager");
        var project = ((Object[]) managerType.getMethod("getOpenProjects").invoke(managerType.getMethod("getInstance").invoke(null)))[Integer.parseInt(args.getOrDefault("project", "0"))];
        var place = ide("fileEditor.OpenFileDescriptor").getConstructor(ide("project.Project"), ide("vfs.VirtualFile"), int.class, int.class).newInstance(project, file, 0, 0);
        var editors = ide("fileEditor.FileEditorManager");
        var editor = editors.getMethod("openTextEditor", ide("fileEditor.OpenFileDescriptor"), boolean.class).invoke(editors.getMethod("getInstance", ide("project.Project")).invoke(null, project), place, true);
        var selection = ide("editor.Editor").getMethod("getSelectionModel").invoke(editor);
        var selections = ide("editor.SelectionModel");
        if (!args.containsKey("lines")) {
            selections.getMethod("removeSelection").invoke(selection);
            return "";
        }
        var lines = args.get("lines").split("-");
        var document = ide("editor.Editor").getMethod("getDocument").invoke(editor);
        var start = ide("editor.Document").getMethod("getLineStartOffset", int.class);
        selections.getMethod("setSelection", int.class, int.class).invoke(selection, start.invoke(document, Integer.parseInt(lines[0]) - 1), start.invoke(document, Integer.parseInt(lines[lines.length - 1])));
        return ", selected: " + selections.getMethod("getSelectedText").invoke(selection);
    }

    private static Class<?> ide(String name) throws ClassNotFoundException {
        return Class.forName("com.intellij.openapi." + name, true, ideLoader());
    }

    /** name=<a theme as Settings lists it>, such as Light or Dark; an unknown one answers with the names. */
    private static String theme(String name) throws Exception {
        var type = Class.forName("com.intellij.ide.ui.LafManager", true, ideLoader());
        var manager = type.getMethod("getInstance").invoke(null);
        var themes = (Iterable<?>) ((kotlinSequence(type.getMethod("getInstalledThemes").invoke(manager))));
        var names = new ArrayList<String>();
        for (var theme : themes) {
            var info = Class.forName("com.intellij.ide.ui.laf.UIThemeLookAndFeelInfo", true, ideLoader());
            var called = (String) info.getMethod("getName").invoke(theme);
            names.add(called);
            if (!called.equals(name)) continue;
            type.getMethod("setCurrentLookAndFeel", info, boolean.class).invoke(manager, theme, false);
            type.getMethod("updateUI").invoke(manager);
            return "theme " + called;
        }
        throw new IllegalArgumentException("no theme '" + name + "', there are " + names);
    }

    private static ClassLoader ideLoader() {
        return shown().getFirst().getClass().getClassLoader();
    }

    private static Iterable<?> kotlinSequence(Object sequence) throws Exception {
        if (sequence instanceof Iterable<?> list) return list;
        var iterator = (java.util.Iterator<?>) Class.forName("kotlin.sequences.Sequence", true, ideLoader()).getMethod("iterator").invoke(sequence);
        return () -> cast(iterator);
    }

    @SuppressWarnings("unchecked")
    private static <T> java.util.Iterator<T> cast(java.util.Iterator<?> iterator) {
        return (java.util.Iterator<T>) iterator;
    }

    /** Types text into what has the window's focus, such as a session's terminal clicked before. */
    private static String type(Window window, String text) {
        // With no press before it, the terminal takes a typed character for the rest of the key it handled last.
        return keys(window, to -> text.chars().boxed().flatMap(c -> {
            int code = KeyEvent.getExtendedKeyCodeForChar(c);
            char typed = (char) c.intValue();
            return Stream.of(keyEvent(to, KeyEvent.KEY_PRESSED, code, typed), keyEvent(to, KeyEvent.KEY_TYPED, KeyEvent.VK_UNDEFINED, typed), keyEvent(to, KeyEvent.KEY_RELEASED, code, typed));
        }).toList());
    }

    private static KeyEvent keyEvent(Component to, int type, int code, char c) {
        return new KeyEvent(to, type, System.currentTimeMillis(), 0, code, c);
    }

    /** Java drops keys sent to a window that is not the active one, so the component is told it has the focus while it gets them. */
    private static String keys(Window window, Function<Component, List<KeyEvent>> events) {
        Component to = window.getMostRecentFocusOwner() == null ? window : window.getMostRecentFocusOwner();
        boolean inactive = !to.isFocusOwner();
        if (inactive && !to.getClass().getName().contains("erminal")) {
            // Swing's own components take keys only past the focus manager; the IDE's shortcuts do not see these.
            var focus = java.awt.KeyboardFocusManager.getCurrentKeyboardFocusManager();
            events.apply(to).forEach(e -> focus.redispatchEvent(to, e));
            return "sent to " + to.getClass().getSimpleName() + ", window inactive: IDE shortcuts do not work";
        }
        if (inactive) for (var l : to.getFocusListeners()) l.focusGained(new FocusEvent(to, FocusEvent.FOCUS_GAINED));
        var queue = Toolkit.getDefaultToolkit().getSystemEventQueue();
        events.apply(to).forEach(queue::postEvent);
        if (inactive) SwingUtilities.invokeLater(() -> {
            for (var l : to.getFocusListeners()) l.focusLost(new FocusEvent(to, FocusEvent.FOCUS_LOST));
        });
        return "sent to " + to.getClass().getSimpleName() + (inactive ? ", window inactive" : "");
    }

    /** session=<id> of a session open in a tab, text=<a prompt>; with no text it presses Enter there, or the terminal's keys=<down, up, enter, joined by +>. Goes the way of My Air's remote access. */
    private static String say(Map<String, String> args) throws Exception {
        var ofPlugin = onEdt(() -> shown().stream().map(SandboxUi::myAir).filter(Objects::nonNull).findFirst().orElseThrow(() -> new IllegalStateException("no window shows a part of My Air")));
        var type = ofPlugin.getClass().getClassLoader().loadClass("dev.myair.remote.RemoteService");
        var companion = type.getField("Companion").get(null);
        var service = companion.getClass().getMethod("getInstance").invoke(companion);
        var text = args.get("text");
        if (text != null) return String.valueOf(type.getMethod("reply", String.class, String.class).invoke(service, args.get("session"), text));
        var keys = Stream.of(args.getOrDefault("keys", "enter").split("\\+")).map(k -> switch (k) {
            case "down" -> "\u001b[B";
            case "up" -> "\u001b[A";
            case "enter" -> "\r";
            default -> throw new IllegalArgumentException("no key " + k);
        }).toList();
        var answers = new ArrayList<String>();
        for (var key : keys) {
            answers.add(String.valueOf(type.getMethod("sendKeys", String.class, String.class).invoke(service, args.get("session"), key)));
            // claude takes keys that come together for pasted text.
            Thread.sleep(300);
        }
        return String.join("\n", answers);
    }

    /** Runs code in the shown thread's page; the text it gives comes as a script error in the IDE's log, the page's only way to say something to it. */
    private static String js(Window window, int nth, String code) throws Exception {
        var views = new ArrayList<Component>();
        views(window, views);
        if (nth >= views.size()) throw new IllegalStateException("session views shown: " + views.size());
        var view = views.get(nth);
        var page = field(view, "page");
        var browser = field(page, "browser");
        var cef = browser.getClass().getMethod("getCefBrowser").invoke(browser);
        var run = cef.getClass().getMethod("executeJavaScript", String.class, String.class, int.class);
        run.setAccessible(true);
        run.invoke(cef, "mySessionPost(JSON.stringify({ type: 'scriptError', message: 'js: ' + (() => { return " + code + " })() }))", "", 0);
        return "ran, see idea.log";
    }

    private static void views(Component c, List<Component> into) {
        if (!c.isShowing()) return;
        if (c.getClass().getName().equals("dev.myair.sessionpage.SessionView")) into.add(c);
        else if (c instanceof Container box) for (var child : box.getComponents()) views(child, into);
    }

    private static Object field(Object owner, String name) throws Exception {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    /** Opens the tab of folder id, a kind=Plan, Review, Canvas or Bot: the tree's menu does not stay open in a window that is not active. */
    private static String folder(String kind, String id) throws Exception {
        var loader = shown().stream().map(SandboxUi::myAir).filter(Objects::nonNull).findFirst().orElseThrow(() -> new IllegalStateException("no window shows a part of My Air")).getClass().getClassLoader();
        var opener = loader.loadClass("dev.myair." + Map.of("Plan", "planview", "Review", "reviewview", "Canvas", "canvasview", "Bot", "botview").get(kind) + "." + kind + "Opener");
        var projectType = Class.forName("com.intellij.openapi.project.Project", true, ideLoader());
        var managerType = Class.forName("com.intellij.openapi.project.ProjectManager", true, ideLoader());
        var project = ((Object[]) managerType.getMethod("getOpenProjects").invoke(managerType.getMethod("getInstance").invoke(null)))[0];
        opener.getMethod("open", projectType, String.class).invoke(opener.getField("INSTANCE").get(null), project, id);
        return "opened " + kind + " " + id;
    }

    private static Component myAir(Component c) {
        if (c.getClass().getName().startsWith("dev.myair.")) return c;
        if (c instanceof Container box) for (var child : box.getComponents()) {
            var found = myAir(child);
            if (found != null) return found;
        }
        return null;
    }

    /** nth=<number of the text field, combo box or spinner in the window> value=<text, item or number>. */
    private static String set(Window window, Map<String, String> args) {
        var fields = new ArrayList<Component>();
        fields(window, fields);
        var field = fields.get(Integer.parseInt(args.get("nth")));
        var value = args.get("value");
        switch (field) {
            case JTextComponent t -> t.setText(value);
            case JSpinner s -> s.setValue(Integer.parseInt(value));
            case JComboBox<?> b -> {
                for (int i = 0; i < b.getItemCount(); i++) if (String.valueOf(b.getItemAt(i)).equals(value)) {
                    b.setSelectedIndex(i);
                    return "selected " + value;
                }
                if (!b.isEditable()) throw new IllegalArgumentException("no item '" + value + "'");
                b.setSelectedItem(value);
            }
            default -> throw new IllegalStateException("no field: " + field);
        }
        return "set " + field.getClass().getSimpleName();
    }

    private static void fields(Component c, List<Component> into) {
        if (!c.isShowing()) return;
        if (c instanceof JTextComponent t && t.isEditable() || c instanceof JSpinner || c instanceof JComboBox<?>) into.add(c);
        else if (c instanceof Container box) for (var child : box.getComponents()) fields(child, into);
    }
}
