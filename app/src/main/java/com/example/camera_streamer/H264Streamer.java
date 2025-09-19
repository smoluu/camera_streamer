package com.example.camera_streamer;

import android.media.MediaFormat;
import android.util.Base64;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

/**
 * Minimal RTSP server + RTP packetizer for H.264 (Annex-B input).
 *
 * - Listens for RTSP clients on RTSP_PORT
 * - Supports DESCRIBE, SETUP (RTP/AVP/TCP interleaved and RTP/AVP UDP unicast), PLAY, TEARDOWN, OPTIONS
 * - Streams H.264 as RTP interleaved (TCP) or UDP
 *
 * Notes:
 * - This is intentionally small/minimal. Production servers require more checks/timeouts.
 * - Caller should call sendAnnexBFrame(...) with the full Annex-B access unit (one or more NALs) as produced by MediaCodec output.
 *  - Low latency ffplay command:
 *  ffplay -framedrop -fflags nobuffer+fastseek+flush_packets -flags low_delay -max_delay 0 -vf setpts=0 -infbuf -autoexit rtsp://ip:port
 */
public class H264Streamer {
    private static final String TAG = "H264Streamer";

    // RTSP server configuration
    private final int RTSP_PORT;
    private final String SDP_IP; // used in SDP response
    public volatile boolean serverRunning = false;
    private ServerSocket serverSocket;

    // RTP state (per-session acceptable for simple single-client server)
    private int sequenceNumber = 0;
    private int ssrc = new Random().nextInt();
    private int rtpTimestamp = 0; // 32-bit RTP timestamp
    private int fps = 30;
    private int timestampInc = 90000 / Math.max(1, fps);

    // SPS/PPS (as Annex-B: 0x00 00 00 01 + data)
    private byte[] sps = null;
    private byte[] pps = null;
    private String sdp = null;

    // Interleaved / TCP client
    private volatile Socket rtspClient = null;
    private volatile OutputStream rtspOut = null;
    private volatile boolean clientStreaming = false;
    private volatile boolean clientInterleaved = true;
    private volatile boolean clientUdp = false;
    private volatile String clientIp = null;
    private volatile int clientRtpPort = 0;
    private volatile int clientRtcpPort = 0;
    private DatagramSocket udpRtpSocket = null;
    private DatagramSocket udpRtcpSocket = null;

    // Constants
    private static final byte[] START_CODE_4 = {0x00, 0x00, 0x00, 0x01};
    private static final int RTP_HEADER_SIZE = 12;
    private static final int RTP_MAX_PAYLOAD = 1400; // keep < MTU

    public H264Streamer(int port, String sdpIp) {
        this.RTSP_PORT = port;
        this.SDP_IP = sdpIp;
        startServer();
    }

    public void stop() {
        serverRunning = false;
        clientStreaming = false;
        closeClient();
        try {
            if (serverSocket != null) serverSocket.close();
        } catch (IOException ignored) {}
        serverSocket = null;
    }

    /**
     * Update encoder format so we extract SPS/PPS and build SDP.
     */
    public synchronized void setFormat(MediaFormat format, int width, int height) {
        try {
            if (format == null) return;
            ByteBuffer csd0 = format.getByteBuffer("csd-0");
            ByteBuffer csd1 = format.getByteBuffer("csd-1");
            if (csd0 != null) {
                byte[] csd0b = new byte[csd0.remaining()];
                csd0.get(csd0b);
                sps = annexbFromCsd(csd0b);
            }
            if (csd1 != null) {
                byte[] csd1b = new byte[csd1.remaining()];
                csd1.get(csd1b);
                pps = annexbFromCsd(csd1b);
            }
            if (format.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                fps = format.getInteger(MediaFormat.KEY_FRAME_RATE);
                timestampInc = 90000 / Math.max(1, fps);
            }

            if (sps != null && pps != null) {
                String spsBase64 = Base64.encodeToString(stripAnnexbStartCode(sps), Base64.NO_WRAP);
                String ppsBase64 = Base64.encodeToString(stripAnnexbStartCode(pps), Base64.NO_WRAP);
                sdp = buildSdp(width, height, spsBase64, ppsBase64);
            }
        } catch (Exception e) {
            Log.e(TAG, "setFormat error", e);
        }
    }

