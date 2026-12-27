package dev.tethium.desktop;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ChatMarkdownTest {
    @Test void preservesWindowsFileAndRelativeLinksWithoutAllowingExecutableSchemes() {
        var markdown = new ChatMarkdown();
        assertTrue(markdown.render("[PNG](C:/git/Tethium/design/image-demo/tethium-workspace-v1.png)").contains("href=\"C:/git/Tethium/design/image-demo/tethium-workspace-v1.png\""));
        assertTrue(markdown.render("[PNG](file:///C:/images/a%20b.png)").contains("href=\"file:///C:/images/a%20b.png\""));
        assertTrue(markdown.render("[PNG](images/a+b.png)").contains("href=\"images/a+b.png\""));
        assertTrue(markdown.render("[Web](https://example.com)").contains("href=\"https://example.com\""));
        assertFalse(markdown.render("[Blocked](javascript:alert%281%29)").contains("href=\"javascript:"));
        assertFalse(markdown.render("<script>alert(1)</script>").contains("<script>"));
    }
    @Test void liveNarrationRendersMutedThoughtsAndActionsAndCanHideThoughts(){
        var markdown=new ChatMarkdown();String live="""


            ```thought
            Сначала тесты.
            Потом сборка…
            ```

            —⁣ Команда: Запускает тесты\s\s
            —⁣ Файлы: A.java

            Готово.""";
        ChatMarkdown.showThoughts=true;String shown=markdown.render(live);
        assertTrue(shown.contains("<div class='thought' id='thought-")&&shown.contains("'>Сначала тесты.<br>Потом сборка…</div>"),shown);assertTrue(shown.contains("<p class='action'>Команда: Запускает тесты</p>\n<p class='action'>Файлы: A.java</p>"),shown);assertFalse(shown.contains("—"),shown);assertFalse(shown.contains("language-thought"),shown);
        ChatMarkdown.showThoughts=false;String hidden=markdown.render(live);
        assertFalse(hidden.contains("Сначала тесты"),hidden);assertTrue(hidden.contains("class='action'"),hidden);ChatMarkdown.showThoughts=true;
    }
    @Test void listItemsKeepTheNumbersTheyWereGiven() {
        String html = new ChatMarkdown().render("Ответы:\n\n2. два\n3. три\n1. раз\n2. снова\n   1. внутри\n   5. ещё").replaceAll("\\s*\n\\s*", "");
        assertTrue(html.contains("<ol start=\"2\"><li>два</li><li>три</li><li value=\"1\">раз</li><li>снова<ol><li>внутри</li><li value=\"5\">ещё</li></ol></li></ol>"), html);
    }
    @Test void whatThePersonTypedKeepsItsLinesAndAQuoteEndsWithItsLine() {
        var markdown = new ChatMarkdown();
        assertEquals("<blockquote>\n<p>похоже, это JByteVM</p>\n</blockquote>\n<p>не, это не оно<br />\nоно на другой машине</p>\n", markdown.typed("> похоже, это JByteVM\nне, это не оно\nоно на другой машине"));
        assertEquals("<blockquote>\n<p>раз<br />\nдва</p>\n</blockquote>\n<p>ответ</p>\n", markdown.typed("> раз\r\n> два\r\n\r\nответ"));
        assertTrue(markdown.typed("```\n> a\nb\n```").contains("&gt; a\nb\n"), "code stays as it was typed");
        assertEquals("<p>одна\nстрока</p>\n", markdown.render("одна\nстрока"), "an agent's paragraph may be wrapped");
    }
    @Test void messagesOfOtherSessionsAreFolded() {
        var markdown = new ChatMarkdown(); String text = "От «Линия <1>»:\n**Готово.** " + "слово ".repeat(80);
        String folded = markdown.peer("77", text, true, true);
        assertTrue(folded.contains("<p>От «Линия &lt;1&gt;»:</p><p class='muted'>Готово. слово"), folded); assertTrue(folded.contains("… <a href='tethium-peer:77'>развернуть</a>"), folded); assertTrue(folded.length() < 400, folded);
        assertEquals("", markdown.peer("77", "продолжение", false, true));
        ChatMarkdown.togglePeer("77");
        try { String open = markdown.peer("77", text, true, true); assertTrue(open.contains("<strong>Готово.</strong>") && open.contains(">свернуть</a>"), open); }
        finally { ChatMarkdown.togglePeer("77"); }
        assertFalse(markdown.peer("78", "От «Линия»:\nПауза снята.", true, true).contains("tethium-peer"), "a short one needs no folding");
    }
    @Test void aDashOfTheAgentsOwnIsPlainText() {
        var html = new ChatMarkdown().render("— Обычная реплика агента");
        assertFalse(html.contains("action"), html);
        assertTrue(html.contains("— Обычная реплика агента"), html);
    }
    @Test void codexVisualizeMarkerBecomesAFileLink() {
        String marker="\uE200visualize\uE202{\"path\":\"C:\\\\git\\\\Tethium\\\\preview image.html\",\"title\":\"16 вариантов\"}\uE201";
        String expanded=ChatMarkdown.visualizeLinks(marker);assertFalse(expanded.contains("visualize"),expanded);assertTrue(expanded.contains("[16 вариантов](C:/git/Tethium/preview%20image.html)"),expanded);
        String html=new ChatMarkdown().render(marker);assertTrue(html.contains("href=\"C:/git/Tethium/preview%20image.html\""),html);
    }
}
