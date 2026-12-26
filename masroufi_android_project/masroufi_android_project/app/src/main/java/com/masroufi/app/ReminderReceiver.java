package com.masroufi.app;

import android.app.AlarmManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.drawable.Icon;
import android.os.Build;

import java.util.Calendar;

public class ReminderReceiver extends BroadcastReceiver {

    public static final String PREFS_NAME = "masroufi_prefs";
    public static final String KEY_REMINDER_ENABLED = "reminder_enabled";
    public static final String KEY_REMINDER_HOURS = "reminder_hours";
    public static final String KEY_AUTO_VOICE = "auto_voice_on_open";

    public static final String ACTION_REMIND = "com.masroufi.app.ACTION_REMIND";
    public static final String EXTRA_AUTO_VOICE = "extra_auto_voice";

    private static final String CHANNEL_ID = "masroufi_reminders";
    private static final int NOTIF_ID = 2001;
    private static final int ALARM_REQ_CODE = 2002;

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = (intent != null) ? intent.getAction() : null;
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)
                || Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) {
            if (isEnabled(context)) {
                scheduleNext(context);
            }
            return;
        }
        if (ACTION_REMIND.equals(action)) {
            if (isEnabled(context)) {
                showNotification(context);
                scheduleNext(context);
            }
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_REMINDER_ENABLED, false);
    }

    public static int getIntervalHours(Context context) {
        return prefs(context).getInt(KEY_REMINDER_HOURS, 4);
    }

    public static boolean isAutoVoice(Context context) {
        return prefs(context).getBoolean(KEY_AUTO_VOICE, false);
    }

    public static void saveSettings(Context context, boolean enabled, int hours) {
        int safeHours = (hours == 2 || hours == 4 || hours == 6 || hours == 24) ? hours : 4;
        prefs(context).edit()
                .putBoolean(KEY_REMINDER_ENABLED, enabled)
                .putInt(KEY_REMINDER_HOURS, safeHours)
                .apply();
        if (enabled) {
            scheduleNext(context);
        } else {
            cancel(context);
        }
    }

    public static void saveAutoVoice(Context context, boolean enabled) {
        prefs(context).edit().putBoolean(KEY_AUTO_VOICE, enabled).apply();
    }

    private static long computeNextTriggerMillis(int hours) {
        Calendar cal = Calendar.getInstance();
        if (hours >= 24) {
            cal.set(Calendar.HOUR_OF_DAY, 21);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
            if (cal.getTimeInMillis() <= System.currentTimeMillis() + 60000L) {
                cal.add(Calendar.DAY_OF_YEAR, 1);
            }
            return cal.getTimeInMillis();
        }
        cal.add(Calendar.HOUR_OF_DAY, Math.max(1, hours));
        int h = cal.get(Calendar.HOUR_OF_DAY);
        if (h >= 22) {
            cal.add(Calendar.DAY_OF_YEAR, 1);
            cal.set(Calendar.HOUR_OF_DAY, 9);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
        } else if (h < 9) {
            cal.set(Calendar.HOUR_OF_DAY, 9);
            cal.set(Calendar.MINUTE, 0);
            cal.set(Calendar.SECOND, 0);
        }
        return cal.getTimeInMillis();
    }

    public static void scheduleNext(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        PendingIntent pi = buildAlarmPendingIntent(context);
        long triggerAt = computeNextTriggerMillis(getIntervalHours(context));
        am.cancel(pi);
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi);
    }

    public static void cancel(Context context) {
        AlarmManager am = (AlarmManager) context.getSystemService(Context.ALARM_SERVICE);
        if (am == null) return;
        am.cancel(buildAlarmPendingIntent(context));
    }

    private static PendingIntent buildAlarmPendingIntent(Context context) {
        Intent i = new Intent(context, ReminderReceiver.class);
        i.setAction(ACTION_REMIND);
        return PendingIntent.getBroadcast(
                context,
                ALARM_REQ_CODE,
                i,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    @SuppressWarnings("deprecation")
    public static void showNotification(Context context) {
        NotificationManager nm = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm == null) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "تذكير تسجيل المصاريف",
                    NotificationManager.IMPORTANCE_DEFAULT
            );
            ch.setDescription("تنبيهات دورية لتذكيرك بتسجيل مصاريفك اليومية");
            nm.createNotificationChannel(ch);
        }

        Intent openIntent = new Intent(context, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent openPi = PendingIntent.getActivity(
                context,
                2010,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Intent voiceIntent = new Intent(context, MainActivity.class);
        voiceIntent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        voiceIntent.putExtra(EXTRA_AUTO_VOICE, true);
        PendingIntent voicePi = PendingIntent.getActivity(
                context,
                2011,
                voiceIntent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
        String msg;
        if (hour < 15) {
            msg = "هل صرفت شيئاً حتى الآن؟ سجّله في ثوانٍ قبل أن تنساه.";
        } else if (hour < 19) {
            msg = "تذكير سريع: أضف مصاريفك الأخيرة لتبقى ميزانيتك دقيقة.";
        } else {
            msg = "قبل نهاية اليوم، سجّل مصاريفك اليومية بضغطة صوت واحدة.";
        }

        Notification.Builder builder = (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
                ? new Notification.Builder(context, CHANNEL_ID)
                : new Notification.Builder(context);

        Notification.Action voiceAction = new Notification.Action.Builder(
                Icon.createWithResource(context, android.R.drawable.ic_btn_speak_now),
                "تسجيل بالصوت",
                voicePi
        ).build();

        builder.setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle("تذكير مصروفي")
                .setContentText(msg)
                .setStyle(new Notification.BigTextStyle().bigText(msg))
                .setAutoCancel(true)
                .setContentIntent(openPi)
                .addAction(voiceAction);

        nm.notify(NOTIF_ID, builder.build());
    }
}
