package in.brandique.moku;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

import org.json.JSONArray;

/**
 * WhatsApp-style grouped notifications: all messages from one chat live in
 * ONE notification entry that updates with the latest lines and a count,
 * instead of a separate notification per message.
 */
public class NotifyHelper {

    public static int idFor(String key) {
        return 5000 + Math.abs(key.hashCode() % 80000);
    }

    public static void postGrouped(Context context, String title,
                                   String body, String key) {
        try {
            SharedPreferences prefs =
                    context.getSharedPreferences("moku", Context.MODE_PRIVATE);
            String linesKey = "notif_lines_" + key;
            String countKey = "notif_count_" + key;
            JSONArray lines;
            try {
                lines = new JSONArray(prefs.getString(linesKey, "[]"));
            } catch (Exception e) {
                lines = new JSONArray();
            }
            lines.put(body);
            while (lines.length() > 7) lines.remove(0);
            int count = prefs.getInt(countKey, 0) + 1;
            prefs.edit()
                    .putString(linesKey, lines.toString())
                    .putInt(countKey, count)
                    .apply();

            NotificationManager nm = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            PendingIntent pi = PendingIntent.getActivity(context, idFor(key),
                    new Intent(context, MainActivity.class),
                    PendingIntent.FLAG_UPDATE_CURRENT
                            | PendingIntent.FLAG_IMMUTABLE);

            Notification.InboxStyle style = new Notification.InboxStyle()
                    .setBigContentTitle(title);
            for (int i = 0; i < lines.length(); i++)
                style.addLine(lines.optString(i));
            if (count > 1) style.setSummaryText(count + " new messages");

            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(context, "moku_messages")
                    : new Notification.Builder(context);
            Notification n = builder
                    .setSmallIcon(R.drawable.ic_launcher)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setSubText(count > 1 ? count + " new messages" : null)
                    .setNumber(count)
                    .setStyle(style)
                    .setGroup("moku_chats")
                    .setAutoCancel(true)
                    .setContentIntent(pi)
                    .setDefaults(Notification.DEFAULT_SOUND
                            | Notification.DEFAULT_VIBRATE)
                    .build();
            nm.notify(idFor(key), n);
        } catch (Exception ignored) { }
    }

    public static void clear(Context context, String key) {
        try {
            SharedPreferences prefs =
                    context.getSharedPreferences("moku", Context.MODE_PRIVATE);
            prefs.edit()
                    .remove("notif_lines_" + key)
                    .remove("notif_count_" + key)
                    .apply();
            NotificationManager nm = (NotificationManager)
                    context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(idFor(key));
        } catch (Exception ignored) { }
    }
}
