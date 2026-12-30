package org.localmemory.shell;

import android.app.AlertDialog;
import android.app.Dialog;
import android.content.Context;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;

/** One signed, offline page. Only native code can read or attach the local API key. */
public final class GraphPanel extends LinearLayout {
    private static final String PAGE="https://appassets.androidplatform.net/graph.html";
    private String selected;
    private volatile int generation;
    private Dialog dialog;
    private final Theme palette;

    public GraphPanel(Context c){
        super(c);
        palette=new Theme(c);
        Button b=new Button(c);
        b.setText("Explore memory graph");b.setAllCaps(false);b.setTextSize(16);
        b.setTextColor(palette.ink);b.setMinHeight(dp(50));
        GradientDrawable bg=new GradientDrawable();bg.setColor(palette.secondary);bg.setCornerRadius(dp(15));
        b.setBackground(bg);b.setOnClickListener(v->open(selected));
        addView(b,-1,-2);
    }
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private void notice(String t){Toast.makeText(getContext(),t,Toast.LENGTH_SHORT).show();}
    @Override protected void onDetachedFromWindow(){
        if(dialog!=null)dialog.dismiss();
        super.onDetachedFromWindow();
    }
    private void open(String wanted){
        // Only what the running service lets the local key read.
        FolderList list=IndexScopes.running();
        if(!ready()||list==null){notice("Start mem0ri4n and wait until it is ready.");return;}
        List<String> readable=new ArrayList<>();
        for(FolderList.Folder f:list.folders)if(f.local)readable.add(f.scope);
        readable.add(list.assistant);
        final String[] scopes=readable.toArray(new String[0]);
        final int index=Math.max(0,readable.indexOf(wanted));
        final String scope=scopes[index];
        Context c=getContext();
        byte[] html;
        try(InputStream asset=c.getAssets().open("graph.html")){
            ByteArrayOutputStream data=new ByteArrayOutputStream();
            byte[] buf=new byte[8192];
            for(int n;(n=asset.read(buf))!=-1;)data.write(buf,0,n);
            // The console CSS and canvas both read data-theme. Set it before
            // first paint, leaving the CSP-hashed script byte-for-byte intact.
            String page=data.toString("UTF-8");
            String tag="<html data-theme=\""+(palette.dark?"dark":"light")+"\">";
            html=page.replace("<!doctype html>","<!doctype html>"+tag).getBytes(StandardCharsets.UTF_8);
        }catch(IOException e){notice("Graph asset unavailable.");return;}
        final WebView web;
        try{web=new WebView(c);}catch(RuntimeException e){notice("Android WebView unavailable.");return;}
        web.setBackgroundColor(palette.canvas);
        web.setForceDarkAllowed(false);
        // A scope switch creates a fresh page. The old page and every request
        // still in flight stay pinned to their original scope.
        selected=scope;
        int id=++generation;
        WebSettings settings=web.getSettings();
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccess(false);
        settings.setAllowFileAccessFromFileURLs(false);
        settings.setAllowUniversalAccessFromFileURLs(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        settings.setDomStorageEnabled(false);
        settings.setJavaScriptEnabled(true);
        web.setWebViewClient(new WebViewClient(){
            @Override public boolean shouldOverrideUrlLoading(WebView w,WebResourceRequest r){return true;}
            @Override public WebResourceResponse shouldInterceptRequest(WebView w,WebResourceRequest r){
                Uri u=r.getUrl();
                // Serve exactly one bundled page. Never let a document request
                // reach the authenticated API transport or the network.
                if(id==generation && r.isForMainFrame() && "GET".equals(r.getMethod()) && PAGE.equals(u.toString()))
                    return new WebResourceResponse("text/html","UTF-8",200,"OK",
                        Collections.singletonMap("Cache-Control","no-store"),new ByteArrayInputStream(html));
                String route=u.getEncodedPath();
                if(id!=generation || r.isForMainFrame() || !"GET".equals(r.getMethod()) ||
                   !"https".equals(u.getScheme()) || !"appassets.androidplatform.net".equals(u.getEncodedAuthority()) ||
                   route==null || !route.matches("/console/api/(overview|tag|memory|file|search)"))
                    return response(403,new byte[0]);
                try{
                    String query=u.getEncodedQuery();
                    if(query==null || query.length()>8192 || !query.matches("[A-Za-z0-9._~+%&=*-]*") ||
                        u.getQueryParameterNames().contains("scopes") ||
                        u.getQueryParameters("scope").size()>1 ||
                        (u.getQueryParameter("scope")!=null && !scope.equals(u.getQueryParameter("scope"))))
                        return response(403,new byte[0]);
                    String path=route.substring("/console/api/".length())+"?scopes="+scope+"&"+query;
                    return response(200,read(path,id));
                }catch(Exception e){return response(ready()?502:503,new byte[0]);}
            }
        });
        Dialog opened=new Dialog(c,palette.style()){
            @Override public void onBackPressed(){
                web.evaluateJavascript("typeof graphBack==='function' && graphBack()",v->{
                    if(!"true".equals(v) && generation==id)dismiss();
                });
            }
        };
        dialog=opened;
        LinearLayout root=new LinearLayout(c);root.setOrientation(VERTICAL);
        LinearLayout bar=new LinearLayout(c);bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16),0,dp(6),0);bar.setBackgroundColor(palette.banner);
        Button scopeButton=new Button(c);
        scopeButton.setAllCaps(false);scopeButton.setTextSize(17);
        scopeButton.setText("Scope · "+scope+"  ▾");
        scopeButton.setTextColor(Color.WHITE);scopeButton.setTypeface(Typeface.DEFAULT_BOLD);
        scopeButton.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        scopeButton.setBackgroundColor(Color.TRANSPARENT);
        scopeButton.setOnClickListener(v->new AlertDialog.Builder(c).setTitle("Graph scope")
            .setSingleChoiceItems(scopes,index,(picker,next)->{
                picker.dismiss();
                if(next!=index && generation==id){opened.dismiss();open(scopes[next]);}
            }).setNegativeButton("Cancel",null).show());
        bar.addView(scopeButton,new LayoutParams(0,-1,1));
        Button close=new Button(c);close.setText("Close");close.setAllCaps(false);close.setTextColor(Color.WHITE);
        close.setBackgroundColor(Color.TRANSPARENT);close.setOnClickListener(v->opened.dismiss());
        bar.addView(close,-2,-1);root.addView(bar,-1,dp(54));root.addView(web,new LayoutParams(-1,0,1));
        opened.setContentView(root);
        opened.setOnDismissListener(d->{
            if(dialog==opened){generation++;dialog=null;}
            root.removeView(web);web.stopLoading();web.destroy();
        });
        opened.show();
        Window win=opened.getWindow();
        win.setLayout(-1,-1);palette.window(win);win.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE);
        web.loadUrl(PAGE);
    }

    private static WebResourceResponse response(int status,byte[] body){
        return new WebResourceResponse("application/json","UTF-8",status,status==200?"OK":"Unavailable",
            Collections.singletonMap("Cache-Control","no-store"),new ByteArrayInputStream(body));
    }
    private static boolean ready(){
        String s=Engine.status;
        return Engine.active && s.startsWith("Ready on ") && s.endsWith(" at http://127.0.0.1:17301/mcp");
    }
    private static class Problem extends IOException { Problem(String text){ super(text); } }

    // One fixed loopback connection. No proxy, redirects, cookies or web content.
    private byte[] read(String path,int id) throws Exception {
        String offline="Start mem0ri4n and wait until it is ready.";
        if(!ready() || id!=generation) throw new Problem(offline);
        File file=new File(getContext().getFilesDir(),"home.key");
        if(!file.isFile()) throw new Problem("Local key unavailable.");
        String key=new String(Files.readAllBytes(file.toPath()),StandardCharsets.US_ASCII).trim();
        if(!key.matches("[0-9A-Fa-f]{64}")) throw new Problem("Invalid Local key.");
        try(Socket s=new Socket(Proxy.NO_PROXY)){
            s.connect(new InetSocketAddress(InetAddress.getByAddress(new byte[]{127,0,0,1}),17301),1500);
            s.setSoTimeout(8000);
            if(!ready() || id!=generation) throw new Problem(offline);
            s.getOutputStream().write(("GET /console/api/"+path+" HTTP/1.1\r\nHost: 127.0.0.1:17301\r\n"+
                "x-api-key: "+key+"\r\nAccept: application/json\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
            InputStream in=new BufferedInputStream(s.getInputStream());
            StringBuilder headers=new StringBuilder();
            while(headers.length()<16384){
                int c=in.read(); if(c<0) throw new EOFException();
                headers.append((char)c);
                int n=headers.length();
                if(c=='\n' && n>=4 && headers.substring(n-4).equals("\r\n\r\n")) break;
            }
            String[] lines=headers.toString().split("\r\n");
            int code=Integer.parseInt(lines[0].split(" ")[1]);
            if(code==401 || code==403) throw new Problem("The server rejected local access.");
            if(code==404) throw new Problem("This tag is no longer available.");
            if(code!=200) throw new Problem("Graph request failed (HTTP "+code+").");
            int size=-1;
            for(String line:lines) if(line.regionMatches(true,0,"Content-Length:",0,15))
                size=Integer.parseInt(line.substring(15).trim());
            if(size<1 || size>2097152) throw new Problem("Invalid graph response size.");
            byte[] data=new byte[size]; new DataInputStream(in).readFully(data);
            return data;
        }
    }

}
