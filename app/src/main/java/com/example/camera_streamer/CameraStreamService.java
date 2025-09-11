package com.example.camera_streamer;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.hardware.camera2.*;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;

import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.util.Base64;
import android.util.Log;
import android.util.Range;
import android.util.Size;
import android.view.Surface;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresPermission;
import androidx.core.app.NotificationCompat;

import java.net.InetAddress;
import java.nio.ByteBuffer;
import java.util.Arrays;

public class CameraStreamService extends Service {
    private static final String TAG = "CameraStreamService";

    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private H264Streamer h264Streamer;
    private MediaCodec videoEncoder;
    private Surface encoderInputSurface;
    private volatile boolean isEncoderRunning = false;
    private String currentCameraId;
    private int previewWidth = 640;
    private int previewHeight = 480;
    private int bitrate = 2000000;
    private int fps = 30;
    private int iFrameInterval = 1;

    private static final String CHANNEL_ID = "CameraStreamChannel";
    private static final int NOTIFICATION_ID = 1;

    private HandlerThread cameraThread;
    private Handler cameraHandler;

    private final Object cameraLock = new Object();

    private String udpIp = "192.168.69.182"; // default IP
    private int udpPort = 5000;

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "Service onCreate");

        createNotificationChannel();
        startForeground(NOTIFICATION_ID, buildNotification());

        cameraThread = new HandlerThread("CameraThread");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());

        h264Streamer = new H264Streamer(udpIp, udpPort);
    }

    @RequiresPermission(allOf = {Manifest.permission.CAMERA, Manifest.permission.INTERNET})
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) {
            stopSelf();
            return START_NOT_STICKY;
        }

        String action = intent.getAction();
        String cameraId = intent.getStringExtra("CAMERA_ID");
        int newWidth = intent.getIntExtra("PREVIEW_WIDTH", previewWidth);
        int newHeight = intent.getIntExtra("PREVIEW_HEIGHT", previewHeight);
        int newBitrate = intent.getIntExtra("BITRATE", bitrate);
        int newFps = intent.getIntExtra("FPS", fps);
        String newUdpIp = intent.getStringExtra("UDP_IP");
        int newUdpPort = intent.getIntExtra("UDP_PORT", udpPort);

        synchronized (cameraLock) {
            if ("START_STREAM".equals(action) || "UPDATE_STREAM".equals(action)) {
                if (cameraId == null) {
                    stopSelf();
                    return START_NOT_STICKY;
                }

                cleanupCameraResources();

                currentCameraId = cameraId;
                previewWidth = newWidth;
                previewHeight = newHeight;
                bitrate = newBitrate;
                fps = newFps;

                if (newUdpIp != null) udpIp = newUdpIp;
                if (newUdpPort > 0 && newUdpPort <= 65535) udpPort = newUdpPort;

                if (h264Streamer != null) {
                    h264Streamer.updateDestination(udpIp, udpPort);
                } else {
                    h264Streamer = new H264Streamer(udpIp, udpPort);
                }

                initializeCameraWithRetry(cameraId, 0);

            } else if ("STOP_STREAM".equals(action)) {
                cleanupCameraResources();
                stopSelf();
                return START_NOT_STICKY;
            }
        }
        return START_STICKY;
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    private void initializeCameraWithRetry(String cameraId, int retryCount) {
        CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        try {
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(cameraId);
            Size[] supportedSizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    .getOutputSizes(MediaCodec.class);

            boolean resolutionSupported = false;
            if (supportedSizes != null) {
                for (Size size : supportedSizes) {
                    if (size.getWidth() == previewWidth && size.getHeight() == previewHeight) {
                        resolutionSupported = true;
                        break;
                    }
                }
            }
            if (!resolutionSupported) {
                previewWidth = 640;
                previewHeight = 480;
            }

            synchronized (cameraLock) {
                manager.openCamera(cameraId, cameraStateCallback, cameraHandler);
            }
        } catch (CameraAccessException e) {
            if (retryCount < 3) {
                cameraHandler.postDelayed(() -> initializeCameraWithRetry(cameraId, retryCount + 1), 500);
            } else {
                stopSelf();
            }
        } catch (Exception e) {
            stopSelf();
        }
    }

    private void cleanupCameraResources() {
        synchronized (cameraLock) {
            if (captureSession != null) {
                try {
                    captureSession.stopRepeating();
                    captureSession.abortCaptures();
                    captureSession.close();
                } catch (Exception ignored) {}
                captureSession = null;
            }

            if (cameraDevice != null) {
                try {
                    cameraDevice.close();
                } catch (Exception ignored) {}
                cameraDevice = null;
            }

            if (videoEncoder != null) {
                try {
                    videoEncoder.stop();
                    videoEncoder.release();
                } catch (Exception ignored) {}
                videoEncoder = null;
            }

            if (encoderInputSurface != null) {
                try {
                    encoderInputSurface.release();
                } catch (Exception ignored) {}
                encoderInputSurface = null;
            }

            if (h264Streamer != null) {
                h264Streamer.cleanup();
            }
        }
    }

    private final CameraDevice.StateCallback cameraStateCallback = new CameraDevice.StateCallback() {
        @Override
        public void onOpened(CameraDevice camera) {
            synchronized (cameraLock) {
                cameraDevice = camera;
                startPreview();
            }
        }

        @Override
        public void onDisconnected(CameraDevice camera) {
            synchronized (cameraLock) {
                camera.close();
                cameraDevice = null;
            }
        }

        @Override
        public void onError(CameraDevice camera, int error) {
            synchronized (cameraLock) {
                camera.close();
                cameraDevice = null;
            }
            stopSelf();
        }
    };

    private void startPreview() {
        synchronized (cameraLock) {
            if (cameraDevice == null) return;

            try {
                MediaFormat format = MediaFormat.createVideoFormat("video/avc", previewWidth, previewHeight);
                format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
                format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                format.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, iFrameInterval);
                format.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline);
                format.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel31);

                videoEncoder = MediaCodec.createEncoderByType("video/avc");
                videoEncoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                encoderInputSurface = videoEncoder.createInputSurface();

                videoEncoder.setCallback(new MediaCodec.Callback() {
                    @Override
                    public void onInputBufferAvailable(@NonNull MediaCodec codec, int index) {}

                    @Override
                    public void onOutputBufferAvailable(@NonNull MediaCodec codec, int index, @NonNull MediaCodec.BufferInfo info) {
                        if (!isEncoderRunning) {
                            // Encoder is stopped, ignore this callback
                            codec.releaseOutputBuffer(index, false);
                            return;
                        }

                        if (info.size > 0) {
                            ByteBuffer outputBuffer = codec.getOutputBuffer(index);
                            if (outputBuffer == null) return;

                            byte[] encodedData = new byte[info.size];
                            outputBuffer.get(encodedData);

                            // Check IDR frame for SPS/PPS
                            int nalType = encodedData[4] & 0x1F;
                            if (nalType == 5) {
                                byte[] sps = Base64.decode("AAAAAWdCAB+NjUAiAt8vNQEBAQeEQjU=", Base64.DEFAULT);
                                byte[] pps = Base64.decode("AAAAAWjKQ8g=", Base64.DEFAULT);
                                h264Streamer.sendRtspRtpPacket(sps, false);
                                h264Streamer.sendRtspRtpPacket(pps, false);
                            }

                            h264Streamer.sendRtspRtpPacket(encodedData, true);

                            MainActivity.updateBandwidth(encodedData.length);
                            MainActivity.updateFrameCount();
                        }

                        codec.releaseOutputBuffer(index, false);
                    }

                    @Override
                    public void onError(@NonNull MediaCodec codec, @NonNull MediaCodec.CodecException e) {}
                    @Override
                    public void onOutputFormatChanged(@NonNull MediaCodec codec, @NonNull MediaFormat format) {
                        if (h264Streamer != null) {
                            h264Streamer.setFormat(format, previewWidth, previewHeight);
                        }
                    }
                });
                videoEncoder.start();
                isEncoderRunning = true;

                cameraDevice.createCaptureSession(
                        Arrays.asList(encoderInputSurface),
                        new CameraCaptureSession.StateCallback() {
                            @Override
                            public void onConfigured(@NonNull CameraCaptureSession session) {
                                synchronized (cameraLock) {
                                    captureSession = session;
                                    try {
                                        CaptureRequest.Builder builder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                        builder.addTarget(encoderInputSurface);
                                        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(fps, fps));
                                        captureSession.setRepeatingRequest(builder.build(), null, cameraHandler);
                                    } catch (Exception e) {
                                        stopSelf();
                                    }
                                }
                            }

                            @Override
                            public void onConfigureFailed(@NonNull CameraCaptureSession session) {
                                stopSelf();
                            }
                        }, cameraHandler
                );

            } catch (Exception e) {
                stopSelf();
            }
        }
    }

    @Override
    public void onDestroy() {
        cleanupCameraResources();
        if (cameraThread != null) {
            cameraThread.quitSafely();
            cameraThread = null;
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "Camera Stream Service", NotificationManager.IMPORTANCE_LOW);
            NotificationManager manager = getSystemService(NotificationManager.class);
            manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Camera Stream")
                .setContentText("Streaming H.264 over RTP/RTSP")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }
}
