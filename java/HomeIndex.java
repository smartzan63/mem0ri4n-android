package org.localmemory.shell;

import android.content.*;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import java.io.*;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashSet;

final class HomeIndex implements Closeable {
    enum Slot {
        HOME(0), FIRST(1), SECOND(2);
        final String scope, name, tree, auto;
        volatile String message="";
        Slot(int index){
            scope=IndexScopes.scopes()[index];
            name=IndexScopes.name(index);
            // Keep the installed Home URI and its auto-refresh preference intact.
            String suffix=index==0?"":"_"+scope;
            tree="tree"+suffix;
            auto="auto"+suffix;
        }
        static Slot find(String scope)throws IOException{
            for(Slot slot:values())if(slot.scope.equals(scope))return slot;
            throw new IOException("Unknown folder");
        }
    }

    private static volatile HomeIndex current;
    static volatile String status="Start mem0ri4n to index.";
    static volatile Slot active;
    static volatile long since;
    static volatile int percent=-1;
    private final Context app;
    private final SharedPreferences prefs;
    private final FolderReader reader;
    private final LinkedHashSet<Slot> pending=new LinkedHashSet<>();
    private ServerSocket refresh;
    private boolean closed;

    static boolean ready(){return current!=null && Engine.active && Engine.status.startsWith("Ready on ");}
    static void request(Slot slot,String action){
        HomeIndex h=current;
        if(h!=null)h.begin(slot,action);
    }
    static void automatic(Slot slot,boolean on){
        HomeIndex h=current;
        if(h!=null)h.configure(slot,on);
    }
    static String id(String tree){
        try{
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(tree.getBytes(StandardCharsets.UTF_8));
            return String.format("%064x",new java.math.BigInteger(1,digest)).substring(0,20);
        }catch(java.security.NoSuchAlgorithmException e){throw new AssertionError(e);}
    }

    HomeIndex(Context context)throws IOException{
        app=context.getApplicationContext();
        prefs=app.getSharedPreferences("prefs",0);
        reader=new FolderReader(app);
        status="Ready to check the selected folder.";
        for(Slot slot:Slot.values())slot.message="";
        current=this;
        for(Slot slot:Slot.values())if(enabled(slot))configure(slot,true);
    }
    private boolean enabled(Slot slot){
        return prefs.contains(slot.tree)&&prefs.getBoolean(slot.auto,false);
    }
    private synchronized void configure(Slot slot,boolean on){
        if(closed)return;
        if(on && refresh==null){
            try{
                ServerSocket server=RefreshReceiver.open();
                refresh=server;
                new Thread(()->receive(server),"folder-refresh").start();
            }catch(IOException e){
                slot.message="Automatic refresh unavailable. Local port 17302 is busy.";
                prefs.edit().putBoolean(slot.auto,false).apply();
                return;
            }
        }
        prefs.edit().putBoolean(slot.auto,on).apply();
        if(on){begin(slot,"index");return;}
        pending.remove(slot);
        slot.message="Automatic refresh off.";
        for(Slot other:Slot.values())if(enabled(other))return;
        if(refresh!=null)try{refresh.close();}catch(IOException ignored){}
        refresh=null;
    }

    private void receive(ServerSocket server){
        RefreshReceiver.run(server,nonce->{
            for(Slot slot:Slot.values()){
                String tree=prefs.getString(slot.tree,null);
                if(tree==null || !enabled(slot) || !reader.confirm(tree,nonce))continue;
                synchronized(this){
                    if(closed || refresh!=server || !enabled(slot) ||
                            !tree.equals(prefs.getString(slot.tree,null)))return false;
                    begin(slot,"index");
                    return true;
                }
            }
            return false;
        });
    }

    private synchronized void begin(Slot slot,String action){
        if(closed)return;
        String tree=prefs.getString(slot.tree,null);
        if(tree==null){slot.message="Choose a folder first.";return;}
        if(active!=null){
            if(action.equals("index")){
                pending.add(slot);
                if(active!=slot)slot.message="Queued";
            }
            return;
        }
        since=SystemClock.elapsedRealtime();
        percent=-1;
        active=slot;
        slot.message="Scanning Markdown…";
        new Thread(()->{
            try(LocalSocket c=new LocalSocket()){
                c.connect(new LocalSocketAddress(new File(app.getFilesDir(),"index.sock").getAbsolutePath(),LocalSocketAddress.Namespace.FILESYSTEM));
                if(c.getPeerCredentials().getUid()!=android.os.Process.myUid())throw new IOException();
                c.getOutputStream().write((action+" "+slot.scope+" "+id(tree)+"\n").getBytes(StandardCharsets.US_ASCII));
                BufferedReader input=new BufferedReader(new InputStreamReader(c.getInputStream(),StandardCharsets.UTF_8));
                java.util.regex.Pattern fraction=java.util.regex.Pattern.compile("(?:Indexed|Reading) (\\d+) of (\\d+).*");
                while(current==this){
                    String line=input.readLine();
                    if(line==null)throw new EOFException();
                    if(line.equals("END")||current!=this)break;
                    slot.message=line;
                    java.util.regex.Matcher m=fraction.matcher(line);
                    percent=m.matches()?100*Integer.parseInt(m.group(1))/Math.max(1,Integer.parseInt(m.group(2))):-1;
                }
            }catch(Exception e){if(current==this)slot.message="Index unavailable · "+e.getClass().getSimpleName();}
            finally{
                synchronized(this){
                    if(current==this){
                        since=0;percent=-1;active=null;
                        if(!pending.isEmpty()){
                            Slot next=pending.iterator().next();
                            pending.remove(next);
                            begin(next,"index");
                        }
                    }
                }
            }
        },"folder-index").start();
    }
    public synchronized void close()throws IOException{
        closed=true;
        if(current==this){current=null;active=null;since=0;status="Service stopped.";}
        try{if(refresh!=null)refresh.close();}finally{reader.close();}
    }
}
