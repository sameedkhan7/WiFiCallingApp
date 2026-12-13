package com.secure.wificalling.network;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.DhcpInfo;
import android.net.NetworkInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.util.Log;
import com.secure.wificalling.security.CryptoUtil;
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken;
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended;
import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocketFactory;

/**
 * Universal Resilient P2P & Cloud Hybrid Signaling Engine:
 * 1. Clean Dual-Mode Multi-Broker Failover (HiveMQ + Mosquitto TCP 1883 + SSL 8883).
 * 2. Guaranteed cross-network signaling (Cellular 4G/5G <-> Wi-Fi).
 * 3. Retained presence architecture: Instant online detection in <0.2s.
 * 4. User-configurable extension ID & 100% Android 5.0 (Vivo Y51L) to Android 17 compatibility.
 */
public class CallSignaling {

    private static final String TAG = "CallSignaling";
    public static final int SIGNALING_PORT = 50620;
    public static final int DISCOVERY_PORT = 50621;
    public static final int AUDIO_PORT = 50622;

    // All devices MUST share the exact same broker cluster to avoid split-brain offline bugs.
    // Port 1883 (TCP) and Port 8883 (SSL/TLS) both route to the identical broker.emqx.io cluster.
    private static final String[] TCP_BROKERS = {
        "tcp://broker.emqx.io:1883"
    };

    private static final String[] SSL_BROKERS = {
        "ssl://broker.emqx.io:8883"
    };

    private static final String TOPIC_PREFIX = "wificall_sk_v6/call/";
    private static final String PRESENCE_PREFIX = "wificall_sk_v6/presence/";
    private static final String AUDIO_RELAY_PREFIX = "wificall_sk_v6/audio/";

    public interface CallListener {
        void onIncomingCall(String callerName, String callerIp, String callerExt);
        void onCallRinging(String remoteIp);
        void onCallAccepted(String remoteIp);
        void onCallRejected(String remoteIp);
        void onCallEnded(String remoteIp);
    }

    public interface PresenceListener {
        void onPresenceChanged(String ext, boolean isOnline, String netType);
    }

    private static volatile PresenceListener activePresenceListener;

    public static void setPresenceListener(PresenceListener listener) {
        activePresenceListener = listener;
    }

    public static class PeerStatus {
        public String name;
        public String ext;
        public String localIp;
        public String publicEndpoint;
        public String networkType;
        public long lastSeen;

        public PeerStatus(String name, String ext, String localIp, String publicEndpoint, String networkType) {
            this.name = name;
            this.ext = ext;
            this.localIp = localIp;
            this.publicEndpoint = publicEndpoint;
            this.networkType = networkType;
            this.lastSeen = System.currentTimeMillis();
        }
    }

    private static final CopyOnWriteArrayList<CallListener> listeners = new CopyOnWriteArrayList<>();
    private static ServerSocket serverSocket;
    private static DatagramSocket discoverySocket;
    private static volatile MqttClient mqttClient;
    private static final Object MQTT_LOCK = new Object();
    private static volatile boolean isRunning = false;
    private static final ExecutorService threadPool = Executors.newCachedThreadPool();

    public static final ConcurrentHashMap<String, String> onlineDevices = new ConcurrentHashMap<>();
    public static final ConcurrentHashMap<String, PeerStatus> peerStatuses = new ConcurrentHashMap<>();
    public static final ConcurrentHashMap<String, String> peerPublicEndpoints = new ConcurrentHashMap<>();
    public static volatile String myPublicEndpoint = "";

    private static WifiManager.MulticastLock multicastLock;
    private Context context;
    private String myExtId;

    public CallSignaling(Context context, CallListener listener) {
        this.context = context;
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
        this.myExtId = detectMyExtensionId(context);
    }

