package org.localmemory.shell;

import android.content.Context;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.io.*;
import java.util.Locale;
import org.json.*;

/** Draw the last minute from the private supervisor socket. No sampling on the UI thread. */
public final class ResourcesPanel extends LinearLayout {
    private final Theme palette;
    private final TextView scope;
    private final Series cpu,ram;
    private final String socket;
    private boolean reading;

    public ResourcesPanel(Context context) {
        super(context);
        palette=new Theme(context);
        setOrientation(VERTICAL);
        socket=new File(context.getFilesDir(),"resources.sock").getAbsolutePath();
        setPadding(dp(16),dp(15),dp(16),dp(15));
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(palette.card);
        bg.setCornerRadius(dp(15));
        setBackground(bg);
        TextView heading=text("Resources   ·   Last minute",17,palette.ink);
        heading.setTypeface(Typeface.DEFAULT_BOLD);
        addView(heading);
        LinearLayout charts=new LinearLayout(context);
        cpu=new Series("CPU",palette.teal);
        ram=new Series("RAM",palette.blue);
        charts.addView(cpu,new LayoutParams(0,-2,1));
        LayoutParams right=new LayoutParams(0,-2,1);
        right.leftMargin=dp(16);
        charts.addView(ram,right);
        addView(charts);
        scope=text("Start the service to see CPU and memory use.",13,palette.muted);
        scope.setPadding(0,dp(9),0,0);
        addView(scope);
    }
    private int dp(int n){return Math.round(n*getResources().getDisplayMetrics().density);}
    private TextView text(String title,int size,int color){
        TextView v=new TextView(getContext());
        v.setText(title);v.setTextSize(size);v.setTextColor(color);
        return v;
    }

    private final Runnable tick=()->refresh();

    @Override protected void onWindowVisibilityChanged(int visibility){
        super.onWindowVisibilityChanged(visibility);
        removeCallbacks(tick);
        if(visibility==VISIBLE) post(tick);
    }
    @Override protected void onDetachedFromWindow(){
        removeCallbacks(tick);
        super.onDetachedFromWindow();
    }
    private void refresh(){
        if(reading||!isAttachedToWindow()||getWindowVisibility()!=VISIBLE)return;
        if(!Engine.active){
            show(null);postDelayed(tick,1200);return;
        }
        reading=true;
        new Thread(()->{
            JSONObject response=null;
            try(LocalSocket client=new LocalSocket()){
                client.connect(new LocalSocketAddress(socket,LocalSocketAddress.Namespace.FILESYSTEM));
                client.setSoTimeout(4500);
                if(client.getPeerCredentials().getUid()==android.os.Process.myUid()){
                    String line=new BufferedReader(new InputStreamReader(client.getInputStream(),"UTF-8")).readLine();
                    if(line!=null)response=new JSONObject(line);
                }
            }catch(IOException|JSONException ignored){ /* Starting, stopping, or no counters. */ }
            final JSONObject result=response;
            new android.os.Handler(android.os.Looper.getMainLooper()).post(()->{
                reading=false;
                if(!isAttachedToWindow()||getWindowVisibility()!=VISIBLE)return;
                show(Engine.active?result:null);
                postDelayed(tick,result==null?1500:250);
            });
        },"resource-reader").start();
    }
    private void show(JSONObject result){
        JSONArray rows=result==null?null:result.optJSONArray("samples");
        cpu.drawRows(rows,1);
        ram.drawRows(rows,2);
        if(!Engine.active)scope.setText("Start the service to see CPU and memory use.");
        else if(result==null)scope.setText("Waiting for service counters…");
        else if(rows==null||rows.length()==0)scope.setText("Process counters unavailable.");
        else scope.setText((result.optBoolean("loaded")?"Model loaded.":"Model unloaded. Wakes on demand.")+
            (result.optBoolean("app")?"":" App UI excluded.")+
            " 100% CPU equals one core. RAM sums RSS and can count shared pages twice.");
    }

    private final class Series extends LinearLayout {
        final Graph graph;
        final TextView value,scale;
        Series(String title,int color){
            super(ResourcesPanel.this.getContext());
            setOrientation(VERTICAL);
            setPadding(0,dp(12),0,0);
            TextView label=text(title,13,color);label.setTypeface(Typeface.DEFAULT_BOLD);
            addView(label);
            value=text("–",19,palette.ink);value.setTypeface(Typeface.DEFAULT_BOLD);
            addView(value);
            graph=new Graph(color);
            addView(graph,new LayoutParams(-1,dp(66)));
            scale=text("",12,palette.muted);
            addView(scale);
        }
        void drawRows(JSONArray rows,int index){
            int n=rows==null?0:rows.length();
            float[] times=new float[n],values=new float[n];
            float max=0;
            for(int i=0;i<n;i++){
                JSONArray row=rows.optJSONArray(i);
                if(row==null)return;
                times[i]=(float)row.optDouble(0);
                values[i]=(float)row.optDouble(index)/(index==1?1:1024);
                if(Float.isFinite(values[i]))max=Math.max(max,values[i]);
            }
            float step=index==1?10:32;
            float top=step*Math.max(1,(float)Math.ceil(max/step));
            String unit=index==1?"%":" MiB";
            value.setText(n==0||!Float.isFinite(values[n-1])?"–":String.format(Locale.US,"%.1f",values[n-1])+unit);
            scale.setText(n==0?"":"0 – "+(int)top+unit);
            graph.times=times;graph.values=values;graph.top=top;
            graph.invalidate();
        }
    }

    private final class Graph extends View {
        final int color;
        final Paint pen=new Paint(Paint.ANTI_ALIAS_FLAG);
        float[] times=new float[0],values=new float[0];
        float top=1;
        Graph(int color){super(ResourcesPanel.this.getContext());this.color=color;}
        @Override protected void onDraw(Canvas c){
            float bottom=getHeight()-dp(6),height=bottom-dp(6),width=getWidth()-dp(8);
            pen.setColor(palette.line);pen.setStrokeWidth(dp(1));
            for(int i=0;i<=2;i++) c.drawLine(0,bottom-i*height/2,getWidth(),bottom-i*height/2,pen);
            pen.setStrokeWidth(dp(2));pen.setStrokeCap(Paint.Cap.ROUND);
            float lastX=0,lastY=0;
            boolean join=false;
            for(int i=0;i<times.length;i++){
                if(!Float.isFinite(values[i])){join=false;continue;}
                float x=dp(4)+width*(1-(times[times.length-1]-times[i])/60000f);
                float y=bottom-height*values[i]/top;
                if(join&&times[i]-times[i-1]<5000){
                    Path area=new Path();
                    area.moveTo(lastX,bottom);area.lineTo(lastX,lastY);area.lineTo(x,y);area.lineTo(x,bottom);area.close();
                    pen.setColor((color&0xffffff)|0x20000000);
                    c.drawPath(area,pen);
                    pen.setColor(color);
                    c.drawLine(lastX,lastY,x,y,pen);
                }
                if(i==times.length-1){pen.setColor(color);c.drawCircle(x,y,dp(3),pen);}
                lastX=x;lastY=y;join=true;
            }
        }
    }
}
