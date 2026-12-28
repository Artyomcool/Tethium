package dev.tethium.mobile;

import android.app.*;
import android.os.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.net.*;
import android.provider.Settings;
import android.text.*;
import android.view.*;
import android.view.inputmethod.*;
import android.webkit.*;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** Native remote workspace. Canonical history and execution always remain on the laptop. */
public final class MainActivity extends Activity {
    private final Handler main=new Handler(Looper.getMainLooper());
    private final ExecutorService io=Executors.newSingleThreadExecutor();
    private android.content.SharedPreferences prefs;
    private Ui ui;
    private IdentityIcons identityIcons;
    private UacSheet uac;
    private Dialog modelDialog;
    private ReminderCard reminders;
    private long screenVersion;
    private Connection connection;
    private LinearLayout root,queue,questions,attachments,activity;
    private View headerView,navView;
    private TextView title,projectTitle,status,update,phase,quotaSummary,automationBadge;
    private Button modelButton,requestButton,queueButton,now;
    private ImageButton send,stop;
    private EditText input;
    private ChatTimeline timeline;
    private ProgressBar progress;
    private JSONArray catalog=new JSONArray(),draftAttachments=new JSONArray();
    private JSONObject snapshot=new JSONObject();
    private JSONObject conv=new JSONObject();private JSONArray history=new JSONArray();private StringBuilder liveText=new StringBuilder();private long liveRun=-1;
    /** Per-session chat state kept for recently shown sessions: switching back is a view swap, the laptop only sends what is newer. */
    private static final class SessionView{ChatTimeline timeline;JSONArray history=new JSONArray();boolean more;JSONObject conv=new JSONObject();StringBuilder live=new StringBuilder();long liveRun=-1;}
    private final LinkedHashMap<String,SessionView> sessionViews=new LinkedHashMap<>(8,.75f,true);private SessionView currentView;private FrameLayout timelineHolder;private static final int CACHED_SESSIONS=4;
    private String selected="",catalogSession="",pendingUrgent,queueSignature="",questionSignature="",seen="";
    private boolean alive,busy,applying,online,historyChanged,renderQueued,historyMore;
    private int uploading;
    private long lastUpdate;
    private Dialog queueDialog;
    private LinearLayout queueItems;
    private Button mergeButton;
    private final LinkedHashSet<String> selectedJobs=new LinkedHashSet<>();
    private String queueDialogSignature="",focusJob="";
    private final Runnable updateTick=new Runnable(){public void run(){if(!alive)return;if(online&&connection!=null&&System.currentTimeMillis()-lastUpdate>300_000){lastUpdate=System.currentTimeMillis();checkUpdate(connection);}main.postDelayed(this,60_000);}};
    private final Connection.Listener listener=new Connection.Listener(){
        public void state(JSONObject delta,boolean full){main.post(()->{if(connection==null||input==null)return;applyState(delta,full);online=true;scheduleRender();});}
        public void conversation(JSONObject frame){main.post(()->{if(!frame.optString("session").equals(selected))return;applyConversation(frame);scheduleRender();});}
        public void live(JSONObject frame){main.post(()->{if(!frame.optString("session").equals(selected))return;applyLive(frame);scheduleRender();});}
        public void ring(JSONObject frame){PhoneRing.start(MainActivity.this,frame.optInt("seconds",20),null);}
        public void welcome(JSONObject frame){JSONObject relay=frame.optJSONObject("relay");var edit=prefs.edit();if(relay!=null&&!relay.optString("secret").isBlank())edit.putString("relayUrl",relay.optString("url")).putString("relayTicket",relay.optString("ticket")).putString("relaySecret",relay.optString("secret"));if(frame.optString("transport").equals("lan")&&prefs.getString("homeNetwork","").isEmpty())edit.putString("homeNetwork",NetworkRoute.fingerprint(MainActivity.this,null));edit.apply();}
        public void online(boolean on,String error){main.post(()->{online=on;if(uac!=null)uac.online(on);if(status==null)return;if(on){if(pendingUrgent==null)status.setVisibility(View.GONE);if(connection!=null&&System.currentTimeMillis()-lastUpdate>300_000){lastUpdate=System.currentTimeMillis();checkUpdate(connection);}}else{String detail=error==null?"":error.replaceAll("\\s+"," ").strip();if(detail.length()>100)detail=detail.substring(0,100)+"…";status.setText(pendingUrgent==null?"Нет связи"+(detail.isEmpty()?"":" · "+detail)+" · повторяем":"Сообщение сохранено · отправим после подключения");status.setVisibility(View.VISIBLE);}});}
    };

