package dev.tethium.mobile;

import android.app.*;
import android.content.*;
import android.media.*;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;

/** «Найти телефон»: the alarm sound at full alarm volume with vibration for a while, until «Нашёл» or the time runs out. */
public final class PhoneRing {
    static final String ACTION="dev.tethium.mobile.RING", CHANNEL="find-phone";
    private static final int NOTIFICATION=7311;
    private static final Handler MAIN=new Handler(Looper.getMainLooper());
    private static Context app; private static MediaPlayer player; private static int restoreVolume=-1; private static Runnable finish; private static final Runnable TIMEOUT=PhoneRing::stopNow;
    private PhoneRing(){}

    /** Starts or prolongs the ring; done runs once when it stops. */
    static void start(Context context,int seconds,Runnable done){
        Context c=context.getApplicationContext();app=c;int length=Math.max(5,Math.min(seconds<=0?20:seconds,50));
        MAIN.post(()->{
            Runnable previous=finish;finish=()->{if(previous!=null)previous.run();if(done!=null)done.run();};
            MAIN.removeCallbacks(TIMEOUT);MAIN.postDelayed(TIMEOUT,length*1000L);
            if(player!=null)return;
            var audio=c.getSystemService(AudioManager.class);
            try{restoreVolume=audio.getStreamVolume(AudioManager.STREAM_ALARM);audio.setStreamVolume(AudioManager.STREAM_ALARM,audio.getStreamMaxVolume(AudioManager.STREAM_ALARM),0);}catch(RuntimeException e){restoreVolume=-1;}
            try{
                var p=new MediaPlayer();
                p.setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build());
                p.setDataSource(c,sound(c));p.setLooping(true);p.prepare();p.start();player=p;
            }catch(Exception e){player=new MediaPlayer();}
            vibrator(c).vibrate(VibrationEffect.createWaveform(new long[]{0,600,400},0),new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).build());
            notification(c);
        });
    }
    static void stop(){MAIN.post(PhoneRing::stopNow);}
    private static void stopNow(){
        MAIN.removeCallbacks(TIMEOUT);
        var p=player;player=null;
        if(p!=null){try{p.stop();}catch(RuntimeException ignored){}p.release();}
        Context c=app;
        if(c!=null){
            vibrator(c).cancel();
            if(restoreVolume>=0)try{c.getSystemService(AudioManager.class).setStreamVolume(AudioManager.STREAM_ALARM,restoreVolume,0);}catch(RuntimeException ignored){}
            c.getSystemService(NotificationManager.class).cancel(NOTIFICATION);
        }
        restoreVolume=-1;var f=finish;finish=null;if(f!=null)f.run();
    }
    private static Uri sound(Context c){
        for(int type:new int[]{RingtoneManager.TYPE_ALARM,RingtoneManager.TYPE_RINGTONE,RingtoneManager.TYPE_NOTIFICATION}){Uri u=RingtoneManager.getActualDefaultRingtoneUri(c,type);if(u!=null)return u;}
        return Settings.System.DEFAULT_ALARM_ALERT_URI;
    }
    private static Vibrator vibrator(Context c){return Build.VERSION.SDK_INT>=31?c.getSystemService(VibratorManager.class).getDefaultVibrator():c.getSystemService(Vibrator.class);}
    private static void notification(Context c){
        var manager=c.getSystemService(NotificationManager.class);
        var channel=new NotificationChannel(CHANNEL,"Поиск телефона",NotificationManager.IMPORTANCE_HIGH);channel.setSound(null,null);manager.createNotificationChannel(channel);
        int flags=PendingIntent.FLAG_IMMUTABLE|PendingIntent.FLAG_UPDATE_CURRENT;
        var stop=PendingIntent.getBroadcast(c,0,new Intent(c,Stop.class),flags);
        var n=new Notification.Builder(c,CHANNEL).setSmallIcon(R.drawable.tethium).setContentTitle("Ноутбук ищет телефон").setContentText("Нажмите, чтобы остановить звук")
            .setCategory(Notification.CATEGORY_ALARM).setOngoing(true).setContentIntent(stop).setDeleteIntent(stop)
            .addAction(new Notification.Action.Builder(null,"Нашёл",stop).build()).build();
        try{manager.notify(NOTIFICATION,n);}catch(SecurityException ignored){}
    }

    /** From the laptop over adb while the app is closed; only callers holding DUMP (the adb shell) may send it. */
    public static final class Receiver extends BroadcastReceiver {
        @Override public void onReceive(Context context,Intent intent){var pending=goAsync();start(context,intent.getIntExtra("seconds",20),pending::finish);}
    }
    /** «Нашёл» in the notification. */
    public static final class Stop extends BroadcastReceiver {
        @Override public void onReceive(Context context,Intent intent){stop();}
    }
}
