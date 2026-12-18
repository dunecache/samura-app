package com.termux.app.home;

import android.content.Context;
import android.content.res.ColorStateList;
import android.graphics.drawable.Drawable;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.TextView;

import androidx.annotation.DrawableRes;
import androidx.core.content.ContextCompat;
import androidx.core.widget.TextViewCompat;

/** Single 24dp-grid icon construction and tinting so every in-app control
 *  shares the same weight, size and optical alignment. */
public final class UiIcons {

    public static final int ICON_SIZE_DP = 24;

    private UiIcons() {
    }

    public static ImageView make(Context context, @DrawableRes int drawableRes, int tintColor) {
        ImageView view = new ImageView(context);
        int size = dp(context, ICON_SIZE_DP);
        view.setLayoutParams(new ViewGroup.LayoutParams(size, size));
        view.setScaleType(ImageView.ScaleType.CENTER);
        view.setImageResource(drawableRes);
        tint(view, tintColor);
        return view;
    }

    public static void tint(ImageView view, int tintColor) {
        view.setImageTintList(ColorStateList.valueOf(tintColor));
    }

    /** Chevron points right at rest and down when expanded. */
    public static void setExpanded(ImageView chevron, boolean expanded) {
        chevron.setRotation(expanded ? 90f : 0f);
    }

    public static void attachLeading(TextView target, @DrawableRes int drawableRes,
            int tintColor, int paddingDp) {
        attachLeadingDrawable(target,
            ContextCompat.getDrawable(target.getContext(), drawableRes),
            tintColor, paddingDp);
    }

    static void attachLeadingDrawable(TextView target, Drawable drawable,
            int tintColor, int paddingDp) {
        Context context = target.getContext();
        if (drawable != null) {
            drawable = drawable.mutate();
            int size = dp(context, ICON_SIZE_DP);
            drawable.setBounds(0, 0, size, size);
        }
        target.setCompoundDrawablePadding(dp(context, paddingDp));
        TextViewCompat.setCompoundDrawablesRelative(target, drawable, null, null, null);
        TextViewCompat.setCompoundDrawableTintList(target, ColorStateList.valueOf(tintColor));
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
