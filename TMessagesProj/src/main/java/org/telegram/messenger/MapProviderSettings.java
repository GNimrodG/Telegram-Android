package org.telegram.messenger;

import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.common.GoogleApiAvailability;

/**
 * Chooses the map engine behind {@link ApplicationLoader#getMapsProvider()}: Google Maps, or
 * OpenStreetMap through {@link MapLibreMapsProvider}. OpenStreetMap is used when the user picks it,
 * and always when Google Play Services is missing, since Google Maps cannot work without it.
 */
public final class MapProviderSettings {

    public static final int PROVIDER_GOOGLE = 0;
    public static final int PROVIDER_OPENSTREETMAP = 1;

    private static final String PREFERENCE_KEY = "mapsProvider";

    private MapProviderSettings() {
    }

    public static int getSelectedProvider() {
        return MessagesController.getGlobalMainSettings().getInt(PREFERENCE_KEY, PROVIDER_GOOGLE);
    }

    public static void setSelectedProvider(int provider) {
        MessagesController.getGlobalMainSettings().edit().putInt(PREFERENCE_KEY, provider).apply();
        ApplicationLoader.resetMapsProvider();
    }

    public static boolean isGooglePlayServicesAvailable() {
        try {
            return GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(ApplicationLoader.applicationContext) == ConnectionResult.SUCCESS;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    public static boolean usesOpenStreetMap() {
        return getSelectedProvider() == PROVIDER_OPENSTREETMAP || !isGooglePlayServicesAvailable();
    }

    static IMapsProvider createProvider() {
        return usesOpenStreetMap() ? new MapLibreMapsProvider() : new GoogleMapsProvider();
    }
}
