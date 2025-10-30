package com.example.camera_streamer;

import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.IBinder;
import android.util.Log;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

public class BatteryMonitorService extends Service {
    private static final String ACTION_BATTERY_UPDATE = "com.example.BATTERY_UPDATE";
    private volatile boolean isRunning = false;
    private Thread monitorThread;
    private String technology = "Unknown";

    @Override
    public void onCreate() {
        super.onCreate();
        // Get battery technology once at startup
        IntentFilter ifilter = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
        Intent batteryStatus = registerReceiver(null, ifilter);
        if (batteryStatus != null) {
            technology = batteryStatus.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY);
            if (technology == null) technology = "Unknown";
            Log.d("Battery", "EXTRA_TECHNOLOGY: " + technology);
        }
        isRunning = true;
        startBatteryMonitoring();
    }

    private void startBatteryMonitoring() {
        monitorThread = new Thread(() -> {
            BatteryManager batteryManager = (BatteryManager) getSystemService(Context.BATTERY_SERVICE);
            while (isRunning) {
                float currentNowmA = -1;
                try {
                    // Get current draw
                    int currentNow = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                    Log.d("Battery", "BATTERY_PROPERTY_CURRENT_NOW: " + currentNow);
                    if (currentNow != 0 && currentNow != -1000) {
                        currentNowmA = currentNow / 1000.0f; // Convert µA to mA
                    }
                } catch (Exception e) {
                    Log.e("Battery", "Error getting current draw: " + e.getMessage());
                }

                // Send broadcast
                Intent intent = new Intent(ACTION_BATTERY_UPDATE);
                intent.putExtra("current_mA", currentNowmA);
                LocalBroadcastManager.getInstance(this).sendBroadcast(intent);

                // Sleep for 10 seconds
                try {
                    Thread.sleep(2000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    isRunning = false;
                }
            }
        });
        monitorThread.start();
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        isRunning = false;
        if (monitorThread != null) {
            monitorThread.interrupt();
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    public static String getBatteryUpdate() {
        return ACTION_BATTERY_UPDATE;
    }
}