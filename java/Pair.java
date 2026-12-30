package org.localmemory.shell;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import java.io.File;
import java.nio.file.Files;

public final class Pair extends Activity {
    static boolean trusted(Context c,String pkg){
        return c.getPackageManager().checkSignatures(c.getPackageName(),pkg)==PackageManager.SIGNATURE_MATCH;
    }
    public void onCreate(Bundle b){
        setTheme(new Theme(this).style());
        super.onCreate(b);
        String caller=getCallingPackage();
        if(!Engine.memory(this)||!MemoryDeployment.PEER.equals(caller)||!trusted(this,caller)){
            finish();return;
        }
        StringBuilder names=new StringBuilder();
        try{
            for(FolderList.Folder f:IndexScopes.list(this).folders)if(f.assistant)names.append(names.length()==0?"":", ").append(f.name);
        }catch(java.io.IOException e){finish();return;}
        new AlertDialog.Builder(this).setTitle("Connect "+caller+"?")
            .setMessage("This client can search the index and read the memories of the folders shared with the assistant ("
                +(names.length()==0?"none now":names)+"). It can read enabled imports, and read and write assistant memories. Change folder access in mem0ri4n. Disconnecting the client does not revoke a copied key.")
            .setPositiveButton("Connect",(d,w)->{
                try{
                    String key=new String(Files.readAllBytes(new File(getFilesDir(),"claw.key").toPath()),"UTF-8");
                    setResult(RESULT_OK,new Intent().putExtra("assistant",key));
                }catch(Exception e){
                    android.widget.Toast.makeText(this,"Run the memory self-check first",android.widget.Toast.LENGTH_LONG).show();
                }
                finish();
            }).setNegativeButton("Cancel",(d,w)->finish()).setOnCancelListener(d->finish()).show();
    }
}
