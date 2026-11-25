package com.secure.wificalling.audio;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.media.audiofx.AcousticEchoCanceler;
import android.media.audiofx.NoiseSuppressor;
import android.os.Build;
import android.os.Process;
import android.util.Log;
import com.secure.wificalling.network.CallSignaling;
import com.secure.wificalling.network.StunUtil;
import com.secure.wificalling.security.CryptoUtil;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.PriorityBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Universal High-Definition Resilient Voice Engine.
 * 
 * 1. Zero-State ITU-T G.711 mu-Law Codec: Eliminates all predictor drift and distortion.
 *    Any packet loss over Wi-Fi/4G/5G recovers instantly with zero clipping.
 * 2. Multi-tier AudioRecord Hardware Fallback with Legacy HAL protection:
 *    On Android 5.0 (Vivo Y51L), hardware AEC/NS is safely bypassed to avoid HAL silence/underrun.
 *    On Android 14 (Samsung S24/M35, OnePlus), modern hardware AEC is active.
 * 3. Modern AudioAttributes Voice Routing:
 *    Ensures crystal-clear loudspeaker & earpiece output with MODE_IN_COMMUNICATION.
 * 4. Dual-Transmission Architecture:
 *    - Direct P2P UDP with continuous STUN CGNAT keepalive punching (40ms low-latency).
 *    - Cloud Relay with 2-frame batching (80ms @ 12.5 pkts/sec) to prevent broker rate-limiting.
 * 5. Adaptive Playout Jitter Buffer with Packet Loss Concealment (PLC).
 */
public class VoiceEngine {

    private static final String TAG = "VoiceEngine";
    public static final int SAMPLE_RATE = 16000;
    private static final int CHANNEL_CONFIG_IN = AudioFormat.CHANNEL_IN_MONO;
    private static final int CHANNEL_CONFIG_OUT = AudioFormat.CHANNEL_OUT_MONO;
    private static final int AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT;

    // 40ms frame @ 16kHz 16-bit mono = 640 samples = 1280 PCM bytes
    public static final int PCM_FRAME_SIZE = 1280;
    // 640 samples encoded at 8-bit/sample (G.711 mu-law) = 640 bytes
    public static final int ENCODED_FRAME_SIZE = 640;
    public static final int HEADER_SIZE = 8; // Magic 'W','G' (2B) + seqNum (4B) + len (2B)
    public static final int PACKET_SIZE = HEADER_SIZE + ENCODED_FRAME_SIZE; // 648 bytes total

    private final Context context;
    private volatile boolean isCalling = false;
    private String remoteIp;
    private String remotePublicEndpoint;
    private String remoteExt;
    private boolean isMuted = false;
    private boolean isSpeakerphone = true;

    private AudioRecord audioRecord;
    private AudioTrack audioTrack;
    private DatagramSocket sharedUdpSocket;

    private AcousticEchoCanceler echoCanceler;
    private NoiseSuppressor noiseSuppressor;

    private volatile InetAddress targetAddress;
    private volatile int targetPort = CallSignaling.AUDIO_PORT;
    private volatile InetAddress lanTargetAddress;
    private volatile int lanTargetPort = CallSignaling.AUDIO_PORT;
    private volatile InetAddress wanTargetAddress;
    private volatile int wanTargetPort = CallSignaling.AUDIO_PORT;
    private volatile boolean hasLockedTarget = false;
    private volatile long lastUdpAudioReceivedTime = 0;

