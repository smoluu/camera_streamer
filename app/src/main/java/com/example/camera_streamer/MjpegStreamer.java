package com.example.camera_streamer;

import fi.iki.elonen.NanoHTTPD;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.IOException;
import android.util.Log;

public class MjpegStreamer {
    private static final String BOUNDARY = "this-is-a-boundary";
    private static final String CONTENT_TYPE = "multipart/x-mixed-replace;boundary=" + BOUNDARY;
    private static final String TAG = "MjpegStreamer";
    private PipedOutputStream outputStream;
    private PipedInputStream inputStream;

    public MjpegStreamer() {
        try {
            outputStream = new PipedOutputStream();
            inputStream = new PipedInputStream(outputStream, 1024 * 1024); // 1MB buffer
            Log.d(TAG, "MjpegStreamer initialized with 1MB buffer");
        } catch (IOException e) {
            Log.e(TAG, "Failed to initialize piped streams", e);
        }
    }

    public void streamJpeg(InputStream jpegInput) {
        if (outputStream == null || inputStream == null) {
            Log.e(TAG, "Stream not initialized");
            return;
        }
        try {
            outputStream.write(("--" + BOUNDARY + "\r\n").getBytes());
            outputStream.write("Content-Type: image/jpeg\r\n".getBytes());
            outputStream.write(("Content-Length: " + jpegInput.available() + "\r\n\r\n").getBytes());
            byte[] buffer = new byte[4096];
            int bytesRead;
            while ((bytesRead = jpegInput.read(buffer)) != -1) {
                outputStream.write(buffer, 0, bytesRead);
            }
            outputStream.write("\r\n".getBytes());
            outputStream.flush();
            Log.d(TAG, "JPEG frame streamed successfully");
        } catch (IOException e) {
            Log.e(TAG, "Error streaming JPEG frame", e);
            try {
                outputStream.close();
                inputStream.close();
                outputStream = new PipedOutputStream();
                inputStream = new PipedInputStream(outputStream, 1024 * 1024);
                Log.d(TAG, "Reset piped streams after error");
            } catch (IOException ex) {
                Log.e(TAG, "Failed to reset piped streams", ex);
            }
        }
    }

    public NanoHTTPD.Response getResponse() {
        if (inputStream == null) {
            Log.e(TAG, "InputStream is null, returning error response");
            return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.INTERNAL_ERROR, "text/plain", "Stream not initialized");
        }
        Log.d(TAG, "Returning MJPEG response");
        return NanoHTTPD.newChunkedResponse(NanoHTTPD.Response.Status.OK, CONTENT_TYPE, inputStream);
    }
}
