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
    private static final String[] TABS={"Memory","Folders","Settings"};
    private final LinearLayout[] pages=new LinearLayout[TABS.length];
    private LinearLayout body,tabs;
    private ScrollView scroll;
    private TextView status;
    private Button start,keep;
    private View check,undo;
    private int tab;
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
    void notice(String t){Notice.show(this,t,false,tabs.getHeight(),null);}
    void problem(String t){Notice.show(this,t,true,tabs.getHeight(),null);}
    @Override public void onWindowFocusChanged(boolean on){super.onWindowFocusChanged(on);if(on)Notice.resume(this,tabs.getHeight());}
    private void about(){tell("About mem0ri4n",getString(getResources().getIdentifier("about_text","string",getPackageName())));}
    @Override public void onCreate(Bundle b){
        palette=new Theme(this);
        setTheme(palette.style());
        super.onCreate(b);
        palette.window(getWindow());
        LinearLayout root=new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);root.setFitsSystemWindows(true);
        root.setBackgroundColor(palette.canvas);
        scroll=new ScrollView(this);
        LinearLayout all=new LinearLayout(this);all.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(all);
        root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        tabs=new LinearLayout(this);tabs.setBackgroundColor(palette.banner);
        root.addView(tabs,-1,-2);
        for(int i=0;i<TABS.length;i++){
            final int index=i;
            pages[i]=new LinearLayout(this);pages[i].setOrientation(LinearLayout.VERTICAL);
            pages[i].setPadding(dp(18),dp(20),dp(18),dp(24));
            all.addView(pages[i],-1,-2);
            TextView t=new TextView(this);
            t.setText(TABS[i]);t.setTextSize(15);t.setGravity(Gravity.CENTER);
            t.setOnClickListener(v->{folders.list();open(index);});
            tabs.addView(t,new LinearLayout.LayoutParams(0,dp(60),1));
        }
        setContentView(root);
        memoryPage();
        body=pages[1];
        add(folders=new FolderPanel(this),0);
        settingsPage();
        if(b!=null)folders.open(b.getString("folder"));
        open(b==null?0:b.getInt("tab"));
    }
    @Override protected void onSaveInstanceState(Bundle b){
        super.onSaveInstanceState(b);
        b.putInt("tab",tab);b.putString("folder",folders.opened());
    }
    @Override public void onBackPressed(){
        if(tab==1&&folders.list())top();
        else if(tab!=0)open(0);
        else super.onBackPressed();
    }
    void top(){scroll.scrollTo(0,0);}
    private void open(int next){
        tab=next;
        for(int i=0;i<TABS.length;i++){
            pages[i].setVisibility(i==tab?View.VISIBLE:View.GONE);
            TextView t=(TextView)tabs.getChildAt(i);
            t.setSelected(i==tab);
            t.setTextColor(i==tab?0xff6ce0cc:0xffb7c8da);
            t.setTypeface(Typeface.DEFAULT,i==tab?Typeface.BOLD:Typeface.NORMAL);
        }
        top();
    }
    private void memoryPage(){
        body=pages[0];
        title("mem0ri4n");
        statusBanner();
        start=button("Start",true,()->command(Engine.active?"stop":"run"));
        keep=button("Keep running",false,()->command("run"));
        keep.setVisibility(Engine.temporaryMemory()?View.VISIBLE:View.GONE);
        add(new ResourcesPanel(this),14);
        add(new GraphPanel(this),14);
    }
    private void settingsPage(){
        body=pages[2];
        title("Settings");
        LinearLayout connect=card(body,"Connect a client");
        row(connect,"Address","127.0.0.1:17301/mcp",()->clip("Address","http://127.0.0.1:17301/mcp",false));
        row(connect,"Local key","Copy",()->copy("home"));
        row(connect,"Assistant key","Copy",()->copy("claw"));
        LinearLayout data=card(body,"Data");
        row(data,"Save a backup","",()->DataFiles.backup(this));
        row(data,"Restore a backup","",()->DataFiles.restore(this));
        undo=row(data,"Undo the last restore","",()->DataFiles.undo(this));
        row(data,"Import memories","",()->new AlertDialog.Builder(this).setTitle("Import memories")
            .setItems(new String[]{"Personal memories","Private archive"},(d,i)->{
                if(i==0)PersonalImport.open(this);else Transfer.choose(this);
            }).setNegativeButton("Cancel",null).show());
        LinearLayout app=card(body,"App");
        row(app,"Embeddings",SharedNomic.enabled(this)?"Nano Server":"This app",()->SharedNomic.choose(this));
        row(app,"Theme",palette.name(),()->palette.choose(this));
        row(app,"Paired client notification","",()->{
            Engine.createPairedChannel(this);
            startActivity(new Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE,getPackageName())
                .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID,Engine.PAIRED_CHANNEL));
        });
        check=row(app,"Run self-check","",()->command("check"));
        row(app,"About","",this::about);
    }
    private void title(String text){
        TextView v=label(text,28,palette.ink,0);
        v.setTypeface(Typeface.DEFAULT_BOLD);v.setAccessibilityHeading(true);
    }
    LinearLayout card(LinearLayout parent,String title){
        LinearLayout group=new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);
        group.setBackground(bg(palette.card));group.setPadding(0,dp(8),0,dp(8));
        LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.topMargin=dp(14);
        parent.addView(group,p);
        if(title!=null){
            TextView v=new TextView(this);
            v.setText(title);v.setTextSize(14);v.setTextColor(palette.muted);v.setTypeface(Typeface.DEFAULT_BOLD);
            v.setPadding(dp(16),dp(8),dp(16),dp(4));v.setAccessibilityHeading(true);
            group.addView(v);
        }
        return group;
    }
    /** A line with a name on the left and a value on the right. The value view has the tag "value". */
    View row(LinearLayout group,String name,String value,Runnable action){
        LinearLayout line=new LinearLayout(this);
        line.setGravity(Gravity.CENTER_VERTICAL);line.setMinimumHeight(dp(52));
        line.setPadding(dp(16),dp(6),dp(16),dp(6));
        line.setBackground(new android.graphics.drawable.RippleDrawable(
            android.content.res.ColorStateList.valueOf(palette.line),null,bg(Color.WHITE)));
        TextView left=new TextView(this);
        left.setText(name);left.setTextSize(16);left.setTextColor(palette.ink);
        line.addView(left,new LinearLayout.LayoutParams(0,-2,1));
        TextView right=new TextView(this);
        right.setTag("value");right.setText(value);right.setTextSize(14);right.setTextColor(palette.accent);
        right.setGravity(Gravity.END);right.setMaxWidth(dp(200));right.setPadding(dp(12),0,0,0);
        line.addView(right,-2,-2);
        line.setOnClickListener(v->action.run());
        group.addView(line,-1,-2);
        return line;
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
        try{clip("Private key",read(name+".key"),true);}
        catch(Exception e){notice("Start the service once to create the keys");}
    }
    private void clip(String label,String text,boolean secret){
        ClipData clip=ClipData.newPlainText(label,text);
        if(secret){
            PersistableBundle extras=new PersistableBundle();extras.putBoolean("android.content.extra.IS_SENSITIVE",true);
            clip.getDescription().setExtras(extras);
        }
        getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        // Android 13 and later confirms a copy itself.
        if(Build.VERSION.SDK_INT<33)notice("Copied");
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
                if(checked.startsWith("Ready on "))notice(checked);else problem(checked);
            }
            check.setEnabled(!on);check.setAlpha(on?.5f:1f);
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