    // Monotonic sequence numbering & frame de-duplication
    private int sendSeqNum = 0;
    private final Object playLock = new Object();
    private int lastPlayedSeq = -1;
    private final Set<Integer> playedSeqs = Collections.newSetFromMap(new LinkedHashMap<Integer, Boolean>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<Integer, Boolean> eldest) {
            return size() > 500;
        }
    });

    // Playout Jitter Buffer (absorbs mobile data network latency spikes)
    private static class JitterFrame {
        final int seqNum;
        final byte[] pcm;
        JitterFrame(int seqNum, byte[] pcm) {
            this.seqNum = seqNum;
            this.pcm = pcm;
        }
    }

    private final PriorityBlockingQueue<JitterFrame> jitterBuffer = new PriorityBlockingQueue<>(32, (a, b) -> Integer.compare(a.seqNum, b.seqNum));

    // Asynchronous relay audio sending queue (batched 2 frames = 80ms chunks for zero broker throttling)
    private final BlockingQueue<byte[]> relaySendQueue = new LinkedBlockingQueue<>(100);
    private byte[] pendingRelayFrame = null;
    private Thread relaySendThread;
    private Thread playoutThread;
    private Thread udpReceiveThread;
    private Thread natPunchThread;

    public VoiceEngine(Context context) {
        this.context = context;
    }

    public void setMute(boolean muted) {
        this.isMuted = muted;
    }

    public void setSpeakerphone(boolean speakerOn) {
        this.isSpeakerphone = speakerOn;
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                am.setSpeakerphoneOn(speakerOn);
            }
        } catch (Throwable ignored) {}
    }

    public void startCall(String remoteIp, String remotePublicEndpoint, String remoteExt) {
        if (isCalling) return;
        this.remoteIp = remoteIp;
        this.remotePublicEndpoint = remotePublicEndpoint;
        this.remoteExt = remoteExt;
        this.isCalling = true;
        this.hasLockedTarget = false;
        this.sendSeqNum = 0;
        this.lastPlayedSeq = -1;
        this.pendingRelayFrame = null;

        synchronized (playLock) {
            this.playedSeqs.clear();
            this.jitterBuffer.clear();
        }
        this.relaySendQueue.clear();

        setupAudioManager();

        // Bind UDP socket for direct P2P audio
        try {
            sharedUdpSocket = new DatagramSocket(null);
            sharedUdpSocket.setReuseAddress(true);
            sharedUdpSocket.setReceiveBufferSize(256 * 1024);
            sharedUdpSocket.setSendBufferSize(256 * 1024);
            sharedUdpSocket.bind(new InetSocketAddress(CallSignaling.AUDIO_PORT));
        } catch (Exception e) {
            Log.w(TAG, "Binding to AUDIO_PORT 50622 failed, using ephemeral port", e);
            try {
                sharedUdpSocket = new DatagramSocket();
                sharedUdpSocket.setReceiveBufferSize(256 * 1024);
                sharedUdpSocket.setSendBufferSize(256 * 1024);
            } catch (Exception ignored) {}
        }

        // Initialize candidate targets (LAN IP and STUN WAN Endpoint)
        try {
            if (remoteIp != null && !remoteIp.equals("remote") && !remoteIp.equals("127.0.0.1") && !remoteIp.isEmpty()) {
                lanTargetAddress = InetAddress.getByName(remoteIp);
                lanTargetPort = CallSignaling.AUDIO_PORT;
                targetAddress = lanTargetAddress;
                targetPort = lanTargetPort;
            }
        } catch (Exception ignored) {}

        try {
            if (remotePublicEndpoint != null && remotePublicEndpoint.contains(":")) {
                String[] parts = remotePublicEndpoint.split(":");
                wanTargetAddress = InetAddress.getByName(parts[0]);
                wanTargetPort = Integer.parseInt(parts[1]);
                if (targetAddress == null) {
                    targetAddress = wanTargetAddress;
                    targetPort = wanTargetPort;
                }
            }
        } catch (Exception ignored) {}

        // Register for incoming cloud relay audio frames & live STUN endpoint updates
        CallSignaling.setAudioRelayListener(this::onRelayAudioReceived);
        CallSignaling.setAudioEndpointListener((senderExt, publicEndpoint) -> {
            if (publicEndpoint != null && publicEndpoint.contains(":")) {
                try {
                    String[] parts = publicEndpoint.split(":");
                    wanTargetAddress = InetAddress.getByName(parts[0]);
                    wanTargetPort = Integer.parseInt(parts[1]);
                    if (targetAddress == null) {
                        targetAddress = wanTargetAddress;
                        targetPort = wanTargetPort;
                    }
                    Log.i(TAG, "Updated live remote WAN endpoint: " + publicEndpoint);
                } catch (Exception ignored) {}
            }
        });

        // Discover live NAT port on sharedUdpSocket BEFORE starting udpReceiverWorker (avoids socket.receive race)
        new Thread(() -> {
            try {
                if (sharedUdpSocket != null && !sharedUdpSocket.isClosed() && isCalling) {
                    StunUtil.StunResult stunRes = StunUtil.getPublicAddress(sharedUdpSocket);
                    if (stunRes != null && isCalling) {
                        String liveEp = stunRes.publicIp + ":" + stunRes.publicPort;
                        Log.i(TAG, "Live Audio Socket STUN Endpoint: " + liveEp);
                        CallSignaling sig = new CallSignaling(context, null);
                        sig.sendStunEndpoint(remoteExt, remoteIp, liveEp);
                    }
                }
            } catch (Exception ignored) {}

            if (!isCalling) return;
            // Start UDP receive & NAT punch AFTER STUN discovery finishes on sharedUdpSocket
            udpReceiveThread = new Thread(this::udpReceiverWorker, "UdpReceiveThread");
            udpReceiveThread.start();
            natPunchThread = new Thread(this::continuousNatHolePunch, "NatHolePunchThread");
            natPunchThread.start();
        }, "StunInitThread").start();

        // Start dedicated audio worker threads immediately (relay carries audio while STUN initializes)
        startRelaySendWorker();
        new Thread(this::recordAndSend, "AudioRecordThread").start();
        playoutThread = new Thread(this::playoutWorker, "PlayoutThread");
        playoutThread.start();
    }

    private void setupAudioManager() {
        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.setMode(AudioManager.MODE_IN_COMMUNICATION);
                am.setSpeakerphoneOn(isSpeakerphone);

                // Set voice call stream volume to reasonable level if muted
                int maxVol = am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL);
                int curVol = am.getStreamVolume(AudioManager.STREAM_VOICE_CALL);
                if (curVol < (maxVol * 0.7)) {
                    am.setStreamVolume(AudioManager.STREAM_VOICE_CALL, (int) (maxVol * 0.85), 0);
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "setupAudioManager error: " + t.getMessage());
        }
    }

    public void stopCall() {
        isCalling = false;
        CallSignaling.setAudioRelayListener(null);
        CallSignaling.setAudioEndpointListener(null);

        if (sharedUdpSocket != null) {
            try {
                sharedUdpSocket.close();
            } catch (Exception ignored) {}
            sharedUdpSocket = null;
        }

        if (relaySendThread != null) {
            relaySendThread.interrupt();
            relaySendThread = null;
        }
        if (natPunchThread != null) {
            natPunchThread.interrupt();
            natPunchThread = null;
        }
        if (playoutThread != null) {
            playoutThread.interrupt();
            playoutThread = null;
        }
        if (udpReceiveThread != null) {
            udpReceiveThread.interrupt();
            udpReceiveThread = null;
        }

        if (audioRecord != null) {
            try {
                audioRecord.stop();
                audioRecord.release();
            } catch (Exception ignored) {}
            audioRecord = null;
        }

        if (audioTrack != null) {
            try {
                audioTrack.stop();
                audioTrack.release();
            } catch (Exception ignored) {}
            audioTrack = null;
        }

        if (echoCanceler != null) {
            try { echoCanceler.release(); } catch (Throwable ignored) {}
            echoCanceler = null;
        }
        if (noiseSuppressor != null) {
            try { noiseSuppressor.release(); } catch (Throwable ignored) {}
            noiseSuppressor = null;
        }

        try {
            AudioManager am = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.setMode(AudioManager.MODE_NORMAL);
            }
        } catch (Throwable ignored) {}

        synchronized (playLock) {
            jitterBuffer.clear();
            playedSeqs.clear();
        }
        relaySendQueue.clear();
        pendingRelayFrame = null;
    }

    private void startRelaySendWorker() {
        relaySendThread = new Thread(() -> {
            while (isCalling) {
                try {
                    byte[] packet = relaySendQueue.poll(200, TimeUnit.MILLISECONDS);
                    if (packet != null && remoteExt != null && !remoteExt.isEmpty()) {
                        CallSignaling.sendRelayAudio(remoteExt, packet);
                    }
                } catch (InterruptedException e) {
                    break;
                } catch (Exception ignored) {}
            }
        }, "RelaySendThread");
        relaySendThread.start();
    }

    /**
     * Active Carrier-Grade NAT (CGNAT) Hole Punching & Keepalive Worker.
     * Continuously refreshes the carrier router UDP binding so cross-network 4G/5G
     * voice packets are not dropped.
     */
    private void continuousNatHolePunch() {
        if (sharedUdpSocket == null) return;
        try {
            byte[] punchBytes = new byte[16];
            java.util.Arrays.fill(punchBytes, (byte) 0xAA);

            while (isCalling) {
                // If remote public endpoint was updated during signaling, refresh wanTargetAddress
                if (wanTargetAddress == null || wanTargetPort == 0) {
                    String ep = CallSignaling.getPeerPublicEndpoint(remoteExt);
                    if (ep != null && ep.contains(":")) {
                        try {
                            String[] parts = ep.split(":");
                            wanTargetAddress = InetAddress.getByName(parts[0]);
                            wanTargetPort = Integer.parseInt(parts[1]);
                            if (targetAddress == null) {
                                targetAddress = wanTargetAddress;
                                targetPort = wanTargetPort;
                            }
                        } catch (Exception ignored) {}
                    }
                }

                if (lanTargetAddress != null) {
                    try {
                        sharedUdpSocket.send(new DatagramPacket(punchBytes, punchBytes.length, lanTargetAddress, lanTargetPort));
                    } catch (Exception ignored) {}
                }
                if (wanTargetAddress != null) {
                    try {
                        sharedUdpSocket.send(new DatagramPacket(punchBytes, punchBytes.length, wanTargetAddress, wanTargetPort));
                    } catch (Exception ignored) {}
                }
                Thread.sleep(400); // 400ms interval keeps CGNAT pinhole wide open
            }
        } catch (InterruptedException ie) {
            // normal termination
        } catch (Exception ignored) {}
    }

    /**
     * Multi-tier robust AudioRecord initialization.
     * Guarantees microphone capture across Vivo Y51L (Android 5.0) up to S24 Ultra.
     */
    private AudioRecord createAudioRecord(int recordBufferSize) {
        int[] audioSources = {
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.DEFAULT
        };

        for (int source : audioSources) {
            try {
                AudioRecord record = new AudioRecord(source, SAMPLE_RATE, CHANNEL_CONFIG_IN, AUDIO_FORMAT, recordBufferSize);
                if (record.getState() == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "AudioRecord initialized successfully with audio source: " + source);
                    return record;
                }
                record.release();
            } catch (Throwable t) {
                Log.w(TAG, "AudioSource " + source + " initialization failed: " + t.getMessage());
            }
        }
        return null;
    }

    private void recordAndSend() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);

        int minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG_IN, AUDIO_FORMAT);
        int recordBufferSize = Math.max(minBufferSize, PCM_FRAME_SIZE * 4);

        audioRecord = createAudioRecord(recordBufferSize);
        if (audioRecord == null) {
            Log.e(TAG, "Failed to initialize AudioRecord with any audio source!");
            return;
        }

        // Hardware AEC & NoiseSuppressor compatibility guard:
        // Android 5.0 (Vivo Y51L API 21/22) Qualcomm HAL crashes or outputs silence if hardware AEC is bound.
        // On modern Android (API 23+ / Samsung S24 / OnePlus), hardware AEC works beautifully.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            if (AcousticEchoCanceler.isAvailable()) {
                try {
                    echoCanceler = AcousticEchoCanceler.create(audioRecord.getAudioSessionId());
                    if (echoCanceler != null) echoCanceler.setEnabled(true);
                } catch (Throwable ignored) {}
            }
            if (NoiseSuppressor.isAvailable()) {
                try {
                    noiseSuppressor = NoiseSuppressor.create(audioRecord.getAudioSessionId());
                    if (noiseSuppressor != null) noiseSuppressor.setEnabled(true);
                } catch (Throwable ignored) {}
            }
        } else {
            Log.i(TAG, "Legacy Android 5.0 (Vivo Y51L): Bypassing hardware AEC/NS to prevent HAL silence/underrun");
        }

        try {
            audioRecord.startRecording();
            byte[] rawPcmFrame = new byte[PCM_FRAME_SIZE];
            byte[] encodedFrame = new byte[ENCODED_FRAME_SIZE];

            float digitalGain = (Build.VERSION.SDK_INT <= Build.VERSION_CODES.LOLLIPOP_MR1) ? 1.6f : 1.35f;

            while (isCalling) {
                int read = 0;
                while (read < PCM_FRAME_SIZE && isCalling) {
                    int r = audioRecord.read(rawPcmFrame, read, PCM_FRAME_SIZE - read);
                    if (r > 0) read += r;
                    else {
                        try { Thread.sleep(10); } catch (InterruptedException ignored) {}
                        break;
                    }
                }

                if (read == PCM_FRAME_SIZE && isCalling) {
                    if (isMuted) {
                        java.util.Arrays.fill(rawPcmFrame, (byte) 0);
                    } else {
                        applyDigitalGain(rawPcmFrame, digitalGain);
                    }

                    // 1. Zero-State G.711 mu-law Compression (1280B linear PCM -> 640B log-PCM)
                    G711Codec.encode(rawPcmFrame, 0, PCM_FRAME_SIZE, encodedFrame, 0);

                    // 2. Build formatted packet: [Header 8B] + [Encrypted G711 640B] = 648B total
                    byte[] packetData = new byte[PACKET_SIZE];
                    packetData[0] = (byte) 0x57; // 'W'
                    packetData[1] = (byte) 0x47; // 'G' (G.711)
                    packetData[2] = (byte) ((sendSeqNum >> 24) & 0xFF);
                    packetData[3] = (byte) ((sendSeqNum >> 16) & 0xFF);
                    packetData[4] = (byte) ((sendSeqNum >> 8) & 0xFF);
                    packetData[5] = (byte) (sendSeqNum & 0xFF);
                    packetData[6] = (byte) ((ENCODED_FRAME_SIZE >> 8) & 0xFF);
                    packetData[7] = (byte) (ENCODED_FRAME_SIZE & 0xFF);
                    sendSeqNum++;

                    System.arraycopy(encodedFrame, 0, packetData, HEADER_SIZE, ENCODED_FRAME_SIZE);
                    CryptoUtil.encryptAudioBuffer(packetData, HEADER_SIZE, ENCODED_FRAME_SIZE);

                    // 3. Direct UDP transmission (P2P Wi-Fi / Open NAT) - immediate low latency (40ms)
                    if (sharedUdpSocket != null && !sharedUdpSocket.isClosed()) {
                        if (targetAddress != null) {
                            try {
                                DatagramPacket packet = new DatagramPacket(packetData, packetData.length, targetAddress, targetPort);
                                sharedUdpSocket.send(packet);
                            } catch (Exception ignored) {}
                        }
                        if (!hasLockedTarget && wanTargetAddress != null && (!wanTargetAddress.equals(targetAddress) || wanTargetPort != targetPort)) {
                            try {
                                DatagramPacket wanPacket = new DatagramPacket(packetData, packetData.length, wanTargetAddress, wanTargetPort);
                                sharedUdpSocket.send(wanPacket);
                            } catch (Exception ignored) {}
                        }
                    }

                    // 4. Real-time Cloud Audio Relay (Smart Fallback):
                    // Skip redundant MQTT relay when direct P2P UDP is actively flowing (<2.5s) to prevent broker flooding
                    boolean udpHealthy = hasLockedTarget && (System.currentTimeMillis() - lastUdpAudioReceivedTime < 2500);
                    if (!udpHealthy && remoteExt != null && !remoteExt.isEmpty()) {
                        if (pendingRelayFrame == null) {
                            pendingRelayFrame = packetData.clone();
                        } else {
                            byte[] batchedRelay = new byte[PACKET_SIZE * 2];
                            System.arraycopy(pendingRelayFrame, 0, batchedRelay, 0, PACKET_SIZE);
                            System.arraycopy(packetData, 0, batchedRelay, PACKET_SIZE, PACKET_SIZE);
                            pendingRelayFrame = null;

                            if (!relaySendQueue.offer(batchedRelay)) {
                                relaySendQueue.poll();
                                relaySendQueue.offer(batchedRelay);
                            }
                        }
                    } else {
                        pendingRelayFrame = null;
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "recordAndSend error", e);
        } finally {
            if (audioRecord != null) {
                try {
                    audioRecord.stop();
                    audioRecord.release();
                } catch (Exception ignored) {}
                audioRecord = null;
            }
        }
    }

    private void applyDigitalGain(byte[] pcm, float gain) {
        for (int i = 0; i < pcm.length; i += 2) {
            short sample = (short) ((pcm[i] & 0xFF) | (pcm[i + 1] << 8));
            int amplified = (int) (sample * gain);
            if (amplified > 32767) amplified = 32767;
            else if (amplified < -32768) amplified = -32768;
            pcm[i] = (byte) (amplified & 0xFF);
            pcm[i + 1] = (byte) ((amplified >> 8) & 0xFF);
        }
    }

    private void udpReceiverWorker() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        byte[] inBuffer = new byte[PACKET_SIZE + 64];
        DatagramPacket packet = new DatagramPacket(inBuffer, inBuffer.length);

        while (isCalling && sharedUdpSocket != null && !sharedUdpSocket.isClosed()) {
            try {
                sharedUdpSocket.receive(packet);
                int len = packet.getLength();

                if (len >= HEADER_SIZE + ENCODED_FRAME_SIZE && inBuffer[0] == 0x57) {
                    // Lock onto incoming UDP address/port (P2P NAT Hole Punch Succeeded!)
                    targetAddress = packet.getAddress();
                    targetPort = packet.getPort();
                    hasLockedTarget = true;
                    lastUdpAudioReceivedTime = System.currentTimeMillis();
                    enqueueAudioPacket(inBuffer, len);
                }
            } catch (Exception e) {
                if (!isCalling) break;
            }
        }
    }

    /**
     * Handles incoming cloud relay audio. Supports both single frames and batched multi-frames.
     */
    private void onRelayAudioReceived(byte[] audioData) {
        if (audioData == null || !isCalling) return;

        // If batched (multiple 648B frames in one MQTT payload), unpack each frame
        if (audioData.length >= PACKET_SIZE * 2) {
            int offset = 0;
            while (offset + PACKET_SIZE <= audioData.length) {
                byte[] singleFrame = new byte[PACKET_SIZE];
                System.arraycopy(audioData, offset, singleFrame, 0, PACKET_SIZE);
                enqueueAudioPacket(singleFrame, PACKET_SIZE);
                offset += PACKET_SIZE;
            }
        } else if (audioData.length >= PACKET_SIZE) {
            enqueueAudioPacket(audioData, audioData.length);
        }
    }

    /**
     * Unified, de-duplicated audio packet ingestion.
     * Decrypts and decompresses using stateless G.711. Zero state, zero latency drift.
     */
    private void enqueueAudioPacket(byte[] data, int length) {
        if (data == null || length < HEADER_SIZE + ENCODED_FRAME_SIZE || !isCalling) return;

        synchronized (playLock) {
            if (!isCalling) return;

            if (data[0] == 0x57) { // Magic 'W'
                int seqNum = ((data[2] & 0xFF) << 24) |
                             ((data[3] & 0xFF) << 16) |
                             ((data[4] & 0xFF) << 8)  |
                             (data[5] & 0xFF);

                // Discard duplicate packets
                if (playedSeqs.contains(seqNum)) {
                    return;
                }
                // Discard obsolete packets (> 4 seconds delayed)
                if (lastPlayedSeq > 100 && seqNum < lastPlayedSeq - 100) {
                    return;
                }

                playedSeqs.add(seqNum);
                if (seqNum > lastPlayedSeq) {
                    lastPlayedSeq = seqNum;
                }

                // 1. Decrypt G.711 payload
                CryptoUtil.decryptAudioBuffer(data, HEADER_SIZE, ENCODED_FRAME_SIZE);

                // 2. Stateless Decompress 640B log-PCM -> 1280B linear PCM
                byte[] pcm = new byte[PCM_FRAME_SIZE];
                G711Codec.decode(data, HEADER_SIZE, ENCODED_FRAME_SIZE, pcm, 0);

                // 3. Cap jitter buffer size at 16 frames (~640ms max delay)
                while (jitterBuffer.size() > 16) {
                    jitterBuffer.poll();
                }

                // 4. Offer to playout jitter buffer
                jitterBuffer.offer(new JitterFrame(seqNum, pcm));
            }
        }
    }

    /**
     * Robust AudioTrack Initialization with modern AudioAttributes.
     */
    private AudioTrack createAudioTrack(int trackBufferSize) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            try {
                AudioAttributes attributes = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();

                AudioFormat format = new AudioFormat.Builder()
                        .setEncoding(AUDIO_FORMAT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(CHANNEL_CONFIG_OUT)
                        .build();

                AudioTrack track = new AudioTrack(attributes, format, trackBufferSize, AudioTrack.MODE_STREAM, AudioManager.AUDIO_SESSION_ID_GENERATE);
                if (track.getState() == AudioTrack.STATE_INITIALIZED) {
                    return track;
                }
                track.release();
            } catch (Throwable t) {
                Log.w(TAG, "Modern AudioTrack creation failed: " + t.getMessage());
            }
        }

        try {
            AudioTrack track = new AudioTrack(AudioManager.STREAM_VOICE_CALL,
                    SAMPLE_RATE, CHANNEL_CONFIG_OUT, AUDIO_FORMAT, trackBufferSize, AudioTrack.MODE_STREAM);
            if (track.getState() == AudioTrack.STATE_INITIALIZED) {
                return track;
            }
            track.release();
        } catch (Throwable ignored) {}

        return null;
    }

    /**
     * Dedicated Playout Worker.
     * Consumes PCM frames from Jitter Buffer with 3-frame prebuffering & Packet Loss Concealment.
     */
    private void playoutWorker() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);

        int minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE, CHANNEL_CONFIG_OUT, AUDIO_FORMAT);
        int trackBufferSize = Math.max(minBufferSize, PCM_FRAME_SIZE * 6);

        audioTrack = createAudioTrack(trackBufferSize);
        if (audioTrack == null) {
            Log.e(TAG, "Failed to initialize AudioTrack!");
            return;
        }

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                audioTrack.setVolume(1.0f);
            } else {
                audioTrack.setStereoVolume(1.0f, 1.0f);
            }
            audioTrack.play();

            byte[] lastPcm = new byte[PCM_FRAME_SIZE];
            byte[] plcFrame = new byte[PCM_FRAME_SIZE];
            boolean prebuffered = false;
            int consecutiveLoss = 0;

            while (isCalling) {
                // Adaptive pre-buffering: wait for 3 frames (~120ms) before starting playback
                if (!prebuffered) {
                    long waitStart = System.currentTimeMillis();
                    while (isCalling && jitterBuffer.size() < 3 && (System.currentTimeMillis() - waitStart < 150)) {
                        Thread.sleep(10);
                    }
                    prebuffered = true;
                }

                JitterFrame frame = jitterBuffer.poll(45, TimeUnit.MILLISECONDS);
                if (frame != null) {
                    audioTrack.write(frame.pcm, 0, PCM_FRAME_SIZE);
                    System.arraycopy(frame.pcm, 0, lastPcm, 0, PCM_FRAME_SIZE);
                    consecutiveLoss = 0;
                } else {
                    // Packet Loss Concealment (PLC): smooth decay
                    if (consecutiveLoss < 4) {
                        for (int i = 0; i < PCM_FRAME_SIZE; i += 2) {
                            short sample = (short) ((lastPcm[i] & 0xFF) | (lastPcm[i + 1] << 8));
                            sample = (short) (sample / 2); // 50% amplitude decay
                            plcFrame[i] = (byte) (sample & 0xFF);
                            plcFrame[i + 1] = (byte) ((sample >> 8) & 0xFF);
                        }
                        audioTrack.write(plcFrame, 0, PCM_FRAME_SIZE);
                        System.arraycopy(plcFrame, 0, lastPcm, 0, PCM_FRAME_SIZE);
                        consecutiveLoss++;
                    } else {
                        prebuffered = false;
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "playoutWorker error", e);
        } finally {
            if (audioTrack != null) {
                try {
                    audioTrack.stop();
                    audioTrack.release();
                } catch (Exception ignored) {}
                audioTrack = null;
            }
        }
    }
}
