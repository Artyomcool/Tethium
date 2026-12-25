package dev.tethium.desktop;

import dev.tethium.core.DiffText;
import java.awt.*;
import java.awt.datatransfer.StringSelection;
import java.awt.event.*;
import java.awt.font.FontRenderContext;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.swing.*;

/** Paints a DiffModel in two columns or one. Only what is on the screen is painted, so a file of a hundred thousand lines scrolls freely. */
final class DiffCanvas extends JComponent implements Scrollable {
    private static final int CONTEXT = 3, STEP = 20, PAD = 8;
    private static final Color ADDED_WORD = new Color(0x2f6e49), REMOVED_WORD = new Color(0x7d3740), FILLER = new Color(0x1e1f22), GAP = new Color(0x262a33), GAP_HOVER = new Color(0x313747),
            SELECTION = new Color(0x3f5a8f), FOUND = new Color(0x6b5a1e), FOUND_NOW = new Color(0xa8842a);
    private static final Map<?, ?> SMOOTH = (Map<?, ?>) Toolkit.getDefaultToolkit().getDesktopProperty("awt.font.desktophints");
    private enum Kind { SAME, PAIR, OLD, NEW, GAP, BREAK }
    /** What one line of the screen shows: a row of the model, or a folded range from..to. */
    private record Line(Kind kind, int from, int to) {}
    private record Place(int line, int column) {}
    private record Match(int row, int side, int from, int to) {}

    private DiffModel model = new DiffModel("", List.of(), List.of(), false);
    private final BitSet shown = new BitSet();
    private List<Line> lines = List.of();
    private int[] tops = {0};
    private boolean split = true, wrap = true, everything;
    private int fontSize = 13, lineHeight = 18, ascent = 14, gutter = 40, offset, longest;
    private double charWidth = 7;
    private Font font;
    private int selectionSide; private Place anchor, caret;
    private int hoverLine = -1, hoverButton = -1;
    private String query = ""; private List<Match> matches = List.of(); private Map<Long, List<Match>> matchesByRow = Map.of(); private int match = -1;
    Runnable changed = () -> {};

    DiffCanvas() {
        setOpaque(true); setBackground(Theme.SIDEBAR); setFocusable(true); setFontSize(13);
        var mouse = new MouseAdapter() {
            @Override public void mousePressed(MouseEvent e) {
                requestFocusInWindow(); if (e.isPopupTrigger()) { popup(e); return; } if (!SwingUtilities.isLeftMouseButton(e)) return;
                int line = lineAt(e.getY()); if (line < 0) return;
                if (lines.get(line).kind == Kind.GAP) { expand(line, Math.max(0, buttonAt(line, e.getX()))); return; }
                int side = sideAt(e.getX()); var place = placeAt(e.getX(), e.getY(), side); if (place == null) return;
                if (e.isShiftDown() && anchor != null && side == selectionSide) caret = place;
                else { selectionSide = side; anchor = caret = place; }
                String text = text(place.line, side);
                if (e.getClickCount() == 2 && text != null) { int from = Math.min(place.column, text.length()), to = from; while (from > 0 && DiffModel.word(text.charAt(from - 1))) from--; while (to < text.length() && DiffModel.word(text.charAt(to))) to++; anchor = new Place(place.line, from); caret = new Place(place.line, to); }
                if (e.getClickCount() >= 3 && text != null) { anchor = new Place(place.line, 0); caret = new Place(place.line, text.length()); }
                repaint();
            }
            @Override public void mouseReleased(MouseEvent e) { if (e.isPopupTrigger()) popup(e); }
            @Override public void mouseDragged(MouseEvent e) {
                if (anchor == null || !SwingUtilities.isLeftMouseButton(e)) return;
                scrollRectToVisible(new Rectangle(0, e.getY(), 1, 1)); var place = placeAt(e.getX(), e.getY(), selectionSide); if (place != null) { caret = place; repaint(); }
            }
            @Override public void mouseMoved(MouseEvent e) {
                int line = lineAt(e.getY()); boolean gap = line >= 0 && lines.get(line).kind == Kind.GAP; int button = gap ? Math.max(0, buttonAt(line, e.getX())) : -1;
                setCursor(Cursor.getPredefinedCursor(gap ? Cursor.HAND_CURSOR : e.getX() % Math.max(1, paneWidth()) < textLeft() ? Cursor.DEFAULT_CURSOR : Cursor.TEXT_CURSOR));
                if (!gap) line = -1; if (line != hoverLine || button != hoverButton) { hoverLine = line; hoverButton = button; repaint(); }
            }
            @Override public void mouseExited(MouseEvent e) { if (hoverLine >= 0) { hoverLine = -1; repaint(); } }
        };
        addMouseListener(mouse); addMouseMotionListener(mouse);
        addComponentListener(new ComponentAdapter() { @Override public void componentResized(ComponentEvent e) { if (wrap) keepingTop(DiffCanvas.this::measure); else changed.run(); } });
        key("control C", this::copy); key("control A", this::selectAll);
    }
    private void key(String stroke, Runnable action) {
        getInputMap(WHEN_FOCUSED).put(KeyStroke.getKeyStroke(stroke), stroke); getActionMap().put(stroke, new AbstractAction() { @Override public void actionPerformed(ActionEvent e) { action.run(); } });
    }
    private void popup(MouseEvent e) {
        var menu = new JPopupMenu(); var copy = menu.add("Копировать"); copy.setEnabled(anchor != null && !anchor.equals(caret)); copy.addActionListener(x -> copy()); menu.add("Выделить всё на этой стороне").addActionListener(x -> { selectionSide = sideAt(e.getX()); selectAll(); });
        menu.show(this, e.getX(), e.getY());
    }

