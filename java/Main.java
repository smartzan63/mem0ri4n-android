package org.localmemory.shell;

import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.os.*;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.nio.file.Files;

public final class Main extends Activity {
    private final Handler timer = new Handler(Looper.getMainLooper());
    private LinearLayout body;
    private TextView status;
    private Button start,check,keep,undo;
    private FolderPanel folders;
    Theme palette;
    int dp(int x) {return Math.round(x*getResources().getDisplayMetrics().density);}
    GradientDrawable bg(int color) {
        GradientDrawable g=new GradientDrawable();g.setColor(color);g.setCornerRadius(dp(15));return g;
    }
    void add(View v,int top) {
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2); p.topMargin=dp(top); body.addView(v,p);
    }
    TextView label(String t,int size,int color,int top) {
        TextView v=new TextView(this);v.setText(t);v.setTextColor(color);v.setTextSize(size);v.setLineSpacing(0,1.12f);
        add(v,top);return v;
    }
    Button button(String t,boolean primary,Runnable action) {
        Button b=new Button(this);b.setAllCaps(false);b.setText(t);b.setTextSize(16);b.setMinHeight(dp(50));
        b.setBackground(bg(primary?palette.accent:palette.secondary));b.setTextColor(primary?palette.onAccent:palette.ink);
        b.setOnClickListener(v->action.run());add(b,10);return b;
    }
    void tell(String title,String text){
        new AlertDialog.Builder(this).setTitle(title).setMessage(text).setPositiveButton("OK",null).show();
    }
    void notice(String t){Notice.show(this,t,false,0,null);}
    void problem(String t){Notice.show(this,t,true,0,null);}
    @Override public void onWindowFocusChanged(boolean on){super.onWindowFocusChanged(on);if(on)Notice.resume(this,0);}
    private void about(){tell("About mem0ri4n",getString(getResources().getIdentifier("about_text","string",getPackageName())));}
    @Override public void onCreate(Bundle b){
        palette=new Theme(this);
        setTheme(palette.style());
        super.onCreate(b);
        palette.window(getWindow());
        ScrollView scroll=new ScrollView(this);
        scroll.setBackgroundColor(palette.canvas);
        body=new LinearLayout(this);body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(22),dp(25),dp(22),dp(38));
        scroll.addView(body);
        setContentView(scroll);
        LinearLayout top=new LinearLayout(this);
        top.setGravity(Gravity.CENTER_VERTICAL);
        TextView category=new TextView(this);
        category.setText("LOCAL MEMORY");
        category.setTextSize(12);category.setTextColor(palette.accent);category.setLetterSpacing(.12f);
        top.addView(category,new LinearLayout.LayoutParams(0,-2,1));
        top.addView(palette.selector(this),-2,-2);
        add(top,0);
        label("mem0ri4n",34,palette.ink,4).setTypeface(Typeface.DEFAULT_BOLD);
        button(SharedNomic.enabled(this)?"Provider · Nano Server":"Provider · Standalone",false,()->SharedNomic.choose(this));
        statusBanner();
        start=button("Start",true,()->command(Engine.active?"stop":"run"));
        keep=button("Keep running after the paired client disconnects",false,()->command("run"));
        keep.setVisibility(Engine.temporaryMemory()?View.VISIBLE:View.GONE);
        button("Paired client notification",false,()->{
            Engine.createPairedChannel(this);
            startActivity(new Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,getPackageName())
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID,Engine.PAIRED_CHANNEL));
        });
        check=button("Run self-check",false,()->command("check"));
        button("Import personal memories",false,()->PersonalImport.open(this));
        add(folders=new FolderPanel(this),14);
        add(new ResourcesPanel(this),18);
        add(new GraphPanel(this),14);
        label("Connect a client",21,palette.ink,24);
        label("http://127.0.0.1:17301/mcp",16,palette.accent,8).setTextIsSelectable(true);
        label("Keep both keys private.",15,palette.muted,8);
        button("Copy assistant key",false,()->copy("claw"));
        button("Copy local key",false,()->copy("home"));
        button("Import private memories",false,()->Transfer.choose(this));
        label("Backup",21,palette.ink,24).setTypeface(Typeface.DEFAULT_BOLD);
        button("Save a backup",false,()->DataFiles.backup(this));
        button("Restore a backup",false,()->DataFiles.restore(this));
        undo=button("Undo the last restore",false,()->DataFiles.undo(this));
        button("About",false,this::about);
    }
    private void statusBanner(){
        status=label(Engine.displayStatus(),16,Color.WHITE,20);
        status.setBackground(bg(palette.banner));status.setPadding(dp(18),dp(18),dp(18),dp(18));
    }
    @Override
    protected void onActivityResult(int request,int result,Intent i){
        super.onActivityResult(request,result,i);
        if(request==82){if(result==RESULT_OK && i!=null && i.getData()!=null)Transfer.unlock(this,i.getData());return;}
        if(!DataFiles.result(this,request,result,i))folders.result(request,result,i);
    }
    File file(String n){return new File(getFilesDir(),n);}
    String read(String name)throws IOException{return new String(Files.readAllBytes(file(name).toPath()),"UTF-8");}
    void copy(String name){
        try {
            ClipData clip=ClipData.newPlainText("Private key",read(name+".key"));
            PersistableBundle extras=new PersistableBundle();extras.putBoolean("android.content.extra.IS_SENSITIVE",true);
            clip.getDescription().setExtras(extras);
            getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        }catch(Exception e){notice("Run a self-check first");}
    }
    void command(String cmd){
        if(Transfer.busy()){notice("Wait for the file operation to finish");return;}
        if(!cmd.equals("stop")&&checkSelfPermission("android.permission.POST_NOTIFICATIONS")!=PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"},7);
        Intent i=new Intent(this,Engine.class).setAction(cmd);
        if(cmd.equals("stop"))startService(i);else startForegroundService(i);
    }
    private final Runnable tick=new Runnable(){
        public void run(){
            boolean on=Engine.active;
            status.setText(Engine.displayStatus());
            String checked=Engine.checked;
            if(checked!=null&&!on){
                Engine.checked=null;
                Notice.show(Main.this,checked,!checked.startsWith("Ready on "),0,null);
            }
            check.setEnabled(!on);check.setAlpha(on?.72f:1f);
            start.setText(on?"Stop":"Start");
            keep.setVisibility(Engine.temporaryMemory()?View.VISIBLE:View.GONE);
            undo.setVisibility(!on&&DataFiles.undoable(Main.this)?View.VISIBLE:View.GONE);
            folders.tick();
            boolean busy=folders.busy();
            start.setEnabled(!busy);start.setAlpha(busy?.72f:1f);
            timer.postDelayed(this,450);
        }
    };
    @Override public void onResume(){
        super.onResume();
        if(!isFinishing())tick.run();
    }
    @Override public void onPause(){
        timer.removeCallbacks(tick);
        super.onPause();
    }
}
