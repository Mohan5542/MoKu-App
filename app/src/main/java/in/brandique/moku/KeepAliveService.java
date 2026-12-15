package in.brandique.moku;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Keeps MoKu reachable while the app UI is closed.
 *
 * Two jobs:
 * 1. Foreground service so Android does not kill the process (quiet ongoing
 *    notification, as Android requires).
 * 2. A native MQTT listener on the free public relays, subscribed to this
 *    phone's hashed inbox topic. When an encrypted message arrives and the
 *    app UI is not in the foreground, it posts a "New private message"
 *    notification with sound — WhatsApp-style, without any database or
 *    push server of ours. The listener cannot read messages (end-to-end
 *    encrypted); it only sees that something arrived.
 *
 * If the phone itself has no internet or is switched off, nothing can
 * notify (true for WhatsApp too); the queued message notifies as soon as
 * connectivity returns.
 */
public class KeepAliveService extends Service {

    static final String CHANNEL_ID = "moku_connection";
    static final String PREF_NOTIFY_TOPIC = "notify_topic";
    static final String PREF_NOTIFICATIONS = "notifications_enabled";
    private static final int NOTIFICATION_ID = 1001;

    private static final String[][] BROKERS = {
            {"broker.emqx.io", "8883"},
            {"broker.hivemq.com", "8883"},
    };

