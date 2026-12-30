package org.localmemory.shell;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;
import java.util.UUID;
import org.localmemory.shell.FolderList.Folder;

/** The saved folder list and what the running service knows of it. */
final class IndexScopes {
    interface Change { void apply(FolderList list)throws IOException; }

    private static final String KEY="folders_v1", BEFORE="folders_before_restore";
    private static FolderList saved;
    private static volatile FolderList running;

    private static SharedPreferences prefs(Context app){return app.getSharedPreferences("prefs",0);}

    /** Treat the result as read-only. A change replaces the object. */
    static synchronized FolderList list(Context app)throws IOException{
        if(saved!=null)return saved;
        SharedPreferences prefs=prefs(app);
        String text=prefs.getString(KEY,null);
        if(text!=null)return saved=FolderList.parse(text);
        // The saved mapping of an older version wins over the profile of this build.
        // The old preferences stay in place, unused.
        String mapping=prefs.getString("memory_mapping_v1",null);
        if(mapping==null)mapping=String.join(",",MemoryDeployment.SCOPES)+";"+String.join(",",MemoryDeployment.REPOS)
            +";"+String.join(",",MemoryDeployment.FOLDERS);
        FolderList list=FolderList.migrate(mapping,prefs.getAll());
        save(app,list);
        return list;
    }
    private static void save(Context app,FolderList list)throws IOException{
        if(!prefs(app).edit().putString(KEY,list.toString()).commit())throw new IOException("Cannot save the folder list");
        saved=list;
    }
    static synchronized void change(Context app,Change change)throws IOException{
        FolderList next=FolderList.parse(list(app).toString());
        change.apply(next);
        save(app,next.check());
    }
    /** Remember the current list for "undo", unless an earlier restore is still open. */
    static synchronized void restore(Context app,FolderList next,boolean keepEarlier)throws IOException{
        if(!keepEarlier&&!prefs(app).edit().putString(BEFORE,list(app).toString()).commit())
            throw new IOException("Cannot save the folder list");
        save(app,next);
    }
    static synchronized void undoRestore(Context app)throws IOException{
        String text=prefs(app).getString(BEFORE,null);
        if(text!=null)save(app,FolderList.parse(text));
    }
    static String token(){return UUID.randomUUID().toString();}

    // One mapping for UI, bound starts, self-check and file work.
    static FolderList configure(Context app,ProcessBuilder process)throws IOException{
        FolderList list=list(app);
        java.util.Map<String,String> env=process.environment();
        env.put("MEMORY_SCOPES",list.scopes());
        env.put("MEMORY_REPOS",list.repos());
        env.put("MEMORY_READERS",list.readers());
        env.put("MEMORY_REMOVALS",list.removals());
        env.put("MEMORY_REPLACEMENTS",list.join(f->f.replace==null||f.tree==null?"":f.replace+":"+HomeIndex.id(f.tree)));
        env.put("MEMORY_FOLDER_LIST",list.portable());
        env.put("MEMORY_PACKAGE",app.getPackageName());
        return list;
    }

    static void started(Context app,FolderList list){
        running=list;
        if(!list.removed.isEmpty())try{
            // This start deleted these indexes. Keep only newer removals.
            change(app,next->next.removed.entrySet().removeAll(list.removed.entrySet()));
        }catch(IOException e){android.util.Log.w("MemoryEngine","Folder list not saved");}
    }
    static void stopped(){running=null;}

    static FolderList running(){return running;}
    static boolean live(FolderList list,Folder folder){
        FolderList now=running;
        Folder f=now==null?null:now.find(folder.scope);
        return f!=null&&f.repo.equals(folder.repo)&&!list.removed.containsKey(folder.scope);
    }
    static boolean restartNeeded(FolderList list){
        FolderList now=running;
        return now!=null&&(!now.access().equals(list.access())||!list.removed.isEmpty());
    }
}
