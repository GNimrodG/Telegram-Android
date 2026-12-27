package org.telegram.messenger;

import android.annotation.SuppressLint;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.LocationRequest;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.text.TextUtils;
import android.widget.Toast;

import androidx.core.app.NotificationCompat;

import org.telegram.tgnet.TLRPC;
import org.telegram.ui.LaunchActivity;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Live location shares that were started inside one of the {@link PrivateZones}. Nothing is sent
 * for them until the user has left; then the held message goes out with the position at that moment.
 * <p>
 * The service only keeps the app alive and allowed to read the location meanwhile. The shares are
 * in memory only: if the app is killed they are gone, and nothing is sent. UI thread only, except
 * for {@link #hold}.
 */
public class WaitingLocationShares extends Service implements LocationListener {

    private static final class Share {
        final int account;
        final SendMessagesHelper.SendMessageParams params;
        final long expiresAt = SystemClock.elapsedRealtime() + MAX_WAIT;

        Share(int account, SendMessagesHelper.SendMessageParams params) {
            this.account = account;
            this.params = params;
        }
    }

    private static final String ACTION_CANCEL = "cancel";
    private static final int NOTIFICATION_ID = 20562;
    /** A share forgotten at home must not start days later. */
    private static final long MAX_WAIT = 12 * 60 * 60 * 1000L;
    private static final long UPDATE_INTERVAL = 15 * 1000L;
    private static final long MAX_FIX_AGE_NANOS = 30 * 1000_000_000L;
    private static final float MAX_ACCURACY = 100;
    /** One stray fix must not start a share while the user is still at home. */
    private static final int FIXES_OUTSIDE_NEEDED = 2;

    private static final ArrayList<Share> shares = new ArrayList<>();
    private static int fixesOutside;

    private final Runnable expire = this::removeExpired;
    private LocationManager locationManager;

    /**
     * Keeps the message back if it would start a live location share inside a private zone.
     * Returns true then, and the caller must not send it.
     */
    static boolean hold(int account, SendMessagesHelper.SendMessageParams params) {
        if (!(params.location instanceof TLRPC.TL_messageMediaGeoLive) || params.location.geo == null) {
            return false;
        }
        PrivateZones.Zone zone = PrivateZones.findNear(params.location.geo.lat, params.location.geo._long);
        if (zone == null) {
            return false;
        }
        AndroidUtilities.runOnUIThread(() -> {
            // A chat has one live location at a time, so a new one replaces the one that waits.
            shares.removeIf(share -> share.account == account && share.params.peer == params.peer);
            shares.add(new Share(account, params));
            fixesOutside = 0;
            try {
                ApplicationLoader.applicationContext.startService(new Intent(ApplicationLoader.applicationContext, WaitingLocationShares.class));
                toast(LocaleController.formatString(R.string.PrivateZoneWaitingToast, zone.name));
            } catch (Exception e) {
                fail(e);
            }
        });
        return true;
    }

    /** The names of the chats that a share waits for, or null when there is none. */
    public static String getChatNames() {
        if (shares.isEmpty()) {
            return null;
        }
        Set<String> names = new LinkedHashSet<>();
        for (Share share : shares) {
            names.add(MessagesController.getInstance(share.account).getPeerName(share.params.peer));
        }
        return TextUtils.join(", ", names);
    }

    public static void cancelAll() {
        shares.clear();
        ApplicationLoader.applicationContext.stopService(new Intent(ApplicationLoader.applicationContext, WaitingLocationShares.class));
    }

    private static void fail(Exception e) {
        FileLog.e(e);
        cancelAll();
        toast(LocaleController.getString(R.string.PrivateZoneWaitingFailed));
    }

    private static void toast(String text) {
        Toast.makeText(ApplicationLoader.applicationContext, text, Toast.LENGTH_LONG).show();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_CANCEL.equals(intent.getAction())) {
            shares.clear();
        }
        if (shares.isEmpty()) {
            stopSelf();
            return START_NOT_STICKY;
        }
        try {
            showNotification();
            if (locationManager == null) {
                requestLocation();
            }
            AndroidUtilities.cancelRunOnUIThread(expire);
            AndroidUtilities.runOnUIThread(expire, MAX_WAIT + 1000);
        } catch (Exception e) {
            fail(e);
        }
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        AndroidUtilities.cancelRunOnUIThread(expire);
        if (locationManager != null) {
            locationManager.removeUpdates(this);
        }
    }

    // Without the permission this throws, and onStartCommand gives up.
    @SuppressLint("MissingPermission")
    private void requestLocation() {
        LocationManager manager = (LocationManager) getSystemService(LOCATION_SERVICE);
        locationManager = manager;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && manager.hasProvider(LocationManager.FUSED_PROVIDER)) {
            LocationRequest request = new LocationRequest.Builder(UPDATE_INTERVAL).setQuality(LocationRequest.QUALITY_HIGH_ACCURACY).build();
            manager.requestLocationUpdates(LocationManager.FUSED_PROVIDER, request, getMainExecutor(), this);
            return;
        }
        List<String> providers = manager.getAllProviders();
        for (String provider : new String[]{LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER}) {
            if (providers.contains(provider)) {
                manager.requestLocationUpdates(provider, UPDATE_INTERVAL, 0, this, Looper.getMainLooper());
            }
        }
    }

    @Override
    public void onLocationChanged(Location location) {
        removeExpired();
        if (shares.isEmpty()
                || !location.hasAccuracy() || location.getAccuracy() > MAX_ACCURACY
                || SystemClock.elapsedRealtimeNanos() - location.getElapsedRealtimeNanos() > MAX_FIX_AGE_NANOS) {
            return;
        }
        if (PrivateZones.findNear(location.getLatitude(), location.getLongitude()) != null) {
            fixesOutside = 0;
        } else if (++fixesOutside >= FIXES_OUTSIDE_NEEDED) {
            startSharing(location);
        }
    }

    private void startSharing(Location location) {
        List<Share> starting = new ArrayList<>(shares);
        shares.clear();
        for (Share share : starting) {
            if (!UserConfig.getInstance(share.account).isClientActivated()) {
                continue;
            }
            TLRPC.MessageMedia media = share.params.location;
            media.geo.lat = AndroidUtilities.fixLocationCoord(location.getLatitude());
            media.geo._long = AndroidUtilities.fixLocationCoord(location.getLongitude());
            if ((media.flags & 1) != 0) {
                media.heading = LocationController.getHeading(location);
            }
            // Its last position can still be the one at home, which would stop the new share at once.
            LocationController.getInstance(share.account).setMapLocation(location, true);
            SendMessagesHelper.getInstance(share.account).sendMessage(share.params);
        }
        stopSelf();
    }

    private void removeExpired() {
        long now = SystemClock.elapsedRealtime();
        if (shares.removeIf(share -> share.expiresAt <= now)) {
            if (shares.isEmpty()) {
                stopSelf();
            } else {
                showNotification();
            }
        }
    }

    private void showNotification() {
        Intent open = new Intent(this, LaunchActivity.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Intent cancel = new Intent(this, WaitingLocationShares.class).setAction(ACTION_CANCEL);
        String text = LocaleController.formatString(R.string.PrivateZoneWaitingText, getChatNames());
        NotificationsController.checkOtherNotificationsChannel();
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, NotificationsController.OTHER_NOTIFICATIONS_CHANNEL)
                .setSmallIcon(R.drawable.live_loc)
                .setContentTitle(LocaleController.getString(R.string.PrivateZoneWaitingTitle))
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setContentIntent(PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT))
                .addAction(0, LocaleController.getString(R.string.Cancel), PendingIntent.getService(this, 0, cancel, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, builder.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(NOTIFICATION_ID, builder.build());
        }
    }

    // Older Android versions call these, and have no default for them.
    @Override
    public void onStatusChanged(String provider, int status, Bundle extras) {
        // Nothing to do: the next position is all that matters.
    }

    @Override
    public void onProviderEnabled(String provider) {
        // Positions start to arrive again by themselves.
    }

    @Override
    public void onProviderDisabled(String provider) {
        // Keep waiting until the user turns the location back on.
    }
}
