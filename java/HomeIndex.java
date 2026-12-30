package org.localmemory.shell;

import android.content.*;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.SystemClock;
import java.io.*;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.localmemory.shell.FolderList.Folder;

final class HomeIndex implements Closeable {
    private static volatile HomeIndex current;
    static volatile String status="Start mem0ri4n to index.";
    /** Scope of the folder being indexed. */
    static volatile String active;
    private static final Map<String,String> messages=new ConcurrentHashMap<>();
    static volatile long since;
    static volatile int percent=-1;
    private final Context app;
    private final FolderReader reader;
    private final LinkedHashSet<String> pending=new LinkedHashSet<>();
    private ServerSocket refresh;
    private boolean closed;

    static boolean ready(){return current!=null && Engine.active && Engine.status.startsWith("Ready on ");}
    static void request(String scope,String action){
        HomeIndex h=current;
        if(h!=null)h.begin(scope,action);
    }
    static void automatic(String scope,boolean on){
        HomeIndex h=current;
        if(h!=null)h.configure(scope,on);
    }
    static String message(String scope){return messages.getOrDefault(scope,"");}
    static void clear(String scope){messages.remove(scope);}
    private static void say(String scope,String text){messages.put(scope,text);}
    static String id(String tree){
        try{
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(tree.getBytes(StandardCharsets.UTF_8));
            return String.format("%064x",new java.math.BigInteger(1,digest)).substring(0,20);
        }catch(java.security.NoSuchAlgorithmException e){throw new AssertionError(e);}
    }

    HomeIndex(Context context)throws IOException{
        app=context.getApplicationContext();
        reader=new FolderReader(app);
        status="Ready to check the selected folder.";
        messages.clear();
        current=this;
        for(Folder f:folders())if(f.auto&&f.tree!=null)configure(f.scope,true);
    }
    private List<Folder> folders(){
        try{return IndexScopes.list(app).folders;}catch(IOException e){return Collections.emptyList();}
    }
    private Folder find(String scope){
        for(Folder f:folders())if(f.scope.equals(scope))return f;
        return null;
    }
    private boolean save(String scope,boolean on){
        try{
            IndexScopes.change(app,list->{
                Folder f=list.find(scope);
                if(f!=null)f.auto=on;
            });
            return true;
        }catch(IOException e){say(scope,"Setting not saved.");return false;}
    }
    private synchronized void configure(String scope,boolean on){
        if(closed)return;
        if(on && refresh==null){
            try{
                ServerSocket server=RefreshReceiver.open();
                refresh=server;
                new Thread(()->receive(server),"folder-refresh").start();
            }catch(IOException e){
                save(scope,false);
                say(scope,"Automatic refresh unavailable. Local port 17302 is busy.");
                return;
            }
        }
        if(!save(scope,on))return;
        if(on){begin(scope,"index");return;}
        pending.remove(scope);
        say(scope,"Automatic refresh off.");
        for(Folder f:folders())if(f.auto&&f.tree!=null)return;
        if(refresh!=null)try{refresh.close();}catch(IOException ignored){}
        refresh=null;
    }

    private void receive(ServerSocket server){
        RefreshReceiver.run(server,nonce->{
            for(Folder f:folders()){
                if(f.tree==null || !f.auto || !reader.confirm(f.tree,nonce))continue;
                synchronized(this){
                    Folder now=find(f.scope);
                    if(closed || refresh!=server || now==null || !now.auto || !f.tree.equals(now.tree))return false;
                    begin(f.scope,"index");
                    return true;
                }
            }
            return false;
        });
    }

    private synchronized void begin(String scope,String action){
        if(closed)return;
        Folder folder=find(scope);
        if(folder==null)return;
        String tree=folder.tree;
        if(tree==null){say(scope,"Choose a folder first.");return;}
        if(active!=null){
            if(action.equals("index")){
                pending.add(scope);
                if(!active.equals(scope))say(scope,"Queued");
            }
            return;
        }
        since=SystemClock.elapsedRealtime();
        percent=-1;
        active=scope;
        say(scope,"Scanning Markdown…");
        new Thread(()->{
            try(LocalSocket c=new LocalSocket()){
                c.connect(new LocalSocketAddress(new File(app.getFilesDir(),"index.sock").getAbsolutePath(),LocalSocketAddress.Namespace.FILESYSTEM));
                if(c.getPeerCredentials().getUid()!=android.os.Process.myUid())throw new IOException();
                c.getOutputStream().write((action+" "+scope+" "+id(tree)+"\n").getBytes(StandardCharsets.US_ASCII));
                BufferedReader input=new BufferedReader(new InputStreamReader(c.getInputStream(),StandardCharsets.UTF_8));
                java.util.regex.Pattern fraction=java.util.regex.Pattern.compile("(?:Indexed|Reading) (\\d+) of (\\d+).*");
                while(current==this){
                    String line=input.readLine();
                    if(line==null)throw new EOFException();
                    if(line.equals("END")||current!=this)break;
                    say(scope,line);
                    java.util.regex.Matcher m=fraction.matcher(line);
                    percent=m.matches()?100*Integer.parseInt(m.group(1))/Math.max(1,Integer.parseInt(m.group(2))):-1;
                }
            }catch(Exception e){if(current==this)say(scope,"Index unavailable · "+e.getClass().getSimpleName());}
            finally{
                synchronized(this){
                    if(current==this){
                        since=0;percent=-1;active=null;
                        if(!pending.isEmpty()){
                            String next=pending.iterator().next();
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
