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
    @Test public void longThoughtFoldsToItsBeginning() {
        String longer="Сначала `проверю` базу. "+"слово ".repeat(60).strip(),text="```thought\n"+longer+"\n```\n\n```thought\nкоротко\n```\n\n```thought\nпоследняя "+"мысль ".repeat(60).strip()+"\n```\n";
        String shown=ChatTimeline.narration(text);
        assertTrue(shown,shown.startsWith("> Сначала \\`проверю\\` базу. слово"));
        assertTrue(shown,shown.contains("слово… [развернуть](tethium-thought:"));
        assertTrue(shown,shown.contains("> коротко\n"));
        assertEquals("only the long one before the last folds",1,shown.split("развернуть",-1).length-1);
        String key=Integer.toHexString(longer.hashCode());ChatTimeline.EXPANDED.add(key);
        try{assertTrue(ChatTimeline.narration(text).contains(longer+"\n> [свернуть](tethium-thought:"+key+")"));}finally{ChatTimeline.EXPANDED.clear();}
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
