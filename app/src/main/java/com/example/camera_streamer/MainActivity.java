package com.example.camera_streamer;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.util.Log;
import android.util.Size;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;
import androidx.appcompat.app.AppCompatActivity;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.HashMap;
import java.util.Map;

public class MainActivity extends AppCompatActivity {
    private static final String TAG = "MainActivity";
    private static final int REQUEST_CAMERA_PERMISSION = 100;
    private Spinner cameraSpinner;
    private TextView qualityText;
    private SeekBar qualitySlider;
    private Spinner resolutionSpinner;
    private SeekBar fpsSlider;
    private TextView fpsText;
    private Button startButton;
    private Button stopButton;
    private TextView bandwidthText;
    private TextView urlText;
    private BandwidthGraphView bandwidthGraphView;
    private List<String> cameraIds;
    private List<String> cameraNames;
    private Map<String, List<Size>> cameraResolutions;
    private Handler bandwidthHandler;
    private Runnable bandwidthUpdater;
    private static long totalBytes = 0;
    private static long totalFrameCount = 0;
    private static long lastUpdateTime = 0;
    private boolean isStreaming = false;

    // Broadcast receiver to receive bandwidth updates from service
    public static void updateBandwidth(long frameSizeBytes) {
        totalBytes += frameSizeBytes;
    }
    public static void updateFrameCount() {
        totalFrameCount += 1;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        cameraSpinner = findViewById(R.id.camera_spinner);
        qualityText = findViewById(R.id.quality_text);
        qualitySlider = findViewById(R.id.quality_slider);
        resolutionSpinner = findViewById(R.id.resolution_spinner);
        fpsSlider = findViewById(R.id.fps_slider);
        fpsText = findViewById(R.id.fps_text);
        startButton = findViewById(R.id.start_button);
        stopButton = findViewById(R.id.stop_button);
        bandwidthText = findViewById(R.id.bandwidth_text);
        urlText = findViewById(R.id.url_text);
        bandwidthGraphView = findViewById(R.id.bandwidth_graph);

        // Initialize camera list and resolutions
        cameraIds = new ArrayList<>();
        cameraNames = new ArrayList<>();
        cameraResolutions = new HashMap<>();
        populateCameraList();

        // Set up camera spinner and select index 0
        ArrayAdapter<String> cameraAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, cameraNames);
        cameraAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        cameraSpinner.setAdapter(cameraAdapter);
        if (!cameraIds.isEmpty()) {
            cameraSpinner.setSelection(0); // Default to first camera (typically main rear)
        }

