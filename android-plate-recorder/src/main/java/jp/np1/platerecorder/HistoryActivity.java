package jp.np1.platerecorder;

import static org.maplibre.android.style.layers.PropertyFactory.*;

import android.os.Bundle;
import android.view.*;
import android.widget.*;

import org.json.JSONObject;
import org.maplibre.android.MapLibre;
import org.maplibre.android.camera.CameraUpdateFactory;
import org.maplibre.android.geometry.*;
import org.maplibre.android.maps.*;
import org.maplibre.android.style.layers.CircleLayer;
import org.maplibre.android.style.sources.GeoJsonSource;
import org.maplibre.geojson.*;

import java.util.*;

@SuppressWarnings("deprecation")
public class HistoryActivity extends Screen {
    MapView view;
    MapLibreMap map;
    LinearLayout list;
    ScrollView scroll;
    TextView info;
    final List<RecorderStore.Row> rows = new ArrayList<>();
    GeoJsonSource sightings, highlight;
    final Map<String, LinearLayout> cards = new HashMap<>();
    String selected = "";
    int limit = 60;

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        immersive();
        MapLibre.getInstance(this);
        LinearLayout split = line();
        root.addView(split, new LinearLayout.LayoutParams(-1, 0, 1));
        FrameLayout pane = new FrameLayout(this);
        weight(split, pane, 1 - RAIL);
        view =
                new MapView(
                        this,
                        MapLibreMapOptions.createFromAttributes(this)
                                .localIdeographFontFamily("sans-serif"));
        pane.addView(view);
        view.onCreate(state);
        LinearLayout controls = column();
        controls.setBackground(shape(PANEL, 5, LINE));
        for (boolean zoomIn : new boolean[] {true, false}) {
            TextView button =
                    action(
                            zoomIn ? "+" : "−",
                            () -> {
                                if (map != null)
                                    map.animateCamera(
                                            zoomIn
                                                    ? CameraUpdateFactory.zoomIn()
                                                    : CameraUpdateFactory.zoomOut());
                            });
            button.setTextSize(21);
            button.setTextColor(INK);
            button.setContentDescription(zoomIn ? "地図を拡大" : "地図を縮小");
            controls.addView(button, d(40), d(40));
            if (zoomIn) {
                View divider = new View(this);
                divider.setBackgroundColor(LINE);
                controls.addView(divider, -1, d(1));
            }
        }
        FrameLayout.LayoutParams zoom =
                new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
        zoom.setMargins(d(8), d(8), 0, 0);
        pane.addView(controls, zoom);
        info = label("", 12, INK);
        pad(info, 8, 5);
        info.setBackground(shape(PANEL, 5, LINE));
        FrameLayout.LayoutParams note =
                new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.RIGHT);
        note.setMargins(0, d(8), d(8), 0);
        pane.addView(info, note);
        TextView credit = label("", 10, MUTED);
        credit.setText(
                android.text.Html.fromHtml(
                        "© <a href='https://www.openstreetmap.org/copyright'>OpenStreetMap</a> · <a"
                                + " href='https://openfreemap.org'>OpenFreeMap</a> · <a"
                                + " href='https://openmaptiles.org'>OpenMapTiles</a>",
                        android.text.Html.FROM_HTML_MODE_COMPACT));
        credit.setLinkTextColor(ACCENT);
        credit.setMovementMethod(android.text.method.LinkMovementMethod.getInstance());
        credit.setBackground(shape(0xe61b1f26, 4, 0));
        pad(credit, 4, 2);
        pane.addView(credit, new FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM | Gravity.RIGHT));
        LinearLayout rail = column();
        rail.setBackgroundColor(PANEL);
        rail.setPadding(d(railInset()), d(5), d(5), 0);
        weight(split, rail, RAIL);
        scroll = new HistoryScroll(this);
        rail.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1));
        railNav(rail, true);
        list = column();
        scroll.addView(list);
        view.getMapAsync(
                m -> {
                    map = m;
                    map.getUiSettings().setLogoEnabled(false);
                    map.getUiSettings().setAttributionEnabled(false);
                    map.setStyle(
                            new Style.Builder().fromUri("asset://map/night.json"),
                            s -> {
                                sightings = new GeoJsonSource("observations");
                                highlight = new GeoJsonSource("selection");
                                s.addSource(sightings);
                                s.addSource(highlight);
                                s.addLayer(
                                        new CircleLayer("sighting-points", "observations")
                                                .withProperties(
                                                        circleRadius(5f),
                                                        circleColor(0xff397fd7),
                                                        circleStrokeWidth(1.5f),
                                                        circleStrokeColor(0xfff8fafc)));
                                s.addLayer(
                                        new CircleLayer("selected-point", "selection")
                                                .withProperties(
                                                        circleRadius(9f),
                                                        circleColor(0xff397fd7),
                                                        circleStrokeWidth(3f),
                                                        circleStrokeColor(0xfff8fafc)));
                                pins(true);
                                map.addOnMapClickListener(
                                        point -> {
                                            android.graphics.PointF pt =
                                                    map.getProjection().toScreenLocation(point);
                                            float reach = d(12);
                                            List<Feature> hits =
                                                    map.queryRenderedFeatures(
                                                            new android.graphics.RectF(
                                                                    pt.x - reach,
                                                                    pt.y - reach,
                                                                    pt.x + reach,
                                                                    pt.y + reach),
                                                            "sighting-points");
                                            if (hits.isEmpty()) return false;
                                            String event = hits.get(0).getStringProperty("event");
                                            for (RecorderStore.Row row : rows)
                                                if (row.event.equals(event)) {
                                                    select(row, false);
                                                    return true;
                                                }
                                            return false;
                                        });
                            });
                });
    }

    void load() {
        rows.clear();
        rows.addAll(db.recent(limit, 0));
        list.removeAllViews();
        cards.clear();
        String day = "";
        for (RecorderStore.Row r : rows) {
            String date = DAY.format(firstSeen(r));
            if (!date.equals(day)) {
                dayLabel(list, date, dayTotal(r));
                day = date;
            }
            LinearLayout card = recordCard(r, r.event.equals(selected));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = d(8);
            list.addView(card, lp);
            cards.put(r.event, card);
            card.setOnClickListener(
                    v -> {
                        if (selected.equals(r.event)) detail(r);
                        else select(r, true);
                    });
            card.setOnLongClickListener(
                    v -> {
                        detail(r);
                        return true;
                    });
        }
        if (rows.isEmpty()) emptyHistory(list);
        if (rows.size() == limit)
            list.addView(
                    action(
                            "さらに読み込む",
                            () -> {
                                limit += 60;
                                load();
                            }));
        if (map != null && map.getStyle() != null) pins(selected.isEmpty());
    }

    void pins(boolean fit) {
        if (sightings == null) return;
        List<Feature> features = new ArrayList<>(), active = new ArrayList<>();
        List<LatLng> points = new ArrayList<>();
        for (RecorderStore.Row r : rows) {
            JSONObject l = r.payload.optJSONObject("location");
            if (l == null) continue;
            LatLng point = new LatLng(l.optDouble("lat"), l.optDouble("lon"));
            points.add(point);
            Feature feature =
                    Feature.fromGeometry(
                            Point.fromLngLat(point.getLongitude(), point.getLatitude()));
            feature.addStringProperty("event", r.event);
            features.add(feature);
            if (r.event.equals(selected)) active.add(feature);
        }
        sightings.setGeoJson(FeatureCollection.fromFeatures(features));
        highlight.setGeoJson(FeatureCollection.fromFeatures(active));
        if (selected.isEmpty()) {
            info.setVisibility(points.isEmpty() ? View.VISIBLE : View.GONE);
            info.setText("撮影地点なし");
            info.setOnClickListener(null);
        }
        if (!fit) return;
        if (points.size() > 1 && points.stream().anyMatch(p -> !p.equals(points.get(0)))) {
            map.moveCamera(
                    CameraUpdateFactory.newLatLngBounds(
                            new LatLngBounds.Builder().includes(points).build(), d(42)));
        } else if (!points.isEmpty())
            map.moveCamera(CameraUpdateFactory.newLatLngZoom(points.get(0), 15));
        else map.moveCamera(CameraUpdateFactory.newLatLngZoom(new LatLng(36.0, 138.0), 4));
    }

    void select(RecorderStore.Row row, boolean fromList) {
        if (cards.containsKey(selected)) cards.get(selected).setBackground(shape(PANEL, 8, LINE));
        selected = row.event;
        pins(false);
        LinearLayout card = cards.get(selected);
        card.setBackground(shape(PANEL, 8, ACCENT));
        if (!fromList) scroll.smoothScrollTo(0, card.getTop());
        JSONObject loc = row.payload.optJSONObject("location");
        info.setVisibility(View.VISIBLE);
        info.setText(
                row.number() + "   ·   " + (loc == null ? "位置情報なし" : "撮影地点") + "   ·   タップで画像");
        info.setOnClickListener(v -> detail(row));
        if (map != null && loc != null)
            map.animateCamera(
                    CameraUpdateFactory.newLatLngZoom(
                            new LatLng(loc.optDouble("lat"), loc.optDouble("lon")), 16));
    }

    protected void onStart() {
        super.onStart();
        view.onStart();
    }

    protected void onResume() {
        super.onResume();
        view.onResume();
        load();
    }

    protected void onPause() {
        view.onPause();
        super.onPause();
    }

    protected void onStop() {
        view.onStop();
        super.onStop();
    }

    public void onLowMemory() {
        super.onLowMemory();
        view.onLowMemory();
    }

    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        view.onSaveInstanceState(out);
    }

    protected void onDestroy() {
        view.onDestroy();
        super.onDestroy();
    }
}