    private byte[] annexbFromCsd(byte[] csd) {
        byte[] out = new byte[4 + csd.length];
        System.arraycopy(START_CODE_4, 0, out, 0, 4);
        System.arraycopy(csd, 0, out, 4, csd.length);
        return out;
    }

    private byte[] stripAnnexbStartCode(byte[] annexb) {
        if (annexb.length >= 4 &&
                annexb[0] == 0x00 && annexb[1] == 0x00 && annexb[2] == 0x00 && annexb[3] == 0x01) {
            byte[] out = new byte[annexb.length - 4];
            System.arraycopy(annexb, 4, out, 0, out.length);
            return out;
        } else if (annexb.length >= 3 &&
                annexb[0] == 0x00 && annexb[1] == 0x00 && annexb[2] == 0x01) {
            byte[] out = new byte[annexb.length - 3];
            System.arraycopy(annexb, 3, out, 0, out.length);
            return out;
        } else {
            return annexb;
        }
    }

    private String buildSdp(int width, int height, String spsBase64, String ppsBase64) {
        StringBuilder sb = new StringBuilder();
        sb.append("v=0\r\n");
        sb.append("o=- 0 0 IN IP4 ").append(SDP_IP).append("\r\n");
        sb.append("s=Android Camera Stream\r\n");
        sb.append("c=IN IP4 ").append(SDP_IP).append("\r\n");
        sb.append("t=0 0\r\n");
        sb.append("m=video 0 RTP/AVP 96\r\n");
        sb.append("a=rtpmap:96 H264/90000\r\n");
        sb.append("a=fmtp:96 packetization-mode=1;profile-level-id=42C01F");
        if (spsBase64 != null && ppsBase64 != null) {
            sb.append(";sprop-parameter-sets=").append(spsBase64).append(",").append(ppsBase64);
        }
        sb.append("\r\n");
        sb.append("a=control:track1\r\n");
        sb.append("a=framerate:").append(fps).append("\r\n");
        return sb.toString();
    }

    public String getSdp() {
        return sdp;
    }

    /**
     * Called by encoder/service when an encoded Annex-B access unit is ready.
     * Example: MediaCodec output may contain one or multiple NALs prefixed with 0x00000001.
     */
    public void sendAnnexBFrame(byte[] annexbData, boolean isKeyframe) {
        // Allow either TCP interleaved or UDP client
        synchronized (this) {
            // update timestamp for this access unit
            rtpTimestamp = (rtpTimestamp + timestampInc) & 0xFFFFFFFF;
        }

        // If no client or not streaming, ignore
        if ((rtspClient == null || rtspClient.isClosed()) && !clientUdp) return;
        if (!clientInterleaved && !clientUdp) return;

        // Ensure SPS/PPS are sent before non-IDR frames
        if (isKeyframe && sps != null && pps != null) {
            sendRtpInterleaved(sps, false);
            sendRtpInterleaved(pps, true);
        }

        List<byte[]> nalUnits = splitAnnexBNals(annexbData);
        for (int i = 0; i < nalUnits.size(); i++) {
            byte[] nal = nalUnits.get(i);
            if (nal.length < 1) continue;
            int nalType = nal[0] & 0x1F;
            // skip SPS/PPS (we already handled)
            if (nalType == 7 || nalType == 8) continue;

            boolean isLastNalOfAccessUnit = (i == nalUnits.size() - 1);
            packetizeAndSendNal(nal, isLastNalOfAccessUnit);
        }
    }

