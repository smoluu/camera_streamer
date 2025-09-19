package com.example.camera_streamer;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ColorFilter;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.ColorSpace;
import android.graphics.ImageFormat;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.media.Image;
import android.media.ImageReader;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.text.format.Formatter;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresPermission;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

public class CameraStreamService extends Service {
    private static final String TAG = "CameraStreamService";
    private static final String CHANNEL_ID = "CameraStreamChannel";
    private static final int NOTIF_ID = 1;
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private MediaCodec encoder;
    private Surface encoderSurface;
    private ImageReader imageReader; // Added for MJPEG
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private boolean encoderRunning = false;

    private String cameraId = "0";
    private int port;
    private String streamType = "RTSP";
    private int width;
    private int height;
    private int fps;
    private int bitrate;
    private int jpegQuality = 50;
    private int lastFrameSize =  1000;
    private H264Streamer rtspStreamer;
    private MJPEGStreamer mjpegStreamer;
    public boolean debug = true;
    private long lastDebugUpdateTime;
    private DebugInfo debugInfo;

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        startForeground(NOTIF_ID, buildNotification("Idle"));
        cameraThread = new HandlerThread("CameraThread");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        debugInfo = new DebugInfo();
    }

    private void notifyServerState(boolean running) {
        Intent intent = new Intent("SERVER_STATE_CHANGED");
        intent.putExtra("running", running);
        sendBroadcast(intent);
    }

    @RequiresPermission(allOf = {Manifest.permission.CAMERA, Manifest.permission.INTERNET})
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_STICKY;


        String action = intent.getAction();
        if ("START_STREAM".equals(action)) {
            cameraId = intent.getStringExtra("CAMERA_ID");
            width = intent.getIntExtra("PREVIEW_WIDTH", width);
            height = intent.getIntExtra("PREVIEW_HEIGHT", height);
            streamType = intent.getStringExtra("STREAM_TYPE");
            fps = intent.getIntExtra("FPS", fps);
            bitrate = intent.getIntExtra("BITRATE", bitrate);
            port = intent.getIntExtra("PORT", port);
            startForeground(NOTIF_ID, buildNotification("Streaming " + streamType + " on port " + port));
            startCameraAndEncoder();

            // Init streamer
            switch (streamType) {
                case "RTSP": {
                    String localIp = getLocalIp();
                    rtspStreamer = new H264Streamer(port, getLocalIp());
                    break;
                }
                case "MJPEG": {
                    mjpegStreamer = new MJPEGStreamer(port);
                    break;
                }
            }
            notifyServerState(true);

        } else if ("STOP_STREAM".equals(action)) {
            stopEverything();
            stopForeground(true);
            stopSelf();
            notifyServerState(false);
        } else if ("UPDATE_STREAM".equals(action)) {
            cameraId = intent.getStringExtra("CAMERA_ID");
            width = intent.getIntExtra("PREVIEW_WIDTH", width);
            height = intent.getIntExtra("PREVIEW_HEIGHT", height);
            streamType = intent.getStringExtra("STREAM_TYPE");
            fps = intent.getIntExtra("FPS", fps);
            bitrate = intent.getIntExtra("BITRATE", bitrate);
            port = intent.getIntExtra("PORT", port);
            restartStreaming();
        }
        return START_STICKY;
    }

    private void startCameraAndEncoder() {
        if (encoderRunning) return;

        try {
            setupEncoder();
        } catch (Exception e) {
            Log.e(TAG, "setupEncoder failed", e);
            return;
        }

        CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                    Log.e(TAG, "No camera permission");
                    return;
                }
            }
            manager.openCamera(cameraId, cameraCallback, cameraHandler);
        } catch (CameraAccessException e) {
            Log.e(TAG, "openCamera failed", e);
        }
    }

    private void restartStreaming() {
        stopEverything();
        switch (streamType) {
            case "RTSP": {
                String localIp = getLocalIp();
                rtspStreamer = new H264Streamer(port, getLocalIp());
                break;
            }
            case "MJPEG": {
                mjpegStreamer = new MJPEGStreamer(port);
                break;
            }
        }
        startCameraAndEncoder();
    }


    private void stopEverything() {

        encoderRunning = false;
        if (captureSession != null) {
            captureSession.close();
            captureSession = null;
        }
        if (cameraDevice != null) {
            cameraDevice.close();
            cameraDevice = null;
        }
        if (encoder != null) {
            encoder.stop();
            encoder.release();
            encoder = null;
        }
        if (encoderSurface != null) {
            encoderSurface.release();
            encoderSurface = null;
        }
        if (imageReader != null) {
            imageReader.close();
            imageReader = null;
        }
        if (rtspStreamer != null) {
            rtspStreamer.stop();
            rtspStreamer = null;
        }
        if (mjpegStreamer != null) {
            mjpegStreamer.stop();
            mjpegStreamer = null;
        }
    }

    private void setupEncoder() throws Exception {
        if (streamType.equals("MJPEG")) {
            // Software MJPEG: Configure streamer and ImageReader
            if (mjpegStreamer != null) {
                mjpegStreamer.setFormat(width, height, fps);
            }
            // Set up ImageReader for camera frames
            imageReader = ImageReader.newInstance(width, height, ImageFormat.JPEG, 2);
            imageReader.setOnImageAvailableListener(reader -> {
                Image image = reader.acquireLatestImage();
                if (image != null) {
                    sendMJPEGFrame(image);
                    image.close();
                }
            }, cameraHandler);
            // No MediaCodec for MJPEG
            encoder = null;
            encoderSurface = null;
            encoderRunning = false;
            Log.d(TAG, "MJPEG setup: Using software encoding for " + width + "x" + height + "@" + fps + "fps");
        } else {
            // H.264 setup
            MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
            format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42);
            format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3);

            encoder = MediaCodec.createEncoderByType("video/avc");
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            encoderSurface = encoder.createInputSurface();
            encoder.setCallback(new MediaCodec.Callback() {
                @Override
                public void onInputBufferAvailable(@NonNull MediaCodec codec, int index) {
                    // Not used with surface input
                }

                @Override
                public void onOutputBufferAvailable(@NonNull MediaCodec codec, int index, @NonNull MediaCodec.BufferInfo info) {
                    if (!encoderRunning) {
                        try {
                            codec.releaseOutputBuffer(index, false);
                        } catch (Exception ignored) {}
                        return;
                    }
                    if (info.size <= 0) {
                        try {
                            codec.releaseOutputBuffer(index, false);
                        } catch (Exception ignored) {}
                        return;
                    }
                    ByteBuffer outBuf = codec.getOutputBuffer(index);
                    if (outBuf == null) {
                        try {
                            codec.releaseOutputBuffer(index, false);
                        } catch (Exception ignored) {}
                        return;
                    }
                    byte[] data = new byte[info.size];
                    outBuf.get(data);
                    outBuf.clear();
                    boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                    try {
                        rtspStreamer.sendAnnexBFrame(data, isKey);

                        try {
                            Class.forName("com.example.camera_streamer.MainActivity").getMethod("updateBandwidth", long.class).invoke(null, (long) info.size);
                            Class.forName("com.example.camera_streamer.MainActivity")
                                    .getMethod("updateFrameCount")
                                    .invoke(null);
                        } catch (Exception ignored) {}

                    } catch (Exception e) {
                        Log.e(TAG, "RTSP streamer send error", e);
                    }


                    try {
                        codec.releaseOutputBuffer(index, false);
                    } catch (Exception ignored) {}
                }

                @Override
                public void onError(@NonNull MediaCodec codec, @NonNull MediaCodec.CodecException e) {
                    Log.e(TAG, "Encoder error", e);
                }

                @Override
                public void onOutputFormatChanged(@NonNull MediaCodec codec, @NonNull MediaFormat format) {
                    if (rtspStreamer != null) {
                        rtspStreamer.setFormat(format, width, height);
                    }
                }
            }, cameraHandler);
            encoder.start();
            encoderRunning = true;
            Log.d(TAG, "H.264 encoder started for " + width + "x" + height + "@" + fps + "fps");
        }
    }
    public void sendMJPEGFrame(Image image) {
        if (!streamType.equals("MJPEG") || mjpegStreamer == null) {
            return;
        }
        try {
            // Get raw JPEG data
            ByteBuffer buffer = image.getPlanes()[0].getBuffer();
            byte[] jpegData = new byte[buffer.remaining()];
            buffer.get(jpegData);
            // Calculate dynamic JPEG quality
            int quality = calculateJpegQuality(lastFrameSize, bitrate, fps);
            // decode to bitmap and compress to JPEG with quality
            if (quality < 100 || debug) {
                Bitmap bitmap = BitmapFactory.decodeByteArray(jpegData, 0, jpegData.length);
                Bitmap mutableBitmap = bitmap.copy(Bitmap.Config.RGB_565, true);
                bitmap.recycle();

                if (debug) {
                    long currentTime = System.currentTimeMillis();
                    // update debug information every second
                    if (currentTime - lastDebugUpdateTime >= 1000) {
                        debugInfo.updateDebugInfo();
                        lastDebugUpdateTime = currentTime;
                    }

                    // Draw debug info
                    Paint paint = new Paint();
                    Canvas canvas = new Canvas(mutableBitmap);
                    paint.setColor(Color.WHITE);
                    paint.setTextSize(20);
                    paint.setAntiAlias(true);
                    paint.setStyle(Paint.Style.FILL);
                    canvas.drawText(debugInfo.date, 10, 25, paint);
                    canvas.drawText(String.format("Battery: %.1f%% %s", debugInfo.batteryPct, debugInfo.isCharging ? "(Charging)" : ""),10,50,paint);

                }
                // Recompress with dynamic quality
                ByteArrayOutputStream stream = new ByteArrayOutputStream();
                mutableBitmap.compress(Bitmap.CompressFormat.JPEG, quality, stream);
                jpegData = stream.toByteArray();
                mutableBitmap.recycle();
                stream.close();
            }
            lastFrameSize = jpegData.length;
            // Send frame
            mjpegStreamer.sendFrame(jpegData);

        } catch (Exception e) {
            Log.e(TAG, "MJPEG frame send error", e);
        }
    }

    private int calculateJpegQuality(int lastFrameSize, int bitrate, int fps) {
        int targetFrameSize = bitrate / 8 / fps * 1000;

        if (lastFrameSize > 0) {
            double ratio = (double) targetFrameSize / lastFrameSize;
            double smoothedRatio = 0.5 * ratio + 0.5;
            jpegQuality = (int) Math.round(jpegQuality * smoothedRatio);
            // Clamp to reasonable range because compression is CPU heavy
            jpegQuality = Math.max(10, Math.min(100, jpegQuality));

            Log.d("JPEG_QUALITY",
                    "Target=" + targetFrameSize +
                            "B, Last=" + lastFrameSize +
                            "B, Ratio=" + String.format("%.2f", ratio) +
                            ", NewQ=" + jpegQuality);
        }

        return jpegQuality;
    }

    private final CameraDevice.StateCallback cameraCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(@NonNull CameraDevice camera) {
            cameraDevice = camera;
            createCaptureSession();
        }

        @Override
        public void onDisconnected(@NonNull CameraDevice camera) {
            try { camera.close(); } catch (Exception ignored) {}
            cameraDevice = null;
        }

        @Override
        public void onError(@NonNull CameraDevice camera, int error) {
            try { camera.close(); } catch (Exception ignored) {}
            cameraDevice = null;
        }
    };

    private void createCaptureSession() {
        try {
            SurfaceTexture dummy = new SurfaceTexture(10);
            Surface preview = new Surface(dummy); // Not displayed
            Surface outputSurface = streamType.equals("MJPEG") ? imageReader.getSurface() : encoderSurface;
            cameraDevice.createCaptureSession(Arrays.asList(outputSurface, preview), new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(@NonNull CameraCaptureSession session) {
                    captureSession = session;
                    try {
                        CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        builder.addTarget(outputSurface);
                        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(fps, fps));
                        session.setRepeatingRequest(builder.build(), null, cameraHandler);
                    } catch (CameraAccessException e) {
                        Log.e(TAG, "Failed to start capture", e);
                    }
                }

                @Override
                public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                    Log.e(TAG, "Capture session configure failed");
                }
            }, cameraHandler);
        } catch (CameraAccessException e) {
            Log.e(TAG, "createCaptureSession failed", e);
        }
    }

    private String getLocalIp() {
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            int ip = wm.getConnectionInfo().getIpAddress();
            return Formatter.formatIpAddress(ip);
        } catch (Exception e) {
            return "127.0.0.1";
        }
    }

    private Notification buildNotification(String text) {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Camera Stream")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_menu_camera)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Camera Stream", NotificationManager.IMPORTANCE_LOW);
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm != null) nm.createNotificationChannel(ch);
        }
    }

    @Override
    public void onDestroy() {
        stopEverything();
        if (cameraThread != null) {
            cameraThread.quitSafely();
            cameraThread = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    private class DebugInfo {
        int time;
        String date;
        float batteryPct;
        boolean isCharging;

        private DateTimeFormatter formatter = DateTimeFormatter.ofPattern("dd-MM-yyyy HH:mm:ss");
        private IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        private Intent batteryStatus = registerReceiver(null, ifilter); // Service has context


        private void updateDebugInfo() {

            // Time & Date
            this.time = (int) (System.currentTimeMillis() / 1000);
            LocalDateTime now = LocalDateTime.now();
            this.date = now.format(formatter);
            // Battery Percent (0-100)
            int level = batteryStatus.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = batteryStatus.getIntExtra(BatteryManager.EXTRA_SCALE, -1);
            this.batteryPct = level * 100f / scale;
            // Charging status
            int status = batteryStatus.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
            this.isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
        }
    }



}