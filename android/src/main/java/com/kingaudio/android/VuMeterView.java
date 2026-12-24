package com.stereoplayer.app;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.os.SystemClock;
import android.view.View;

/**
 * Vintage flagship Hi-Fi / Walkman analog dual-needle VU meter (L & R channels),
 * driven directly in real time by AudioDspEngine's stereo RMS levels.
 */
final class VuMeterView extends View {
    private static final float[] TICKS_DB = {-20f, -10f, -7f, -5f, -3f, 0f, 3f};
    private static final String[] TICK_LABELS = {"-20", "-10", "-7", "-5", "-3", "0", "+3"};

    private final UiTheme theme;
    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint strokePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF cardRect = new RectF();
    private final RectF arcRect = new RectF();

    private float needleL = 0f, needleR = 0f;
    private float peakHoldL = 0f, peakHoldR = 0f;
    private long lastFrameMs;
    private boolean active;

    VuMeterView(Context context, UiTheme theme) {
        super(context);
        this.theme = theme;
        strokePaint.setStyle(Paint.Style.STROKE);
        strokePaint.setStrokeCap(Paint.Cap.ROUND);
        textPaint.setTypeface(Typeface.MONOSPACE);
        textPaint.setTextAlign(Paint.Align.CENTER);
    }

    void setActive(boolean active) {
        if (this.active == active) return;
        this.active = active;
        if (active) {
            lastFrameMs = SystemClock.uptimeMillis();
            postInvalidateOnAnimation();
        }
    }