    @Override public void onCreate(Bundle state){super.onCreate(state);pictures=new ImageStore(getCacheDir(),getResources(),main);AppUpdates.schedule(this);Reminders.init(this);if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)!=android.content.pm.PackageManager.PERMISSION_GRANTED)requestPermissions(new String[]{android.Manifest.permission.POST_NOTIFICATIONS},7034);ui=new Ui(this);identityIcons=new IdentityIcons(this);prefs=getSharedPreferences("tethium",MODE_PRIVATE);ChatTimeline.showThoughts=prefs.getBoolean("showThoughts",true);selected=prefs.getString("session","");pendingUrgent=prefs.getString("pendingUrgent",null);restoreConnection();if(connection==null)pairing();else workspace();consume(getIntent());
        if(state!=null&&state.getStringArray("viewingKeys")!=null){var shown=new Viewing(state.getString("viewingSession",""),state.getStringArray("viewingKeys"),state.getStringArray("viewingTitles"));int index=state.getInt("viewingIndex");main.post(()->viewImages(shown,index));}}
    @Override protected void onNewIntent(Intent intent){super.onNewIntent(intent);setIntent(intent);consume(intent);}
    @Override protected void onResume(){super.onResume();if(reminders!=null)Reminders.reschedule(this);AppUpdates.foreground=true;alive=true;main.removeCallbacks(updateTick);main.post(updateTick);if(connection!=null&&input!=null){connection.start(listener);watchCurrent(false);}}
    @Override protected void onPause(){AppUpdates.foreground=false;alive=false;main.removeCallbacks(updateTick);if(uac!=null)uac.online(false);if(connection!=null)connection.stop();saveDraft();super.onPause();}
    @Override protected void onDestroy(){alive=false;main.removeCallbacksAndMessages(null);if(connection!=null)connection.close();io.shutdownNow();if(pictures!=null)pictures.close();if(ui!=null)ui.close();super.onDestroy();}
    private void restoreConnection(){try{if(!prefs.getString("token","").isEmpty())connection=Connection.from(this,null);}catch(Exception ignored){}}
    private int dp(int n){return ui.dp(n);}
    private LinearLayout column(){return ui.col();}
    private Button button(String s,Runnable r){return ui.button(s,r);}
    private void inset(View v){ui.inset(v);}
    private static JSONArray array(JSONObject o,String key){var a=o.optJSONArray(key);return a==null?new JSONArray():a;}
    private static JSONObject object(JSONObject o,String key){var a=o.optJSONObject(key);return a==null?new JSONObject():a;}
    private void base(){screenVersion++;if(reminders!=null){reminders.close();reminders=null;}if(uac!=null){uac.close();uac=null;}if(modelDialog!=null)modelDialog.dismiss();root=ui.col();root.setBackgroundColor(Ui.BG);setContentView(root);ui.inset(root);}
    private void pairing(){saveDraft();input=null;base();var sc=new ScrollView(this);var content=ui.col();ui.pad(content,24,24);sc.addView(content);root.addView(sc,new LinearLayout.LayoutParams(-1,-1));var logo=new ImageView(this);logo.setImageResource(R.drawable.tethium);content.addView(logo,new LinearLayout.LayoutParams(dp(88),dp(88)));ui.gap(content,24);var t=ui.title("Рабочее место — с собой");t.setTextSize(28);content.addView(t);ui.gap(content,12);content.addView(ui.label("Проекты, разговоры и результаты с ноутбука. Все вычисления остаются на нём.",16,Ui.MUTED));ui.gap(content,32);
        for(String step:new String[]{"1   Подключитесь к тому же Wi-Fi","2   На ноутбуке откройте «Телефон»","3   Откройте второй QR камерой телефона"}){content.addView(ui.label(step,15,Ui.TEXT));ui.gap(content,20);}var link=ui.edit("Или вставьте ссылку подключения");link.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_URI);content.addView(link);ui.gap(content,16);content.addView(ui.primary("Подключить ноутбук",()->pair(link.getText().toString().trim())));if(connection!=null){ui.gap(content,12);content.addView(button("Вернуться в разговор",this::workspace));}}
    private void consume(Intent intent){if(intent!=null&&intent.getBooleanExtra(Reminders.LIST,false)){intent.removeExtra(Reminders.LIST);main.post(()->{if(reminders!=null)reminders.showList();});}if(intent!=null&&intent.hasExtra(Reminders.EXTRA)){String id=intent.getStringExtra(Reminders.EXTRA);intent.removeExtra(Reminders.EXTRA);main.post(()->{if(reminders!=null)reminders.open(id);});}if(intent!=null&&intent.getBooleanExtra("apps",false)){intent.removeExtra("apps");main.post(()->AppUpdates.show(this,ui,connection));}if(intent!=null&&intent.getData()!=null&&"tethium".equals(intent.getData().getScheme())){String link=intent.getData().toString();intent.setData(null);pair(link);}}
    private void pair(String link){ui.async("pair","Подключаемся…",io,()->{Uri uri=Uri.parse(link);if(!"tethium".equals(uri.getScheme())||!"pair".equals(uri.getHost()))throw new IOException("Нужна ссылка из второго QR на ноутбуке");String address=uri.getQueryParameter("address");Network network=NetworkRoute.active(this);var paired=Connection.pair(address,uri.getQueryParameter("code"),Build.MANUFACTURER+" "+Build.MODEL,network);int http=paired.optInt("httpPort",0);if(http<=0)try{http=Integer.parseInt(uri.getQueryParameter("http"));}catch(Exception ignored){http=8766;}var edit=prefs.edit().putString("address",address).putString("token",paired.getString("token")).putInt("httpPort",http).putString("homeNetwork",NetworkRoute.fingerprint(this,network));JSONObject relay=paired.optJSONObject("relay");if(relay!=null)edit.putString("relayUrl",relay.optString("url")).putString("relayTicket",relay.optString("ticket")).putString("relaySecret",relay.optString("secret"));edit.apply();return Connection.from(this,null);},paired->{saveDraft();if(connection!=null)connection.close();prefs.edit().putString("address",paired.address).putString("token",paired.token).putInt("httpPort",paired.httpPort).remove("pin").remove("session").remove("pendingUrgent").apply();connection=paired;selected="";pendingUrgent=null;lastUpdate=0;snapshot=new JSONObject();resetConversation();workspace();poll();});}


    private void workspace(){base();var header=ui.row();headerView=header;ui.pad(header,4,4);header.addView(ui.icon("menu","Проекты и сессии",this::sessions),new LinearLayout.LayoutParams(dp(48),dp(48)));var names=ui.col();projectTitle=ui.label("TETHIUM",11,Ui.ACCENT);projectTitle.setSingleLine();projectTitle.setEllipsize(TextUtils.TruncateAt.END);title=ui.title("Выберите сессию");title.setSingleLine();title.setEllipsize(TextUtils.TruncateAt.END);var projectLine=ui.row();projectLine.addView(projectTitle,new LinearLayout.LayoutParams(0,-2,1));quotaSummary=ui.label("",12,Ui.MUTED);quotaSummary.setSingleLine();quotaSummary.setMaxWidth(dp(164));quotaSummary.setEllipsize(TextUtils.TruncateAt.END);quotaSummary.setGravity(Gravity.RIGHT|Gravity.CENTER_VERTICAL);quotaSummary.setFontFeatureSettings("tnum");quotaSummary.setPadding(dp(6),dp(5),dp(4),dp(5));quotaSummary.setOnClickListener(v->quota());projectLine.addView(quotaSummary,new LinearLayout.LayoutParams(-2,-2));names.addView(projectLine);ui.gap(names,1);var sessionLine=ui.row();sessionLine.addView(title,new LinearLayout.LayoutParams(0,-2,1));automationBadge=ui.label("",11,Ui.ACCENT);automationBadge.setSingleLine();automationBadge.setMaxWidth(dp(90));automationBadge.setEllipsize(TextUtils.TruncateAt.END);automationBadge.setPadding(dp(6),dp(3),dp(6),dp(3));automationBadge.setBackground(ui.ripple(Ui.RAISED,7));automationBadge.setVisibility(View.GONE);automationBadge.setOnClickListener(v->automationMenu());var badgeLayout=new LinearLayout.LayoutParams(-2,-2);badgeLayout.setMargins(dp(5),0,0,0);sessionLine.addView(automationBadge,badgeLayout);names.addView(sessionLine);renderQuotaSummary();names.setOnClickListener(v->sessions());header.addView(names,new LinearLayout.LayoutParams(0,-2,1));header.addView(ui.icon("image","Результаты сессии",this::artifacts),new LinearLayout.LayoutParams(dp(48),dp(48)));header.addView(ui.icon("more","Меню сессии",this::menu),new LinearLayout.LayoutParams(dp(48),dp(48)));root.addView(header);ui.line(root);
        uac=new UacSheet(this,ui,connection,io);root.addView(uac.banner(),new LinearLayout.LayoutParams(-1,-2));
        reminders=new ReminderCard(this,ui);root.addView(reminders.banner(),new LinearLayout.LayoutParams(-1,-2));
        var nav=ui.row();navView=nav;requestButton=button("Запросы в разговоре",()->history(false));var historyIcon=new Ui.Glyph("history",Ui.MUTED);historyIcon.setBounds(0,0,dp(18),dp(18));requestButton.setCompoundDrawables(historyIcon,null,null,null);requestButton.setCompoundDrawablePadding(dp(8));requestButton.setSingleLine();requestButton.setEllipsize(TextUtils.TruncateAt.END);requestButton.setTextColor(Ui.MUTED);requestButton.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);requestButton.setBackground(ui.ripple(0,8));nav.addView(requestButton,new LinearLayout.LayoutParams(0,dp(48),1));nav.addView(ui.icon("search","Поиск в разговоре",()->history(true)),new LinearLayout.LayoutParams(dp(48),dp(48)));root.addView(nav);
        status=ui.label("Подключение к ноутбуку…",12,Ui.AMBER);ui.pad(status,16,8);root.addView(status);update=ui.label("",13,Ui.ACCENT);ui.pad(update,16,10);update.setVisibility(View.GONE);update.setOnClickListener(v->installUpdate());root.addView(update);
        timelineHolder=new FrameLayout(this);root.addView(timelineHolder,new LinearLayout.LayoutParams(-1,0,1));
        questions=ui.col();var questionScroll=new ScrollView(this){protected void onMeasure(int width,int height){int limit=Math.min((int)(getResources().getDisplayMetrics().heightPixels*.55f),(int)(MeasureSpec.getSize(height)*.7f));super.onMeasure(width,MeasureSpec.makeMeasureSpec(limit,MeasureSpec.AT_MOST));}};questionScroll.addView(questions);root.addView(questionScroll);activity=ui.col();var run=ui.row();ui.pad(run,12,0);progress=new ProgressBar(this);progress.setIndeterminateTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));run.addView(progress,new LinearLayout.LayoutParams(dp(18),dp(18)));phase=ui.label("",12,Ui.MUTED);ui.pad(phase,8,0);phase.setSingleLine();phase.setEllipsize(TextUtils.TruncateAt.END);phase.setOnClickListener(v->activityDetails());run.addView(phase,new LinearLayout.LayoutParams(0,dp(48),1));now=button("Сейчас",()->send(true,false));now.setTextColor(Ui.AMBER);run.addView(now);stop=ui.icon("stop","Стоп: остановить работу и сохранить очередь",()->command("stop",new JSONObject()));stop.setImageDrawable(new Ui.Glyph("stop",Ui.RED));run.addView(stop,new LinearLayout.LayoutParams(dp(48),dp(48)));activity.addView(run);activity.setVisibility(View.GONE);root.addView(activity);
        queue=ui.col();root.addView(queue);var composer=ui.col();var cp=new LinearLayout.LayoutParams(-1,-2);cp.setMargins(dp(12),dp(8),dp(12),dp(8));composer.setBackground(ui.shape(Ui.PANEL,20));root.addView(composer,cp);attachments=ui.col();composer.addView(attachments);
        input=ui.edit("Задача или уточнение…");input.setBackgroundColor(Color.TRANSPARENT);input.setMinLines(1);input.setMaxLines(5);input.setGravity(Gravity.TOP);input.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);input.setImeOptions(EditorInfo.IME_FLAG_NO_EXTRACT_UI);composer.addView(input);
        input.addTextChangedListener(new TextWatcher(){public void beforeTextChanged(CharSequence s,int st,int count,int after){}public void onTextChanged(CharSequence s,int st,int before,int count){if(!applying)saveDraft();}public void afterTextChanged(Editable e){controls();}});
        input.setOnKeyListener((v,key,event)->{if(key!=KeyEvent.KEYCODE_ENTER||event.getAction()!=KeyEvent.ACTION_DOWN||event.getDeviceId()==-1||event.isCtrlPressed()&&!event.isAltPressed())return false;send(event.isShiftPressed(),event.isAltPressed());return true;});
        if(Build.VERSION.SDK_INT>=31)input.setOnReceiveContentListener(new String[]{"image/*"},(v,payload)->{boolean handled=false;for(int i=0;i<payload.getClip().getItemCount();i++){var item=payload.getClip().getItemAt(i);if(item.getUri()!=null){upload(item.getUri());handled=true;}}return handled?null:payload;});
        var tools=ui.row();ui.pad(tools,4,2);tools.addView(ui.icon("plus","Прикрепить изображение",this::pickImage),new LinearLayout.LayoutParams(dp(48),dp(48)));modelButton=button("Авто",this::modelSettings);modelButton.setSingleLine();modelButton.setEllipsize(TextUtils.TruncateAt.END);modelButton.setTextSize(12);modelButton.setTextColor(Ui.MUTED);modelButton.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);tools.addView(modelButton,new LinearLayout.LayoutParams(0,dp(48),1));tools.addView(ui.icon("more","Способ отправки и редактор",this::sendMenu),new LinearLayout.LayoutParams(dp(48),dp(48)));send=ui.icon("send","Отправить",()->send(false,false));send.setImageDrawable(new Ui.Glyph("send",Ui.INK));send.setBackground(ui.ripple(Ui.ACCENT,16));send.setOnLongClickListener(v->{sendMenu();return true;});tools.addView(send,new LinearLayout.LayoutParams(dp(48),dp(48)));composer.addView(tools);restoreDraft();bindSession(selected);catalogSession="";queueSignature="";questionSignature="";ui.inset(root,this::layoutForSpace);root.addOnLayoutChangeListener((v,l,t,r,b,ol,ot,or,ob)->layoutForSpace());controls();poll();
    }
    private void restoreDraft(){applying=true;input.setText(prefs.getString("draft."+selected,""));try{draftAttachments=new JSONArray(prefs.getString("attachments."+selected,"[]"));}catch(Exception ignored){draftAttachments=new JSONArray();}applying=false;renderAttachments();}
    private boolean tight(){return root!=null&&root.getHeight()>0&&root.getHeight()-root.getPaddingTop()-root.getPaddingBottom()<dp(320);}
    private void layoutForSpace(){if(input==null||headerView==null)return;int available=root.getHeight()-root.getPaddingTop()-root.getPaddingBottom();if(available<=0)return;boolean small=available<dp(380),tight=tight();headerView.setVisibility(tight?View.GONE:View.VISIBLE);navView.setVisibility(small?View.GONE:View.VISIBLE);queue.setVisibility(tight?View.GONE:View.VISIBLE);if(queue.getChildCount()>2)queue.getChildAt(2).setVisibility(small?View.GONE:View.VISIBLE);input.setMaxLines(tight?1:small?2:5);if(tight)activity.setVisibility(View.GONE);}
    private ArrayAdapter<String> choiceAdapter(List<String> values){return new ArrayAdapter<String>(this,android.R.layout.simple_spinner_dropdown_item,values){public View getView(int position,View old,ViewGroup parent){var t=(TextView)super.getView(position,old,parent);t.setTextSize(15);t.setTextColor(Ui.TEXT);t.setSingleLine();t.setEllipsize(TextUtils.TruncateAt.END);var arrow=new Ui.Glyph("down",Ui.MUTED);arrow.setBounds(0,0,dp(16),dp(16));t.setCompoundDrawables(null,null,arrow,null);t.setCompoundDrawablePadding(dp(8));return t;}};}
    private void saveDraft(){if(input!=null&&!selected.isEmpty()&&!applying)prefs.edit().putString("draft."+selected,input.getText().toString()).putString("attachments."+selected,draftAttachments.toString()).apply();}
    private JSONObject session(){for(int i=0;i<array(snapshot,"sessions").length();i++){var s=array(snapshot,"sessions").optJSONObject(i);if(selected.equals(s.optString("id")))return s;}return new JSONObject();}
    private JSONObject conversation(){return conv;}
    private void controls(){if(send==null||input==null)return;boolean writable=!busy&&pendingUrgent==null&&!selected.isEmpty()&&session().optBoolean("active",true);boolean filled=!input.getText().toString().trim().isEmpty()||draftAttachments.length()>0;send.setEnabled(writable&&filled&&uploading==0);send.setAlpha(send.isEnabled()?1:.35f);now.setEnabled(writable&&filled&&uploading==0);if(input.isEnabled()!=writable)input.setEnabled(writable);modelButton.setEnabled(!selected.isEmpty()&&!ui.pending("models")&&!ui.pending("settings:"+selected)&&modelDialog==null);stop.setEnabled(!ui.pending(commandKey(selected,"stop")));var s=session();activity.setVisibility(!tight()&&(s.optBoolean("running")||s.optBoolean("queuePaused")&&filled)?View.VISIBLE:View.GONE);input.setHint(s.optInt("queued")>0?"Дополнить последнее в очереди…":"Задача или уточнение…");send.setContentDescription(s.optInt("queued")>0?"Дополнить":s.optBoolean("running")||s.optBoolean("queuePaused")?"В очередь":"Отправить");}
    private void poll(){if(connection==null||input==null)return;connection.start(listener);watchCurrent(false);}
    /** Watches the selected session; with history on hand the laptop only sends what is newer. */
    private void watchCurrent(boolean reset){if(connection==null)return;long after=history.length()==0||reset?-1:history.optJSONObject(history.length()-1).optLong("sequence",-1);connection.watch(selected,reset,after,conv.optLong("messageRevision",-1),liveRun,liveText.length());}
    private void scheduleRender(){if(renderQueued||input==null)return;renderQueued=true;main.postDelayed(()->{renderQueued=false;render();},80);}
    private void applyState(JSONObject delta,boolean full){
        try{
            var compact=delta.optJSONArray("sessionRows");if(compact!=null){var expanded=new JSONArray();for(int i=0;i<compact.length();i++)expanded.put(PhoneWire.sessionSummary(compact.getJSONArray(i)));delta.put("sessions",expanded);delta.remove("sessionRows");}
            if(full){var next=new JSONObject();var names=delta.keys();while(names.hasNext()){String k=names.next();if(!k.equals("full"))next.put(k,delta.get(k));}snapshot=next;return;}
            var sessions=array(snapshot,"sessions");var names=delta.keys();
            while(names.hasNext()){String k=names.next();if(k.equals("sessions")||k.equals("removedSessions")||k.equals("full"))continue;snapshot.put(k,delta.get(k));}
            var changed=delta.optJSONArray("sessions");if(changed!=null)for(int i=0;i<changed.length();i++){var s=changed.getJSONObject(i);String id=s.optString("id");int at=-1;for(int j=0;j<sessions.length();j++)if(id.equals(sessions.optJSONObject(j).optString("id"))){at=j;break;}if(at>=0){var existing=sessions.getJSONObject(at);merge(existing,s);sessions.put(at,existing);}else sessions.put(s);}
            var removed=delta.optJSONArray("removedSessions");if(removed!=null&&removed.length()>0){var gone=new HashSet<String>();for(int i=0;i<removed.length();i++)gone.add(removed.optString(i));var kept=new JSONArray();for(int j=0;j<sessions.length();j++)if(!gone.contains(sessions.optJSONObject(j).optString("id")))kept.put(sessions.optJSONObject(j));sessions=kept;}
            snapshot.put("sessions",SessionOrder.apply(sessions,snapshot.optJSONArray("sessionOrder")));
        }catch(JSONException ignored){}finally{loadProjectIcons(false);if(browserOrderChanged!=null)browserOrderChanged.run();}
    }
    /** Fetches the projects' own icons from the laptop when their version changes; the list redraws once one arrives. */
    private final Set<String> iconRequests=new HashSet<>();
    private void loadProjectIcons(boolean all){
        var projects=array(snapshot,"projects");var c=connection;if(c==null)return;String selectedProject=session().optString("projectId");
        for(int i=0;i<projects.length();i++){
            var p=projects.optJSONObject(i);if(p==null)continue;String id=p.optString("id"),root=p.optString("root"),version=p.optString("icon");if(!all&&!id.equals(selectedProject))continue;
            String requestKey=id+":"+version;if(identityIcons==null||identityIcons.customCurrent(root,version)||!iconRequests.add(requestKey))continue;
            if(version.isEmpty()){identityIcons.custom(root,"",null);iconRequests.remove(requestKey);continue;}
            cachedPng("project-"+id,"/project-icon.png?project="+id+"&size=64",version,image->{iconRequests.remove(requestKey);identityIcons.custom(root,version,image);if(browserOrderChanged!=null)browserOrderChanged.run();scheduleRender();},()->iconRequests.remove(requestKey));
        }
        var sessions=array(snapshot,"sessions");
        for(int i=0;i<sessions.length();i++){
            var s=sessions.optJSONObject(i);if(s==null||identityIcons==null)continue;String id=s.optString("id"),projectId=s.optString("projectId");if(!all&&!projectId.equals(selectedProject))continue;
            String identity=sessionIdentity(s),version=object(project(projectId),"sessionIcons").optString(id),requestKey=id+":"+version;
            if(identityIcons.customCurrent(identity,version)||!iconRequests.add(requestKey))continue;
            if(version.isEmpty()){identityIcons.custom(identity,"",null);iconRequests.remove(requestKey);continue;}
            cachedPng("session-"+id,"/session-icon.png?session="+id+"&size=64",version,image->{iconRequests.remove(requestKey);identityIcons.custom(identity,version,image);if(browserOrderChanged!=null)browserOrderChanged.run();scheduleRender();},()->iconRequests.remove(requestKey));
        }
    }
    /** Under this key a session's own icon is kept; projects use their directory. */
    private static String sessionIdentity(JSONObject session){return "session:"+session.optString("id");}
    private void cachedPng(String name,String path,String version,java.util.function.Consumer<Bitmap> ready,Runnable failed){
        File folder=new File(getCacheDir(),"network-images"),cached=new File(folder,name.replaceAll("[^a-zA-Z0-9_.-]","_")+".png");String versionKey="networkImageVersion."+name,etagKey="networkImageEtag."+name;var c=connection;if(c==null)return;
        if(cached.isFile()&&version.equals(prefs.getString(versionKey,""))){var image=BitmapFactory.decodeFile(cached.getAbsolutePath());if(image!=null)ready.accept(image);}
        io.execute(()->{java.net.HttpURLConnection request=null;try{folder.mkdirs();request=c.open(path);String etag=prefs.getString(etagKey,"");if(cached.isFile()&&!etag.isEmpty())request.setRequestProperty("If-None-Match",etag);int status=request.getResponseCode();
            if(status==200){byte[] bytes=Connection.read(request.getInputStream());File temporary=new File(folder,cached.getName()+".tmp");try(var output=new FileOutputStream(temporary)){output.write(bytes);}if(!temporary.renameTo(cached)){try(var output=new FileOutputStream(cached)){output.write(bytes);}temporary.delete();}String next=request.getHeaderField("ETag");prefs.edit().putString(versionKey,version).putString(etagKey,next==null?"":next).apply();}
            else if(status==304&&cached.isFile())prefs.edit().putString(versionKey,version).apply();else throw new IOException("Image HTTP "+status);var image=BitmapFactory.decodeFile(cached.getAbsolutePath());if(image==null)throw new IOException("Повреждённое изображение");main.post(()->ready.accept(image));
        }catch(Exception error){android.util.Log.w("TethiumImages","Cannot load "+path,error);prefs.edit().remove(etagKey).apply();main.post(failed);}finally{if(request!=null)request.disconnect();}});
    }
    private Runnable browserOrderChanged;
    private void applyConversation(JSONObject frame){
        try{
            var detail=frame.optJSONArray("detail");if(detail!=null){var value=PhoneWire.sessionDetail(detail);var sessions=array(snapshot,"sessions");for(int i=0;i<sessions.length();i++){var s=sessions.optJSONObject(i);if(s!=null&&selected.equals(s.optString("id"))){merge(s,value);break;}}}
            var messages=frame.optJSONArray("messages");
            if(frame.optBoolean("reset")){history=new JSONArray();historyMore=frame.optBoolean("hasMore");historyChanged=true;}
            if(messages!=null){long last=history.length()==0?-1:history.optJSONObject(history.length()-1).optLong("sequence");for(int i=0;i<messages.length();i++){var m=messages.getJSONObject(i);if(m.optLong("sequence")>last){history.put(m);last=m.optLong("sequence");}}}
            for(String key:new String[]{"queued","requests","artifacts","media","messageRevision"})if(frame.has(key))conv.put(key,frame.get(key));
            conv.put("messages",history);
        }catch(JSONException ignored){}
    }
    private static void merge(JSONObject target,JSONObject changes)throws JSONException{var names=changes.keys();while(names.hasNext()){String key=names.next();target.put(key,changes.get(key));}}
    private void applyLive(JSONObject frame){
        long run=frame.optLong("run");int offset=frame.optInt("offset");String text=frame.optString("text");
        if(run!=liveRun||offset==0){liveRun=run;liveText.setLength(0);liveText.append(text);}
        else if(offset==liveText.length())liveText.append(text);
        else{connection.watch(selected,true);return;}
        try{conv.put("live",run==0?"":liveText.toString());conv.put("liveTimestamp",frame.optLong("timestamp"));}catch(JSONException ignored){}
    }
    private void resetConversation(){sessionViews.clear();currentView=null;history=new JSONArray();historyMore=false;historyChanged=true;liveText=new StringBuilder();liveRun=-1;conv=new JSONObject();}
    private void loadEarlier(){if(selected.isEmpty()||history.length()==0||ui.pending("earlier"))return;String id=selected;long before=history.optJSONObject(0).optLong("sequence");var c=connection;ui.async("earlier","Загружаем…",io,()->c.request("/messages?session="+id+"&before="+before+"&count=100",null),page->{if(connection!=c||!id.equals(selected))return;var older=page.optJSONArray("messages");if(older==null)return;var merged=new JSONArray();for(int i=0;i<older.length();i++)merged.put(older.opt(i));for(int i=0;i<history.length();i++)merged.put(history.opt(i));history=merged;historyMore=page.optBoolean("hasMore");try{conv.put("messages",history);}catch(JSONException ignored){}timeline.loadedEarlier(history,conv.optString("live",""),historyMore);});}
    private void render(){if(input==null)return;if(reminders!=null)reminders.update(snapshot.optJSONArray("reminders"));if(uac!=null)uac.update(object(snapshot,"uac"),online);renderQuotaSummary();renderAutomationBadge();if(selected.isEmpty()){for(int i=0;i<array(snapshot,"sessions").length();i++){var s=array(snapshot,"sessions").optJSONObject(i);if(s.optBoolean("active")){choose(s.optString("id"));return;}}status.setText("Добавьте первый проект на ноутбуке");return;}
        var s=session();title.setText(s.optString("title","Сессия"));projectTitle.setText(projectName(s.optString("projectId")));status.setVisibility(pendingUrgent==null?View.GONE:View.VISIBLE);status.setText("Доставляем сообщение…");boolean running=s.optBoolean("running"),paused=s.optBoolean("queuePaused");var p=object(s,"progress");activity.setVisibility(running||paused?View.VISIBLE:View.GONE);progress.setVisibility(running?View.VISIBLE:View.GONE);stop.setVisibility(running?View.VISIBLE:View.GONE);long seconds=Math.max(0,(System.currentTimeMillis()-p.optLong("startedAt",System.currentTimeMillis()))/1000);phase.setText(running?s.optString("phase","Работает")+" · "+(seconds/60)+":"+String.format(Locale.ROOT,"%02d",seconds%60):"Очередь на паузе");now.setText(running?"Перебить":"Сейчас");var pref=object(s,"preferences");if(!ui.pending("models")&&!ui.pending("settings:"+selected))modelButton.setText(ModelChoices.executor(pref)+(ModelChoices.text(pref,"model").isEmpty()?"":" · "+ModelChoices.text(pref,"model"))+" · "+effortLabel(ModelChoices.text(pref,"reasoningEffort")));setIdentity(title,false,s.optString("title"),sessionIdentity(s),22);var project=project(s.optString("projectId"));setIdentity(projectTitle,true,project.optString("title"),project.optString("root"),16);
        timeline.more=historyMore;timeline.render(history,conv.optString("live",""),historyChanged);timeline.media(array(conv,"media"));historyChanged=false;renderQueue();renderQuestions();renderQueueDialog();controls();if(object(s,"quotaWait").optBoolean("waiting")){status.setVisibility(View.VISIBLE);status.setText(object(s,"quotaWait").optBoolean("autoResume")?"Ждём квоту · продолжим автоматически":"Нет квоты · автопродолжение выключено");}if(!running&&object(s,"hold").length()>0){status.setVisibility(View.VISIBLE);status.setText("Ждёт срочной правки в сессии «"+object(s,"hold").optString("title")+"» · ваше «Сейчас» стартует сразу");}markSeen();if(pendingUrgent!=null&&!busy)retryUrgent();}
    private String projectName(String id){for(int i=0;i<array(snapshot,"projects").length();i++){var p=array(snapshot,"projects").optJSONObject(i);if(id.equals(p.optString("id")))return p.optString("title",p.optString("name","Проект"));}return "Tethium";}
    private void choose(String id){screenVersion++;if(modelDialog!=null)modelDialog.dismiss();saveDraft();storeCurrentView();selected=id;prefs.edit().putString("session",id).apply();restoreDraft();catalogSession="";queueSignature="";questionSignature="";seen="";selectedJobs.clear();boolean fresh=bindSession(id);title.setText(session().optString("title","Загрузка…"));renderAutomationBadge();controls();if(connection!=null){connection.start(listener);watchCurrent(false);}if(!fresh)render();}
    /** A tapped action line: the full command (or tool call) and the start of its output, with copy. */
    private void showAction(String item){
        var c=connection;String session=selected;if(c==null||session.isEmpty())return;
        io.execute(()->{try{
            var a=c.request("/action?session="+android.net.Uri.encode(session)+"&item="+android.net.Uri.encode(item),null);
            main.post(()->{
                var content=ui.col();ui.pad(content,16,8);
                var meta=new StringBuilder();if(!a.optString("cwd").isEmpty())meta.append(a.optString("cwd")).append('\n');
                if(a.has("exitCode")&&!a.isNull("exitCode"))meta.append("Код выхода ").append(a.optInt("exitCode")).append("  ");
                if(a.has("durationMs")&&!a.isNull("durationMs"))meta.append(String.format(java.util.Locale.ROOT,"%.1f с",a.optLong("durationMs")/1000.0));
                if(meta.length()>0)content.addView(ui.label(meta.toString().strip(),12,Ui.MUTED));
                var command=new TextView(this);command.setText(ChatTimeline.colored(a.optString("command"),a.optJSONArray("colors")));command.setTextIsSelectable(true);command.setTypeface(android.graphics.Typeface.MONOSPACE);command.setTextSize(12);command.setTextColor(Ui.TEXT);content.addView(command);
                String output=a.optString("output");
                if(!output.isEmpty()){content.addView(ui.label("Вывод",12,Ui.MUTED));var out=new TextView(this);out.setText(output);out.setTextIsSelectable(true);out.setTypeface(android.graphics.Typeface.MONOSPACE);out.setTextSize(11);out.setTextColor(Ui.MUTED);content.addView(out);}
                var scroll=new ScrollView(this);scroll.addView(content);var wrap=ui.col();wrap.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
                ui.sheet(a.optString("title","Команда"),wrap,"copy","Скопировать команду",d->ui.copy(a.optString("command")));
            });
        }catch(Exception e){main.post(()->Toast.makeText(this,"Не удалось открыть шаг: "+e.getMessage(),Toast.LENGTH_LONG).show());}});
    }
    private void loadAction(String item,java.util.function.BiConsumer<JSONObject,String> done){
        var c=connection;String session=selected;if(c==null||session.isEmpty()){done.accept(null,"Нет связи с ноутбуком");return;}
        io.execute(()->{JSONObject details=null;String failure=null;
            try{details=c.request("/action?session="+android.net.Uri.encode(session)+"&item="+android.net.Uri.encode(item),null);}catch(Exception e){failure=e.getMessage()==null?"Не удалось загрузить команду":e.getMessage();}
            var loaded=details;String problem=failure;main.post(()->done.accept(loaded,problem));});
    }
    private ChatTimeline newTimeline(){var t=new ChatTimeline(this,ui);t.loadAction=this::loadAction;t.quote=this::quote;t.openFile=this::previewFile;t.openAction=this::showAction;t.loadImage=this::loadImage;t.openImage=this::openImage;t.currentRequest=s->{requestButton.setText(s);requestButton.setContentDescription("Перейти к запросу: "+s);};t.atEnd=this::markSeen;t.loadEarlier=this::loadEarlier;return t;}
    private void storeCurrentView(){if(currentView!=null){currentView.history=history;currentView.more=historyMore;currentView.liveRun=liveRun;}}
    /** Shows the cached view of a session or a fresh one; returns true when the session must be loaded from the laptop. */
    private boolean bindSession(String id){
        var view=id.isEmpty()?null:sessionViews.get(id);boolean fresh=view==null;
        if(fresh){view=new SessionView();view.timeline=newTimeline();view.timeline.reset(id);if(!id.isEmpty())sessionViews.put(id,view);}
        currentView=view;timeline=view.timeline;history=view.history;historyMore=view.more;conv=view.conv;liveText=view.live;liveRun=view.liveRun;historyChanged=true;
        timelineHolder.removeAllViews();timelineHolder.addView(timeline,new FrameLayout.LayoutParams(-1,-1));
        var stale=new ArrayList<String>();for(var e:sessionViews.entrySet()){if(sessionViews.size()-stale.size()<=CACHED_SESSIONS)break;if(e.getValue()!=view)stale.add(e.getKey());}for(String key:stale)sessionViews.remove(key);
        return fresh;
    }
    private void markSeen(){if(!alive||!online||timeline==null||!timeline.bottom()||selected.isEmpty()||queueDialog!=null&&queueDialog.isShowing())return;var att=object(session(),"attention");String runId=att.optString("version");if(runId.isEmpty()||runId.equals(seen)||!att.optBoolean("unread"))return;seen=runId;String id=selected;io.execute(()->{try{connection.request("/sessions/"+id+"/seen",Connection.json("version",Long.parseLong(runId)));}catch(Exception ignored){main.post(()->seen="");}});}

    private void renderQueue(){var jobs=array(conversation(),"queued");boolean paused=session().optBoolean("queuePaused");int deferred=session().optInt("backlog");String sig=jobs.toString()+paused+deferred;if(sig.equals(queueSignature))return;queueSignature=sig;queue.removeAllViews();if(selected.isEmpty())return;ui.line(queue);var bar=ui.row();ui.pad(bar,8,0);queueButton=button("Очередь · "+jobs.length()+(paused?" · пауза":""),this::openQueue);queueButton.setSingleLine();queueButton.setEllipsize(TextUtils.TruncateAt.END);queueButton.setTextColor(Ui.ACCENT);queueButton.setBackground(ui.ripple(0,12));queueButton.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);bar.addView(queueButton,new LinearLayout.LayoutParams(0,dp(48),1));var deferredButton=button("Отложено · "+deferred,()->BacklogSheet.show(this,ui,connection,snapshot,session().optString("projectId"),selected));deferredButton.setSingleLine();deferredButton.setTextColor(Ui.ACCENT);deferredButton.setBackground(ui.ripple(0,12));bar.addView(deferredButton,new LinearLayout.LayoutParams(-2,dp(48)));bar.addView(button(paused?"Продолжить":"Пауза",()->command(paused?"queue-resume":"queue-pause",new JSONObject())));queue.addView(bar);
        if(jobs.length()>0){var last=jobs.optJSONObject(jobs.length()-1);String text=last.optString("prompt").replace('\n',' ')+(last.optInt("partsCount")>1?" ["+last.optInt("partsCount")+"]":"");var preview=ui.label(text,13,Ui.MUTED);preview.setSingleLine();preview.setEllipsize(TextUtils.TruncateAt.END);preview.setPadding(dp(20),0,dp(20),dp(10));preview.setOnClickListener(v->openQueue());queue.addView(preview);}}
    private void openQueue(){if(queueDialog!=null&&queueDialog.isShowing())return;hideKeyboard();var content=ui.col();ui.pad(content,16,8);var toolbar=ui.row();mergeButton=button("Склеить выбранные",this::mergeJobs);toolbar.addView(mergeButton,new LinearLayout.LayoutParams(0,dp(48),1));toolbar.addView(ui.icon("close","Снять выделение",()->{selectedJobs.clear();queueDialogSignature="";renderQueueDialog();}),new LinearLayout.LayoutParams(dp(48),dp(48)));content.addView(toolbar);ui.gap(content,8);queueItems=ui.col();var sc=new ScrollView(this);sc.addView(queueItems);content.addView(sc,new LinearLayout.LayoutParams(-1,0,1));queueDialog=ui.sheet("Очередь сообщений",content);queueDialog.setOnDismissListener(d->{queueDialog=null;selectedJobs.clear();});queueDialogSignature="";renderQueueDialog();}
    private void renderQueueDialog(){if(queueDialog==null||!queueDialog.isShowing())return;var jobs=array(conversation(),"queued");String sig=jobs.toString()+selectedJobs+busy+(pendingUrgent!=null);if(sig.equals(queueDialogSignature))return;queueDialogSignature=sig;var existing=new HashSet<String>();for(int i=0;i<jobs.length();i++)existing.add(jobs.optJSONObject(i).optString("id"));selectedJobs.retainAll(existing);mergeButton.setEnabled(selectedJobs.size()>1&&!busy&&pendingUrgent==null);mergeButton.setText(selectedJobs.size()>1?"Склеить · "+selectedJobs.size():"Выберите сообщения");queueItems.removeAllViews();if(jobs.length()==0){var empty=ui.label("Очередь пуста. Новые сообщения появятся здесь, пока агент работает или очередь на паузе.",16,Ui.MUTED);ui.pad(empty,8,24);queueItems.addView(empty);}
        for(int i=0;i<jobs.length();i++){var job=jobs.optJSONObject(i);String id=job.optString("id");var card=ui.col();card.setBackground(ui.shape(selectedJobs.contains(id)?0xff34304b:Ui.BG,16));ui.pad(card,12,8);var head=ui.row();var select=new CheckBox(this);select.setButtonTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));select.setChecked(selectedJobs.contains(id));select.setText(""+(i+1)+(job.optBoolean("urgent")?" · сейчас":"")+(job.optInt("partsCount")>1?" · ["+job.optInt("partsCount")+"]":""));select.setTextColor(Ui.MUTED);select.setContentDescription("Выбрать сообщение "+(i+1));select.setMinHeight(dp(48));select.setOnCheckedChangeListener((b,on)->{if(on)selectedJobs.add(id);else selectedJobs.remove(id);queueDialogSignature="";renderQueueDialog();});head.addView(select,new LinearLayout.LayoutParams(0,dp(48),1));card.addView(head);var text=ui.label(job.optString("prompt"),15,Ui.TEXT);text.setTextIsSelectable(true);text.setLineSpacing(dp(4),1);card.addView(text);var actions=ui.row();actions.addView(button("↑",()->command("queue-move",Connection.json("jobId",id,"direction","up"))));actions.addView(button("↓",()->command("queue-move",Connection.json("jobId",id,"direction","down"))));actions.addView(button("↶",()->queueAction(job,"Вернуть последнюю часть в редактор")));actions.addView(button("Копия",()->ui.copy(job.optString("prompt"))));actions.addView(button("Удалить",()->queueAction(job,"Удалить…")));var strip=new HorizontalScrollView(this);strip.setHorizontalScrollBarEnabled(false);strip.addView(actions);card.addView(strip);if(job.optInt("partsCount")>1)card.addView(button("Разбить на сообщения",()->queueAction(job,"Разбить на сообщения")));ui.gap(card,12);queueItems.addView(card);ui.gap(queueItems,12);if(id.equals(focusJob)){card.setBackground(ui.shape(0xff34304b,16));card.post(()->card.requestRectangleOnScreen(new android.graphics.Rect(0,0,card.getWidth(),Math.min(card.getHeight(),dp(200))),false));focusJob="";}}
    }
    private void queueAction(JSONObject job,String choice){if(choice.startsWith("Вернуть")){if(busy||pendingUrgent!=null)return;enqueueOperation("queue-take",Connection.json("jobId",job.optString("id"),"expectedPrompt",job.optString("prompt"),"draft",input.getText().toString(),"requestId",UUID.randomUUID().toString()));if(queueDialog!=null)queueDialog.dismiss();}else if(choice.startsWith("Разбить"))enqueueOperation("queue-split",Connection.json("jobId",job.optString("id"),"expectedPrompt",job.optString("prompt"),"requestId",UUID.randomUUID().toString()));else new AlertDialog.Builder(this).setTitle("Удалить сообщение?").setMessage("Будут удалены все его части. Остальная очередь сохранится.").setNegativeButton("Отмена",null).setPositiveButton("Удалить",(x,y)->command("queue-remove",Connection.json("jobId",job.optString("id")))).show();}
    private void mergeJobs(){var selected=new JSONArray();var jobs=array(conversation(),"queued");for(int i=0;i<jobs.length();i++){var job=jobs.optJSONObject(i);if(selectedJobs.contains(job.optString("id")))selected.put(Connection.json("id",job.optString("id"),"prompt",job.optString("prompt")));}if(selected.length()>1)enqueueOperation("queue-merge",Connection.json("selected",selected,"requestId",UUID.randomUUID().toString()));}

    private void send(boolean urgent,boolean separate){if(uploading>0||busy||pendingUrgent!=null||selected.isEmpty()||input.getText().toString().trim().isEmpty()&&draftAttachments.length()==0)return;var ids=new JSONArray();for(int i=0;i<draftAttachments.length();i++)ids.put(draftAttachments.optJSONObject(i).optString("id"));enqueueOperation(urgent?"interrupt":"run",Connection.json("prompt",input.getText().toString(),"attachments",ids,"separate",separate,"requestId",UUID.randomUUID().toString()));}
    private void enqueueOperation(String action,JSONObject body){if(busy||pendingUrgent!=null)return;saveDraft();pendingUrgent=Connection.json("session",selected,"action",action,"body",body).toString();prefs.edit().putString("pendingUrgent",pendingUrgent).apply();retryUrgent();}
    private void retryUrgent(){if(busy||pendingUrgent==null)return;busy=true;controls();String saved=pendingUrgent;var c=connection;io.execute(()->{try{var task=new JSONObject(saved);String id=task.getString("session"),action=task.optString("action","interrupt");var result=c.request("/sessions/"+id+"/"+action,task.getJSONObject("body"));main.post(()->{pendingUrgent=null;busy=false;prefs.edit().remove("pendingUrgent").apply();if(action.equals("run")||action.equals("interrupt")){prefs.edit().remove("draft."+id).remove("attachments."+id).apply();if(selected.equals(id)){applying=true;input.setText("");draftAttachments=new JSONArray();applying=false;renderAttachments();focusJob=result.optString("jobId");}Toast.makeText(this,action.equals("interrupt")?"Правка выполняется сейчас":"Сообщение доставлено",Toast.LENGTH_SHORT).show();}else if(action.equals("queue-take")){String text=result.optString("draft");prefs.edit().putString("draft."+id,text).apply();if(selected.equals(id)){input.setText(text);input.setSelection(input.length());input.requestFocus();((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(input,InputMethodManager.SHOW_IMPLICIT);}}else selectedJobs.clear();controls();poll();});}catch(Connection.ApiException rejected){main.post(()->{pendingUrgent=null;busy=false;prefs.edit().remove("pendingUrgent").apply();controls();poll();});error(rejected);}catch(Exception e){main.post(()->{busy=false;controls();status.setText("Изменение сохранено · повторим после подключения");status.setVisibility(View.VISIBLE);});}});}
    private static String commandKey(String id,String action){return id+":"+(action.startsWith("queue-")?"queue":action);}
    private void command(String action,JSONObject body){commandFor(selected,action,body);}
    private void commandFor(String id,String action,JSONObject body){
        var c=connection;String key=commandKey(id,action);if(ui.pending(key))return;
        ui.async(key,action.equals("stop")?"Останавливаем…":"Применяем…",io,()->{
            return c.request("/sessions/"+id+"/"+action,body);
        },data->{});controls();
    }
    private JSONObject project(String id){for(int i=0;i<array(snapshot,"projects").length();i++){var p=array(snapshot,"projects").optJSONObject(i);if(id.equals(p.optString("id")))return p;}return new JSONObject();}
    private void setIdentity(TextView view,boolean project,String name,String path,int size){var icon=identityIcons.of(project,name,path);icon.setBounds(0,0,dp(size),dp(size));view.setCompoundDrawables(icon,null,null,null);view.setCompoundDrawablePadding(dp(8));}
    private ImageView identity(boolean project,String name,String path){var view=new ImageView(this);view.setImageDrawable(identityIcons.of(project,name,path));view.setScaleType(ImageView.ScaleType.FIT_CENTER);view.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);return view;}
    private void sendMenu(){
        hideKeyboard();boolean ready=!busy&&pendingUrgent==null&&uploading==0&&!selected.isEmpty()&&(!input.getText().toString().trim().isEmpty()||draftAttachments.length()>0);
        new ActionMenu(ui,"Сообщение","Выберите способ отправки")
            .group("Отправка")
            .action("send","Отправить",session().optInt("queued")>0?"Дополнить последнее сообщение в очереди":"Обычная отправка",ready,()->send(false,false))
            .action("queue","Отдельно в очередь","Новое сообщение после текущей работы",ready,()->send(false,true))
            .action("bolt","Выполнить сейчас","Прервать текущую работу уточнением",ready,()->send(true,false))
            .group("Редактор")
            .action("expand","Развернуть поле ввода","Больше места для длинного сообщения",input.isEnabled(),this::editor)
            .group("Выполнение")
            .danger("stop","Остановить работу","Сообщения останутся в очереди",session().optBoolean("running"),()->command("stop",new JSONObject())).show();
    }
    private void editor(){if(!input.isEnabled())return;var content=ui.col();ui.pad(content,16,8);var edit=ui.edit("Задача или уточнение…");edit.setGravity(Gravity.TOP);edit.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);edit.setText(input.getText());content.addView(edit,new LinearLayout.LayoutParams(-1,0,1));var dialog=ui.sheet("Редактор сообщения",content);edit.addTextChangedListener(watch(()->input.setText(edit.getText())));content.addView(ui.primary("Готово",dialog::dismiss));edit.requestFocus();}
    private TextWatcher watch(Runnable r){return new TextWatcher(){public void beforeTextChanged(CharSequence s,int st,int count,int after){}public void onTextChanged(CharSequence s,int st,int before,int count){r.run();}public void afterTextChanged(Editable e){}};}
    private void hideKeyboard(){if(input!=null)((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).hideSoftInputFromWindow(input.getWindowToken(),0);}

    private void sessions(){hideKeyboard();var content=ui.col();ui.pad(content,16,8);var search=ui.edit("Найти проект или сессию");search.setSingleLine();var searchRow=ui.row();searchRow.addView(search,new LinearLayout.LayoutParams(0,-2,1));searchRow.addView(ui.icon("folder","Новая группа проектов",this::newProjectGroup),new LinearLayout.LayoutParams(dp(48),dp(48)));content.addView(searchRow);ui.gap(content,12);var sc=new ScrollView(this);var list=ui.col();sc.addView(list);content.addView(sc,new LinearLayout.LayoutParams(-1,0,1));var inactive=ui.col();inactive.setVisibility(View.GONE);var archiveScroll=new ScrollView(this);archiveScroll.addView(inactive);content.addView(button("Неактивные сессии",()->archiveScroll.setVisibility(archiveScroll.getVisibility()==View.GONE?View.VISIBLE:View.GONE)));archiveScroll.setVisibility(View.GONE);content.addView(archiveScroll,new LinearLayout.LayoutParams(-1,dp(180)));inactive.setVisibility(View.VISIBLE);var dialog=ui.sheet("Проекты и сессии",content,"plus","Новый проект",this::newProject);
        var folders=new HashMap<String,java.util.function.Consumer<Boolean>>();var folded=new HashMap<String,Boolean>();var touched=new HashMap<String,Long>();
        Runnable fill=()->{list.removeAllViews();inactive.removeAllViews();folders.clear();folded.clear();String filter=search.getText().toString().toLowerCase(Locale.ROOT);var projects=array(snapshot,"projects");var all=array(snapshot,"sessions");var blocks=new LinkedHashMap<String,LinearLayout>();var contents=new LinkedHashMap<String,LinearLayout>();var visibleProjects=new LinkedHashMap<String,JSONObject>();for(int p=0;p<projects.length();p++){var project=projects.optJSONObject(p);String pid=project.optString("id"),name=projectName(pid);var group=ui.col();var archived=ui.col();var projectBars=resourceBars(pid,true);projectBars.setVisibility(View.GONE);var h=ui.row();Runnable[] chipSync={()->{}};var heading=button("▾  "+name,()->{});java.util.function.Consumer<Boolean> fold=closed->{group.setVisibility(closed?View.GONE:View.VISIBLE);projectBars.setVisibility(closed?View.VISIBLE:View.GONE);heading.setText((closed?"▸  ":"▾  ")+name);chipSync[0].run();};
                View.OnClickListener toggle=v->{boolean closed=group.getVisibility()!=View.GONE;fold.accept(closed);folded.put(pid,closed);touched.put(pid,System.currentTimeMillis());var c=connection;if(c!=null)io.execute(()->{try{c.request("/projects/"+pid+"/collapsed",new JSONObject().put("collapsed",closed));}catch(Exception ignored){}});};
                heading.setOnClickListener(toggle);if(filter.isEmpty()){folders.put(pid,fold);if(project.optBoolean("collapsed"))fold.accept(true);folded.put(pid,project.optBoolean("collapsed"));}setIdentity(heading,true,name,project.optString("root"),24);heading.setTooltipText("Зажмите для действий с проектом");heading.setOnLongClickListener(v->{projectActions(project,dialog);return true;});heading.setTextColor(Ui.TEXT);heading.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);var titleColumn=ui.col();titleColumn.addView(heading,new LinearLayout.LayoutParams(-1,dp(48)));titleColumn.setOnClickListener(v->heading.performClick());var bottomWidget=projectWidget(pid,"bottom");titleColumn.addView(bottomWidget,new LinearLayout.LayoutParams(-1,dp(16)));h.addView(titleColumn,new LinearLayout.LayoutParams(0,-2,1));var rightWidget=projectWidget(pid,"right");h.addView(rightWidget,new LinearLayout.LayoutParams(dp(44),dp(44)));h.addView(ui.icon("plus","Новая сессия: "+name,()->newSession(pid,dialog)),new LinearLayout.LayoutParams(dp(48),dp(48)));int activeCount=0,inactiveCount=0;JSONObject onlyActive=null;
            for(int i=0;i<all.length();i++){var s=all.optJSONObject(i);if(!pid.equals(s.optString("projectId"))||!(name+" "+s.optString("title")).toLowerCase(Locale.ROOT).contains(filter))continue;var row=ui.row();row.setBackground(ui.ripple(s.optString("id").equals(selected)?Ui.RAISED:0,12));var identity=identity(false,s.optString("title"),sessionIdentity(s));var ip=new LinearLayout.LayoutParams(dp(26),dp(26));ip.setMargins(dp(12),0,0,0);row.addView(identity,ip);var txt=ui.col();ui.pad(txt,12,12);var t=ui.label(s.optString("title"),15,Ui.TEXT);t.setMaxLines(2);txt.addView(t);txt.addView(resourceBars(s.optString("id"),false),new LinearLayout.LayoutParams(-1,dp(6)));ui.gap(txt,5);String state=s.optBoolean("running")?s.optString("phase","Работает"):s.optBoolean("queuePaused")?"На паузе":s.optInt("queued")>0?"В очереди · "+s.optInt("queued"):"Готова к работе";txt.addView(ui.label(state,12,Ui.MUTED));row.addView(txt,new LinearLayout.LayoutParams(0,-2,1));if(s.optInt("backlog")>0&&!s.optBoolean("technical")){var chip=button("["+s.optInt("backlog")+"]",()->BacklogSheet.show(this,ui,connection,snapshot,pid,s.optString("id")));chip.setContentDescription("Отложенные задачи этой сессии");row.addView(chip,new LinearLayout.LayoutParams(-2,dp(36)));}String attention=object(s,"attention").optString("kind");if(!attention.isEmpty()){var dot=ui.label("●",13,attention.equals("question")?Ui.AMBER:Ui.ACCENT);dot.setContentDescription(attention.equals("question")?"Ожидает ответа":"Новый результат");ui.pad(dot,12,0);row.addView(dot);}row.setOnClickListener(v->{dialog.dismiss();choose(s.optString("id"));});row.setOnLongClickListener(v->{sessionActions(s,dialog);return true;});if(s.optBoolean("active")){group.addView(row);onlyActive=s;activeCount++;}else{archived.addView(row);inactiveCount++;}}
            if(activeCount==1&&onlyActive!=null){var direct=onlyActive;group.removeAllViews();group.setVisibility(View.VISIBLE);projectBars.setVisibility(View.GONE);heading.setText(name);heading.setOnClickListener(v->{dialog.dismiss();choose(direct.optString("id"));});folders.remove(pid);folded.remove(pid);}
            boolean directProject=activeCount==1;int backlogTotal=project.optInt("backlog");if(backlogTotal>0){
                int onRows=0;if(!directProject)for(int i=0;i<all.length();i++){var s=all.optJSONObject(i);if(pid.equals(s.optString("projectId"))&&s.optBoolean("active")&&!s.optBoolean("technical")&&(name+" "+s.optString("title")).toLowerCase(Locale.ROOT).contains(filter))onRows+=s.optInt("backlog");}
                int offRows=Math.max(0,backlogTotal-onRows);var chip=button("",()->BacklogSheet.show(this,ui,connection,snapshot,pid,selected));chip.setContentDescription("Отложенные задачи проекта");h.addView(chip,new LinearLayout.LayoutParams(-2,dp(36)));
                chipSync[0]=()->{int shown=group.getVisibility()==View.GONE?backlogTotal:offRows;chip.setText("["+shown+"]");chip.setVisibility(shown>0?View.VISIBLE:View.GONE);};chipSync[0].run();
            }if(activeCount>0||filter.isEmpty()){var block=ui.col();block.addView(h);block.addView(projectBars,new LinearLayout.LayoutParams(-1,dp(6)));block.addView(group);blocks.put(pid,block);contents.put(pid,group);visibleProjects.put(pid,project);}if(inactiveCount>0){var archivedTitle=ui.label(name,13,Ui.TEXT);setIdentity(archivedTitle,true,name,project.optString("root"),22);inactive.addView(archivedTitle);inactive.addView(archived);}}appendFavorites(list,projects,all,filter,dialog);appendProjectHierarchy(list,blocks,contents,visibleProjects,filter.isEmpty());if(list.getChildCount()==0)list.addView(ui.label("Ничего не найдено",15,Ui.MUTED));};fill.run();search.addTextChangedListener(watch(fill));
        String[] order={projectTreeSignature()+identityIcons.generation()};Runnable refresh=()->{
            // Folding changed elsewhere (the laptop, Remote) is applied to the shown groups, without rebuilding the list.
            var values=array(snapshot,"projects");for(int i=0;i<values.length();i++){var p=values.optJSONObject(i);if(p==null)continue;String id=p.optString("id");var fold=folders.get(id);boolean closed=p.optBoolean("collapsed");if(fold!=null&&System.currentTimeMillis()-touched.getOrDefault(id,0L)>5000&&!Boolean.valueOf(closed).equals(folded.get(id))){folded.put(id,closed);fold.accept(closed);}}
            String next=projectTreeSignature()+identityIcons.generation();if(next.equals(order[0]))return;order[0]=next;int y=sc.getScrollY();fill.run();sc.post(()->sc.scrollTo(0,y));};browserOrderChanged=refresh;loadProjectIcons(true);dialog.setOnDismissListener(d->{if(browserOrderChanged==refresh)browserOrderChanged=null;});}
    private String projectTreeSignature(){return SessionOrder.signature(snapshot)+array(snapshot,"projectGroups")+array(snapshot,"projectTreeOrder")+array(snapshot,"favoriteOrder")+array(snapshot,"projects");}
    private void appendFavorites(LinearLayout list,JSONArray projects,JSONArray sessions,String filter,Dialog dialog){
        var body=ui.col();
        var available=new LinkedHashMap<String,JSONObject>();for(int p=0;p<projects.length();p++){var project=projects.optJSONObject(p);if(project!=null&&(project.optBoolean("favorite")||!project.optString("favoriteSessionId").isEmpty())&&project.optBoolean("active",true))available.put(project.optString("id"),project);}
        var ordered=new ArrayList<JSONObject>();var favoriteOrder=array(snapshot,"favoriteOrder");for(int i=0;i<favoriteOrder.length();i++){var project=available.remove(favoriteOrder.optString(i));if(project!=null)ordered.add(project);}ordered.addAll(available.values());
        for(var project:ordered){
            String pid=project.optString("id"),name=projectName(pid),chosen=project.optString("favoriteSessionId");var visible=new ArrayList<JSONObject>();
            for(int i=0;i<sessions.length();i++){var s=sessions.optJSONObject(i);if(s!=null&&pid.equals(s.optString("projectId"))&&s.optBoolean("active")&&(name+" "+s.optString("title")).toLowerCase(Locale.ROOT).contains(filter))visible.add(s);}
            if(!chosen.isEmpty()){JSONObject target=null;for(var s:visible)if(s.optString("id").equals(chosen))target=s;if(target!=null){body.addView(favoriteProjectShortcut(project,target,dialog));ui.gap(body,4);}continue;}
            if(visible.size()==1){body.addView(favoriteProjectShortcut(project,visible.get(0),dialog));ui.gap(body,4);continue;}
            if(visible.isEmpty()&&!filter.isEmpty())continue;var sessionBody=ui.col();for(var s:visible)sessionBody.addView(favoriteSessionRow(s,pid,dialog));
            var heading=button("▾  "+name,()->{});setIdentity(heading,true,name,project.optString("root"),24);heading.setTextColor(Ui.TEXT);heading.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);heading.setTooltipText("Зажмите для действий с проектом");heading.setOnLongClickListener(v->{projectActions(project,dialog);return true;});
            java.util.function.Consumer<Boolean> fold=closed->{sessionBody.setVisibility(closed?View.GONE:View.VISIBLE);heading.setText((closed?"▸  ":"▾  ")+name);};heading.setOnClickListener(v->fold.accept(sessionBody.getVisibility()!=View.GONE));
            var row=ui.row();var titleColumn=ui.col();titleColumn.addView(heading,new LinearLayout.LayoutParams(-1,dp(48)));titleColumn.addView(projectWidget(pid,"bottom"),new LinearLayout.LayoutParams(-1,dp(16)));row.addView(titleColumn,new LinearLayout.LayoutParams(0,-2,1));row.addView(projectWidget(pid,"right"),new LinearLayout.LayoutParams(dp(44),dp(44)));row.addView(ui.icon("plus","Новая сессия: "+name,()->newSession(pid,dialog)),new LinearLayout.LayoutParams(dp(48),dp(48)));
            var block=ui.col();block.addView(row);block.addView(sessionBody);body.addView(block);ui.gap(body,4);
        }
        if(body.getChildCount()==0)return;
        var heading=button("▾  Избранное",()->{});var favoriteIcon=identityIcons.named("group-favorites");favoriteIcon.setBounds(0,0,dp(20),dp(20));heading.setCompoundDrawables(favoriteIcon,null,null,null);heading.setCompoundDrawablePadding(dp(8));heading.setTextColor(Ui.AMBER);heading.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);heading.setTooltipText("Закреплённая группа проектов");heading.setOnClickListener(v->{boolean closed=body.getVisibility()!=View.GONE;body.setVisibility(closed?View.GONE:View.VISIBLE);heading.setText((closed?"▸  ":"▾  ")+"Избранное");});
        var header=ui.row();header.addView(heading,new LinearLayout.LayoutParams(0,dp(44),1));header.addView(ui.icon("grip","Переставить избранное",()->{var c=connection;if(c!=null)OrderSheet.favorites(ui,c,snapshot,io,state->{if(connection==c){applyState(state,true);scheduleRender();}});}),new LinearLayout.LayoutParams(dp(44),dp(44)));
        var wrapper=ui.col();wrapper.addView(header);wrapper.addView(body);list.addView(wrapper);ui.gap(list,6);
    }
    private View favoriteProjectShortcut(JSONObject project,JSONObject session,Dialog dialog){
        String pid=project.optString("id"),name=projectName(pid);var row=ui.row();row.setBackground(ui.ripple(session.optString("id").equals(selected)?Ui.RAISED:0,12));var identity=identity(true,name,project.optString("root"));var identityLayout=new LinearLayout.LayoutParams(dp(26),dp(26));identityLayout.setMargins(dp(12),0,0,0);row.addView(identity,identityLayout);
        var text=ui.col();ui.pad(text,12,12);text.addView(ui.label(name,15,Ui.TEXT));text.addView(resourceBars(session.optString("id"),false),new LinearLayout.LayoutParams(-1,dp(6)));ui.gap(text,5);String state=session.optBoolean("running")?session.optString("phase","Работает"):session.optBoolean("queuePaused")?"На паузе":session.optInt("queued")>0?"В очереди · "+session.optInt("queued"):"Готова к работе";text.addView(ui.label(state,12,Ui.MUTED));row.addView(text,new LinearLayout.LayoutParams(0,-2,1));row.addView(projectWidget(pid,"right"),new LinearLayout.LayoutParams(dp(44),dp(44)));
        if(session.optInt("backlog")>0&&!session.optBoolean("technical")){var chip=button("["+session.optInt("backlog")+"]",()->BacklogSheet.show(this,ui,connection,snapshot,pid,session.optString("id")));chip.setContentDescription("Отложенные задачи этой сессии");row.addView(chip,new LinearLayout.LayoutParams(-2,dp(36)));}String attention=object(session,"attention").optString("kind");if(!attention.isEmpty()){var dot=ui.label("●",13,attention.equals("question")?Ui.AMBER:Ui.ACCENT);ui.pad(dot,12,0);row.addView(dot);}
        row.setOnClickListener(v->{dialog.dismiss();choose(session.optString("id"));});row.setOnLongClickListener(v->{sessionActions(session,dialog);return true;});var block=ui.col();block.addView(row);block.addView(projectWidget(pid,"bottom"),new LinearLayout.LayoutParams(-1,dp(16)));return block;
    }
    private View favoriteSessionRow(JSONObject session,String projectId,Dialog dialog){
        var row=ui.row();row.setBackground(ui.ripple(session.optString("id").equals(selected)?Ui.RAISED:0,12));var identity=identity(false,session.optString("title"),sessionIdentity(session));var ip=new LinearLayout.LayoutParams(dp(26),dp(26));ip.setMargins(dp(12),0,0,0);row.addView(identity,ip);
        var text=ui.col();ui.pad(text,12,12);var title=ui.label(session.optString("title"),15,Ui.TEXT);title.setMaxLines(2);text.addView(title);text.addView(resourceBars(session.optString("id"),false),new LinearLayout.LayoutParams(-1,dp(6)));ui.gap(text,5);String state=session.optBoolean("running")?session.optString("phase","Работает"):session.optBoolean("queuePaused")?"На паузе":session.optInt("queued")>0?"В очереди · "+session.optInt("queued"):"Готова к работе";text.addView(ui.label(state,12,Ui.MUTED));row.addView(text,new LinearLayout.LayoutParams(0,-2,1));
        if(session.optInt("backlog")>0&&!session.optBoolean("technical")){var chip=button("["+session.optInt("backlog")+"]",()->BacklogSheet.show(this,ui,connection,snapshot,projectId,session.optString("id")));chip.setContentDescription("Отложенные задачи этой сессии");row.addView(chip,new LinearLayout.LayoutParams(-2,dp(36)));}String attention=object(session,"attention").optString("kind");if(!attention.isEmpty()){var dot=ui.label("●",13,attention.equals("question")?Ui.AMBER:Ui.ACCENT);dot.setContentDescription(attention.equals("question")?"Ожидает ответа":"Новый результат");ui.pad(dot,12,0);row.addView(dot);}
        row.setOnClickListener(v->{dialog.dismiss();choose(session.optString("id"));});row.setOnLongClickListener(v->{sessionActions(session,dialog);return true;});return row;
    }
    private void appendProjectHierarchy(LinearLayout list,Map<String,LinearLayout> blocks,Map<String,LinearLayout> contents,Map<String,JSONObject> visible,boolean respectCollapse){
        var attached=new HashSet<String>();var groupBlocks=new LinkedHashMap<String,LinearLayout>();
        for(var entry:visible.entrySet()){
            String id=entry.getKey();var project=entry.getValue();if(!project.optString("parentKind").equals("project"))continue;var parent=contents.get(project.optString("parentId"));var block=blocks.get(id);if(parent==null||block==null)continue;
            block.setPadding(dp(12),0,0,0);parent.addView(block);ui.gap(parent,4);attached.add(id);
        }
        var groups=array(snapshot,"projectGroups");
        for(int i=0;i<groups.length();i++){
            var group=groups.optJSONObject(i);if(group==null)continue;String gid=group.optString("id");var body=ui.col();
            for(var entry:visible.entrySet())if(!attached.contains(entry.getKey())&&entry.getValue().optString("parentKind").equals("group")&&entry.getValue().optString("parentId").equals(gid)){body.addView(blocks.get(entry.getKey()));ui.gap(body,4);attached.add(entry.getKey());}
            if(body.getChildCount()==0)continue;var heading=button("▾  "+group.optString("title"),()->{});var groupIcon=identityIcons.group(group.optString("title"));groupIcon.setBounds(0,0,dp(22),dp(22));heading.setCompoundDrawables(groupIcon,null,null,null);heading.setCompoundDrawablePadding(dp(8));heading.setTextColor(Ui.MUTED);heading.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);heading.setTooltipText("Зажмите для действий с группой");
            java.util.function.Consumer<Boolean> fold=closed->{body.setVisibility(closed?View.GONE:View.VISIBLE);heading.setText((closed?"▸  ":"▾  ")+group.optString("title"));};heading.setOnClickListener(v->{boolean closed=body.getVisibility()!=View.GONE;fold.accept(closed);var c=connection;if(c!=null)io.execute(()->{try{c.request("/project-groups/"+gid+"/collapsed",new JSONObject().put("collapsed",closed));}catch(Exception ignored){}});});heading.setOnLongClickListener(v->{projectGroupActions(group);return true;});
            var wrapper=ui.col();wrapper.addView(heading,new LinearLayout.LayoutParams(-1,dp(44)));wrapper.addView(body);groupBlocks.put(gid,wrapper);if(respectCollapse&&group.optBoolean("collapsed"))fold.accept(true);
        }
        var placedGroups=new HashSet<String>();var order=array(snapshot,"projectTreeOrder");
        for(int i=0;i<order.length();i++){String key=order.optString(i);
            if(key.startsWith("group:")){String id=key.substring(6);var block=groupBlocks.get(id);if(block!=null&&placedGroups.add(id)){list.addView(block);ui.gap(list,6);}}
            else if(key.startsWith("project:")){String id=key.substring(8);var block=blocks.get(id);if(block!=null&&!attached.contains(id)){list.addView(block);ui.gap(list,8);attached.add(id);}}
        }
        for(var entry:groupBlocks.entrySet())if(placedGroups.add(entry.getKey())){list.addView(entry.getValue());ui.gap(list,6);}
        for(var entry:visible.entrySet())if(!attached.contains(entry.getKey())){list.addView(blocks.get(entry.getKey()));ui.gap(list,8);}
    }
    private void newProjectGroup(){
        var edit=ui.edit("Название группы");new AlertDialog.Builder(this).setTitle("Новая группа проектов").setView(ui.field(edit)).setNegativeButton("Отмена",null).setPositiveButton("Создать",(d,w)->{String title=edit.getText().toString().trim();if(!title.isEmpty())postProjectTree("/project-groups",Connection.json("title",title));}).show();
    }
    private void projectGroupActions(JSONObject group){
        String id=group.optString("id"),title=group.optString("title");new ActionMenu(ui,title,"Группа проектов")
            .action("edit","Переименовать",null,()->{var edit=ui.edit("Название");edit.setText(title);new AlertDialog.Builder(this).setTitle("Название группы").setView(ui.field(edit)).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",(d,w)->postProjectTree("/project-groups/"+id+"/rename",Connection.json("title",edit.getText().toString()))).show();})
            .action("grip","Переставить","Между группами и проектами верхнего уровня",()->{var c=connection;OrderSheet.catalog(ui,c,snapshot,new JSONObject(),io,state->{if(connection==c){applyState(state,true);scheduleRender();}});})
            .danger("close","Удалить группу","Проекты вернутся на верхний уровень",true,()->new AlertDialog.Builder(this).setTitle("Удалить группу?").setMessage(title).setNegativeButton("Отмена",null).setPositiveButton("Удалить",(d,w)->postProjectTree("/project-groups/"+id+"/remove",new JSONObject())).show()).show();
    }
    private void projectActions(JSONObject project,Dialog parent){
        String id=project.optString("id");new ActionMenu(ui,projectName(id),"Управление проектом")
            .action("check",project.optBoolean("favorite")?"Убрать из избранного":"В избранное",project.optBoolean("favorite")?"Проект останется на обычном месте":"Проект также появится в закреплённой группе",()->postProjectTree("/projects/"+id+"/favorite",Connection.json("favorite",!project.optBoolean("favorite"))))
            .action("folder","Переместить","В группу, под другой проект или наверх",()->moveProject(project))
            .action("grip","Переставить рядом","Группы и проекты с тем же родителем",()->{var c=connection;OrderSheet.catalog(ui,c,snapshot,project,io,state->{if(connection==c){applyState(state,true);scheduleRender();}});})
            .action("plus","Новая группа",null,this::newProjectGroup).show();
    }
    private void moveProject(JSONObject project){
        var labels=new ArrayList<String>();var kinds=new ArrayList<String>();var ids=new ArrayList<String>();labels.add("Верхний уровень");kinds.add("root");ids.add("");
        var groups=array(snapshot,"projectGroups");for(int i=0;i<groups.length();i++){var group=groups.optJSONObject(i);labels.add("Группа · "+group.optString("title"));kinds.add("group");ids.add(group.optString("id"));}
        var projects=array(snapshot,"projects");for(int i=0;i<projects.length();i++){var parent=projects.optJSONObject(i);if(parent.optString("id").equals(project.optString("id")))continue;labels.add("Дочерний от · "+projectName(parent.optString("id")));kinds.add("project");ids.add(parent.optString("id"));}
        int selected=0;for(int i=0;i<labels.size();i++)if(kinds.get(i).equals(project.optString("parentKind","root"))&&ids.get(i).equals(project.optString("parentId")))selected=i;final int initial=selected;
        new AlertDialog.Builder(this).setTitle("Куда поместить проект").setSingleChoiceItems(labels.toArray(String[]::new),selected,null).setNegativeButton("Отмена",null).setPositiveButton("Готово",(dialog,which)->{int choice=((AlertDialog)dialog).getListView().getCheckedItemPosition();if(choice<0)choice=initial;postProjectTree("/projects/"+project.optString("id")+"/parent",Connection.json("kind",kinds.get(choice),"parentId",ids.get(choice)));}).show();
    }
    private void postProjectTree(String path,JSONObject body){var c=connection;if(c==null)return;ui.async("project-tree:"+path,"Сохраняем…",io,()->{c.request(path,body);return c.request("/state",null);},state->{if(connection==c){applyState(state,true);scheduleRender();}});}
    private ImageView projectWidget(String projectId,String slot){
        return new ImageView(this){
            String version="";
            final Runnable refresh=()->{
                JSONObject widget=new JSONObject();var values=array(snapshot,"projects");for(int i=0;i<values.length();i++){var p=values.optJSONObject(i);if(p.optString("id").equals(projectId))widget=object(object(p,"widget"),slot);}
                String next=widget.optString("version");if(!next.equals(version)){version=next;if(next.isEmpty())setImageDrawable(null);else cachedPng("widget-"+projectId+"-"+slot,"/project-widget.png?project="+projectId+"&slot="+slot,next,image->{if(next.equals(version))setImageBitmap(image);},()->{if(next.equals(version)){version="";setImageDrawable(null);}});}
                setVisibility(next.isEmpty()?View.GONE:View.VISIBLE);setContentDescription(widget.optString("description"));main.postDelayed(this.refresh,2000);
            };
            {setScaleType(ImageView.ScaleType.FIT_START);setAdjustViewBounds(true);}
            @Override protected void onAttachedToWindow(){super.onAttachedToWindow();refresh.run();}
            @Override protected void onDetachedFromWindow(){main.removeCallbacks(refresh);super.onDetachedFromWindow();}
        };
    }
    private void newSession(String project,Dialog parent){
        String key="create:"+project;if(ui.pending(key))return;var edit=ui.edit("Название сессии");
        var dialog=new AlertDialog.Builder(this).setTitle("Новая сессия").setView(ui.field(edit)).setNegativeButton("Отмена",null).setPositiveButton("Создать",null).create();dialog.show();
        ui.click(dialog.getButton(AlertDialog.BUTTON_POSITIVE),()->{String name=edit.getText().toString().trim();var c=connection;ui.async(key,"Создаём…",io,()->c.request("/sessions",Connection.json("projectId",project,"title",name.isEmpty()?"Новая сессия":name)),result->{dialog.dismiss();if(connection==c){parent.dismiss();choose(result.optString("id"));}});});
    }
    private void newProject(Dialog parent){
        if(connection==null)return;var c=connection;
        ProjectCreateSheet.show(this,ui,c,io,result->{if(connection!=c)return;applyState(object(result,"state"),true);if(parent!=null)parent.dismiss();String session=object(result,"project").optString("sessionId");if(!session.isEmpty())choose(session);else{scheduleRender();sessions();}});
    }
    private void sessionActions(JSONObject s,Dialog parent){
        var owner=project(s.optString("projectId"));boolean favorite=owner.optString("favoriteSessionId").equals(s.optString("id"));
        new ActionMenu(ui,s.optString("title","Сессия"),"Управление сессией")
            .group("Сессия")
            .action("check",favorite?"Убрать из избранного":"В избранное",favorite?"Останется в обычном дереве":"В проекте закрепляется только одна сессия",()->postProjectTree("/sessions/"+s.optString("id")+"/favorite",Connection.json("favorite",!favorite)))
            .action("queue","Переставить сессии","Изменить порядок в списке",()->{var c=connection;OrderSheet.sessions(ui,c,snapshot,s,io,state->{if(connection==c){applyState(state,true);scheduleRender();}});})
            .action("edit","Переименовать",null,()->{var e=ui.edit("Название");e.setText(s.optString("title"));new AlertDialog.Builder(this).setTitle("Название сессии").setView(ui.field(e)).setNegativeButton("Отмена",null).setPositiveButton("Сохранить",(a,b)->{commandFor(s.optString("id"),"rename",Connection.json("title",e.getText().toString()));if(parent!=null)parent.dismiss();}).show();})
            .action("archive",s.optBoolean("active")?"В неактивные":"Вернуть в активные","История разговора сохранится",()->{commandFor(s.optString("id"),"active",Connection.json("active",!s.optBoolean("active")));if(parent!=null)parent.dismiss();}).show();
    }

    private void history(boolean searchMode){hideKeyboard();var content=ui.col();ui.pad(content,16,8);var search=ui.edit(searchMode?"Поиск по всем сообщениям":"Найти запрос");search.setSingleLine();content.addView(search);ui.gap(content,8);var list=ui.col();var sc=new ScrollView(this);sc.addView(list);content.addView(sc,new LinearLayout.LayoutParams(-1,0,1));var dialog=ui.sheet(searchMode?"Поиск в разговоре":"Запросы в разговоре",content);Runnable fill=()->{list.removeAllViews();String q=search.getText().toString().toLowerCase(Locale.ROOT);var all=array(conversation(),"messages");int count=0;for(int i=all.length()-1;i>=0;i--){var m=all.optJSONObject(i);String text=m.optString("text");if((!searchMode&&!m.optString("role").equals("user"))||!text.toLowerCase(Locale.ROOT).contains(q))continue;int found=text.toLowerCase(Locale.ROOT).indexOf(q);String excerpt=text.substring(Math.max(0,found-45),Math.min(text.length(),Math.max(0,found-45)+200)).replace('\n',' ');var item=button((m.optString("role").equals("user")?"Вы · ":ModelChoices.executor(m)+" · ")+excerpt,()->{dialog.dismiss();timeline.jump(m.optLong("sequence"));});item.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);item.setMaxLines(3);item.setEllipsize(TextUtils.TruncateAt.END);ui.pad(item,12,12);list.addView(item);ui.gap(list,8);if(++count==100)break;}if(count==0)list.addView(ui.label(q.isEmpty()?"Здесь появятся ваши запросы":"Ничего не найдено",15,Ui.MUTED));};fill.run();search.addTextChangedListener(watch(fill));}
    private String pinnedFile(){return session().optString("pinnedFile","");}
    private void openPinned(){String pinned=pinnedFile();if(pinned.isEmpty())return;previewFile(pinned);}
    private void artifacts(){
        hideKeyboard();String id=selected;var c=connection;
        var gallery=new Gallery(ui,array(conversation(),"artifacts"),(item,ready,failed)->pictures.load(c,id,ImageStore.artifact(item.id()),ImageStore.TILE,false,file->ImageStore.bitmap(file,ImageStore.TILE*2),ready,failed));
        var shown=new Viewing(id,gallery.images.stream().map(item->ImageStore.artifact(item.id())).toArray(String[]::new),gallery.images.stream().map(Gallery.Item::title).toArray(String[]::new));
        gallery.show(pinnedFile(),this::openPinned,index->viewImages(shown,index),item->preview(item.id()));
    }
    private void activityDetails(){var content=ui.col();ui.pad(content,20,16);var p=object(session(),"progress");content.addView(ui.label(p.optString("detail","Работа приостановлена. Сообщения сохранены в очереди."),16,Ui.TEXT));ui.gap(content,16);content.addView(ui.label("Выполнено действий: "+p.optInt("completedActions"),13,Ui.MUTED));var recent=array(p,"recent");for(int i=0;i<recent.length();i++){ui.gap(content,16);content.addView(ui.label(recent.optString(i),14,Ui.MUTED));}var sc=new ScrollView(this);sc.addView(content);var frame=ui.col();frame.addView(sc);ui.sheet("Текущая работа",frame);}

    private void modelSettings(){
        if(selected.isEmpty()||ui.pending("models")||ui.pending("settings:"+selected)||modelDialog!=null)return;
        String id=selected;var c=connection;long version=screenVersion;
        ui.async("models","Загружаем модели…",modelButton,io,()->c.request("/models?session="+id,null),result->{
            if(connection!=c||!id.equals(selected)||version!=screenVersion)return;
            if(!result.optBoolean("available",true)){error(new IOException(result.optString("error","Каталог моделей недоступен")));return;}
            var preferred=object(session(),"preferences");var models=ModelChoices.merge(result,preferred);
            showModelSettings(id,c,models,preferred);
        },()->{controls();if(connection==c&&id.equals(selected))render();});
    }
    private void showModelSettings(String id,Connection c,JSONArray models,JSONObject pref){
        var content=ui.col();ui.pad(content,20,12);content.addView(ui.label("Исполнитель и модель",13,Ui.MUTED));var model=new Spinner(this);var effort=new Spinner(this);
        model.setBackground(ui.shape(Ui.RAISED,12));effort.setBackground(ui.shape(Ui.RAISED,12));ui.pad(model,8,0);ui.pad(effort,8,0);
        var names=new ArrayList<String>();int index=0;for(int i=0;i<models.length();i++){var m=models.optJSONObject(i);names.add(m.optString("displayName",ModelChoices.text(m,"model")));if(ModelChoices.same(m,pref))index=i;}
        model.setAdapter(choiceAdapter(names));model.setSelection(index);content.addView(model,new LinearLayout.LayoutParams(-1,dp(56)));ui.gap(content,16);content.addView(ui.label("Усилие",13,Ui.MUTED));content.addView(effort,new LinearLayout.LayoutParams(-1,dp(56)));ui.gap(content,16);
        var hint=ui.label("",13,Ui.MUTED);content.addView(hint);ui.gap(content,16);content.addView(ui.label("Применится к следующему запуску. Текущая работа продолжит с прежними параметрами.",14,Ui.MUTED));ui.gap(content,16);
        var frame=ui.col();var sc=new ScrollView(this);sc.addView(content);frame.addView(sc,new LinearLayout.LayoutParams(-1,0,1));var dialog=ui.sheet("Модель и усилие",frame);modelDialog=dialog;ui.compact(dialog,460);
        var values=new ArrayList<String>();final String[] chosen={ModelChoices.text(pref,"reasoningEffort")};final int[] current={index};
        final Runnable[] updateValidity={()->{}};var apply=ui.primary("Применить",()->{
            if(!id.equals(selected)||connection!=c)return;String key="settings:"+id;if(ui.pending(key))return;
            var m=models.optJSONObject(current[0]);String value=chosen[0];model.setEnabled(false);effort.setEnabled(false);hint.setText("Сохраняем настройки…");
            ui.async(key,"Сохраняем…",io,()->c.request("/sessions/"+id+"/settings",ModelChoices.settings(m,value)),data->dialog.dismiss(),()->{updateValidity[0].run();controls();});
        });frame.addView(apply);
        Runnable validity=()->{boolean supported=ModelChoices.efforts(models.optJSONObject(current[0])).contains(chosen[0]);boolean saving=ui.pending("settings:"+id);apply.setEnabled(supported&&!saving);model.setEnabled(!saving);effort.setEnabled(!saving);hint.setText(saving?"Сохраняем настройки…":supported?"Выбранное усилие сохраняется при смене совместимой модели.":"Эта модель не поддерживает выбранное усилие. Выберите другое или «Авто».");hint.setTextColor(supported?Ui.MUTED:Ui.AMBER);};
        Runnable rebuild=()->{values.clear();var definition=models.optJSONObject(current[0]);values.addAll(ModelChoices.efforts(definition));if(!values.contains(chosen[0]))values.add(chosen[0]);var labels=new ArrayList<String>();String auto=ModelChoices.text(definition,"configuredEffort").isEmpty()?ModelChoices.text(definition,"defaultReasoningEffort"):ModelChoices.text(definition,"configuredEffort");for(String v:values)labels.add(v.isEmpty()?"Авто"+(auto.isEmpty()?"":" · "+effortLabel(auto)):effortLabel(v));effort.setOnItemSelectedListener(null);effort.setAdapter(choiceAdapter(labels));effort.setSelection(values.indexOf(chosen[0]));effort.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){public void onNothingSelected(AdapterView<?> p){}public void onItemSelected(AdapterView<?> p,View v,int pos,long item){if(pos>=0&&pos<values.size())chosen[0]=values.get(pos);validity.run();}});validity.run();};
        rebuild.run();model.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){public void onNothingSelected(AdapterView<?> p){}public void onItemSelected(AdapterView<?> p,View v,int pos,long item){if(pos!=current[0]){current[0]=pos;rebuild.run();}}});
        updateValidity[0]=validity;
        dialog.setOnDismissListener(d->{if(modelDialog==dialog)modelDialog=null;controls();});controls();
    }
    private String effortLabel(String e){return ModelChoices.label(e);}
    private final Map<String,View> questionCards=new HashMap<>();
    /** A card lives as long as its request, so a choice or typed text survives other requests arriving and switching sessions. */
    private void renderQuestions(){
        var req=array(conversation(),"requests");if(req.toString().equals(questionSignature))return;questionSignature=req.toString();questions.removeAllViews();
        for(int i=0;i<req.length();i++){var request=req.optJSONObject(i);questions.addView(questionCards.computeIfAbsent(request.optString("id"),id->QuestionCard.of(this,ui,request,(answer,failed)->sendAnswer(id,answer,failed))));}
    }
    private void sendAnswer(String id,JSONObject answer,Runnable failed){
        var c=connection;boolean[] sent={false};
        ui.async("answer:"+id,"Отправляем ответ…",io,()->c.request("/answer",Connection.json("id",id,"answer",answer)),result->{sent[0]=true;poll();},()->{if(!sent[0]){failed.run();poll();}});
    }

    private void pickImage(){if(busy||pendingUrgent!=null||selected.isEmpty())return;var intent=new Intent(Intent.ACTION_OPEN_DOCUMENT);intent.setType("image/*");intent.addCategory(Intent.CATEGORY_OPENABLE);intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true);startActivityForResult(intent,41);}
    @Override protected void onActivityResult(int request,int result,Intent data){super.onActivityResult(request,result,data);if(request==41&&result==RESULT_OK&&data!=null){if(data.getClipData()!=null){for(int i=0;i<data.getClipData().getItemCount();i++)upload(data.getClipData().getItemAt(i).getUri());}else if(data.getData()!=null)upload(data.getData());}}
    private void upload(Uri uri){
        if(selected.isEmpty()||busy||pendingUrgent!=null)return;
        if(draftAttachments.length()+uploading>=12){Toast.makeText(this,"К одному сообщению можно прикрепить до 12 изображений",Toast.LENGTH_LONG).show();return;}
        String id=selected;var c=connection;uploading++;controls();Toast.makeText(this,"Добавляем изображение…",Toast.LENGTH_SHORT).show();
        io.execute(()->{java.net.HttpURLConnection request=null;try{
            byte[] original;try(var in=getContentResolver().openInputStream(uri);var out=new ByteArrayOutputStream()){byte[] b=new byte[16384];int n;while((n=in.read(b))!=-1){if(out.size()+n>24_000_000)throw new IOException("Изображение больше 24 МБ");out.write(b,0,n);}original=out.toByteArray();}
            var bounds=new BitmapFactory.Options();bounds.inJustDecodeBounds=true;BitmapFactory.decodeByteArray(original,0,original.length,bounds);if(bounds.outWidth<=0||bounds.outHeight<=0)throw new IOException("Не удалось прочитать изображение");
            var options=new BitmapFactory.Options();while(Math.max(bounds.outWidth,bounds.outHeight)/Math.max(1,options.inSampleSize)>4096)options.inSampleSize=options.inSampleSize==0?2:options.inSampleSize*2;
            Bitmap bitmap=BitmapFactory.decodeByteArray(original,0,original.length,options);if(bitmap==null)throw new IOException("Не удалось открыть изображение");
            byte[] bytes;try(var out=new ByteArrayOutputStream()){bitmap.compress(Bitmap.CompressFormat.PNG,100,out);bytes=out.toByteArray();}finally{bitmap.recycle();}
            request=c.open("/attachment.png");request.setRequestMethod("POST");request.setDoOutput(true);request.setFixedLengthStreamingMode(bytes.length);request.setRequestProperty("Content-Type","image/png");request.setRequestProperty("X-Tethium-Approve-Large","true");try(var out=request.getOutputStream()){out.write(bytes);}
            int status=request.getResponseCode();if(status!=201)throw new IOException(request.getResponseMessage());String attachment=request.getHeaderField("X-Tethium-Attachment-Id");if(attachment==null||attachment.isEmpty())throw new IOException("Ноутбук не вернул идентификатор изображения");
            var uploaded=Connection.json("id",attachment,"width",Integer.parseInt(request.getHeaderField("X-Tethium-Width")),"height",Integer.parseInt(request.getHeaderField("X-Tethium-Height")));
            File thumbnail=new File(getFilesDir(),attachment+".png");try(var out=new FileOutputStream(thumbnail)){out.write(bytes);}
            main.post(()->{try{var items=new JSONArray(prefs.getString("attachments."+id,"[]"));items.put(uploaded);prefs.edit().putString("attachments."+id,items.toString()).apply();if(selected.equals(id)){draftAttachments=items;renderAttachments();}}catch(Exception e){error(e);}finally{uploading--;controls();}});
        }catch(Exception e){main.post(()->{uploading--;controls();});error(e);}finally{if(request!=null)request.disconnect();}});
    }
    private void renderAttachments(){if(attachments==null)return;attachments.removeAllViews();if(draftAttachments.length()==0)return;var line=ui.row();ui.pad(line,8,8);for(int i=0;i<draftAttachments.length();i++){var item=draftAttachments.optJSONObject(i);String id=item.optString("id");var tile=ui.col();var image=new ImageView(this);var options=new BitmapFactory.Options();options.inSampleSize=8;image.setImageBitmap(BitmapFactory.decodeFile(new File(getFilesDir(),id+".png").toString(),options));image.setScaleType(ImageView.ScaleType.CENTER_CROP);image.setOnClickListener(v->ImagePreview.local(this,ui,pictures,new File(getFilesDir(),id+".png")));image.setContentDescription("Вложенное изображение");tile.addView(image,new LinearLayout.LayoutParams(dp(64),dp(48)));tile.addView(ui.icon("close","Убрать изображение",()->{if(busy||pendingUrgent!=null)return;var rest=new JSONArray();for(int j=0;j<draftAttachments.length();j++)if(!id.equals(draftAttachments.optJSONObject(j).optString("id")))rest.put(draftAttachments.optJSONObject(j));draftAttachments=rest;saveDraft();renderAttachments();controls();}),new LinearLayout.LayoutParams(dp(64),dp(48)));line.addView(tile);}var sc=new HorizontalScrollView(this);sc.addView(line);attachments.addView(sc);}

    private void quota(){
        var content=ui.col();ui.pad(content,20,16);var machine=object(snapshot,"machineUsage");
        content.addView(ui.label(String.format(Locale.getDefault(),"CPU  %.0f%% / %.0f%%   ·   RAM  %.1f / %.1f ГБ",machine.optDouble("cpuOurs",0),machine.optDouble("cpuOther",0),machine.optDouble("memoryOurs",0)/1073741824,machine.optDouble("memoryOther",0)/1073741824),12,Ui.MUTED));
        content.addView(ui.label("Tethium / остальная система · ноутбук",11,Ui.MUTED));var q=object(snapshot,"quota");long updated=q.optLong("updatedAt");
        content.addView(ui.label(updated>0?"Обновлено "+new java.text.SimpleDateFormat("HH:mm",Locale.ROOT).format(new Date(updated))+" · раз в 5 минут":"Данные пока недоступны",13,Ui.MUTED));
        boolean authRequired=object(q,"authRequired").optBoolean("claude"),authShown=false;var buckets=array(q,"buckets");
        for(int i=0;i<buckets.length();i++){
            var b=buckets.optJSONObject(i);String id=b.optString("id");
            if(authRequired&&id.startsWith("claude")){if(!authShown){addClaudeAuth(content,q);authShown=true;}continue;}
            ui.gap(content,24);content.addView(ui.title(b.optString("label","Codex")));var windows=array(b,"windows");
            for(int j=0;j<windows.length();j++){
                var w=windows.optJSONObject(j);int minutes=w.optInt("durationMinutes"),left=w.optInt("remainingPercent");ui.gap(content,16);var count=object(q,"resetCredits");boolean codex=id.equals("codex");
                String label=(minutes==10080?"Неделя"+(codex&&count.has("availableCount")?" ["+count.optInt("availableCount")+"]":""):minutes>=60?minutes/60+" ч":minutes+" мин")+" · осталось "+left+"%";
                var period=ui.label(label,16,Ui.TEXT);period.setMinHeight(dp(48));period.setGravity(Gravity.CENTER_VERTICAL);content.addView(period);
                if(codex&&left<=5&&count.optInt("availableCount")>0&&q.optBoolean("resetSupported")){period.setTextColor(Ui.ACCENT);period.setOnClickListener(v->{var popup=new PopupMenu(this,period);popup.getMenu().add("Использовать один сброс…").setOnMenuItemClickListener(item->{resetQuota();return true;});popup.show();});}
                var bar=new ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal);bar.setProgressTintList(android.content.res.ColorStateList.valueOf(left<=20?Ui.AMBER:Ui.ACCENT));bar.setProgress(left);content.addView(bar,new LinearLayout.LayoutParams(-1,dp(12)));
                long reset=w.optLong("resetsAt");if(reset>0)content.addView(ui.label("Сброс "+new java.text.SimpleDateFormat("dd.MM HH:mm",Locale.ROOT).format(new Date(reset*1000)),12,Ui.MUTED));
            }
        }
        if(authRequired&&!authShown)addClaudeAuth(content,q);
        var frame=ui.col();var sc=new ScrollView(this);sc.addView(content);frame.addView(sc);ui.sheet("Квота",frame);
    }
    private void addClaudeAuth(LinearLayout content,JSONObject quota){
        ui.gap(content,24);content.addView(ui.title("Claude"));boolean running=object(quota,"authLogin").optBoolean("running");
        var login=ui.label(running?"Открываем авторизацию…":"Нужна авторизация · открыть вход",16,running?Ui.MUTED:Ui.ACCENT);login.setMinHeight(dp(52));login.setGravity(Gravity.CENTER_VERTICAL);login.setPadding(dp(12),0,dp(12),0);login.setBackground(ui.ripple(Ui.RAISED,8));if(!running)login.setOnClickListener(v->claudeAuth());content.addView(login);
    }
    private void claudeAuth(){
        if(ui.pending("claude-auth"))return;var c=connection;
        ui.async("claude-auth","Открываем вход Claude…",io,()->c.request("/claude/auth/login",Connection.json()),result->{Toast.makeText(this,"Страница входа открыта на ноутбуке",Toast.LENGTH_LONG).show();poll();});
    }
    private void resetQuota(){
        if(ui.pending("quota-reset"))return;var dialog=new AlertDialog.Builder(this).setTitle("Использовать один сброс?").setMessage("Это потратит один доступный сброс лимита Codex.").setNegativeButton("Отмена",null).setPositiveButton("Использовать",null).create();dialog.show();
        ui.click(dialog.getButton(AlertDialog.BUTTON_POSITIVE),()->{String key=prefs.getString("quotaResetRequest",null);if(key==null){key=UUID.randomUUID().toString();prefs.edit().putString("quotaResetRequest",key).apply();}String request=key;var c=connection;
            ui.async("quota-reset","Применяем сброс…",io,()->c.request("/quota/reset",Connection.json("requestId",request,"confirmed",true)),result->{prefs.edit().remove("quotaResetRequest").apply();dialog.dismiss();Toast.makeText(this,switch(result.optString("outcome")){case "reset","alreadyRedeemed"->"Сброс применён";case "noCredit"->"Доступные сбросы закончились";case "nothingToReset"->"Сейчас нечего сбрасывать";default->result.optString("outcome");},Toast.LENGTH_LONG).show();poll();});
        });
    }
    private void renderQuotaSummary(){
        if(quotaSummary==null)return;
        var quota=object(snapshot,"quota");boolean authRequired=object(quota,"authRequired").optBoolean("claude"),authShown=false;
        var text=new SpannableStringBuilder();var descriptions=new ArrayList<String>();var buckets=array(quota,"buckets");
        for(int i=0;i<buckets.length();i++){
            var bucket=buckets.optJSONObject(i);if(bucket==null)continue;String id=bucket.optString("id");
            if(authRequired&&id.startsWith("claude")){if(!authShown){if(text.length()>0)text.append("/");int start=text.length();text.append("вход");text.setSpan(new android.text.style.ForegroundColorSpan(Ui.AMBER),start,text.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);descriptions.add("Claude: нужна авторизация");authShown=true;}continue;}
            var windows=array(bucket,"windows");Integer left=null;
            for(int j=0;j<windows.length();j++){var window=windows.optJSONObject(j);if(window!=null&&window.opt("remainingPercent") instanceof Number n){int value=Math.max(0,Math.min(100,n.intValue()));left=left==null?value:Math.min(left,value);}}
            if(text.length()>0)text.append("/");int start=text.length();text.append(left==null?"—":left+"%");
            text.setSpan(new android.text.style.ForegroundColorSpan(left==null?Ui.MUTED:left<=5?Ui.RED:left<=20?Ui.AMBER:Ui.GREEN),start,text.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            descriptions.add(bucket.optString("label")+": "+(left==null?"нет данных":left+"%"));
        }
        if(authRequired&&!authShown){if(text.length()>0)text.append("/");int start=text.length();text.append("вход");text.setSpan(new android.text.style.ForegroundColorSpan(Ui.AMBER),start,text.length(),Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);descriptions.add("Claude: нужна авторизация");}
        if(text.length()==0)text.append("—");
        if(!TextUtils.equals(quotaSummary.getText(),text))quotaSummary.setText(text);
        String description="Остаток квоты · "+String.join("; ",descriptions)+". Нажмите для подробностей";
        quotaSummary.setContentDescription(description);quotaSummary.setTooltipText(description);
    }
    private void menu(){
        hideKeyboard();boolean autoQuota=object(session(),"quotaWait").optBoolean("autoResume");
        new ActionMenu(ui,session().optString("title","Tethium"),projectName(session().optString("projectId")))
            .group("Разговор")
            .action("settings","Модель и усилие",modelButton.getText().toString(),!selected.isEmpty()&&!ui.pending("models"),this::modelSettings)
            .action("session-chat","Настройки сессии","Название и активность",!selected.isEmpty(),()->sessionActions(session(),null))
            .action("down","В конец разговора",null,()->timeline.toEnd())
            .action("image","Закреплённый файл",pinnedFile().isEmpty()?"В этой сессии файл не закреплён":pinnedFile(),!pinnedFile().isEmpty(),this::openPinned)
            .group("Продолжение работы")
            .toggle("refresh","Ждать восстановления квоты",autoQuota?"Продолжим автоматически":"Продолжение вручную",autoQuota,()->command("quota-auto",Connection.json("enabled",!autoQuota)))
            .action("bolt","Автоматика",autonomyState(object(session(),"autonomy").optString("state")),!selected.isEmpty(),this::automationMenu)
            .toggle("edit","Мысли Claude в ответе",ChatTimeline.showThoughts?"Показываются приглушённо":"Скрыты",ChatTimeline.showThoughts,()->{ChatTimeline.showThoughts=!ChatTimeline.showThoughts;prefs.edit().putBoolean("showThoughts",ChatTimeline.showThoughts).apply();if(timeline!=null)timeline.render(history,"",true);scheduleRender();})
            .action("history","Напоминания",Reminders.list(this).length()==0?"Пишутся в чате: «напомни через 2 часа …»":"Активных: "+Reminders.list(this).length(),()->{if(reminders!=null)reminders.showList();})
            .group("Ноутбук и приложения")
            .action("laptop","Запрос UAC","Права администратора на ноутбуке",()->{if(uac!=null)uac.show();})
            .action("plus","Новый проект","Создать папку на ноутбуке или добавить существующую",()->newProject(null))
            .action("folder","Файлы","Обмен между телефоном и ноутбуком",()->startActivity(new Intent(this,FileManagerActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)))
            .action("history","Git проекта","Изменения и коммиты с дифами",()->{String pid=session().optString("projectId");GitSheet.show(this,ui,connection,pid,projectName(pid));})
            .action("gauge","Квота",null,this::quota)
            .action("chart","Расход токенов","Проекты и сессии",()->UsageSheet.show(this,ui,connection,snapshot))
            .action("store","Магазин приложений","Установка и обновление наших APK",()->AppUpdates.show(this,ui,connection))
            .action("laptop","Подключение",online?(connection!=null&&connection.remote()?"Cloudflare · сквозное шифрование":"Домашняя сеть · напрямую"):"Нет связи с ноутбуком",this::connectionInfo).show();
    }
    private void connectionInfo(){
        if(connection==null){pairing();return;}var c=connection;
        ui.async("gateway-info","Считаем трафик…",io,()->c.request("/gateway/status",null),info->{var traffic=object(info,"traffic");var today=object(traffic,"today");var total=object(traffic,"total");long worker=traffic.optLong("estimatedWorkerRequests"),durable=traffic.optLong("estimatedDurableRequests"),limit=traffic.optLong("freeDailyRequests",100_000);String text=(c.remote()?"Сейчас: Cloudflare relay\nAES-GCM между телефоном и ноутбуком":"Сейчас: домашняя сеть, напрямую")+"\n\nСегодня\nCloudflare  ↑ "+bytes(today.optLong("cloudflareUp"))+"  ↓ "+bytes(today.optLong("cloudflareDown"))+"\nLAN  ↑ "+bytes(today.optLong("lanUp"))+"  ↓ "+bytes(today.optLong("lanDown"))+"\nFree: Worker ≈ "+worker+" / "+limit+" · DO ≈ "+durable+" / "+limit+"\n\nЗа всё время\nCloudflare  ↑ "+bytes(total.optLong("cloudflareUp"))+"  ↓ "+bytes(total.optLong("cloudflareDown"))+"\nLAN  ↑ "+bytes(total.optLong("lanUp"))+"  ↓ "+bytes(total.optLong("lanDown"));new AlertDialog.Builder(this).setTitle("Подключение").setMessage(text).setNegativeButton("Закрыть",null).setPositiveButton("Привязать заново",(d,w)->pairing()).show();});
    }
    private static String bytes(long value){if(value<1024)return value+" Б";if(value<1024*1024)return String.format(Locale.ROOT,"%.1f КБ",value/1024d);if(value<1024L*1024*1024)return String.format(Locale.ROOT,"%.1f МБ",value/1048576d);return String.format(Locale.ROOT,"%.2f ГБ",value/1073741824d);}
    private static String autonomyState(String state){return switch(state){case "active"->"Автономная работа включена";case "waiting"->"Ждём результат подсессии";case "paused"->"Автономная работа на паузе";case "blocked"->"Автоматике нужна помощь";case "complete"->"Цель завершена";default->"Автономная работа выключена";};}
    private void renderAutomationBadge(){
        if(automationBadge==null)return;String state=object(session(),"autonomy").optString("state");
        automationBadge.setVisibility(java.util.Set.of("active","waiting","paused","blocked").contains(state)?View.VISIBLE:View.GONE);
        automationBadge.setText(state.equals("paused")?"Авто Ⅱ":state.equals("blocked")?"Авто !":state.equals("waiting")?"Авто ⋯":"Авто");
        automationBadge.setTextColor(state.equals("blocked")?Ui.RED:state.equals("paused")||state.equals("waiting")?Ui.AMBER:Ui.ACCENT);
        automationBadge.setContentDescription(autonomyState(state)+". Подробности и управление");automationBadge.setTooltipText(autonomyState(state));
    }
    private void automationMenu(){
        if(selected.isEmpty())return;hideKeyboard();String id=selected;var a=object(session(),"autonomy");String state=a.optString("state"),goal=a.optString("goal"),goalId=a.optString("goalId");
        String preview=goal.replaceAll("\\s+"," ").strip();if(preview.length()>140)preview=preview.substring(0,140)+"…";
        var menu=new ActionMenu(ui,"Автоматика",session().optString("title"))
            .group("Автономная работа")
            .action("bolt",autonomyState(state),preview.isBlank()?"Цель ещё не задана":preview,()->automationDetails(a));
        boolean ready=online&&!ui.pending(commandKey(id,"autonomy"));
        if(java.util.Set.of("active","waiting").contains(state))menu.action("pause","Приостановить","Сохранить цель",ready,()->commandFor(id,"autonomy",Connection.json("action","pause")));
        if(state.equals("paused"))menu.action("refresh","Продолжить","Вернуться к сохранённой цели",ready,()->commandFor(id,"autonomy",Connection.json("action","resume","goalId",goalId,"resumeQueue",true)));
        if(state.equals("blocked")&&!goal.isBlank())menu.action("refresh","Продолжить","Повторить работу над целью",ready,()->commandFor(id,"autonomy",Connection.json("action","start","goal",goal,"resumeQueue",true)));
        menu.action("edit",java.util.Set.of("off","complete","").contains(state)?"Включить…":"Изменить цель…","Задать задачу для самостоятельного продолжения",ready,()->editAutonomy(id,a));
        if(java.util.Set.of("active","waiting","paused","blocked").contains(state))menu.action("stop","Отключить автоматику","Завершить самостоятельное продолжение",ready,()->commandFor(id,"autonomy",Connection.json("action","disable")));
        menu.show();
    }
    private void automationDetails(JSONObject a){
        String text=a.optString("goal"),reason=a.optString("reason");if(text.isBlank())text="Цель ещё не задана";if(!reason.isBlank())text+="\n\n"+reason;
        new AlertDialog.Builder(this).setTitle(autonomyState(a.optString("state"))).setMessage(text).setPositiveButton("Закрыть",null).show();
    }
    private void editAutonomy(String id,JSONObject a){var edit=ui.edit("Какую задачу довести до завершения?");edit.setMinLines(3);edit.setText(a.optString("goal"));var dialog=new AlertDialog.Builder(this).setTitle("Автономная работа").setMessage("Агент продолжает цель между ответами. Stop ставит работу на паузу.").setView(ui.field(edit)).setNegativeButton("Отмена",null).setPositiveButton("Включить",null).create();dialog.setOnShowListener(v->dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(b->{String goal=edit.getText().toString().trim();if(goal.isEmpty()){edit.setError("Укажите цель");return;}commandFor(id,"autonomy",Connection.json("action","start","goal",goal,"resumeQueue",true));dialog.dismiss();}));dialog.show();}
    private View resourceBars(String id,boolean project){return new View(this){final android.graphics.Paint paint=new android.graphics.Paint();{setMinimumHeight(dp(6));setContentDescription("Доля токенов и CPU с последнего сброса");}protected void onDraw(android.graphics.Canvas canvas){super.onDraw(canvas);var usage=object(snapshot,"resourceUsage");var cpu=object(usage,"cpu");String group=project?"projects":"sessions";long tokens=object(usage,group).optLong(id),tokenTotal=usage.optLong("total"),nanos=object(cpu,group).optLong(id),cpuTotal=cpu.optLong("totalNanos");float tokenShare=tokenTotal==0?0:Math.min(1,(float)tokens/tokenTotal),cpuShare=cpuTotal==0?0:Math.min(1,(float)nanos/cpuTotal);paint.setColor(Ui.ACCENT);canvas.drawRect(0,0,getWidth()*tokenShare,dp(2),paint);paint.setColor(0xff9bcbb2);canvas.drawRect(0,dp(3),getWidth()*cpuShare,dp(5),paint);setTooltipText(String.format(Locale.getDefault(),"Токены: %,d · %.2f%%; CPU: %.1f с · %.2f%%",tokens,100*tokenShare,nanos/1e9,100*cpuShare));if(isAttachedToWindow())postInvalidateDelayed(2000);}};}
    private void quote(String text){if(input==null||!input.isEnabled())return;String quoted="> "+text.strip().replace("\n","\n> ");int pos=Math.max(0,input.getSelectionStart());input.getText().insert(pos,(pos>0?"\n\n":"")+quoted+"\n\n");input.requestFocus();((InputMethodManager)getSystemService(INPUT_METHOD_SERVICE)).showSoftInput(input,InputMethodManager.SHOW_IMPLICIT);}
    private ImageStore pictures;
    /** A GIF plays at home whatever its size; away from home only a small one does until the image is opened. */
    private int chatSize(String link){return connection!=null&&connection.remote()?ImageStore.CHAT_REMOTE:link.toLowerCase(Locale.ROOT).endsWith(".gif")?ImageStore.ORIGINAL:ImageStore.CHAT;}
    private void loadImage(String link,java.util.function.Consumer<android.graphics.drawable.Drawable> ready,Runnable failed){
        if(!ImageStore.isImage(link))return;
        pictures.load(connection,selected,ImageStore.link(link),chatSize(link),false,file->pictures.drawable(file,ImageStore.CHAT+200),ready,failed);
    }
    private void openImage(String link){viewImages(new Viewing(selected,new String[]{ImageStore.link(link)},new String[]{link.substring(Math.max(link.lastIndexOf('/'),link.lastIndexOf('\\'))+1)}),0);}
    /** The open viewer survives turning the screen: the activity is rebuilt and the same images are shown again. */
    private record Viewing(String session,String[] keys,String[] titles){}
    private Viewing viewing;private int viewingIndex;
    private void viewImages(Viewing shown,int first){
        viewing=shown;
        ImagePreview.show(this,ui,new ImagePreview.Pages(){
            public int count(){return shown.keys.length;}
            public String title(int index){return shown.titles[index];}
            public Runnable load(int index,java.util.function.Consumer<android.graphics.drawable.Drawable> ready,Runnable failed){
                String key=shown.keys[index];boolean[] sharp={false};
                var small=pictures.kept(shown.session,key,new int[]{ImageStore.CHAT,ImageStore.CHAT_REMOTE,ImageStore.ORIGINAL,ImageStore.TILE},file->pictures.drawable(file,ImageStore.FULL),picture->{if(!sharp[0])ready.accept(picture);});
                var full=pictures.load(connection,shown.session,key,ImageStore.FULL,true,file->pictures.drawable(file,3000),picture->{sharp[0]=true;ready.accept(picture);},failed);
                // The neighbours are fetched ahead at home, where traffic costs nothing.
                var ahead=new ArrayList<ImageStore.Request>();if(connection!=null&&!connection.remote())for(int next:new int[]{index-1,index+1})if(next>=0&&next<shown.keys.length)ahead.add(pictures.load(connection,shown.session,shown.keys[next],ImageStore.FULL,true,file->file,file->{},()->{}));
                return()->{small.cancel();full.cancel();for(var request:ahead)request.cancel();};
            }
            public void original(int index,java.util.function.Consumer<File> ready){
                boolean[] once={false};Toast.makeText(MainActivity.this,"Загружаем оригинал…",Toast.LENGTH_SHORT).show();
                pictures.load(connection,shown.session,shown.keys[index],ImageStore.ORIGINAL,true,file->file,file->{if(!once[0]){once[0]=true;ready.accept(file);}},()->ready.accept(null));
            }
            public void shown(int index){viewingIndex=index;}
            public void closed(){viewing=null;}
        },first);
    }
    @Override protected void onSaveInstanceState(Bundle out){super.onSaveInstanceState(out);if(viewing!=null){out.putString("viewingSession",viewing.session);out.putStringArray("viewingKeys",viewing.keys);out.putStringArray("viewingTitles",viewing.titles);out.putInt("viewingIndex",viewingIndex);}}
    private void previewFile(String link){if(ImageStore.isImage(link)){openImage(link);return;}loadPreview(Connection.json("session",selected,"file",link));}
    private void preview(String artifact){loadPreview(Connection.json("session",selected,"artifact",artifact));}
    private void loadPreview(JSONObject body){String id=selected;var c=connection;long version=screenVersion;ui.async("preview","Открываем результат…",io,()->c.request("/preview",body).getString("path"),path->{if(connection==c&&id.equals(selected)&&version==screenVersion)showPreview(path);});}
    // Preview isolation and APK verification are shared with the first release below.
    private void showPreview(String path){var dialog=new Dialog(this,android.R.style.Theme_Material_NoActionBar);var frame=column();frame.addView(button("Закрыть результат",dialog::dismiss));var web=new WebView(this);web.getSettings().setJavaScriptEnabled(true);web.getSettings().setBuiltInZoomControls(true);web.getSettings().setDisplayZoomControls(false);web.getSettings().setLoadWithOverviewMode(true);web.getSettings().setUseWideViewPort(true);web.getSettings().setAllowFileAccess(false);web.getSettings().setAllowContentAccess(false);web.getSettings().setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);String prefix=path.substring(0,path.lastIndexOf('/')+1);var c=connection;
        web.setWebViewClient(new WebViewClient(){public boolean shouldOverrideUrlLoading(WebView view,WebResourceRequest r){if("preview.tethium.invalid".equals(r.getUrl().getHost()))return false;String scheme=r.getUrl().getScheme();if(("http".equals(scheme)||"https".equals(scheme))&&r.hasGesture())Ui.openInBrowser(MainActivity.this,r.getUrl());return true;}public WebResourceResponse shouldInterceptRequest(WebView view,WebResourceRequest r){try{if(!"preview.tethium.invalid".equals(r.getUrl().getHost())||!r.getMethod().equals("GET")||!r.getUrl().getEncodedPath().startsWith(prefix))return empty();var request=c.open(r.getUrl().getEncodedPath());request.setRequestProperty("Authorization","");request.setRequestProperty("X-Tethium-Approve-Large","true");if(request.getResponseCode()!=200){request.disconnect();return empty();}String mime=request.getContentType();if(mime==null)mime="application/octet-stream";return new WebResourceResponse(mime.split(";")[0],"UTF-8",200,"OK",Collections.singletonMap("Content-Security-Policy","default-src 'self' data:; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; object-src 'none'; frame-src 'none'; connect-src 'self'"),new FilterInputStream(request.getInputStream()){public void close()throws IOException{super.close();request.disconnect();}});}catch(Exception e){return empty();}}private WebResourceResponse empty(){return new WebResourceResponse("text/plain","UTF-8",new ByteArrayInputStream(new byte[0]));}});
        frame.addView(web,new LinearLayout.LayoutParams(-1,0,1));dialog.setContentView(frame);inset(frame);dialog.setOnDismissListener(d->{web.stopLoading();web.destroy();});dialog.show();web.loadUrl("https://preview.tethium.invalid"+path);
    }
    private void checkUpdate(Connection c){var context=getApplicationContext();AppUpdates.IO.execute(()->{try{AppUpdates.check(context,c,false);main.post(()->{if(isDestroyed()||connection!=c||update==null)return;try{var apps=new JSONArray(AppUpdates.prefs(context).getString("catalog","[]"));int count=0;for(int i=0;i<apps.length();i++){var app=apps.getJSONObject(i);var current=AppUpdates.installed(context,app.getString("packageName"));if(current!=null&&AppUpdates.version(current)<app.getLong("versionCode"))count++;}update.setText("↑ Обновления приложений · "+count);update.setVisibility(count>0?View.VISIBLE:View.GONE);}catch(Exception ignored){}});}catch(Exception ignored){}});}
    private void installUpdate(){AppUpdates.show(this,ui,connection);}
    private void error(Exception e){main.post(()->{if(!isFinishing()&&!isDestroyed())new AlertDialog.Builder(this).setMessage(Objects.toString(e.getMessage(),"Ошибка")).setPositiveButton("OK",null).show();});}
}