    // Splits Annex-B buffer into raw NALs (no start codes)
    private List<byte[]> splitAnnexBNals(byte[] data) {
        List<Integer> starts = new ArrayList<>();
        int i = 0;
        while (i + 3 < data.length) {
            if (data[i] == 0x00 && data[i + 1] == 0x00) {
                if (data[i + 2] == 0x01) {
                    starts.add(i);
                    i += 3;
                    continue;
                } else if (i + 3 < data.length && data[i + 2] == 0x00 && data[i + 3] == 0x01) {
                    starts.add(i);
                    i += 4;
                    continue;
                }
            }
            i++;
        }

        if (starts.isEmpty()) {
            List<byte[]> single = new ArrayList<>();
            single.add(data);
            return single;
        }

        List<byte[]> nalList = new ArrayList<>();
        for (int s = 0; s < starts.size(); s++) {
            int startIndex = starts.get(s);
            int scLen = 3;
            if (startIndex + 3 < data.length && data[startIndex] == 0x00 && data[startIndex + 1] == 0x00
                    && data[startIndex + 2] == 0x00 && data[startIndex + 3] == 0x01) {
                scLen = 4;
            } else if (data[startIndex] == 0x00 && data[startIndex + 1] == 0x00 && data[startIndex + 2] == 0x01) {
                scLen = 3;
            }
            int payloadStart = startIndex + scLen;
            int payloadEndExclusive = data.length;
            if (s + 1 < starts.size()) {
                payloadEndExclusive = starts.get(s + 1);
            }
            if (payloadEndExclusive > payloadStart) {
                byte[] nal = new byte[payloadEndExclusive - payloadStart];
                System.arraycopy(data, payloadStart, nal, 0, nal.length);
                nalList.add(nal);
            }
        }
        return nalList;
    }

