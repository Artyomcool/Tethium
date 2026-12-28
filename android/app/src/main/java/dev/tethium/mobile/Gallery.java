package dev.tethium.mobile;

import android.graphics.Bitmap;
import android.text.TextUtils;
import android.util.LruCache;
import android.view.*;
import android.widget.*;
import java.util.*;
import java.util.function.*;
import org.json.*;

/** Results of a session, newest first: pictures as tiles, documents as a list. */
final class Gallery {
    record Item(String id,String title,String path){}
    /** Loads one tile; the returned request is cancelled when the tile scrolls away. */
    interface Tiles{ImageStore.Request load(Item item,Consumer<Bitmap> ready,Runnable failed);}
    final List<Item> images=new ArrayList<>(),documents=new ArrayList<>();
    private final Ui ui;private final Tiles tiles;
    /** Tiles that were on the screen come back without a flicker. */
    private final LruCache<String,Bitmap> recent=new LruCache<>(24<<20){protected int sizeOf(String id,Bitmap bitmap){return bitmap.getByteCount();}};
    Gallery(Ui ui,JSONArray artifacts,Tiles tiles){
        this.ui=ui;this.tiles=tiles;var seen=new HashSet<String>();
        for(int i=0;i<artifacts.length();i++){
            var value=artifacts.optJSONObject(i);if(value==null)continue;var item=new Item(value.optString("id"),value.optString("title"),value.optString("path"));
            // A file published again and again is one picture: the newest entry stands for it.
            if(!item.path.isEmpty()&&!seen.add(item.path))continue;
            (ImageStore.isImage(item.path)?images:documents).add(item);
        }
    }
    void show(String pinned,Runnable openPinned,IntConsumer openImage,Consumer<Item> openDocument){
        var content=ui.col();ui.pad(content,12,4);var dialog=ui.sheet("Результаты",content);
        if(!pinned.isEmpty()){var button=left(ui.button("Закреплённый файл · "+pinned.substring(Math.max(pinned.lastIndexOf('/'),pinned.lastIndexOf('\\'))+1),()->{dialog.dismiss();openPinned.run();}));button.setTextColor(Ui.ACCENT);content.addView(button);ui.gap(content,8);}
        if(images.isEmpty()&&documents.isEmpty()){if(pinned.isEmpty())content.addView(ui.label("Изображения и HTML, опубликованные агентом, появятся здесь.",16,Ui.MUTED));return;}
        View grid=images.isEmpty()?null:grid(openImage),list=documents.isEmpty()?null:list(item->{dialog.dismiss();openDocument.accept(item);});
        if(grid!=null&&list!=null){
            var tabs=ui.row();var pictures=new Button[1];var files=new Button[1];
            Consumer<Boolean> select=shown->{grid.setVisibility(shown?View.VISIBLE:View.GONE);list.setVisibility(shown?View.GONE:View.VISIBLE);tab(pictures[0],shown);tab(files[0],!shown);};
            pictures[0]=ui.button("Изображения · "+images.size(),()->select.accept(true));files[0]=ui.button("Документы · "+documents.size(),()->select.accept(false));
            tabs.addView(pictures[0],new LinearLayout.LayoutParams(0,-2,1));var second=new LinearLayout.LayoutParams(0,-2,1);second.leftMargin=ui.dp(8);tabs.addView(files[0],second);content.addView(tabs);ui.gap(content,8);select.accept(true);
        }
        var body=new FrameLayout(ui.a);if(grid!=null)body.addView(grid);if(list!=null)body.addView(list);content.addView(body,new LinearLayout.LayoutParams(-1,0,1));
    }
    private void tab(Button button,boolean selected){button.setTextColor(selected?Ui.ACCENT:Ui.MUTED);button.setBackground(ui.ripple(selected?Ui.RAISED:Ui.PANEL,14));button.setSelected(selected);}
    private static Button left(Button button){button.setGravity(Gravity.LEFT|Gravity.CENTER_VERTICAL);return button;}
    private View list(Consumer<Item> open){
        var list=ui.col();for(var item:documents){list.addView(left(ui.button(item.title,()->open.accept(item))));ui.gap(list,8);}
        var scroll=new ScrollView(ui.a);scroll.addView(list);return scroll;
    }
    private static final class Tile{ImageView image;TextView title;ImageStore.Request request;String id;}
    private View grid(IntConsumer open){
        var grid=new GridView(ui.a);grid.setNumColumns(GridView.AUTO_FIT);grid.setColumnWidth(ui.dp(104));grid.setHorizontalSpacing(ui.dp(6));grid.setVerticalSpacing(ui.dp(8));grid.setStretchMode(GridView.STRETCH_COLUMN_WIDTH);
        grid.setFastScrollEnabled(images.size()>60);
        grid.setAdapter(new BaseAdapter(){
            public int getCount(){return images.size();}
            public Object getItem(int index){return images.get(index);}
            public long getItemId(int index){return index;}
            public View getView(int index,View old,ViewGroup parent){
                View view=old;if(view==null)view=tile();
                // The tooltip takes touches for itself, so the tile is pressed directly rather than through the grid.
                view.setOnClickListener(pressed->open.accept(index));var tile=(Tile)view.getTag();var item=images.get(index);if(item.id.equals(tile.id))return view;
                if(tile.request!=null)tile.request.cancel();tile.id=item.id;tile.request=null;tile.title.setText(item.title);view.setContentDescription(item.title);view.setTooltipText(item.title);
                var known=recent.get(item.id);tile.image.setImageBitmap(known);tile.image.setAlpha(1f);
                if(known==null)tile.request=tiles.load(item,bitmap->{recent.put(item.id,bitmap);tile.image.setImageBitmap(bitmap);},()->{tile.image.setAlpha(.4f);tile.id=null;});
                return view;
            }
        });
        return grid;
    }
    private View tile(){
        var tile=new Tile();var view=ui.col();
        tile.image=new ImageView(ui.a){protected void onMeasure(int width,int height){super.onMeasure(width,width);}};
        tile.image.setScaleType(ImageView.ScaleType.CENTER_CROP);tile.image.setBackground(ui.shape(Ui.RAISED,10));tile.image.setClipToOutline(true);view.addView(tile.image,new LinearLayout.LayoutParams(-1,-2));
        tile.title=ui.label("",11,Ui.MUTED);tile.title.setSingleLine();tile.title.setEllipsize(TextUtils.TruncateAt.MIDDLE);ui.pad(tile.title,2,4);view.addView(tile.title);
        view.setForeground(ui.ripple(0,10));view.setTag(tile);return view;
    }
}