    void show(DiffModel model) {
        this.model = model; offset = 0; chosenBlock = 0; anchor = caret = null; fold(); longest = 0; int most = 0;
        for (var side : List.of(model.left, model.right)) { for (String s : side.text) longest = Math.max(longest, s.length()); for (int n : side.numbers) most = Math.max(most, n); }
        digits = Math.max(3, String.valueOf(most).length()); resetWidths(); rebuild(); find(query); if (getParent() instanceof JViewport) scrollTo(0);
    }
    private int digits = 3;
    private void resetWidths() { gutter = (int) Math.ceil(digits * charWidth) + 12; }
    private void fold() {
        shown.clear(); if (everything) { shown.set(0, model.rows.size()); return; }
        for (var block : model.blocks) shown.set(Math.max(0, block[0] - CONTEXT), Math.min(model.rows.size(), block[1] + CONTEXT));
        // In a fragment every known line is worth showing; a gap of two lines takes no less room than the lines.
        if (!model.whole) shown.set(0, model.rows.size());
        for (int from = shown.nextClearBit(0); from < model.rows.size(); ) { int to = shown.nextSetBit(from); if (to < 0) to = model.rows.size(); if (to - from <= 2) shown.set(from, to); from = shown.nextClearBit(to); }
    }
    void setSplit(boolean value) { if (split == value) return; split = value; int row = topRow(); anchor = caret = null; rebuild(); scrollTo(yOfRow(row)); }
    void setWrap(boolean value) { if (wrap == value) return; wrap = value; offset = 0; keepingTop(this::measure); }
    void setEverything(boolean value) { if (everything == value) return; everything = value; int row = currentRow(); int before = yOfRow(row) - viewTop(); anchor = caret = null; fold(); rebuild(); scrollTo(yOfRow(row) - before); }
    int fontSize() { return fontSize; }
    void setFontSize(int size) {
        fontSize = Math.max(9, Math.min(28, size)); font = new Font("Consolas", Font.PLAIN, fontSize); if (!font.getFamily().equals("Consolas")) font = new Font(Font.MONOSPACED, Font.PLAIN, fontSize);
        var context = new FontRenderContext(null, true, true); charWidth = font.getStringBounds("m".repeat(100), context).getWidth() / 100; var metrics = font.getLineMetrics("Щg", context);
        lineHeight = (int) Math.ceil(metrics.getHeight()) + 3; ascent = (int) Math.ceil(metrics.getAscent()) + 1; resetWidths(); keepingTop(this::measure);
    }

