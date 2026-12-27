package org.telegram.messenger;

import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.location.Location;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Places, such as home, where the live location must not be shared. A position inside a zone is
 * never sent: a running share stops there, and a new one waits in {@link WaitingLocationShares}
 * until the user has left. The zones are kept on this device only and apply to all accounts.
 */
public final class PrivateZones {

    public static final class Zone {
        public final String name;
        public final double latitude;
        public final double longitude;
        public final int radius;
        public final boolean enabled;

        public Zone(String name, double latitude, double longitude, int radius, boolean enabled) {
            this.name = name;
            this.latitude = latitude;
            this.longitude = longitude;
            this.radius = radius;
            this.enabled = enabled;
        }

        private boolean contains(Location location) {
            float[] distance = new float[1];
            Location.distanceBetween(latitude, longitude, location.getLatitude(), location.getLongitude(), distance);
            // The real position may be this much closer. Capped, or a rough network fix far away would match.
            float margin = Math.min(Math.max(location.getAccuracy(), 0), MAX_ACCURACY_MARGIN);
            return distance[0] <= radius + margin;
        }
    }

    private static final String PREFERENCE_KEY = "privateZones";
    private static final String NOTIFICATION_TAG = "private_zone";
    private static final int NOTIFICATION_ID = 6;
    private static final float MAX_ACCURACY_MARGIN = 100;

    /** Never modified in place: it is read on the location thread and replaced on the UI thread. */
    private static volatile List<Zone> zones;

    private PrivateZones() {
    }

    public static List<Zone> getZones() {
        List<Zone> result = zones;
        if (result == null) {
            synchronized (PrivateZones.class) {
                result = zones;
                if (result == null) {
                    zones = result = load();
                }
            }
        }
        return result;
    }

    /** Puts {@code zone} in the place of {@code old}; a null {@code old} adds it, a null {@code zone} deletes. */
    public static synchronized void replace(Zone old, Zone zone) {
        ArrayList<Zone> result = new ArrayList<>(getZones());
        int index = result.indexOf(old);
        if (index >= 0) {
            result.remove(index);
        } else {
            index = result.size();
        }
        if (zone != null) {
            result.add(index, zone);
        }
        zones = Collections.unmodifiableList(result);
        save(result);
    }

    /**
     * Stops every live location share of this account when {@code location} is inside a zone.
     * Returns true then, and the caller must not send the location.
     */
    static boolean stopSharingInside(LocationController controller, Location location) {
        Zone zone = find(location);
        if (zone == null) {
            return false;
        }
        controller.removeAllLocationSharings();
        AndroidUtilities.runOnUIThread(() -> showStoppedNotification(zone));
        return true;
    }

    /**
     * Tells the user, and returns true, when {@code location} is inside a zone and so must not be sent
     * to extend a live location share.
     */
    public static boolean blocksSharing(BaseFragment fragment, Location location) {
        Zone zone = find(location);
        if (zone == null) {
            return false;
        }
        if (fragment.getParentActivity() != null) {
            new AlertDialog.Builder(fragment.getParentActivity(), fragment.getResourceProvider())
                    .setTitle(LocaleController.getString(R.string.PrivateZoneBlockedTitle))
                    .setMessage(LocaleController.formatString(R.string.PrivateZoneBlockedText, zone.name))
                    .setPositiveButton(LocaleController.getString(R.string.OK), null)
                    .show();
        }
        return true;
    }

    /**
     * The zone that a point is in, or close enough to that it can't be told apart from being inside,
     * or null. For a new share, so that one doesn't start right at the edge and stop again.
     */
    static Zone findNear(double latitude, double longitude) {
        Location location = new Location("");
        location.setLatitude(latitude);
        location.setLongitude(longitude);
        location.setAccuracy(MAX_ACCURACY_MARGIN);
        return find(location);
    }

    private static Zone find(Location location) {
        if (location == null) {
            return null;
        }
        for (Zone zone : getZones()) {
            if (zone.enabled && zone.contains(location)) {
                return zone;
            }
        }
        return null;
    }

    private static void showStoppedNotification(Zone zone) {
        try {
            Context context = ApplicationLoader.applicationContext;
            Intent intent = new Intent(context, LaunchActivity.class);
            intent.setAction(Intent.ACTION_MAIN);
            intent.addCategory(Intent.CATEGORY_LAUNCHER);
            String text = LocaleController.formatString(R.string.PrivateZoneStoppedText, zone.name);
            NotificationsController.checkOtherNotificationsChannel();
            NotificationCompat.Builder builder = new NotificationCompat.Builder(context, NotificationsController.OTHER_NOTIFICATIONS_CHANNEL)
                    .setSmallIcon(R.drawable.live_loc)
                    .setContentTitle(LocaleController.getString(R.string.PrivateZoneStoppedTitle))
                    .setContentText(text)
                    .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(PendingIntent.getActivity(context, 0, intent, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                    .setAutoCancel(true);
            NotificationManagerCompat.from(context).notify(NOTIFICATION_TAG, NOTIFICATION_ID, builder.build());
        } catch (Throwable e) {
            FileLog.e(e);
        }
    }

    private static List<Zone> load() {
        ArrayList<Zone> result = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(MessagesController.getGlobalMainSettings().getString(PREFERENCE_KEY, "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject object = array.getJSONObject(i);
                result.add(new Zone(
                        object.getString("name"),
                        object.getDouble("lat"),
                        object.getDouble("long"),
                        object.getInt("radius"),
                        object.getBoolean("enabled")
                ));
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return Collections.unmodifiableList(result);
    }

    private static void save(List<Zone> zones) {
        try {
            JSONArray array = new JSONArray();
            for (Zone zone : zones) {
                array.put(new JSONObject()
                        .put("name", zone.name)
                        .put("lat", zone.latitude)
                        .put("long", zone.longitude)
                        .put("radius", zone.radius)
                        .put("enabled", zone.enabled));
            }
            MessagesController.getGlobalMainSettings().edit().putString(PREFERENCE_KEY, array.toString()).apply();
        } catch (Exception e) {
            FileLog.e(e);
        }
    }
}
