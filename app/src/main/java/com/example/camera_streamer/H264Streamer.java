package com.example.camera_streamer;

import android.media.MediaFormat;
import android.util.Base64;
import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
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
 * - Supports DESCRIBE, SETUP (only RTP/AVP/TCP interleaved), PLAY, TEARDOWN, OPTIONS
 * - Streams H.264 as RTP interleaved (channel 0)
 *
 * Notes:
 * - This is intentionally small/minimal. Production servers require more checks/timeouts.
 * - Caller should call sendAnnexBFrame(...) with the full Annex-B access unit (one or more NALs) as produced by MediaCodec output.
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
    private int fps;
    private int timestampInc = 90000 / Math.max(1, fps);

    // SPS/PPS (as Annex-B: 0x00 00 00 01 + data)
    private byte[] sps = null;
    private byte[] pps = null;
    private String sdp = null;

    // Interleaved / TCP client
    private volatile Socket rtspClient = null;
    private volatile OutputStream rtspOut = null;
    private volatile boolean clientStreaming = false;
    private volatile boolean clientInterleaved = true; // we support only interleaved TCP in this implementation

    // Constants
    private static final byte[] START_CODE_3 = {0x00, 0x00, 0x01};
    private static final byte[] START_CODE_4 = {0x00, 0x00, 0x00, 0x01};
    private static final int RTP_HEADER_SIZE = 12;
    private static final int RTP_MAX_PAYLOAD = 1400; // keep < MTU

    public H264Streamer(int rtspPort, String sdpIp) {
        this.RTSP_PORT = rtspPort;
        this.SDP_IP = sdpIp;
        startServer();
    }
    public void stop() {
        serverRunning = false;

        clientStreaming = false;
        try { if (rtspClient != null) rtspClient.close(); } catch (IOException ignored) {}
        rtspClient = null;
        try { if (serverSocket != null) serverSocket.close(); } catch (IOException ignored) {}
        serverSocket = null;
    }

    /**
     * Update encoder format so we extract SPS/PPS and build SDP.
     */
    public synchronized void setFormat(MediaFormat format, int width, int height) {
        try {
            if (format == null) return;
            // extract csd-0 and csd-1 if provided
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
        // Some encoders give full Annex-B (with 00 00 00 01) or just NAL payloads. We'll ensure we have 4-byte start code then csd.
        byte[] out = new byte[4 + csd.length];
        System.arraycopy(START_CODE_4, 0, out, 0, 4);
        System.arraycopy(csd, 0, out, 4, csd.length);
        return out;
    }

    private byte[] stripAnnexbStartCode(byte[] annexb) {
        // strip leading start code if present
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
        sb.append("m=video 0 RTP/AVP/TCP 96\r\n");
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
        Socket client;
        synchronized (this) {
            client = rtspClient;
            // update timestamp for this access unit
            rtpTimestamp = (rtpTimestamp + timestampInc) & 0xFFFFFFFF;
        }
        if (client == null || client.isClosed() || !clientInterleaved) {
            // no RTSP client or not interleaved transport - ignore
            return;
        }

        // Ensure SPS/PPS have been sent at least once before non-IDR frames (some players need it)
        if (isKeyframe && sps != null && pps != null) {
            // SPS/PPS are Annex-B with start codes; send them as single NAL packets (they are small)
            sendRtpInterleaved(sps, true); // marker true on last of sequence (we send both with marker false then true on pps maybe) - keep simple: send without marker
            sendRtpInterleaved(pps, false);
            // don't set marker semantics too strictly for SPS/PPS; players read SDP too
        }

        // Extract NAL units from annexbData
        List<byte[]> nalUnits = splitAnnexBNals(annexbData);
        for (int i = 0; i < nalUnits.size(); i++) {
            byte[] nal = nalUnits.get(i);
            if (nal.length < 1) continue;
            int nalType = nal[0] & 0x1F;
            // skip SPS/PPS if present (we already handled)
            if (nalType == 7 || nalType == 8) continue;

            boolean isLastNalOfAccessUnit = (i == nalUnits.size() - 1);
            // marker bit should be set on last RTP packet of the access unit (i.e. last fragment of last NAL)
            packetizeAndSendNal(nal, isLastNalOfAccessUnit);
        }
    }

    // Splits an Annex-B formatted buffer into raw NAL byte arrays (no start codes)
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
        // If no start codes found, treat entire buffer as single NAL
        if (starts.isEmpty()) {
            List<byte[]> single = new ArrayList<>();
            single.add(data);
            return single;
        }

        // Normalize starts to point to first byte of start code; compute payload ranges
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
                int nextStart = starts.get(s + 1);
                payloadEndExclusive = nextStart;
            }
            if (payloadEndExclusive > payloadStart) {
                byte[] nal = new byte[payloadEndExclusive - payloadStart];
                System.arraycopy(data, payloadStart, nal, 0, nal.length);
                nalList.add(nal);
            }
        }
        return nalList;
    }

    // Packetize a single NAL (no start code) into RTP packets and send them interleaved via RTSP TCP connection
    private void packetizeAndSendNal(byte[] nal, boolean setMarkerOnLast) {
        if (nal == null || nal.length == 0) return;

        int nalHeader = nal[0] & 0xFF;
        int nalType = nalHeader & 0x1F;
        int nri = nalHeader & 0x60;

        // payload bytes (excluding nal header) for FU-A fragmentation
        int payloadOffset = 1;
        int payloadLen = nal.length - 1;

        try {
            if (payloadLen + 1 <= RTP_MAX_PAYLOAD) {
                // Single RTP packet carrying the full nal (include nal header)
                byte[] rtp = new byte[RTP_HEADER_SIZE + nal.length];
                buildRtpHeader(rtp, (setMarkerOnLast ? 1 : 0));
                // copy NAL header + payload
                System.arraycopy(nal, 0, rtp, RTP_HEADER_SIZE, nal.length);
                sendInterleavedRtp(rtp);
            } else {
                // Fragment into FU-A packets
                int offset = 0;
                while (offset < payloadLen) {
                    int chunk = Math.min(RTP_MAX_PAYLOAD - 2 /* FU-A header bytes */, payloadLen - offset);
                    boolean isStart = (offset == 0);
                    boolean isEnd = (offset + chunk >= payloadLen);

                    // RTP payload = FU indicator (1) + FU header (1) + chunk bytes
                    byte[] rtp = new byte[RTP_HEADER_SIZE + 2 + chunk];
                    buildRtpHeader(rtp, (isEnd && setMarkerOnLast) ? 1 : 0);

                    // FU indicator: F(1) | NRI(2) | Type(5=28)
                    byte fuIndicator = (byte) (nri | 28);
                    rtp[RTP_HEADER_SIZE] = fuIndicator;

                    // FU header: S | E | R | type(5)
                    byte fuHeader = (byte) (nalType & 0x1F);
                    if (isStart) fuHeader |= 0x80; // S
                    if (isEnd) fuHeader |= 0x40;   // E

                    rtp[RTP_HEADER_SIZE + 1] = fuHeader;
                    // copy chunk bytes
                    System.arraycopy(nal, payloadOffset + offset, rtp, RTP_HEADER_SIZE + 2, chunk);

                    sendInterleavedRtp(rtp);
                    offset += chunk;
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "packetizeAndSendNal error", e);
            // Close client on unrecoverable error
            closeClient();
        }
    }

    // Build RTP header into packet[0..11] and increment sequence number. Marker passed via markerBit (0/1)
    private void buildRtpHeader(byte[] packet, int markerBit) {
        // Version(2),P=0,X=0,CC=0
        packet[0] = (byte) 0x80;
        // Marker + Payload type 96
        packet[1] = (byte) ((markerBit != 0 ? 0x80 : 0x00) | 96);
        // Sequence number
        packet[2] = (byte) ((sequenceNumber >> 8) & 0xFF);
        packet[3] = (byte) (sequenceNumber & 0xFF);
        // timestamp (32-bit)
        packet[4] = (byte) ((rtpTimestamp >> 24) & 0xFF);
        packet[5] = (byte) ((rtpTimestamp >> 16) & 0xFF);
        packet[6] = (byte) ((rtpTimestamp >> 8) & 0xFF);
        packet[7] = (byte) (rtpTimestamp & 0xFF);
        // ssrc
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
            // frame: $ (0x24), channel (0x00), 16-bit length, payload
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

    // For sending sps/pps or raw NALs as interleaved RTP (used by setFormat or when first keyframe)
    private void sendRtpInterleaved(byte[] annexbNal, boolean marker) {
        // annexbNal may be "0x00 00 00 01" + nal; convert to raw nal (strip start code) then send as single RTP (if size allows) or fragment
        if (annexbNal == null) return;
        byte[] nal = stripStartCodeIfPresent(annexbNal);
        if (nal == null || nal.length == 0) return;
        // temporarily use packetizeAndSendNal logic but we need rtpTimestamp to be current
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
        // Close previous client (single client server)
        closeClient();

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
                    while (!client.isClosed() && serverRunning && (line = reader.readLine()) != null) {
                        if (line.isEmpty()) {
                            // end of request -> handle it (method, cseq, transport captured)
                            if (method == null) {
                                // nothing to do
                                continue;
                            }
                            handleRtspRequest(client, rtspOut, method, cseq, transport);
                            // reset for next request
                            method = null;
                            cseq = "1";
                            transport = null;
                            continue;
                        }
                        // Parse primary request lines and headers
                        if (line.startsWith("OPTIONS") || line.startsWith("DESCRIBE") || line.startsWith("SETUP")
                                || line.startsWith("PLAY") || line.startsWith("TEARDOWN")) {
                            String[] parts = line.split(" ");
                            if (parts.length > 0) method = parts[0];
                        } else if (line.toLowerCase().startsWith("cseq:")) {
                            try { cseq = line.split(":")[1].trim(); } catch (Exception ignored) {}
                        } else if (line.toLowerCase().startsWith("transport:")) {
                            try { transport = line.substring(line.indexOf(":") + 1).trim(); } catch (Exception ignored) {}
                        }
                        // read remaining header lines until blank line
                    }
                }
                catch (IOException e) {
                    Log.e(TAG, "RTSP client handler IO error", e);
                }
                finally {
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
                        response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nContent-Type: application/sdp\r\nContent-Length: " + sdp.length() + "\r\n\r\n" + sdp;
                    } else {
                        response = "RTSP/1.0 404 Not Found\r\nCSeq: " + cseq + "\r\n\r\n";
                    }
                    out.write(response.getBytes());
                    out.flush();
                    break;
                case "SETUP":
                    // we support only interleaved (RTP/AVP/TCP)
                    if (transport != null && transport.toUpperCase().contains("RTP/AVP/TCP")) {
                        // respond with interleaved=0-1 and a session id
                        String session = "12345678";
                        response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nTransport: RTP/AVP/TCP;unicast;interleaved=0-1\r\nSession: " + session + "\r\n\r\n";
                        out.write(response.getBytes());
                        out.flush();
                        // mark that client interleaved is true (we already assume)
                        clientInterleaved = true;
                    } else {
                        response = "RTSP/1.0 461 Unsupported Transport\r\nCSeq: " + cseq + "\r\n\r\n";
                        out.write(response.getBytes());
                        out.flush();
                    }
                    break;
                case "PLAY":
                    clientStreaming = true;
                    rtpTimestamp = 0; // reset timestamp for simplicity
                    response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\nSession: 12345678\r\nRTP-Info: url=rtsp://" + SDP_IP + ":" + RTSP_PORT + "/stream/track1;seq=" + sequenceNumber + "\r\n\r\n";
                    out.write(response.getBytes());
                    out.flush();
                    break;
                case "TEARDOWN":
                    clientStreaming = false;
                    response = "RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\n\r\n";
                    out.write(response.getBytes());
                    out.flush();
                    closeClient();
                    break;
                default:
                    // unknown / not implemented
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
        try { if (rtspClient != null) rtspClient.close(); } catch (IOException ignored) {}
        rtspClient = null;
        rtspOut = null;
        Log.d(TAG, "RTSP client closed");
    }
}
