package com.example.camera_streamer;

import android.media.MediaFormat;
import android.util.Base64;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Random;

public class H264Streamer {
    private static final String TAG = "H264Streamer";

    // UDP RTP (optional)
    private DatagramSocket udpSocket;
    private InetAddress destinationAddress;
    private int destinationPort;

    // RTP state
    private int sequenceNumber = 0;
    private long timestamp = 0;
    private int ssrc = new Random().nextInt();
    private static final int RTP_HEADER_SIZE = 12;
    private static final int RTP_MAX_PAYLOAD_SIZE = 1400;
    private static final int PAYLOAD_TYPE = 96;
    private static final byte[] NAL_START_CODE = {0x00, 0x00, 0x01};

    // SPS/PPS & SDP
    private byte[] sps = null;
    private byte[] pps = null;
    private String sdpContent = null;

    // RTSP server
    private static final int RTSP_PORT = 5000;
    private static final String SDP_IP = "192.168.69.182";
    private ServerSocket rtspServerSocket;
    private volatile Socket rtspClientSocket;
    private volatile boolean isRtspServerRunning = false;
    private volatile boolean isStreaming = false;

    private int fps = 30;
    private int timestampIncrement = 90000 / fps;

    public H264Streamer(String ip, int port) {
        Log.d(TAG, "Initializing H264Streamer; UDP dest=" + ip + ":" + port + ", RTSP port=" + RTSP_PORT);
        initializeUdp(ip, port);
        startRtspServer();
    }

    private void initializeUdp(String ip, int port) {
        try {
            if (udpSocket != null) udpSocket.close();
            udpSocket = new DatagramSocket();
            destinationAddress = InetAddress.getByName(ip);
            destinationPort = port;
            Log.d(TAG, "UDP socket initialized for " + ip + ":" + port);
        } catch (Exception e) {
            Log.e(TAG, "Failed to initialize UDP socket", e);
        }
    }

    public void updateDestination(String ip, int port) {
        initializeUdp(ip, port);
        sdpContent = null;
    }

