package org.localmemory.shell;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.View;
import android.widget.*;
import org.localmemory.shell.HomeIndex.Slot;

/** Folder controls for the three independently granted repository scopes. */
final class FolderPanel extends LinearLayout {
    private static final int PICK=20;
    private static final int READ=Intent.FLAG_GRANT_READ_URI_PERMISSION;
    private final Main main;
    private final Theme theme;
    private final SharedPreferences prefs;
    private final Button[] tabs=new Button[Slot.values().length];
    private final Button choose, sync, check, automatic, all;
    private final TextView folder, state, running;
    private final ProgressBar progress;
    private Slot selected;

    FolderPanel(Main context){
        super(context);
        main=context;
        theme=new Theme(context);
        prefs=context.getSharedPreferences("prefs",0);
        setOrientation(VERTICAL);
        label("Folder index",21,theme.ink,6).setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout row=new LinearLayout(context);
        for(Slot slot:Slot.values()){
            Button tab=button(slot.scope,false,()->select(slot));
            tab.setContentDescription(slot.name+" index");
            tabs[slot.ordinal()]=tab;
            LayoutParams params=new LayoutParams(0,-2,1);
            if(slot.ordinal()>0)params.leftMargin=main.dp(6);
            row.addView(tab,params);
        }
        add(row,10);
        folder=label("",15,theme.accent,12);
        state=label("",15,theme.muted,6);
        running=label("",14,theme.muted,6);
        progress=new ProgressBar(context,null,android.R.attr.progressBarStyleHorizontal);
        add(progress,4);
        choose=button("",false,()->main.startActivityForResult(
            new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(READ|Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION),PICK+selected.ordinal()));
        sync=button("Index now",true,()->HomeIndex.request(selected,"index"));
        check=button("Check status",false,()->HomeIndex.request(selected,"check"));
        automatic=button("",false,this::toggleAuto);
        all=button("Index all selected folders",false,()->{
            for(Slot slot:Slot.values())if(prefs.contains(slot.tree))HomeIndex.request(slot,"index");
        });
        add(choose,10);add(sync,8);add(check,8);add(automatic,8);
        add(all,8);
        select(Slot.HOME);
    }
    private void add(View view,int top){
        LayoutParams p=new LayoutParams(-1,-2);p.topMargin=main.dp(top);
        addView(view,p);
    }
    private TextView label(String text,int size,int color,int top){
        TextView v=new TextView(main);
        v.setText(text);v.setTextSize(size);v.setTextColor(color);add(v,top);return v;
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
    private void select(Slot slot){
        selected=slot;
        for(Slot s:Slot.values()){
            Button b=tabs[s.ordinal()];
            b.setSelected(s==slot);style(b,s==slot);
        }
        tick();
    }
    private void toggleAuto(){
        Slot slot=selected;
        if(prefs.getBoolean(slot.auto,false)){HomeIndex.automatic(slot,false);return;}
        new AlertDialog.Builder(main).setTitle("Auto-index "+slot.name+"?")
            .setMessage("Read saved Markdown now, on service start and when a local client with access to this folder requests a refresh. This includes uncommitted changes. Your files stay read-only.")
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Enable",(d,i)->HomeIndex.automatic(slot,true)).show();
    }

    private static String leaf(Uri tree){
        String id=DocumentsContract.getTreeDocumentId(tree);
        return id.substring(Math.max(id.lastIndexOf('/'),id.lastIndexOf(':'))+1);
    }
    void result(int request,int result,Intent data){
        int n=request-PICK;
        if(n<0||n>=Slot.values().length||result!=Activity.RESULT_OK||data==null||data.getData()==null)return;
        if(busy()){main.notice("Wait for indexing to finish");return;}
        Slot slot=Slot.values()[n];
        Uri uri=data.getData();
        try{
            if(!slot.name.equals(leaf(uri))){main.notice("Select "+slot.name);return;}
            String old=prefs.getString(slot.tree,null);
            if(old!=null&&!uri.toString().equals(old)){
                if(Engine.active||Transfer.busy()){main.notice("Stop the service before replacing a folder");return;}
                new AlertDialog.Builder(main).setTitle("Replace "+slot.name+"?")
                    .setMessage("The previous folder index will be cleared before the next start. Your files and saved memories stay intact. Index the new folder after starting.")
                    .setNegativeButton("Cancel",null)
                    .setPositiveButton("Replace",(dialog,which)->save(slot,uri,old)).show();
                return;
            }
            save(slot,uri,old);
        }catch(Exception e){main.notice("Could not read the selected folder.");}
    }

    private void save(Slot slot,Uri uri,String old){
        boolean replace=old!=null&&!uri.toString().equals(old);
        if(!java.util.Objects.equals(old,prefs.getString(slot.tree,null))||busy()
                ||(replace&&(Engine.active||Transfer.busy()))){
            main.notice("Stop the service and choose the folder again");return;
        }
        try{
            main.getContentResolver().takePersistableUriPermission(uri,READ);
            if(!uri.toString().equals(old)){
                HomeIndex.automatic(slot,false);
                SharedPreferences.Editor edit=prefs.edit().putString(slot.tree,uri.toString()).putBoolean(slot.auto,false);
                if(replace)edit.putString(slot.tree+"_replace",java.util.UUID.randomUUID().toString());
                if(!edit.commit())throw new java.io.IOException("Folder preference not saved");
                if(old!=null)try{
                    main.getContentResolver().releasePersistableUriPermission(Uri.parse(old),READ);
                }catch(SecurityException ignored){}
            }
            slot.message="";
            select(slot);
            if(HomeIndex.ready())HomeIndex.request(slot,"check");
        }catch(Exception e){main.notice("Could not keep read access. Choose the folder again.");}
    }

    boolean busy(){return HomeIndex.active!=null;}
    private static void enable(Button b,boolean enabled){
        b.setEnabled(enabled);b.setAlpha(enabled?1f:.5f);
    }
    private static void text(TextView view,String value){
        if(!value.contentEquals(view.getText()))view.setText(value);
    }
    void tick(){
        String uri=prefs.getString(selected.tree,null);
        String name=selected.name;
        if(uri!=null)try{name=leaf(Uri.parse(uri));}catch(Exception ignored){}
        text(folder,name+(uri==null?"  ·  Not selected":"  ·  Read only"));
        text(state,uri==null?"Select this Markdown folder to index its saved files.":
            !HomeIndex.ready()||selected.message.isEmpty()?HomeIndex.status:selected.message);
        Slot active=HomeIndex.active;
        boolean idle=active==null;
        progress.setVisibility(idle?GONE:VISIBLE);
        running.setVisibility(idle?GONE:VISIBLE);
        if(!idle){
            int done=HomeIndex.percent;
            progress.setIndeterminate(done<0);
            if(done>=0)progress.setProgress(done);
            long elapsed=(SystemClock.elapsedRealtime()-HomeIndex.since)/1000;
            text(running,active.name+"  ·  "+elapsed+" s"+(active==selected?"":"  ·  "+active.message));
        }
        text(choose,(uri==null?"Choose ":"Change ")+selected.name+" folder");
        text(automatic,prefs.getBoolean(selected.auto,false)?"Disable auto-index":"Enable auto-index");
        enable(choose,idle);
        boolean ready=idle&&HomeIndex.ready()&&uri!=null;
        enable(sync,ready);enable(check,ready);enable(automatic,ready);
        int selectedCount=0;
        for(Slot slot:Slot.values())if(prefs.contains(slot.tree))selectedCount++;
        all.setVisibility(selectedCount>1?VISIBLE:GONE);
        enable(all,idle&&HomeIndex.ready());
    }
}
