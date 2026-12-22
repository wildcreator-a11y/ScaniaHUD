package com.scania.hud;

import android.app.Notification;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSession;
import android.os.Bundle;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;

public class MediaListenerService extends NotificationListenerService {

    private static String lastSentPayload = "";

    @Override
    public void onNotificationPosted(StatusBarNotification sbn) {
        if (sbn == null || sbn.getNotification() == null) return;
        Bundle extras = sbn.getNotification().extras;
        if (extras == null) return;

        String pkg = sbn.getPackageName() != null ? sbn.getPackageName().toLowerCase() : "";
        String station = "ANDROID";
        String freq = "MEDIA";
        int srcCode = 32; // 0x20 = SD/USB/Media

        if (pkg.contains("radio") || pkg.contains("fm") || pkg.contains("tuner")) {
            station = "FM RADIO";
            freq = "TUNER";
            srcCode = 1; // 0x01 = FM
        } else if (pkg.contains("bluetooth") || pkg.contains("bt")) {
            station = "BT AUDIO";
            freq = "PHONE";
            srcCode = 48; // 0x30 = BT
        } else if (pkg.contains("yandex") || pkg.contains("music") || pkg.contains("aimp") || pkg.contains("youtube")) {
            station = "MEDIA";
            freq = "PLAYER";
            srcCode = 32;
        } else {
            // Пропускаем обычные системные уведомления без медиа-токена
            if (!extras.containsKey(Notification.EXTRA_MEDIA_SESSION)) return;
        }

        String title = "";
        String artist = "";

        MediaSession.Token token = extras.getParcelable(Notification.EXTRA_MEDIA_SESSION);
        if (token != null) {
            try {
                MediaController controller = new MediaController(this, token);
                MediaMetadata meta = controller.getMetadata();
                if (meta != null) {
                    CharSequence t = meta.getText(MediaMetadata.METADATA_KEY_TITLE);
                    CharSequence a = meta.getText(MediaMetadata.METADATA_KEY_ARTIST);
                    if (t != null) title = t.toString();
                    if (a != null) artist = a.toString();
                }
            } catch (Exception ignored) {}
        }

        if (title.isEmpty()) {
            CharSequence nt = extras.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence nx = extras.getCharSequence(Notification.EXTRA_TEXT);
            if (nt != null) title = nt.toString();
            if (nx != null) artist = nx.toString();
        }

        String fullTrack = artist.isEmpty() ? title : (artist + " - " + title);
        fullTrack = fullTrack.replace('\n', ' ').replace('\r', ' ').replace('|', '/').trim();
        if (fullTrack.isEmpty()) return;

        String cmd = "TXT:" + station + "|" + freq + "|" + fullTrack;
        if (!cmd.equals(lastSentPayload)) {
            lastSentPayload = cmd;
            HudService.sendMediaToEsp(srcCode, cmd);
        }
    }
}
