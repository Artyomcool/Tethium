package dev.tethium.mobile;

import android.app.Activity;
import android.os.*;
import android.util.Log;
import org.json.*;

/** Debug builds only: the real chat with an answer that keeps growing, its scroll position in the log (tag ScrollProbe). */
public final class ScrollProbe extends Activity {
    private final Handler main=new Handler(Looper.getMainLooper());
    private ChatTimeline chat;private final JSONArray history=new JSONArray();private final StringBuilder live=new StringBuilder();private int tick,last=-1;
    @Override public void onCreate(Bundle state){
        super.onCreate(state);chat=new ChatTimeline(this,new Ui(this));chat.reset("probe");setContentView(chat);
        // --es image <file>: that image in a message and, with --ez full true, in the viewer.
        String picture=getIntent().getStringExtra("image");
        if(picture!=null){var file=new java.io.File(picture);var store=new ImageStore(getCacheDir(),getResources(),main);chat.loadImage=(link,ready,failed)->ready.accept(store.drawable(file,1400));add(1,"assistant","Картинка: [картинка](a.gif)");chat.render(history,"",true);if(getIntent().getBooleanExtra("full",false))ImagePreview.local(this,new Ui(this),store,file);return;}
        for(int i=1;i<=12;i++)add(i,i%2==1?"user":"assistant","Сообщение "+i+". "+"Немного текста разговора. ".repeat(i%2==1?3:30));
        for(int i=0;i<25;i++)grow();
        chat.scroll.getViewTreeObserver().addOnDrawListener(()->{int y=chat.scroll.getScrollY();if(last>=0&&y<last-20)Log.i("ScrollProbe","JUMP BACK "+last+" -> "+y);last=y;});
        step();
    }
    private void add(long sequence,String role,String text){try{history.put(new JSONObject().put("sequence",sequence).put("role",role).put("provider","CLAUDE").put("text",text));}catch(JSONException e){throw new IllegalStateException(e);}}
    private void grow(){tick++;live.append(tick%3==0?"\n\n```thought\nМысль "+tick+": "+"слово ".repeat(60)+"\n```\n\n":"\n\nШаг "+tick+". "+"Живой ответ растёт. ".repeat(8)+"\n\n\u2014\u2063 [Команда: шаг "+tick+"](tethium-action:toolu_"+tick+")");}
    private void step(){
        if(isDestroyed())return;grow();
        // Every 40 ticks the answer so far becomes a message of its own, as when a run ends or a "now" arrives.
        if(tick%40==0){String done=live.toString();live.setLength(0);chat.render(history,"",false);/* the live answer ends first */
            main.postDelayed(()->{add(1000+tick,"assistant",done);add(1001+tick,"user","Сейчас "+tick);chat.render(history,"",false);main.postDelayed(this::step,700);},300);return;}
        chat.render(history,live.toString(),false);
        Log.i("ScrollProbe","tick "+tick+" y "+chat.scroll.getScrollY()+" left "+(chat.scroll.getChildAt(0).getHeight()-chat.scroll.getHeight()-chat.scroll.getScrollY())+" focus "+(getCurrentFocus()==null?"-":getCurrentFocus().getClass().getSimpleName()));
        main.postDelayed(this::step,500);
    }
}
