package dev.tethium.mobile;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.util.function.Consumer;

/** Full-screen images with fit, pan, pinch zoom, double-tap reset and a swipe to the neighbours; the original can be saved to the gallery or shared. */
final class ImagePreview {
    interface Pages {
        int count();
        String title(int index);
        /** ready may come more than once: a small copy first, the sharp one after it. Returns what stops the loading. */
        Runnable load(int index,Consumer<Drawable> ready,Runnable failed);
        /** The full-size file, for saving and sharing. */
        void original(int index,Consumer<File> ready);
        /** The page now on the screen. */
        void shown(int index);
        /** The user closed the viewer (not when the screen turns and the activity is rebuilt). */
        void closed();
    }
    /** A file that is already on the phone, such as an attachment not sent yet. */
    static void local(Activity activity,Ui ui,ImageStore store,File file){
        show(activity,ui,new Pages(){
            public int count(){return 1;}
            public String title(int index){return "Изображение";}
            public Runnable load(int index,Consumer<Drawable> ready,Runnable failed){var picture=store.drawable(file,3000);if(picture==null)failed.run();else ready.accept(picture);return()->{};}
            public void original(int index,Consumer<File> ready){ready.accept(file);}
            public void shown(int index){}
            public void closed(){}
        },0);
    }
    static void show(Activity activity,Ui ui,Pages pages,int first){
        var dialog=new Dialog(activity,R.style.TethiumTheme);var outer=ui.col();outer.setBackgroundColor(Ui.BG);int[] index={first};Runnable[] stop={()->{}};
        var head=ui.row();var names=ui.col();ui.pad(names,16,0);names.setGravity(Gravity.CENTER_VERTICAL);var title=ui.title("");title.setSingleLine();title.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);names.addView(title);
        var counter=ui.label("",12,Ui.MUTED);counter.setVisibility(pages.count()>1?View.VISIBLE:View.GONE);names.addView(counter);head.addView(names,new LinearLayout.LayoutParams(0,ui.dp(56),1));
        head.addView(ui.icon("save","Сохранить в галерею",()->pages.original(index[0],full->save(activity,full,false))),new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));
        head.addView(ui.icon("share","Поделиться",()->pages.original(index[0],full->save(activity,full,true))),new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));
        head.addView(ui.icon("close","Закрыть изображение",dialog::dismiss),new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));outer.addView(head);
        var image=new Zoom(activity);var body=new FrameLayout(activity);body.addView(image,new FrameLayout.LayoutParams(-1,-1));
        var waiting=new ProgressBar(activity);body.addView(waiting,new FrameLayout.LayoutParams(ui.dp(40),ui.dp(40),Gravity.CENTER));
        var problem=ui.label("Не удалось загрузить изображение",15,Ui.MUTED);body.addView(problem,new FrameLayout.LayoutParams(-2,-2,Gravity.CENTER));
        outer.addView(body,new LinearLayout.LayoutParams(-1,0,1));
        java.util.function.IntConsumer open=next->{
            stop[0].run();index[0]=next;pages.shown(next);title.setText(pages.title(next));counter.setText((next+1)+" из "+pages.count());
            image.picture(null);waiting.setVisibility(View.VISIBLE);problem.setVisibility(View.GONE);
            stop[0]=pages.load(next,picture->{waiting.setVisibility(View.GONE);problem.setVisibility(View.GONE);image.picture(picture);play(picture);},()->{waiting.setVisibility(View.GONE);if(image.picture==null)problem.setVisibility(View.VISIBLE);});
        };
        image.turn=step->{int next=index[0]+step;if(next<0||next>=pages.count())return false;open.accept(next);return true;};
        dialog.setContentView(outer);dialog.show();dialog.getWindow().setLayout(-1,-1);ui.inset(outer);open.accept(first);
        dialog.setOnDismissListener(d->{stop[0].run();image.picture(null);if(!activity.isChangingConfigurations())pages.closed();});
    }
    static void play(Drawable picture){if(Build.VERSION.SDK_INT>=28&&picture instanceof AnimatedImageDrawable animated)animated.start();}
    /** A GIF or WebP of several frames, started with play(); null for a still image and before Android 9, which shows the first frame. */
    static Drawable moving(File file){
        if(Build.VERSION.SDK_INT<28||!file.getName().toLowerCase(java.util.Locale.ROOT).matches(".*\\.(gif|webp)"))return null;
        try{
            // Large frames are reduced: every one of them is decoded again and again while the image is on the screen.
            var drawable=ImageDecoder.decodeDrawable(ImageDecoder.createSource(file),(decoder,info,source)->{int sample=1;while(Math.max(info.getSize().getWidth(),info.getSize().getHeight())/sample>1600)sample*=2;decoder.setTargetSampleSize(sample);});
            return drawable instanceof AnimatedImageDrawable?drawable:null;
        }catch(java.io.IOException unreadable){return null;}
    }
    /** Copies the file into Pictures/Tethium through MediaStore (no storage permission on Android 10+), then shares it if asked. */
    private static void save(Activity activity,File file,boolean share){
        if(file==null||!file.isFile()){Toast.makeText(activity,"Изображение недоступно",Toast.LENGTH_SHORT).show();return;}
        new Thread(()->{
            try{
                String name=file.getName().toLowerCase(java.util.Locale.ROOT);
                String mime=name.endsWith(".png")?"image/png":name.endsWith(".webp")?"image/webp":name.endsWith(".gif")?"image/gif":"image/jpeg";
                String ext=mime.substring(6).replace("jpeg","jpg");
                var values=new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME,"tethium-"+new java.text.SimpleDateFormat("yyyyMMdd-HHmmss",java.util.Locale.ROOT).format(new java.util.Date())+"."+ext);
                values.put(MediaStore.Images.Media.MIME_TYPE,mime);
                if(Build.VERSION.SDK_INT>=29){values.put(MediaStore.Images.Media.RELATIVE_PATH,"Pictures/Tethium");values.put(MediaStore.Images.Media.IS_PENDING,1);}
                var resolver=activity.getContentResolver();
                Uri uri=resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI,values);
                if(uri==null)throw new java.io.IOException("Галерея не приняла файл");
                try(var in=new java.io.FileInputStream(file);var out=resolver.openOutputStream(uri)){if(out==null)throw new java.io.IOException("Нет доступа к галерее");in.transferTo(out);}
                if(Build.VERSION.SDK_INT>=29){var done=new ContentValues();done.put(MediaStore.Images.Media.IS_PENDING,0);resolver.update(uri,done,null,null);}
                activity.runOnUiThread(()->{
                    if(!share){Toast.makeText(activity,"Сохранено в галерею: Pictures/Tethium",Toast.LENGTH_SHORT).show();return;}
                    var send=new Intent(Intent.ACTION_SEND).setType(mime).putExtra(Intent.EXTRA_STREAM,uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    activity.startActivity(Intent.createChooser(send,"Поделиться изображением"));
                });
            }catch(Exception e){activity.runOnUiThread(()->Toast.makeText(activity,"Не удалось сохранить: "+e.getMessage(),Toast.LENGTH_LONG).show());}
        },"tethium-save-image").start();
    }
    private static final class Zoom extends ImageView {
        /** Moves to the previous (-1) or next (1) image; false at the ends. */
        interface Turn{boolean by(int step);}
        Drawable picture;Turn turn=step->false;final Matrix transform=new Matrix();final ScaleGestureDetector scale;final GestureDetector gestures;
        float lastX,lastY,startX,factor=1,fit=1;private boolean swiping,several;private VelocityTracker speed;
        Zoom(Activity a){super(a);setScaleType(ScaleType.MATRIX);setContentDescription("Изображение. Масштаб двумя пальцами, двойное касание — вписать, движение в сторону — соседнее.");
            scale=new ScaleGestureDetector(a,new ScaleGestureDetector.SimpleOnScaleGestureListener(){public boolean onScale(ScaleGestureDetector d){float next=Math.max(fit,Math.min(fit*10,factor*d.getScaleFactor()));transform.postScale(next/factor,next/factor,d.getFocusX(),d.getFocusY());factor=next;setImageMatrix(transform);return true;}});
            gestures=new GestureDetector(a,new GestureDetector.SimpleOnGestureListener(){public boolean onDown(android.view.MotionEvent e){return true;}public boolean onDoubleTap(android.view.MotionEvent e){reset();return true;}});
        }
        protected void onSizeChanged(int w,int h,int ow,int oh){super.onSizeChanged(w,h,ow,oh);reset();}
        /** A sharper copy of the picture already shown keeps the place the user zoomed into. */
        void picture(Drawable next){
            var before=picture;picture=next;setImageDrawable(next);if(next==null)return;
            if(before==null||factor<=fit*1.01f&&!swiping){reset();return;}
            float ratio=before.getIntrinsicWidth()/(float)Math.max(1,next.getIntrinsicWidth());transform.preScale(ratio,ratio);factor*=ratio;fit*=ratio;setImageMatrix(transform);
        }
        void reset(){if(picture==null||getWidth()==0||getHeight()==0)return;int w=Math.max(1,picture.getIntrinsicWidth()),h=Math.max(1,picture.getIntrinsicHeight());fit=Math.min(getWidth()/(float)w,getHeight()/(float)h);factor=fit;transform.reset();transform.postScale(fit,fit);transform.postTranslate((getWidth()-w*fit)/2,(getHeight()-h*fit)/2);setImageMatrix(transform);}
        public boolean onTouchEvent(MotionEvent e){
            scale.onTouchEvent(e);gestures.onTouchEvent(e);int action=e.getActionMasked();
            // A picture that fits the screen has nowhere to be moved, so one finger turns the page.
            if(action==MotionEvent.ACTION_DOWN){swiping=factor<=fit*1.01f;several=false;startX=e.getX();speed=VelocityTracker.obtain();}
            if(speed!=null)speed.addMovement(e);
            if(action==MotionEvent.ACTION_POINTER_DOWN){several=true;if(swiping){swiping=false;reset();}}
            // The finger left after a pinch is another one: its first position is not a movement.
            if(action==MotionEvent.ACTION_MOVE&&!scale.isInProgress()&&e.getPointerCount()==1&&!Float.isNaN(lastX)){transform.postTranslate(e.getX()-lastX,swiping?0:e.getY()-lastY);setImageMatrix(transform);}
            lastX=action==MotionEvent.ACTION_POINTER_UP?Float.NaN:e.getX();lastY=e.getY();
            if(action==MotionEvent.ACTION_UP||action==MotionEvent.ACTION_CANCEL){
                float moved=e.getX()-startX,velocity=0;if(speed!=null){speed.computeCurrentVelocity(1000);velocity=speed.getXVelocity();speed.recycle();speed=null;}
                if(swiping){
                    swiping=false;float density=getResources().getDisplayMetrics().density;
                    boolean far=Math.abs(moved)>getWidth()/4f,quick=Math.abs(moved)>24*density&&Math.abs(velocity)>500*density&&velocity*moved>0;
                    if(action!=MotionEvent.ACTION_UP||!(far||quick)||!turn.by(moved<0?1:-1))reset();
                }
                if(action==MotionEvent.ACTION_UP&&!several)performClick();
            }
            return true;
        }
        public boolean performClick(){super.performClick();return true;}
    }
}