    @Override protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (active) postInvalidateOnAnimation();
    }

    @Override protected void onDetachedFromWindow() {
        super.onDetachedFromWindow();
        active = false;
    }

    private static float dbToFraction(float dbfs) {
        // Map -36 dBFS .. -1 dBFS onto standard VU range (-20 VU .. +3 VU -> 0.0 .. 1.0)
        float vu = dbfs + 14f; // 0 VU ≈ -14 dBFS
        float norm = (vu + 20f) / 23f;
        return Math.max(0f, Math.min(1f, norm));
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int w = getWidth();
        int h = getHeight();
        if (w <= 0 || h <= 0) return;

        long now = SystemClock.uptimeMillis();
        float dt = lastFrameMs == 0 ? 0.016f : Math.min(0.08f, (now - lastFrameMs) / 1000f);
        lastFrameMs = now;

        float targetL = dbToFraction(DspSettings.liveVuLeftDb);
        float targetR = dbToFraction(DspSettings.liveVuRightDb);

        // Authentic analog VU ballistics: snappy attack (~65ms), smooth damped decay (~240ms)
        needleL += (targetL - needleL) * Math.min(1f, dt * (targetL > needleL ? 18f : 5.5f));
        needleR += (targetR - needleR) * Math.min(1f, dt * (targetR > needleR ? 18f : 5.5f));
        peakHoldL = Math.max(needleL, Math.max(0f, peakHoldL - dt * 0.45f));
        peakHoldR = Math.max(needleR, Math.max(0f, peakHoldR - dt * 0.45f));

        float pad = dp(8);
        boolean sideBySide = w > h * 1.15f;
        if (sideBySide) {
            float halfW = (w - pad * 3f) / 2f;
            float meterH = Math.min(h - pad * 2f, halfW * 0.85f);
            float top = (h - meterH) / 2f;
            drawMeter(canvas, pad, top, pad + halfW, top + meterH, "CH-L", needleL, peakHoldL);
            drawMeter(canvas, pad * 2f + halfW, top, w - pad, top + meterH, "CH-R", needleR, peakHoldR);
        } else {
            float meterW = w - pad * 2f;
            float meterH = Math.min((h - pad * 3f) / 2f, meterW * 0.62f);
            float totalH = meterH * 2f + pad;
            float top = (h - totalH) / 2f;
            drawMeter(canvas, pad, top, w - pad, top + meterH, "CH-L", needleL, peakHoldL);
            drawMeter(canvas, pad, top + meterH + pad, w - pad, top + totalH, "CH-R", needleR, peakHoldR);
        }

        if (active) postInvalidateOnAnimation();
    }

    private void drawMeter(Canvas canvas, float l, float t, float r, float b,
                           String channel, float level, float peakHold) {
        float radius = dp(10);
        cardRect.set(l, t, r, b);

        // Warm backlit analog dial face
        int topBg = theme.light ? 0xfffaf3e3 : 0xff221c12;
        int botBg = theme.light ? 0xffefe4cc : 0xff120f0a;
        paint.setShader(new LinearGradient(0, t, 0, b, topBg, botBg, Shader.TileMode.CLAMP));
        canvas.drawRoundRect(cardRect, radius, radius, paint);
        paint.setShader(null);

        // Outer metallic frame
        strokePaint.setStrokeWidth(dp(1.5f));
        strokePaint.setColor(theme.edge);
        canvas.drawRoundRect(cardRect, radius, radius, strokePaint);

        float w = r - l;
        float h = b - t;
        float cx = (l + r) / 2f;
        float pivotY = b + h * 0.16f;
        float arcR = Math.min(w * 0.44f, h * 0.86f);
        arcRect.set(cx - arcR, pivotY - arcR, cx + arcR, pivotY + arcR);

        // Scale arc: -48 deg to +48 deg around -90 (up)
        float startDeg = -136f;
        float sweepDeg = 92f;
        float zeroFrac = 20f / 23f; // 0 VU position

        // Normal zone arc
        strokePaint.setStrokeWidth(dp(2.5f));
        strokePaint.setColor(theme.light ? 0xff3b3226 : 0xffd6c29a);
        canvas.drawArc(arcRect, startDeg, sweepDeg * zeroFrac, false, strokePaint);

        // Red overload zone (0 to +3 dB)
        strokePaint.setStrokeWidth(dp(3.5f));
        strokePaint.setColor(0xffd94136);
        canvas.drawArc(arcRect, startDeg + sweepDeg * zeroFrac, sweepDeg * (1f - zeroFrac), false, strokePaint);

        // Ticks & labels
        textPaint.setTextSize(Math.max(dp(8.5f), Math.min(dp(11f), h * 0.085f)));
        for (int i = 0; i < TICKS_DB.length; i++) {
            float f = (TICKS_DB[i] + 20f) / 23f;
            double rad = Math.toRadians(startDeg + sweepDeg * f);
            float cos = (float) Math.cos(rad);
            float sin = (float) Math.sin(rad);
            float inner = arcR - dp(6);
            float outer = arcR + dp(3);
            strokePaint.setStrokeWidth(TICKS_DB[i] >= 0f ? dp(2f) : dp(1.2f));
            strokePaint.setColor(TICKS_DB[i] >= 0f ? 0xffd94136 : (theme.light ? 0xff4a4033 : 0xffc8b693));
            canvas.drawLine(cx + cos * inner, pivotY + sin * inner,
                    cx + cos * outer, pivotY + sin * outer, strokePaint);

            float labelR = arcR - dp(15);
            textPaint.setColor(TICKS_DB[i] >= 0f ? 0xffd94136 : (theme.light ? 0xff4a4033 : 0xffcbb995));
            canvas.drawText(TICK_LABELS[i], cx + cos * labelR, pivotY + sin * labelR + dp(3), textPaint);
        }

        // "VU" & Channel badge
        textPaint.setTextSize(Math.max(dp(10f), h * 0.11f));
        textPaint.setTypeface(Typeface.create(Typeface.SERIF, Typeface.BOLD));
        textPaint.setColor(theme.light ? 0xff5a4a32 : 0xffe5b85b);
        canvas.drawText("VU", cx, t + h * 0.66f, textPaint);

        textPaint.setTextSize(dp(9.5f));
        textPaint.setTypeface(Typeface.MONOSPACE);
        textPaint.setColor(theme.muted);
        textPaint.setTextAlign(Paint.Align.LEFT);
        canvas.drawText(channel, l + dp(10), t + dp(16), textPaint);
        textPaint.setTextAlign(Paint.Align.CENTER);

        // Peak LED indicator (top right)
        boolean hot = peakHold > zeroFrac;
        paint.setColor(hot ? 0xffff3b30 : (theme.light ? 0x33000000 : 0x33ffffff));
        canvas.drawCircle(r - dp(13), t + dp(13), dp(3.8f), paint);

        // Needle (clipped inside dial face)
        int saved = canvas.save();
        canvas.clipRect(l + dp(2), t + dp(2), r - dp(2), b - dp(2));
        double angle = Math.toRadians(startDeg + sweepDeg * level);
        float tipR = arcR + dp(6);
        float tipX = cx + (float) Math.cos(angle) * tipR;
        float tipY = pivotY + (float) Math.sin(angle) * tipR;

        // Soft needle shadow
        strokePaint.setStrokeWidth(dp(2.5f));
        strokePaint.setColor(0x44000000);
        canvas.drawLine(cx + dp(2), pivotY + dp(2), tipX + dp(2), tipY + dp(2), strokePaint);

        // Crisp needle body
        strokePaint.setStrokeWidth(dp(2f));
        strokePaint.setColor(theme.light ? 0xff1c1610 : 0xffffe3a8);
        canvas.drawLine(cx, pivotY, tipX, tipY, strokePaint);

        // Pivot cap
        paint.setColor(theme.light ? 0xff2c241b : 0xff3b3224);
        canvas.drawCircle(cx, b - dp(2), dp(12), paint);
        canvas.restoreToCount(saved);
    }

    private float dp(float v) {
        return getResources().getDisplayMetrics().density * v;
    }
}