    // ---- layout
    private void rebuild() {
        var list = new ArrayList<Line>(); int size = model.rows.size();
        for (int row = 0; row < size; ) {
            if (!shown.get(row)) { int to = shown.nextSetBit(row); if (to < 0) to = size; list.add(new Line(Kind.GAP, row, to)); row = to; continue; }
            if (model.breaks.get(row)) list.add(new Line(Kind.BREAK, row, row));
            var r = model.rows.get(row); if (!r.changed()) { list.add(new Line(Kind.SAME, row, row + 1)); row++; continue; }
            int end = Math.min(model.blocks.get(r.block())[1], shown.nextClearBit(row));
            if (split) for (; row < end; row++) list.add(new Line(Kind.PAIR, row, row + 1));
            else { for (int i = row; i < end; i++) if (model.rows.get(i).left() >= 0) list.add(new Line(Kind.OLD, i, i + 1)); for (int i = row; i < end; i++) if (model.rows.get(i).right() >= 0) list.add(new Line(Kind.NEW, i, i + 1)); row = end; }
        }
        lines = list; hoverLine = -1; measure();
    }
    private int paneWidth() { return split ? getWidth() / 2 : getWidth(); }
    private int textLeft() { return (split ? gutter : 2 * gutter) + 18; }
    private int columns() { return Math.max(10, (int) ((paneWidth() - textLeft() - PAD) / charWidth)); }
    private void measure() {
        tops = new int[lines.size() + 1]; int columns = columns();
        for (int i = 0; i < lines.size(); i++) {
            var line = lines.get(i); int height = lineHeight;
            if (line.kind == Kind.GAP || line.kind == Kind.BREAK) height = lineHeight + 8;
            else if (wrap) { int longer = 0; for (int side = 0; side < 2; side++) { String text = text(i, side); if (text != null) longer = Math.max(longer, text.length()); } height *= Math.max(1, (longer + columns - 1) / columns); }
            tops[i + 1] = tops[i] + height;
        }
        revalidate(); repaint(); changed.run();
    }
    /** Which index of the row's text this line shows on a side; in one column both sides are the same column. */
    private int index(Line line, int side) {
        if (line.kind == Kind.GAP || line.kind == Kind.BREAK) return -1; var row = model.rows.get(line.from);
        return switch (line.kind) { case OLD -> row.left(); case NEW -> row.right(); default -> !split || side == 1 ? row.right() : row.left(); };
    }
    private DiffModel.Side version(Line line, int side) { return line.kind == Kind.OLD || line.kind != Kind.NEW && split && side == 0 ? model.left : model.right; }
    private String text(int line, int side) { var l = lines.get(line); int index = index(l, side); return index < 0 ? null : version(l, side).text.get(index); }
    private int lineAt(int y) { if (lines.isEmpty() || y < 0 || y >= tops[lines.size()]) return -1; int at = Arrays.binarySearch(tops, y); return at >= 0 ? Math.min(at, lines.size() - 1) : -at - 2; }
    private int yOfRow(int row) { for (int i = 0; i < lines.size(); i++) if (lines.get(i).to > row || lines.get(i).from == row && lines.get(i).kind != Kind.BREAK) return tops[i]; return tops[lines.size()]; }
    private int topRow() { int line = lineAt(viewTop()); return line < 0 ? 0 : lines.get(line).from; }
    int viewTop() { return getParent() instanceof JViewport viewport ? viewport.getViewPosition().y : 0; }
    private int viewHeight() { return getParent() instanceof JViewport viewport ? viewport.getHeight() : getHeight(); }
    int contentHeight() { return tops[lines.size()]; }
    void scrollTo(int y) {
        if (!(getParent() instanceof JViewport viewport)) return; setSize(getWidth(), Math.max(viewport.getHeight(), contentHeight()));
        viewport.setViewPosition(new Point(0, Math.max(0, Math.min(y, contentHeight() - viewport.getHeight()))));
    }
    private void keepingTop(Runnable change) {
        int line = lineAt(viewTop()), inside = line < 0 ? 0 : viewTop() - tops[line], height = line < 0 ? 1 : tops[line + 1] - tops[line]; change.run();
        if (line >= 0 && line < lines.size()) scrollTo(tops[line] + (int) ((long) inside * (tops[line + 1] - tops[line]) / Math.max(1, height)));
    }
    /** Sideways scrolling of long lines when they are not wrapped, in columns. */
    int offset() { return offset; }
    int maxOffset() { return wrap ? 0 : Math.max(0, longest - columns() + 4); }
    int visibleColumns() { return columns(); }
    void setOffset(int value) { value = Math.max(0, Math.min(value, maxOffset())); if (value != offset) { offset = value; repaint(); changed.run(); } }

