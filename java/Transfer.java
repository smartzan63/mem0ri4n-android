package org.localmemory.shell;

import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.text.InputType;
import android.view.View;
import android.widget.EditText;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** User-selected authenticated snapshots only. No listener or exported importer. */
final class Transfer {
    private static volatile boolean busy;
    static boolean busy(){return busy;}
    /** One file operation at a time. The service does not start during it. */
    static synchronized boolean begin(){
        if(busy)return false;
        return busy=true;
    }
    static void end(){busy=false;}
    static void choose(Main a){
        if(Engine.active||busy){a.notice("Stop the service before importing");return;}
        a.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*")
            .addCategory(Intent.CATEGORY_OPENABLE),82);
    }
    static void unlock(Main a,Uri uri){
        if(!"content".equals(uri.getScheme()))return;
        EditText code=new EditText(a);
        code.setHint("32 hex characters");
        code.setSingleLine();code.setSaveEnabled(false);
        code.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        code.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_VARIATION_PASSWORD);
        AlertDialog dialog=new AlertDialog.Builder(a).setTitle("Unlock private archive")
            .setMessage("Import only into an empty assistant scope.")
            .setView(code).setNegativeButton("Cancel",null).setPositiveButton("Import",(d,i)->{
                String hex=code.getText().toString().trim();
                if(!hex.matches("[A-Fa-f0-9]{32}")||Engine.active||busy){a.notice("Check the code and stop the service");return;}
                busy=true;
                new Thread(()->{
                    try{
                        String message=restore(a,decode(a,uri,hex));
                        a.runOnUiThread(()->a.problem(message));
                    }catch(Exception e){a.runOnUiThread(()->a.problem("Import failed. Check the archive and code."));}
                    finally{busy=false;}
                },"private-import").start();
            }).create();
        dialog.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }
    private static byte[] decode(Main a,Uri uri,String code)throws Exception{
        byte[] key=new byte[16];
        for(int i=0;i<16;i++)key[i]=(byte)Integer.parseInt(code.substring(2*i,2*i+2),16);
        ByteArrayOutputStream buf=new ByteArrayOutputStream();
        try(InputStream in=a.getContentResolver().openInputStream(uri)){
            byte[] chunk=new byte[16384];
            for(int n;(n=in.read(chunk))!=-1;){
                if(buf.size()+n>16*1024*1024)throw new IOException();
                buf.write(chunk,0,n);
            }
        }
        byte[] raw=buf.toByteArray();
        Cipher c=Cipher.getInstance("AES/GCM/NoPadding");
        c.init(Cipher.DECRYPT_MODE,new SecretKeySpec(key,"AES"),new GCMParameterSpec(128,raw,0,12));
        c.updateAAD("memory".getBytes(StandardCharsets.UTF_8));
        return c.doFinal(raw,12,raw.length-12);
    }
    private static String restore(Main a,byte[] json)throws Exception{
        String lib=a.getApplicationInfo().nativeLibraryDir;
        ProcessBuilder pb=new ProcessBuilder(lib+"/libengine.so",lib,a.getFilesDir().getAbsolutePath(),"restore");
        IndexScopes.configure(a,pb);
        Process p=pb.start();
        try{
            try(OutputStream out=p.getOutputStream()){out.write(json);}
            if(!p.waitFor(20,TimeUnit.SECONDS))throw new IOException();
            String msg=new BufferedReader(new InputStreamReader(p.getInputStream())).readLine();
            if(msg==null)throw new IOException();
            return msg;
        }finally{if(p.isAlive())p.destroy();}
    }
}
