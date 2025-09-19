package com.example.camera_streamer;

import android.graphics.Bitmap;
import android.util.Log;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * Minimal HTTP server for MJPEG streaming.
 *
 * - Listens for HTTP clients on HTTP_PORT
 * - Streams MJPEG as multipart/x-mixed-replace with JPEG frames
 * - Supports single client for simplicity (like H264Streamer)
 *
 * Notes:
 * - Uses software JPEG encoding (Bitmap.compress) due to lack of hardware image/jpeg encoder.
 * - Caller should call sendFrame(Bitmap) with camera frames.
 * - Optimized for low latency, suitable for real-time streaming.
 * ffplay -framedrop -fflags nobuffer+fastseek+flush_packets -flags low_delay -max_delay 0 -vf setpts=0 -infbuf -autoexit http://IP:PORT
 */
public class MJPEGStreamer {
    private static final String TAG = "MJPEGStreamer";

    // HTTP server configuration
    private final int HTTP_PORT;
    private final String BOUNDARY = "--myboundary";
    private volatile boolean serverRunning = false;
    private ServerSocket serverSocket;

    // Client state
    private volatile Socket httpClient = null;
    private volatile OutputStream httpOut = null;
    private volatile boolean clientStreaming = false;

    // JPEG encoding settings
    private int jpegQuality = 75; // Adjustable quality (0-100)
    private int width = 1280; // Default resolution
    private int height = 720;
    private int fps = 30;

    public MJPEGStreamer(int httpPort) {
        this.HTTP_PORT = httpPort;
        startServer();
    }

    /**
     * Stop the server and close any client connection.
     */
    public void stop() {
        serverRunning = false;
        clientStreaming = false;
        try {
            if (httpClient != null) httpClient.close();
        } catch (IOException ignored) {}
        httpClient = null;
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        serverSocket = null;
        Log.d(TAG, "MJPEG server stopped");
    }

    /**
     * Update streaming format (resolution and frame rate).
     */
    public synchronized void setFormat(int width, int height, int fps) {
        this.width = width;
        this.height = height;
        this.fps = Math.max(1, fps); // Prevent division by zero
        Log.d(TAG, "Set format: " + width + "x" + height + "@" + fps + "fps");
    }

    /**
     * Send a camera frame to the connected client.
     * @param jpegData Camera frame as a Bitmap.
     */


    public void sendFrame(byte[] jpegData) {
        if (jpegData == null || jpegData.length == 0) return;
        Socket client;
        synchronized (this) {
            client = httpClient;
        }
        if (client == null || client.isClosed() || !clientStreaming) {
            return;
        }
        try {
            sendMJPEGFrame(jpegData);
        } catch (Exception e) {
            Log.e(TAG, "sendFrame error", e);
            closeClient();
        }
    }


    /**
     * Send a single JPEG frame as part of the MJPEG stream.
     */
    private void sendMJPEGFrame(byte[] jpegData) throws IOException {
        OutputStream out = httpOut;
        if (out == null) throw new IOException("No HTTP client output stream");

        synchronized (out) {
            // Write multipart boundary and headers
            String header = "--" + BOUNDARY + "\r\n" +
                    "Content-Type: image/jpeg\r\n" +
                    "Content-Length: " + jpegData.length + "\r\n\r\n";
            out.write(header.getBytes());
            // Write JPEG data
            out.write(jpegData);
            out.write("\r\n".getBytes());
            out.flush();
            // Update bandwidth and frame count
            try {
                Class.forName("com.example.camera_streamer.MainActivity")
                        .getMethod("updateBandwidth", long.class)
                        .invoke(null, (long) jpegData.length);
            } catch (Exception ignored) {}

            try {
                Class.forName("com.example.camera_streamer.MainActivity")
                        .getMethod("updateFrameCount")
                        .invoke(null);
            } catch (Exception ignored) {}
        }
    }

    /**
     * Start the HTTP server to accept client connections.
     */
    private void startServer() {
        serverRunning = true;
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket(HTTP_PORT);
                Log.d(TAG, "MJPEG server started on port " + HTTP_PORT);
                while (serverRunning) {
                    try {
                        Socket client = serverSocket.accept();
                        Log.d(TAG, "HTTP client connected: " + client.getInetAddress().getHostAddress());
                        handleClient(client);
                    } catch (IOException e) {
                        if (serverRunning) Log.e(TAG, "accept error", e);
                    }
                }
            } catch (IOException e) {
                Log.e(TAG, "MJPEG server failed to start", e);
            }
        }, "MJPEG-Server").start();
    }

    /**
     * Handle a single HTTP client connection.
     */
    private void handleClient(Socket client) {
        // Close previous client (single client server)
        closeClient();

        httpClient = client;
        try {
            httpOut = new BufferedOutputStream(client.getOutputStream());

            // Send HTTP response headers for MJPEG stream
            String response = "HTTP/1.0 200 OK\r\n" +
                    "Server: MJPEGStreamer\r\n" +
                    "Connection: close\r\n" +
                    "Content-Type: multipart/x-mixed-replace;boundary=" + BOUNDARY + "\r\n" +
                    "Cache-Control: no-cache\r\n\r\n";
            httpOut.write(response.getBytes());
            httpOut.flush();

            // Mark client as streaming
            clientStreaming = true;
        } catch (IOException e) {
            Log.e(TAG, "Failed to handle HTTP client", e);
            closeClient();
        }
    }

    /**
     * Close the current client connection.
     */
    private void closeClient() {
        clientStreaming = false;
        try {
            if (httpClient != null) httpClient.close();
        } catch (IOException ignored) {}
        httpClient = null;
        httpOut = null;
        Log.d(TAG, "HTTP client closed");
    }
}