package local.mycinema.android;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

final class CinemaUi {
    static final int BACKGROUND = Color.rgb(19, 23, 19);
    static final int SURFACE = Color.rgb(31, 41, 32);
    static final int TEXT = Color.rgb(244, 246, 239);
    static final int MUTED = Color.rgb(182, 193, 175);
    static final int ACCENT = Color.rgb(198, 230, 154);
    static final int ERROR = Color.rgb(255, 182, 164);

    private CinemaUi() { }

    static int dp(Context context, float value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }

    static GradientDrawable shape(Context context, int color, int radius) {
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(color);
        shape.setCornerRadius(dp(context, radius));
        return shape;
    }

    static void actionBackground(View view, int color, int radius) {
        view.setBackground(new RippleDrawable(ColorStateList.valueOf(0x26ffffff),
                shape(view.getContext(), color, radius), null));
    }

    static TextView text(Context context, CharSequence value, int size, int color, boolean bold) {
        TextView text = new TextView(context);
        text.setText(value);
        text.setTextSize(size);
        text.setTextColor(color);
        if (bold) text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return text;
    }

    static Button button(Context context, String label, boolean primary) {
        Button button = new Button(context);
        button.setText(label);
        button.setTextSize(14);
        button.setAllCaps(false);
        button.setTextColor(ColorStateList.valueOf(primary ? BACKGROUND : TEXT));
        button.setMinWidth(0);
        button.setMinimumWidth(0);
        button.setMinHeight(dp(context, 48));
        button.setPadding(dp(context, 14), 0, dp(context, 14), 0);
        button.setStateListAnimator(null);
        actionBackground(button, primary ? ACCENT : SURFACE, 12);
        return button;
    }
}
