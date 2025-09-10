package com.example.camera_streamer;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Intent;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureFailure;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.CaptureResult;
import android.hardware.camera2.TotalCaptureResult;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.SystemClock;
import android.util.Log;
import android.util.Size;

import androidx.annotation.RequiresPermission;
import androidx.core.app.NotificationCompat;
import fi.iki.elonen.NanoHTTPD;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;

public class CameraStreamService extends Service {
    private CameraDevice cameraDevice;
    private CameraCaptureSession captureSession;
    private ImageReader imageReader;
    private HttpServer httpServer;
    private MjpegStreamer mjpegStreamer;
    private ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
    private String currentCameraId;
    private int previewWidth = 1080;
    private int previewHeight = 720;
    private int jpegQuality = 70;
    private int frameDelayMs = 33;
    private static final String CHANNEL_ID = "CameraStreamChannel";
    private static final int NOTIFICATION_ID = 1;
    private static final String TAG = "CameraStreamService";
    private HandlerThread cameraThread;
    private Handler cameraHandler;
    private static final int MAX_RETRIES = 3;
    private static final long RETRY_DELAY_MS = 500;
    private final Object cameraLock = new Object();

    @Override
    public void onCreate() {
        super.onCreate();
        Log.d(TAG, "Service onCreate");

        // Create notification channel and start foreground
        createNotificationChannel();
        startForeground(NOTIFICATION_ID, buildNotification());

        // Start camera thread
        cameraThread = new HandlerThread("CameraThread");
        cameraThread.start();
        cameraHandler = new Handler(cameraThread.getLooper());

        // Start HTTP server
        try {
            httpServer = new HttpServer(8080);
            httpServer.start();
            Log.d(TAG, "HTTP server started on port 8080");
        } catch (IOException e) {
            Log.e(TAG, "HTTP server failed to start", e);
            stopSelf();
        }
    }

    @RequiresPermission(Manifest.permission.CAMERA)
    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Log.d(TAG, "Service onStartCommand: action=" + (intent != null ? intent.getAction() : "null"));

        if (intent == null || intent.getAction() == null) {
            Log.e(TAG, "No action provided, stopping service");
            stopSelf();
            return START_NOT_STICKY;
        }

        String action = intent.getAction();
        String cameraId = intent.getStringExtra("CAMERA_ID");
        int newJpegQuality = intent.getIntExtra("JPEG_QUALITY", jpegQuality);
        int newPreviewWidth = intent.getIntExtra("PREVIEW_WIDTH", previewWidth);
        int newPreviewHeight = intent.getIntExtra("PREVIEW_HEIGHT", previewHeight);
        int newFrameDelayMs = intent.getIntExtra("FRAME_DELAY_MS", frameDelayMs);

        synchronized (cameraLock) {
            if ("START_STREAM".equals(action)) {
                // Clean up existing resources and start new stream
                cleanupCameraResources();
                currentCameraId = cameraId;
                jpegQuality = newJpegQuality;
                previewWidth = newPreviewWidth;
                previewHeight = newPreviewHeight;
                frameDelayMs = newFrameDelayMs;
                if (cameraId == null) {
                    Log.e(TAG, "No camera ID provided, stopping service");
                    stopSelf();
                    return START_NOT_STICKY;
                }
                initializeCameraWithRetry(cameraId, 0);
            } else if ("UPDATE_STREAM".equals(action)) {
                // Update settings without stopping HTTP server
                if (cameraId == null) {
                    Log.e(TAG, "No camera ID provided for update, ignoring");
                    return START_NOT_STICKY;
                }
                // Check if settings have changed
                boolean settingsChanged = !cameraId.equals(currentCameraId) ||
                        newJpegQuality != jpegQuality ||
                        newPreviewWidth != previewWidth ||
                        newPreviewHeight != previewHeight ||
                        newFrameDelayMs != frameDelayMs;
                if (settingsChanged) {
                    Log.d(TAG, "Settings changed, updating stream");
                    cleanupCameraResources();
                    currentCameraId = cameraId;
                    jpegQuality = newJpegQuality;
                    previewWidth = newPreviewWidth;
                    previewHeight = newPreviewHeight;
                    frameDelayMs = newFrameDelayMs;
                    initializeCameraWithRetry(cameraId, 0);
                } else {
                    Log.d(TAG, "No settings changed, skipping update");
                }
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
            // Validate resolution
            CameraCharacteristics characteristics = manager.getCameraCharacteristics(cameraId);
            Size[] supportedSizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    .getOutputSizes(ImageFormat.YUV_420_888);
            boolean resolutionSupported = false;
            if (supportedSizes != null) {
                for (Size size : supportedSizes) {
                    Log.d(TAG, "Supported size for camera " + cameraId + ": " + size.getWidth() + "x" + size.getHeight());
                    if (size.getWidth() == previewWidth && size.getHeight() == previewHeight) {
                        resolutionSupported = true;
                        break;
                    }
                }
            }
            if (!resolutionSupported) {
                Log.w(TAG, "Resolution " + previewWidth + "x" + previewHeight + " not supported for camera " + cameraId + ", falling back to 320x240");
                previewWidth = 320;
                previewHeight = 240;
            }

            synchronized (cameraLock) {
                manager.openCamera(cameraId, cameraStateCallback, cameraHandler);
            }
        } catch (CameraAccessException e) {
            if (retryCount < MAX_RETRIES) {
                Log.w(TAG, "Camera initialization failed for ID " + cameraId + ", retrying (" + (retryCount + 1) + "/" + MAX_RETRIES + ")", e);
                cameraHandler.postDelayed(() -> initializeCameraWithRetry(cameraId, retryCount + 1), RETRY_DELAY_MS);
            } else {
                Log.e(TAG, "Camera initialization failed after " + MAX_RETRIES + " retries for ID " + cameraId, e);
                stopSelf();
            }
        } catch (Exception e) {
            Log.e(TAG, "Unexpected error initializing camera " + cameraId, e);
            stopSelf();
        }
    }

