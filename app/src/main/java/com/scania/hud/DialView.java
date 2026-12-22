package com.scania.hud;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.RectF;
import android.view.View;

public class DialView extends View {
    private final String label;
    private final float minVal;
    private final float maxVal;
    private final float scale;
    private float currentVal = 0;
    private String valueText = "--";
    private int accentColor = 0xFF00E676;

    private final Paint arcBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint arcFgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint lblPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint valPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF oval = new RectF();

    public DialView(Context ctx, String label, float minVal, float maxVal, float scale) {
        super(ctx);
        this.label = label;
        this.minVal = minVal;
        this.maxVal = maxVal;
        this.scale = scale;

        float strokeW = 3.8f * scale * (getResources().getDisplayMetrics().density / 1.5f);

        arcBgPaint.setStyle(Paint.Style.STROKE);
        arcBgPaint.setStrokeWidth(strokeW);
        arcBgPaint.setColor(0xFF2B323C);
        arcBgPaint.setStrokeCap(Paint.Cap.ROUND);

        arcFgPaint.setStyle(Paint.Style.STROKE);
        arcFgPaint.setStrokeWidth(strokeW);
        arcFgPaint.setColor(0xFF00E676);
        arcFgPaint.setStrokeCap(Paint.Cap.ROUND);

        float dens = getResources().getDisplayMetrics().density;
        lblPaint.setColor(0xFFB0BEC5);
        lblPaint.setTextSize(10.5f * scale * (dens / 1.5f));
        lblPaint.setTextAlign(Paint.Align.CENTER);

        valPaint.setColor(Color.WHITE);
        valPaint.setTextSize(17.5f * scale * (dens / 1.5f));
        valPaint.setFakeBoldText(true);
        valPaint.setTextAlign(Paint.Align.CENTER);
    }

    public void update(float val, String txt, int color) {
        this.currentVal = Math.max(minVal, Math.min(val, maxVal));
        this.valueText = txt;
        this.accentColor = color;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        float w = getWidth();
        float h = getHeight();
        float pad = 6.0f * scale;
        oval.set(pad, pad, w - pad, h - pad);

        canvas.drawArc(oval, 135, 270, false, arcBgPaint);

        float range = (maxVal - minVal);
        float ratio = (range > 0) ? ((currentVal - minVal) / range) : 0f;
        float sweep = Math.max(0f, Math.min(1f, ratio)) * 270.0f;

        arcFgPaint.setColor(accentColor);
        canvas.drawArc(oval, 135, sweep, false, arcFgPaint);

        canvas.drawText(label, w / 2f, h * 0.37f, lblPaint);
        canvas.drawText(valueText, w / 2f, h * 0.67f, valPaint);
    }
}

