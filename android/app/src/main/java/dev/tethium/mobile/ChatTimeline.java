package dev.tethium.mobile;

import android.app.*;
import android.graphics.Typeface;
import android.text.TextUtils;
import android.view.*;
import android.widget.*;
import io.noties.markwon.*;
import io.noties.markwon.core.MarkwonTheme;
import io.noties.markwon.ext.tables.TablePlugin;
import io.noties.markwon.ext.strikethrough.StrikethroughPlugin;
import io.noties.markwon.ext.tasklist.TaskListPlugin;
import org.json.*;
import java.util.*;
import java.util.function.*;
import java.util.regex.Pattern;
import java.io.File;

/** Stable message views: polling updates the streaming tail, never replaces the whole transcript. */
final class ChatTimeline extends FrameLayout {
    private final Ui ui;
    final ScrollView scroll;
    private final LinearLayout messages,live;
    private final TextView liveText;
    private final Button end;
    private final Markwon markdown;
    private final LinkedHashMap<Long,View> anchors=new LinkedHashMap<>();
    private final LinkedHashMap<Long,String> userTitles=new LinkedHashMap<>();
    private final HashMap<Long,String> rendered=new HashMap<>();
    private JSONArray history=new JSONArray();
    /*
     * The view keeps its bottom line: the card at the bottom edge of the screen and its distance from that edge are remembered
     * on every scroll, and put back whenever the content changes height (an image arriving, a rebuilt list, earlier messages).
     * At the end of the conversation it stays at the end.
     */
    private boolean follow=true,adjusting;
    /** The finger has pulled the chat up: near the end or not, it no longer follows the answer until it is scrolled down to the end again. */
    private boolean away,finger;
    private long anchorKey=Long.MIN_VALUE;
    private int anchorOffset;
    private LinearLayout content;
    private static final long LIVE=Long.MIN_VALUE+1;
    private int edge(){return scroll.getScrollY()+scroll.getHeight()-scroll.getPaddingBottom();}
    private int topOf(View view){return view==live?live.getTop():messages.getTop()+view.getTop();}
    private void remember(){
        if(adjusting||content==null)return;
        follow=bottom()&&!away;int edge=edge();anchorKey=Long.MIN_VALUE;
        if(live.getVisibility()==VISIBLE&&live.getTop()<=edge){anchorKey=LIVE;anchorOffset=edge-live.getTop();return;}
        for(var entry:anchors.entrySet()){int top=topOf(entry.getValue());if(top>edge)break;anchorKey=entry.getKey();anchorOffset=edge-top;}
    }
    private void keepAnchor(){
        if(content==null)return;
        adjusting=true;
        try{
            if(follow){scroll.scrollTo(0,content.getHeight());return;}
            View view=anchorKey==LIVE?live:anchors.get(anchorKey);
            if(view==null||view.getParent()==null)return;
            scroll.scrollTo(0,Math.max(0,topOf(view)+anchorOffset-(scroll.getHeight()-scroll.getPaddingBottom())));
        }finally{adjusting=false;}
    }
    private int limit=100,start=-1;
    boolean more;
    static volatile boolean showThoughts=true;
    private static final String ACTION="\u2014\u2063 ";
    /** Reports of commands are shown muted and without the mark; they and thoughts are not part of what a message says when copied. */
    private void render(TextView view,String text){markdown.setParsedMarkdown(view,styled(text));}
    /** Markdown plus muted command lines; pure text work, safe off the main thread. */
    private android.text.Spanned styled(String text){
        var shown=new android.text.SpannableStringBuilder(markdown.toMarkdown(text));
        // Linear on the main thread: one copy of the text, marks found in one pass and handled from the end, so deleting a
        // mark never moves a position still to be handled. (Re-reading the text per mark froze long live answers: ANR.)
        String plain=shown.toString();var marks=new java.util.ArrayList<Integer>();
        for(int at=plain.indexOf(ACTION);at>=0;at=plain.indexOf(ACTION,at+ACTION.length()))marks.add(at);
        for(int i=marks.size()-1;i>=0;i--){
            int at=marks.get(i),end=plain.indexOf('\n',at);if(end<0)end=plain.length();
            shown.setSpan(new android.text.style.ForegroundColorSpan(Ui.MUTED),at,end,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);shown.setSpan(new android.text.style.RelativeSizeSpan(.85f),at,end,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            shown.delete(at,at+ACTION.length());
        }
        return shown;
    }
    /*
     * The live answer grows to hundreds of kilobytes and changes every second: it is parsed on its own thread, and only the
     * newest text is prepared; versions overtaken while waiting are skipped. One already prepared is shown even if the answer
     * has grown meanwhile: otherwise an answer growing faster than it is parsed would stand still and then leap.
     */
    private final java.util.concurrent.ExecutorService liveStyler=java.util.concurrent.Executors.newSingleThreadExecutor(r->{var t=new Thread(r,"tethium-live-markdown");t.setDaemon(true);return t;});
    private volatile String liveWanted="";
    private void renderLive(String text){
        liveWanted=text;
        liveStyler.execute(()->{
            if(!text.equals(liveWanted))return;
            android.text.Spanned prepared;try{prepared=styled(narration(text));}catch(RuntimeException failure){return;}
            post(()->{if(text.isEmpty()?liveWanted.isEmpty():liveWanted.startsWith(text))markdown.setParsedMarkdown(liveText,prepared);});
        });
    }
    static String withoutActions(String text){
        if(!text.contains(ACTION)&&!text.contains("```thought"))return text;
        return text.replaceAll("(?ms)^```thought\\R.*?(^```[ \\t]*(\\R|\\z)|\\z)","").replaceAll("(?m)^"+ACTION+".*(\\R|\\z)","").replaceAll("\n{3,}","\n\n").strip();
    }
    /** Thought blocks become quotes (or vanish when hidden). */
    static String narration(String text){return unfoldActions(thoughts(spoken(text)));}
    /**
     * A thought before any other words becomes ordinary text: Claude often sends what it says before its first tool call as
     * thinking, so the direct answer to the person would otherwise be muted and folded away. Same as ActionLines.spoken.
     */
    static String spoken(String text){
        if(!text.contains("```thought"))return text;
        for(int at=0;at<text.length();){
            int end=text.indexOf('\n',at);if(end<0)return text;String line=text.substring(at,end).strip();
            if(line.equals("```thought")){
                int close=text.indexOf("\n```",end),rest=close<0?-1:text.indexOf('\n',close+1);
                return text.substring(0,at)+text.substring(end,close<0?text.length():close).strip()+"\n\n"+(rest<0?"":text.substring(rest).stripLeading());
            }
            if(!line.isEmpty()&&!line.startsWith(ACTION))return text;
            at=end+1;
        }
        return text;
    }
    static final String ACTION_WINDOW="tethium-action-window:",ACTION_COPY="tethium-action-copy:";
    /** Steps unfolded under their action line, by tool call id; an empty object while the laptop is being asked. */
    static final Map<String,JSONObject> ACTIONS=new java.util.concurrent.ConcurrentHashMap<>();
    private static final Pattern ACTION_ROW=Pattern.compile("(?m)^"+ACTION+"\\[.*\\]\\("+"tethium-action:([A-Za-z0-9_.:-]+)\\)[ ]*$");
    private static String unfoldActions(String text){
        if(ACTIONS.isEmpty()||!text.contains(ACTION_LINK))return text;
        var row=ACTION_ROW.matcher(text);var out=new StringBuffer();
        while(row.find()){
            var details=ACTIONS.get(row.group(1));
            row.appendReplacement(out,java.util.regex.Matcher.quoteReplacement(details==null?row.group():row.group().stripTrailing()+"\n\n"+actionBlock(row.group(1),details)+"\n"));
        }
        row.appendTail(out);return out.toString();
    }
    private static String actionBlock(String id,JSONObject details){
        if(details.has("error"))return "> "+details.optString("error").replace('\n',' ')+"\n";
        if(details.length()==0)return "> Загружаю…\n";
        String command=details.optString("command").strip(),output=details.optString("output").stripTrailing();
        boolean diff=details.optJSONArray("colors")!=null&&!command.isEmpty();
        // The fence names the step, so the colours the laptop sent are found when the block is drawn.
        var block=new StringBuilder(diff?fenced(head(command,100,8000),DIFF+id):fenced(command.isEmpty()?"(подробностей нет)":head(command,40,4000),""));
        if(!output.isBlank())block.append(fenced(head(output,25,2500),""));
        var info=new StringBuilder();
        if(details.has("exitCode")&&!details.isNull("exitCode"))info.append("код выхода ").append(details.optInt("exitCode")).append(" · ");
        if(details.has("durationMs")&&!details.isNull("durationMs"))info.append(String.format(Locale.ROOT,"%.1f с · ",details.optLong("durationMs")/1000.0));
        return block.append("> ").append(info).append("[Скопировать](").append(ACTION_COPY).append(id).append(") · [В отдельном окне](").append(ACTION_WINDOW).append(id).append(")\n").toString();
    }
    /** The fence is longer than any run of backticks inside, so the command cannot close it. */
    private static final String DIFF="tethium-diff-";
    private static CharSequence highlighted(String info,String code){
        var details=info!=null&&info.startsWith(DIFF)?ACTIONS.get(info.substring(DIFF.length())):null;
        return details==null?code:colored(code,details.optJSONArray("colors"));
    }
    /** Colours of the laptop: {start, length, kind} triples over the diff's text, of which this may be only the beginning. */
    static CharSequence colored(String code,JSONArray colors){
        var shown=new android.text.SpannableStringBuilder(code);if(colors==null)return shown;
        for(int i=0;i+2<colors.length();i+=3){
            int from=colors.optInt(i),to=Math.min(code.length(),from+colors.optInt(i+1)),kind=colors.optInt(i+2);if(from<0||from>=to)continue;
            if(kind==9||kind==10){shown.setSpan(new android.text.style.BackgroundColorSpan(kind==9?0xff2e6b47:0xff7a333c),from,to,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);continue;} // changed words of a line
            if(kind==1||kind==2){
                shown.setSpan(new android.text.style.BackgroundColorSpan(kind==1?0xff1f3a2a:0xff45262b),from,to,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);to=from+1;
            }
            int color=switch(kind){case 1->0xff7ee2a0;case 2->0xffff9a9a;case 3->Ui.MUTED;case 4->0xff8a93a5;case 5->0xffe3c78a;case 6->0xfff0a878;case 7->0xffc79bf5;case 8->0xff7cc7ee;default->Ui.TEXT;};
            shown.setSpan(new android.text.style.ForegroundColorSpan(color),from,to,android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
        return shown;
    }
    /** A message of another session, kept with its view so a tap can fold or unfold it. */
    private record Peer(String key,String text){}
    static final String PEER_LINK="tethium-peer:";
    private static final Pattern PEER_HEAD=Pattern.compile("\\A((?:От «|Результат сессии «)[^\\n]*:)[ ]*\\n");
    /** Folded to its first line and beginning unless it is short or was unfolded. */
    static String peer(String key,String text){
        var head=PEER_HEAD.matcher(text);String title=head.find()?head.group(1):"",body=title.isEmpty()?text:text.substring(head.end());
        String beginning=beginning(body.replaceAll("\\*\\*|`","").replaceAll("(?m)^#+ ",""));
        if(beginning==null)return narration(text);
        String link="](" +PEER_LINK+key+")";
        if(!EXPANDED.contains(PEER_LINK+key))return (title.isEmpty()?"":escaped(title)+"\n\n")+escaped(beginning)+"… [развернуть"+link;
        return "[свернуть"+link+"\n\n"+narration(text)+(text.length()>2000?"\n\n[свернуть"+link:"");
    }
    private static String escaped(String line){return line.replaceAll("([\\\\`*_\\[\\]<>#~|])","\\\\$1");}
    private static String fenced(String body,String info){
        int longest=3,run=0;for(int i=0;i<body.length();i++){run=body.charAt(i)=='`'?run+1:0;longest=Math.max(longest,run);}
        String fence="`".repeat(longest+1);return fence+info+"\n"+body+"\n"+fence+"\n\n";
    }
    private static String head(String text,int lines,int characters){
        int end=0;for(int i=0;i<lines&&end>=0;i++){int next=text.indexOf('\n',end);end=next<0?-1:next+1;}
        int cut=Math.min(end<0?text.length():end,characters);
        return cut>=text.length()?text:text.substring(0,cut).stripTrailing()+"\n… (целиком — в отдельном окне)";
    }
    /** Loads what an action line stands for; the error message comes second when it fails. Called back on the main thread. */
    BiConsumer<String,BiConsumer<JSONObject,String>> loadAction=(id,done)->{};
    private void toggleAction(View view,String id){
        if(ACTIONS.remove(id)!=null){refresh(view);return;}
        ACTIONS.put(id,new JSONObject());refresh(view);
        loadAction.accept(id,(details,failure)->{
            if(!ACTIONS.containsKey(id))return; // folded again while loading
            JSONObject shown=details;if(shown==null){shown=new JSONObject();try{shown.put("error",failure);}catch(JSONException ignored){}}
            ACTIONS.put(id,shown);refresh(view);
        });
    }
    /** Shows one message again after a tap in it. At the end the chat stays at the end; further up the message's top stays in place. */
    private void refresh(View view){
        boolean inLive=view==liveText;View card=inLive?live:null;long key=LIVE;
        if(!inLive)for(var entry:anchors.entrySet())if(view.getParent()==entry.getValue()){card=entry.getValue();key=entry.getKey();}
        if(card!=null&&!follow){anchorKey=key;anchorOffset=edge()-topOf(card);}
        if(inLive){if(lastStreaming!=null)renderLive(lastStreaming);}
        else if(view.getTag() instanceof Peer peer)render((TextView)view,peer(peer.key,peer.text));
        else if(view.getTag() instanceof String source)render((TextView)view,narration(source));
    }
    private static String thoughts(String text){
        text=visualizeLinks(text);
        if(!text.contains("```thought"))return text;
        int total=0;for(int i=text.indexOf("```thought");i>=0;i=text.indexOf("```thought",i+10))total++;
        var out=new StringBuilder();int at=0,index=0;
        while(true){int open=text.indexOf("```thought",at);if(open<0){out.append(text,at,text.length());break;}
            out.append(text,at,open);int bodyStart=text.indexOf('\n',open);if(bodyStart<0)break;int close=text.indexOf("\n```",bodyStart);String body=close<0?text.substring(bodyStart+1):text.substring(bodyStart+1,close);
            boolean last=++index==total;
            if(showThoughts&&!body.isBlank()){
                // Every long thought but the last of a message folds to its beginning; a tap unfolds it (and folds it back).
                String key=Integer.toHexString(body.strip().hashCode()),beginning=last?null:beginning(body);
                if(beginning==null||EXPANDED.contains(key)){for(String line:body.split("\n"))out.append("> ").append(line.isEmpty()?"\u200b":line).append('\n');if(beginning!=null)out.append("> [свернуть](").append(THOUGHT_LINK).append(key).append(")\n");out.append('\n');}
                else out.append("> ").append(beginning.replaceAll("([\\\\`*_\\[\\]<>#~|])","\\\\$1")).append("… [развернуть](").append(THOUGHT_LINK).append(key).append(")\n\n");
            }
            if(close<0)break;at=close+4;}
        return out.toString();
    }
    /** About the first 160 characters up to a word's end, on one line; null when the thought is short enough to show whole. */
    private static String beginning(String thought){
        String line=thought.strip().replaceAll("\\s+"," ");if(line.length()<=200)return null;
        int cut=line.lastIndexOf(' ',160);return line.substring(0,cut<100?160:cut);
    }
    static final String THOUGHT_LINK="tethium-thought:",ACTION_LINK="tethium-action:";
    static final java.util.Set<String> EXPANDED=java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Tethium does not implement Codex's native visualize card, so expose the already published file as a normal link. */
    static String visualizeLinks(String text){
        var matcher=Pattern.compile("\\uE200visualize\\uE202(.*?)\\uE201",Pattern.DOTALL).matcher(text);var out=new StringBuffer();
        while(matcher.find()){
            String replacement="Визуализация";
            try{var value=new JSONObject(matcher.group(1));String path=value.optString("path"),title=value.optString("title","Визуализация");if(!path.isBlank())replacement="["+title.replace("\\","\\\\").replace("[","\\[").replace("]","\\]")+"]("+path.replace('\\','/').replace("%","%25").replace(" ","%20").replace("(","%28").replace(")","%29").replace("<","%3C").replace(">","%3E")+")";}catch(Exception ignored){}
            matcher.appendReplacement(out,java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(out);return out.toString();
    }
    Runnable loadEarlier=()->{};
    private String lastLive="",session="";
    Consumer<String> currentRequest=s->{};
    Consumer<String> quote=s->{}, openFile=s->{};
    Runnable atEnd=()->{};
    ChatTimeline(Activity a,Ui ui){super(a);this.ui=ui;
        markdown=Markwon.builder(a).usePlugin(TablePlugin.create(a)).usePlugin(StrikethroughPlugin.create()).usePlugin(TaskListPlugin.create(a))
            .usePlugin(new AbstractMarkwonPlugin(){@Override public void configureTheme(MarkwonTheme.Builder b){b.linkColor(Ui.ACCENT).codeBackgroundColor(Ui.RAISED).codeBlockBackgroundColor(Ui.PANEL).blockQuoteColor(Ui.ACCENT).blockMargin(ui.dp(16)).headingBreakHeight(0);}
                @Override public void configureConfiguration(MarkwonConfiguration.Builder b){b.syntaxHighlight(ChatTimeline::highlighted).linkResolver((view,link)->{try{var uri=android.net.Uri.parse(link);if("http".equals(uri.getScheme())||"https".equals(uri.getScheme()))Ui.openInBrowser(a,uri);else if(link.startsWith(ACTION_LINK))toggleAction(view,link.substring(ACTION_LINK.length()));else if(link.startsWith(ACTION_WINDOW))openAction.accept(link.substring(ACTION_WINDOW.length()));else if(link.startsWith(ACTION_COPY)){var details=ACTIONS.get(link.substring(ACTION_COPY.length()));if(details!=null)ui.copy(details.optString("command"));}else if(link.startsWith(PEER_LINK)){if(!EXPANDED.remove(link))EXPANDED.add(link);refresh(view);}else if(link.startsWith(THOUGHT_LINK)){String key=link.substring(THOUGHT_LINK.length());if(!EXPANDED.remove(key))EXPANDED.add(key);refresh(view);}else openFile.accept(link);}catch(Exception ignored){}});}}).build();
        scroll=new ScrollView(a){
            /*
             * Selectable text keeps a cursor, at its beginning until something is selected. Once a tap has given it focus, every new
             * version of the answer made Android scroll back to that cursor. Only a selection being made may move the chat.
             */
            @Override public boolean dispatchTouchEvent(MotionEvent e){int kind=e.getActionMasked();finger=kind!=MotionEvent.ACTION_UP&&kind!=MotionEvent.ACTION_CANCEL;return super.dispatchTouchEvent(e);}
            @Override protected int computeScrollDeltaToGetChildRectOnScreen(android.graphics.Rect rect){
                return findFocus() instanceof TextView text&&text!=liveText&&text.hasSelection()?super.computeScrollDeltaToGetChildRectOnScreen(rect):0;
            }
        };scroll.setFillViewport(true);scroll.setClipToPadding(false);scroll.setPadding(ui.dp(16),ui.dp(12),ui.dp(16),ui.dp(64));scroll.setVerticalScrollBarEnabled(false);
        var all=ui.col();content=all;all.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->{if(b-t!=ob-ot)keepAnchor();});messages=ui.col();all.addView(messages);live=ui.col();var head=ui.label("CODEX · ПИШЕТ",11,Ui.ACCENT);head.setTypeface(Typeface.DEFAULT_BOLD);live.addView(head);ui.gap(live,12);liveText=body();live.addView(liveText);live.setVisibility(GONE);all.addView(live);scroll.addView(all);addView(scroll,new LayoutParams(-1,-1));
        end=ui.button("В конец ↓",this::toEnd);end.setElevation(ui.dp(6));var ep=new LayoutParams(-2,ui.dp(48),Gravity.BOTTOM|Gravity.RIGHT);ep.setMargins(0,0,ui.dp(16),ui.dp(8));addView(end,ep);end.setVisibility(GONE);
        scroll.setOnScrollChangeListener((v,x,y,ox,oy)->{if(!adjusting){if(y<oy&&finger)away=true;else if(y>oy&&bottom())away=false;}remember();end.setVisibility(follow?GONE:VISIBLE);String current="Запросы в разговоре";for(var e:anchors.entrySet())if(e.getValue().getTop()<=y+ui.dp(24)&&userTitles.containsKey(e.getKey()))current=userTitles.get(e.getKey());currentRequest.accept(current);if(bottom())atEnd.run();});
    }
    BiConsumer<String,Consumer<File>> loadImage=(link,done)->{};
    BiConsumer<String,File> openImage=(link,file)->{};
    private static final Pattern IMAGE_LINK=Pattern.compile("!?\\[([^\\]]*)\\]\\(<?([^)>\\s]+\\.(?:png|jpe?g|gif|webp|bmp))>?\\)",Pattern.CASE_INSENSITIVE);
    /** Images a message links to are shown under its text; a tap opens them full screen. */
    private void images(LinearLayout card,String text){
        var matcher=IMAGE_LINK.matcher(text);int count=0;
        while(matcher.find()&&count++<6)card.addView(image(matcher.group(2),matcher.group(1).isBlank()?"Изображение":matcher.group(1)));
    }
    private final Map<Long,View> media=new HashMap<>();
    private final Map<Long,Long> mediaAnchors=new HashMap<>();
    /** Images the agent made go under the answer they belong to, or under the live answer while it is being written. */
    void media(JSONArray entries){
        for(int i=0;i<entries.length();i++){
            var entry=entries.optJSONObject(i);if(entry==null)continue;
            long id=entry.optLong("mediaId"),anchor=entry.optLong("anchor");
            ViewGroup parent=anchor<0?live:anchors.get(anchor) instanceof ViewGroup card?card:null;
            var view=media.get(id);
            if(view!=null&&view.getParent()==parent&&Objects.equals(mediaAnchors.get(id),anchor))continue;
            if(view!=null&&view.getParent() instanceof ViewGroup old)old.removeView(view);
            if(parent==null){media.remove(id);continue;}
            if(view==null){view=image(entry.optString("file"),entry.optString("title","Изображение"));media.put(id,view);}
            parent.addView(view);mediaAnchors.put(id,anchor);
        }
    }
    private ImageView image(String link,String description){
            var image=new ImageView(getContext());image.setAdjustViewBounds(true);image.setScaleType(ImageView.ScaleType.FIT_START);image.setBackground(ui.shape(Ui.PANEL,12));image.setContentDescription(description);
            var params=new LinearLayout.LayoutParams(-1,ui.dp(120));params.topMargin=ui.dp(8);image.setLayoutParams(params);
            loadImage.accept(link,file->{
                var moving=ImagePreview.moving(file);
                if(moving!=null){image.setBackground(null);image.setImageDrawable(moving);image.setMaxHeight(ui.dp(320));image.setLayoutParams(new LinearLayout.LayoutParams(-1,-2){{topMargin=ui.dp(8);}});image.setOnClickListener(v->openImage.accept(link,file));return;}
                var bounds=new android.graphics.BitmapFactory.Options();bounds.inJustDecodeBounds=true;android.graphics.BitmapFactory.decodeFile(file.toString(),bounds);
                var options=new android.graphics.BitmapFactory.Options();options.inSampleSize=1;while(bounds.outWidth/options.inSampleSize>1400)options.inSampleSize*=2;
                var bitmap=android.graphics.BitmapFactory.decodeFile(file.toString(),options);if(bitmap==null)return;
                image.setBackground(null);image.setImageBitmap(bitmap);image.setMaxHeight(ui.dp(320));image.setLayoutParams(new LinearLayout.LayoutParams(-1,-2){{topMargin=ui.dp(8);}});
                image.setOnClickListener(v->openImage.accept(link,file));
            });
            return image;
    }
    private TextView body(){var t=ui.label("",16,Ui.TEXT);t.setTextIsSelectable(true);t.setLineSpacing(ui.dp(5),1);
        // Selectable text takes taps for itself, so links are opened here; a long press still selects.
        var taps=new GestureDetector(getContext(),new GestureDetector.SimpleOnGestureListener(){
            @Override public boolean onSingleTapUp(MotionEvent e){
                var layout=t.getLayout();if(layout==null||!(t.getText() instanceof android.text.Spanned spanned))return false;
                int x=(int)e.getX()-t.getTotalPaddingLeft()+t.getScrollX(),y=(int)e.getY()-t.getTotalPaddingTop()+t.getScrollY();
                int line=layout.getLineForVertical(y);if(x<layout.getLineLeft(line)||x>layout.getLineRight(line))return false;
                int offset=layout.getOffsetForHorizontal(line,x);var links=spanned.getSpans(offset,offset,android.text.style.ClickableSpan.class);
                if(links.length==0)return false;links[0].onClick(t);return true;
            }
        });
        t.setOnTouchListener((v,e)->{
            if(!taps.onTouchEvent(e))return false;
            var cancel=MotionEvent.obtain(e);cancel.setAction(MotionEvent.ACTION_CANCEL);t.onTouchEvent(cancel);cancel.recycle();return true;
        });
        t.setCustomSelectionActionModeCallback(new ActionMode.Callback(){
            public boolean onCreateActionMode(ActionMode mode,Menu menu){menu.add(0,9127,0,"Цитировать").setShowAsAction(MenuItem.SHOW_AS_ACTION_IF_ROOM);return true;}
            public boolean onPrepareActionMode(ActionMode mode,Menu menu){return false;}
            public boolean onActionItemClicked(ActionMode mode,MenuItem item){if(item.getItemId()!=9127)return false;int a=t.getSelectionStart(),b=t.getSelectionEnd();if(a>=0&&b>a)quote.accept(t.getText().subSequence(a,b).toString());mode.finish();return true;}
            public void onDestroyActionMode(ActionMode mode){}
        });return t;}
    boolean bottom(){return scroll.getChildCount()==0||scroll.getChildAt(0).getHeight()-scroll.getHeight()-scroll.getScrollY()<=ui.dp(96);}
    void toEnd(){away=false;follow=true;scroll.post(()->scroll.scrollTo(0,scroll.getChildAt(0).getHeight()));}
    void reset(String id){liveWanted="";endingLive=false;removeCallbacks(endLive);away=false;follow=true;anchorKey=Long.MIN_VALUE;session=id;start=-1;limit=100;lastLive="";rendered.clear();anchors.clear();userTitles.clear();messages.removeAllViews();live.setVisibility(GONE);}
    private boolean endingLive;
    private final Runnable endLive=()->{if(!endingLive)return;endingLive=false;remember();showLive("");post(this::keepAnchor);};
    private void showLive(String streaming){if(!streaming.equals(lastLive)){lastLive=streaming;renderLive(streaming);}live.setVisibility(streaming.isEmpty()?GONE:VISIBLE);}
    void render(JSONArray array,String streaming){render(array,streaming,true);}
    private String lastStreaming;
    /** Shows the full command and its output in a sheet of its own. */
    Consumer<String> openAction=s->{};
    void render(JSONArray array,String streaming,boolean changed){history=array;lastStreaming=streaming;if(messages.getChildCount()==0){away=false;follow=true;}else remember();int nextStart=Math.max(0,array.length()-limit);
        // Existing cards are immutable in normal operation; rebuild only on pagination/deletion.
        boolean rebuild=start<0||array.length()<rendered.size();
        if(!rebuild&&changed)for(int i=start;i<Math.min(array.length(),start+rendered.size());i++){var m=array.optJSONObject(i);String old=rendered.get(m.optLong("sequence"));if(old!=null&&!old.equals(m.toString())){rebuild=true;break;}}
        if(rebuild){start=nextStart;rendered.clear();anchors.clear();for(var view:media.values())if(view.getParent() instanceof ViewGroup old)old.removeView(view);mediaAnchors.clear();userTitles.clear();messages.removeAllViews();if(start>0||more){messages.addView(ui.button("Загрузить предыдущие сообщения",()->{if(start>0){limit+=100;start=-1;render(history,lastLive,true);}else loadEarlier.run();}));ui.gap(messages,16);}}
        boolean answered=false;
        for(int i=start;i<array.length();i++){var m=array.optJSONObject(i);long key=m.optLong("sequence");if(rendered.containsKey(key))continue;rendered.put(key,m.toString());String role=m.optString("role"),stored=m.optString("text");
            // The instruction to the model behind an automatic continuation says nothing to the person.
            String text=role.equals("system")&&stored.startsWith("[Tethium autonomous continuation")?"Автопродолжение: включена автономная работа, поэтому сессия сама берётся за следующий шаг.":stored;boolean user=role.equals("user"),assistant=role.equals("assistant"),peer=role.equals("session");
            var card=ui.col();if(user){card.setBackground(ui.shape(Ui.PANEL,18));ui.pad(card,14,6);}var header=ui.row();var name=ui.label(user?"ВЫ":assistant?m.optString("provider","Codex").toUpperCase(Locale.ROOT):peer?"ДРУГАЯ СЕССИЯ":"СОБЫТИЕ",11,user?Ui.ACCENT:Ui.MUTED);name.setTypeface(Typeface.DEFAULT_BOLD);header.addView(name,new LinearLayout.LayoutParams(0,-2,1));header.addView(ui.icon("copy","Копировать сообщение",()->ui.copy(withoutActions(assistant?spoken(text):text))),new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));card.addView(header);
            var t=body();if(user)t.setText(IMAGE_LINK.matcher(text).replaceAll("").strip());else if(peer){var message=new Peer(Long.toString(key),text);t.setTag(message);render(t,peer(message.key,text));}else{t.setTag(text);render(t,narration(text));}if(!assistant&&!user&&!peer){t.setMaxLines(3);t.setEllipsize(TextUtils.TruncateAt.END);t.setTextColor(Ui.MUTED);t.setOnClickListener(v->{var detail=ui.col();ui.pad(detail,16,12);var full=body();full.setTag(text);render(full,narration(text));var sc=new ScrollView(getContext());sc.addView(full);detail.addView(sc,new LinearLayout.LayoutParams(-1,-1));ui.sheet("Событие",detail);});}card.addView(t);images(card,visualizeLinks(text));ui.gap(card,user?14:4);messages.addView(card);anchors.put(key,card);if(assistant&&!rebuild){answered=true;/* what was being read in the live answer is now in this message */if(anchorKey==LIVE)anchorKey=key;}if(user)userTitles.put(key,text.replace('\n',' '));ui.gap(messages,20);
        }
        // The live answer may end a moment before its message arrives. Hiding it at once would shorten the chat and throw the reader back.
        boolean waits=streaming.isEmpty()&&!answered&&!rebuild&&live.getVisibility()==VISIBLE;
        if(waits){if(!endingLive){endingLive=true;postDelayed(endLive,2000);}}
        else{endingLive=false;removeCallbacks(endLive);showLive(streaming);}
        if(array.length()==0&&streaming.isEmpty()&&messages.getChildCount()==0){var empty=ui.col();ui.pad(empty,8,36);empty.addView(ui.title("Начнём с задачи"));ui.gap(empty,12);empty.addView(ui.label("Все действия выполняются на ноутбуке. Здесь — тот же разговор, очередь и результаты.",16,Ui.MUTED));messages.addView(empty);start=-1;}
        scroll.post(this::keepAnchor);
    }
    void loadedEarlier(JSONArray array,String streaming,boolean more){this.more=more;limit=Math.max(limit,array.length());start=-1;render(array,streaming,true);}
    void jump(long sequence){if(!anchors.containsKey(sequence)){limit=history.length();start=-1;render(history,lastLive);}scroll.post(()->{View target=anchors.get(sequence);if(target!=null){scroll.smoothScrollTo(0,target.getTop());target.animate().alpha(.45f).setDuration(100).withEndAction(()->target.animate().alpha(1).setDuration(350)).start();}});}
}
