package org.localmemory.shell;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.widget.*;
import java.io.IOException;
import java.util.*;
import org.localmemory.shell.FolderList.Folder;

/** The folder list. The controls open under the selected folder. */
final class FolderPanel extends LinearLayout {
    private static final int ADD=20, CHANGE=40;
    private static final int READ=Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private final Main main;
    private final Theme theme;
    private final LinearLayout rows, controls;
    private final Map<String,Button> tabs=new LinkedHashMap<>();
    private final Button choose, sync, check, automatic, all, add, restart, rename, remove, export, load;
    private final Switch local, assistant;
    private final TextView folder, state, running, pending;
    private final ProgressBar progress;
    private FolderList list;
    private String selected;

    FolderPanel(Main context){
        super(context);
        main=context;
        theme=new Theme(context);
        setOrientation(VERTICAL);
        label(this,"Folders",21,theme.ink,6).setTypeface(Typeface.DEFAULT_BOLD);
        pending=label(this,"",15,theme.muted,6);
        restart=button("Restart service",true,()->main.command("restart"));
        add(this,restart,8);
        running=label(this,"",14,theme.muted,6);
        progress=new ProgressBar(context,null,android.R.attr.progressBarStyleHorizontal);
        add(this,progress,4);
        rows=new LinearLayout(context);rows.setOrientation(VERTICAL);
        add(this,rows,2);
        controls=new LinearLayout(context);controls.setOrientation(VERTICAL);
        controls.setPadding(main.dp(12),0,0,main.dp(10));
        folder=label(controls,"",15,theme.accent,10);
        state=label(controls,"",15,theme.muted,6);
        sync=button("Index now",true,()->HomeIndex.request(selected,"index"));
        check=button("Check status",false,()->HomeIndex.request(selected,"check"));
        automatic=button("",false,this::toggleAuto);
        choose=button("",false,()->pick(CHANGE+index()));
        local=toggle("Local client can read",true);
        assistant=toggle("Assistant can read",false);
        export=button("Export index",false,()->DataFiles.exportIndex(main,current(),index()));
        load=button("Import index",false,()->DataFiles.importIndex(main,current(),index()));
        rename=button("Rename",false,this::rename);
        remove=button("Remove folder",false,this::remove);
        for(View v:new View[]{sync,check,automatic,choose,local,assistant,export,load,rename,remove})add(controls,v,8);
        add=button("Add folder",false,()->pick(ADD));
        all=button("Index all folders",false,()->{
            for(Folder f:list.folders)if(f.tree!=null&&IndexScopes.live(list,f))HomeIndex.request(f.scope,"index");
        });
        add(this,add,10);add(this,all,8);
        tick();
    }
    private void add(LinearLayout parent,View view,int top){
        LayoutParams p=new LayoutParams(-1,-2);p.topMargin=main.dp(top);
        parent.addView(view,p);
    }
    private TextView label(LinearLayout parent,String text,int size,int color,int top){
        TextView v=new TextView(main);
        v.setText(text);v.setTextSize(size);v.setTextColor(color);add(parent,v,top);return v;
    }
    private void style(Button b,boolean filled){
        GradientDrawable bg=new GradientDrawable();
        bg.setCornerRadius(main.dp(15));bg.setColor(filled?theme.accent:theme.secondary);
        b.setBackground(bg);b.setTextColor(filled?theme.onAccent:theme.ink);
    }
    private Button button(String text,boolean filled,Runnable action){
        Button b=new Button(main);
        b.setText(text);b.setAllCaps(false);b.setTextSize(16);b.setMinHeight(main.dp(50));
        style(b,filled);b.setOnClickListener(v->action.run());return b;
    }
    private Switch toggle(String text,boolean forLocal){
        Switch s=new Switch(main);
        s.setText(text);s.setTextSize(16);s.setTextColor(theme.ink);s.setMinHeight(main.dp(48));
        // The tick shows the saved value, so a failed save is visible.
        s.setOnClickListener(v->{
            boolean on=s.isChecked();
            change(l->{Folder f=l.find(selected);if(forLocal)f.local=on;else f.assistant=on;});
        });
        return s;
    }

    private Folder current(){return list.find(selected);}
    private int index(){return list.folders.indexOf(current());}
    private boolean change(IndexScopes.Change change){
        try{IndexScopes.change(main,change);tick();return true;}
        catch(IOException e){main.problem(e.getMessage());tick();return false;}
    }
    private void rebuild(){
        rows.removeAllViews();tabs.clear();
        if(list.find(selected)==null)selected=list.folders.get(0).scope;
        for(Folder f:list.folders){
            Button tab=button(f.name,f.scope.equals(selected),()->{selected=f.scope;rebuild();tick();});
            tab.setGravity(Gravity.START|Gravity.CENTER_VERTICAL);
            tab.setPadding(main.dp(16),0,main.dp(16),0);
            tab.setSelected(f.scope.equals(selected));
            tab.setContentDescription(f.name+" folder");
            tabs.put(f.scope,tab);
            add(rows,tab,8);
            if(f.scope.equals(selected))add(rows,controls,0);
        }
    }
    private void toggleAuto(){
        Folder f=current();
        if(f.auto){HomeIndex.automatic(f.scope,false);return;}
        new AlertDialog.Builder(main).setTitle("Auto-index "+f.name+"?")
            .setMessage("Read saved Markdown now, on service start and when a local client with access to this folder requests a refresh. This includes uncommitted changes. Your files stay read-only.")
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Enable",(d,i)->HomeIndex.automatic(f.scope,true)).show();
    }

