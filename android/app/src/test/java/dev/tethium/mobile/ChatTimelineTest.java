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
        String longer="Сначала `проверю` базу. "+"слово ".repeat(60).strip(),text="Смотрю.\n\n```thought\n"+longer+"\n```\n\n```thought\nкоротко\n```\n\n```thought\nпоследняя "+"мысль ".repeat(60).strip()+"\n```\n";
        String shown=ChatTimeline.narration(text);
        assertTrue(shown,shown.startsWith("Смотрю.\n\n> Сначала \\`проверю\\` базу. слово"));
        String first=ChatTimeline.narration(text.substring("Смотрю.\n\n".length()));
        assertTrue("a thought before any words is an answer: "+first,first.startsWith(longer+"\n\n> коротко\n"));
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
            ChatTimeline.ACTIONS.put("toolu_2",new org.json.JSONObject().put("command","Новый файл a\n+b").put("colors",new org.json.JSONArray("[0,12,3]")));
            shown=ChatTimeline.narration(text);
            assertTrue(shown,shown.contains("\n````tethium-diff-toolu_2\nНовый файл a\n+b\n````\n"));
        }finally{ChatTimeline.ACTIONS.clear();}
    }
    @Test public void messagesOfOtherSessionsAreFolded() {
        String text="От «Линия [1]»:\n**Готово.** "+"слово ".repeat(80),shown=ChatTimeline.peer("77",text);
        assertTrue(shown,shown.startsWith("От «Линия \\[1\\]»:\n\nГотово. слово"));
        assertTrue(shown,shown.endsWith("… [развернуть](tethium-peer:77)"));
        ChatTimeline.EXPANDED.add("tethium-peer:77");
        try{assertEquals("[свернуть](tethium-peer:77)\n\n"+text,ChatTimeline.peer("77",text));}finally{ChatTimeline.EXPANDED.clear();}
        assertEquals("От «Линия»:\nПауза снята.",ChatTimeline.peer("78","От «Линия»:\nПауза снята."));
    }
}
