package org.telegram.messenger;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Point;
import android.graphics.PointF;
import android.graphics.drawable.Drawable;
import android.location.Location;
import android.os.Bundle;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.view.MotionEvent;
import android.view.View;

import androidx.core.content.ContextCompat;
import androidx.core.util.Consumer;

import org.maplibre.android.MapLibre;
import org.maplibre.android.camera.CameraUpdate;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.location.LocationComponent;
import org.maplibre.android.location.LocationComponentActivationOptions;
import org.maplibre.android.location.engine.LocationEngine;
import org.maplibre.android.location.engine.LocationEngineCallback;
import org.maplibre.android.location.engine.LocationEngineRequest;
import org.maplibre.android.location.engine.LocationEngineResult;
import org.maplibre.android.maps.MapLibreMap;
import org.maplibre.android.maps.MapLibreMapOptions;
import org.maplibre.android.maps.MapView;
import org.maplibre.android.maps.Style;
import org.maplibre.android.style.layers.FillLayer;
import org.maplibre.android.style.layers.LineLayer;
import org.maplibre.android.style.layers.Property;
import org.maplibre.android.style.layers.PropertyFactory;
import org.maplibre.android.style.layers.SymbolLayer;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.geojson.Feature;
import org.maplibre.geojson.Polygon;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Map provider that needs neither Google Play Services nor a Google Maps API key: MapLibre Native
 * renders OpenStreetMap vector tiles from OpenFreeMap, a free tile service without API keys.
 *
 * The rest of the app thinks in Google Maps zoom levels (256 px tiles), so zoom values are shifted
 * by {@link #ZOOM_OFFSET} on the way in and out (MapLibre uses 512 px tiles). Satellite and hybrid
 * map types have no free equivalent and fall back to the normal map.
 */
public class MapLibreMapsProvider implements IMapsProvider {

    private static final String STYLE_LIGHT = "https://tiles.openfreemap.org/styles/liberty";
    private static final String STYLE_DARK = "https://tiles.openfreemap.org/styles/dark";

    private static final double ZOOM_OFFSET = 1;
    private static final double MAX_ZOOM = 21;
    private static final double MIN_ZOOM = 2;

    private static final int CIRCLE_SEGMENTS = 64;
    private static final double EARTH_RADIUS_METERS = 6_371_008.8;

    private static int nextObjectId;

    private static synchronized String newObjectId(String kind) {
        return "tg-" + kind + "-" + (nextObjectId++);
    }

    private static double toMapLibreZoom(double zoom) {
        return zoom - ZOOM_OFFSET;
    }

    private static float fromMapLibreZoom(double zoom) {
        return (float) (zoom + ZOOM_OFFSET);
    }

    private static org.maplibre.android.geometry.LatLng toMapLibre(LatLng latLng) {
        return new org.maplibre.android.geometry.LatLng(latLng.latitude, latLng.longitude);
    }

    private static LatLng fromMapLibre(org.maplibre.android.geometry.LatLng latLng) {
        return new LatLng(latLng.getLatitude(), latLng.getLongitude());
    }

    @Override
    public void initializeMaps(Context context) {
        MapLibre.getInstance(context.getApplicationContext());
    }

    @Override
    public IMapView onCreateMapView(Context context) {
        // MapView refuses to be created before MapLibre is initialized.
        initializeMaps(context);
        return new MapLibreMapViewImpl(context);
    }

    @Override
    public IMarkerOptions onCreateMarkerOptions() {
        return new MapLibreMarkerOptions();
    }

    @Override
    public ICircleOptions onCreateCircleOptions() {
        return new MapLibreCircleOptions();
    }

    @Override
    public ILatLngBoundsBuilder onCreateLatLngBoundsBuilder() {
        return new MapLibreLatLngBoundsBuilder();
    }

    @Override
    public ICameraUpdate newCameraUpdateLatLng(LatLng latLng) {
        return new MapLibreCameraUpdate(CameraUpdateFactory.newLatLng(toMapLibre(latLng)));
    }

    @Override
    public ICameraUpdate newCameraUpdateLatLngZoom(LatLng latLng, float zoom) {
        return new MapLibreCameraUpdate(CameraUpdateFactory.newLatLngZoom(toMapLibre(latLng), toMapLibreZoom(zoom)));
    }

    @Override
    public ICameraUpdate newCameraUpdateLatLngBounds(ILatLngBounds bounds, int padding) {
        return new MapLibreCameraUpdate(CameraUpdateFactory.newLatLngBounds(((MapLibreLatLngBounds) bounds).bounds, padding));
    }

    @Override
    public IMapStyleOptions loadRawResourceStyle(Context context, int resId) {
        // The only style the app loads is its night theme (a Google Maps style JSON).
        return MapLibreMapStyleOptions.DARK;
    }

    @Override
    public String getMapsAppPackageName() {
        return "com.google.android.apps.maps";
    }

    @Override
    public int getInstallMapsString() {
        return R.string.InstallGoogleMaps;
    }

    public static final class MapLibreMapImpl implements IMap {
        private final Context context;
        private final MapLibreMap map;
        private final MapView mapView;

        private Style style;
        private boolean darkStyle;
        private boolean mapLoaded;
        private Runnable onMapLoadedCallback;

        private final List<MapLibreMarker> markers = new ArrayList<>();
        private final List<MapLibreCircle> circles = new ArrayList<>();

        private Runnable onCameraIdleListener;
        private Runnable onCameraMoveListener;
        private OnCameraMoveStartedListener onCameraMoveStartedListener;
        private OnMarkerClickListener onMarkerClickListener;

        private boolean myLocationEnabled;
        private Consumer<Location> onMyLocationChangeListener;
        private LocationEngine locationEngine;
        private final LocationEngineCallback<LocationEngineResult> locationCallback = new LocationEngineCallback<LocationEngineResult>() {
            @Override
            public void onSuccess(LocationEngineResult result) {
                Location location = result == null ? null : result.getLastLocation();
                if (location != null && onMyLocationChangeListener != null) {
                    onMyLocationChangeListener.accept(location);
                }
            }

            @Override
            public void onFailure(Exception exception) {
                FileLog.e(exception);
            }
        };

        private MapLibreMapImpl(Context context, MapView mapView, MapLibreMap map) {
            this.context = context;
            this.mapView = mapView;
            this.map = map;

            map.setMaxZoomPreference(toMapLibreZoom(MAX_ZOOM));
            map.setMinZoomPreference(toMapLibreZoom(MIN_ZOOM));

            map.addOnCameraIdleListener(() -> {
                if (onCameraIdleListener != null) {
                    onCameraIdleListener.run();
                }
            });
            map.addOnCameraMoveListener(() -> {
                if (onCameraMoveListener != null) {
                    onCameraMoveListener.run();
                }
            });
            map.addOnCameraMoveStartedListener(reason -> {
                if (onCameraMoveStartedListener == null) {
                    return;
                }
                int outReason;
                if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_API_ANIMATION) {
                    outReason = OnCameraMoveStartedListener.REASON_API_ANIMATION;
                } else if (reason == MapLibreMap.OnCameraMoveStartedListener.REASON_DEVELOPER_ANIMATION) {
                    outReason = OnCameraMoveStartedListener.REASON_DEVELOPER_ANIMATION;
                } else {
                    outReason = OnCameraMoveStartedListener.REASON_GESTURE;
                }
                onCameraMoveStartedListener.onCameraMoveStarted(outReason);
            });
            map.addOnMapClickListener(this::onMapClick);

            loadStyle();
        }

        private void loadStyle() {
            style = null;
            map.setStyle(new Style.Builder().fromUri(darkStyle ? STYLE_DARK : STYLE_LIGHT), loadedStyle -> {
                style = loadedStyle;
                // A new style starts empty: put the app's own markers and circles back.
                for (MapLibreCircle circle : circles) {
                    circle.attach(loadedStyle);
                }
                for (MapLibreMarker marker : markers) {
                    marker.attach(loadedStyle);
                }
                updateMyLocation();
                if (!mapLoaded) {
                    mapLoaded = true;
                    if (onMapLoadedCallback != null) {
                        onMapLoadedCallback.run();
                    }
                }
            });
        }

        private boolean onMapClick(org.maplibre.android.geometry.LatLng point) {
            if (onMarkerClickListener == null || markers.isEmpty() || style == null) {
                return false;
            }
            String[] layerIds = new String[markers.size()];
            for (int i = 0; i < markers.size(); i++) {
                layerIds[i] = markers.get(i).layerId;
            }
            PointF screenPoint = map.getProjection().toScreenLocation(point);
            List<Feature> features = map.queryRenderedFeatures(screenPoint, layerIds);
            for (Feature feature : features) {
                String id = feature.getStringProperty(MapLibreMarker.ID_PROPERTY);
                for (MapLibreMarker marker : markers) {
                    if (marker.layerId.equals(id)) {
                        return onMarkerClickListener.onClick(marker);
                    }
                }
            }
            return false;
        }

        private boolean hasLocationPermission() {
            return ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
                    || ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }

        @SuppressLint("MissingPermission")
        private void updateMyLocation() {
            if (style == null) {
                return;
            }
            LocationComponent component = map.getLocationComponent();
            boolean enable = myLocationEnabled && hasLocationPermission();
            try {
                if (enable && !component.isLocationComponentActivated()) {
                    component.activateLocationComponent(LocationComponentActivationOptions.builder(context, style).build());
                }
                if (component.isLocationComponentActivated()) {
                    component.setLocationComponentEnabled(enable);
                }
                LocationEngine engine = component.isLocationComponentActivated() ? component.getLocationEngine() : null;
                boolean listen = enable && onMyLocationChangeListener != null && engine != null;
                if (locationEngine != null && (!listen || locationEngine != engine)) {
                    locationEngine.removeLocationUpdates(locationCallback);
                    locationEngine = null;
                }
                if (listen && locationEngine == null) {
                    LocationEngineRequest request = new LocationEngineRequest.Builder(1000)
                            .setPriority(LocationEngineRequest.PRIORITY_HIGH_ACCURACY)
                            .setFastestInterval(500)
                            .build();
                    engine.requestLocationUpdates(request, locationCallback, Looper.getMainLooper());
                    locationEngine = engine;
                    engine.getLastLocation(locationCallback);
                }
            } catch (SecurityException e) {
                FileLog.e(e);
            }
        }

        private void stopLocationUpdates() {
            if (locationEngine != null) {
                locationEngine.removeLocationUpdates(locationCallback);
                locationEngine = null;
            }
        }

        @Override
        public void setMapType(int mapType) {
            // OpenFreeMap has no imagery: satellite and hybrid keep showing the normal map.
        }

        @Override
        public void animateCamera(ICameraUpdate update) {
            map.animateCamera(((MapLibreCameraUpdate) update).cameraUpdate);
        }

        @Override
        public void animateCamera(ICameraUpdate update, ICancelableCallback callback) {
            map.animateCamera(((MapLibreCameraUpdate) update).cameraUpdate, wrap(callback));
        }

        @Override
        public void animateCamera(ICameraUpdate update, int duration, ICancelableCallback callback) {
            map.animateCamera(((MapLibreCameraUpdate) update).cameraUpdate, duration, wrap(callback));
        }

        private static MapLibreMap.CancelableCallback wrap(ICancelableCallback callback) {
            if (callback == null) {
                return null;
            }
            return new MapLibreMap.CancelableCallback() {
                @Override
                public void onCancel() {
                    callback.onCancel();
                }

                @Override
                public void onFinish() {
                    callback.onFinish();
                }
            };
        }

        @Override
        public void moveCamera(ICameraUpdate update) {
            map.moveCamera(((MapLibreCameraUpdate) update).cameraUpdate);
        }

        @Override
        public float getMaxZoomLevel() {
            return fromMapLibreZoom(map.getMaxZoomLevel());
        }

        @Override
        public float getMinZoomLevel() {
            return fromMapLibreZoom(map.getMinZoomLevel());
        }

        @Override
        public void setMyLocationEnabled(boolean enabled) {
            myLocationEnabled = enabled;
            updateMyLocation();
        }

        @Override
        public IUISettings getUiSettings() {
            return new MapLibreUISettings(map.getUiSettings());
        }

        @Override
        public void setOnCameraIdleListener(Runnable callback) {
            onCameraIdleListener = callback;
        }

        @Override
        public void setOnCameraMoveStartedListener(OnCameraMoveStartedListener onCameraMoveStartedListener) {
            this.onCameraMoveStartedListener = onCameraMoveStartedListener;
        }

        @Override
        public CameraPosition getCameraPosition() {
            org.maplibre.android.camera.CameraPosition position = map.getCameraPosition();
            LatLng target = position.target == null ? new LatLng(0, 0) : fromMapLibre(position.target);
            return new CameraPosition(target, fromMapLibreZoom(position.zoom));
        }

        @Override
        public void setOnMapLoadedCallback(Runnable callback) {
            onMapLoadedCallback = callback;
            if (mapLoaded && callback != null) {
                mapView.post(callback);
            }
        }

        @Override
        public IProjection getProjection() {
            return new MapLibreProjection(map.getProjection());
        }

        @Override
        public void setPadding(int left, int top, int right, int bottom) {
            map.moveCamera(CameraUpdateFactory.paddingTo(left, top, right, bottom));
        }

        @Override
        public void setMapStyle(IMapStyleOptions style) {
            boolean dark = style == MapLibreMapStyleOptions.DARK;
            if (dark != darkStyle) {
                darkStyle = dark;
                loadStyle();
            }
        }

        @Override
        public IMarker addMarker(IMarkerOptions markerOptions) {
            MapLibreMarker marker = new MapLibreMarker((MapLibreMarkerOptions) markerOptions);
            markers.add(marker);
            if (style != null) {
                marker.attach(style);
            }
            return marker;
        }

        @Override
        public void setOnMyLocationChangeListener(Consumer<Location> callback) {
            onMyLocationChangeListener = callback;
            updateMyLocation();
        }

        @Override
        public void setOnMarkerClickListener(OnMarkerClickListener markerClickListener) {
            onMarkerClickListener = markerClickListener;
        }

        @Override
        public void setOnCameraMoveListener(Runnable callback) {
            onCameraMoveListener = callback;
        }

        @Override
        public ICircle addCircle(ICircleOptions circleOptions) {
            MapLibreCircle circle = new MapLibreCircle((MapLibreCircleOptions) circleOptions);
            circles.add(circle);
            if (style != null) {
                circle.attach(style);
            }
            return circle;
        }

        /** The first marker layer on the map, so circles can be drawn below the markers. */
        private String lowestMarkerLayerId() {
            return markers.isEmpty() ? null : markers.get(0).layerId;
        }

        private float density() {
            return context.getResources().getDisplayMetrics().density;
        }

        public final class MapLibreMarker implements IMarker {
            static final String ID_PROPERTY = "tg_id";

            private final String layerId = newObjectId("marker");
            private final String sourceId = layerId + "-source";
            private final String imageId = layerId + "-image";

            private LatLng position;
            private Bitmap icon;
            private final float anchorU;
            private final float anchorV;
            private final boolean flat;
            private float rotation;
            private Object tag;

            private Style attachedStyle;
            private GeoJsonSource source;
            private SymbolLayer layer;

            private MapLibreMarker(MapLibreMarkerOptions options) {
                position = options.position;
                icon = options.icon != null ? options.icon : bitmapFromResource(context, options.iconResId);
                anchorU = options.anchorU;
                anchorV = options.anchorV;
                flat = options.flat;
            }

            private Feature feature() {
                Feature feature = Feature.fromGeometry(org.maplibre.geojson.Point.fromLngLat(position.longitude, position.latitude));
                feature.addStringProperty(ID_PROPERTY, layerId);
                return feature;
            }

            private void attach(Style style) {
                attachedStyle = style;
                if (icon != null) {
                    style.addImage(imageId, prepareBitmap(icon));
                }
                source = new GeoJsonSource(sourceId, feature());
                style.addSource(source);
                layer = new SymbolLayer(layerId, sourceId).withProperties(
                        PropertyFactory.iconImage(imageId),
                        PropertyFactory.iconAllowOverlap(true),
                        PropertyFactory.iconIgnorePlacement(true),
                        PropertyFactory.iconRotate(rotation),
                        PropertyFactory.iconRotationAlignment(flat ? Property.ICON_ROTATION_ALIGNMENT_MAP : Property.ICON_ROTATION_ALIGNMENT_VIEWPORT),
                        PropertyFactory.iconPitchAlignment(flat ? Property.ICON_PITCH_ALIGNMENT_MAP : Property.ICON_PITCH_ALIGNMENT_VIEWPORT)
                );
                applyAnchor();
                style.addLayer(layer);
            }

            private boolean isAttached() {
                return attachedStyle != null && attachedStyle == style && attachedStyle.isFullyLoaded();
            }

            /** Places the icon like Google Maps does: (anchorU, anchorV) of the image sits on the position. */
            private void applyAnchor() {
                if (layer == null) {
                    return;
                }
                if (anchorU == 0.5f && anchorV == 0.5f) {
                    layer.setProperties(PropertyFactory.iconAnchor(Property.ICON_ANCHOR_CENTER), PropertyFactory.iconOffset(new Float[]{0f, 0f}));
                } else if (anchorU == 0.5f && anchorV == 1f) {
                    layer.setProperties(PropertyFactory.iconAnchor(Property.ICON_ANCHOR_BOTTOM), PropertyFactory.iconOffset(new Float[]{0f, 0f}));
                } else {
                    float widthDp = icon == null ? 0 : icon.getWidth() / (icon.getDensity() / (float) DisplayMetrics.DENSITY_DEFAULT);
                    float heightDp = icon == null ? 0 : icon.getHeight() / (icon.getDensity() / (float) DisplayMetrics.DENSITY_DEFAULT);
                    layer.setProperties(
                            PropertyFactory.iconAnchor(Property.ICON_ANCHOR_TOP_LEFT),
                            PropertyFactory.iconOffset(new Float[]{-anchorU * widthDp, -anchorV * heightDp})
                    );
                }
            }

            /** MapLibre takes the image's pixel ratio from the bitmap density, so it must be set. */
            private Bitmap prepareBitmap(Bitmap bitmap) {
                if (bitmap.getDensity() == Bitmap.DENSITY_NONE) {
                    bitmap.setDensity(context.getResources().getDisplayMetrics().densityDpi);
                }
                return bitmap;
            }

            @Override
            public Object getTag() {
                return tag;
            }

            @Override
            public void setTag(Object tag) {
                this.tag = tag;
            }

            @Override
            public LatLng getPosition() {
                return position;
            }

            @Override
            public void setPosition(LatLng latLng) {
                position = latLng;
                if (isAttached()) {
                    source.setGeoJson(feature());
                }
            }

            @Override
            public void setRotation(float rotation) {
                this.rotation = rotation;
                if (isAttached()) {
                    layer.setProperties(PropertyFactory.iconRotate(rotation));
                }
            }

            @Override
            public void setIcon(Bitmap bitmap) {
                icon = bitmap;
                if (isAttached() && bitmap != null) {
                    attachedStyle.addImage(imageId, prepareBitmap(bitmap));
                    applyAnchor();
                }
            }

            @Override
            public void setIcon(int resId) {
                setIcon(bitmapFromResource(context, resId));
            }

            @Override
            public void remove() {
                markers.remove(this);
                if (isAttached()) {
                    attachedStyle.removeLayer(layerId);
                    attachedStyle.removeSource(sourceId);
                    attachedStyle.removeImage(imageId);
                }
                attachedStyle = null;
                layer = null;
                source = null;
            }
        }

        public final class MapLibreCircle implements ICircle {
            private final String fillLayerId = newObjectId("circle");
            private final String lineLayerId = fillLayerId + "-line";
            private final String sourceId = fillLayerId + "-source";

            private LatLng center;
            private double radius;
            private int strokeColor;
            private int fillColor;
            private final int strokeWidth;
            private final List<PatternItem> strokePattern;

            private Style attachedStyle;
            private GeoJsonSource source;
            private FillLayer fillLayer;
            private LineLayer lineLayer;

            private MapLibreCircle(MapLibreCircleOptions options) {
                center = options.center;
                radius = options.radius;
                strokeColor = options.strokeColor;
                fillColor = options.fillColor;
                strokeWidth = options.strokeWidth;
                strokePattern = options.strokePattern;
            }

            private void attach(Style style) {
                attachedStyle = style;
                source = new GeoJsonSource(sourceId, Feature.fromGeometry(circlePolygon(center, radius)));
                style.addSource(source);

                fillLayer = new FillLayer(fillLayerId, sourceId).withProperties(PropertyFactory.fillColor(fillColor));
                float widthDp = strokeWidth / density();
                lineLayer = new LineLayer(lineLayerId, sourceId).withProperties(
                        PropertyFactory.lineColor(strokeColor),
                        PropertyFactory.lineWidth(widthDp)
                );
                Float[] dashes = dashArray(strokePattern, strokeWidth);
                if (dashes != null) {
                    lineLayer.setProperties(PropertyFactory.lineDasharray(dashes));
                }

                String below = lowestMarkerLayerId();
                if (below != null && style.getLayer(below) != null) {
                    style.addLayerBelow(fillLayer, below);
                    style.addLayerBelow(lineLayer, below);
                } else {
                    style.addLayer(fillLayer);
                    style.addLayer(lineLayer);
                }
            }

            private boolean isAttached() {
                return attachedStyle != null && attachedStyle == style && attachedStyle.isFullyLoaded();
            }

            private void updateGeometry() {
                if (isAttached()) {
                    source.setGeoJson(Feature.fromGeometry(circlePolygon(center, radius)));
                }
            }

            @Override
            public void setStrokeColor(int color) {
                strokeColor = color;
                if (isAttached()) {
                    lineLayer.setProperties(PropertyFactory.lineColor(color));
                }
            }

            @Override
            public void setFillColor(int color) {
                fillColor = color;
                if (isAttached()) {
                    fillLayer.setProperties(PropertyFactory.fillColor(color));
                }
            }

            @Override
            public void setRadius(double radius) {
                this.radius = radius;
                updateGeometry();
            }

            @Override
            public double getRadius() {
                return radius;
            }

            @Override
            public void setCenter(LatLng latLng) {
                center = latLng;
                updateGeometry();
            }

            @Override
            public void remove() {
                circles.remove(this);
                if (isAttached()) {
                    attachedStyle.removeLayer(lineLayerId);
                    attachedStyle.removeLayer(fillLayerId);
                    attachedStyle.removeSource(sourceId);
                }
                attachedStyle = null;
                fillLayer = null;
                lineLayer = null;
                source = null;
            }
        }
    }

    /** A circle of the given radius on the earth's surface, as a polygon MapLibre can draw. */
    private static Polygon circlePolygon(LatLng center, double radiusMeters) {
        if (center == null) {
            center = new LatLng(0, 0);
        }
        double lat = Math.toRadians(center.latitude);
        double lng = Math.toRadians(center.longitude);
        double angular = radiusMeters / EARTH_RADIUS_METERS;
        List<org.maplibre.geojson.Point> ring = new ArrayList<>(CIRCLE_SEGMENTS + 1);
        for (int i = 0; i <= CIRCLE_SEGMENTS; i++) {
            double bearing = 2 * Math.PI * (i % CIRCLE_SEGMENTS) / CIRCLE_SEGMENTS;
            double pointLat = Math.asin(Math.sin(lat) * Math.cos(angular) + Math.cos(lat) * Math.sin(angular) * Math.cos(bearing));
            double pointLng = lng + Math.atan2(Math.sin(bearing) * Math.sin(angular) * Math.cos(lat), Math.cos(angular) - Math.sin(lat) * Math.sin(pointLat));
            ring.add(org.maplibre.geojson.Point.fromLngLat(Math.toDegrees(pointLng), Math.toDegrees(pointLat)));
        }
        return Polygon.fromLngLats(Collections.singletonList(ring));
    }

    /** Google Maps dash and gap lengths are pixels; MapLibre's are multiples of the line width. */
    private static Float[] dashArray(List<PatternItem> pattern, int strokeWidth) {
        if (pattern == null || pattern.isEmpty() || strokeWidth <= 0) {
            return null;
        }
        List<Float> values = new ArrayList<>();
        boolean expectDash = true;
        for (PatternItem item : pattern) {
            boolean isDash = item instanceof PatternItem.Dash;
            int length = isDash ? ((PatternItem.Dash) item).length : ((PatternItem.Gap) item).length;
            if (isDash != expectDash) {
                // MapLibre's dash array always starts with a dash and alternates.
                values.add(0f);
            }
            values.add(length / (float) strokeWidth);
            expectDash = !isDash;
        }
        if (values.size() % 2 != 0) {
            values.add(0f);
        }
        return values.toArray(new Float[0]);
    }

    private static Bitmap bitmapFromResource(Context context, int resId) {
        if (resId == 0) {
            return null;
        }
        Drawable drawable = ContextCompat.getDrawable(context, resId);
        if (drawable == null) {
            return null;
        }
        int width = Math.max(1, drawable.getIntrinsicWidth());
        int height = Math.max(1, drawable.getIntrinsicHeight());
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        bitmap.setDensity(context.getResources().getDisplayMetrics().densityDpi);
        drawable.setBounds(0, 0, width, height);
        drawable.draw(new Canvas(bitmap));
        return bitmap;
    }

    public static final class MapLibreProjection implements IProjection {
        private final org.maplibre.android.maps.Projection projection;

        private MapLibreProjection(org.maplibre.android.maps.Projection projection) {
            this.projection = projection;
        }

        @Override
        public Point toScreenLocation(LatLng latLng) {
            PointF point = projection.toScreenLocation(toMapLibre(latLng));
            return new Point(Math.round(point.x), Math.round(point.y));
        }
    }

    public static final class MapLibreUISettings implements IUISettings {
        private final org.maplibre.android.maps.UiSettings uiSettings;

        private MapLibreUISettings(org.maplibre.android.maps.UiSettings uiSettings) {
            this.uiSettings = uiSettings;
        }

        @Override
        public void setZoomControlsEnabled(boolean enabled) {
            // MapLibre has no on-screen zoom buttons.
        }

        @Override
        public void setMyLocationButtonEnabled(boolean enabled) {
            // MapLibre has no built-in my-location button; the app draws its own.
        }

        @Override
        public void setCompassEnabled(boolean enabled) {
            uiSettings.setCompassEnabled(enabled);
        }
    }

    public static final class MapLibreMarkerOptions implements IMarkerOptions {
        private LatLng position = new LatLng(0, 0);
        private Bitmap icon;
        private int iconResId;
        private float anchorU = 0.5f;
        private float anchorV = 1f;
        private boolean flat;

        private MapLibreMarkerOptions() {
        }

        @Override
        public IMarkerOptions position(LatLng latLng) {
            position = latLng;
            return this;
        }

        @Override
        public IMarkerOptions icon(Bitmap bitmap) {
            icon = bitmap;
            iconResId = 0;
            return this;
        }

        @Override
        public IMarkerOptions icon(int resId) {
            iconResId = resId;
            icon = null;
            return this;
        }

        @Override
        public IMarkerOptions anchor(float lat, float lng) {
            // Same (u, v) image fractions as Google Maps, despite the parameter names.
            anchorU = lat;
            anchorV = lng;
            return this;
        }

        @Override
        public IMarkerOptions title(String title) {
            // Markers have no info windows here: the app shows its own UI.
            return this;
        }

        @Override
        public IMarkerOptions snippet(String snippet) {
            return this;
        }

        @Override
        public IMarkerOptions flat(boolean flat) {
            this.flat = flat;
            return this;
        }
    }

    public static final class MapLibreCircleOptions implements ICircleOptions {
        private LatLng center = new LatLng(0, 0);
        private double radius;
        private int strokeColor = 0xff000000;
        private int fillColor;
        private int strokeWidth = 10;
        private List<PatternItem> strokePattern;

        private MapLibreCircleOptions() {
        }

        @Override
        public ICircleOptions center(LatLng latLng) {
            center = latLng;
            return this;
        }

        @Override
        public ICircleOptions radius(double radius) {
            this.radius = radius;
            return this;
        }

        @Override
        public ICircleOptions strokeColor(int color) {
            strokeColor = color;
            return this;
        }

        @Override
        public ICircleOptions fillColor(int color) {
            fillColor = color;
            return this;
        }

        @Override
        public ICircleOptions strokePattern(List<PatternItem> patternItems) {
            strokePattern = patternItems;
            return this;
        }

        @Override
        public ICircleOptions strokeWidth(int width) {
            strokeWidth = width;
            return this;
        }
    }

    public static final class MapLibreLatLngBoundsBuilder implements ILatLngBoundsBuilder {
        private final List<org.maplibre.android.geometry.LatLng> points = new ArrayList<>();

        private MapLibreLatLngBoundsBuilder() {
        }

        @Override
        public ILatLngBoundsBuilder include(LatLng latLng) {
            points.add(toMapLibre(latLng));
            return this;
        }

        @Override
        public ILatLngBounds build() {
            org.maplibre.android.geometry.LatLngBounds.Builder builder = new org.maplibre.android.geometry.LatLngBounds.Builder();
            for (org.maplibre.android.geometry.LatLng point : points) {
                builder.include(point);
            }
            if (points.size() == 1) {
                // Unlike Google Maps, MapLibre refuses bounds made of a single point.
                org.maplibre.android.geometry.LatLng only = points.get(0);
                builder.include(new org.maplibre.android.geometry.LatLng(only.getLatitude() + 0.0001, only.getLongitude() + 0.0001));
            }
            return new MapLibreLatLngBounds(builder.build());
        }
    }

    public static final class MapLibreLatLngBounds implements ILatLngBounds {
        private final org.maplibre.android.geometry.LatLngBounds bounds;

        private MapLibreLatLngBounds(org.maplibre.android.geometry.LatLngBounds bounds) {
            this.bounds = bounds;
        }

        @Override
        public LatLng getCenter() {
            return fromMapLibre(bounds.getCenter());
        }
    }

    public static final class MapLibreMapViewImpl implements IMapView {
        private final Context context;
        private final MapView mapView;

        private ITouchInterceptor dispatchInterceptor;
        private ITouchInterceptor interceptInterceptor;
        private Runnable onLayoutListener;

        private MapLibreMapImpl map;
        private boolean started;
        private boolean destroyed;

        private MapLibreMapViewImpl(Context context) {
            this.context = context;
            MapLibreMapOptions options = MapLibreMapOptions.createFromAttributes(context)
                    .attributionEnabled(true)
                    .logoEnabled(true);
            mapView = new MapView(context, options) {
                @Override
                public boolean dispatchTouchEvent(MotionEvent ev) {
                    if (dispatchInterceptor != null) {
                        return dispatchInterceptor.onInterceptTouchEvent(ev, super::dispatchTouchEvent);
                    }
                    return super.dispatchTouchEvent(ev);
                }

                @Override
                public boolean onInterceptTouchEvent(MotionEvent ev) {
                    if (interceptInterceptor != null) {
                        return interceptInterceptor.onInterceptTouchEvent(ev, super::onInterceptTouchEvent);
                    }
                    return super.onInterceptTouchEvent(ev);
                }

                @Override
                protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
                    super.onLayout(changed, left, top, right, bottom);
                    if (onLayoutListener != null) {
                        onLayoutListener.run();
                    }
                }
            };
        }

        @Override
        public View getView() {
            return mapView;
        }

        @Override
        public void getMapAsync(Consumer<IMap> callback) {
            mapView.getMapAsync(mapLibreMap -> {
                if (destroyed) {
                    return;
                }
                if (map == null) {
                    map = new MapLibreMapImpl(context, mapView, mapLibreMap);
                }
                callback.accept(map);
            });
        }

        @Override
        public void onResume() {
            if (!started) {
                started = true;
                mapView.onStart();
            }
            mapView.onResume();
        }

        @Override
        public void onPause() {
            mapView.onPause();
            if (started) {
                started = false;
                mapView.onStop();
            }
        }

        @Override
        public void onCreate(Bundle savedInstance) {
            mapView.onCreate(savedInstance);
        }

        @Override
        public void onDestroy() {
            destroyed = true;
            if (map != null) {
                map.stopLocationUpdates();
            }
            if (started) {
                started = false;
                mapView.onStop();
            }
            mapView.onDestroy();
        }

        @Override
        public void onLowMemory() {
            mapView.onLowMemory();
        }

        @Override
        public void setOnDispatchTouchEventInterceptor(ITouchInterceptor touchInterceptor) {
            dispatchInterceptor = touchInterceptor;
        }

        @Override
        public void setOnInterceptTouchEventInterceptor(ITouchInterceptor touchInterceptor) {
            interceptInterceptor = touchInterceptor;
        }

        @Override
        public void setOnLayoutListener(Runnable callback) {
            onLayoutListener = callback;
        }
    }

    public static final class MapLibreCameraUpdate implements ICameraUpdate {
        private final CameraUpdate cameraUpdate;

        private MapLibreCameraUpdate(CameraUpdate cameraUpdate) {
            this.cameraUpdate = cameraUpdate;
        }
    }

    public static final class MapLibreMapStyleOptions implements IMapStyleOptions {
        static final MapLibreMapStyleOptions DARK = new MapLibreMapStyleOptions();

        private MapLibreMapStyleOptions() {
        }
    }
}
