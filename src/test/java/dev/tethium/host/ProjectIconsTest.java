package dev.tethium.host;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.nio.file.*;
import static org.junit.jupiter.api.Assertions.*;

class ProjectIconsTest {
    @TempDir Path root;
    @Test void phoneRenditionKeepsVersionAndBoundsPixels()throws Exception{
        Path file=ProjectIcons.file(root);Files.createDirectories(file.getParent());var image=new BufferedImage(512,256,BufferedImage.TYPE_INT_ARGB);ImageIO.write(image,"png",file.toFile());
        var value=ProjectIcons.read(root,64);assertEquals(ProjectIcons.version(root),value.version());
        var small=ImageIO.read(new java.io.ByteArrayInputStream(value.bytes()));assertEquals(64,small.getWidth());assertEquals(32,small.getHeight());
    }
    private String shown(String id,String title){var file=ProjectIcons.sessionFile(ProjectIcons.sessionFiles(root),id,title);return file==null?null:file.getFileName().toString();}
    @Test void sessionIconsGoByTitleRoleOrId()throws Exception{
        assertNull(shown("a1","Логика"));
        Path folder=Files.createDirectories(ProjectIcons.sessionFolder(root));
        for(String name:new String[]{"Логика.png","Lane 5.png","Lane 5_ особая.png","b2.PNG","Верификация.txt"})Files.write(folder.resolve(name),new byte[]{1});
        assertEquals("Логика.png",shown("a1","  ЛОГИКА "));assertEquals("Lane 5.png",shown("a1","Lane  5: parse 0x12"));assertEquals("Lane 5_ особая.png",shown("a1","Lane 5: Особая"));
        assertEquals("b2.PNG",shown("b2","Логика"),"the id is the most specific");assertNull(shown("a1","Верификация"));
    }
    @Test void aSessionIconIsStoredReplacedServedAndRemoved()throws Exception{
        Path image=root.resolve("big.png");ImageIO.write(new BufferedImage(1000,1000,BufferedImage.TYPE_INT_ARGB),"png",image.toFile());
        Path file=ProjectIcons.setSession(root,"a1","Графика: деревья",image);
        assertEquals("Графика.png",file.getFileName().toString());assertEquals(256,ImageIO.read(file.toFile()).getWidth());
        assertEquals(file,ProjectIcons.setSession(root,"a2","графика",image),"one role keeps one file");
        assertEquals(64,ImageIO.read(new java.io.ByteArrayInputStream(ProjectIcons.readSession(root,"a1","Графика",64).bytes())).getWidth());
        Files.writeString(root.resolve("not.png"),"text");assertThrows(IllegalArgumentException.class,()->ProjectIcons.setSession(root,"a1","Графика",root.resolve("not.png")));
        ProjectIcons.setSession(root,"a1","Графика",null);assertNull(shown("a1","Графика"));
        try(var left=Files.list(ProjectIcons.sessionFolder(root))){assertEquals(0,left.count());}
    }
}
