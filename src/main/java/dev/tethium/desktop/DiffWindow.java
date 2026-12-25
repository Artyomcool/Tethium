package dev.tethium.desktop;

import com.fasterxml.jackson.databind.JsonNode;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.*;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.prefs.Preferences;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;

/** One edit of an agent in a window of its own: two columns or one, the rest of the file on demand, changes and search a key away. */
final class DiffWindow extends JFrame {
    private static final Preferences SAVED = Preferences.userNodeForPackage(DiffWindow.class).node("diff");
    private record Entry(JsonNode file, DiffModel model) {}
    final DiffCanvas canvas = new DiffCanvas();
    final JScrollPane scroll = new JScrollPane(canvas, JScrollPane.VERTICAL_SCROLLBAR_ALWAYS, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
    private final DiffCanvas.Overview overview = canvas.new Overview();
    private final JScrollBar sideways = new JScrollBar(JScrollBar.HORIZONTAL);
    private final DefaultListModel<Entry> files = new DefaultListModel<>();
    private final JList<Entry> list = new JList<>(files);
    private final JScrollPane listScroll = new JScrollPane(list);
    private final JTextArea header = new JTextArea("Загружаю…");
    private final JLabel counts = new JLabel(), place = new JLabel(), found = new JLabel(), note = new JLabel(" ");
    private final JTextField search = new JTextField(16);
    private final JToggleButton two = new JToggleButton("Два столбца"), one = new JToggleButton("Один столбец"), wrap = new JToggleButton("Перенос строк"), spaces = new JToggleButton("Без учёта пробелов"), all = new JToggleButton("Весь файл");
    private final JButton previous = Theme.button("↑", "Предыдущая правка (Shift+F7)", () -> canvas.step(-1)), next = Theme.button("↓", "Следующая правка (F7)", () -> canvas.step(1));
    private final JButton open, copy;
    private JsonNode step;
    private boolean adjusting;

    /** Opens at once and fills when the core has found the files. */
    static DiffWindow open(Window owner, String title, Callable<JsonNode> quick, Callable<JsonNode> full, Consumer<Path> openFile) {
        var window = new DiffWindow(owner, title, openFile); window.setVisible(true); window.load(quick, full); return window;
    }
    DiffWindow(Window owner, String title, Consumer<Path> openFile) {
        super(title); setDefaultCloseOperation(DISPOSE_ON_CLOSE); if (owner != null) setIconImages(owner.getIconImages());
        open = Theme.button("Открыть файл", "Открыть нынешний файл в программе по умолчанию", () -> { var entry = list.getSelectedValue(); if (entry != null) openFile.accept(Path.of(target(entry.file))); });
        copy = Theme.button("Копировать дифф", "Скопировать всю правку текстом", () -> { if (step != null) Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(step.path("command").asText()), null); });
        var group = new ButtonGroup(); group.add(two); group.add(one); boolean split = SAVED.getBoolean("split", true); (split ? two : one).setSelected(true); wrap.setSelected(SAVED.getBoolean("wrap", true)); spaces.setSelected(SAVED.getBoolean("spaces", false));
        canvas.setSplit(split); canvas.setWrap(wrap.isSelected()); canvas.setFontSize(SAVED.getInt("font", 13));
        two.addActionListener(e -> split(true)); one.addActionListener(e -> split(false));
        wrap.addActionListener(e -> { canvas.setWrap(wrap.isSelected()); SAVED.putBoolean("wrap", wrap.isSelected()); }); all.addActionListener(e -> canvas.setEverything(all.isSelected()));
        spaces.addActionListener(e -> { SAVED.putBoolean("spaces", spaces.isSelected()); if (step != null) show(step); });
        all.setToolTipText("Показать файл целиком, а не только места правок"); spaces.setToolTipText("Не считать правкой строки, где изменились только пробелы и отступы");
        for (var toggle : List.of(two, one, wrap, spaces, all)) { toggle.setFocusable(false); toggle.setMargin(new Insets(3, 8, 3, 8)); }
        search.putClientProperty("JTextField.placeholderText", "Поиск (Ctrl+F)"); search.putClientProperty("JTextField.showClearButton", true);
        search.getDocument().addDocumentListener(new DocumentListener() { public void insertUpdate(DocumentEvent e) { canvas.find(search.getText()); } public void removeUpdate(DocumentEvent e) { canvas.find(search.getText()); } public void changedUpdate(DocumentEvent e) {} });
        search.registerKeyboardAction(e -> canvas.nextMatch(1), KeyStroke.getKeyStroke("ENTER"), JComponent.WHEN_FOCUSED); search.registerKeyboardAction(e -> canvas.nextMatch(-1), KeyStroke.getKeyStroke("shift ENTER"), JComponent.WHEN_FOCUSED);

        var tools = new JPanel(); tools.setLayout(new BoxLayout(tools, BoxLayout.X_AXIS)); tools.setBorder(new EmptyBorder(8, 12, 4, 12));
        for (var part : new Component[]{two, one, gap(12), wrap, spaces, all, gap(12), previous, next, gap(6), place, Box.createHorizontalGlue(), found, gap(6), search, gap(12), open, copy}) { tools.add(part); if (part instanceof AbstractButton) tools.add(gap(4)); }
        search.setMaximumSize(new Dimension(220, 32)); place.setForeground(Theme.MUTED); found.setForeground(Theme.MUTED); note.setForeground(Theme.MUTED);
        header.setEditable(false); header.setOpaque(false); header.setLineWrap(true); header.setBorder(null); header.setFont(UIManager.getFont("defaultFont"));
        var title2 = new JPanel(new BorderLayout(12, 0)); title2.setBorder(new EmptyBorder(4, 12, 2, 12)); title2.add(header); title2.add(counts, BorderLayout.EAST);
        note.setBorder(new EmptyBorder(0, 12, 6, 12));
        var top = new JPanel(); top.setLayout(new BoxLayout(top, BoxLayout.Y_AXIS)); for (var row : new JComponent[]{tools, title2, note}) { row.setAlignmentX(0); top.add(row); }
        scroll.setBorder(null); scroll.getViewport().setBackground(Theme.SIDEBAR); scroll.getViewport().setScrollMode(JViewport.SIMPLE_SCROLL_MODE); scroll.setWheelScrollingEnabled(false);
        scroll.getViewport().addChangeListener(e -> refresh());
        scroll.addMouseWheelListener(e -> {
            if (e.isControlDown()) { font(canvas.fontSize() - (int) Math.signum(e.getPreciseWheelRotation())); return; }
            if (e.isShiftDown()) { canvas.setOffset(canvas.offset() + (int) Math.round(e.getPreciseWheelRotation() * 8)); return; }
            canvas.forgetChosen(); var bar = scroll.getVerticalScrollBar(); bar.setValue(bar.getValue() + (int) Math.round(e.getPreciseWheelRotation() * canvas.getScrollableUnitIncrement(null, 0, 0) * 1.5));
        });
        sideways.addAdjustmentListener(e -> { if (!adjusting) canvas.setOffset(e.getValue()); });
        var middle = new JPanel(new BorderLayout()); middle.add(scroll); middle.add(overview, BorderLayout.EAST); middle.add(sideways, BorderLayout.SOUTH);
        list.setSelectionMode(ListSelectionModel.SINGLE_SELECTION); list.setBackground(Theme.SIDEBAR); list.setCellRenderer(new FileRenderer()); list.addListSelectionListener(e -> { if (!e.getValueIsAdjusting()) choose(); });
        listScroll.setBorder(null); listScroll.setPreferredSize(new Dimension(260, 100)); listScroll.setVisible(false);
        add(top, BorderLayout.NORTH); add(listScroll, BorderLayout.WEST); add(middle); canvas.changed = this::refresh;

        key("F7", () -> canvas.step(1)); key("shift F7", () -> canvas.step(-1)); key("F3", () -> canvas.nextMatch(1)); key("shift F3", () -> canvas.nextMatch(-1));
        key("control F", () -> { String selected = canvas.selectedText(); if (!selected.isEmpty() && !selected.contains("\n")) search.setText(selected); search.requestFocusInWindow(); search.selectAll(); });
        key("ESCAPE", () -> { if (search.isFocusOwner() || !search.getText().isEmpty()) { search.setText(""); canvas.requestFocusInWindow(); } else dispose(); });
        key("control EQUALS", () -> font(canvas.fontSize() + 1)); key("control ADD", () -> font(canvas.fontSize() + 1)); key("control MINUS", () -> font(canvas.fontSize() - 1)); key("control SUBTRACT", () -> font(canvas.fontSize() - 1)); key("control 0", () -> font(13));
        key("control PAGE_DOWN", () -> file(1)); key("control PAGE_UP", () -> file(-1));
        canvasKey("DOWN", 1, false); canvasKey("UP", -1, false); canvasKey("PAGE_DOWN", 1, true); canvasKey("SPACE", 1, true); canvasKey("PAGE_UP", -1, true);
        canvas.registerKeyboardAction(e -> canvas.scrollTo(0), KeyStroke.getKeyStroke("control HOME"), JComponent.WHEN_FOCUSED); canvas.registerKeyboardAction(e -> canvas.scrollTo(Integer.MAX_VALUE), KeyStroke.getKeyStroke("control END"), JComponent.WHEN_FOCUSED);
        var screen = (owner == null ? GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration() : owner.getGraphicsConfiguration()).getBounds();
        setMinimumSize(new Dimension(700, 400)); setSize(Math.min(screen.width - 60, SAVED.getInt("width", 1500)), Math.min(screen.height - 80, SAVED.getInt("height", 950))); setLocationRelativeTo(owner);
        addWindowListener(new WindowAdapter() { @Override public void windowClosed(WindowEvent e) { if ((getExtendedState() & MAXIMIZED_BOTH) == 0) { SAVED.putInt("width", getWidth()); SAVED.putInt("height", getHeight()); } } });
        refresh();
    }
    private static Component gap(int width) { return Box.createHorizontalStrut(width); }
    private void key(String stroke, Runnable action) { getRootPane().registerKeyboardAction(e -> action.run(), KeyStroke.getKeyStroke(stroke), JComponent.WHEN_IN_FOCUSED_WINDOW); }
    private void canvasKey(String stroke, int direction, boolean page) {
        canvas.registerKeyboardAction(e -> { canvas.forgetChosen(); var bar = scroll.getVerticalScrollBar(); var view = scroll.getViewport().getViewRect(); bar.setValue(bar.getValue() + direction * (page ? canvas.getScrollableBlockIncrement(view, 0, 0) : canvas.getScrollableUnitIncrement(view, 0, 0))); }, KeyStroke.getKeyStroke(stroke), JComponent.WHEN_FOCUSED);
    }
    private void split(boolean value) { canvas.setSplit(value); SAVED.putBoolean("split", value); }
    private void font(int size) { canvas.setFontSize(size); SAVED.putInt("font", canvas.fontSize()); }
    private void file(int direction) { if (files.size() > 1) list.setSelectedIndex(Math.floorMod(list.getSelectedIndex() + direction, files.size())); }

