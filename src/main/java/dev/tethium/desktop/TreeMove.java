package dev.tethium.desktop;

import java.awt.*;
import java.util.*;
import java.util.List;
import javax.swing.*;
import javax.swing.tree.*;

/**
 * What dropping a dragged sidebar row at a place means: a new order of siblings and, for a project,
 * possibly another group. {@code parentKind} is null when the parent stays the same.
 */
record TreeMove(String endpoint,List<String> ids,String project,String parentKind,String parentId,
                DefaultMutableTreeNode into,DefaultMutableTreeNode beside,boolean after){

    /**
     * @param dragged {@code group:}, {@code project:}, {@code session:} or {@code favorite:} with the id
     * @param index   the insertion index within {@code target}, or -1 for a drop on the row itself
     * @param lower   whether the pointer is in the lower half of that row
     * @return null when nothing can be dropped there
     */
    static TreeMove of(DefaultMutableTreeNode root,String dragged,DefaultMutableTreeNode target,int index,boolean lower){
        if(dragged==null||target==null||dragged.indexOf(':')<0)return null;
        String type=dragged.substring(0,dragged.indexOf(':')),id=dragged.substring(dragged.indexOf(':')+1);
        var source=source(root,type,id);if(source==null)return null;
        boolean project=type.equals("project"),catalog=project||type.equals("group");
        DefaultMutableTreeNode parent=target,into=null;int to=index;
        if(index<0){
            if(target==root)to=root.getChildCount();
            else if(project&&node(target).favoriteGroup())return null;
            else if(project&&group(target)){into=target;to=target.getChildCount();}
            else{parent=(DefaultMutableTreeNode)target.getParent();to=parent.getIndex(target)+(lower?1:0);}
        }
        // Over the sessions of a project the nearest place for a project is after that whole project.
        if(catalog)while(parent!=root&&parent!=source.getParent()&&!(project&&group(parent))){
            if(parent==source||node(parent).favoriteGroup())return null;
            var up=(DefaultMutableTreeNode)parent.getParent();to=up.getIndex(parent)+1;parent=up;
        }
        else if(parent!=source.getParent())return null;
        var children=new ArrayList<DefaultMutableTreeNode>();
        for(int i=0;i<parent.getChildCount();i++)children.add((DefaultMutableTreeNode)parent.getChildAt(i));
        int from=children.indexOf(source);if(from>=0&&to>from)to--;
        children.remove(source);to=Math.clamp(to,0,children.size());
        DefaultMutableTreeNode beside=children.isEmpty()?null:children.get(Math.max(0,to-1));boolean after=to>0;
        children.add(to,source);
        var ids=new ArrayList<String>();
        if(type.equals("favorite")){
            for(var child:children)if(node(child).favoriteCopy()&&node(child).project())ids.add(node(child).id());
            return new TreeMove("/favorites/order",ids,null,null,null,into,beside,after);
        }
        if(catalog){
            for(var child:children){var n=node(child);if((n.project()||n.group())&&!n.favoriteGroup())ids.add((n.group()?"group:":"project:")+n.id());}
            boolean moved=parent!=source.getParent();
            return new TreeMove("/project-tree/order",ids,id,!moved?null:parent==root?"root":"group",!moved||parent==root?null:node(parent).id(),into,beside,after);
        }
        var owner=parent;while(owner!=null&&owner!=root&&!node(owner).project())owner=(DefaultMutableTreeNode)owner.getParent();
        if(owner==null||owner==root)return null;
        collectSessions(owner,parent,children,ids);
        return new TreeMove("/projects/"+node(owner).id()+"/sessions-order",ids,null,null,null,into,beside,after);
    }
    private static WorkspaceFrame.Node node(DefaultMutableTreeNode value){return (WorkspaceFrame.Node)value.getUserObject();}
    private static boolean group(DefaultMutableTreeNode value){return value.getUserObject() instanceof WorkspaceFrame.Node n&&n.group()&&!n.favoriteGroup();}
    private static DefaultMutableTreeNode source(DefaultMutableTreeNode root,String type,String id){
        for(var all=root.depthFirstEnumeration();all.hasMoreElements();){
            var value=(DefaultMutableTreeNode)all.nextElement();
            if(!(value.getUserObject() instanceof WorkspaceFrame.Node n)||n.file()||n.favoriteGroup()||!n.id().equals(id))continue;
            if(n.favoriteCopy()?type.equals("favorite")&&n.project():type.equals(n.group()?"group":n.project()?"project":"session"))return value;
        }
        return null;
    }
    /** Pre-order walk of the project's sessions with one parent's children replaced by their new order. */
    private static void collectSessions(DefaultMutableTreeNode from,DefaultMutableTreeNode reordered,List<DefaultMutableTreeNode> order,List<String> ids){
        var children=new ArrayList<DefaultMutableTreeNode>();
        if(from==reordered)children.addAll(order);else for(int i=0;i<from.getChildCount();i++)children.add((DefaultMutableTreeNode)from.getChildAt(i));
        for(var child:children){var n=node(child);if(n.group()||n.project())continue;if(!n.file())ids.add(n.id());collectSessions(child,reordered,order,ids);}
    }

    /** Shows where the row will land: a frame around the receiving group, or a line between rows. */
    void paint(JTree tree,Graphics graphics){
        var g=(Graphics2D)graphics.create();
        try{
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING,RenderingHints.VALUE_ANTIALIAS_ON);g.setColor(Theme.ACCENT);g.setStroke(new BasicStroke(2f));
            var row=into!=null?into:beside;if(row==null)return;
            Rectangle bounds=tree.getPathBounds(new TreePath(row.getPath()));if(bounds==null)return;
            if(into!=null){g.drawRoundRect(2,bounds.y+1,tree.getWidth()-5,bounds.height-3,8,8);return;}
            int y=bounds.y+1;
            if(after){
                var last=row;
                while(last.getChildCount()>0&&tree.isExpanded(new TreePath(last.getPath())))last=(DefaultMutableTreeNode)last.getLastChild();
                Rectangle end=tree.getPathBounds(new TreePath(last.getPath()));if(end==null)return;y=end.y+end.height-1;
            }
            g.drawLine(bounds.x,y,tree.getWidth()-4,y);
        }finally{g.dispose();}
    }
}
