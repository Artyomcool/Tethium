package dev.tethium.desktop;

import static org.junit.jupiter.api.Assertions.*;

import java.util.List;
import javax.swing.tree.DefaultMutableTreeNode;
import org.junit.jupiter.api.Test;

class TreeMoveTest {
    private final DefaultMutableTreeNode root=new DefaultMutableTreeNode("root");
    private final DefaultMutableTreeNode favorites=add(root,WorkspaceFrame.Node.favorites());
    private final DefaultMutableTreeNode copy=add(favorites,project("lua").asFavoriteCopy());
    private final DefaultMutableTreeNode games=add(root,WorkspaceFrame.Node.group("games","Игры"));
    private final DefaultMutableTreeNode sbg=add(games,project("sbg")),stars=add(games,project("stars"));
    private final DefaultMutableTreeNode one=add(sbg,session("one")),two=add(sbg,session("two"));
    private final DefaultMutableTreeNode java=add(root,WorkspaceFrame.Node.group("java","Java"));
    private final DefaultMutableTreeNode cad=add(root,project("cad")),lua=add(root,project("lua"));
    private final DefaultMutableTreeNode work=add(lua,session("work"));

    private static DefaultMutableTreeNode add(DefaultMutableTreeNode parent,WorkspaceFrame.Node value){var node=new DefaultMutableTreeNode(value);parent.add(node);return node;}
    private static WorkspaceFrame.Node project(String id){return new WorkspaceFrame.Node(id,id,true,false,"","","");}
    private static WorkspaceFrame.Node session(String id){return new WorkspaceFrame.Node(id,id,false,false,"","","");}
    private TreeMove drop(String dragged,DefaultMutableTreeNode target,int index,boolean lower){return TreeMove.of(root,dragged,target,index,lower);}
    private static void moved(TreeMove move,String kind,String parent,String... ids){
        assertNotNull(move);assertEquals("/project-tree/order",move.endpoint());assertEquals(kind,move.parentKind());assertEquals(parent,move.parentId());assertEquals(List.of(ids),move.ids());
    }

    @Test void aProjectMovesIntoAGroupOutOfItAndBetweenGroups(){
        moved(drop("project:lua",games,-1,false),"group","games","project:sbg","project:stars","project:lua");
        moved(drop("project:lua",games,1,false),"group","games","project:sbg","project:lua","project:stars");
        moved(drop("project:lua",stars,-1,false),"group","games","project:sbg","project:lua","project:stars");
        moved(drop("project:lua",one,-1,false),"group","games","project:sbg","project:lua","project:stars");
        moved(drop("project:sbg",java,-1,false),"group","java","project:sbg");
        moved(drop("project:sbg",cad,-1,true),"root",null,"group:games","group:java","project:cad","project:sbg","project:lua");
    }
    @Test void reorderingAtTheTopLeavesTheFavoritesOut(){
        moved(drop("project:lua",root,3,false),null,null,"group:games","group:java","project:lua","project:cad");
        moved(drop("group:java",games,-1,false),null,null,"group:java","group:games","project:cad","project:lua");
    }
    @Test void sessionsStayUnderTheirParentAndImpossiblePlacesAreRefused(){
        assertEquals(List.of("two","one"),drop("session:two",one,-1,false).ids());
        assertEquals("/projects/sbg/sessions-order",drop("session:one",sbg,2,false).endpoint());
        assertNull(drop("session:one",lua,0,false));
        assertNull(drop("project:lua",work,-1,true));
        assertNull(drop("project:cad",favorites,-1,false));
        assertNull(drop("project:cad",copy,-1,false));
        assertNull(drop("project:cad",favorites,0,false));
    }
}
