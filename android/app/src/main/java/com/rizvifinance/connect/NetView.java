package com.rizvifinance.connect;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.os.Build;
import android.os.SystemClock;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;

/**
 * Full-screen dot field behind the app, same as the web page's hero: a grid of points on a slowly rolling surface,
 * seen in perspective, with faint vertical rules. A finger lifts the surface where it touches.
 * Stops drawing while scrolled off screen, and stays still if the phone has animations turned off.
 */
public class NetView extends View {
    private static final int COLS = 64, ROWS = 34;
    private static final float W = 16f, D = 11f, CAM_Y = 2.6f, CAM_Z = 8f;
    private static final int CALM = 0xAAD2FF, CREST = 0x5EE6FF, ALERT = 0xFFAFBE;

    private final float sin, cos, density;
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG), rule = new Paint();
    private final Rect seen = new Rect();
    private final long start = SystemClock.uptimeMillis();
    private final boolean animate;
    private float liftX = 0, liftZ = -2, aimX = 0, aimZ = -2;
    private boolean broken;

    public NetView(Context context, AttributeSet attrs) {
        super(context, attrs);
        float pitch = (float) Math.atan2(CAM_Y, CAM_Z);
        sin = (float) Math.sin(pitch);
        cos = (float) Math.cos(pitch);
        density = getResources().getDisplayMetrics().density;
        rule.setColor(Color.argb(18, 255, 255, 255));
        rule.setStrokeWidth(1);
        animate = Build.VERSION.SDK_INT < 26 || ValueAnimator.areAnimatorsEnabled();
    }

    /** Pink dots while the bank login needs repairing. */
    public void setBroken(boolean broken) {
        this.broken = broken;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth(), h = getHeight();
        for (int i = 1; i < 6; i++) c.drawLine(w * i / 6f, 0, w * i / 6f, h, rule);

        float t = animate ? (SystemClock.uptimeMillis() - start) / 1000f : 0;
        liftX += (aimX - liftX) * .06f;
        liftZ += (aimZ - liftZ) * .06f;
        float focal = Math.max(w, h * 1.4f) * .62f, cx = w * .5f, cy = h * .30f;

        for (int r = 0; r < ROWS; r++) {
            float z = (r / (ROWS - 1f) - .5f) * D;
            for (int col = 0; col < COLS; col++) {
                float x = (col / (COLS - 1f) - .5f) * W;
                float wave = (float) (Math.sin(x * .5 + t * .55) * Math.cos(z * .65 + t * .45) * .45 + Math.sin(x * .16 - t * .3) * .35);
                float dx = x - liftX, dz = z - liftZ;
                float bump = (float) Math.exp(-(dx * dx + dz * dz) * .3) * 1.2f;
                float dy = wave + bump - CAM_Y, dzc = z - CAM_Z;
                float depth = -dy * sin - dzc * cos;                 // distance in front of the camera
                if (depth < .5f) continue;
                float sx = cx + x * focal / depth, sy = cy - (dy * cos - dzc * sin) * focal / depth;
                if (sx < -8 || sx > w + 8 || sy < -8 || sy > h + 8) continue;
                float e = wave + bump;
                float radius = Math.max(.6f, (1.1f + e * .9f) * 7 / depth) * density * .6f;
                float a = Math.min(.9f, Math.max(.1f, .32f + e * .38f)) * Math.min(1, 9 / depth);
                int rgb = e > .9f ? CREST : broken ? ALERT : CALM;
                if (e > .9f) a = Math.min(1, a + .15f);
                dot.setColor((Math.round(a * 255) << 24) | rgb);
                c.drawCircle(sx, sy, radius, dot);
            }
        }
        if (animate && getGlobalVisibleRect(seen)) postInvalidateOnAnimation();
    }

    /** A background: never ask for height, just fill whatever the hero's content makes it. */
    @Override
    protected void onMeasure(int widthSpec, int heightSpec) {
        int h = MeasureSpec.getMode(heightSpec) == MeasureSpec.EXACTLY ? MeasureSpec.getSize(heightSpec) : 0;
        setMeasuredDimension(getDefaultSize(0, widthSpec), h);
    }

    /** The field sits behind everything, so the activity forwards every touch here to lift the surface. */
    public void track(MotionEvent e) {
        onTouchEvent(e);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_MOVE:
                aimX = (e.getX() / getWidth() * 2 - 1) * W * .4f;
                aimZ = (e.getY() / getHeight() * 2 - 1) * D * .5f;
                if (!animate) invalidate();
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                aimX = 0;
                aimZ = -2;
                if (!animate) invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }

    @Override
    protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        if (visibility == VISIBLE) invalidate();             // resume the loop after coming back on screen
    }
}
