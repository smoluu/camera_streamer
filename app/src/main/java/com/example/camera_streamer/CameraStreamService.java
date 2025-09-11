package com.example.camera_streamer;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.*;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.net.wifi.WifiManager;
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

import java.nio.ByteBuffer;
import java.util.Arrays;

public class CameraStreamService extends Service {
    private static final String TAG = "CameraStreamService";
    private static final String CHANNEL_ID = "CameraStreamChannel";
    private static final int RTSP_PORT = 8554; // chosen port
    private static final int NOTIF_ID = 1;

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private MediaCodec encoder;
    private Surface encoderSurface;
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private boolean encoderRunning = false;

    private String cameraId = "0";
    private int width = 640;
    private int height = 480;
    private int fps = 25;
    private int bitrate = 800_000;

    private H264Streamer streamer;

    @Override
    public void onCreate() {
        super.onCreate();
        createNotificationChannel();
        startForeground(NOTIF_ID, buildNotification("Idle"));
        cameraThread = new HandlerThread("CameraThread");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());
        String localIp = getLocalIp();
        streamer = new H264Streamer(RTSP_PORT, localIp);
    }
    private void notifyServerState(boolean running) {
        Intent intent = new Intent("SERVER_STATE_CHANGED"); // custom action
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
            fps = intent.getIntExtra("FPS", fps);
            bitrate = intent.getIntExtra("BITRATE", bitrate);
            startForeground(NOTIF_ID, buildNotification("Streaming RTSP on port " + RTSP_PORT));
            startCameraAndEncoder();
            notifyServerState(true);
        } else if ("STOP_STREAM".equals(action)) {
            stopEverything();
            stopForeground(true);
            stopSelf();
            notifyServerState(false);
        } else if ("UPDATE_STREAM".equals(action)) {
            // simple restart with new params
            cameraId = intent.getStringExtra("CAMERA_ID");
            width = intent.getIntExtra("PREVIEW_WIDTH", width);
            height = intent.getIntExtra("PREVIEW_HEIGHT", height);
            fps = intent.getIntExtra("FPS", fps);
            bitrate = intent.getIntExtra("BITRATE", bitrate);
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
        startCameraAndEncoder();
        String localIp = getLocalIp();
        streamer = new H264Streamer(RTSP_PORT, localIp);
    }

    private void stopEverything() {
        encoderRunning = false;
        if (captureSession != null) {
            try { captureSession.stopRepeating(); } catch (Exception ignored) {}
            captureSession.close();
            captureSession = null;
        }
        if (cameraDevice != null) {
            try { cameraDevice.close(); } catch (Exception ignored) {}
            cameraDevice = null;
        }
        if (encoder != null) {
            try { encoder.stop(); } catch (Exception ignored) {}
            try { encoder.release(); } catch (Exception ignored) {}
            encoder = null;
        }
        if (encoderSurface != null) {
            try { encoderSurface.release(); } catch (Exception ignored) {}
            encoderSurface = null;
        }
        streamer.stop();
            // we recreate streamer in onCreate only; or you can recreate if needed
    }

    private void setupEncoder() throws Exception {
        MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
        format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        encoder = MediaCodec.createEncoderByType("video/avc");
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        encoderSurface = encoder.createInputSurface();
        encoder.setCallback(new MediaCodec.Callback() {
            @Override
            public void onInputBufferAvailable(@NonNull MediaCodec codec, int index) {
                // not used with surface input
            }

            @Override
            public void onOutputBufferAvailable(@NonNull MediaCodec codec, int index, @NonNull MediaCodec.BufferInfo info) {
                if (!encoderRunning) {
                    try { codec.releaseOutputBuffer(index, false); } catch (Exception ignored) {}
                    return;
                }
                if (info.size <= 0) {
                    try { codec.releaseOutputBuffer(index, false); } catch (Exception ignored) {}
                    return;
                }
                ByteBuffer outBuf = codec.getOutputBuffer(index);
                if (outBuf == null) {
                    try { codec.releaseOutputBuffer(index, false); } catch (Exception ignored) {}
                    return;
                }
                byte[] data = new byte[info.size];
                outBuf.get(data);
                outBuf.clear();
                boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                // forward Annex-B formatted data to streamer
                try {
                    streamer.sendAnnexBFrame(data, isKey);
                } catch (Exception e) {
                    Log.e(TAG, "streamer send error", e);
                }

                // update UI counters if you want (MainActivity static helpers)
                try { Class.forName("com.example.camera_streamer.MainActivity")
                        .getMethod("updateBandwidth", long.class)
                        .invoke(null, (long) data.length); } catch (Exception ignored) {}
                try { Class.forName("com.example.camera_streamer.MainActivity")
                        .getMethod("updateFrameCount")
                        .invoke(null); } catch (Exception ignored) {}

                try { codec.releaseOutputBuffer(index, false); } catch (Exception ignored) {}
            }

            @Override
            public void onError(@NonNull MediaCodec codec, @NonNull MediaCodec.CodecException e) {
                Log.e(TAG, "Encoder error", e);
            }

            @Override
            public void onOutputFormatChanged(@NonNull MediaCodec codec, @NonNull MediaFormat format) {
                // propagate format so streamer can extract SPS/PPS and build SDP
                if (streamer != null) streamer.setFormat(format, width, height);
            }
        }, cameraHandler);
        encoder.start();
        encoderRunning = true;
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
            Surface preview = new Surface(dummy); // not displayed
            cameraDevice.createCaptureSession(Arrays.asList(encoderSurface), new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(@NonNull CameraCaptureSession session) {
                    captureSession = session;
                    try {
                        CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        builder.addTarget(encoderSurface);
                        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(fps, fps));
                        session.setRepeatingRequest(builder.build(), null, cameraHandler);
                    } catch (CameraAccessException e) {
                        Log.e(TAG, "Failed to start capture", e);
                    }
                }

                @Override
                public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                    Log.e(TAG, "capture session configure failed");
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
        if (streamer != null) streamer.stop();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
