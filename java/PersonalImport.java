package org.localmemory.shell;

import android.app.AlertDialog;
import android.text.InputType;
import android.util.AtomicFile;
import android.view.WindowManager;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.json.*;

final class PersonalImport implements ImportBatch.Store {
    private final Main app;
    private final AtomicFile ledger;
    private String key;
    private final String scope;
    private final File folder;
    private PersonalImport(Main app,File folder){
        this.folder=folder;
        this.scope="import-"+folder.getName();
        this.app=app;
        ledger=new AtomicFile(new File(folder,"history.json"));
    }
    public JSONObject load()throws Exception{
        if(!ledger.getBaseFile().exists()&&!new File(ledger.getBaseFile()+".bak").exists())return new JSONObject();
        return new JSONObject(new String(ledger.readFully(),StandardCharsets.UTF_8));
    }
    public void save(JSONObject state)throws Exception{
        FileOutputStream out=ledger.startWrite();
        try{
            out.write(state.toString().getBytes(StandardCharsets.UTF_8));
            ledger.finishWrite(out);
        }catch(Exception e){ledger.failWrite(out);throw e;}
    }
    public JSONObject call(JSONObject args)throws Exception{
        if(key==null){
            key=new String(Files.readAllBytes(new File(folder,"writer.key").toPath()),StandardCharsets.UTF_8);
            if(!key.matches("[0-9a-f]{64}"))throw new IOException();
            JSONArray scopes=MemoryStore.local(key,"stats",new JSONObject()).getJSONArray("scopes");
            if(scopes.length()!=1||!scope.equals(scopes.getString(0)))throw new IOException();
        }
        return MemoryStore.local(key,"memory",args);
    }
    private static void show(AlertDialog dialog){
        dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }
    static void open(Main app){
        File root=new File(app.getFilesDir(),"imports");
        String[] names=root.list((dir,name)->name.matches("[a-z0-9-]{1,32}")&&new File(dir,name).isDirectory());
        if(names==null)names=new String[0];
        java.util.Arrays.sort(names);
        String[] options=java.util.Arrays.copyOf(names,names.length+1);
        options[names.length]="Create personal profile";
        show(new AlertDialog.Builder(app).setTitle("Import profile").setItems(options,(dialog,i)->{
            if(i==options.length-1)create(app,root);
            else if(!Engine.active)app.notice("Start memory first");
            else new PersonalImport(app,new File(root,options[i])).form();
        }).create());
    }
    private static void create(Main app,File root){
        EditText name=new EditText(app);
        name.setSingleLine();
        name.setHint("Alias, e.g. personal");
        show(new AlertDialog.Builder(app).setTitle("New import profile")
            .setMessage("Use a separate alias per account. Your paired assistant and local client can read this profile. Use 1 to 32 lowercase letters, digits or hyphens.")
            .setView(name).setNegativeButton("Cancel",null).setPositiveButton("Create",(dialog,i)->{
                String alias=name.getText().toString().trim();
                if(!alias.matches("[a-z0-9-]{1,32}")||!new File(root,alias).mkdirs()){
                    app.notice("Invalid or existing alias");return;
                }
                app.notice(Engine.active?"Restart memory to enable the profile":"Start memory to enable the profile");
            }).create());
    }
    private void form(){
        if(!new File(folder,"writer.key").isFile()){app.notice("Restart memory to enable the profile");return;}
        LinearLayout form=new LinearLayout(app);
        form.setOrientation(LinearLayout.VERTICAL);
        form.setPadding(app.dp(20),0,app.dp(20),0);
        EditText source=new EditText(app),entries=new EditText(app);
        source.setHint("Source label, e.g. summary");
        source.setSingleLine();
        entries.setHint("One entry per line. Optional stable ID followed by a tab and text.");
        entries.setMinLines(3);entries.setMaxLines(7);
        entries.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE|InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        form.addView(source);form.addView(entries);
        AlertDialog formDialog=new AlertDialog.Builder(app).setTitle("Import into "+scope)
            .setMessage("Reuse the same source label for updates. Paste only personal entries. Leave out secrets and work data.")
            .setView(form).setNegativeButton("Cancel",null).setPositiveButton("Review",null).create();
        show(formDialog);
        Button review=formDialog.getButton(AlertDialog.BUTTON_POSITIVE);
        review.setOnClickListener(v->run(formDialog,review,folder.getName(),
            source.getText().toString().trim(),entries.getText().toString(),null));
    }
    private void run(AlertDialog form,Button review,String account,String source,String text,ImportBatch.Plan approved){
        review.setEnabled(false);
        review.setText(approved==null?"Checking…":"Saving…");
        new Thread(()->{
            try{
                ImportBatch.Plan plan=ImportBatch.run(this,account,source,text,approved);
                app.runOnUiThread(()->{
                    if(app.isDestroyed()||!form.isShowing())return;
                    if(approved!=null){
                        form.dismiss();
                        app.notice("Saved "+plan.writes.size()+(plan.writes.size()==1?" entry in ":" entries in ")+scope);
                        return;
                    }
                    AlertDialog.Builder confirm=new AlertDialog.Builder(app).setTitle("Review personal entries")
                        .setMessage("Similar imported entries may be archived. Missing lines stay unchanged.\n\n"+plan.display())
                        .setNegativeButton("Back",null);
                    if(!plan.writes.isEmpty())confirm.setPositiveButton("Save changes",(d,w)->run(form,review,account,source,text,plan));
                    show(confirm.create());
                });
            }catch(Exception e){
                app.runOnUiThread(()->{
                    if(!app.isDestroyed()&&form.isShowing())show(new AlertDialog.Builder(app).setTitle("Import paused")
                        .setMessage(e instanceof IllegalArgumentException?e.getMessage():"Check the memory service and review again. Some entries may already be saved.")
                        .setPositiveButton("OK",null).create());
                });
            }finally{app.runOnUiThread(()->{review.setEnabled(true);review.setText("Review");});}
        },"personal-import").start();
    }
}