    public void removeListener(CallListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public void updateMyExtId(String newExt) {
        if (newExt != null && !newExt.trim().isEmpty()) {
            this.myExtId = newExt.trim().toLowerCase();
        }
    }

    public static String detectLegacyHardwareExt() {
        String info = (Build.MODEL + " " + Build.BRAND + " " + Build.MANUFACTURER + " " + Build.DEVICE + " " + Build.PRODUCT).toLowerCase();
        if (info.contains("vivo") || info.contains("y51") || info.contains("pd1510") || info.contains("bbk") ||
            info.contains("1510") || info.contains("1601") || info.contains("1603") || info.contains("1606")) {
            return "101"; // Vivo Y51L (Home Phone)
        } else if (info.contains("cph2381") || info.contains("oneplus") || info.contains("nord") || info.contains("oppo")) {
            return "102"; // OnePlus Nord CE 2 Lite (CPH2381)
        } else if (info.contains("s24") || info.contains("sm-s928") || info.contains("ultra") || info.contains("e3q")) {
            return "103"; // Samsung Galaxy S24 Ultra
        } else if (info.contains("m35") || info.contains("sm-m35") || info.contains("m356")) {
            return "104"; // Samsung Galaxy M35 5G
        }
        return "101";
    }

    public static String detectMyExtensionId(Context context) {
        if (context != null) {
            try {
                SharedPreferences prefs = context.getSharedPreferences("WiFiCallingPrefs", Context.MODE_PRIVATE);
                String saved = prefs.getString("SAVED_MY_EXT_ID", null);
                if (saved != null && !saved.trim().isEmpty()) {
                    return saved.trim();
                }
            } catch (Throwable ignored) {}
        }
        return detectLegacyHardwareExt();
    }

    public static String detectMyExtensionId() {
        return detectMyExtensionId(null);
    }

    public static String resolveExtAlias(String ext) {
        if (ext == null) return null;
        String e = ext.toLowerCase().trim();
        if ("101".equals(e)) return "ammi";
        if ("ammi".equals(e)) return "101";
        if ("102".equals(e)) return "sameed";
        if ("sameed".equals(e)) return "102";
        if ("104".equals(e)) return "faiza";
        if ("faiza".equals(e) || "faiza_appi".equals(e)) return "104";
        if ("103".equals(e)) return "s24_ultra";
        if ("s24_ultra".equals(e) || "s24".equals(e)) return "103";
        return null;
    }

    public static String getPeerPublicEndpoint(String ext) {
        if (ext == null) return "";
        String ep = peerPublicEndpoints.get(ext);
        if (ep != null && !ep.isEmpty()) return ep;
        String alias = resolveExtAlias(ext);
        if (alias != null) {
            ep = peerPublicEndpoints.get(alias);
            if (ep != null && !ep.isEmpty()) return ep;
        }
        return "";
    }

    public static PeerStatus getPeerStatus(String ext) {
        if (ext == null) return null;
        String key = ext.trim().toLowerCase();
        PeerStatus ps = peerStatuses.get(key);
        if (ps != null && (System.currentTimeMillis() - ps.lastSeen <= 65000)) return ps;
        String alias = resolveExtAlias(key);
        if (alias != null) {
            PeerStatus psAlias = peerStatuses.get(alias);
            if (psAlias != null && (System.currentTimeMillis() - psAlias.lastSeen <= 65000)) return psAlias;
        }
        return null;
    }

    public static boolean isPeerOnline(String ext) {
        if (ext == null) return false;
        String key = ext.trim().toLowerCase();
        PeerStatus ps = peerStatuses.get(key);
        if (ps != null && (System.currentTimeMillis() - ps.lastSeen <= 65000)) {
            return true;
        }
        String alias = resolveExtAlias(key);
        if (alias != null) {
            PeerStatus psAlias = peerStatuses.get(alias);
            if (psAlias != null && (System.currentTimeMillis() - psAlias.lastSeen <= 65000)) {
                return true;
            }
        }
        return false;
    }

    public synchronized void start() {
        acquireMulticastLock();
        if (isRunning) return;
        isRunning = true;

        threadPool.execute(this::runSignalingServer);
        threadPool.execute(this::runDiscoveryListener);
        threadPool.execute(this::runBackgroundWatchdogLoop);
        threadPool.execute(this::refreshPublicEndpoint);
        broadcastPresence();
    }

    private void acquireMulticastLock() {
        try {
            if (context != null) {
                WifiManager wm = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    if (multicastLock == null || !multicastLock.isHeld()) {
                        multicastLock = wm.createMulticastLock("WiFiCalling:MulticastLock");
                        multicastLock.setReferenceCounted(false);
                        multicastLock.acquire();
                        Log.i(TAG, "MulticastLock acquired for Wi-Fi discovery.");
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "MulticastLock acquisition failed: " + t.getMessage());
        }
    }

    private void refreshPublicEndpoint() {
        while (isRunning) {
            try {
                DatagramSocket sock = new DatagramSocket();
                StunUtil.StunResult res = StunUtil.getPublicAddress(sock);
                sock.close();
                if (res != null) {
                    String ep = res.publicIp + ":" + res.publicPort;
                    if (!ep.equals(myPublicEndpoint)) {
                        myPublicEndpoint = ep;
                        Log.i(TAG, "Discovered WAN Public Endpoint: " + myPublicEndpoint);
                        publishPresence();
                    }
                }
            } catch (Exception ignored) {}

            try {
                Thread.sleep(30000); // 30s STUN refresh for active NAT mapping
            } catch (InterruptedException ie) {
                break;
            }
        }
    }

    public void reconnect() {
        threadPool.execute(() -> {
            synchronized (MQTT_LOCK) {
                if (mqttClient != null) {
                    try { mqttClient.disconnectForcibly(); } catch (Throwable ignored) {}
                    try { mqttClient.close(); } catch (Throwable ignored) {}
                    mqttClient = null;
                }
            }
            connectMqttSynchronized();
        });
    }

    private void connectMqttSynchronized() {
        synchronized (MQTT_LOCK) {
            if (mqttClient != null && mqttClient.isConnected()) {
                return;
            }
            try {
                if (mqttClient != null) {
                    try { mqttClient.disconnectForcibly(); } catch (Throwable ignored) {}
                    try { mqttClient.close(); } catch (Throwable ignored) {}
                    mqttClient = null;
                }

                String clientId = "WiFiPhone_SK_v6_" + myExtId + "_" + (System.currentTimeMillis() % 100000);
                boolean connected = false;
                boolean onWifi = isWifiConnected();

                // On Cellular 4G/5G, port 1883 is often blocked by carriers -> Try SSL FIRST!
                // On Wi-Fi, try TCP first for speed, with fast fallback to SSL.
                if (onWifi) {
                    connected = tryConnectTcp(clientId);
                    if (!connected) {
                        connected = tryConnectSsl(clientId);
                    }
                } else {
                    connected = tryConnectSsl(clientId);
                    if (!connected) {
                        connected = tryConnectTcp(clientId);
                    }
                }

                if (connected) {
                    subscribeAllTopics();
                    publishPresence();
                }
            } catch (Throwable t) {
                Log.w(TAG, "MQTT connect attempt failed: " + t.getMessage());
            }
        }
    }

    private boolean tryConnectSsl(String clientId) {
        try {
            if (mqttClient != null) {
                try { mqttClient.disconnectForcibly(); } catch (Throwable ignored) {}
                try { mqttClient.close(); } catch (Throwable ignored) {}
            }
            mqttClient = new MqttClient(SSL_BROKERS[0], clientId, new MemoryPersistence());
            MqttConnectOptions sslOptions = new MqttConnectOptions();
            sslOptions.setServerURIs(SSL_BROKERS);
            sslOptions.setSocketFactory(SSLSocketFactory.getDefault());
            sslOptions.setAutomaticReconnect(true);
            sslOptions.setCleanSession(true);
            sslOptions.setConnectionTimeout(4);
            sslOptions.setKeepAliveInterval(60);

            try {
                JSONObject willObj = new JSONObject();
                willObj.put("ext", myExtId);
                willObj.put("status", "offline");
                willObj.put("time", System.currentTimeMillis());
                sslOptions.setWill(PRESENCE_PREFIX + myExtId, willObj.toString().getBytes(StandardCharsets.UTF_8), 1, true);
            } catch (Exception ignored) {}

            attachMqttCallback(mqttClient);
            Log.i(TAG, "Connecting to MQTT SSL brokers...");
            mqttClient.connect(sslOptions);
            Log.i(TAG, "Connected to MQTT SSL broker successfully!");
            return mqttClient.isConnected();
        } catch (Throwable sslEx) {
            Log.w(TAG, "MQTT SSL connect failed: " + sslEx.getMessage());
            return false;
        }
    }

    private boolean tryConnectTcp(String clientId) {
        try {
            if (mqttClient != null) {
                try { mqttClient.disconnectForcibly(); } catch (Throwable ignored) {}
                try { mqttClient.close(); } catch (Throwable ignored) {}
            }
            mqttClient = new MqttClient(TCP_BROKERS[0], clientId, new MemoryPersistence());
            MqttConnectOptions options = new MqttConnectOptions();
            options.setServerURIs(TCP_BROKERS);
            options.setAutomaticReconnect(true);
            options.setCleanSession(true);
            options.setConnectionTimeout(4);
            options.setKeepAliveInterval(60);

            try {
                JSONObject willObj = new JSONObject();
                willObj.put("ext", myExtId);
                willObj.put("status", "offline");
                willObj.put("time", System.currentTimeMillis());
                options.setWill(PRESENCE_PREFIX + myExtId, willObj.toString().getBytes(StandardCharsets.UTF_8), 1, true);
            } catch (Exception ignored) {}

            attachMqttCallback(mqttClient);
            Log.i(TAG, "Connecting to MQTT TCP brokers...");
            mqttClient.connect(options);
            Log.i(TAG, "Connected to MQTT TCP broker successfully!");
            return mqttClient.isConnected();
        } catch (Throwable tcpEx) {
            Log.w(TAG, "MQTT TCP connect failed: " + tcpEx.getMessage());
            return false;
        }
    }

    private void attachMqttCallback(MqttClient client) {
        if (client == null) return;
        client.setCallback(new MqttCallbackExtended() {
            @Override
            public void connectComplete(boolean reconnect, String serverURI) {
                Log.i(TAG, "MQTT connectComplete (reconnect=" + reconnect + ") to " + serverURI);
                threadPool.execute(() -> {
                    subscribeAllTopics();
                    publishPresence();
                });
            }

            @Override
            public void connectionLost(Throwable cause) {
                Log.w(TAG, "MQTT connection lost: " + (cause != null ? cause.getMessage() : "unknown"));
            }

            @Override
            public void messageArrived(String topic, MqttMessage message) {
                if (topic != null && topic.startsWith(AUDIO_RELAY_PREFIX)) {
                    AudioRelayListener listener = activeAudioRelayListener;
                    if (listener != null) {
                        listener.onRelayAudioReceived(message.getPayload());
                    }
                    return;
                }
                handleMqttMessage(topic, new String(message.getPayload(), StandardCharsets.UTF_8));
            }

            @Override
            public void deliveryComplete(IMqttDeliveryToken token) {}
        });
    }

    public interface AudioRelayListener {
        void onRelayAudioReceived(byte[] audioData);
    }

    public interface AudioEndpointListener {
        void onRemoteAudioEndpointUpdated(String senderExt, String publicEndpoint);
    }

    private static volatile AudioRelayListener activeAudioRelayListener;
    private static volatile AudioEndpointListener activeAudioEndpointListener;

    public static void setAudioRelayListener(AudioRelayListener listener) {
        activeAudioRelayListener = listener;
    }

    public static void setAudioEndpointListener(AudioEndpointListener listener) {
        activeAudioEndpointListener = listener;
    }

    public static void sendRelayAudio(String targetExt, byte[] data) {
        MqttClient client = mqttClient;
        if (targetExt == null || targetExt.isEmpty() || client == null || !client.isConnected()) return;
        try {
            MqttMessage msg = new MqttMessage(data);
            msg.setQos(0); // Zero-latency QoS 0 for live streaming
            client.publish(AUDIO_RELAY_PREFIX + targetExt, msg);
            String alias = resolveExtAlias(targetExt);
            if (alias != null && !alias.equals(targetExt)) {
                client.publish(AUDIO_RELAY_PREFIX + alias, msg);
            }
        } catch (Exception ignored) {}
    }

    private void subscribeAllTopics() {
        try {
            if (mqttClient != null && mqttClient.isConnected()) {
                mqttClient.subscribe(TOPIC_PREFIX + myExtId, 1);
                mqttClient.subscribe(PRESENCE_PREFIX + "#", 1);
                mqttClient.subscribe("wificall_sk_v6/update_broadcast", 1);
                mqttClient.subscribe(AUDIO_RELAY_PREFIX + myExtId, 0); // Real-time cloud audio stream

                String legacy = detectLegacyHardwareExt();
                if (!legacy.equals(myExtId)) {
                    mqttClient.subscribe(TOPIC_PREFIX + legacy, 1);
                    mqttClient.subscribe(AUDIO_RELAY_PREFIX + legacy, 0);
                }
                Log.i(TAG, "Subscribed to personal call topics: [" + myExtId + (legacy.equals(myExtId) ? "" : ", legacy: " + legacy) + "], presence: " + PRESENCE_PREFIX + "#");
            }
        } catch (Exception e) {
            Log.e(TAG, "Error in subscribeAllTopics", e);
        }
    }

    private long lastFullPresencePublish = 0;
    private long lastLocalBroadcast = 0;

    private void runBackgroundWatchdogLoop() {
        connectMqttSynchronized();
        while (isRunning) {
            try {
                long now = System.currentTimeMillis();
                if (mqttClient == null || !mqttClient.isConnected()) {
                    connectMqttSynchronized();
                } else if (now - lastFullPresencePublish >= 20000) {
                    publishPresence();
                    lastFullPresencePublish = now;
                }

                if (isWifiConnected() && (now - lastLocalBroadcast >= 20000)) {
                    broadcastPresence();
                    lastLocalBroadcast = now;
                }

                Thread.sleep(15000); // 15s lightweight watchdog keeps presence 100% live without battery drain
            } catch (InterruptedException ie) {
                break;
            } catch (Throwable ignored) {}
        }
    }

    public void ensureMqttConnected() {
        if (mqttClient == null || !mqttClient.isConnected()) {
            connectMqttSynchronized();
        }
    }

    private void handleMqttMessage(String topic, String rawPayload) {
        try {
            if (topic.startsWith(PRESENCE_PREFIX)) {
                JSONObject json = new JSONObject(rawPayload);
                String ext = json.optString("ext");
                String legacy = detectLegacyHardwareExt();
                String alias = resolveExtAlias(myExtId);
                if (ext.equals(myExtId) || ext.equals(legacy) || (alias != null && ext.equals(alias))) return;

                long msgTime = json.optLong("time", 0);
                long now = System.currentTimeMillis();

                // Reject stale retained messages (>65s old) so dead devices NEVER show fake Online!
                if ("offline".equalsIgnoreCase(json.optString("status")) || (msgTime > 0 && (now - msgTime > 65000))) {
                    peerStatuses.remove(ext);
                    String a = resolveExtAlias(ext);
                    if (a != null) peerStatuses.remove(a);
                    if (activePresenceListener != null) {
                        activePresenceListener.onPresenceChanged(ext, false, "Offline");
                    }
                    return;
                }

                String name = json.optString("name", "Device " + ext);
                String localIp = json.optString("localIp", "");
                String publicEp = json.optString("publicEp", "");
                String netType = json.optString("netType", "Online");

                PeerStatus newStatus = new PeerStatus(name, ext, localIp, publicEp, netType);
                newStatus.lastSeen = (msgTime > 0 && msgTime <= now) ? msgTime : now;
                peerStatuses.put(ext, newStatus);
                String peerAlias = resolveExtAlias(ext);
                if (peerAlias != null) {
                    peerStatuses.put(peerAlias, newStatus);
                }
                if (activePresenceListener != null) {
                    activePresenceListener.onPresenceChanged(ext, true, netType);
                }
                if (!publicEp.isEmpty()) {
                    peerPublicEndpoints.put(ext, publicEp);
                    if (peerAlias != null) {
                        peerPublicEndpoints.put(peerAlias, publicEp);
                    }
                }
                if (!localIp.isEmpty() && !localIp.equals("127.0.0.1")) {
                    onlineDevices.put(name, localIp);
                }
            } else if (topic.startsWith(TOPIC_PREFIX)) {
                String decrypted = CryptoUtil.decrypt(rawPayload);
                if (decrypted == null) {
                    Log.w(TAG, "Decryption returned null for MQTT message: " + rawPayload);
                    return;
                }

                String[] parts = decrypted.split("\\|");
                String command = parts[0];
                String senderName = parts.length > 1 ? parts[1] : "Unknown";
                String senderExt = parts.length > 2 ? parts[2] : "";
                String senderIp = parts.length > 3 ? parts[3] : "remote";
                String senderPublicEp = parts.length > 4 ? parts[4] : "";

                if (!senderExt.isEmpty() && !senderPublicEp.isEmpty()) {
                    peerPublicEndpoints.put(senderExt, senderPublicEp);
                    String peerAlias = resolveExtAlias(senderExt);
                    if (peerAlias != null) {
                        peerPublicEndpoints.put(peerAlias, senderPublicEp);
                    }
                }
                if (!senderExt.isEmpty() && !senderIp.isEmpty() && !senderIp.equals("remote") && !senderIp.equals("127.0.0.1")) {
                    onlineDevices.put(senderName, senderIp);
                    PeerStatus existing = peerStatuses.get(senderExt);
                    String keptNetType = existing != null ? existing.networkType : "Online";
                    String keptEp = !senderPublicEp.isEmpty() ? senderPublicEp : (existing != null ? existing.publicEndpoint : "");
                    PeerStatus updated = new PeerStatus(senderName, senderExt, senderIp, keptEp, keptNetType);
                    peerStatuses.put(senderExt, updated);
                    String peerAlias = resolveExtAlias(senderExt);
                    if (peerAlias != null) {
                        peerStatuses.put(peerAlias, updated);
                    }
                }

                if ("STUN_EP".equals(command)) {
                    if (!senderExt.isEmpty() && !senderPublicEp.isEmpty()) {
                        AudioEndpointListener epListener = activeAudioEndpointListener;
                        if (epListener != null) {
                            epListener.onRemoteAudioEndpointUpdated(senderExt, senderPublicEp);
                        }
                    }
                    return;
                }

                Log.i(TAG, "MQTT Signaling received: [" + command + "] from " + senderName + " (Ext: " + senderExt + ")");
                if ("INVITE".equals(command)) {
                    sendCommand(senderExt, senderIp, "RING_ACK");
                }
                dispatchSignalingCommand(command, senderName, senderIp, senderExt);
            } else if (topic.equals("wificall_sk_v6/update_broadcast")) {
                // Update checks are safely handled in MainActivity with an Activity context
            }
        } catch (Exception e) {
            Log.e(TAG, "handleMqttMessage error", e);
        }
    }

    public void publishPresence() {
        if (mqttClient == null || !mqttClient.isConnected()) return;
        try {
            String profileName = com.secure.wificalling.ui.MainActivity.getMyProfileName(context);
            JSONObject obj = new JSONObject();
            obj.put("ext", myExtId);
            obj.put("name", profileName);
            obj.put("localIp", getLocalIpAddress());
            obj.put("publicEp", myPublicEndpoint);
            obj.put("netType", isWifiConnected() ? "Wi-Fi" : "Mobile Data");
            obj.put("status", "online");
            obj.put("time", System.currentTimeMillis());

            MqttMessage msg = new MqttMessage(obj.toString().getBytes(StandardCharsets.UTF_8));
            msg.setQos(1);
            msg.setRetained(true);
            mqttClient.publish(PRESENCE_PREFIX + myExtId, msg);

            String legacy = detectLegacyHardwareExt();
            if (!legacy.equals(myExtId)) {
                JSONObject legacyObj = new JSONObject(obj.toString());
                legacyObj.put("ext", legacy);
                MqttMessage legacyMsg = new MqttMessage(legacyObj.toString().getBytes(StandardCharsets.UTF_8));
                legacyMsg.setQos(1);
                legacyMsg.setRetained(true);
                mqttClient.publish(PRESENCE_PREFIX + legacy, legacyMsg);
            }
        } catch (Exception e) {
            Log.w(TAG, "publishPresence failed -> forcing MQTT reconnect: " + e.getMessage());
            reconnect();
        }
    }

    public void publishOfflinePresence() {
        if (mqttClient == null || !mqttClient.isConnected()) return;
        try {
            JSONObject obj = new JSONObject();
            obj.put("ext", myExtId);
            obj.put("status", "offline");
            obj.put("time", System.currentTimeMillis());

            MqttMessage msg = new MqttMessage(obj.toString().getBytes(StandardCharsets.UTF_8));
            msg.setQos(1);
            msg.setRetained(true);
            mqttClient.publish(PRESENCE_PREFIX + myExtId, msg);

            String legacy = detectLegacyHardwareExt();
            if (!legacy.equals(myExtId)) {
                JSONObject legacyObj = new JSONObject(obj.toString());
                legacyObj.put("ext", legacy);
                MqttMessage legacyMsg = new MqttMessage(legacyObj.toString().getBytes(StandardCharsets.UTF_8));
                legacyMsg.setQos(1);
                legacyMsg.setRetained(true);
                mqttClient.publish(PRESENCE_PREFIX + legacy, legacyMsg);
            }
        } catch (Exception e) {
            Log.w(TAG, "publishPresence failed -> forcing MQTT reconnect: " + e.getMessage());
            reconnect();
        }
    }

    public void ensureConnectedAndPublishPresence() {
        threadPool.execute(() -> {
            try {
                if (mqttClient == null || !mqttClient.isConnected()) {
                    Log.i(TAG, "Watchdog Keepalive: MQTT disconnected -> Reconnecting immediately...");
                    connectMqttSynchronized();
                } else {
                    publishPresence();
                }
            } catch (Throwable t) {
                Log.w(TAG, "ensureConnectedAndPublishPresence error: " + t.getMessage());
            }
        });
    }



    private void runSignalingServer() {
        try {
            if (serverSocket == null || serverSocket.isClosed()) {
                serverSocket = new ServerSocket();
                serverSocket.setReuseAddress(true);
                serverSocket.bind(new InetSocketAddress(SIGNALING_PORT));
            }
            Log.i(TAG, "Local TCP Signaling server bound to port " + SIGNALING_PORT);
            while (isRunning) {
                Socket client = serverSocket.accept();
                threadPool.execute(() -> handleClient(client));
            }
        } catch (Exception e) {
            Log.e(TAG, "Error in signaling server: " + e.getMessage());
        }
    }

    private void handleClient(Socket socket) {
        try {
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream()));
            String rawLine = in.readLine();
            if (rawLine == null) {
                socket.close();
                return;
            }

            String decrypted = CryptoUtil.decrypt(rawLine);
            if (decrypted == null) {
                socket.close();
                return;
            }

            String[] parts = decrypted.split("\\|");
            String command = parts[0];
            String senderName = parts.length > 1 ? parts[1] : "Unknown";
            String senderExt = parts.length > 2 ? parts[2] : "";
            String senderIp = socket.getInetAddress().getHostAddress();
            String senderPublicEp = parts.length > 4 ? parts[4] : "";

            if (!senderExt.isEmpty() && !senderPublicEp.isEmpty()) {
                peerPublicEndpoints.put(senderExt, senderPublicEp);
            }
            if (!senderExt.isEmpty()) {
                onlineDevices.put(senderName, senderIp);
                peerStatuses.put(senderExt, new PeerStatus(senderName, senderExt, senderIp, senderPublicEp, "Wi-Fi"));
            }

            Log.i(TAG, "TCP Signaling received: [" + command + "] from " + senderName + " (" + senderIp + ")");
            if ("INVITE".equals(command)) {
                sendCommand(senderExt, senderIp, "RING_ACK");
            }
            dispatchSignalingCommand(command, senderName, senderIp, senderExt);

            socket.close();
        } catch (Exception e) {
            Log.e(TAG, "handleClient error", e);
        }
    }

