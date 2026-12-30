package org.localmemory.shell;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.provider.DocumentsContract;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.zip.*;
import org.localmemory.shell.FolderList.Folder;

/** Index files and database backups. Only the picker chooses a file, only the supervisor reads or writes the data. */
final class DataFiles {
    private static final int BACKUP=30, RESTORE=31, EXPORT=100, IMPORT=120;
    private interface Work { String run()throws IOException; }

    /** One supervisor command. Data goes through its pipes, the result line through stderr. */
    static String run(Context app,InputStream in,OutputStream out,String... words)throws IOException{
        String lib=app.getApplicationInfo().nativeLibraryDir;
        java.util.List<String> command=new java.util.ArrayList<>(java.util.Arrays.asList(
            lib+"/libengine.so",lib,app.getFilesDir().getAbsolutePath()));
        command.addAll(java.util.Arrays.asList(words));
        ProcessBuilder pb=new ProcessBuilder(command).directory(app.getFilesDir());
        IndexScopes.configure(app,pb);
        pb.environment().put("TMPDIR",app.getCacheDir().getAbsolutePath());
        Process p=pb.start();
        try{
            IOException broken=null;
            try(OutputStream to=p.getOutputStream()){
                if(in!=null)copy(in,to,true);
            }catch(ReadFailed e){p.destroy();throw e;}
            catch(IOException e){broken=e;} // The command stopped reading. Its own message says why.
            try(InputStream from=p.getInputStream()){
                if(out!=null)copy(from,out,false);
            }
            String message;
            try(BufferedReader r=new BufferedReader(new InputStreamReader(p.getErrorStream(),StandardCharsets.UTF_8))){
                message=r.readLine();
            }
            if(p.waitFor()!=0||broken!=null||message==null)
                throw new IOException(message==null?"The file work stopped unexpectedly":message);
            return message;
        }catch(InterruptedException e){throw new IOException("Interrupted");}
        finally{p.destroy();}
    }
    private static final class ReadFailed extends IOException {
        ReadFailed(IOException e){super(e instanceof ZipException||e instanceof EOFException
            ?"This is not a complete mem0ri4n index file":"Cannot read the chosen file");}
    }
    private static void copy(InputStream in,OutputStream out,boolean chosen)throws IOException{
        byte[] buf=new byte[65536];
        while(true){
            int n;
            try{n=in.read(buf);}
            catch(IOException e){if(chosen)throw new ReadFailed(e);throw e;}
            if(n<0)return;
            out.write(buf,0,n);
        }
    }

    /** Run in the background, one at a time, and show the result. */
    private static void start(Main a,String title,Work work,Runnable after){
        if(!Transfer.begin()){a.notice("Another file operation is running");return;}
        a.notice(title+"…");
        new Thread(()->{
            String text;
            boolean ok=false;
            try{text=work.run();ok=true;}
            catch(IOException|RuntimeException e){text=e instanceof IOException&&e.getMessage()!=null?e.getMessage():"Cannot use the chosen file";}
            Transfer.end();
            String message=text;
            boolean done=ok;
            a.runOnUiThread(()->{
                if(a.isDestroyed())return;
                if(done&&after!=null)after.run();
                else a.tell(done?title:title+" failed",message);
            });
        },"data-file").start();
    }