    private static String leaf(Uri tree){
        String id=DocumentsContract.getTreeDocumentId(tree);
        return id.substring(Math.max(id.lastIndexOf('/'),id.lastIndexOf(':'))+1);
    }
    private void pick(int request){
        main.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
            .addFlags(READ|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),request);
    }
    void result(int request,int result,Intent data){
        int n=request-CHANGE;
        if((request!=ADD&&(n<0||n>=FolderList.LIMIT))||result!=Activity.RESULT_OK||data==null||data.getData()==null||list==null)return;
        if(busy()){main.notice("Wait for indexing to finish");return;}
        Uri uri=data.getData();
        for(Folder f:list.folders)if(uri.toString().equals(f.tree)){main.notice("Already selected for "+f.name);return;}
        if(request==ADD){
            if(list.folders.size()>=FolderList.LIMIT)main.notice("You can add up to "+FolderList.LIMIT+" folders");
            else name(uri);
            return;
        }
        if(n>=list.folders.size())return;
        Folder f=list.folders.get(n);
        if(f.tree==null){save(f,uri);return;}
        if(Engine.active||Transfer.busy()){main.notice("Stop the service before replacing a folder");return;}
        new AlertDialog.Builder(main).setTitle("Replace "+f.name+"?")
            .setMessage("The previous folder index will be cleared before the next start. Your files and saved memories stay intact. Index the new folder after starting.")
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Replace",(dialog,which)->save(f,uri)).show();
    }
    private boolean keep(Uri uri){
        try{main.getContentResolver().takePersistableUriPermission(uri,READ);return true;}
        catch(RuntimeException e){main.problem("Could not keep read access. Choose the folder again.");return false;}
    }
    private void release(String tree){
        if(tree!=null)try{main.getContentResolver().releasePersistableUriPermission(Uri.parse(tree),READ);}
        catch(SecurityException ignored){}
    }
    private void save(Folder old,Uri uri){
        Folder now=list.find(old.scope);
        if(now==null||!Objects.equals(old.tree,now.tree)||busy()||(old.tree!=null&&(Engine.active||Transfer.busy()))){
            main.notice("Stop the service and choose the folder again");return;
        }
        if(!keep(uri))return;
        if(!change(l->{
            Folder f=l.find(old.scope);
            f.tree=uri.toString();f.auto=false;
            if(old.tree!=null)f.replace=IndexScopes.token();
        }))return;
        release(old.tree);
        HomeIndex.clear(old.scope);
        if(HomeIndex.ready()&&IndexScopes.live(list,now))HomeIndex.request(old.scope,"check");
    }

    private static String latin(String name){
        return android.icu.text.Transliterator.getInstance("Any-Latin; Latin-ASCII").transliterate(name);
    }
    private EditText input(String value){
        EditText v=new EditText(main);
        v.setSingleLine();v.setHint("Name");v.setText(value);v.setSelection(value.length());
        return v;
    }
    /** A dialog that stays open until the name is usable. */
    private void ask(String title,LinearLayout form,EditText name,String action,java.util.function.Consumer<String> use){
        form.setPadding(main.dp(20),main.dp(8),main.dp(20),0);
        AlertDialog dialog=new AlertDialog.Builder(main).setTitle(title).setView(form)
            .setNegativeButton("Cancel",null).setPositiveButton(action,null).show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
            String text=name.getText().toString().trim();
            if(!FolderList.validName(text)){name.setError("Enter 1 to 120 characters");return;}
            dialog.dismiss();
            use.accept(text);
        });
    }
    private void name(Uri uri){
        String first=leaf(uri).trim();
        EditText name=input(first.length()>120?first.substring(0,120):first);
        LinearLayout form=new LinearLayout(main);form.setOrientation(VERTICAL);
        form.addView(name);
        TextView id=label(form,"",15,theme.accent,10);
        label(form,"Clients use the scope ID. It stays the same when you rename the folder. The local client and the assistant can read a new folder. Change that in its settings.",14,theme.muted,8);
        Runnable show=()->id.setText("Scope ID: "+list.freeId(latin(name.getText().toString())));
        name.addTextChangedListener(new TextWatcher(){
            public void beforeTextChanged(CharSequence s,int a,int b,int c){}
            public void onTextChanged(CharSequence s,int a,int b,int c){}
            public void afterTextChanged(Editable s){show.run();}
        });
        show.run();
        ask("Add folder",form,name,"Add",text->{
            if(!keep(uri))return;
            String scope=list.freeId(latin(text));
            if(change(l->{
                Folder f=new Folder(scope,scope,text);
                f.tree=uri.toString();
                l.folders.add(f);
            })){selected=scope;rebuild();tick();}
        });
    }
    private void rename(){
        Folder f=current();
        EditText name=input(f.name);
        LinearLayout form=new LinearLayout(main);form.setOrientation(VERTICAL);
        form.addView(name);
        label(form,"The scope ID stays "+f.scope+".",14,theme.muted,8);
        ask("Rename folder",form,name,"Rename",text->change(l->l.find(f.scope).name=text));
    }
    private void remove(){
        Folder f=current();
        new Thread(()->{
            String count;
            try{count=DataFiles.run(main,null,null,"memories",f.scope);}catch(IOException e){count="?";}
            String n=count;
            main.runOnUiThread(()->{if(!main.isDestroyed())confirmRemoval(f,n);});
        },"memory-count").start();
    }
    private void confirmRemoval(Folder f,String count){
        String memories=count.equals("0")?"There are no saved memories in this scope.":
            (count.equals("?")?"Saved memories":count.equals("1")?"1 saved memory":count+" saved memories")
            +" in scope "+f.scope+" will be kept, but no client can read them until you add a folder with the same scope ID.";
        new AlertDialog.Builder(main).setTitle("Remove "+f.name+"?")
            .setMessage("This deletes the index of this folder. The app deletes it at the next start or restart of the service. Your files stay as they are.\n\n"+memories)
            .setNegativeButton("Cancel",null).setPositiveButton("Remove",(d,w)->{
                if(busy()||list.find(f.scope)==null){main.notice("Wait for indexing to finish");return;}
                if(f.auto)HomeIndex.automatic(f.scope,false);
                if(change(l->{
                    l.folders.remove(l.find(f.scope));
                    l.removed.put(f.scope,IndexScopes.token());
                })){release(f.tree);HomeIndex.clear(f.scope);}
            }).show();
    }

    boolean busy(){return HomeIndex.active!=null;}
    private static void enable(View b,boolean enabled){
        b.setEnabled(enabled);b.setAlpha(enabled?1f:.5f);
    }
    private static void show(View v,boolean visible){v.setVisibility(visible?VISIBLE:GONE);}
    private static void text(TextView view,String value){
        if(!value.contentEquals(view.getText()))view.setText(value);
    }
    void tick(){
        try{
            FolderList now=IndexScopes.list(main);
            if(now!=list){list=now;rebuild();}
        }catch(IOException e){
            text(pending,e.getMessage()+". Nothing was changed.");
            for(View v:new View[]{restart,running,progress,rows,add,all})show(v,false);
            return;
        }
        Folder f=current();
        boolean live=IndexScopes.live(list,f),needed=Engine.active&&IndexScopes.restartNeeded(list);
        String active=HomeIndex.active;
        boolean idle=active==null,files=!Transfer.busy();
        show(pending,needed||!list.removed.isEmpty());
        text(pending,needed?"Saved. The service uses the new folder settings after a restart. A paired client reconnects by itself.":
            "The next start deletes the index of the removed folder.");
        show(restart,needed);
        enable(restart,idle&&files);
        String uri=f.tree,name="Not selected";
        if(uri!=null)try{name=leaf(Uri.parse(uri))+"  ·  Read only";}catch(Exception ignored){}
        text(folder,"Scope "+f.scope+"  ·  "+name);
        String message=HomeIndex.message(f.scope);
        text(state,uri==null?"Select this Markdown folder to index its saved files.":
            Engine.active&&!live&&IndexScopes.running()!=null?"Restart the service to use this folder.":
            !HomeIndex.ready()||message.isEmpty()?HomeIndex.status:message);
        show(progress,!idle);show(running,!idle);
        if(!idle){
            int done=HomeIndex.percent;
            progress.setIndeterminate(done<0);
            if(done>=0)progress.setProgress(done);
            long elapsed=(SystemClock.elapsedRealtime()-HomeIndex.since)/1000;
            Folder busy=list.find(active);
            text(running,(busy==null?active:busy.name)+"  ·  "+elapsed+" s"+(active.equals(selected)?"":"  ·  "+HomeIndex.message(active)));
        }
        boolean primary=list.folders.get(0)==f;
        text(choose,uri==null?"Choose folder":"Change folder");
        text(automatic,f.auto?"Disable auto-index":"Enable auto-index");
        if(local.isChecked()!=f.local)local.setChecked(f.local);
        if(assistant.isChecked()!=f.assistant)assistant.setChecked(f.assistant);
        text(local,primary?"Local client reads and writes here":"Local client can read");
        enable(local,!primary);
        show(remove,!primary);
        enable(choose,idle);enable(rename,idle);enable(remove,idle&&files);
        boolean ready=idle&&HomeIndex.ready()&&uri!=null&&live;
        enable(sync,ready);enable(check,ready);enable(automatic,ready);
        enable(export,idle&&files&&uri!=null);enable(load,idle&&files&&uri!=null);
        enable(add,idle&&list.folders.size()<FolderList.LIMIT);
        int count=0;
        for(Folder each:list.folders)if(each.tree!=null&&IndexScopes.live(list,each))count++;
        show(all,count>1);
        enable(all,idle&&HomeIndex.ready());
    }
}