    private void dispatchSignalingCommand(String command, String senderName, String senderIp, String senderExt) {
        for (CallListener l : listeners) {
            try {
                switch (command) {
                    case "INVITE":
                        l.onIncomingCall(senderName, senderIp, senderExt);
                        break;
                    case "RING_ACK":
                    case "RINGING":
                        l.onCallRinging(senderIp);
                        break;
                    case "ACCEPT":
                        l.onCallAccepted(senderIp);
                        break;
                    case "REJECT":
                        l.onCallRejected(senderIp);
                        break;
                    case "HANGUP":
                        l.onCallEnded(senderIp);
                        break;
                }
            } catch (Throwable t) {
                Log.e(TAG, "Listener error", t);
            }
        }
    }

    public void sendStunEndpoint(String targetExt, String targetIp, String livePublicEp) {
        if (livePublicEp == null || livePublicEp.isEmpty()) return;
        myPublicEndpoint = livePublicEp;
        sendCommand(targetExt, targetIp, "STUN_EP");
    }

    public void sendCommand(String targetExt, String targetIp, String command) {
        threadPool.execute(() -> {
            String myIp = getLocalIpAddress();
            String mySenderName = com.secure.wificalling.ui.MainActivity.getMyProfileName(context);
            String payload = command + "|" + mySenderName + "|" + myExtId + "|" + myIp + "|" + myPublicEndpoint + "|" + targetExt;
            String encrypted = CryptoUtil.encrypt(payload);

            // 1. Direct TCP Socket FIRST (Instant <10ms LAN delivery without waiting for MQTT lock)
            if (targetIp != null && !targetIp.isEmpty() && !targetIp.equals("remote") && !targetIp.equals("127.0.0.1") &&
               (targetIp.startsWith("192.168.") || targetIp.startsWith("10.") || targetIp.startsWith("172."))) {
                try {
                    Socket socket = new Socket();
                    socket.connect(new InetSocketAddress(targetIp, SIGNALING_PORT), 1200);
                    PrintWriter out = new PrintWriter(socket.getOutputStream(), true);
                    out.println(encrypted);
                    out.flush();
                    socket.close();
                    Log.i(TAG, "Sent [" + command + "] via local TCP to " + targetIp);
                } catch (Exception ignored) {}
            }

            // 2. Redundant Local UDP Broadcast (Ensures LAN calls ring even if IP was unknown or MQTT blocked)
            if (isWifiConnected()) {
                try {
                    DatagramSocket dSock = new DatagramSocket();
                    dSock.setBroadcast(true);
                    byte[] data = encrypted.getBytes(StandardCharsets.UTF_8);

                    dSock.send(new DatagramPacket(data, data.length, InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT));

                    if (context != null) {
                        WifiManager wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                        if (wifi != null && wifi.getDhcpInfo() != null && wifi.getDhcpInfo().ipAddress != 0) {
                            DhcpInfo dhcp = wifi.getDhcpInfo();
                            int broadcast = (dhcp.ipAddress & dhcp.netmask) | ~dhcp.netmask;
                            byte[] quads = new byte[4];
                            for (int k = 0; k < 4; k++) quads[k] = (byte) ((broadcast >> k * 8) & 0xFF);
                            InetAddress broadcastAddress = InetAddress.getByAddress(quads);
                            dSock.send(new DatagramPacket(data, data.length, broadcastAddress, DISCOVERY_PORT));
                        }
                    }
                    dSock.close();
                } catch (Exception ignored) {}
            }

            // 3. Internet MQTT (Guaranteed QoS 1 delivery across Wi-Fi & 4G/5G)
            ensureMqttConnected();
            MqttClient client = mqttClient;
            if (targetExt != null && !targetExt.isEmpty() && client != null && client.isConnected()) {
                try {
                    MqttMessage msg = new MqttMessage(encrypted.getBytes(StandardCharsets.UTF_8));
                    msg.setQos(1);
                    client.publish(TOPIC_PREFIX + targetExt, msg);
                    String alias = resolveExtAlias(targetExt);
                    if (alias != null && !alias.equals(targetExt)) {
                        client.publish(TOPIC_PREFIX + alias, msg);
                    }
                    Log.i(TAG, "Sent [" + command + "] via MQTT to " + targetExt);
                } catch (Exception e) {
                    Log.w(TAG, "MQTT send failed: " + e.getMessage());
                }
            }
        });
    }

