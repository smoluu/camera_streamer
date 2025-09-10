package com.example.camera_streamer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;
import java.util.ArrayList;
import java.util.List;

public class BandwidthGraphView extends View {
    private Paint paint;
    private List<Float> dataPoints;
    private static final int MAX_POINTS = 60; // 60 seconds of data
    private float maxBandwidth = 100.0f; // Initial max for scaling (KB/s)

    public BandwidthGraphView(Context context, AttributeSet attrs) {
        super(context, attrs);
        paint = new Paint();
        paint.setColor(Color.BLUE);
        paint.setStrokeWidth(5f);
        paint.setStyle(Paint.Style.STROKE);
        dataPoints = new ArrayList<>();
    }

    public void addDataPoint(float bandwidth) {
        dataPoints.add(bandwidth);
        if (dataPoints.size() > MAX_POINTS) {
            dataPoints.remove(0);
        }
        maxBandwidth = Math.max(maxBandwidth, bandwidth * 1.2f); // Dynamic scaling
        invalidate(); // Redraw graph
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (dataPoints.isEmpty()) return;

        float width = getWidth();
        float height = getHeight();
        float step = width / (float) MAX_POINTS;

        for (int i = 1; i < dataPoints.size(); i++) {
            float x1 = (i - 1) * step;
            float x2 = i * step;
            float y1 = height - (dataPoints.get(i - 1) / maxBandwidth) * height;
            float y2 = height - (dataPoints.get(i) / maxBandwidth) * height;
            canvas.drawLine(x1, y1, x2, y2, paint);
        }
    }
}
