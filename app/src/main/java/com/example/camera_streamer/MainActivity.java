package com.example.camera_streamer;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public class MainActivity extends AppCompatActivity {
    private static final String TAG = "MainActivity";
    private static final int REQUEST_CAMERA_PERMISSION = 100;
    private Spinner cameraSpinner;
    private TextView bitrateText;
    private SeekBar bitrateSlider;
    private Spinner resolutionSpinner;
    private SeekBar fpsSlider;
    private TextView fpsText;
    public Button startButton;
    private Button stopButton;
    private Spinner streamTypeSpinner;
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
    private String streamType;

    // Called by CameraStreamService to update bandwidth
    public static void updateBandwidth(long frameSizeBytes) {
        totalBytes += frameSizeBytes;
    }
    public static void updateFrameCount() {
        totalFrameCount += 1;
    }
    private void updateStartButtonColor(boolean serverRunning) {
        if (serverRunning) {
            startButton.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#5bff2e")));
        } else {
            startButton.setBackgroundTintList(ColorStateList.valueOf(Color.parseColor("#CCCCCCCC")));
        }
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
        bandwidthText = findViewById(R.id.bandwidth_text);
        urlText = findViewById(R.id.url_text);
        bandwidthGraphView = findViewById(R.id.bandwidth_graph);

        cameraIds = new ArrayList<>();
        cameraNames = new ArrayList<>();
        cameraResolutions = new HashMap<>();
        populateCameraList();

        // populate streamType spinner
        ArrayList<String> streamTypes = new ArrayList<>();
        streamTypes.add("RTSP");
        streamTypes.add("MJPEG");
        ArrayAdapter<String> streamTypeAdapter = new ArrayAdapter<>(
                this,
                android.R.layout.simple_spinner_item,
                streamTypes
        );
        streamTypeAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        streamTypeSpinner.setAdapter(streamTypeAdapter);
        streamTypeSpinner.setSelection(0);
        streamTypeSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (isStreaming) updateStreamSettings();
                streamType = streamTypes.get(position);
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        ArrayAdapter<String> cameraAdapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, cameraNames);
        cameraAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        cameraSpinner.setAdapter(cameraAdapter);
        if (!cameraIds.isEmpty()) {
            cameraSpinner.setSelection(0);
        }

        bitrateSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                bitrateText.setText("Bitrate: " + progress + " KBit/s");
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                if (isStreaming) updateStreamSettings();
            }
        });

        updateResolutionSpinner();

        cameraSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                updateResolutionSpinner();
                if (isStreaming) updateStreamSettings();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        resolutionSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (isStreaming) updateStreamSettings();
            }
            @Override public void onNothingSelected(AdapterView<?> parent) {}
        });

        fpsSlider.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                fpsText.setText("FPS: " + (progress + 1));
            }
            @Override public void onStartTrackingTouch(SeekBar seekBar) {}
            @Override public void onStopTrackingTouch(SeekBar seekBar) {
                if (isStreaming) updateStreamSettings();
            }
        });

        String ipAddress = getIpAddress();
        urlText.setText("Stream URL: " + ipAddress);

        bandwidthHandler = new Handler(Looper.getMainLooper());
        bandwidthUpdater = new Runnable() {
            @Override public void run() {
                long now = System.currentTimeMillis();
                if (lastUpdateTime > 0) {
                    double seconds = (now - lastUpdateTime) / 1000.0;
                    double kbps = (totalBytes * 8.0 / seconds) / 1000.0;
                    int fps = seconds > 0 ? (int)(totalFrameCount / seconds) : 0;
                    bandwidthText.setText(String.format("Bandwidth: %.2f KB/s   FPS: %d", kbps / 8.0, fps));
                    bandwidthGraphView.addDataPoint((float)(kbps / 8.0));
                    totalBytes = 0;
                    totalFrameCount = 0;
                }
                lastUpdateTime = now;
                bandwidthHandler.postDelayed(this, 1000);
            }
        };
        bandwidthHandler.post(bandwidthUpdater);

        startButton.setOnClickListener(v -> {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ||
                    ContextCompat.checkSelfPermission(this, Manifest.permission.INTERNET) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this,
                        new String[]{Manifest.permission.CAMERA, Manifest.permission.INTERNET}, 100);
            } else {
                startStreaming();
            }
        });

        stopButton.setOnClickListener(v -> stopStreaming());
    }

    private String getIpAddress() {
        WifiManager wifiManager = (WifiManager) getSystemService(Context.WIFI_SERVICE);
        int ip = wifiManager.getConnectionInfo().getIpAddress();
        return ip == 0 ? "127.0.0.1" : Formatter.formatIpAddress(ip);
    }

    private void populateCameraList() {
        CameraManager manager = (CameraManager) getSystemService(CAMERA_SERVICE);
        try {
            // Get supported H.264 encoder capabilities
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

            // Get supported video sizes for AVC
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
                    res.add(new Size(640, 480)); // fallback
                }

                // Sort by area
                Collections.sort(res, (a, b) -> Integer.compare(
                        a.getWidth() * a.getHeight(),
                        b.getWidth() * b.getHeight()
                ));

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
        int pos = cameraSpinner.getSelectedItemPosition();
        List<String> resStrings = new ArrayList<>();
        if (pos >= 0 && pos < cameraIds.size()) {
            String camId = cameraIds.get(pos);
            for (Size s : cameraResolutions.getOrDefault(camId, new ArrayList<>())) {
                resStrings.add(s.getWidth() + "x" + s.getHeight());
            }
        }
        if (resStrings.isEmpty()) resStrings.add("640x480");
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, resStrings);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        resolutionSpinner.setAdapter(adapter);
        int defaultIndex = resStrings.indexOf("640x480");
        if (defaultIndex != -1) resolutionSpinner.setSelection(defaultIndex);
    }

    private void startStreaming() {
        int pos = cameraSpinner.getSelectedItemPosition();
        if (pos < 0 || pos >= cameraIds.size()) {
            Toast.makeText(this, "Please select a camera", Toast.LENGTH_SHORT).show();
            return;
        }

        String cameraId = cameraIds.get(pos);
        String res = resolutionSpinner.getSelectedItem() != null ? resolutionSpinner.getSelectedItem().toString() : "640x480";
        String streamType = streamTypeSpinner.getSelectedItem() != null ? streamTypeSpinner.getSelectedItem().toString() : "RTSP";

        String[] parts = res.split("x");
        int width = Integer.parseInt(parts[0]);
        int height = Integer.parseInt(parts[1]);
        updateStartButtonColor(true);


        int fps = fpsSlider.getProgress() + 1;
        int bitrate = bitrateSlider.getProgress();
        Log.d(TAG, bitrate + " " + fps + " " + width + " " + height);



        Intent intent = new Intent(this, CameraStreamService.class);
        intent.setAction("START_STREAM");
        intent.putExtra("CAMERA_ID", cameraId);
        intent.putExtra("STREAM_TYPE", streamType);
        intent.putExtra("BITRATE", bitrate);
        intent.putExtra("PREVIEW_WIDTH", width);
        intent.putExtra("PREVIEW_HEIGHT", height);
        intent.putExtra("FPS", fps);
        intent.putExtra("UDP_PORT", 5000);
        startForegroundService(intent);

        isStreaming = true;
        Toast.makeText(this, "Streaming started", Toast.LENGTH_SHORT).show();
    }

    private void updateStreamSettings() {
        int pos = cameraSpinner.getSelectedItemPosition();
        if (pos < 0 || pos >= cameraIds.size()) return;

        String cameraId = cameraIds.get(pos);
        String res = resolutionSpinner.getSelectedItem() != null ? resolutionSpinner.getSelectedItem().toString() : "640x480";
        String streamType = streamTypeSpinner.getSelectedItem() != null ? streamTypeSpinner.getSelectedItem().toString() : "RTSP";
        String[] parts = res.split("x");
        int width = Integer.parseInt(parts[0]);
        int height = Integer.parseInt(parts[1]);



        int fps = fpsSlider.getProgress() + 1;
        int bitrate = bitrateSlider.getProgress();

        Intent intent = new Intent(this, CameraStreamService.class);
        intent.setAction("UPDATE_STREAM");
        intent.putExtra("CAMERA_ID", cameraId);
        intent.putExtra("STREAM_TYPE", streamType);
        intent.putExtra("BITRATE", bitrate);
        intent.putExtra("PREVIEW_WIDTH", width);
        intent.putExtra("PREVIEW_HEIGHT", height);
        intent.putExtra("FPS", fps);
        intent.putExtra("UDP_PORT", 5000);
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
        if (isStreaming) stopStreaming();
    }
}
