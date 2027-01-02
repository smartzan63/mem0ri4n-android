package org.localmemory.shell;

import android.app.Activity;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.accessibility.AccessibilityManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** A short message over the bottom of the screen in the app's palette. A new one replaces the old. */
final class Notice {
    private static final String TAG="notice";
    private static String held;
    private static Runnable heldClosed;

    /** A message that stays has a Close button, so a failure is not missed. */
    static void show(Activity a,String text,boolean stay,int bottom,Runnable closed){
        if(a.isFinishing()||a.isDestroyed())return;
        ViewGroup root=a.findViewById(android.R.id.content);
        if(a.hasWindowFocus()){show(root,new Theme(a),text,stay,bottom,closed);return;}
        // A dialog that is closing gives the focus back in a moment. One that stays open would hide the bar.
        root.postDelayed(()->{
            if(a.isFinishing()||a.isDestroyed())return;
            if(a.hasWindowFocus()){show(root,new Theme(a),text,stay,bottom,closed);return;}
            Toast.makeText(a.getApplicationContext(),text,Toast.LENGTH_LONG).show();
            if(stay){held=text;heldClosed=closed;}
        },300);
    }
    static boolean visible(Activity a){
        return held!=null||a.findViewById(android.R.id.content).findViewWithTag(TAG)!=null;
    }
    /** Shows a failure that arrived while a dialog or another app was in front. */
    static void resume(Activity a,int bottom){
        if(held==null)return;
        String text=held;Runnable closed=heldClosed;held=null;heldClosed=null;
        show(a,text,true,bottom,closed);
    }
    private static void show(ViewGroup root,Theme palette,String text,boolean stay,int bottom,Runnable closed){
        Context c=root.getContext();
        View old=root.findViewWithTag(TAG);if(old!=null)root.removeView(old);
        float dp=c.getResources().getDisplayMetrics().density;
        int gap=Math.round(16*dp);
        LinearLayout bar=new LinearLayout(c);
        bar.setTag(TAG);bar.setGravity(Gravity.CENTER_VERTICAL);bar.setClickable(true);
        bar.setPadding(gap,0,Math.round(6*dp),0);bar.setMinimumHeight(Math.round(56*dp));bar.setElevation(8*dp);
        GradientDrawable surface=new GradientDrawable();
        surface.setColor(palette.card);surface.setCornerRadius(15*dp);surface.setStroke(Math.max(1,Math.round(dp)),palette.accent);
        bar.setBackground(surface);
        TextView message=new TextView(c);
        message.setText(text);message.setTextSize(15);message.setTextColor(palette.ink);
        message.setPadding(0,Math.round(12*dp),Math.round(10*dp),Math.round(12*dp));
        message.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        bar.addView(message,new LinearLayout.LayoutParams(0,-2,1));
        if(stay){
            Button close=new Button(c,null,android.R.attr.borderlessButtonStyle);
            close.setText("Close");close.setAllCaps(false);close.setTextSize(15);close.setTextColor(palette.accent);
            close.setMinHeight(Math.round(48*dp));close.setOnClickListener(v->{root.removeView(bar);if(closed!=null)closed.run();});
            bar.addView(close,-2,-2);
        }
        FrameLayout.LayoutParams place=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);
        WindowInsets insets=root.getRootWindowInsets();
        int covered=0;
        if(insets!=null){
            int[] at=new int[2];root.getLocationInWindow(at);
            int free=root.getRootView().getHeight()-at[1]-root.getHeight();
            covered=Math.max(0,insets.getSystemWindowInsetBottom()-Math.max(0,free));
        }
        place.setMargins(gap,gap,gap,gap+covered+bottom);
        root.addView(bar,place);
        bar.setAlpha(0);bar.animate().alpha(1).setDuration(150);
        if(!stay)bar.postDelayed(()->root.removeView(bar),c.getSystemService(AccessibilityManager.class)
            .getRecommendedTimeoutMillis(4000,AccessibilityManager.FLAG_CONTENT_TEXT));
    }
}