    private void cleanupCameraResources() {
        Log.d(TAG, "Cleaning up camera resources");
        synchronized (cameraLock) {
            if (captureSession != null) {
                try {
                    captureSession.close();
                } catch (Exception e) {
                    Log.e(TAG, "Error closing capture session", e);
                }
                captureSession = null;
            }
            if (cameraDevice != null) {
                try {
                    cameraDevice.close();
                } catch (Exception e) {
                    Log.e(TAG, "Error closing camera device", e);
                }
                cameraDevice = null;
            }
            if (imageReader != null) {
                try {
                    imageReader.close();
                } catch (Exception e) {
                    Log.e(TAG, "Error closing image reader", e);
                }
                imageReader = null;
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
            Log.e(TAG, "Camera disconnected");
            synchronized (cameraLock) {
                camera.close();
                cameraDevice = null;
            }
        }

        @Override
        public void onError(CameraDevice camera, int error) {
            Log.e(TAG, "Camera error: " + error);
            synchronized (cameraLock) {
                camera.close();
                cameraDevice = null;
                stopSelf();
            }
        }
    };

    private final CameraCaptureSession.CaptureCallback captureCallback = new CameraCaptureSession.CaptureCallback() {
        @Override
        public void onCaptureCompleted(CameraCaptureSession session, CaptureRequest request, TotalCaptureResult result) {
            Log.d(TAG, "Capture completed for frame: " + result.getFrameNumber());
        }

        @Override
        public void onCaptureFailed(CameraCaptureSession session, CaptureRequest request, CaptureFailure failure) {
            Log.e(TAG, "Capture failed: reason=" + failure.getReason() + ", frameNumber=" + failure.getFrameNumber());
        }
    };

    private void startPreview() {
        synchronized (cameraLock) {
            if (cameraDevice == null) {
                Log.e(TAG, "Cannot start preview, camera device is null");
                return;
            }
            try {
                // Set up ImageReader with minimal buffers for low latency
                imageReader = ImageReader.newInstance(previewWidth, previewHeight, ImageFormat.YUV_420_888, 2);
                imageReader.setOnImageAvailableListener(reader -> {
                    long startTime = SystemClock.uptimeMillis();
                    Image image = reader.acquireLatestImage();
                    if (image == null) {
                        Log.e(TAG, "Null image received");
                        return;
                    }
                    try {
                        // Convert YUV_420_888 to NV21
                        byte[] nv21Data = yuv420888ToNv21(image);

                        // Convert NV21 to JPEG
                        YuvImage yuvImage = new YuvImage(nv21Data, ImageFormat.NV21, previewWidth, previewHeight, null);
                        Rect rect = new Rect(0, 0, previewWidth, previewHeight);
                        byteArrayOutputStream.reset();
                        yuvImage.compressToJpeg(rect, jpegQuality, byteArrayOutputStream);
                        byte[] jpegBytes = byteArrayOutputStream.toByteArray();
                        Log.d(TAG, "Frame captured, size: " + jpegBytes.length + " bytes, quality: " + jpegQuality + ", resolution: " + previewWidth + "x" + previewHeight);

                        // Update bandwidth
                        MainActivity.updateBandwidth(jpegBytes.length);
                        // Update fps counter
                        MainActivity.updateFrameCount();

                        // Apply frame delay
                        long compressionTime = SystemClock.uptimeMillis() - startTime;
                        if (frameDelayMs > 0 && frameDelayMs - compressionTime > 0) {
                            SystemClock.sleep(frameDelayMs - compressionTime);
                        }


                        if (mjpegStreamer != null) {
                            mjpegStreamer.streamJpeg(new ByteArrayInputStream(jpegBytes));
                            Log.d(TAG, "Frame sent to MjpegStreamer");
                        }
                    } catch (Exception e) {
                        Log.e(TAG, "Error processing frame", e);
                    } finally {
                        image.close();
                    }
                }, cameraHandler);

                // Start capture session
                captureSession = null;
                cameraDevice.createCaptureSession(
                        Arrays.asList(imageReader.getSurface()),
                        new CameraCaptureSession.StateCallback() {
                            @Override
                            public void onConfigured(CameraCaptureSession session) {
                                synchronized (cameraLock) {
                                    captureSession = session;
                                    try {
                                        CaptureRequest.Builder requestBuilder = cameraDevice.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                                        requestBuilder.addTarget(imageReader.getSurface());
                                        captureSession.setRepeatingRequest(requestBuilder.build(), captureCallback, cameraHandler);
                                        Log.d(TAG, "Camera capture session started");
                                    } catch (Exception e) {
                                        Log.e(TAG, "Failed to start capture session", e);
                                        stopSelf();
                                    }
                                }
                            }

                            @Override
                            public void onConfigureFailed(CameraCaptureSession session) {
                                Log.e(TAG, "Capture session configuration failed");
                                stopSelf();
                            }
                        }, cameraHandler);
            } catch (Exception e) {
                Log.e(TAG, "Failed to start preview", e);
                stopSelf();
            }
        }
    }

    private byte[] yuv420888ToNv21(Image image) {
        Image.Plane yPlane = image.getPlanes()[0];
        Image.Plane uPlane = image.getPlanes()[1];
        Image.Plane vPlane = image.getPlanes()[2];

        int width = image.getWidth();
        int height = image.getHeight();
        byte[] nv21 = new byte[width * height * 3 / 2];

        // Copy Y plane
        ByteBuffer yBuffer = yPlane.getBuffer();
        int yRowStride = yPlane.getRowStride();
        for (int row = 0; row < height; row++) {
            yBuffer.position(row * yRowStride);
            yBuffer.get(nv21, row * width, width);
        }

        // Interleave U and V planes (NV21 format: Y... VU...)
        int chromaRowStride = uPlane.getRowStride();
        int chromaPixelStride = uPlane.getPixelStride();
        int chromaHeight = height / 2;
        int chromaWidth = width / 2;
        ByteBuffer uBuffer = uPlane.getBuffer();
        ByteBuffer vBuffer = vPlane.getBuffer();
        int nv21UvOffset = width * height;

        for (int row = 0; row < chromaHeight; row++) {
            for (int col = 0; col < chromaWidth; col++) {
                int uPos = row * chromaRowStride + col * chromaPixelStride;
                int vPos = row * chromaRowStride + col * chromaPixelStride;
                nv21[nv21UvOffset++] = vBuffer.get(vPos); // VU order for NV21
                nv21[nv21UvOffset++] = uBuffer.get(uPos);
            }
        }

        return nv21;
    }

    @Override
    public void onDestroy() {
        Log.d(TAG, "Service onDestroy");
        cleanupCameraResources();
        if (httpServer != null) {
            httpServer.stop();
            httpServer = null;
        }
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
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "Camera Stream Service",
                    NotificationManager.IMPORTANCE_LOW
            );
            NotificationManager manager = getSystemService(NotificationManager.class);
            manager.createNotificationChannel(channel);
        }
    }

    private Notification buildNotification() {
        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Camera Stream")
                .setContentText("Streaming video in background")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build();
    }

    private class HttpServer extends NanoHTTPD {
        public HttpServer(int port) throws IOException {
            super(port);
            mjpegStreamer = new MjpegStreamer();
            Log.d(TAG, "HttpServer initialized");
        }

        @Override
        public Response serve(IHTTPSession session) {
            Log.d(TAG, "Serving HTTP request: " + session.getUri());
            return mjpegStreamer.getResponse();
        }
    }
}
