package com.example.camera_streamer;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.util.AttributeSet;
import android.view.View;

import java.util.LinkedList;
import java.util.Queue;

public class BatteryStatusGraphView extends View {

    private static final int MAX_POINTS = 100; // number of points to show
    private Queue<Float> currentDrawPoints = new LinkedList<>();
    private final float padding = 10f;
    private final float graphPaddingRight = 50f;
    private final Paint scalePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint gridPaintMiddle = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint currentDrawPaintP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint currentDrawPaintN = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private String overlayText = "";

    public BatteryStatusGraphView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public void setOverlayText(String text) {
        overlayText = text;
        invalidate();
    }

    private void init() {
        currentDrawPaintP.setColor(Color.GREEN);
        currentDrawPaintP.setStrokeWidth(4f);
        currentDrawPaintP.setStyle(Paint.Style.STROKE);

        currentDrawPaintN.setColor(Color.RED);
        currentDrawPaintN.setStrokeWidth(4f);
        currentDrawPaintN.setStyle(Paint.Style.STROKE);

        gridPaint.setColor(Color.DKGRAY);
        gridPaint.setStrokeWidth(1f);
        gridPaintMiddle.setColor(Color.WHITE);
        gridPaintMiddle.setStrokeWidth(1f);

        scalePaint.setColor(Color.LTGRAY);
        scalePaint.setTextSize(22f);

        textPaint.setColor(Color.WHITE);
        textPaint.setTextSize(32f);
        textPaint.setStyle(Paint.Style.FILL);
        textPaint.setShadowLayer(3f, 1f, 1f, Color.BLACK);

        bgPaint.setColor(Color.argb(80, 0, 0, 0)); // semi-transparent background

        // Fill with zeros so graphing starts from the end
        for (int i = 0; i < MAX_POINTS; i++) {
            currentDrawPoints.add(-1f);
        }
    }

    /** Add new sample for current (milliAmps) */
    public void addSample(float mA) {
        if (currentDrawPoints.size() >= MAX_POINTS) currentDrawPoints.poll();
        currentDrawPoints.offer(mA);
        invalidate();
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        float width = getWidth();
        float height = getHeight();
        if (currentDrawPoints.isEmpty()) return;

        Float[] currArr = currentDrawPoints.toArray(new Float[0]);

        // Draw current draw line
        float step = (width - padding - graphPaddingRight) / (currArr.length - 1); // Adjusted for scale on right
        for (int i = 1; i < currArr.length; i++) {
            if (currArr[i - 1] != -1 && currArr[i] != -1 && currArr[i - 1] >= -1000 && currArr[i - 1] <= 2000 && currArr[i] >= -1000 && currArr[i] <= 2000) {
                float x1 = (i - 1) * step - graphPaddingRight;
                float x2 = i * step - graphPaddingRight;
                float y1 = height * (2000 - currArr[i - 1]) / 3000; // Map 2000->0, 0->height/2, -1000->height
                float y2 = height * (2000 - currArr[i]) / 3000;

                // Check if segment crosses zero
                if ((currArr[i - 1] >= 0 && currArr[i] < 0) || (currArr[i - 1] < 0 && currArr[i] >= 0)) {
                    // Calculate intersection point at 0 mA
                    float t = (0 - currArr[i - 1]) / (currArr[i] - currArr[i - 1]); // Interpolation factor
                    float xZero = x1 + t * (x2 - x1);
                    float yZero = y1 + t * (y2 - y1);

                    // Draw positive segment (if any)
                    if (currArr[i - 1] >= 0) {
                        canvas.drawLine(x1, y1, xZero, yZero, currentDrawPaintP);
                        canvas.drawLine(xZero, yZero, x2, y2, currentDrawPaintN);
                    } else {
                        canvas.drawLine(x1, y1, xZero, yZero, currentDrawPaintN);
                        canvas.drawLine(xZero, yZero, x2, y2, currentDrawPaintP);
                    }
                } else {
                    // Draw single-color segment
                    Paint paint = currArr[i - 1] >= 0 ? currentDrawPaintP : currentDrawPaintN;
                    canvas.drawLine(x1, y1, x2, y2, paint);
                }
            }
        }

        // Draw horizontal grid lines
        int numGrid = 6; // Adjusted for new range
        for (int i = 0; i <= numGrid; i++) {
            float y = height * i / numGrid;
            if (i == 4) { // Line at 0 mA
                canvas.drawLine(0, y, width, y, gridPaintMiddle);
                continue;
            }
            canvas.drawLine(0, y, width, y, gridPaint);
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

        // Draw vertical scale on right
        int scaleSteps = 3; // 4 points: 2000, 1000, 0, -1000
        for (int i = 0; i <= scaleSteps; i++) {
            float fraction = (float) i / scaleSteps; // 0.0 to 1.0
            float currentValue = (1.0f - fraction) * 3000 - 1000; // 2000 to -1000 mA
            float y = height * fraction; // Top (0) to bottom (height)
            String text = String.format("%.0f mA", currentValue);
            float textY = y + (i == 0 ? 15 : 5); // Larger offset for 2000 mA
            canvas.drawText(text, width - scalePaint.measureText(text) - padding, textY - 5, scalePaint);
        }
    }

    public void clear() {
        currentDrawPoints.clear();
        overlayText = "";
        invalidate();
    }
}