        // Set up quality slider
        qualitySlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                qualityText.setText("Quality: " + (progress));
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}



            public void onStopTrackingTouch(SeekBar seekBar) {
                if (isStreaming) {
                    updateStreamSettings();
                }
            }
        });

        // Set up resolution spinner
        updateResolutionSpinner();

        // Update resolution spinner when camera changes
        cameraSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateResolutionSpinner();
                if (isStreaming) {
                    updateStreamSettings();
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
                updateResolutionSpinner();
            }
        });

        // Update resolution when changed
        resolutionSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (isStreaming) {
                    updateStreamSettings();
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        // Set up FPS slider
        fpsSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                if (progress == 121) {
                    fpsText.setText("FPS: Max");
                } else {
                    fpsText.setText("FPS: " + (progress));
                }

            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {}

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
                if (isStreaming) {
                    updateStreamSettings();
                }
            }
        });

        // Display stream URL
        String ipAddress = getIpAddress();
        urlText.setText("Stream URL: http://" + ipAddress + ":8080/");

        // Initialize bandwidth updater
        bandwidthHandler = new Handler(Looper.getMainLooper());
        bandwidthUpdater = new Runnable() {
            @Override
            public void run() {
                long currentTime = System.currentTimeMillis();
                if (lastUpdateTime > 0) {
                    double seconds = (currentTime - lastUpdateTime) / 1000.0;
                    double bandwidthKbps = (totalBytes * 8.0 / seconds) / 1000.0; // Convert bytes to kbps
                    int fps = seconds > 0 ? (int) (totalFrameCount / seconds) : 0; // FPS = frames / seconds
                    bandwidthText.setText(String.format("Bandwidth: %.2f KB/s   FPS: %d", bandwidthKbps / 8.0, fps));
                    bandwidthGraphView.addDataPoint((float) (bandwidthKbps / 8.0));
                    totalBytes = 0; // Reset for next interval
                    totalFrameCount = 0; // Reset for next interval
                }
                lastUpdateTime = currentTime;
                bandwidthHandler.postDelayed(this, 1000); // Update every second
            }
        };
        bandwidthHandler.post(bandwidthUpdater);

        startButton.setOnClickListener(v -> {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(this, Manifest.permission.INTERNET) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA, Manifest.permission.INTERNET}, 100);
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, new String[]{Manifest.permission.CAMERA}, REQUEST_CAMERA_PERMISSION);
            } else {
                startStreaming();
            }
        });

        stopButton.setOnClickListener(v -> {
            stopStreaming();
        });
    }

    private String getIpAddress() {
        WifiManager wifiManager = (WifiManager) getSystemService(Context.WIFI_SERVICE);
        int ip = wifiManager.getConnectionInfo().getIpAddress();
        return ip == 0 ? "127.0.0.1" : Formatter.formatIpAddress(ip); // Fallback to localhost if no IP
    }

    private void populateCameraList() {
        CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        try {
            String[] cameraIdList = manager.getCameraIdList();
            // Ensure main rear camera (ID "0") is first
            List<String> sortedCameraIds = new ArrayList<>(Arrays.asList(cameraIdList));
            Collections.sort(sortedCameraIds, (a, b) -> {
                if (a.equals("0")) return -1; // Prioritize ID "0"
                if (b.equals("0")) return 1;
                return a.compareTo(b);
            });

            for (String cameraId : sortedCameraIds) {
                CameraCharacteristics characteristics = manager.getCameraCharacteristics(cameraId);
                Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
                float[] focalLengths = characteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                Rect sensorSize = characteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                String cameraName = "Camera " + cameraId;

                // Log camera details for debugging
                Log.d(TAG, "Camera " + cameraId + ": facing=" + facing + ", focal lengths=" + Arrays.toString(focalLengths) + ", sensor size=" + sensorSize);

                // Get supported resolutions
                Size[] supportedSizes = characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        .getOutputSizes(ImageFormat.YUV_420_888);
                List<Size> resolutions = new ArrayList<>();
                if (supportedSizes != null) {
                    for (Size size : supportedSizes) {
                        resolutions.add(size);
                    }
                    // Sort resolutions by area (ascending)
                    Collections.sort(resolutions, (a, b) -> Integer.compare(a.getWidth() * a.getHeight(), b.getWidth() * b.getHeight()));
                    if (resolutions.isEmpty()) {
                        resolutions.add(new Size(1080, 720)); // Fallback
                    }
                    Log.d(TAG, "Camera " + cameraId + " resolutions: " + resolutions);
                } else {
                    resolutions.add(new Size(1080, 720)); // Fallback
                    Log.w(TAG, "No supported resolutions for camera " + cameraId + ", using fallback 1080x720");
                }
                cameraResolutions.put(cameraId, resolutions);

                // Check for logical multi-camera (wide-angle may be a physical camera)
                String[] physicalCameraIds = characteristics.getPhysicalCameraIds().toArray(new String[0]);
                if (physicalCameraIds.length > 0) {
                    // Logical camera with physical IDs
                    for (String physicalId : physicalCameraIds) {
                        CameraCharacteristics physicalCharacteristics = manager.getCameraCharacteristics(physicalId);
                        float[] physicalFocalLengths = physicalCharacteristics.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS);
                        Rect physicalSensorSize = physicalCharacteristics.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE);
                        float minFocalLength = physicalFocalLengths != null && physicalFocalLengths.length > 0 ? physicalFocalLengths[0] : Float.MAX_VALUE;
                        boolean isWideAngle = minFocalLength < 7.0f || (physicalSensorSize != null && physicalSensorSize.width() > 2000);
                        Log.d(TAG, "Physical camera " + physicalId + ": focal lengths=" + Arrays.toString(physicalFocalLengths) + ", sensor size=" + physicalSensorSize);
                        cameraIds.add(physicalId);
                        String physicalName = isWideAngle ?
                                "Wide-Angle Camera (ID: " + physicalId + ")" :
                                "Camera (ID: " + physicalId + ")";
                        cameraNames.add(physicalName);
                        // Add resolutions for physical camera
                        Size[] physicalSizes = physicalCharacteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                                .getOutputSizes(ImageFormat.YUV_420_888);
                        List<Size> physicalResolutions = new ArrayList<>();
                        if (physicalSizes != null) {
                            for (Size size : physicalSizes) {
                                if (size.getWidth() <= 1920 && size.getHeight() <= 1080) {
                                    physicalResolutions.add(size);
                                }
                            }
                            Collections.sort(physicalResolutions, (a, b) -> Integer.compare(a.getWidth() * a.getHeight(), b.getWidth() * b.getHeight()));
                            if (physicalResolutions.isEmpty()) {
                                physicalResolutions.add(new Size(1080, 720));
                            }
                            Log.d(TAG, "Physical camera " + physicalId + " resolutions: " + physicalResolutions);
                        } else {
                            physicalResolutions.add(new Size(1080, 720));
                            Log.w(TAG, "No supported resolutions for physical camera " + physicalId + ", using fallback 1080x720");
                        }
                        cameraResolutions.put(physicalId, physicalResolutions);
                        Log.d(TAG, "Added physical camera: " + physicalName);
                    }
                }

                // Add standalone cameras
                float minFocalLength = focalLengths != null && focalLengths.length > 0 ? focalLengths[0] : Float.MAX_VALUE;
                boolean isWideAngle = minFocalLength < 7.0f || (sensorSize != null && sensorSize.width() > 2000);
                if (facing != null && physicalCameraIds.length == 0) {
                    switch (facing) {
                        case CameraCharacteristics.LENS_FACING_FRONT:
                            cameraName = "Front Camera (ID: " + cameraId + ")";
                            break;
                        case CameraCharacteristics.LENS_FACING_BACK:
                            cameraName = isWideAngle ?
                                    "Wide-Angle Camera (ID: " + cameraId + ")" :
                                    "Back Camera (ID: " + cameraId + ")";
                            break;
                        case CameraCharacteristics.LENS_FACING_EXTERNAL:
                            cameraName = "External Camera (ID: " + cameraId + ")";
                            break;
                    }
                    cameraIds.add(cameraId);
                    cameraNames.add(cameraName);
                    Log.d(TAG, "Added camera: " + cameraName);
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error listing cameras", e);
            Toast.makeText(this, "Failed to list cameras", Toast.LENGTH_SHORT).show();
        }
    }

    private void updateResolutionSpinner() {
        int selectedPosition = cameraSpinner.getSelectedItemPosition();
        List<String> resolutionStrings = new ArrayList<>();
        if (selectedPosition >= 0 && selectedPosition < cameraIds.size()) {
            String selectedCameraId = cameraIds.get(selectedPosition);
            List<Size> resolutions = cameraResolutions.getOrDefault(selectedCameraId, new ArrayList<>());
            for (Size size : resolutions) {
                resolutionStrings.add(size.getWidth() + "x" + size.getHeight());
            }
        }
        if (resolutionStrings.isEmpty()) {
            resolutionStrings.add("1080x720"); // Fallback
            Log.w(TAG, "No resolutions available, using fallback 1080x720");
        }
        ArrayAdapter<String> resolutionAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, resolutionStrings);
        resolutionAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        resolutionSpinner.setAdapter(resolutionAdapter);
        // Select 320x240 if available, else first resolution
        for (int i = 0; i < resolutionStrings.size(); i++) {
            if (resolutionStrings.get(i).equals("1080x720")) {
                resolutionSpinner.setSelection(i);
                break;
            }
        }
    }

    private void startStreaming() {
        int selectedPosition = cameraSpinner.getSelectedItemPosition();
        if (selectedPosition < 0 || selectedPosition >= cameraIds.size()) {
            Toast.makeText(this, "Please select a camera", Toast.LENGTH_SHORT).show();
            return;
        }
        // Get JPEG quality
        int jpegQuality = qualitySlider.getProgress();
        // Get resolution
        String resolution = resolutionSpinner.getSelectedItem() != null ? resolutionSpinner.getSelectedItem().toString() : "1080x720";
        String[] resolutionParts = resolution.split("x");
        int width = Integer.parseInt(resolutionParts[0]);
        int height = Integer.parseInt(resolutionParts[1]);
        // Get FPS
        int fps = fpsSlider.getProgress();
        int frameDelayMs = fps == 121 ? 0 : 1000 / fps; // 0 for Max, else 1000/FPS

        String selectedCameraId = cameraIds.get(selectedPosition);
        Log.d(TAG, "Starting stream with camera ID: " + selectedCameraId + ", quality: " + jpegQuality + ", resolution: " + width + "x" + height + ", frameDelayMs: " + frameDelayMs);
        Intent intent = new Intent(this, CameraStreamService.class);
        intent.setAction("START_STREAM");
        intent.putExtra("CAMERA_ID", selectedCameraId);
        intent.putExtra("JPEG_QUALITY", jpegQuality);
        intent.putExtra("PREVIEW_WIDTH", width);
        intent.putExtra("PREVIEW_HEIGHT", height);
        intent.putExtra("FRAME_DELAY_MS", frameDelayMs);
        intent.putExtra("UDP_PORT", 5000);

        startForegroundService(intent);
        isStreaming = true;
        Toast.makeText(this, "Streaming started", Toast.LENGTH_SHORT).show();
    }

    private void updateStreamSettings() {
        int selectedPosition = cameraSpinner.getSelectedItemPosition();
        if (selectedPosition < 0 || selectedPosition >= cameraIds.size()) {
            Toast.makeText(this, "Please select a camera", Toast.LENGTH_SHORT).show();
            return;
        }
        // Get JPEG quality
        int jpegQuality = qualitySlider.getProgress();
        // Get resolution
        String resolution = resolutionSpinner.getSelectedItem() != null ? resolutionSpinner.getSelectedItem().toString() : "320x240";
        String[] resolutionParts = resolution.split("x");
        int width = Integer.parseInt(resolutionParts[0]);
        int height = Integer.parseInt(resolutionParts[1]);
        // Get FPS
        int fps = fpsSlider.getProgress();
        int frameDelayMs = fps == 121 ? 0 : 1000 / (fps + 1); // 0 for Max, else 1000/FPS

        String selectedCameraId = cameraIds.get(selectedPosition);
        Log.d(TAG, "Updating stream with camera ID: " + selectedCameraId + ", quality: " + jpegQuality + ", resolution: " + width + "x" + height + ", frameDelayMs: " + frameDelayMs);
        Intent intent = new Intent(this, CameraStreamService.class);
        intent.setAction("UPDATE_STREAM");
        intent.putExtra("CAMERA_ID", selectedCameraId);
        intent.putExtra("JPEG_QUALITY", jpegQuality);
        intent.putExtra("PREVIEW_WIDTH", width);
        intent.putExtra("PREVIEW_HEIGHT", height);
        intent.putExtra("FRAME_DELAY_MS", frameDelayMs);
        intent.putExtra("UDP_PORT", 5000);
        startService(intent);
        Toast.makeText(this, "Stream settings updated", Toast.LENGTH_SHORT).show();
    }

    private void stopStreaming() {
        Intent intent = new Intent(this, CameraStreamService.class);
        intent.setAction("STOP_STREAM");
        startService(intent);
        isStreaming = false;
        Log.d(TAG, "Streaming stopped");
        Toast.makeText(this, "Streaming stopped", Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_CAMERA_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                startStreaming();
            } else {
                Toast.makeText(this, "Camera permission denied", Toast.LENGTH_SHORT).show();
            }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        bandwidthHandler.removeCallbacks(bandwidthUpdater);
        if (isStreaming) {
            stopStreaming();
        }
    }
}
