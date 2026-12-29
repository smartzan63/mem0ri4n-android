package org.localmemory.shell;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.IOException;

final class IndexScopes {
    static String[] scopes(){return MemoryDeployment.SCOPES.clone();}
    static String name(int index){return MemoryDeployment.FOLDERS[index];}

    // One mapping for UI, bound starts, self-check and offline restore.
    static synchronized void configure(Context app,ProcessBuilder process)throws IOException{
        String scopes=String.join(",",MemoryDeployment.SCOPES);
        String repos=String.join(",",MemoryDeployment.REPOS);
        String identity=scopes+";"+repos+";"+String.join(",",MemoryDeployment.FOLDERS);
        SharedPreferences prefs=app.getSharedPreferences("prefs",0);
        String saved=prefs.getString("memory_mapping_v1",null);
        if(saved==null){
            if(!prefs.edit().putString("memory_mapping_v1",identity).commit())
                throw new IOException("Cannot save memory mapping");
        }else if(!saved.equals(identity)){
            throw new IOException("Memory mapping changed. Restore the original deployment profile.");
        }
        process.environment().put("MEMORY_SCOPES",scopes);
        process.environment().put("MEMORY_REPOS",repos);
        process.environment().put("MEMORY_PACKAGE",app.getPackageName());
        String[] changes=new String[3];
        for(HomeIndex.Slot slot:HomeIndex.Slot.values()){
            String change=prefs.getString(slot.tree+"_replace",null);
            changes[slot.ordinal()]=change==null?"":change+":"+HomeIndex.id(prefs.getString(slot.tree,""));
        }
        process.environment().put("MEMORY_REPLACEMENTS",String.join(",",changes));
    }
}
