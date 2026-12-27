package org.telegram.ui;

import static org.telegram.messenger.AndroidUtilities.dp;
import static org.telegram.messenger.LocaleController.getString;

import android.Manifest;
import android.content.Context;
import android.location.Location;
import android.location.LocationManager;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;

import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.ApplicationLoader;
import org.telegram.messenger.FileLog;
import org.telegram.messenger.IMapsProvider;
import org.telegram.messenger.LocaleController;
import org.telegram.messenger.PrivateZones;
import org.telegram.messenger.R;
import org.telegram.ui.ActionBar.ActionBar;
import org.telegram.ui.ActionBar.AlertDialog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.ActionBar.Theme;
import org.telegram.ui.Cells.EditTextCell;
import org.telegram.ui.Cells.TextCheckCell;
import org.telegram.ui.Cells.TextSettingsCell;
import org.telegram.ui.Components.LayoutHelper;
import org.telegram.ui.Components.PermissionRequest;
import org.telegram.ui.Components.SeekBarView;

/**
 * Adds or changes one of the {@link PrivateZones}: the map is moved under a fixed pin, and a circle
 * shows the zone. Uses the map directly rather than the place picker, which looks addresses up online.
 */
public class PrivateZoneEditActivity extends BaseFragment {

    private static final int DONE_BUTTON = 1;
    private static final int[] RADIUS_STEPS = {100, 150, 200, 300, 400, 500, 750, 1000, 1500, 2000, 3000, 5000};
    private static final int DEFAULT_RADIUS = 300;
    private static final int MAX_NAME_LENGTH = 32;

    private final PrivateZones.Zone zone;
    private int radius;

    private EditTextCell nameCell;
    private TextSettingsCell radiusCell;
    private TextCheckCell enabledCell;
    private View pin;

    private IMapsProvider.IMapView mapView;
    private IMapsProvider.IMap map;
    private IMapsProvider.ICircle circle;
    private boolean mapCreated;
    private boolean resumed;
    /** Whether the map shows a chosen place, and not the whole world it starts with. */
    private boolean positioned;

    /** @param zone the zone to change, or null to add one */
    public PrivateZoneEditActivity(PrivateZones.Zone zone) {
        this.zone = zone;
        radius = zone != null ? zone.radius : DEFAULT_RADIUS;
    }

    @Override
    public View createView(Context context) {
        actionBar.setBackButtonImage(R.drawable.ic_ab_back);
        actionBar.setAllowOverlayTitle(true);
        actionBar.setTitle(getString(zone != null ? R.string.PrivateZoneEdit : R.string.PrivateZoneAdd));
        actionBar.setActionBarMenuOnItemClick(new ActionBar.ActionBarMenuOnItemClick() {
            @Override
            public void onItemClick(int id) {
                if (id == -1) {
                    finishFragment();
                } else if (id == DONE_BUTTON) {
                    save();
                }
            }
        });
        actionBar.createMenu().addItemWithWidth(DONE_BUTTON, R.drawable.ic_ab_done, dp(56), getString(R.string.Done));

        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setBackgroundColor(Theme.getColor(Theme.key_windowBackgroundWhite, getResourceProvider()));
        content.addView(createMap(context), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 0, 1f));

        nameCell = new EditTextCell(context, getString(R.string.PrivateZoneName), false, false, MAX_NAME_LENGTH, getResourceProvider());
        nameCell.setDivider(true);
        if (zone != null) {
            nameCell.setText(zone.name);
        }
        content.addView(nameCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        radiusCell = new TextSettingsCell(context, getResourceProvider());
        content.addView(radiusCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        content.addView(createRadiusBar(context), LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, 38, 5, 0, 5, 4));
        updateRadius();

        enabledCell = new TextCheckCell(context, getResourceProvider());
        enabledCell.setTextAndCheck(getString(R.string.PrivateZoneEnabled), zone == null || zone.enabled, zone != null);
        enabledCell.setBackground(Theme.getSelectorDrawable(false));
        enabledCell.setOnClickListener(v -> enabledCell.setChecked(!enabledCell.isChecked()));
        content.addView(enabledCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));

