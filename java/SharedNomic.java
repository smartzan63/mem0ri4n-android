package org.localmemory.shell;

import android.content.*;
import android.content.pm.PackageManager;
import android.os.*;
import java.io.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Only an explicitly trusted local APK can receive the model or embedding requests. */
final class SharedNomic implements ServiceConnection, AutoCloseable {
    private static final String PKG="";
    private static final String PREF="shared_nomic";
    private final Context app;
    private final Runnable lost;
    private final CountDownLatch ready=new CountDownLatch(1);
    private volatile boolean closed, disconnected;
    private boolean bound;
    private int port;
    private String token;

    SharedNomic(Context app,Runnable lost){this.app=app;this.lost=lost;}
    static boolean enabled(Context app){return app.getSharedPreferences("prefs",0).getBoolean(PREF,false);}
    static boolean trusted(Context app){
        try(DataInputStream in=new DataInputStream(app.getAssets().open("nanoSigner"))){
            byte[] fingerprint=new byte[32];
            in.readFully(fingerprint);
            return app.getPackageManager().hasSigningCertificate(PKG,fingerprint,PackageManager.CERT_INPUT_SHA256);
        }catch(IOException | SecurityException e){return false;}
    }
    static void choose(Main activity){
        if(Engine.active){activity.notice("Stop memory before changing provider");return;}
        boolean share=!enabled(activity);
        if(share&&!trusted(activity)){activity.notice("Install the trusted Nano Server build first");return;}
        new android.app.AlertDialog.Builder(activity)
            .setTitle(share?"Use shared Nomic?":"Use standalone Nomic?")
            .setMessage(share?"Nano Server will receive text for search and indexing on this phone. Memory and the database stay here. If unavailable, the built-in Nomic model will run locally.":"Run Nomic inside this app on the next start.")
            .setNegativeButton(android.R.string.cancel,null)
            .setPositiveButton("Use on next start",(d,w)->{
                if(Engine.active){activity.notice("Memory is running");return;}
                activity.getSharedPreferences("prefs",0).edit().putBoolean(PREF,share).apply();
                activity.recreate();
            }).show();
    }

    boolean connect(ProcessBuilder pb) throws InterruptedException {
        if(!trusted(app))return false;
        try {
            bound=true;
            if(!app.bindService(new Intent().setClassName(PKG,PKG+".NomicService"),this,Context.BIND_AUTO_CREATE)
                || !ready.await(40,TimeUnit.SECONDS) || disconnected || token==null)return false;
            pb.environment().put("NOMIC_PORT",Integer.toString(port));
            pb.environment().put("NOMIC_TOKEN",token);
            return true;
        }catch(SecurityException denied){return false;}
    }
    public void onServiceConnected(ComponentName name,IBinder binder){
        if(closed || disconnected || !trusted(app)){ready.countDown();return;}
        try(ParcelFileDescriptor file=ParcelFileDescriptor.open(new File(app.getFilesDir(),"eg2-q4.gguf"),ParcelFileDescriptor.MODE_READ_ONLY)){
            Message request=Message.obtain(null,1);
            request.getData().putParcelable("weights",file);
            request.replyTo=new Messenger(new Handler(Looper.getMainLooper(),reply->{
                if(!closed&&!disconnected && ready.getCount()!=0){
                    Bundle b=reply.getData();
                    int p=b.getInt("port");
                    String key=b.getString("token","");
                    if(p>0&&p<=65535&&key.matches("[0-9a-f]{64}")&&"embeddinggemma-2-q4".equals(b.getString("model"))){
                        port=p;token=key;
                    }
                    ready.countDown();
                }
                return true;
            }));
            new Messenger(binder).send(request);
        }catch(IOException|RemoteException|SecurityException e){ready.countDown();}
    }
    // Keep the original endpoint and weight grant. A second connection is
    // short-lived, has no Messenger traffic and is only requested by a slow POST.
    private final Handler main=new Handler(Looper.getMainLooper());
    private Wake pending;
    private long nextWake;
    void wake(){
        main.post(()->{
            long now=SystemClock.elapsedRealtime();
            if(closed||disconnected||pending!=null||now<nextWake)return;
            nextWake=now+400;
            Wake request=new Wake();
            pending=request;
            try{
                if(app.bindService(new Intent().setClassName(PKG,PKG+".NomicService"),request,Context.BIND_AUTO_CREATE)){
                    main.postDelayed(request,1500);
                    return;
                }
            }catch(SecurityException ignored){}
            request.run();
        });
    }
    private final class Wake implements ServiceConnection,Runnable {
        public void onServiceConnected(ComponentName name,IBinder binder){run();}
        public void onServiceDisconnected(ComponentName name){run();}
        public void onNullBinding(ComponentName name){run();}
        public void onBindingDied(ComponentName name){run();}
        public void run(){
            if(pending!=this)return;
            pending=null;
            main.removeCallbacks(this);
            try{app.unbindService(this);}catch(IllegalArgumentException ignored){}
        }
    }
    public void onServiceDisconnected(ComponentName name){
        disconnected=true;
        ready.countDown();
        if(!closed&&token!=null)lost.run();
    }
    public void onBindingDied(ComponentName name){onServiceDisconnected(name);}
    public void onNullBinding(ComponentName name){onServiceDisconnected(name);}
    boolean lost(){return disconnected;}
    public void close(){
        closed=true;
        main.post(()->{if(pending!=null)pending.run();});
        if(bound)try{app.unbindService(this);}catch(IllegalArgumentException ignored){}
    }
}