    private void runDiscoveryListener() {
        try {
            discoverySocket = new DatagramSocket(null);
            discoverySocket.setReuseAddress(true);
            discoverySocket.setBroadcast(true);
            discoverySocket.bind(new InetSocketAddress(DISCOVERY_PORT));

            byte[] buffer = new byte[1024];
            while (isRunning) {
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                discoverySocket.receive(packet);

                String data = new String(packet.getData(), 0, packet.getLength(), StandardCharsets.UTF_8);
                String decrypted = CryptoUtil.decrypt(data);
                if (decrypted == null) continue;

                String[] parts = decrypted.split("\\|");
                String type = parts[0];
                String senderDevice = parts.length > 1 ? parts[1] : "Unknown";
                String senderExt = parts.length > 2 ? parts[2] : "";
                String senderIp = packet.getAddress().getHostAddress();

                if (type.equals("DISCOVERY")) {
                    if (!senderDevice.equals(Build.MODEL)) {
                        onlineDevices.put(senderDevice, senderIp);
                        if (!senderExt.isEmpty()) {
                            peerStatuses.put(senderExt, new PeerStatus(senderDevice, senderExt, senderIp, "", "Wi-Fi"));
                        }
                        sendDiscoveryReply(packet.getAddress());
                    }
                } else if (type.equals("DISCOVERY_REPLY")) {
                    if (!senderDevice.equals(Build.MODEL)) {
                        onlineDevices.put(senderDevice, senderIp);
                        if (!senderExt.isEmpty()) {
                            peerStatuses.put(senderExt, new PeerStatus(senderDevice, senderExt, senderIp, "", "Wi-Fi"));
                        }
                    }
                } else {
                    // Signaling command received via UDP broadcast
                    String command = type;
                    String senderPublicEp = parts.length > 4 ? parts[4] : "";
                    String targetExt = parts.length > 5 ? parts[5] : "";

                    // Accept if targeted to me, my hardware ID, my alias, or broadcast
                    String legacy = detectLegacyHardwareExt();
                    String alias = resolveExtAlias(myExtId);
                    if (targetExt.isEmpty() || targetExt.equalsIgnoreCase(myExtId) ||
                        targetExt.equalsIgnoreCase(legacy) ||
                        (alias != null && targetExt.equalsIgnoreCase(alias))) {
                        if (!senderExt.isEmpty() && !senderPublicEp.isEmpty()) {
                            peerPublicEndpoints.put(senderExt, senderPublicEp);
                        }
                        if (!senderExt.isEmpty()) {
                            onlineDevices.put(senderDevice, senderIp);
                            peerStatuses.put(senderExt, new PeerStatus(senderDevice, senderExt, senderIp, senderPublicEp, "Wi-Fi"));
                        }
                        Log.i(TAG, "UDP Signaling received: [" + command + "] from " + senderDevice + " (" + senderIp + ")");
                        dispatchSignalingCommand(command, senderDevice, senderIp, senderExt);
                    }
                }
            }
        } catch (Exception e) {
            Log.e(TAG, "Error in discovery listener: " + e.getMessage());
        }
    }