    // ---- folded parts
    private static final int MORE_BELOW = 1, MORE_ABOVE = 2;
    private record Button(String text, int action) {}
    private List<Button> buttons(Line gap) {
        int size = gap.to - gap.from; var buttons = new ArrayList<Button>(); boolean first = gap.from == 0, last = gap.to == model.rows.size();
        buttons.add(new Button("Показать " + size + " " + plural(size), 0));
        if (size > STEP) { if (!first) buttons.add(new Button("↓ ещё " + STEP, MORE_BELOW)); if (!last) buttons.add(new Button("↑ ещё " + STEP, MORE_ABOVE)); }
        return buttons;
    }
    static String plural(int n) { return n % 10 == 1 && n % 100 != 11 ? "строку" : n % 10 >= 2 && n % 10 <= 4 && (n % 100 < 12 || n % 100 > 14) ? "строки" : "строк"; }
    private int buttonWidth(Button button) { return getFontMetrics(getFont()).stringWidth(button.text) + 20; }
    /** The action of the button under the pointer; -1 beside them. */
    private int buttonAt(int line, int x) { int left = PAD; for (var button : buttons(lines.get(line))) { int width = buttonWidth(button); if (x >= left && x < left + width) return button.action; left += width + 4; } return -1; }
    private void expand(int line, int action) {
        var gap = lines.get(line); int y = tops[line] - viewTop(); anchor = caret = null;
        // The folded line stays under the pointer, so it can be clicked again and again.
        if (action == MORE_BELOW) { shown.set(gap.from, Math.min(gap.to, gap.from + STEP)); rebuild(); scrollTo(yOfRow(Math.min(gap.to - 1, gap.from + STEP)) - y); }
        else if (action == MORE_ABOVE) { shown.set(Math.max(gap.from, gap.to - STEP), gap.to); int top = viewTop(); rebuild(); scrollTo(top); }
        else { shown.set(gap.from, gap.to); int top = viewTop(); boolean above = gap.from == 0; int next = gap.to; rebuild(); scrollTo(above && next < model.rows.size() ? yOfRow(next) - y - lineHeight - 8 : top); }
    }
    /** The nearest less indented line above the folded part's end: usually the method or class the next lines belong to. */
    private String heading(Line gap) {
        if (gap.to >= model.rows.size() || !model.whole) return ""; int indent = -1;
        for (int row = gap.to; row < Math.min(model.rows.size(), gap.to + 8) && indent < 0; row++) { var r = model.rows.get(row); if (r.right() >= 0 && !model.right.text.get(r.right()).isBlank()) indent = DiffModel.indent(model.right.text.get(r.right())); }
        for (int row = gap.to - 1; row >= Math.max(0, gap.to - 3000) && indent > 0; row--) {
            var r = model.rows.get(row); if (r.right() < 0) continue; String text = model.right.text.get(r.right()); String line = text.strip();
            if (line.length() > 3 && DiffModel.indent(text) < indent && Character.isLetter(line.charAt(0)) && !line.startsWith("else")) return row < gap.from ? "" : line.length() > 140 ? line.substring(0, 140) + "…" : line;
        }
        return "";
    }

