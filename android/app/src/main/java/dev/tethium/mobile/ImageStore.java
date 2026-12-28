package dev.tethium.mobile;

import android.content.res.Resources;
import android.graphics.*;
import android.graphics.drawable.*;
import android.net.Uri;
import android.os.Handler;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.*;

/** Images of the conversation: fetched in the size they are shown in, several at once, and kept on the phone between launches. */
final class ImageStore {
    static final int ORIGINAL=0,TILE=320,CHAT_REMOTE=480,CHAT=1200,FULL=2048;
    private static final long LIMIT=300L<<20,RECHECK=60_000;
    /** Cancelling only drops the result and whatever has not started yet. */
    static final class Request{private volatile boolean cancelled;void cancel(){cancelled=true;}}
    private static final AtomicLong ORDER=new AtomicLong();
    /** What the user looked at last goes first; checking a picture that is already shown waits for the missing ones. */
    private static final class Task implements Runnable,Comparable<Task>{
        final Runnable work;final boolean check;final long order=ORDER.incrementAndGet();
        Task(boolean check,Runnable work){this.check=check;this.work=work;}
        public void run(){work.run();}
        public int compareTo(Task other){return check!=other.check?(check?1:-1):Long.compare(other.order,order);}
    }
    private record Stored(File file,String etag){}
    private final File folder;private final Handler main;private final Resources resources;
    private final ThreadPoolExecutor disk=pool(2),network=pool(4);
    private final Map<String,Long> checked=new ConcurrentHashMap<>();
    ImageStore(File cache,Resources resources,Handler main){
        folder=new File(cache,"images");this.resources=resources;this.main=main;folder.mkdirs();
        disk.execute(new Task(true,()->clean(cache)));
    }
    private static ThreadPoolExecutor pool(int threads){return new ThreadPoolExecutor(threads,threads,0,TimeUnit.SECONDS,new PriorityBlockingQueue<>());}
    void close(){disk.shutdownNow();network.shutdownNow();}

    static String artifact(String id){return "artifact="+Uri.encode(id);}
    static String link(String link){return "file="+Uri.encode(link);}
    static boolean isImage(String path){return path.replaceFirst(":\\d+(?::\\d+)?$","").toLowerCase(Locale.ROOT).matches(".*\\.(png|jpe?g|gif|webp)");}

    /** ready runs on the main thread: at once with the kept copy and again if the laptop has a newer one. decode runs in the background. */
    <T> Request load(Connection connection,String session,String key,int size,boolean approved,Function<File,T> decode,Consumer<T> ready,Runnable failed){
        var request=new Request();String name=name(session,key,size);
        run(disk,false,request,()->{
            var kept=stored(name);T shown=kept==null?null:decode.apply(kept.file);
            if(shown!=null){kept.file.setLastModified(System.currentTimeMillis());deliver(request,()->ready.accept(shown));}
            Long last=checked.get(name);if(shown!=null&&last!=null&&System.currentTimeMillis()-last<RECHECK)return;
            run(network,shown!=null,request,()->{
                try{
                    if(connection==null)throw new IOException("Нет связи с ноутбуком");
                    File file=fetch(connection,"/image?session="+Uri.encode(session)+"&"+key+(size>0?"&size="+size:""),name,shown==null?"":kept.etag,approved);
                    checked.put(name,System.currentTimeMillis());if(file==null)return;
                    T fresh=decode.apply(file);if(fresh==null)throw new IOException("Повреждённое изображение");deliver(request,()->ready.accept(fresh));
                }catch(Exception error){android.util.Log.w("TethiumImages",key,error);if(shown==null)deliver(request,failed);}
            });
        });
        return request;
    }
    /** The largest already kept copy of these sizes, without the network; nothing happens when there is none. */
    <T> Request kept(String session,String key,int[] sizes,Function<File,T> decode,Consumer<T> ready){
        var request=new Request();
        run(disk,false,request,()->{for(int size:sizes){var kept=stored(name(session,key,size));T value=kept==null?null:decode.apply(kept.file);if(value!=null){deliver(request,()->ready.accept(value));return;}}});
        return request;
    }
    private void deliver(Request request,Runnable action){main.post(()->{if(!request.cancelled)action.run();});}
    private static void run(Executor pool,boolean check,Request request,Runnable work){try{pool.execute(new Task(check,()->{if(!request.cancelled)work.run();}));}catch(RejectedExecutionException closed){}}