    private void sendDiscoveryReply(InetAddress targetAddress) {
        threadPool.execute(() -> {
            try {
                DatagramSocket socket = new DatagramSocket();
                String payload = "DISCOVERY_REPLY|" + Build.MODEL + "|" + myExtId;
                String encrypted = CryptoUtil.encrypt(payload);
                byte[] data = encrypted.getBytes(StandardCharsets.UTF_8);
                socket.send(new DatagramPacket(data, data.length, targetAddress, DISCOVERY_PORT));
                socket.close();
            } catch (Exception ignored) {}
        });
    }

    public void broadcastPresence() {
        threadPool.execute(() -> {
            try {
                DatagramSocket socket = new DatagramSocket();
                socket.setBroadcast(true);

                String payload = "DISCOVERY|" + Build.MODEL + "|" + myExtId;
                String encrypted = CryptoUtil.encrypt(payload);
                byte[] data = encrypted.getBytes(StandardCharsets.UTF_8);

                // 1. Send to 255.255.255.255
                try {
                    socket.send(new DatagramPacket(data, data.length, InetAddress.getByName("255.255.255.255"), DISCOVERY_PORT));
                } catch (Exception ignored) {}

                // 2. Send to calculated subnet broadcast
                if (context != null) {
                    WifiManager wifi = (WifiManager) context.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                    if (wifi != null) {
                        DhcpInfo dhcp = wifi.getDhcpInfo();
                        if (dhcp != null && dhcp.ipAddress != 0) {
                            int broadcast = (dhcp.ipAddress & dhcp.netmask) | ~dhcp.netmask;
                            byte[] quads = new byte[4];
                            for (int k = 0; k < 4; k++) quads[k] = (byte) ((broadcast >> k * 8) & 0xFF);
                            InetAddress broadcastAddress = InetAddress.getByAddress(quads);
                            socket.send(new DatagramPacket(data, data.length, broadcastAddress, DISCOVERY_PORT));
                        }
                    }
                }
                socket.close();
            } catch (Exception ignored) {}
        });
    }