    private final Set<String> startedFor = new HashSet<>();
    private final Set<String> notifiedMids = new HashSet<>();
    private volatile boolean running = true;

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification notification = builder
                .setSmallIcon(R.drawable.ic_launcher)
                .setContentTitle("MoKu")
                .setContentText("Private chat connected 🔒")
                .setOngoing(true)
                .setContentIntent(pi)
                .build();
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIFICATION_ID, notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
        startListeners();
        return START_STICKY;
    }

    private void startListeners() {
        SharedPreferences prefs = getSharedPreferences("moku", MODE_PRIVATE);
        String topics = prefs.getString(PREF_NOTIFY_TOPIC, null);
        if (topics == null) return;
        for (String topic : topics.split(",")) {
            if (topic.isEmpty()) continue;
            for (String[] broker : BROKERS) {
                String key = broker[0] + "|" + topic;
                synchronized (startedFor) {
                    if (startedFor.contains(key)) continue;
                    startedFor.add(key);
                }
                final String topicBase = topic;
                Thread t = new Thread(
                        () -> listenLoop(broker[0],
                                Integer.parseInt(broker[1]), topicBase),
                        "moku-notify-" + broker[0]);
                t.setDaemon(true);
                t.start();
            }
        }
    }

    private void listenLoop(String host, int port, String topicBase) {
        long backoff = 3000;
        while (running) {
            try {
                connectAndListen(host, port, topicBase);
                backoff = 3000;
            } catch (Exception e) {
                // Relay unreachable: wait and retry. The other relay and the
                // in-app connection are independent safety nets.
            }
            try { Thread.sleep(backoff); } catch (InterruptedException e) { return; }
            backoff = Math.min(backoff * 2, 60000);
        }
    }

    private void connectAndListen(String host, int port, String topicBase)
            throws Exception {
        SSLSocketFactory factory =
                (SSLSocketFactory) SSLSocketFactory.getDefault();
        try (SSLSocket socket = (SSLSocket) factory.createSocket(host, port)) {
            socket.setSoTimeout(90000);
            socket.startHandshake();
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();

            String hash = topicBase.contains("/")
                    ? topicBase.split("/")[1] : topicBase;
            String clientId = "moku-notify-" + hash.substring(0,
                    Math.min(20, hash.length()));
            // CONNECT: MQTT 3.1.1, persistent session (cleanSession=0),
            // keepalive 60s, no will.
            ByteArrayOutputStream vh = new ByteArrayOutputStream();
            writeString(vh, "MQTT");
            vh.write(4);          // protocol level
            vh.write(0x00);       // flags: persistent session
            vh.write(0); vh.write(60);
            ByteArrayOutputStream payload = new ByteArrayOutputStream();
            writeString(payload, clientId);
            writePacket(out, 0x10, concat(vh.toByteArray(), payload.toByteArray()));

            // SUBSCRIBE inbox QoS1
            ByteArrayOutputStream sub = new ByteArrayOutputStream();
            sub.write(0); sub.write(1);
            writeString(sub, topicBase + "/in");
            sub.write(1);
            writePacket(out, 0x82, sub.toByteArray());

            long lastPing = System.currentTimeMillis();
            byte[] buffer = new byte[0];
            byte[] chunk = new byte[8192];
            while (running) {
                if (System.currentTimeMillis() - lastPing > 45000) {
                    writePacket(out, 0xC0, new byte[0]); // PINGREQ
                    lastPing = System.currentTimeMillis();
                }
                int n;
                try {
                    n = in.read(chunk);
                } catch (java.net.SocketTimeoutException e) {
                    continue;
                }
                if (n < 0) return;
                byte[] merged = new byte[buffer.length + n];
                System.arraycopy(buffer, 0, merged, 0, buffer.length);
                System.arraycopy(chunk, 0, merged, buffer.length, n);
                buffer = merged;

                int[] parsed;
                while ((parsed = tryParsePacket(buffer)) != null) {
                    int type = parsed[0], flags = parsed[1];
                    int bodyStart = parsed[2], bodyLen = parsed[3];
                    int total = bodyStart + bodyLen;
                    if (type == 3) { // PUBLISH
                        handlePublish(out, flags, buffer, bodyStart, bodyLen);
                    }
                    byte[] rest = new byte[buffer.length - total];
                    System.arraycopy(buffer, total, rest, 0, rest.length);
                    buffer = rest;
                }
            }
        }
    }

    private void handlePublish(OutputStream out, int flags, byte[] buf,
                               int start, int len) throws Exception {
        if (len < 2) return;
        int topicLen = ((buf[start] & 0xFF) << 8) | (buf[start + 1] & 0xFF);
        int off = start + 2 + topicLen;
        int qos = (flags >> 1) & 3;
        if (qos == 1 && off + 1 < start + len) {
            // PUBACK so the relay knows this session received it. The app's
            // own session still gets its copy for actual delivery.
            writePacket(out, 0x40, new byte[]{buf[off], buf[off + 1]});
            off += 2;
        }
        String payload = new String(buf, off, start + len - off,
                StandardCharsets.UTF_8);
        maybeNotify(payload);
    }

    private void maybeNotify(String payload) {
        SharedPreferences prefs = getSharedPreferences("moku", MODE_PRIVATE);
        if (!prefs.getBoolean(PREF_NOTIFICATIONS, true)) return;
        if (MainActivity.isForeground) return; // in-app UI handles it
        String muted = prefs.getString("muted_codes", "[]");
        Matcher fromM = Pattern.compile("\"from\":\"([^\"]+)\"")
                .matcher(payload);
        if (fromM.find() && muted.contains(fromM.group(1))) return;
        boolean isMessage = payload.contains("\"t\":\"msg\"");
        boolean isRequest = payload.contains("\"t\":\"req\"");
        if (!isMessage && !isRequest) return;
        // Only real user messages / requests / calls carry notify:true.
        // Typing, delivered, seen, reactions, profile sync and other
        // control signals must NEVER raise a notification.
        if (!payload.contains("\"notify\":true")) return;
        String myCode = prefs.getString("my_code", "");
        Matcher fromCheck = Pattern.compile("\"from\":\"([^\"]+)\"")
                .matcher(payload);
        if (fromCheck.find() && fromCheck.group(1).equals(myCode)) return;
        Matcher m = Pattern.compile("\"mid\":\"([^\"]+)\"").matcher(payload);
        String mid = m.find() ? m.group(1) : payload.hashCode() + "";
        synchronized (notifiedMids) {
            if (notifiedMids.contains(mid)) return;
            notifiedMids.add(mid);
            if (notifiedMids.size() > 500) notifiedMids.clear();
        }
        String fromCode = "";
        Matcher fromM2 = Pattern.compile("\"from\":\"([^\"]+)\"")
                .matcher(payload);
        if (fromM2.find()) fromCode = fromM2.group(1);
        String peerName = "";
        try {
            peerName = new org.json.JSONObject(
                    prefs.getString("peer_names", "{}"))
                    .optString(fromCode, "");
        } catch (Exception ignored) { }
        String title = isRequest ? "MoKu chat request"
                : (peerName.isEmpty() ? "MoKu" : peerName);
        String body = isRequest
                ? "Someone wants to chat with you privately"
                : "New private message \uD83D\uDD12";
        NotifyHelper.postGrouped(this, title, body,
                fromCode.isEmpty() ? "moku_general" : fromCode);
    }

    // ---- minimal MQTT codec ----
    private static void writeString(ByteArrayOutputStream out, String s)
            throws Exception {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        out.write(b.length >> 8);
        out.write(b.length & 0xFF);
        out.write(b);
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] r = new byte[a.length + b.length];
        System.arraycopy(a, 0, r, 0, a.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }

    private static void writePacket(OutputStream out, int type, byte[] body)
            throws Exception {
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        packet.write(type);
        int len = body.length;
        do {
            int digit = len % 128;
            len /= 128;
            if (len > 0) digit |= 0x80;
            packet.write(digit);
        } while (len > 0);
        packet.write(body);
        out.write(packet.toByteArray());
        out.flush();
    }

    /** Returns {type, flags, bodyStart, bodyLen} or null if incomplete. */
    private static int[] tryParsePacket(byte[] buf) {
        if (buf.length < 2) return null;
        int mult = 1, len = 0, i = 1, digit;
        do {
            if (i >= buf.length) return null;
            digit = buf[i++] & 0xFF;
            len += (digit & 127) * mult;
            mult *= 128;
        } while ((digit & 128) != 0);
        if (buf.length < i + len) return null;
        return new int[]{buf[0] >> 4, buf[0] & 15, i, len};
    }

    @Override
    public void onDestroy() {
        running = false;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
