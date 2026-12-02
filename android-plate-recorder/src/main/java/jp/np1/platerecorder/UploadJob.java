package jp.np1.platerecorder;

import android.app.job.*;
import android.content.*;
import android.os.*;

import org.json.*;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

public class UploadJob extends JobService {
    private static final int JOB = 8127;
    private static long requests;

    static synchronized void schedule(Context c) {
        requests++;
        JobScheduler jobs = c.getSystemService(JobScheduler.class);
        if (jobs.getPendingJob(JOB) == null)
            jobs.schedule(
                    new JobInfo.Builder(JOB, new ComponentName(c, UploadJob.class))
                            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                            .setPersisted(true)
                            .setBackoffCriteria(30000, JobInfo.BACKOFF_POLICY_EXPONENTIAL)
                            .build());
    }

    static final class Endpoint {
        final String origin;
        final CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ORIGINAL_SERVER);
        String csrf;

        Endpoint(String value) throws Exception {
            URI uri = new URI(value.trim());
            if (!("http".equals(uri.getScheme()) || "https".equals(uri.getScheme()))
                    || uri.getHost() == null
                    || uri.getUserInfo() != null
                    || uri.getPort() > 65535
                    || uri.getPort() == 0
                    || uri.getQuery() != null
                    || uri.getFragment() != null
                    || !(uri.getPath().isEmpty() || uri.getPath().equals("/")))
                throw new IOException("http または https の管理アドレスを入力してください");
            origin = uri.getScheme() + "://" + uri.getRawAuthority();
        }

        JSONObject request(String path, JSONObject body, String id) throws Exception {
            return request(path, body, id, 16384);
        }

        private JSONObject request(String path, JSONObject body, String id, int limit)
                throws Exception {
            URI uri = URI.create(origin + path);
            HttpURLConnection conn = (HttpURLConnection) uri.toURL().openConnection();
            try {
                conn.setConnectTimeout(4000);
                conn.setReadTimeout(12000);
                conn.setInstanceFollowRedirects(false);
                conn.setUseCaches(false);
                for (Map.Entry<String, List<String>> e :
                        cookies.get(uri, Collections.emptyMap()).entrySet())
                    for (String v : e.getValue()) conn.addRequestProperty(e.getKey(), v);
                if (body != null) {
                    conn.setRequestMethod("POST");
                    conn.setDoOutput(true);
                    conn.setRequestProperty("Content-Type", "application/json");
                    conn.setRequestProperty("Origin", origin);
                    conn.setRequestProperty("X-Request-ID", body.getString("event"));
                    conn.setRequestProperty("X-CSRF-Token", csrf);
                    conn.setRequestProperty("X-NP1-Receiver", id);
                    byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
                    conn.setFixedLengthStreamingMode(bytes.length);
                    try (OutputStream os = conn.getOutputStream()) {
                        os.write(bytes);
                    }
                }
                int status = conn.getResponseCode();
                cookies.put(uri, conn.getHeaderFields());
                if (status != 200) throw new ResponseError(status);
                try (InputStream input = conn.getInputStream();
                        ByteArrayOutputStream result = new ByteArrayOutputStream()) {
                    byte[] b = new byte[2048];
                    int n;
                    while ((n = input.read(b)) != -1) {
                        if (result.size() + n > limit) throw new IOException("応答サイズが不正です");
                        result.write(b, 0, n);
                    }
                    return new JSONObject(result.toString("UTF-8"));
                }
            } finally {
                conn.disconnect();
            }
        }

        String receiver() throws Exception {
            String id = request("/api/v1/plate/mobile/receiver", null, null).getString("receiver");
            if (!id.matches("[0-9a-f]{32}")) throw new IOException("NP1CCの識別子が不正です");
            return id;
        }

        android.location.Location recordedPosition(String expected, long at) throws Exception {
            if (!expected.equals(receiver())) throw new IOException("登録したNP1と接続先が異なります");
            String path =
                    "/api/v1/recordings/track?from="
                            + java.time.Instant.ofEpochMilli(at - 30000)
                            + "&to="
                            + java.time.Instant.ofEpochMilli(at + 30000);
            JSONArray points =
                    request(path, null, null, 512 * 1024)
                            .getJSONObject("data")
                            .getJSONArray("points");
            return nearest(points, at);
        }