    // ---- going around
    private int blockY(int block) { return yOfRow(model.blocks.get(block)[0]); }
    /** The change at the reading line, a third down the screen; -1 above the first. */
    int currentBlock() {
        // The one gone to with the arrows stays current while it is on the screen: near the end it may never reach the reading line.
        if (chosenBlock >= 0 && chosenBlock < model.blocks.size()) { int y = blockY(chosenBlock); if (y >= viewTop() && y < viewTop() + viewHeight()) return chosenBlock; }
        if (viewTop() + viewHeight() >= contentHeight() - 1) return model.blocks.size() - 1;
        int read = viewTop() + viewHeight() / 3 + 1, current = -1; for (int i = 0; i < model.blocks.size(); i++) if (blockY(i) <= read) current = i; else break;
        return current;
    }
    private int chosenBlock = -1;
    private int currentRow() { int block = currentBlock(); return block >= 0 ? model.blocks.get(block)[0] : topRow(); }
    int blockCount() { return model.blocks.size(); }
    void goToBlock(int block) { if (model.blocks.isEmpty()) return; chosenBlock = Math.floorMod(block, model.blocks.size()); scrollTo(blockY(chosenBlock) - viewHeight() / 4); changed.run(); repaint(); }
    void forgetChosen() { chosenBlock = -1; }
    void step(int direction) { int now = currentBlock(); goToBlock(now < 0 ? direction > 0 ? 0 : -1 : now + direction); }

    // ---- search
    void find(String text) {
        query = text; var found = new ArrayList<Match>(); var byRow = new HashMap<Long, List<Match>>(); String wanted = text.toLowerCase(Locale.ROOT);
        if (!wanted.isEmpty()) for (int row = 0; row < model.rows.size() && found.size() < 20000; row++) {
            var r = model.rows.get(row);
            for (int side = r.changed() ? 0 : 1; side < 2; side++) {
                int index = side == 0 ? r.left() : r.right(); if (index < 0) continue; String line = (side == 0 ? model.left : model.right).text.get(index).toLowerCase(Locale.ROOT);
                for (int at = line.indexOf(wanted); at >= 0; at = line.indexOf(wanted, at + wanted.length())) { var m = new Match(row, side, at, at + wanted.length()); found.add(m); byRow.computeIfAbsent(row * 2L + side, k -> new ArrayList<>()).add(m); }
            }
        }
        matches = found; matchesByRow = byRow; match = -1; int from = topRow();
        for (int i = 0; i < found.size() && match < 0; i++) if (found.get(i).row >= from) match = i; if (match < 0 && !found.isEmpty()) match = 0;
        if (match >= 0) reveal(); repaint(); changed.run();
    }
    void nextMatch(int direction) { if (matches.isEmpty()) return; match = Math.floorMod(match + direction, matches.size()); reveal(); repaint(); changed.run(); }
    String matchLabel() { return query.isEmpty() ? "" : matches.isEmpty() ? "нет" : (match + 1) + " из " + matches.size(); }
    private void reveal() {
        var m = matches.get(match); if (!shown.get(m.row)) { shown.set(Math.max(0, m.row - CONTEXT), Math.min(model.rows.size(), m.row + CONTEXT + 1)); anchor = caret = null; rebuild(); }
        int line = -1; for (int i = 0; i < lines.size() && line < 0; i++) { var l = lines.get(i); if (l.from == m.row && l.kind != Kind.GAP && l.kind != Kind.BREAK && !(l.kind == Kind.OLD && m.side == 1) && !(l.kind == Kind.NEW && m.side == 0)) line = i; }
        if (line < 0) return; int y = tops[line] + (wrap ? m.from / columns() * lineHeight : 0); if (y < viewTop() + lineHeight || y > viewTop() + viewHeight() - 3 * lineHeight) scrollTo(y - viewHeight() / 3);
        if (!wrap && (m.from < offset || m.to > offset + columns())) setOffset(m.from - columns() / 3);
    }

