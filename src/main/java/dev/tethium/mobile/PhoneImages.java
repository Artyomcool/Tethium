package dev.tethium.mobile;

import java.awt.Color;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import javax.imageio.*;

/** Reduced copies of images for the phone: a gallery tile, a picture in the chat, a full screen. Made once per file version and kept on disk. */
final class PhoneImages {
    /** Up to this size a copy is a still tile; a GIF in the chat or on the full screen has to move. */
    private static final int TILE=320,CHAT=1200;
    private static final long KEEP_MILLIS=30L*24*3600_000;
    private final Path folder;
    /** Decoding a large picture takes a second of CPU and a hundred megabytes. */
    private final Semaphore decoders=new Semaphore(3);
    private final ConcurrentHashMap<Path,Object> making=new ConcurrentHashMap<>();
    PhoneImages(Path folder){this.folder=folder;}

    static boolean supports(Path file){return file.getFileName().toString().toLowerCase(Locale.ROOT).matches(".*\\.(png|jpe?g|gif|webp)$");}
    static String version(Path file)throws IOException{return Files.size(file)+":"+Files.getLastModifiedTime(file).toMillis();}

    /** The file itself when it is already small enough or cannot be read here (WebP), otherwise a JPEG no larger than maximum in either direction. */
    Path sized(Path source,int maximum)throws Exception{
        if(maximum<=0||!supports(source))return source;
        source=source.toRealPath();maximum=Math.clamp(maximum,64,4096);long size=Files.size(source);String name=source.getFileName().toString().toLowerCase(Locale.ROOT);
        // Through the relay a picture above a megabyte needs the user's word, which only opening it full screen gives.
        if(name.endsWith(".gif")&&maximum>TILE&&(maximum>CHAT||size<=1_000_000))return source;
        Path target=folder.resolve(MobileGateway.sha((source+":"+version(source)+":"+maximum).getBytes(StandardCharsets.UTF_8))+".jpg");
        if(Files.isRegularFile(target))return target;
        synchronized(making.computeIfAbsent(target,key->new Object())){
            try{
                if(Files.isRegularFile(target))return target;
                decoders.acquire();try{return make(source,target,maximum,size);}finally{decoders.release();}
            }finally{making.remove(target);}
        }
    }
    private Path make(Path source,Path target,int maximum,long size)throws Exception{
        BufferedImage image;
        try(var input=ImageIO.createImageInputStream(source.toFile())){
            var readers=input==null?null:ImageIO.getImageReaders(input);if(readers==null||!readers.hasNext())return source;
            var reader=readers.next();
            try{
                reader.setInput(input,true,true);int width=reader.getWidth(0),height=reader.getHeight(0),longest=Math.max(width,height);
                // Lossless small pictures stay as they are; a heavy one is worth recompressing even at the same size.
                if(longest<=maximum&&size<=Math.max(48_000L,(long)maximum*maximum/5))return source;
                var params=reader.getDefaultReadParam();int skip=Math.max(1,longest/(maximum*3));params.setSourceSubsampling(skip,skip,0,0);
                image=reader.read(0,params);
            }finally{reader.dispose();}
        }
        double scale=Math.min(1d,(double)maximum/Math.max(image.getWidth(),image.getHeight()));
        int width=Math.max(1,(int)Math.round(image.getWidth()*scale)),height=Math.max(1,(int)Math.round(image.getHeight()*scale));
        // Halving first: one bilinear pass from a large original drops thin lines and text.
        while(image.getWidth()>=width*2&&image.getHeight()>=height*2)image=draw(image,image.getWidth()/2,image.getHeight()/2);
        image=draw(image,width,height);
        Files.createDirectories(folder);Path temporary=Files.createTempFile(folder,"image-",".tmp");
        try{
            var writer=ImageIO.getImageWritersByFormatName("jpeg").next();
            try(var output=ImageIO.createImageOutputStream(temporary.toFile())){
                writer.setOutput(output);var params=writer.getDefaultWriteParam();params.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);params.setCompressionQuality(maximum<=TILE?.72f:.86f);
                writer.write(null,new IIOImage(image,null,null),params);
            }finally{writer.dispose();}
            Files.move(temporary,target,StandardCopyOption.REPLACE_EXISTING,StandardCopyOption.ATOMIC_MOVE);
        }finally{Files.deleteIfExists(temporary);}
        return target;
    }
    /** Transparent pictures get the phone's background: JPEG has no transparency. */
    private static BufferedImage draw(BufferedImage source,int width,int height){
        var result=new BufferedImage(width,height,BufferedImage.TYPE_INT_RGB);var g=result.createGraphics();
        try{g.setColor(new Color(24,27,32));g.fillRect(0,0,width,height);g.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BILINEAR);g.drawImage(source,0,0,width,height,null);}finally{g.dispose();}
        return result;
    }
    /** Copies are made again when needed, so old ones only take disk space. */
    void prune(){
        if(!Files.isDirectory(folder))return;
        try(var files=Files.list(folder)){
            long limit=System.currentTimeMillis()-KEEP_MILLIS;
            for(Path file:files.toList())try{if(Files.getLastModifiedTime(file).toMillis()<limit)Files.deleteIfExists(file);}catch(IOException ignored){}
        }catch(IOException ignored){}
    }
}