    /** null: the kept copy is current. */
    private File fetch(Connection connection,String path,String name,String etag,boolean approved)throws IOException{
        var http=connection.open(path);File temporary=File.createTempFile("load",".tmp",folder);
        try{
            if(!etag.isEmpty())http.setRequestProperty("If-None-Match",etag);if(approved)http.setRequestProperty("X-Tethium-Approve-Large","true");
            int status=http.getResponseCode();if(status==304)return null;if(status!=200)throw new IOException("HTTP "+status);
            try(var in=http.getInputStream();var out=new FileOutputStream(temporary)){byte[] buffer=new byte[64<<10];for(int count;(count=in.read(buffer))>=0;)out.write(buffer,0,count);}
            String type=Objects.toString(http.getContentType(),""),extension=type.contains("png")?"png":type.contains("gif")?"gif":type.contains("webp")?"webp":"jpg",next=Objects.toString(http.getHeaderField("ETag"),"");
            File file=new File(folder,name+"."+extension);if(!temporary.renameTo(file))throw new IOException("Не удалось сохранить изображение");
            try(var out=new FileOutputStream(new File(folder,name+".meta"))){out.write((extension+"\n"+next).getBytes(StandardCharsets.UTF_8));}
            return file;
        }finally{temporary.delete();http.disconnect();}
    }
    private Stored stored(String name){
        try(var in=new BufferedReader(new InputStreamReader(new FileInputStream(new File(folder,name+".meta")),StandardCharsets.UTF_8))){
            File file=new File(folder,name+"."+in.readLine());return file.isFile()?new Stored(file,Objects.toString(in.readLine(),"")):null;
        }catch(IOException none){return null;}
    }
    private static String name(String session,String key,int size){
        try{var text=new StringBuilder();for(byte b:MessageDigest.getInstance("SHA-1").digest((session+"|"+key+"|"+size).getBytes(StandardCharsets.UTF_8)))text.append(String.format("%02x",b));return text.toString();}
        catch(java.security.GeneralSecurityException e){throw new IllegalStateException(e);}
    }
    private void clean(File cache){
        // Copies of versions before 0.7.55, which never used them again.
        var old=cache.listFiles((dir,name)->name.startsWith("image-"));if(old!=null)for(var file:old)file.delete();
        var files=folder.listFiles();if(files==null)return;long total=0;for(var file:files)total+=file.length();if(total<=LIMIT)return;
        var times=new HashMap<File,Long>();for(var file:files)times.put(file,file.lastModified());Arrays.sort(files,Comparator.comparing(times::get));
        for(var file:files){if(total<=LIMIT*2/3)break;if(file.getName().endsWith(".meta"))continue;total-=file.length();file.delete();new File(folder,file.getName().replaceFirst("\\.[^.]*$",".meta")).delete();}
    }

    /** Reduced while decoding when the longest side is above maximum; a GIF or WebP of several frames comes as a playable drawable. */
    Drawable drawable(File file,int maximum){
        var moving=ImagePreview.moving(file);if(moving!=null)return moving;
        var bitmap=bitmap(file,maximum);return bitmap==null?null:new BitmapDrawable(resources,bitmap);
    }
    static Bitmap bitmap(File file,int maximum){
        var options=new BitmapFactory.Options();options.inJustDecodeBounds=true;BitmapFactory.decodeFile(file.getPath(),options);
        int longest=Math.max(options.outWidth,options.outHeight);options.inJustDecodeBounds=false;options.inSampleSize=1;while(longest/options.inSampleSize>maximum)options.inSampleSize*=2;
        try{return BitmapFactory.decodeFile(file.getPath(),options);}catch(OutOfMemoryError tooLarge){return null;}
    }
}
