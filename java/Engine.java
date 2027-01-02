package org.localmemory.shell;

import android.app.*;
import android.content.*;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.Messenger;
import android.os.RemoteException;
import java.nio.file.Files;
import java.io.*;
import java.security.MessageDigest;
import java.util.concurrent.TimeUnit;

public final class Engine extends Service {
    static volatile String status = "Stopped";
    static volatile boolean active, settingsAction;
    private volatile Process child;
    private volatile boolean stopping, restarting;
    private static final String CHANNEL = "runtime";
    static final String PAIRED_CHANNEL = "paired_memory";
    private static volatile boolean promotionDenied;
    static void createPairedChannel(Context context){
        NotificationChannel channel=new NotificationChannel(PAIRED_CHANNEL,
            "Memory linked to a client",NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Status while the paired client keeps the memory server running.");
        context.getSystemService(NotificationManager.class).createNotificationChannel(channel);
    }
    private final Handler main=new Handler(Looper.getMainLooper());
    private Messenger client;
    private boolean manual, destroyed, ready;
    private static volatile boolean temporaryMemory;
    private int failures;
    private long readySince;
    private Runnable retry;
    static boolean temporaryMemory(){return temporaryMemory&&active;}
    static long recoveryDelay(int failures){
        return Math.min(300_000L,1500L << Math.min(failures,8));
    }
    private volatile boolean boundOnly;

    static volatile String checked;
    private boolean checking;
    static String displayStatus(){
        if(temporaryMemory()&&promotionDenied)
            return status+" · Background start blocked. Tap Keep running to start independently.";
        return status;
    }

    static boolean memory(Context c) { return c.getPackageName().endsWith(".mem0ri4n"); }
    private synchronized void update(String text) {
        status = text;
        if(destroyed||stopping||(boundOnly&&promotionDenied))return;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if(boundOnly)createPairedChannel(this);
        else nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Service status", NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, Main.class), PendingIntent.FLAG_IMMUTABLE);
        PendingIntent stop = PendingIntent.getService(this, 1, new Intent(this, Engine.class).setAction("stop"), PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b=new Notification.Builder(this,boundOnly?PAIRED_CHANNEL:CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync).setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentTitle(getApplicationInfo().loadLabel(getPackageManager())).setContentText(displayStatus())
            .setContentIntent(open);
        Notification notification=b.addAction(0,"Stop",stop).build();
        try{
            // Foreground priority does not change who owns this service's lifetime.
            startForeground(1,notification);
            promotionDenied=false;
        }catch(IllegalStateException denied){
            if(!boundOnly)throw denied;
            promotionDenied=true;
            android.util.Log.w("MemoryEngine","Paired foreground denied: "+denied.getClass().getSimpleName());
        }
    }
    public int onStartCommand(Intent intent, int flags, int id) {
        // Only a manual memory run returns START_STICKY. Android may recreate it without an intent.
        String mode = intent==null?"run":intent.getAction();
        if ("stop".equals(mode)) {
            manual=false;
            if (active) stopEngine(); else stopSelf();
        } else if ("run".equals(mode)&&active&&boundOnly&&!stopping) {
            manual=true;
            temporaryMemory=boundOnly=false;
            update(status);
        } else if ("restart".equals(mode)) {
            if(active&&!settingsAction&&!stopping)restart();
            else if(!active)stopSelf();
        } else if (Transfer.busy() && !active) {
            stopSelf();
        } else if (!active && ("run".equals(mode) || "check".equals(mode))) {
            manual=true;
            failures=0;
            launch(mode);
        }
        return manual&&!settingsAction&&!stopping ? START_STICKY : START_NOT_STICKY;
    }
    /** New process, same service: the paired client stays bound and sees STARTING, then READY. */
    private void restart(){
        failures=0;
        if(retry!=null){
            main.removeCallbacks(retry);
            retry.run();
            return;
        }
        restarting=true;
        ready=false;
        signal(MemoryLink.STARTING);
        update("Restarting…");
        Process p=child;
        if(p!=null)new Thread(()->shutdown(p)).start();
    }
    private void launch(String mode){
        settingsAction=!"run".equals(mode);
        active=true;
        stopping=false;
        ready=false;
        readySince=0;
        boundOnly=!manual;
        promotionDenied=false;
        temporaryMemory=boundOnly;
        checking="check".equals(mode);checked=null;
        update(checking?"Running checks…":"Starting…");
        new Thread(()->supervise(mode)).start();
    }
    private void prepareModel() throws Exception {
        File model = new File(getFilesDir(),"eg2-q4.gguf");
        if (model.length() == 175673856L) return;
        File tmp = new File(getFilesDir(),"model.part");
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        try (InputStream in = getAssets().open(model.getName()); FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[131072];
            for (int n; (n = in.read(buf)) != -1;) {
                sha.update(buf,0,n);
                out.write(buf,0,n);
            }
            out.getFD().sync();
        }
        String digest = String.format("%064x",new java.math.BigInteger(1,sha.digest()));
        if (!digest.equals("ea905fd08e8061db77a0031cbb5096d459d7cfd2bdd0ad2ba66e483f16719493") || !tmp.renameTo(model))
            throw new IOException("Model preparation failed");
    }
    private void supervise(String mode) {
        String result = "Stopped";
        SharedNomic shared = null;
        FolderList folders;
        HomeIndex index = null;
        boolean profileError = false;
        try {
            if(stopping)return;
            prepareModel();
            String lib = getApplicationInfo().nativeLibraryDir;
            File data = getFilesDir();
            ProcessBuilder pb = new ProcessBuilder(lib+"/libengine.so",lib,data.getAbsolutePath(),mode);
            pb.directory(data);
            try {
                folders = IndexScopes.configure(this,pb);
            } catch (IOException invalidProfile) {
                profileError = true;
                result = invalidProfile.getMessage();
                return;
            }
            if(SharedNomic.enabled(this)){
                shared=new SharedNomic(this,()->{
                    Process running=child;
                    if(running!=null)try{running.getOutputStream().close();}catch(IOException ignored){}
                });
                if(!shared.connect(pb)){
                    shared.close();
                    shared=null;
                    update("Nano Server unavailable · using standalone Nomic");
                }
            }
            pb.environment().put("HOME",data.getAbsolutePath());
            pb.environment().put("TMPDIR",getCacheDir().getAbsolutePath());
            pb.redirectError(ProcessBuilder.Redirect.to(new File("/dev/null")));
            child = pb.start();
            if (stopping || restarting || (shared!=null && shared.lost())) child.getOutputStream().close();
            String last = "";
            try (BufferedReader in = new BufferedReader(new InputStreamReader(child.getInputStream()))) {
                for (String line; (line=in.readLine())!=null;) {
                    if(shared!=null&&"NOMIC_WAKE".equals(line)){
                        if(!stopping)shared.wake();
                        continue;
                    }
                    if (!stopping && !restarting && !line.trim().isEmpty()) {
                        last = line;
                        update(last);
                        if(mode.equals("run") && index==null && last.startsWith("Ready on ")){
                            IndexScopes.started(this,folders);
                            main.post(()->{if(!stopping&&!restarting&&!destroyed){ready=true;readySince=android.os.SystemClock.elapsedRealtime();signal(MemoryLink.READY);}});
                            try{index=new HomeIndex(this);}
                            catch(Exception e){HomeIndex.status="Folder reader unavailable · "+e.getClass().getSimpleName();}
                        }
                    }
                }
            }
            int rc = child.waitFor();
            result = rc == 0 ? (last.isEmpty() ? "Finished" : last) :
                "Exit " + rc + (last.isEmpty() ? "" : " · "+last);
        } catch (Exception e) {
            result = "Startup failed · "+e.getClass().getSimpleName();
        } finally {
            Process p = child;
            if (p != null && p.isAlive()) shutdown(p);
            child = null;
            IndexScopes.stopped();
            if(shared!=null)shared.close();
            if (index != null) try {index.close();} catch (IOException ignored) {}
            final String end = result;
            final boolean retryAllowed = !profileError && "run".equals(mode);
            main.post(() -> {
                ready=false;
                boolean again=restarting;
                restarting=false;
                if(again&&retryAllowed&&!destroyed&&!stopping&&(manual||client!=null)){
                    launch("run");
                    return;
                }
                if(retryAllowed&&!destroyed&&!stopping&&(manual||client!=null)){
                    if(readySince>0&&android.os.SystemClock.elapsedRealtime()-readySince>=60_000)failures=0;
                    long delay=recoveryDelay(failures++);
                    signal(MemoryLink.STARTING);
                    update("Memory retry in "+((delay+999)/1000)+"s · "+end);
                    retry=()->{
                        retry=null;
                        if(!destroyed&&!stopping&&(manual||client!=null))launch("run");
                        else finishEngine(end);
                    };
                    main.postDelayed(retry,delay);
                    return;
                }
                finishEngine(end);
            });
        }
    }
    private void finishEngine(String end){
        signal(MemoryLink.OFFLINE);
        // The check ends by stopping the service. Its result is news, not the state.
        if(checking&&!stopping)checked=end;
        status = stopping||checking ? "Stopped" : end;
        checking=false;
        temporaryMemory=false;
        active = false;
        if(!destroyed){
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
        }
        manual=false;
    }
    private void shutdown(Process p) {
        try {
            p.getOutputStream().close();
            if (!p.waitFor(8,TimeUnit.SECONDS)) p.destroy();
        } catch (Exception e) { p.destroy(); }
    }
    private void stopEngine() {
        stopping = true;
        signal(MemoryLink.OFFLINE);
        status = "Stopping…";
        if(retry!=null){
            main.removeCallbacks(retry);
            retry=null;
            finishEngine("Stopped");
            return;
        }
        Process p = child;
        if (p != null) new Thread(() -> shutdown(p)).start();
    }
    public void onDestroy() {
        destroyed=true;
        if(active&&!stopping)stopEngine();
        super.onDestroy();
    }
    private void signal(int state){
        if(client==null)return;
        try{client.send(Message.obtain(null,state));}
        catch(RemoteException disconnected){client=null;}
    }
    public IBinder onBind(Intent intent) {
        return new Messenger(new Handler(Looper.getMainLooper(),this::connect)).getBinder();
    }
    private boolean connect(Message msg){
        if(destroyed||msg.what!=MemoryLink.CONNECT||msg.replyTo==null||
           !MemoryDeployment.PEER.equals(getPackageManager().getNameForUid(msg.sendingUid)))return true;
        boolean paired=false;
        try{
            byte[] key=Files.readAllBytes(new File(getFilesDir(),"claw.key").toPath());
            paired=MessageDigest.isEqual(MemoryLink.digest(key),msg.getData().getByteArray("proof"));
        }catch(Exception unavailable){ /* Never generate or change a key on bind. */ }
        if(!paired||(Transfer.busy()&&!active)||stopping){
            try{msg.replyTo.send(Message.obtain(null,MemoryLink.OFFLINE));}catch(RemoteException ignored){}
            return true;
        }
        client=msg.replyTo;
        if(!active){failures=0;launch("run");}
        signal(ready?MemoryLink.READY:MemoryLink.STARTING);
        return true;
    }
    public boolean onUnbind(Intent intent){
        client=null;
        if(!manual&&active)stopEngine();
        return false;
    }
}
