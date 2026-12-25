package dev.tethium.mobile;

import org.junit.Test;
import static org.junit.Assert.*;

public class ChatTimelineTest {
    @Test public void visualizeMarkerBecomesAFileLink() {
        String marker="\uE200visualize\uE202{\"path\":\"C:\\\\git\\\\Tethium\\\\preview image.html\",\"title\":\"16 вариантов\"}\uE201";
        String shown=ChatTimeline.visualizeLinks(marker);
        assertFalse(shown.contains("visualize"));
        assertTrue(shown,shown.contains("[16 вариантов](C:/git/Tethium/preview%20image.html)"));
    }
    @Test public void tappedActionUnfoldsUnderItsOwnLine() throws Exception {
        String first="\u2014\u2063 [Команда: первая \\(a\\)](tethium-action:toolu_1)",second="\u2014\u2063 [Команда: вторая](tethium-action:toolu_2)",text="Смотрю.\n\n"+first+"  \n"+second;
        assertEquals(text,ChatTimeline.narration(text));
        ChatTimeline.ACTIONS.put("toolu_1",new org.json.JSONObject().put("command","echo $1 ````x````").put("exitCode",0));
        try{
            String shown=ChatTimeline.narration(text);
            assertTrue(shown,shown.contains(first+"\n\n`````\necho $1 ````x````\n`````\n"));
            assertTrue(shown,shown.contains("код выхода 0 · [Скопировать](tethium-action-copy:toolu_1)"));
            assertTrue(shown,shown.endsWith("\n\n"+second));
        }finally{ChatTimeline.ACTIONS.clear();}
    }
}
