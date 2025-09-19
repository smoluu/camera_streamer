package com.example.camera_streamer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

import java.util.LinkedList;
import java.util.Queue;

public class CameraBandwithFpsGraphView extends View {

    private static final int MAX_POINTS = 200; // number of points to show
    private Queue<Float> bandwidthPoints = new LinkedList<>();
    private final float padding = 10f;
    private final Paint scalePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bandwidthPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private String overlayText = "";

    public CameraBandwithFpsGraphView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public void setOverlayText(String text) {
        overlayText = text;
        invalidate();
    }

    private void init() {
        bandwidthPaint.setColor(Color.BLUE);
        bandwidthPaint.setStrokeWidth(4f);
        bandwidthPaint.setStyle(Paint.Style.STROKE);

        gridPaint.setColor(Color.DKGRAY);
        gridPaint.setStrokeWidth(1f);

        scalePaint.setColor(Color.LTGRAY);
        scalePaint.setTextSize(22f);

        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(32f);
        textPaint.setStyle(Paint.Style.FILL);
        textPaint.setShadowLayer(3f, 1f, 1f, Color.BLACK);

        bgPaint.setColor(Color.argb(80, 0, 0, 0)); // semi-transparent background

        // Fill with zeros so graphing starts from the end
        for (int i = 0; i < MAX_POINTS; i++) {
            bandwidthPoints.add(0f);
        }
    }

    /** Add new sample for bandwidth (kbit/s) */
    public void addSample(float bandwidth) {
        if (bandwidthPoints.size() >= MAX_POINTS) bandwidthPoints.poll();
        bandwidthPoints.offer(bandwidth);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        float width = getWidth();
        float height = getHeight();
        if (bandwidthPoints.isEmpty()) return;

        float step = width / (float) MAX_POINTS;

        Float[] bwArr = bandwidthPoints.toArray(new Float[0]);

        // Find max for auto-scaling
        float maxVal = 1f;
        for (float v : bwArr) if (v > maxVal) maxVal = v;

        // Draw bandwidth line
        for (int i = 1; i < bwArr.length; i++) {
            float x1 = (i - 1) * step;
            float x2 = i * step;
            float y1 = height - (bwArr[i - 1] / maxVal) * height;
            float y2 = height - (bwArr[i] / maxVal) * height;
            canvas.drawLine(x1, y1, x2, y2, bandwidthPaint);
        }
        // Draw overlay text
        if (!overlayText.isEmpty()) {
            String[] lines = overlayText.split("\n");
            float maxWidth = 0;
            for (String line : lines) {
                maxWidth = Math.max(maxWidth, textPaint.measureText(line));
            }
            float textHeight = textPaint.getFontMetrics().bottom - textPaint.getFontMetrics().top;
            canvas.drawRect(padding, padding, padding + maxWidth + 10, padding + textHeight * lines.length + 10, bgPaint);

            float y = padding - textPaint.getFontMetrics().top;
            for (String line : lines) {
                canvas.drawText(line, padding + 5, y, textPaint);
                y += textHeight;
            }
        }

        // --- Draw horizontal grid lines ---
        int numGrid = 5;
        for (int i = 0; i <= numGrid; i++) {
            float y = height * i / numGrid;
            canvas.drawLine(0, y, width, y, gridPaint);
        }

        // Round up to a "nice" value
        float niceMax;
        if (maxVal <= 10) niceMax = 10;
        else if (maxVal <= 50) niceMax = 50;
        else if (maxVal <= 100) niceMax = 100;
        else if (maxVal <= 500) niceMax = 500;
        else if (maxVal <= 1000) niceMax = 1000;
        else niceMax = ((int) ((maxVal + 999) / 1000)) * 1000;

        // --- Draw vertical scale on right ---
        int scaleSteps = 5;
        for (int i = 0; i <= scaleSteps; i++) {
            float fraction = (float) i / scaleSteps;
            float y = height - (height * fraction);
            String text = String.format("%.0f kbit/s", niceMax * fraction);
            canvas.drawText(text, width - scalePaint.measureText(text) - padding, y - 5, scalePaint);
        }

    }
    public void clear() {
        bandwidthPoints.clear();
        overlayText = "";
        invalidate();
    }
}
