package dev.tethium.host;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.io.UncheckedIOException;
import java.text.Normalizer;
import java.util.*;
import java.awt.RenderingHints;
import java.awt.image.BufferedImage;
import javax.imageio.ImageIO;
import java.nio.file.*;

/** A project owns its icon: {@code .tethium/icon.png} in the project root, versioned by size and modification time
 *  so clients, local or remote, fetch the bytes only when the file changes. */
public final class ProjectIcons {
    private ProjectIcons() {}
    public record Png(String version,byte[] bytes){}
    static final String FILE = "icon.png";
    public static Path file(Path root) { return root.resolve(".tethium").resolve(FILE); }
    /** Empty when the project has no icon file. */
    public static String version(Path root) {
        Path file = file(root);
        try { return Files.isRegularFile(file) ? Files.size(file) + ":" + Files.getLastModifiedTime(file).toMillis() : ""; }
        catch (IOException e) { return ""; }
    }
    public static Png read(Path root) throws IOException {
        Path file = file(root); String version = version(root);
        if (version.isEmpty()) return new Png("",new byte[0]);
        return new Png(version,Files.readAllBytes(file));
    }
    /** Small phone/header rendition; the source icon and its version remain project-owned. */
    public static Png read(Path root,int maximum) throws IOException {
        String version=version(root);return version.isEmpty()?new Png("",new byte[0]):shrink(file(root),version,maximum);
    }

    /** Icons of the project's sessions: {@code <session title>.png}, also {@code <title before the first colon>.png}, or {@code <session id>.png}. */
    static final String SESSIONS = "session-icons";
    static Path sessionFolder(Path root) { return root.resolve(".tethium").resolve(SESSIONS); }
    /** The folder's icons by the key a title is looked up with; empty when the project has none. */
    static Map<String,Path> sessionFiles(Path root) {
        Path folder=sessionFolder(root);if(!Files.isDirectory(folder))return Map.of();
        var found=new TreeMap<String,Path>();
        try(var files=Files.list(folder)){
            for(Path file:files.sorted().toList()){String name=file.getFileName().toString();if(name.toLowerCase(Locale.ROOT).endsWith(".png")&&Files.isRegularFile(file))found.putIfAbsent(key(name.substring(0,name.length()-4)),file);}
        }catch(IOException|UncheckedIOException e){return Map.of();}
        return found;
    }
    /** Case and spacing do not matter; characters Windows forbids in file names are written as "_". */
    private static String key(String title) {
        return Normalizer.normalize(title,Normalizer.Form.NFKC).strip().replaceAll("(?U)\\s+"," ").toLowerCase(Locale.ROOT).replaceAll("[<>:\"/\\\\|?*]","_");
    }
    /** A title suffix after the first colon describes the current task, not the session's role. */
    private static String role(String title) { int colon=title.indexOf(':');return colon>0?title.substring(0,colon).strip():title; }
    static Path sessionFile(Map<String,Path> files,String id,String title) {
        if(files.isEmpty())return null;
        for(String name:List.of(id,title,role(title))){Path file=files.get(key(name));if(file!=null)return file;}
        return null;
    }
    static String sessionVersion(Path file) {
        try{return file==null?"":file.getFileName()+":"+Files.size(file)+":"+Files.getLastModifiedTime(file).toMillis();}catch(IOException e){return "";}
    }
    static Png readSession(Path root,String id,String title,int maximum) throws IOException {
        Path file=sessionFile(sessionFiles(root),id,title);String version=sessionVersion(file);
        return version.isEmpty()?new Png("",new byte[0]):shrink(file,version,maximum);
    }
    /** Stores the image as the icon of the session's role, or removes that icon when there is no image. Returns the icon file. */
    static Path setSession(Path root,String id,String title,Path image) throws IOException {
        var files=sessionFiles(root);
        if(image==null){Path own=sessionFile(files,id,title);if(own!=null)Files.delete(own);return own;}
        if(Files.size(image)>20_000_000)throw new IllegalArgumentException("Изображение больше 20 МБ");
        BufferedImage source=ImageIO.read(image.toFile());if(source==null)throw new IllegalArgumentException("Нужна картинка PNG или JPEG: "+image);
        // An icon already shown for this session is replaced in place; otherwise the new one would lose to a more specific name.
        Path target=sessionFile(files,id,title);if(target==null)target=sessionFolder(root).resolve(fileName(role(title),id)+".png");
        Files.createDirectories(target.getParent());Path temporary=Files.createTempFile(target.getParent(),"icon",".tmp");
        try{Files.write(temporary,png(source,256));Files.move(temporary,target,StandardCopyOption.REPLACE_EXISTING);}finally{Files.deleteIfExists(temporary);}
        return target;
    }
    private static String fileName(String title,String id) {
        String name=title.strip().replaceAll("[<>:\"/\\\\|?*\\p{Cntrl}]","_");
        return name.isEmpty()||name.length()>120||name.matches("(?i)(con|prn|aux|nul|com\\d|lpt\\d)(\\..*)?")?id:name;
    }

    private static Png shrink(Path file,String version,int maximum) throws IOException {
        BufferedImage source=ImageIO.read(file.toFile());maximum=Math.max(24,Math.min(256,maximum));
        return new Png(version,source==null||source.getWidth()<=maximum&&source.getHeight()<=maximum?Files.readAllBytes(file):png(source,maximum));
    }
    private static byte[] png(BufferedImage source,int maximum) throws IOException {
        double scale=Math.min(1d,Math.min((double)maximum/source.getWidth(),(double)maximum/source.getHeight()));
        int width=Math.max(1,(int)Math.round(source.getWidth()*scale)),height=Math.max(1,(int)Math.round(source.getHeight()*scale));var image=new BufferedImage(width,height,BufferedImage.TYPE_INT_ARGB);
        var graphics=image.createGraphics();try{graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION,RenderingHints.VALUE_INTERPOLATION_BICUBIC);graphics.setRenderingHint(RenderingHints.KEY_RENDERING,RenderingHints.VALUE_RENDER_QUALITY);graphics.drawImage(source,0,0,width,height,null);}finally{graphics.dispose();}
        var bytes=new ByteArrayOutputStream();ImageIO.write(image,"png",bytes);return bytes.toByteArray();
    }
}