    public void setFormat(MediaFormat format, int width, int height) {
        try {
            // Extract SPS/PPS
            ByteBuffer spsBuffer = format.getByteBuffer("csd-0");
            ByteBuffer ppsBuffer = format.getByteBuffer("csd-1");
            String spsBase64 = null;
            String ppsBase64 = null;

            if (spsBuffer != null) {
                byte[] spsData = new byte[spsBuffer.remaining()];
                spsBuffer.get(spsData);
                sps = new byte[spsData.length + 3];
                System.arraycopy(NAL_START_CODE, 0, sps, 0, 3);
                System.arraycopy(spsData, 0, sps, 3, spsData.length);
                spsBase64 = Base64.encodeToString(spsData, Base64.NO_WRAP);
            }

            if (ppsBuffer != null) {
                byte[] ppsData = new byte[ppsBuffer.remaining()];
                ppsBuffer.get(ppsData);
                pps = new byte[ppsData.length + 3];
                System.arraycopy(NAL_START_CODE, 0, pps, 0, 3);
                System.arraycopy(ppsData, 0, pps, 3, ppsData.length);
                ppsBase64 = Base64.encodeToString(ppsData, Base64.NO_WRAP);
            }

            if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                fps = format.getInteger(MediaFormat.KEY_FRAME_RATE);
                timestampIncrement = 90000 / Math.max(1, fps);
            }

            sdpContent = generateSdpContent(width, height, spsBase64, ppsBase64);

            // Send SPS/PPS immediately if UDP/TCP client exists
            if ((udpSocket != null && destinationAddress != null) || (rtspClientSocket != null && isStreaming)) {
                sendRtspRtpPacket(sps, false);
                sendRtspRtpPacket(pps, false);
            }
        } catch (Exception e) {
            Log.e(TAG, "Error in setFormat", e);
        }
    }

    private String generateSdpContent(int width, int height, String spsBase64, String ppsBase64) {
        StringBuilder sdp = new StringBuilder();
        sdp.append("v=0\n")
                .append("o=- 0 0 IN IP4 ").append(SDP_IP).append("\n")
                .append("s=Camera Stream\n")
                .append("c=IN IP4 ").append(SDP_IP).append("\n")
                .append("t=0 0\n")
                .append("m=video 0 RTP/AVP/TCP 96\n")
                .append("a=rtpmap:96 H264/90000\n")
                .append("a=fmtp:96 packetization-mode=1;profile-level-id=42C01F;pixel-format=yuv420p");
        if (spsBase64 != null && ppsBase64 != null) {
            sdp.append(";sprop-parameter-sets=").append(spsBase64).append(",").append(ppsBase64);
        }
        sdp.append("\n")
                .append("a=framesize:96 ").append(width).append("-").append(height).append("\n")
                .append("a=framerate:").append(fps).append("\n")
                .append("a=control:track1\n");
        return sdp.toString();
    }

    public String getSdpContent() {
        return sdpContent;
    }

    public void streamH264(byte[] h264Data, boolean isKeyFrame) {
        if (udpSocket == null && (rtspClientSocket == null || !isStreaming)) return;

        if (isKeyFrame && sps != null && pps != null) {
            sendRtspRtpPacket(sps, false);
            sendRtspRtpPacket(pps, false);
        }

        int offset = 0;
        while (offset < h264Data.length) {
            int nalStart = offset;
            while (nalStart + 3 < h264Data.length &&
                    !(h264Data[nalStart] == 0x00 && h264Data[nalStart + 1] == 0x00 && h264Data[nalStart + 2] == 0x01)) {
                nalStart++;
            }
            if (nalStart >= h264Data.length - 3) break;

            int nalEnd = nalStart + 3;
            while (nalEnd + 3 < h264Data.length &&
                    !(h264Data[nalEnd] == 0x00 && h264Data[nalEnd + 1] == 0x00 && h264Data[nalEnd + 2] == 0x01)) {
                nalEnd++;
            }
            if (nalEnd >= h264Data.length) nalEnd = h264Data.length;

            byte[] nalUnit = new byte[nalEnd - nalStart];
            System.arraycopy(h264Data, nalStart, nalUnit, 0, nalUnit.length);

            if (udpSocket != null && destinationAddress != null) sendRtspRtpPacket(nalUnit, false);
            if (rtspClientSocket != null && isStreaming) sendRtspRtpPacket(nalUnit, false);

            offset = nalEnd;
        }
        timestamp += timestampIncrement;
    }

    public void sendRtspRtpPacket(byte[] nal, boolean setMarker) {
        if (rtspClientSocket == null || rtspClientSocket.isClosed()) return;
        try {
            OutputStream outputStream = rtspClientSocket.getOutputStream();
            int nalLength = nal.length;
            long ts = System.currentTimeMillis() * 90;
            int nalType = nal[0] & 0x1F;
            int nri = nal[0] & 0x60;

            if (nalLength <= RTP_MAX_PAYLOAD_SIZE) {
                byte[] rtpPacket = new byte[RTP_HEADER_SIZE + nalLength];
                buildRtpHeader(rtpPacket, sequenceNumber++, ts, setMarker);
                System.arraycopy(nal, 0, rtpPacket, RTP_HEADER_SIZE, nalLength);
                sendInterleaved(rtpPacket, outputStream);
            } else {
                int offset = 1;
                int remaining = nalLength - 1;
                byte fuIndicator = (byte) (nri | 28);
                byte fuHeader;

                while (remaining > 0) {
                    int fragmentSize = Math.min(RTP_MAX_PAYLOAD_SIZE, remaining);
                    byte[] rtpPacket = new byte[RTP_HEADER_SIZE + 2 + fragmentSize];
                    boolean isStart = (offset == 1);
                    boolean isEnd = (remaining - fragmentSize == 0);

                    fuHeader = (byte) nalType;
                    if (isStart) fuHeader |= 0x80;
                    if (isEnd) fuHeader |= 0x40;

                    buildRtpHeader(rtpPacket, sequenceNumber++, ts, isEnd && setMarker);
                    rtpPacket[RTP_HEADER_SIZE] = fuIndicator;
                    rtpPacket[RTP_HEADER_SIZE + 1] = fuHeader;
                    System.arraycopy(nal, offset, rtpPacket, RTP_HEADER_SIZE + 2, fragmentSize);

                    sendInterleaved(rtpPacket, outputStream);

                    offset += fragmentSize;
                    remaining -= fragmentSize;
                }
            }
        } catch (IOException e) {
            Log.e(TAG, "Error sending RTP packet", e);
            closeRtspClient();
        }
    }

    private void buildRtpHeader(byte[] packet, int seqNum, long timestamp, boolean marker) {
        packet[0] = (byte) 0x80;
        packet[1] = (byte) (PAYLOAD_TYPE | (marker ? 0x80 : 0x00));
        packet[2] = (byte) ((seqNum >> 8) & 0xFF);
        packet[3] = (byte) (seqNum & 0xFF);
        packet[4] = (byte) ((timestamp >> 24) & 0xFF);
        packet[5] = (byte) ((timestamp >> 16) & 0xFF);
        packet[6] = (byte) ((timestamp >> 8) & 0xFF);
        packet[7] = (byte) (timestamp & 0xFF);
        packet[8] = (byte) ((ssrc >> 24) & 0xFF);
        packet[9] = (byte) ((ssrc >> 16) & 0xFF);
        packet[10] = (byte) ((ssrc >> 8) & 0xFF);
        packet[11] = (byte) (ssrc & 0xFF);
    }

    private void sendInterleaved(byte[] rtpPacket, OutputStream outputStream) throws IOException {
        int packetLength = rtpPacket.length;
        outputStream.write(0x24);
        outputStream.write(0x00);
        outputStream.write((packetLength >> 8) & 0xFF);
        outputStream.write(packetLength & 0xFF);
        outputStream.write(rtpPacket);
        outputStream.flush();
    }

    private void startRtspServer() {
        if (isRtspServerRunning) return;

        new Thread(() -> {
            try {
                rtspServerSocket = new ServerSocket(RTSP_PORT);
                isRtspServerRunning = true;
                Log.d(TAG, "RTSP server started on port " + RTSP_PORT);
                while (isRtspServerRunning) {
                    try {
                        Socket client = rtspServerSocket.accept();
                        Log.d(TAG, "RTSP client connected: " + client.getInetAddress().getHostAddress());
                        handleRtspClient(client);
                    } catch (IOException e) {
                        if (isRtspServerRunning) Log.e(TAG, "Error accepting RTSP client", e);
                    }
                }
            } catch (IOException e) {
                Log.e(TAG, "Failed to start RTSP server", e);
            }
        }, "RTSP Server Thread").start();
    }

    private void handleRtspClient(Socket clientSocket) {
        closeRtspClient(); // single client at a time
        rtspClientSocket = clientSocket;
        new Thread(() -> {
            try {
                BufferedReader reader = new BufferedReader(new InputStreamReader(clientSocket.getInputStream()));
                OutputStream out = clientSocket.getOutputStream();

                while (!clientSocket.isClosed() && isRtspServerRunning) {
                    String line;
                    String cseq = "1";
                    String method = null;
                    String transport = null;

                    // read request
                    while ((line = reader.readLine()) != null && !line.isEmpty()) {
                        if (line.startsWith("OPTIONS") || line.startsWith("DESCRIBE") || line.startsWith("SETUP") || line.startsWith("PLAY") || line.startsWith("TEARDOWN"))
                            method = line.split(" ")[0];
                        if (line.toLowerCase().startsWith("cseq:")) cseq = line.split(":")[1].trim();
                        if (line.toLowerCase().startsWith("transport:")) transport = line.substring(line.indexOf(":")+1).trim();
                    }

                    String response = "";

                    switch (method) {
                        case "OPTIONS":
                            response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nPublic: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN\r\n\r\n";
                            break;
                        case "DESCRIBE":
                            response = (sdpContent != null) ?
                                    "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nContent-Type: application/sdp\r\nContent-Length: " + sdpContent.length() + "\r\n\r\n" + sdpContent
                                    : "RTSP/1.0 404 Not Found\r\nCSeq: " + cseq + "\r\n\r\n";
                            break;
                        case "SETUP":
                            if (transport != null && transport.toUpperCase().contains("RTP/AVP/TCP")) {
                                response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nTransport: RTP/AVP/TCP;unicast;interleaved=0-1\r\nSession: 12345678\r\n\r\n";
                                if (sps != null && pps != null) { sendRtspRtpPacket(sps,false); sendRtspRtpPacket(pps,false); }
                            } else {
                                response = "RTSP/1.0 461 Unsupported Transport\r\nCSeq: " + cseq + "\r\n\r\n";
                            }
                            break;
                        case "PLAY":
                            isStreaming = true;
                            response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nSession: 12345678\r\nRTP-Info: url=rtsp://" + SDP_IP + ":" + RTSP_PORT + "/stream/track1;seq=" + sequenceNumber + "\r\n\r\n";
                            break;
                        case "TEARDOWN":
                            isStreaming = false;
                            response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\n\r\n";
                            closeRtspClient();
                            break;
                        default:
                            response = "RTSP/1.0 501 Not Implemented\r\nCSeq: " + cseq + "\r\n\r\n";
                    }

                    out.write(response.getBytes());
                    out.flush();
                }

            } catch (IOException e) {
                Log.e(TAG, "RTSP client error", e);
            } finally {
                closeRtspClient();
            }
        }, "RTSP Client Handler").start();
    }

    public void closeRtspClient() {
        isStreaming = false;
        if (rtspClientSocket != null) {
            try { rtspClientSocket.close(); } catch (IOException ignored) {}
            rtspClientSocket = null;
        }
    }

    public void cleanup() {
        isRtspServerRunning = false;
        closeRtspClient();
        try { if (rtspServerSocket != null) rtspServerSocket.close(); } catch (IOException ignored) {}
        rtspServerSocket = null;
        if (udpSocket != null) udpSocket.close();
        udpSocket = null;
        sdpContent = null;
        Log.d(TAG, "H264Streamer cleaned up");
    }
}
