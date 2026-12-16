package dev.tethium.mobile;

import android.app.*;
import android.content.*;
import android.graphics.*;
import android.net.Uri;
import android.os.Build;
import android.provider.MediaStore;
import android.view.*;
import android.widget.*;
import java.io.File;
import java.util.function.Consumer;

/** Local attachment preview with fit, pan, pinch zoom and double-tap reset; the original can be saved to the gallery or shared. */
final class ImagePreview {
    static void show(Activity activity,Ui ui,File file){show(activity,ui,file,done->done.accept(file));}
    /** original: gets the full-size file (the shown one may be a reduced preview) for saving and sharing. */
    static void show(Activity activity,Ui ui,File file,Consumer<Consumer<File>> original){show(activity,ui,file,original,null);}
    /** closed: runs when the user closes the viewer (not when the screen turns and the activity is rebuilt). */
    static void show(Activity activity,Ui ui,File file,Consumer<Consumer<File>> original,Runnable closed){
        var options=new BitmapFactory.Options();options.inSampleSize=2;
        var bitmap=BitmapFactory.decodeFile(file.toString(),options);if(bitmap==null)return;
        var dialog=new Dialog(activity,R.style.TethiumTheme);var outer=ui.col();outer.setBackgroundColor(Ui.BG);
        var head=ui.row();var title=ui.title("Изображение");ui.pad(title,16,0);head.addView(title,new LinearLayout.LayoutParams(0,ui.dp(56),1));
        head.addView(ui.icon("save","Сохранить в галерею",()->original.accept(full->save(activity,full,false))),new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));
        head.addView(ui.icon("share","Поделиться",()->original.accept(full->save(activity,full,true))),new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));
        head.addView(ui.icon("close","Закрыть изображение",dialog::dismiss),new LinearLayout.LayoutParams(ui.dp(48),ui.dp(48)));outer.addView(head);
        var image=new Zoom(activity,bitmap);outer.addView(image,new LinearLayout.LayoutParams(-1,0,1));dialog.setContentView(outer);dialog.show();dialog.getWindow().setLayout(-1,-1);ui.inset(outer);
        dialog.setOnDismissListener(d->{image.setImageDrawable(null);bitmap.recycle();if(closed!=null&&!activity.isChangingConfigurations())closed.run();});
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
        final Bitmap bitmap;final Matrix transform=new Matrix();final ScaleGestureDetector scale;final GestureDetector gestures;
        float lastX,lastY,factor=1,fit=1;
        Zoom(Activity a,Bitmap bitmap){super(a);this.bitmap=bitmap;setImageBitmap(bitmap);setScaleType(ScaleType.MATRIX);setContentDescription("Изображение. Масштаб двумя пальцами, двойное касание — вписать.");
            scale=new ScaleGestureDetector(a,new ScaleGestureDetector.SimpleOnScaleGestureListener(){public boolean onScale(ScaleGestureDetector d){float next=Math.max(fit,Math.min(fit*10,factor*d.getScaleFactor()));transform.postScale(next/factor,next/factor,d.getFocusX(),d.getFocusY());factor=next;setImageMatrix(transform);return true;}});
            gestures=new GestureDetector(a,new GestureDetector.SimpleOnGestureListener(){public boolean onDown(android.view.MotionEvent e){return true;}public boolean onDoubleTap(android.view.MotionEvent e){reset();return true;}});
        }
        protected void onSizeChanged(int w,int h,int ow,int oh){super.onSizeChanged(w,h,ow,oh);reset();}
        void reset(){if(getWidth()==0||getHeight()==0)return;fit=Math.min(getWidth()/(float)bitmap.getWidth(),getHeight()/(float)bitmap.getHeight());factor=fit;transform.reset();transform.postScale(fit,fit);transform.postTranslate((getWidth()-bitmap.getWidth()*fit)/2,(getHeight()-bitmap.getHeight()*fit)/2);setImageMatrix(transform);}
        public boolean onTouchEvent(MotionEvent e){scale.onTouchEvent(e);gestures.onTouchEvent(e);if(e.getActionMasked()==MotionEvent.ACTION_MOVE&&!scale.isInProgress()&&e.getPointerCount()==1){transform.postTranslate(e.getX()-lastX,e.getY()-lastY);setImageMatrix(transform);}lastX=e.getX();lastY=e.getY();if(e.getActionMasked()==MotionEvent.ACTION_UP)performClick();return true;}
        public boolean performClick(){super.performClick();return true;}
    }
}