    // Packetize and send a single NAL (no start code)
    private void packetizeAndSendNal(byte[] nal, boolean setMarkerOnLast) {
        if (nal == null || nal.length == 0) return;

        int nalHeader = nal[0] & 0xFF;
        int nalType = nalHeader & 0x1F;
        int nri = nalHeader & 0x60;

        int payloadOffset = 1;
        int payloadLen = nal.length - 1;

        try {
            if (payloadLen + 1 <= RTP_MAX_PAYLOAD) {
                byte[] rtp = new byte[RTP_HEADER_SIZE + nal.length];
                buildRtpHeader(rtp, (setMarkerOnLast ? 1 : 0));
                System.arraycopy(nal, 0, rtp, RTP_HEADER_SIZE, nal.length);
                sendRtpPacket(rtp);
            } else {
                int offset = 0;
                while (offset < payloadLen) {
                    int chunk = Math.min(RTP_MAX_PAYLOAD - 2, payloadLen - offset);
                    boolean isStart = (offset == 0);
                    boolean isEnd = (offset + chunk >= payloadLen);

                    byte[] rtp = new byte[RTP_HEADER_SIZE + 2 + chunk];
                    buildRtpHeader(rtp, (isEnd && setMarkerOnLast) ? 1 : 0);

                    byte fuIndicator = (byte) (nri | 28);
                    rtp[RTP_HEADER_SIZE] = fuIndicator;

                    byte fuHeader = (byte) (nalType & 0x1F);
                    if (isStart) fuHeader |= 0x80;
                    if (isEnd) fuHeader |= 0x40;
                    rtp[RTP_HEADER_SIZE + 1] = fuHeader;

                    System.arraycopy(nal, payloadOffset + offset, rtp, RTP_HEADER_SIZE + 2, chunk);

                    sendRtpPacket(rtp);
                    offset += chunk;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "packetizeAndSendNal error", e);
            closeClient();
        }
    }

    // wrapper: send via TCP interleaved or UDP
    private void sendRtpPacket(byte[] rtpPacket) throws IOException {
        if (clientInterleaved) {
            sendInterleavedRtp(rtpPacket);
        } else if (clientUdp) {
            sendRtpUdp(rtpPacket);
        } else {
            // no client transport
        }
    }

    private void sendRtpUdp(byte[] rtpPacket) throws IOException {
        if (udpRtpSocket == null || clientIp == null || clientRtpPort == 0) return;
        InetAddress addr = InetAddress.getByName(clientIp);
        DatagramPacket packet = new DatagramPacket(rtpPacket, rtpPacket.length, addr, clientRtpPort);
        udpRtpSocket.send(packet);
        try {
            Class.forName("com.example.camera_streamer.MainActivity")
                    .getMethod("updateBandwidth", long.class)
                    .invoke(null, (long) packet.getLength());
        } catch (Exception ignored) {}
    }

    // Build RTP header into packet[0..11] and increment sequence number. Marker passed via markerBit (0/1)
    private void buildRtpHeader(byte[] packet, int markerBit) {
        packet[0] = (byte) 0x80;
        packet[1] = (byte) ((markerBit != 0 ? 0x80 : 0x00) | 96);
        packet[2] = (byte) ((sequenceNumber >> 8) & 0xFF);
        packet[3] = (byte) (sequenceNumber & 0xFF);
        packet[4] = (byte) ((rtpTimestamp >> 24) & 0xFF);
        packet[5] = (byte) ((rtpTimestamp >> 16) & 0xFF);
        packet[6] = (byte) ((rtpTimestamp >> 8) & 0xFF);
        packet[7] = (byte) (rtpTimestamp & 0xFF);
        packet[8] = (byte) ((ssrc >> 24) & 0xFF);
        packet[9] = (byte) ((ssrc >> 16) & 0xFF);
        packet[10] = (byte) ((ssrc >> 8) & 0xFF);
        packet[11] = (byte) (ssrc & 0xFF);
        sequenceNumber = (sequenceNumber + 1) & 0xFFFF;
    }

    // Send a full RTP packet with interleaved framing ($, channel=0, length) on the RTSP TCP connection
    private void sendInterleavedRtp(byte[] rtpPacket) throws IOException {
        OutputStream out = rtspOut;
        if (out == null) throw new IOException("No RTSP client output stream");
        synchronized (out) {
            int len = rtpPacket.length;
            out.write(0x24);
            out.write(0x00);
            out.write((len >> 8) & 0xFF);
            out.write(len & 0xFF);
            out.write(rtpPacket);
            out.flush();
            try {
                Class.forName("com.example.camera_streamer.MainActivity")
                        .getMethod("updateBandwidth", long.class)
                        .invoke(null, (long) len);
            } catch (Exception ignored) {}
        }
    }

    // Send SPS/PPS or single NAL (annexb) -- converts to raw nal and packetizes
    private void sendRtpInterleaved(byte[] annexbNal, boolean marker) {
        if (annexbNal == null) return;
        byte[] nal = stripStartCodeIfPresent(annexbNal);
        if (nal == null || nal.length == 0) return;
        packetizeAndSendNal(nal, marker);
    }

    private byte[] stripStartCodeIfPresent(byte[] buf) {
        if (buf.length >= 4 && buf[0] == 0x00 && buf[1] == 0x00 && buf[2] == 0x00 && buf[3] == 0x01) {
            byte[] out = new byte[buf.length - 4];
            System.arraycopy(buf, 4, out, 0, out.length);
            return out;
        } else if (buf.length >= 3 && buf[0] == 0x00 && buf[1] == 0x00 && buf[2] == 0x01) {
            byte[] out = new byte[buf.length - 3];
            System.arraycopy(buf, 3, out, 0, out.length);
            return out;
        } else {
            return buf;
        }
    }

    // Networking: simple RTSP server thread and per-client handler
    private void startServer() {
        serverRunning = true;
        new Thread(() -> {
            try {
                serverSocket = new ServerSocket(RTSP_PORT);
                Log.d(TAG, "RTSP server started on port " + RTSP_PORT);
                while (serverRunning) {
                    try {
                        Socket client = serverSocket.accept();
                        Log.d(TAG, "RTSP client connected: " + client.getInetAddress().getHostAddress());
                        handleClient(client);
                    } catch (IOException e) {
                        if (serverRunning) Log.e(TAG, "accept error", e);
                    }
                }
            } catch (IOException e) {
                Log.e(TAG, "RTSP server failed to start", e);
            }
        }, "RTSP-Server").start();
    }

    private void handleClient(Socket client) {
        closeClient(); // single-client server

        rtspClient = client;
        try {
            rtspOut = client.getOutputStream();
            BufferedReader reader = new BufferedReader(new InputStreamReader(client.getInputStream()));

            new Thread(() -> {
                try {
                    String line;
                    String method = null;
                    String cseq = "1";
                    String transport = null;
                    // read request lines until blank line: accumulate method/cseq/transport
                    while (!client.isClosed() && serverRunning && (line = reader.readLine()) != null) {
                        if (line.isEmpty()) {
                            if (method != null) {
                                handleRtspRequest(client, rtspOut, method, cseq, transport);
                            }
                            method = null;
                            cseq = "1";
                            transport = null;
                            continue;
                        }
                        if (line.startsWith("OPTIONS") || line.startsWith("DESCRIBE") || line.startsWith("SETUP")
                                || line.startsWith("PLAY") || line.startsWith("TEARDOWN")) {
                            String[] parts = line.split(" ");
                            if (parts.length > 0) method = parts[0];
                        } else if (line.toLowerCase().startsWith("cseq:")) {
                            try { cseq = line.split(":")[1].trim(); } catch (Exception ignored) {}
                        } else if (line.toLowerCase().startsWith("transport:")) {
                            try { transport = line.substring(line.indexOf(":") + 1).trim(); } catch (Exception ignored) {}
                        }
                    }
                } catch (IOException e) {
                    Log.e(TAG, "RTSP client handler IO error", e);
                } finally {
                    closeClient();
                }
            }, "RTSP-Client-Handler").start();

        } catch (IOException e) {
            Log.e(TAG, "Failed to get client streams", e);
            closeClient();
        }
    }

    private void handleRtspRequest(Socket client, OutputStream out, String method, String cseq, String transport) {
        if (method == null) return;
        try {
            String response;
            switch (method) {
                case "OPTIONS":
                    response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nPublic: OPTIONS, DESCRIBE, SETUP, PLAY, TEARDOWN\r\n\r\n";
                    out.write(response.getBytes());
                    out.flush();
                    break;
                case "DESCRIBE":
                    if (sdp != null) {
                        response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq +
                                "\r\nContent-Type: application/sdp\r\nContent-Length: " + sdp.length() + "\r\n\r\n" + sdp;
                    } else {
                        response = "RTSP/1.0 404 Not Found\r\nCSeq: " + cseq + "\r\n\r\n";
                    }
                    out.write(response.getBytes());
                    out.flush();
                    break;
                case "SETUP":
                    if (transport != null) {
                        String t = transport.toUpperCase();
                        if (t.contains("RTP/AVP/TCP")) {
                            // TCP interleaved (existing behavior)
                            String session = "12345678";
                            response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq +
                                    "\r\nTransport: RTP/AVP/TCP;unicast;interleaved=0-1" +
                                    "\r\nSession: " + session + "\r\n\r\n";
                            out.write(response.getBytes());
                            out.flush();
                            clientInterleaved = true;
                            clientUdp = false;
                            clientIp = client.getInetAddress().getHostAddress();
                            Log.d(TAG, "Client requested RTP/AVP/TCP (interleaved)");
                        } else if (t.contains("RTP/AVP")) {
                            // UDP transport requested
                            // parse client_port=xxxx-xxxx
                            String[] parts = transport.split(";");
                            int cRtp = 0, cRtcp = 0;
                            for (String p : parts) {
                                String s = p.trim();
                                if (s.startsWith("client_port=")) {
                                    String[] ports = s.substring("client_port=".length()).split("-");
                                    try {
                                        cRtp = Integer.parseInt(ports[0].trim());
                                        cRtcp = Integer.parseInt(ports[1].trim());
                                    } catch (Exception ex) {
                                        Log.w(TAG, "Failed parsing client_port: " + s, ex);
                                    }
                                }
                            }
                            if (cRtp == 0) {
                                // client didn't provide ports -> reject
                                response = "RTSP/1.0 461 Unsupported Transport\r\nCSeq: " + cseq + "\r\n\r\n";
                                out.write(response.getBytes());
                                out.flush();
                                break;
                            }

                            // bind local UDP sockets (let OS pick port 0) and report server_port back
                            try {
                                if (udpRtpSocket == null || udpRtpSocket.isClosed()) {
                                    udpRtpSocket = new DatagramSocket(0);
                                }
                                if (udpRtcpSocket == null || udpRtcpSocket.isClosed()) {
                                    udpRtcpSocket = new DatagramSocket(RTSP_PORT + 1);
                                }
                            } catch (IOException e) {
                                Log.e(TAG, "Failed to open UDP sockets", e);
                                response = "RTSP/1.0 500 Internal Server Error\r\nCSeq: " + cseq + "\r\n\r\n";
                                out.write(response.getBytes());
                                out.flush();
                                break;
                            }

                            clientIp = client.getInetAddress().getHostAddress();
                            clientRtpPort = cRtp;
                            clientRtcpPort = cRtcp;
                            clientUdp = true;
                            clientInterleaved = false;

                            String session = "12345678";
                            response = "RTSP/1.0 200 OK\r\n" +
                                    "CSeq: " + cseq + "\r\n" +
                                    "Transport: RTP/AVP;unicast;" +
                                    "client_port=" + clientRtpPort + "-" + clientRtcpPort + ";" +
                                    "server_port=" + udpRtpSocket.getLocalPort() + "-" + udpRtcpSocket.getLocalPort() + "\r\n" +
                                    "Session: " + session + "\r\n\r\n";
                            out.write(response.getBytes());
                            out.flush();
                            Log.d(TAG, "Client requested RTP/AVP UDP -> client " + clientIp + ":" + clientRtpPort + "-" + clientRtcpPort
                                    + " server ports: " + udpRtpSocket.getLocalPort() + "-" + udpRtcpSocket.getLocalPort());
                        } else {
                            response = "RTSP/1.0 461 Unsupported Transport\r\nCSeq: " + cseq + "\r\n\r\n";
                            out.write(response.getBytes());
                            out.flush();
                        }
                    }
                    break;
                case "PLAY":
                    clientStreaming = true;
                    rtpTimestamp = 0;
                    response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nSession: 12345678\r\nRTP-Info: url=rtsp://" + SDP_IP + ":" + RTSP_PORT + "/stream/track1;seq=" + sequenceNumber + "\r\n\r\n";
                    out.write(response.getBytes());
                    out.flush();
                    Log.d(TAG, "PLAY received, streaming=" + clientStreaming + " interleaved=" + clientInterleaved + " udp=" + clientUdp);
                    break;
                case "TEARDOWN":
                    clientStreaming = false;
                    response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\n\r\n";
                    out.write(response.getBytes());
                    out.flush();
                    closeClient();
                    break;
                default:
                    response = "RTSP/1.0 501 Not Implemented\r\nCSeq: " + cseq + "\r\n\r\n";
                    out.write(response.getBytes());
                    out.flush();
                    break;
            }
        } catch (IOException e) {
            Log.e(TAG, "Failed responding to RTSP request", e);
            closeClient();
        }
    }

    private void closeClient() {
        clientStreaming = false;
        clientInterleaved = true;
        clientUdp = false;
        clientIp = null;
        clientRtpPort = 0;
        clientRtcpPort = 0;
        try { if (rtspClient != null) rtspClient.close(); } catch (IOException ignored) {}
        rtspClient = null;
        rtspOut = null;
        // close UDP sockets if any
        try { if (udpRtpSocket != null) udpRtpSocket.close(); } catch (Exception ignored) {}
        try { if (udpRtcpSocket != null) udpRtcpSocket.close(); } catch (Exception ignored) {}
        udpRtpSocket = null;
        udpRtcpSocket = null;
        Log.d(TAG, "RTSP client closed");
    }

}