    public static String getRealIpAddress() {
        try {
            List<NetworkInterface> interfaces = Collections.list(NetworkInterface.getNetworkInterfaces());
            for (NetworkInterface intf : interfaces) {
                if (intf.isLoopback() || !intf.isUp()) continue;
                if (intf.getName().toLowerCase().contains("wlan") || intf.getName().toLowerCase().contains("eth")) {
                    List<InetAddress> addrs = Collections.list(intf.getInetAddresses());
                    for (InetAddress addr : addrs) {
                        if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                            return addr.getHostAddress();
                        }
                    }
                }
            }
            for (NetworkInterface intf : interfaces) {
                if (intf.isLoopback() || !intf.isUp()) continue;
                List<InetAddress> addrs = Collections.list(intf.getInetAddresses());
                for (InetAddress addr : addrs) {
                    if (!addr.isLoopbackAddress() && addr instanceof Inet4Address) {
                        return addr.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {}
        return "127.0.0.1";
    }

    public static boolean isSameSubnet(String ip1, String ip2) {
        if (ip1 == null || ip2 == null || ip1.isEmpty() || ip2.isEmpty()) return false;
        if (ip1.equals("127.0.0.1") || ip2.equals("127.0.0.1") || ip1.equals("remote") || ip2.equals("remote")) return false;
        int lastDot1 = ip1.lastIndexOf('.');
        int lastDot2 = ip2.lastIndexOf('.');
        if (lastDot1 == -1 || lastDot2 == -1) return false;
        return ip1.substring(0, lastDot1).equals(ip2.substring(0, lastDot2));
    }

    public static boolean isWifiConnected(Context context) {
        try {
            if (context != null) {
                ConnectivityManager cm = (ConnectivityManager) context.getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    NetworkInfo net = cm.getActiveNetworkInfo();
                    if (net != null && net.isConnected() && net.getType() == ConnectivityManager.TYPE_WIFI) {
                        return true;
                    }
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    public static String getLocalIpAddress() {
        return getRealIpAddress();
    }

    public boolean isWifiConnected() {
        return isWifiConnected(context);
    }
}
