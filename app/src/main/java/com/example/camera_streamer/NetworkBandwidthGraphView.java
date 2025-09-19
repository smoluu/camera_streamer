package com.example.camera_streamer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

import java.util.LinkedList;
import java.util.Queue;

public class NetworkBandwidthGraphView extends View {

    private static final int MAX_POINTS = 200;
    private final Queue<Float> uploadPoints = new LinkedList<>();
    private final Queue<Float> downloadPoints = new LinkedList<>();

    private final Paint uploadPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint downloadPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint scalePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private String overlayText = "";

    public NetworkBandwidthGraphView(Context context) {
        super(context);
        init();
    }

    public NetworkBandwidthGraphView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public NetworkBandwidthGraphView(Context context, AttributeSet attrs, int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        uploadPaint.setColor(Color.GREEN);
        uploadPaint.setStrokeWidth(4f);
        uploadPaint.setStyle(Paint.Style.STROKE);

        downloadPaint.setColor(Color.BLUE);
        downloadPaint.setStrokeWidth(4f);
        downloadPaint.setStyle(Paint.Style.STROKE);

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
            uploadPoints.add(0f);
            downloadPoints.add(0f);
        }
    }

    public void addSample(float uploadKbps, float downloadKbps) {
        if (uploadPoints.size() >= MAX_POINTS) uploadPoints.poll();
        if (downloadPoints.size() >= MAX_POINTS) downloadPoints.poll();
        uploadPoints.offer(uploadKbps);
        downloadPoints.offer(downloadKbps);
        invalidate();
    }

    public void setOverlayText(String text) {
        overlayText = text;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        float width = getWidth();
        float height = getHeight();
        float padding = 10f;

        // --- Draw horizontal grid lines ---
        int numGrid = 5;
        for (int i = 0; i <= numGrid; i++) {
            float y = height * i / numGrid;
            canvas.drawLine(0, y, width, y, gridPaint);
        }

        // --- Compute max value ---
        float maxVal = 1f;
        for (float v : uploadPoints) if (v > maxVal) maxVal = v;
        for (float v : downloadPoints) if (v > maxVal) maxVal = v;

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

        // --- Draw graph lines ---
        drawLine(canvas, uploadPoints, width, height, niceMax, uploadPaint);
        drawLine(canvas, downloadPoints, width, height, niceMax, downloadPaint);

        // --- Draw overlay text with background ---
        if (!overlayText.isEmpty()) {
            String[] lines = overlayText.split("\n");
            float maxWidth = 0;
            for (String line : lines) maxWidth = Math.max(maxWidth, textPaint.measureText(line));
            Paint.FontMetrics fm = textPaint.getFontMetrics();
            float textHeight = fm.bottom - fm.top;

            float bgWidth = maxWidth + padding * 2;
            float bgHeight = lines.length * (textHeight + 4) + padding;

            canvas.drawRect(padding, padding, padding + bgWidth, padding + bgHeight, bgPaint);

            float y = padding - fm.top;
            for (String line : lines) {
                canvas.drawText(line, padding, y, textPaint);
                y += textHeight + 4;
            }
        }
    }

    private void drawLine(Canvas canvas, Queue<Float> points, float width, float height, float maxVal, Paint paint) {
        if (points.size() < 2) return;

        Float[] arr = points.toArray(new Float[0]);
        float xStep = width / (MAX_POINTS - 1);
        for (int i = 0; i < arr.length - 1; i++) {
            float x1 = i * xStep;
            float x2 = (i + 1) * xStep;
            float y1 = height - (arr[i] / maxVal) * height;
            float y2 = height - (arr[i + 1] / maxVal) * height;
            canvas.drawLine(x1, y1, x2, y2, paint);
        }
    }

    public void clear() {
        uploadPoints.clear();
        downloadPoints.clear();
        invalidate();
    }
}
