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
    TextView info, count;
    final List<RecorderStore.Row> rows = new ArrayList<>();
    GeoJsonSource sightings, highlight;
    final Map<String, LinearLayout> cards = new HashMap<>();
    String selected = "";
    int limit = 60;
    static final String STYLE =
            "{\"version\":8,\"sources\":{\"gsi\":{\"type\":\"raster\",\"tiles\":[\"https://cyberjapandata.gsi.go.jp/xyz/pale/{z}/{x}/{y}.png\"],\"tileSize\":256,\"minzoom\":2,\"maxzoom\":18,\"attribution\":\"<a"
                + " href='https://maps.gsi.go.jp/development/ichiran.html'>地理院タイル</a>\"}},\"layers\":[{\"id\":\"base\",\"type\":\"background\",\"paint\":{\"background-color\":\"#26373c\"}},{\"id\":\"gsi\",\"type\":\"raster\",\"source\":\"gsi\"}]}";

    @Override
    public void onCreate(Bundle state) {
        super.onCreate(state);
        immersive();
        MapLibre.getInstance(this);
        LinearLayout split = line();
        root.addView(split, new LinearLayout.LayoutParams(-1, 0, 1));
        FrameLayout pane = new FrameLayout(this);
        weight(split, pane, .62f);
        view = new MapView(this);
        pane.addView(view);
        view.onCreate(state);
        info = label("", 12, INK);
        pad(info, 8, 5);
        info.setBackground(shape(0xe61b3035, 8, 0));
        FrameLayout.LayoutParams p =
                new FrameLayout.LayoutParams(-2, -2, Gravity.TOP | Gravity.LEFT);
        p.setMargins(d(8), d(8), 0, 0);
        pane.addView(info, p);
        LinearLayout rail = column();
        pad(rail, 12, 10);
        weight(split, rail, .38f);
        railNav(rail, true);
        count = railHeading(rail, "撮影履歴");
        scroll = new ScrollView(this);
        rail.addView(scroll);
        list = column();
        scroll.addView(list);
        view.getMapAsync(
                m -> {
                    map = m;
                    map.setStyle(
                            new Style.Builder().fromJson(STYLE),
                            s -> {
                                sightings = new GeoJsonSource("observations");
                                highlight = new GeoJsonSource("selection");
                                s.addSource(sightings);
                                s.addSource(highlight);
                                s.addLayer(
                                        new CircleLayer("sighting-points", "observations")
                                                .withProperties(
                                                        circleRadius(7f),
                                                        circleColor(0xff117c68),
                                                        circleStrokeWidth(2.5f),
                                                        circleStrokeColor(0xffffffff)));
                                s.addLayer(
                                        new CircleLayer("selected-point", "selection")
                                                .withProperties(
                                                        circleRadius(10f),
                                                        circleColor(0xff0d594a),
                                                        circleStrokeWidth(3f),
                                                        circleStrokeColor(MINT)));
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
        count.setText(String.format(Locale.ROOT, "%02d", rows.size()));
        String day = "";
        java.text.SimpleDateFormat fmt = new java.text.SimpleDateFormat("M月d日  EEEE", Locale.JAPAN);
        for (RecorderStore.Row r : rows) {
            String date = fmt.format(new Date(r.at));
            if (!date.equals(day)) {
                dayLabel(list, date);
                day = date;
            }
            LinearLayout card = recordCard(r, r.event.equals(selected));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            lp.topMargin = d(6);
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
            info.setText(points.isEmpty() ? "撮影地点なし" : "撮影地点  " + points.size() + " 件");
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
        if (cards.containsKey(selected)) cards.get(selected).setBackground(shape(PANEL, 12, LINE));
        selected = row.event;
        pins(false);
        LinearLayout card = cards.get(selected);
        card.setBackground(shape(0xff23403e, 12, MINT));
        if (!fromList) scroll.smoothScrollTo(0, card.getTop());
        JSONObject loc = row.payload.optJSONObject("location");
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