        static android.location.Location nearest(JSONArray points, long at) {
            android.location.Location best = null;
            long distance = 30001;
            for (int i = 0; i < points.length(); i++) {
                JSONObject p = points.optJSONObject(i);
                if (p == null) continue;
                double lat = p.optDouble("lat"), lon = p.optDouble("lon");
                if (!ImportPhoto.valid(lat, lon)) continue;
                long when;
                try {
                    when = java.time.Instant.parse(p.optString("at")).toEpochMilli();
                } catch (java.time.DateTimeException | ArithmeticException invalid) {
                    continue;
                }
                long diff = Math.abs(when - at);
                if (diff >= distance) continue;
                distance = diff;
                best = new android.location.Location("np1-track");
                best.setTime(when);
                best.setLatitude(lat);
                best.setLongitude(lon);
            }
            return best;
        }

        synchronized void send(RecorderStore db, RecorderStore.Destination d, String event)
                throws Exception {
            send(db.packet(event, d.id), d, event);
        }

        synchronized void send(JSONObject packet, RecorderStore.Destination d, String event)
                throws Exception {
            if (!d.id.equals(receiver())) throw new IOException("登録したNP1と接続先が異なります");
            // Bootstrap also renews an expired session and reuses a valid cookie.
            csrf = request("/api/v1/auth/session", null, null).getString("csrf");
            JSONObject reply = request("/api/v1/plate/mobile/records", packet, d.id);
            if (!("mob-" + event).equals(reply.optString("id")))
                throw new IOException("保存の確認に失敗しました");
        }
    }

    // Reuse the bounded NP1CC session across uploads to the same receiver.
    private static final Map<String, Endpoint> sessions = new HashMap<>();

    private static synchronized Endpoint session(String origin) throws Exception {
        Endpoint endpoint = sessions.get(origin);
        if (endpoint == null) {
            endpoint = new Endpoint(origin);
            sessions.put(origin, endpoint);
        }
        return endpoint;
    }

    static final class ResponseError extends IOException {
        final int status;

        ResponseError(int status) {
            super("NP1CC が HTTP " + status + " を返しました");
            this.status = status;
        }
    }

    private volatile JobParameters active;
    private final ExecutorService worker = Executors.newSingleThreadExecutor();

    public boolean onStartJob(JobParameters params) {
        active = params;
        final long start;
        synchronized (UploadJob.class) {
            start = requests;
        }
        worker.execute(
                () -> {
                    boolean retry = false;
                    try {
                        RecorderStore db = RecorderStore.get(this);
                        for (RecorderStore.Destination d : db.destinations()) {
                            Endpoint server = session(d.origin);
                            for (String event : db.pending(d.id, 32)) {
                                if (active != params) return;
                                JSONObject packet = db.packet(event, d.id);
                                int revision = packet.optInt("revision");
                                try {
                                    server.send(packet, d, event);
                                    db.delivery(event, revision, 1, null);
                                } catch (ResponseError e) {
                                    if (e.status == 400 || e.status == 413) {
                                        db.delivery(event, revision, -1, e.getMessage());
                                        continue;
                                    }
                                    db.delivery(event, revision, 0, e.getMessage());
                                    break;
                                } catch (Exception e) {
                                    db.delivery(
                                            event,
                                            revision,
                                            0,
                                            e.getMessage() == null ? "接続エラー" : e.getMessage());
                                    break;
                                }
                            }
                            retry |= !db.pending(d.id, 1).isEmpty();
                        }
                    } catch (Exception e) {
                        retry = true;
                    }
                    boolean again = retry;
                    new Handler(Looper.getMainLooper())
                            .post(
                                    () -> {
                                        synchronized (UploadJob.class) {
                                            if (active == params) {
                                                active = null;
                                                jobFinished(params, again || requests != start);
                                            }
                                        }
                                    });
                });
        return true;
    }

    public boolean onStopJob(JobParameters params) {
        active = null;
        return true;
    }

    public void onDestroy() {
        active = null;
        worker.shutdownNow();
        super.onDestroy();
    }
}