    // ---- selection
    private int sideAt(int x) { return split && x < getWidth() / 2 ? 0 : 1; }
    private Place placeAt(int x, int y, int side) {
        if (lines.isEmpty()) return null; int line = y < 0 ? 0 : lineAt(y); if (line < 0) line = lines.size() - 1;
        int left = (split && side == 1 ? getWidth() / 2 : 0) + textLeft(), column = Math.max(0, (int) Math.round((x - left) / charWidth)); String text = text(line, side); int length = text == null ? 0 : text.length();
        if (wrap) column = Math.min(column, columns()) + Math.max(0, (y - tops[line]) / lineHeight) * columns(); else column += offset;
        return new Place(line, Math.min(column, length));
    }
    private void selectAll() { if (lines.isEmpty()) return; anchor = new Place(0, 0); caret = new Place(lines.size() - 1, Integer.MAX_VALUE); repaint(); }
    private boolean reversed() { return caret.line < anchor.line || caret.line == anchor.line && caret.column < anchor.column; }
    String selectedText() {
        if (anchor == null || anchor.equals(caret)) return ""; var from = reversed() ? caret : anchor; var to = reversed() ? anchor : caret; var out = new StringBuilder(); boolean any = false;
        for (int i = from.line; i <= to.line; i++) {
            var line = lines.get(i); int index = index(line, selectionSide); if (index < 0) continue; var version = version(line, selectionSide); int length = version.text.get(index).length();
            int start = version.rawIndex(index, i == from.line ? from.column : 0), end = version.rawIndex(index, i == to.line ? Math.min(to.column, length) : length); if (any) out.append('\n'); any = true; out.append(version.raw.get(index), Math.min(start, end), end);
        }
        return out.toString();
    }
    private void copy() { String text = selectedText(); if (!text.isEmpty()) Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null); }

    // ---- painting
    @Override protected void paintComponent(Graphics graphics) {
        var g = (Graphics2D) graphics.create(); var clip = g.getClipBounds(); g.setColor(getBackground()); g.fill(clip);
        if (SMOOTH != null) g.addRenderingHints(SMOOTH); else g.setRenderingHint(RenderingHints.KEY_TEXT_ANTIALIASING, RenderingHints.VALUE_TEXT_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_FRACTIONALMETRICS, RenderingHints.VALUE_FRACTIONALMETRICS_ON);
        int first = Math.max(0, lineAt(clip.y));
        for (int i = first; i < lines.size() && tops[i] < clip.y + clip.height; i++) {
            var line = lines.get(i);
            if (line.kind == Kind.GAP) gap(g, i); else if (line.kind == Kind.BREAK) { g.setColor(GAP); g.fillRect(0, tops[i], getWidth(), tops[i + 1] - tops[i]); g.setFont(getFont()); g.setColor(Theme.MUTED); g.drawString("⋯", PAD, tops[i] + ascent + 4); }
            else if (split) { pane(g, i, 0, 0, getWidth() / 2); pane(g, i, 1, getWidth() / 2, getWidth() - getWidth() / 2); }
            else pane(g, i, 1, 0, getWidth());
        }
        if (split) { g.setColor(Theme.BORDER); g.drawLine(getWidth() / 2, clip.y, getWidth() / 2, clip.y + clip.height); }
        g.dispose();
    }
    @Override public Font getFont() { return UIManager.getFont("defaultFont") == null ? super.getFont() : UIManager.getFont("defaultFont").deriveFont(12f); }
    private void gap(Graphics2D g, int i) {
        var line = lines.get(i); int y = tops[i], height = tops[i + 1] - y; g.setColor(GAP); g.fillRect(0, y, getWidth(), height); g.setFont(getFont()); var metrics = g.getFontMetrics(); int base = y + (height + metrics.getAscent() - metrics.getDescent()) / 2, x = PAD;
        for (var button : buttons(line)) {
            int width = buttonWidth(button); boolean hover = i == hoverLine && hoverButton == button.action; if (hover) { g.setColor(GAP_HOVER); g.fillRoundRect(x, y + 3, width, height - 6, 8, 8); }
            g.setColor(hover ? Theme.TEXT : Theme.ACCENT); g.drawString(button.text, x + 10, base); x += width + 4;
        }
        String heading = heading(line); if (!heading.isEmpty()) { g.setFont(font.deriveFont((float) Math.max(9, fontSize - 1))); g.setColor(Theme.MUTED); g.drawString(heading, x + 12, base); }
    }
    private void pane(Graphics2D g, int i, int side, int left, int width) {
        var line = lines.get(i); int y = tops[i], height = tops[i + 1] - y, index = index(line, side); var row = model.rows.get(line.from);
        var old = g.getClip(); g.clipRect(left, y, width, height);
        if (index < 0) { g.setColor(FILLER); g.fillRect(left, y, width, height); g.setColor(new Color(0x2a2c30)); for (int x = left - height; x < left + width; x += 8) g.drawLine(x, y + height, x + height, y); g.setClip(old); return; }
        var version = version(line, side); boolean removed = row.changed() && version == model.left && (line.kind == Kind.OLD || side == 0), added = row.changed() && !removed;
        if (removed || added) { g.setColor(removed ? DiffColors.REMOVED : DiffColors.ADDED); g.fillRect(left, y, width, height); }
        g.setFont(font); int base = y + ascent, textX = left + textLeft();
        g.setColor(removed ? new Color(0xc48a8e) : added ? new Color(0x86b89a) : new Color(0x6f7480));
        if (split) number(g, version.numbers[index], left + gutter - 6, base);
        else { if (line.kind != Kind.NEW && row.left() >= 0 && !(line.kind == Kind.PAIR)) number(g, model.left.numbers[row.left()], left + gutter - 6, base); if (line.kind != Kind.OLD) number(g, model.right.numbers[row.right()], left + 2 * gutter - 6, base); }
        if (removed || added) { g.setColor(removed ? new Color(0xff9a9a) : new Color(0x7ee2a0)); g.drawString(removed ? "−" : "+", (float) (textX - 14), base); }
        g.clipRect(textX - 1, y, width - textLeft(), height);
        String text = version.text.get(index); int columns = columns(), parts = wrap ? Math.max(1, (text.length() + columns - 1) / columns) : 1;
        int[] marks = removed ? row.leftMarks() : row.rightMarks(); var found = matchesByRow.get(line.from * 2L + (row.changed() && removed ? 0 : 1)); int[] colors = version.colors[index]; var kinds = new byte[text.length()];
        if (colors != null) for (int c = 0; c < colors.length; c += 3) Arrays.fill(kinds, Math.min(kinds.length, colors[c]), Math.min(kinds.length, colors[c] + colors[c + 1]), (byte) colors[c + 2]);
        int selectedFrom = -1, selectedTo = -1;
        if (anchor != null && selectionSide == side) { var a = reversed() ? caret : anchor; var b = reversed() ? anchor : caret; if (i >= a.line && i <= b.line) { selectedFrom = i == a.line ? a.column : 0; selectedTo = i == b.line ? Math.min(b.column, text.length()) : text.length() + 1; } }
        for (int p = 0; p < parts; p++) {
            int from = wrap ? p * columns : offset, to = Math.min(text.length(), wrap ? from + columns : from + columns + 2), top = y + p * lineHeight;
            if ((removed || added) && marks != null) { g.setColor(removed ? REMOVED_WORD : ADDED_WORD); for (int m = 0; m < marks.length; m += 2) band(g, marks[m], marks[m + 1], from, to, textX, top); }
            if (found != null) for (var m : found) { g.setColor(match >= 0 && m == matches.get(match) ? FOUND_NOW : FOUND); band(g, m.from, m.to, from, to, textX, top); }
            if (selectedTo > selectedFrom) { g.setColor(SELECTION); band(g, selectedFrom, selectedTo, from, p == parts - 1 ? to + 1 : to, textX, top); }
            for (int c = from; c < to; ) { int end = c + 1; while (end < to && kinds[end] == kinds[c]) end++; g.setColor(DiffColors.text(kinds[c])); g.drawString(text.substring(c, end), (float) (textX + (c - from) * charWidth), top + ascent); c = end; }
        }
        g.setClip(old);
    }
    private void band(Graphics2D g, int start, int end, int from, int to, int textX, int top) {
        start = Math.max(start, from); end = Math.min(end, to); if (end > start) g.fill(new java.awt.geom.Rectangle2D.Double(textX + (start - from) * charWidth, top, (end - start) * charWidth, lineHeight));
    }
    private void number(Graphics2D g, int number, int right, int base) { if (number > 0) { String s = Integer.toString(number); g.drawString(s, (float) (right - s.length() * charWidth), base); } }

    // ---- scrolling
    @Override public Dimension getPreferredSize() { return new Dimension(400, contentHeight()); }
    @Override public Dimension getPreferredScrollableViewportSize() { return new Dimension(900, 600); }
    @Override public int getScrollableUnitIncrement(Rectangle visible, int orientation, int direction) { return lineHeight * 2; }
    @Override public int getScrollableBlockIncrement(Rectangle visible, int orientation, int direction) { return Math.max(lineHeight, visible.height - 2 * lineHeight); }
    @Override public boolean getScrollableTracksViewportWidth() { return true; }
    @Override public boolean getScrollableTracksViewportHeight() { return getParent() instanceof JViewport viewport && viewport.getHeight() > contentHeight(); }

    /** The whole diff at a glance beside the scroll bar: where the changes are, what is on the screen; a click goes there. */
    final class Overview extends JComponent {
        Overview() {
            setPreferredSize(new Dimension(14, 10)); setToolTipText("Правки по всему файлу: щелчок переходит к месту"); setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            var mouse = new MouseAdapter() { @Override public void mousePressed(MouseEvent e) { go(e); } @Override public void mouseDragged(MouseEvent e) { go(e); } private void go(MouseEvent e) { forgetChosen(); scrollTo((int) ((double) e.getY() / Math.max(1, getHeight()) * contentHeight()) - viewHeight() / 2); } };
            addMouseListener(mouse); addMouseMotionListener(mouse);
        }
        @Override protected void paintComponent(Graphics g) {
            g.setColor(Theme.BACKGROUND); g.fillRect(0, 0, getWidth(), getHeight()); double scale = Math.min(1, (double) getHeight() / Math.max(1, contentHeight()));
            g.setColor(new Color(0x34373f)); g.fillRect(0, (int) (viewTop() * scale), getWidth(), Math.max(6, (int) (viewHeight() * scale)));
            for (int i = 0; i < lines.size(); i++) {
                var line = lines.get(i); if (line.kind != Kind.PAIR && line.kind != Kind.OLD && line.kind != Kind.NEW) continue; var row = model.rows.get(line.from); int y = (int) (tops[i] * scale), height = Math.max(2, (int) Math.ceil((tops[i + 1] - tops[i]) * scale));
                if (row.left() >= 0 && line.kind != Kind.NEW) { g.setColor(new Color(0xc4585f)); g.fillRect(2, y, 5, height); } if (row.right() >= 0 && line.kind != Kind.OLD) { g.setColor(new Color(0x4faa74)); g.fillRect(7, y, 5, height); }
            }
            g.setColor(new Color(0xd9b040)); int at = 0; for (var m : matches) { while (at < lines.size() - 1 && lines.get(at).to <= m.row) at++; g.fillRect(0, (int) (tops[at] * scale), 2, 2); }
        }
    }
}