    private static void create(Main a,String name,int request){
        a.startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/octet-stream").putExtra(Intent.EXTRA_TITLE,name),request);
    }
    private static void choose(Main a,int request){
        a.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("*/*"),request);
    }
    private static String date(){return new SimpleDateFormat("yyyy-MM-dd",Locale.ROOT).format(new Date());}

    static void exportIndex(Main a,Folder folder,int index){create(a,folder.scope+"-"+date()+".m4index",EXPORT+index);}
    static void importIndex(Main a,Folder folder,int index){
        new AlertDialog.Builder(a).setTitle("Import an index for "+folder.name+"?")
            .setMessage("The file replaces the index of this folder only. Use a file you exported yourself: search shows its text until Index now has compared it with your folder.")
            .setNegativeButton("Cancel",null).setPositiveButton("Choose file",(d,w)->choose(a,IMPORT+index)).show();
    }
    static void backup(Main a){
        new AlertDialog.Builder(a).setTitle("Save a backup?")
            .setMessage("The file holds all memories, folder names and indexes. It is private and not encrypted, so keep it in a safe place. It does not hold the client keys or your Markdown files.")
            .setNegativeButton("Cancel",null)
            .setPositiveButton("Choose place",(d,w)->create(a,"mem0ri4n-"+date()+".db",BACKUP)).show();
    }
    private static boolean stopped(Main a){
        if(!Engine.active&&!Transfer.busy())return true;
        a.notice("Stop the service first");
        return false;
    }
    static void restore(Main a){if(stopped(a))choose(a,RESTORE);}

    static boolean result(Main a,int request,int result,Intent data){
        boolean export=request>=EXPORT&&request<EXPORT+FolderList.LIMIT;
        boolean index=export||(request>=IMPORT&&request<IMPORT+FolderList.LIMIT);
        if(!index&&request!=BACKUP&&request!=RESTORE)return false;
        Uri uri=data==null?null:data.getData();
        if(result!=Activity.RESULT_OK||uri==null)return true;
        if(request==BACKUP)start(a,"Backup",()->write(a,uri,false,"backup"),null);
        else if(request==RESTORE)check(a,uri);
        else try{
            Folder folder=IndexScopes.list(a).folders.get(request-(export?EXPORT:IMPORT));
            if(folder.tree==null)throw new IOException("Choose the folder first");
            String tree=HomeIndex.id(folder.tree);
            if(export)start(a,"Index export",()->write(a,uri,true,"export",folder.scope,tree),null);
            else start(a,"Index import",()->{
                try(InputStream raw=a.getContentResolver().openInputStream(uri)){
                    GZIPInputStream in;
                    try{in=new GZIPInputStream(raw,65536);}
                    catch(IOException e){throw new ReadFailed(e);}
                    String message=run(a,in,null,"import",folder.scope,tree);
                    HomeIndex.clear(folder.scope);
                    return message;
                }
            },null);
        }catch(IOException|RuntimeException e){a.notice("Choose the folder first");}
        return true;
    }
    private static String write(Main a,Uri uri,boolean zip,String... words)throws IOException{
        try{
            OutputStream raw=a.getContentResolver().openOutputStream(uri,"wt");
            if(raw==null)throw new IOException("Cannot write the chosen file");
            try(OutputStream out=zip?new GZIPOutputStream(raw,65536):raw){return run(a,null,out,words);}
        }catch(IOException|RuntimeException e){
            // Never leave a partial file that looks like a good one.
            try{DocumentsContract.deleteDocument(a.getContentResolver(),uri);}catch(Exception kept){ /* The message still says it failed. */ }
            throw e;
        }
    }

    private static void check(Main a,Uri uri){
        if(!stopped(a))return;
        String[] summary=new String[1];
        FolderList[] next=new FolderList[1];
        start(a,"Backup check",()->{
            ByteArrayOutputStream folders=new ByteArrayOutputStream();
            try(InputStream in=a.getContentResolver().openInputStream(uri)){summary[0]=run(a,in,folders,"stage-backup");}
            FolderList now=IndexScopes.list(a);
            next[0]=folders.size()==0?now:now.restore(FolderList.parse(folders.toString("UTF-8")));
            return "";
        },()->new AlertDialog.Builder(a).setTitle("Replace the database?").setCancelable(false)
            .setMessage("The backup holds "+summary[0]+"\n\nIt replaces all memories and indexes in the app. The current database is kept until the next successful start. Your Markdown files and client keys stay.")
            .setNegativeButton("Cancel",(d,w)->new File(a.getFilesDir(),"restore.part").delete())
            .setPositiveButton("Replace",(d,w)->{
                if(!stopped(a))return;
                start(a,"Restore",()->{
                    boolean earlier=undoable(a);
                    run(a,null,null,"restore-backup");
                    IndexScopes.restore(a,next[0],earlier);
                    return "Start mem0ri4n to use the backup. Choose a folder again where the app asks for it.";
                },null);
            }).show());
    }
    static boolean undoable(Context a){return new File(a.getFilesDir(),"mem0ri4n.db.before-restore").exists();}
    static void undo(Main a){
        if(!stopped(a))return;
        new AlertDialog.Builder(a).setTitle("Undo the restore?")
            .setMessage("The database from before the restore comes back. The restored one is deleted from the app. Your backup file stays.")
            .setNegativeButton("Cancel",null).setPositiveButton("Undo",(d,w)->start(a,"Undo restore",()->{
                String message=run(a,null,null,"undo-restore");
                IndexScopes.undoRestore(a);
                return message;
            },null)).show();
    }
}
