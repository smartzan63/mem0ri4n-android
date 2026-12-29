package org.localmemory.shell;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.view.Window;
import android.widget.Button;

/** One palette for every surface. Changing it recreates the activity and all its panels. */
final class Theme {
    private static final String[] MODES={"System","Light","Dark"};
    private final int mode;
    final boolean dark;
    final int ink, muted, accent, onAccent, secondary, canvas, card, line, teal, blue, banner;

    Theme(Context context) {
        int selected=context.getSharedPreferences("prefs",0).getInt("appearance",0);
        mode=selected>=0 && selected<MODES.length ? selected : 0;
        int system=context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK;
        dark=mode==2 || (mode==0 && system==Configuration.UI_MODE_NIGHT_YES);
        canvas=dark?0xff0f1722:0xfff4f7fa;
        card=dark?0xff192638:Color.WHITE;
        ink=dark?0xfff3f6fc:0xff162a42;
        muted=dark?0xffb7c8da:0xff485c71;
        line=dark?0xff415269:0xffc7d4e0;
        secondary=dark?0xff293c53:0xffe3ebf2;
        teal=dark?0xff6ce0cc:0xff006b5d;
        blue=dark?0xffb2c4ff:0xff3954ab;
        accent=Engine.memory(context)?teal:blue;
        onAccent=dark?canvas:Color.WHITE;
        banner=dark?0xff22364e:0xff162a42;
    }

    int style(){
        return dark?android.R.style.Theme_Material_NoActionBar:android.R.style.Theme_Material_Light_NoActionBar;
    }

    void window(Window window){
        window.setBackgroundDrawable(new ColorDrawable(canvas));
        window.setStatusBarColor(banner);
        window.setNavigationBarColor(banner);
        window.getDecorView().setForceDarkAllowed(false);
    }

    Button selector(Activity activity){
        float density=activity.getResources().getDisplayMetrics().density;
        Button button=new Button(activity);
        button.setAllCaps(false);
        button.setText("Theme · "+MODES[mode]);
        button.setContentDescription("Choose theme. Current theme: "+MODES[mode]);
        button.setTextSize(14);
        button.setTextColor(ink);
        button.setMinHeight(Math.round(48*density));
        GradientDrawable bg=new GradientDrawable();
        bg.setColor(secondary);
        bg.setCornerRadius(15*density);
        button.setBackground(bg);
        button.setOnClickListener(v->new AlertDialog.Builder(activity)
            .setTitle("Theme")
            .setSingleChoiceItems(MODES,mode,(dialog,index)->{
                dialog.dismiss();
                if(index==mode)return;
                activity.getSharedPreferences("prefs",0).edit().putInt("appearance",index).apply();
                activity.recreate();
            }).setNegativeButton("Cancel",null).show());
        return button;
    }
}
