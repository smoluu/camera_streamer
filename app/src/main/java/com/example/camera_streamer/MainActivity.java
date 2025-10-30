package com.example.camera_streamer;

import android.Manifest;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.net.TrafficStats;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.format.Formatter;
import android.util.Log;
import android.util.Size;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Toast;

import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.AppCompatSpinner;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.slider.Slider;
import com.google.android.material.textview.MaterialTextView;
import com.google.android.material.textfield.TextInputEditText;

import org.json.JSONException;
import org.json.JSONObject;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends AppCompatActivity {
    private static final String TAG = "MainActivity";
    private static final int REQUEST_CAMERA_PERMISSION = 100;
    private AppCompatSpinner cameraSpinner;
    private AppCompatSpinner streamTypeSpinner;
    private MaterialTextView bitrateText;
    private Slider bitrateSlider;
    private AppCompatSpinner resolutionSpinner;
    private Slider fpsSlider;
    private MaterialTextView fpsText;
    private MaterialButton startButton;
    private MaterialButton stopButton;
    private MaterialTextView urlText;
    private TextInputEditText portInput;
    private CameraBandwithFpsGraphView cameraBandwithFpsGraphView;
    private NetworkBandwidthGraphView networkBandwidthGraphView;
    private BatteryStatusGraphView batteryStatusGraphView;
    private List<String> cameraIds;
    private List<String> resStrings = new ArrayList<>();
    private List<String> cameraNames;
    private Map<String, List<Size>> cameraResolutions;
    private Handler bandwidthFpsHandler;
    private Runnable bandwidthFpsUpdater;
    private long lastNetworkUpdateTime = 0;
    private long lastRx = 0;
    private long lastTx = 0;
    private float avgRx = 0f;
    private float avgTx = 0f;
    private static long totalBytes = 0;
    private static long totalFrameCount = 0;
    private static long lastUpdateTime = 0;
    private boolean isStreaming = false;
    private ArrayList<String> streamTypes = new ArrayList<String>() { { add("RTSP"); add("MJPEG");}};
    private long lastTextUpdateTime;
    private int selectedCameraIndex = 0;
    private String streamType;
    private BroadcastReceiver batteryReceiver;
    private ArrayAdapter<String> resolutionAdapter;


    // Called by CameraStreamService to update bandwidth
    public static void updateBandwidth(long frameSizeBytes) {
        totalBytes += frameSizeBytes;
    }

    public static void updateFrameCount() {
        totalFrameCount += 1;
    }

    private void updateStartButtonColor(boolean serverRunning) {
        if (serverRunning) {
            startButton.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#FF616161"))); // gray
        } else {
            startButton.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#FF313131"))); // light_gray
        }
    }

    private Handler networkHandler;
    private Runnable networkUpdater;

    // Helper to snap slider value to valid step
    private float snapToStep(float value, float valueFrom, float stepSize) {
        if (stepSize <= 0) return value;
        return valueFrom + Math.round((value - valueFrom) / stepSize) * stepSize;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        cameraSpinner = findViewById(R.id.camera_spinner);
        streamTypeSpinner = findViewById(R.id.streamtype_spinner);
        bitrateText = findViewById(R.id.bitrate_text);
        bitrateSlider = findViewById(R.id.bitrate_slider);
        resolutionSpinner = findViewById(R.id.resolution_spinner);
        fpsSlider = findViewById(R.id.fps_slider);
        fpsText = findViewById(R.id.fps_text);
        startButton = findViewById(R.id.start_button);
        stopButton = findViewById(R.id.stop_button);
        portInput = findViewById(R.id.port_input);
        cameraBandwithFpsGraphView = findViewById(R.id.camera_bandwidth_fps_graph);
        networkBandwidthGraphView = findViewById(R.id.network_bandwidth_graph);
        batteryStatusGraphView = findViewById(R.id.battery_status_graph);

        // Start the BatteryMonitorService
        startService(new Intent(this, BatteryMonitorService.class));
        // Set up BroadcastReceiver
        batteryReceiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                float currentmA = intent.getFloatExtra("current_mA", -1);
                String status = String.format("CD: %.2f mA", currentmA);
                batteryStatusGraphView.setOverlayText(status);
                batteryStatusGraphView.addSample(currentmA);
            }
        };
        // Register receiver
        LocalBroadcastManager.getInstance(this).registerReceiver(
        batteryReceiver, new IntentFilter(BatteryMonitorService.getBatteryUpdate()));

        cameraIds = new ArrayList<>();
        cameraNames = new ArrayList<>();
        cameraResolutions = new HashMap<>();
        populateCameraList();

        // Populate streamType spinner

        ArrayAdapter<String> streamTypeAdapter = new ArrayAdapter<>(
                this,
                android.R.layout.simple_spinner_item,
                streamTypes
        );
        streamTypeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        streamTypeSpinner.setAdapter(streamTypeAdapter);
        streamTypeSpinner.setSelection(0);
        streamTypeSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, android.view.View view, int position, long id) {
                streamType = parent.getItemAtPosition(position).toString();
                if (isStreaming) updateStreamSettings();
                saveCameraSettings();
            }
            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        // Populate camera spinner
        ArrayAdapter<String> cameraAdapter = new ArrayAdapter<>(
                this,
                android.R.layout.simple_spinner_item,
                cameraNames
        );
        cameraAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        cameraSpinner.setAdapter(cameraAdapter);
        if (!cameraIds.isEmpty()) {
            cameraSpinner.setSelection(0);
            selectedCameraIndex = 0;
        }
        cameraSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, android.view.View view, int position, long id) {
                selectedCameraIndex = position;
                updateResolutionSpinner();
                if (isStreaming) updateStreamSettings();
                saveCameraSettings();
            }
            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        // Populate port spinner
        ArrayAdapter<String> portAdapter = new ArrayAdapter<>(
                this,
                android.R.layout.simple_spinner_item
        );


        // Bitrate slider
        bitrateSlider.addOnChangeListener((slider, value, fromUser) -> {
            bitrateText.setText("Bitrate: " + (int) value + " KBit/s");
        });
        bitrateSlider.addOnSliderTouchListener(new Slider.OnSliderTouchListener() {
            @Override
            public void onStartTrackingTouch(Slider slider) {}
            @Override
            public void onStopTrackingTouch(Slider slider) {
                if (isStreaming) updateStreamSettings();
                saveCameraSettings();
            }
        });

        // Populate resolution spinner
        resolutionAdapter = new ArrayAdapter<>(
                this,
                android.R.layout.simple_spinner_item,
                resStrings
        );
        resolutionAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        resolutionSpinner.setAdapter(resolutionAdapter);
        resolutionSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, android.view.View view, int position, long id) {
                if (isStreaming) updateStreamSettings();
                saveCameraSettings();
            }
            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });

        // FPS slider
        fpsSlider.addOnChangeListener((slider, value, fromUser) -> {
            fpsText.setText("FPS: " + (int) value);
        });
        fpsSlider.addOnSliderTouchListener(new Slider.OnSliderTouchListener() {
            @Override
            public void onStartTrackingTouch(Slider slider) {}
            @Override
            public void onStopTrackingTouch(Slider slider) {
                if (isStreaming) updateStreamSettings();
                saveCameraSettings();
            }
        });

        // Bandwidth and FPS graph update
        bandwidthFpsHandler = new Handler(Looper.getMainLooper());
        bandwidthFpsUpdater = new Runnable() {
            long lastTextUpdateTime = System.currentTimeMillis();
            double accumulatedBytes = 0;
            int accumulatedFrames = 0;
            float smoothBandwidth = 0f;

            @Override
            public void run() {
                long now = System.currentTimeMillis();
                double deltaSec = (now - lastUpdateTime) / 1000.0;
                if (deltaSec <= 0) deltaSec = 0.001;

                double kbpsInstant = (totalBytes * 8.0 / deltaSec) / 1000.0;
                smoothBandwidth = smoothValue(smoothBandwidth, (float) kbpsInstant, 0.2f);
                cameraBandwithFpsGraphView.addSample(smoothBandwidth);

                accumulatedBytes += totalBytes;
                accumulatedFrames += totalFrameCount;

                if (now - lastTextUpdateTime >= 1000) {
                    double seconds = (now - lastTextUpdateTime) / 1000.0;
                    double avgKbps = (accumulatedBytes * 8.0 / seconds) / 1000.0;
                    int avgFps = (int)(accumulatedFrames / seconds);
                    cameraBandwithFpsGraphView.setOverlayText(
                            String.format("BW: %.2f kbit/s\nFPS: %d", avgKbps, avgFps)
                    );
                    accumulatedBytes = 0;
                    accumulatedFrames = 0;
                    lastTextUpdateTime = now;
                }

                totalBytes = 0;
                totalFrameCount = 0;
                lastUpdateTime = now;
                bandwidthFpsHandler.postDelayed(this, 100);
            }
        };
        bandwidthFpsHandler.post(bandwidthFpsUpdater);

        // Network bandwidth update
        lastRx = TrafficStats.getTotalRxBytes();
        lastTx = TrafficStats.getTotalTxBytes();
        lastNetworkUpdateTime = System.currentTimeMillis();
        lastTextUpdateTime = System.currentTimeMillis();

        networkHandler = new Handler(Looper.getMainLooper());
        networkUpdater = new Runnable() {
            long accumulatedRx = 0;
            long accumulatedTx = 0;

            @Override
            public void run() {
                long now = System.currentTimeMillis();
                long nowRx = TrafficStats.getTotalRxBytes();
                long nowTx = TrafficStats.getTotalTxBytes();

                long deltaRx = nowRx - lastRx;
                long deltaTx = nowTx - lastTx;

                float deltaTimeSec = (now - lastNetworkUpdateTime) / 1000f;
                if (deltaTimeSec <= 0f) deltaTimeSec = 0.001f;

                float rxKbpsGraph = (deltaRx * 8f / 1000f) / deltaTimeSec;
                float txKbpsGraph = (deltaTx * 8f / 1000f) / deltaTimeSec;

                if (avgRx == 0f) avgRx = rxKbpsGraph;
                if (avgTx == 0f) avgTx = txKbpsGraph;

                avgRx = smoothValue(avgRx, rxKbpsGraph, 0.2f);
                avgTx = smoothValue(avgTx, txKbpsGraph, 0.2f);

                networkBandwidthGraphView.addSample(avgTx, avgRx);

                accumulatedRx += deltaRx;
                accumulatedTx += deltaTx;

                if (now - lastTextUpdateTime >= 1000) {
                    float textDeltaSec = (now - lastTextUpdateTime) / 1000f;
                    float rxKbpsText = (accumulatedRx * 8f / 1000f) / textDeltaSec;
                    float txKbpsText = (accumulatedTx * 8f / 1000f) / textDeltaSec;

                    networkBandwidthGraphView.setOverlayText(
                            String.format("U: %.0f kbit/s\nD: %.0f kbit/s", txKbpsText, rxKbpsText)
                    );

                    accumulatedRx = 0;
                    accumulatedTx = 0;
                    lastTextUpdateTime = now;
                }

                lastRx = nowRx;
                lastTx = nowTx;
                lastNetworkUpdateTime = now;
                networkHandler.postDelayed(this, 100);
            }
        };
        networkHandler.post(networkUpdater);

        // Start and stop buttons
        startButton.setOnClickListener(v -> {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(this, Manifest.permission.INTERNET) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.CAMERA, Manifest.permission.INTERNET}, REQUEST_CAMERA_PERMISSION);
            } else {
                startStreaming();
            }
        });

        stopButton.setOnClickListener(v -> stopStreaming());

        // Load settings from shared preferences
        loadCameraSettings();
    }

    private String getIpAddress() {
        WifiManager wifiManager = (WifiManager) getSystemService(Context.WIFI_SERVICE);
        int ip = wifiManager.getConnectionInfo().getIpAddress();
        return ip == 0 ? "127.0.0.1" : Formatter.formatIpAddress(ip);
    }

    private void populateCameraList() {
        CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        try {
            MediaCodecInfo.CodecCapabilities codecCaps = null;
            MediaCodecInfo[] codecInfos = new MediaCodecList(MediaCodecList.REGULAR_CODECS).getCodecInfos();
            for (MediaCodecInfo codecInfo : codecInfos) {
                if (!codecInfo.isEncoder()) continue;
                for (String type : codecInfo.getSupportedTypes()) {
                    if (type.equalsIgnoreCase("video/avc")) {
                        codecCaps = codecInfo.getCapabilitiesForType(type);
                        break;
                    }
                }
                if (codecCaps != null) break;
            }

            MediaCodecInfo.VideoCapabilities videoCaps = null;
            if (codecCaps != null) {
                videoCaps = codecCaps.getVideoCapabilities();
            }

            String[] ids = manager.getCameraIdList();
            List<String> sortedIds = new ArrayList<>(Arrays.asList(ids));
            Collections.sort(sortedIds, (a, b) -> {
                if (a.equals("0")) return -1;
                if (b.equals("0")) return 1;
                return a.compareTo(b);
            });

            for (String id : sortedIds) {
                CameraCharacteristics c = manager.getCameraCharacteristics(id);
                Integer facing = c.get(CameraCharacteristics.LENS_FACING);
                Size[] sizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                        .getOutputSizes(MediaCodec.class);

                List<Size> res = new ArrayList<>();
                if (sizes != null) {
                    for (Size s : sizes) {
                        if (videoCaps != null && videoCaps.isSizeSupported(s.getWidth(), s.getHeight())) {
                            res.add(s);
                        }
                    }
                }
                if (res.isEmpty()) {
                    res.add(new Size(640, 480));
                }

                Collections.sort(res, Comparator.comparingInt(a -> a.getWidth() * a.getHeight()));
                cameraResolutions.put(id, res);

                String name = "Camera " + id;
                if (facing != null) {
                    if (facing == CameraCharacteristics.LENS_FACING_BACK)
                        name = "Back Camera (ID: " + id + ")";
                    if (facing == CameraCharacteristics.LENS_FACING_FRONT)
                        name = "Front Camera (ID: " + id + ")";
                }
                cameraIds.add(id);
                cameraNames.add(name);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error listing cameras", e);
            Toast.makeText(this, "Failed to list cameras", Toast.LENGTH_SHORT).show();
        }
    }

    private void updateResolutionSpinner() {
        resStrings.clear();
        if (selectedCameraIndex >= 0 && selectedCameraIndex < cameraIds.size()) {
            String camId = cameraIds.get(selectedCameraIndex);
            for (Size s : cameraResolutions.getOrDefault(camId, new ArrayList<>())) {
                resStrings.add(s.getWidth() + "x" + s.getHeight());
            }
        }
        if (resStrings.isEmpty()) resStrings.add("640x480");

        resolutionAdapter.notifyDataSetChanged();
    }

    private void startStreaming() {
        if (selectedCameraIndex < 0 || selectedCameraIndex >= cameraIds.size()) {
            Toast.makeText(this, "Please select a camera", Toast.LENGTH_SHORT).show();
            return;
        }
        if (isStreaming) {
            Toast.makeText(this, "Already streaming", Toast.LENGTH_SHORT).show();
            return;
        }

        String cameraId = cameraIds.get(selectedCameraIndex);
        String res = resolutionSpinner.getSelectedItem().toString();
        String streamType = streamTypeSpinner.getSelectedItem().toString();
        String portStr = portInput.getText().toString().trim();
        if (portStr.isEmpty()) portStr = "8554"; // fallback
        int port;
        try {
            port = Integer.parseInt(portStr);
        } catch (NumberFormatException e) {
            Toast.makeText(this, "Invalid port number", Toast.LENGTH_SHORT).show();
            return;
        }
        if(port > 65535 || port <= 0) {
            Toast.makeText(this, "Invalid port number try 0-65535", Toast.LENGTH_SHORT).show();
            return;
        }

        String[] parts = res.split("x");
        int width = Integer.parseInt(parts[0]);
        int height = Integer.parseInt(parts[1]);
        updateStartButtonColor(true);

        int fps = (int) fpsSlider.getValue();
        int bitrate = (int) bitrateSlider.getValue();

        Intent intent = new Intent(this, CameraStreamService.class);
        intent.setAction("START_STREAM");
        intent.putExtra("CAMERA_ID", cameraId);
        intent.putExtra("STREAM_TYPE", streamType);
        intent.putExtra("BITRATE", bitrate);
        intent.putExtra("PREVIEW_WIDTH", width);
        intent.putExtra("PREVIEW_HEIGHT", height);
        intent.putExtra("FPS", fps);
        intent.putExtra("PORT", port);
        startForegroundService(intent);

        isStreaming = true;
        Toast.makeText(this, "Streaming started", Toast.LENGTH_SHORT).show();
    }

    private void saveCameraSettings() {
        try {
            JSONObject obj = new JSONObject();
            obj.put("cameraId", cameraIds.get(selectedCameraIndex));
            Object resItem = resolutionSpinner.getSelectedItem();
            String resolution = (resItem != null) ? resItem.toString() : "640x480";
            obj.put("resolution", resolution);
            obj.put("streamType", streamTypeSpinner.getSelectedItem().toString());
            obj.put("fps", (int) fpsSlider.getValue());
            obj.put("bitrate", (int) bitrateSlider.getValue());
            obj.put("port", portInput.getText().toString().trim());


            getSharedPreferences("camera_settings", Context.MODE_PRIVATE)
                    .edit()
                    .putString("settings_json", obj.toString())
                    .apply();
        } catch (JSONException e) {
            e.printStackTrace();
        }
    }

    private void loadCameraSettings() {
        SharedPreferences prefs = getSharedPreferences("camera_settings", Context.MODE_PRIVATE);
        String json = prefs.getString("settings_json", null);
        if (json == null) return;

        try {
            JSONObject obj = new JSONObject(json);
            String cameraId = obj.getString("cameraId");
            String resolution = obj.getString("resolution");
            String streamType = obj.getString("streamType");
            int fps = obj.getInt("fps");
            int bitrate = obj.getInt("bitrate");
            int port = obj.optInt("port", 8554);

            // Snap bitrate to valid step
            bitrateSlider.setValue(bitrate);
            bitrateText.setText("Bitrate: " + (int) bitrate + " KBit/s");

            fpsSlider.setValue(fps);
            portInput.setText(String.format("%d", port));

            ArrayAdapter<CharSequence> streamTypeAdapter = (ArrayAdapter<CharSequence>) streamTypeSpinner.getAdapter();
            int streamTypePos = streamTypeAdapter.getPosition(streamType);
            if (streamTypePos >= 0) streamTypeSpinner.setSelection(streamTypePos);


            int camPos = cameraIds.indexOf(cameraId);
            if (camPos >= 0) {
                selectedCameraIndex = camPos;
                cameraSpinner.setSelection(camPos, false);
                updateResolutionSpinner();
                ArrayAdapter<String> resolutionAdapter = (ArrayAdapter<String>) resolutionSpinner.getAdapter();
                int resPos = resolutionAdapter.getPosition(resolution);
                resolutionSpinner.setSelection(resPos);
            }
        } catch (JSONException e) {
            e.printStackTrace();
        }
    }

    private void updateStreamSettings() {
        if (selectedCameraIndex < 0 || selectedCameraIndex >= cameraIds.size()) return;

        String cameraId = cameraIds.get(selectedCameraIndex);
        String res = resolutionSpinner.getSelectedItem().toString();
        String streamType = streamTypeSpinner.getSelectedItem().toString();
        String portStr = portInput.getText().toString().trim();
        if (portStr.isEmpty()) portStr = "8554";
        int port;
        try {
            port = Integer.parseInt(portStr);
        } catch (NumberFormatException e) {
            Toast.makeText(this, "Invalid port number", Toast.LENGTH_SHORT).show();
            return;
        }

        String[] parts = res.split("x");
        int width = Integer.parseInt(parts[0]);
        int height = Integer.parseInt(parts[1]);
        int fps = (int) fpsSlider.getValue();
        int bitrate = (int) bitrateSlider.getValue();

        Intent intent = new Intent(this, CameraStreamService.class);
        intent.setAction("UPDATE_STREAM");
        intent.putExtra("CAMERA_ID", cameraId);
        intent.putExtra("STREAM_TYPE", streamType);
        intent.putExtra("BITRATE", bitrate);
        intent.putExtra("PREVIEW_WIDTH", width);
        intent.putExtra("PREVIEW_HEIGHT", height);
        intent.putExtra("FPS", fps);
        intent.putExtra("PORT", port);
        startService(intent);

        Toast.makeText(this, "Stream settings updated", Toast.LENGTH_SHORT).show();
    }

    private void stopStreaming() {
        Intent intent = new Intent(this, CameraStreamService.class);
        intent.setAction("STOP_STREAM");
        startService(intent);
        isStreaming = false;
        updateStartButtonColor(false);
        Toast.makeText(this, "Streaming stopped", Toast.LENGTH_SHORT).show();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_CAMERA_PERMISSION) {
            if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
                //startStreaming();
            } else {
                Toast.makeText(this, "Camera permission denied", Toast.LENGTH_SHORT).show();
            }
        }
    }

    private float smoothValue(float oldAvg, float newValue, float alpha) {
        return oldAvg + alpha * (newValue - oldAvg);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        LocalBroadcastManager.getInstance(this).unregisterReceiver(batteryReceiver);
        stopService(new Intent(this, BatteryMonitorService.class));
        bandwidthFpsHandler.removeCallbacks(bandwidthFpsUpdater);
        networkHandler.removeCallbacks(networkUpdater);
        if (isStreaming) stopStreaming();
    }

    public ArrayList<String> getStreamTypes() {
        return streamTypes;
    }

    public void setStreamTypes(ArrayList<String> streamTypes) {
        this.streamTypes = streamTypes;
    }
}