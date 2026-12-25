package dev.tethium.desktop;

import dev.tethium.core.FilePatch;
import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import static org.junit.jupiter.api.Assertions.*;

class DiffModelTest {
    /** Whatever the texts, the rows give both of them back, in order and complete. */
    @Test void rowsKeepBothTexts() {
        var random = new Random(7);
        for (int round = 0; round < 400; round++) {
            var before = new ArrayList<String>(); var after = new ArrayList<String>();
            for (int i = random.nextInt(25); i > 0; i--) before.add("  ".repeat(random.nextInt(3)) + "word" + random.nextInt(6));
            for (String line : before) { if (random.nextInt(5) > 0) after.add(line); if (random.nextInt(5) == 0) after.add("new " + random.nextInt(6)); }
            before.add("end"); after.add("end"); var model = new DiffModel("a.txt", before, after, false);
            var left = new ArrayList<String>(); var right = new ArrayList<String>(); int l = 0, r = 0;
            for (var row : model.rows) {
                if (row.left() >= 0) { assertEquals(l++, row.left()); left.add(before.get(row.left())); } if (row.right() >= 0) { assertEquals(r++, row.right()); right.add(after.get(row.right())); }
                if (!row.changed()) assertEquals(before.get(row.left()), after.get(row.right()));
            }
            assertEquals(before, left); assertEquals(after, right);
        }
    }
    @Test void changedWordsAreMarkedAndSimilarLinesMeet() {
        var model = new DiffModel("a.java", List.of("a", "int count = 1;", "z"), List.of("a", "// how many", "int count = 25;", "z"), false);
        var row = model.rows.stream().filter(x -> x.left() == 1).findFirst().orElseThrow();
        assertEquals(2, row.right()); assertArrayEquals(new int[]{12, 13}, row.leftMarks()); assertArrayEquals(new int[]{12, 14}, row.rightMarks());
        assertEquals(2, model.added); assertEquals(1, model.removed); assertEquals(1, model.blocks.size());
    }
    @Test void spacesCanBeIgnored() {
        var before = List.of("if (a) {", "b();", "}"); var after = List.of("if (a) {", "\tb();", "}");
        assertEquals(1, new DiffModel("a.java", before, after, false).blocks.size()); assertEquals(0, new DiffModel("a.java", before, after, true).blocks.size());
    }
    @Test void anAddedMethodStartsAtItsFirstLine() {
        var before = List.of("void a() {", "  x();", "}", "", "void c() {", "}"); var after = List.of("void a() {", "  x();", "}", "", "void b() {", "  y();", "}", "", "void c() {", "}");
        assertArrayEquals(new int[]{4, 8}, new DiffModel("a.java", before, after, false).blocks.getFirst());
    }
    @Test void anEditIsFoundInAFileThatMovedOn() {
        var hunks = FilePatch.unified("@@ -2,3 +2,3 @@\n one\n-two\n+TWO\n three\n@@ -9 +9,2 @@\n nine\n+ten\n");
        var now = List.of("header", "added later", "", "one", "TWO", "three", "x", "y", "nine", "ten", "tail"); var places = FilePatch.locate(now, hunks, true);
        assertArrayEquals(new int[]{3, 8}, places); assertEquals(List.of("header", "added later", "", "one", "two", "three", "x", "y", "nine", "tail"), FilePatch.flip(now, hunks, places, true));
        assertNull(FilePatch.locate(List.of("one", "two", "three"), hunks, true));
        var removed = FilePatch.unified("@@ -3,2 +2,0 @@\n-c\n-d\n"); assertEquals(List.of("a", "b", "c", "d", "e"), FilePatch.flip(List.of("a", "b", "e"), removed, FilePatch.locate(List.of("a", "b", "e"), removed, true), true));
        assertEquals(1, Arrays.stream(new int[]{FilePatch.unified("@@ -1 +1 @@\r\n-a\r\n+b\r\n\r\nMoved to: c").getFirst().side(true).size()}).sum());
    }
}