    /** What is found at once is shown at once; versions in git are looked through with the window already open. */
    private void load(Callable<JsonNode> quick, Callable<JsonNode> full) {
        Thread.ofVirtual().start(() -> { try {
            var answer = quick.call(); show(answer); boolean left = false; for (var file : answer.path("files")) left |= file.path("gitLeft").asBoolean();
            if (left) { JsonNode complete; try { complete = full.call(); } catch (Exception e) { for (var file : answer.path("files")) ((com.fasterxml.jackson.databind.node.ObjectNode) file).remove("gitLeft"); complete = answer; } show(complete); }
        } catch (Exception e) { SwingUtilities.invokeLater(() -> { header.setText("Не удалось открыть правку: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage())); refresh(); }); } });
    }
    /** Comparing may take a moment for a huge file, so it is done off the window's thread. */
    void show(JsonNode answer) {
        boolean ignore = spaces.isSelected();
        Thread.ofVirtual().start(() -> {
            var entries = new ArrayList<Entry>(); String failure = "";
            try { for (var file : answer.path("files")) entries.add(new Entry(file, DiffModel.of(file, ignore))); if (entries.isEmpty()) failure = "Ядро не прислало файлы этой правки: обновите Tethium на компьютере, где работают агенты."; } catch (RuntimeException e) { failure = "Не удалось сравнить файлы: " + e; }
            String problem = failure; SwingUtilities.invokeLater(() -> {
                step = answer; int selected = Math.max(0, list.getSelectedIndex()); files.clear(); entries.forEach(files::addElement); listScroll.setVisible(entries.size() > 1); revalidate();
                if (!problem.isEmpty()) { header.setText(problem); refresh(); return; }
                list.setSelectedIndex(Math.min(selected, entries.size() - 1)); choose(); canvas.requestFocusInWindow();
            });
        });
    }
    private Entry chosen;
    private void choose() {
        var entry = list.getSelectedValue(); if (entry == null || entry == chosen) return; chosen = entry; var file = entry.file; String kind = file.path("kind").asText(), moved = file.path("movedTo").asText();
        header.setText((kind.equals("add") ? "Новый файл  " : kind.equals("delete") ? "Удалён  " : "") + file.path("path").asText() + (moved.isBlank() ? "" : "  →  " + moved));
        counts.setText("<html><font color='#7ee2a0'>+" + entry.model.added + "</font>&nbsp;&nbsp;<font color='#ff9a9a'>−" + entry.model.removed + "</font></html>");
        note.setText(note(file) + (step.path("output").asText().isBlank() ? "" : "  Правка не выполнена: " + step.path("output").asText().strip().replaceAll("\\s+", " ")));
        note.setToolTipText(step.path("output").asText().isBlank() ? null : step.path("output").asText()); all.setEnabled(entry.model.whole); open.setEnabled(!kind.equals("delete")); canvas.show(entry.model); refresh();
    }
    /** Where the lines around the edit come from, when that is not the file of that very moment. */
    private static String note(JsonNode file) {
        return switch (file.path("source").asText()) {
            case "then" -> "Файл вокруг правки восстановлен по нынешней версии на диске.";
            case "now" -> "Строки вокруг правки взяты из нынешнего файла: с тех пор они могли измениться.";
            case "git" -> "Строки вокруг правки взяты из коммита " + file.path("version").asText() + ".";
            case "none" -> file.path("gitLeft").asBoolean() ? "Пока виден только сохранённый кусок правки: ищу файл того времени в git…" : "Файл того времени найти не удалось: виден только сохранённый кусок правки.";
            default -> " ";
        };
    }
    private static String target(JsonNode file) { String moved = file.path("movedTo").asText(); return moved.isBlank() ? file.path("path").asText() : moved; }
    private void refresh() {
        int count = canvas.blockCount(), now = canvas.currentBlock(); place.setText(count == 0 ? chosen == null ? "" : "Правок нет" : "Правка " + (Math.max(0, now) + 1) + " из " + count); previous.setEnabled(count > 0); next.setEnabled(count > 0);
        found.setText(canvas.matchLabel()); overview.repaint(); int most = canvas.maxOffset(); adjusting = true; sideways.setVisible(most > 0); sideways.setValues(canvas.offset(), canvas.visibleColumns(), 0, most + canvas.visibleColumns()); sideways.setUnitIncrement(4); sideways.setBlockIncrement(canvas.visibleColumns() / 2); adjusting = false;
    }
    private static final class FileRenderer extends DefaultListCellRenderer {
        @Override public Component getListCellRendererComponent(JList<?> list, Object value, int index, boolean selected, boolean focus) {
            var entry = (Entry) value; String path = target(entry.file).replace('\\', '/'); int slash = path.lastIndexOf('/');
            var label = (JLabel) super.getListCellRendererComponent(list, "", index, selected, focus);
            label.setText("<html>" + Theme.escape(path.substring(slash + 1)) + "&nbsp; <font color='#7ee2a0'>+" + entry.model.added + "</font> <font color='#ff9a9a'>−" + entry.model.removed + "</font></html>"); label.setToolTipText(path); label.setBorder(new EmptyBorder(6, 12, 6, 8)); return label;
        }
    }
}