        if (zone != null) {
            TextSettingsCell deleteCell = new TextSettingsCell(context, getResourceProvider());
            deleteCell.setText(getString(R.string.PrivateZoneDelete), false);
            deleteCell.setTextColor(Theme.getColor(Theme.key_text_RedRegular, getResourceProvider()));
            deleteCell.setBackground(Theme.getSelectorDrawable(false));
            deleteCell.setOnClickListener(v -> confirmDelete());
            content.addView(deleteCell, LayoutHelper.createLinear(LayoutHelper.MATCH_PARENT, LayoutHelper.WRAP_CONTENT));
        }
        return fragmentView = content;
    }

    private View createMap(Context context) {
        FrameLayout container = new FrameLayout(context);
        mapView = ApplicationLoader.getMapsProvider().onCreateMapView(context);
        container.addView(mapView.getView(), LayoutHelper.createFrame(LayoutHelper.MATCH_PARENT, LayoutHelper.MATCH_PARENT));

        ImageView pinView = new ImageView(context);
        pinView.setImageResource(R.drawable.map_pin2);
        // Its tip, not its middle, marks the place.
        container.addView(pinView, LayoutHelper.createFrame(28, 48, Gravity.CENTER, 0, 0, 0, 48));
        pin = pinView;

        ImageView myLocationButton = new ImageView(context);
        myLocationButton.setScaleType(ImageView.ScaleType.CENTER);
        myLocationButton.setImageResource(R.drawable.msg_current_location);
        myLocationButton.setColorFilter(Theme.getColor(Theme.key_location_actionIcon, getResourceProvider()));
        myLocationButton.setBackground(Theme.createSimpleSelectorCircleDrawable(dp(44),
                Theme.getColor(Theme.key_location_actionBackground, getResourceProvider()),
                Theme.getColor(Theme.key_location_actionPressedBackground, getResourceProvider())));
        myLocationButton.setContentDescription(getString(R.string.AccDescrMyLocation));
        myLocationButton.setOnClickListener(v -> requestMyLocation());
        container.addView(myLocationButton, LayoutHelper.createFrame(44, 44, Gravity.RIGHT | Gravity.BOTTOM, 0, 0, 12, 12));

        try {
            mapView.onCreate(null);
            ApplicationLoader.getMapsProvider().initializeMaps(ApplicationLoader.applicationContext);
            mapCreated = true;
            mapView.getMapAsync(this::onMapReady);
            if (resumed) {
                mapView.onResume();
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return container;
    }

    private View createRadiusBar(Context context) {
        SeekBarView bar = new SeekBarView(context, getResourceProvider());
        bar.setReportChanges(true);
        bar.setDelegate(new SeekBarView.SeekBarViewDelegate() {
            @Override
            public void onSeekBarDrag(boolean stop, float progress) {
                radius = RADIUS_STEPS[Math.round(progress * (RADIUS_STEPS.length - 1))];
                updateRadius();
                if (stop && positioned && map != null) {
                    map.animateCamera(cameraTo(map.getCameraPosition().target));
                }
            }

            @Override
            public CharSequence getContentDescription() {
                return LocaleController.formatDistance(radius, 2);
            }

            @Override
            public int getStepsCount() {
                return RADIUS_STEPS.length - 1;
            }
        });
        int step = 0;
        while (step < RADIUS_STEPS.length - 1 && RADIUS_STEPS[step] < radius) {
            step++;
        }
        bar.setProgress(step / (float) (RADIUS_STEPS.length - 1));
        return bar;
    }

    private void updateRadius() {
        radiusCell.setTextAndValue(getString(R.string.PrivateZoneRadius), LocaleController.formatDistance(radius, 2), false);
        if (circle != null) {
            circle.setRadius(radius);
        }
    }

    private void onMapReady(IMapsProvider.IMap readyMap) {
        if (isFinished || mapView == null) {
            return;
        }
        map = readyMap;
        boolean dark = AndroidUtilities.computePerceivedBrightness(Theme.getColor(Theme.key_windowBackgroundWhite, getResourceProvider())) < 0.721f;
        if (dark) {
            map.setMapStyle(ApplicationLoader.getMapsProvider().loadRawResourceStyle(ApplicationLoader.applicationContext, R.raw.mapstyle_night));
        }
        map.getUiSettings().setMyLocationButtonEnabled(false);
        map.getUiSettings().setZoomControlsEnabled(false);
        map.getUiSettings().setCompassEnabled(false);

        if (zone != null) {
            moveTo(new IMapsProvider.LatLng(zone.latitude, zone.longitude));
        } else {
            Location location = hasLocationPermission() ? getLastLocation() : null;
            if (location != null) {
                moveTo(new IMapsProvider.LatLng(location.getLatitude(), location.getLongitude()));
            }
        }

        circle = map.addCircle(ApplicationLoader.getMapsProvider().onCreateCircleOptions()
                .center(map.getCameraPosition().target)
                .radius(radius)
                .strokeColor(dark ? 0x9666A3D7 : 0x964286F5)
                .fillColor(dark ? 0x3066A3D7 : 0x304286F5)
                .strokeWidth(dp(1.5f)));
        map.setOnCameraMoveListener(this::centerCircle);
        map.setOnCameraIdleListener(this::centerCircle);
        map.setOnCameraMoveStartedListener(reason -> {
            if (reason == IMapsProvider.OnCameraMoveStartedListener.REASON_GESTURE) {
                positioned = true;
            }
        });
        showMyLocation();
    }

    private void centerCircle() {
        if (map != null && circle != null) {
            circle.setCenter(map.getCameraPosition().target);
        }
    }

    private void moveTo(IMapsProvider.LatLng place) {
        positioned = true;
        map.moveCamera(cameraTo(place));
    }

    /** Shows the place with the whole zone, and some of its surroundings, around it. */
    private IMapsProvider.ICameraUpdate cameraTo(IMapsProvider.LatLng place) {
        double widthDp = AndroidUtilities.displaySize.x / AndroidUtilities.density;
        double metersPerDp = 3.0 * radius / widthDp;
        double metersPerDpAtZoom0 = 156543.03 * Math.cos(Math.toRadians(place.latitude));
        double zoom = Math.log(metersPerDpAtZoom0 / metersPerDp) / Math.log(2);
        return ApplicationLoader.getMapsProvider().newCameraUpdateLatLngZoom(place, (float) Math.max(2, zoom));
    }

    private static boolean hasLocationPermission() {
        return PermissionRequest.hasPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                || PermissionRequest.hasPermission(Manifest.permission.ACCESS_FINE_LOCATION);
    }

    /** Shows the blue dot and, on an empty map, goes there as soon as the position is known. */
    @SuppressWarnings("MissingPermission")
    private void showMyLocation() {
        if (map == null || !hasLocationPermission()) {
            return;
        }
        try {
            map.setMyLocationEnabled(true);
            map.setOnMyLocationChangeListener(location -> {
                if (!positioned && location != null) {
                    moveTo(new IMapsProvider.LatLng(location.getLatitude(), location.getLongitude()));
                }
            });
        } catch (Exception e) {
            FileLog.e(e);
        }
    }

    private void requestMyLocation() {
        PermissionRequest.ensureEitherPermission(
                R.raw.permission_request_location,
                R.string.PermissionNoLocationFriends,
                new String[]{Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION},
                granted -> {
                    if (!granted || map == null) {
                        return;
                    }
                    Location location = getLastLocation();
                    if (location != null) {
                        positioned = true;
                        map.animateCamera(cameraTo(new IMapsProvider.LatLng(location.getLatitude(), location.getLongitude())));
                    } else {
                        positioned = false;
                    }
                    showMyLocation();
                }
        );
    }

    /** The newest position any location provider remembers. */
    @SuppressWarnings("MissingPermission")
    private static Location getLastLocation() {
        Location newest = null;
        try {
            LocationManager manager = (LocationManager) ApplicationLoader.applicationContext.getSystemService(Context.LOCATION_SERVICE);
            for (String provider : manager.getProviders(true)) {
                Location location = manager.getLastKnownLocation(provider);
                if (location != null && (newest == null || location.getElapsedRealtimeNanos() > newest.getElapsedRealtimeNanos())) {
                    newest = location;
                }
            }
        } catch (Exception e) {
            FileLog.e(e);
        }
        return newest;
    }

    private void save() {
        if (map == null || !positioned) {
            AndroidUtilities.shakeViewSpring(pin);
            return;
        }
        String name = nameCell.getText().toString().trim();
        if (TextUtils.isEmpty(name)) {
            name = getString(R.string.PrivateZoneDefaultName);
        }
        IMapsProvider.LatLng center = map.getCameraPosition().target;
        PrivateZones.replace(zone, new PrivateZones.Zone(name, center.latitude, center.longitude, radius, enabledCell.isChecked()));
        finishFragment();
    }

    private void confirmDelete() {
        showDialog(new AlertDialog.Builder(getParentActivity(), getResourceProvider())
                .setTitle(getString(R.string.PrivateZoneDelete))
                .setMessage(LocaleController.formatString(R.string.PrivateZoneDeleteText, zone.name))
                .setPositiveButton(getString(R.string.Delete), (dialog, which) -> {
                    PrivateZones.replace(zone, null);
                    finishFragment();
                })
                .setNegativeButton(getString(R.string.Cancel), null)
                .create());
    }

    @Override
    public boolean isSwipeBackEnabled(MotionEvent event) {
        return false; // the gesture moves the map
    }

    @Override
    public void onResume() {
        super.onResume();
        AndroidUtilities.requestAdjustResize(getParentActivity(), classGuid);
        resumed = true;
        if (mapView != null && mapCreated) {
            try {
                mapView.onResume();
            } catch (Throwable e) {
                FileLog.e(e);
            }
        }
    }

    @Override
    public void onPause() {
        super.onPause();
        resumed = false;
        if (mapView != null && mapCreated) {
            try {
                mapView.onPause();
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
    }

    @Override
    public void onFragmentDestroy() {
        super.onFragmentDestroy();
        AndroidUtilities.removeAdjustResize(getParentActivity(), classGuid);
        if (mapView != null && mapCreated) {
            try {
                mapView.onDestroy();
            } catch (Exception e) {
                FileLog.e(e);
            }
        }
        mapView = null;
        map = null;
        circle = null;
    }

    @Override
    public void onLowMemory() {
        super.onLowMemory();
        if (mapView != null && mapCreated) {
            mapView.onLowMemory();
        }
    }
}
