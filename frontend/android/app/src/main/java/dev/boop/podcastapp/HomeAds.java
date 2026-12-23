package dev.boop.podcastapp;

import android.net.Uri;
import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.media3.datasource.DataSpec;
import androidx.media3.datasource.ResolvingDataSource;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Automatic ad skipping with the "adskip" service on the home server.
 *
 * When the player opens a streamed episode, this asks the service to prepare it and plays the
 * service's copy instead of the podcast's own. The service then reports which parts of that very
 * copy are ads. Hosts put different ads in every download, so the marks fit no other file: they
 * are only used while the service's copy is playing, never for a direct stream. A download made from
 * the service has its own marks next to it (HomeDownload), and any other download has none.
 *
 * The playlist, the saved resume data and the page keep the podcast's own address. Everything here
 * is looked up by that address, and without the server the episode simply plays from it.
 *
 * Follow it on the phone with: adb logcat -s HomeAds
 */
final class HomeAds implements ResolvingDataSource.Resolver {
    private static final String TAG = "HomeAds";
    private static final String SERVER = "http://192.168.2.155:8090"; // also in res/xml/network_security_config.xml
    private static final int CONNECT_MS = 1000;            // how long an episode is held up when the server is not there
    private static final int OPEN_READ_MS = 3000;
    private static final int STATUS_WAIT_S = 25;           // the service holds a status call until it has news
    private static final long OPENING_WAIT_MS = 4000;      // longest wait for the ads at the start to be known
    private static final long OPENING_WAIT_OTHER_MS = 1000; // not an MP3: nothing is known until the whole file has arrived
    private static final long OPENING_MS = 60_000;         // "the start" of an episode
    private static final int MAX_STATUS_FAILURES = 30;

    private enum Copy {UNDECIDED, SERVER, DIRECT, FILE}

    private static final class Episode {
        final String url;                                  // the podcast's own address, or that of the downloaded file
        final boolean fromStart;                           // starts near 0:00, so an ad there matters before playing
        volatile Copy copy = Copy.UNDECIDED;               // kept while the item is loaded: the copies have different ads
        volatile String id;                                // the service's name for it
        volatile List<long[]> skips = Collections.emptyList(); // [startMs, endMs]
        File file;                                         // a download, and the size its marks were read for
        long bytes;
        int version = -1;                                  // of the newest marks; only one thread at a time follows an episode
        final List<long[]> kept = new CopyOnWriteArrayList<>(); // skips the listener undid

        Episode(String url, boolean fromStart) {
            this.url = url;
            this.fromStart = fromStart;
        }
    }

    static final class StatusException extends IOException {
        final int code;

        StatusException(int code) {
            super("http " + code);
            this.code = code;
        }
    }

    private final Map<String, Episode> episodes = new ConcurrentHashMap<>();
    private final Runnable onMarks;

    /** onMarks runs on a background thread whenever an episode has new marks. */
    HomeAds(Runnable onMarks) {
        this.onMarks = onMarks;
    }

    // --- used by AudioController (main thread; nothing here touches the network) ---------------

    /** A new playlist is about to be loaded: choose again where each episode plays from. */
    void newPlaylist(@Nullable String firstUrl, long startMs) {
        episodes.clear();
        if (firstUrl != null) episodes.put(firstUrl, new Episode(firstUrl, startMs < OPENING_MS));
    }

    /** What to skip in an episode right now: empty unless the service's copy is the one playing, now or from a download. */
    List<long[]> skips(@Nullable String url) {
        Episode e = url == null ? null : episodes.get(url);
        if (url != null && url.startsWith("file:")) {
            if (e == null || e.copy != Copy.FILE) episodes.put(url, e = download(url));
            if (e.file.length() != e.bytes) return Collections.emptyList(); // deleted or replaced since
        } else if (e == null || e.copy != Copy.SERVER) {
            return Collections.emptyList();
        }
        return e.kept.isEmpty() ? e.skips : without(e.skips, e.kept);
    }

    /** A downloaded file (these never pass through resolveDataSpec), with the marks that came with it. */
    private static Episode download(String url) {
        Episode e = new Episode(url, false);
        String path = Uri.parse(url).getPath();
        e.file = new File(path == null ? "" : path);
        e.bytes = e.file.length();
        e.skips = HomeDownload.readMarks(e.file);
        e.copy = Copy.FILE;
        Log.i(TAG, e.file.getName() + " plays from the phone, " + describe(e.skips));
        return e;
    }

    /** The listener wants to hear this part: stop skipping it while the episode is loaded. */
    void keep(@Nullable String url, long startMs, long endMs) {
        Episode e = url == null ? null : episodes.get(url);
        if (e != null) e.kept.add(new long[]{startMs, endMs});
    }

    /** Playing failed. True if it was the service's copy, and trying again will use the podcast's own address. */
    boolean fallBack(@Nullable String url) {
        Episode e = url == null ? null : episodes.get(url);
        if (e == null || e.copy != Copy.SERVER) return false;
        e.copy = Copy.DIRECT;
        e.skips = Collections.emptyList();
        Log.w(TAG, "the server's copy failed, playing the podcast's own");
        return true;
    }

    // --- choosing the copy (the player's loading thread, where waiting is allowed) --------------

    /** Called every time the player opens an episode's address, so also after each seek. */
    @NonNull
    @Override
    public DataSpec resolveDataSpec(@NonNull DataSpec spec) {
        String url = spec.uri.toString();
        Episode e = episodes.get(url);
        if (e == null) {
            Episode fresh = new Episode(url, true); // from the queue
            e = episodes.putIfAbsent(url, fresh);
            if (e == null) e = fresh;
        }
        synchronized (e) {
            if (e.copy == Copy.UNDECIDED) e.copy = choose(e);
        }
        return e.copy == Copy.SERVER ? spec.withUri(Uri.parse(SERVER + "/audio/" + e.id)) : spec;
    }

    private Copy choose(Episode e) {
        long t0 = SystemClock.elapsedRealtime();
        try {
            e.id = request("/api/open", new JSONObject().put("url", e.url), OPEN_READ_MS).getString("id");
            String state = e.fromStart ? waitForOpening(e) : "working";
            if ("failed".equals(state)) throw new IOException("the server could not prepare it");
            Log.i(TAG, e.id + " plays from the server, ready after " + (SystemClock.elapsedRealtime() - t0) + " ms, "
                    + state + ", " + describe(e.skips));
            if ("working".equals(state)) follow(e);
            return Copy.SERVER;
        } catch (IOException | JSONException x) {
            Log.i(TAG, "plays from the podcast's own address after " + (SystemClock.elapsedRealtime() - t0) + " ms: " + x);
            e.skips = Collections.emptyList();
            return Copy.DIRECT;
        }
    }

    /** Give an ad at 0:00 a few seconds to be found. If it takes longer, the rest of it is skipped once it is known. */
    private String waitForOpening(Episode e) throws IOException, JSONException {
        long end = SystemClock.elapsedRealtime() + (maybeMp3(e.url) ? OPENING_WAIT_MS : OPENING_WAIT_OTHER_MS);
        String state = "working";
        while (true) {
            long left = end - SystemClock.elapsedRealtime();
            if (left < 50 || Thread.currentThread().isInterrupted()) return state;
            try {
                JSONObject s = request(String.format(Locale.US, "/api/status/%s?after=%d&wait=%.2f",
                        e.id, Math.max(0, e.version), left / 1000.0), null, (int) left + 500);
                state = take(e, s);
                if (openingKnown(state, s.optDouble("checked_to", 0), e.skips)) return state;
            } catch (SocketTimeoutException x) {
                return state; // slow, but there: play, and let follow() bring the marks
            }
        }
    }

    // --- following the marks (a background thread per episode, until it is completely checked) --

    private void follow(Episode e) {
        Thread t = new Thread(() -> {
            int failures = 0;
            while (episodes.get(e.url) == e && e.copy != Copy.DIRECT && failures < MAX_STATUS_FAILURES) {
                try {
                    int before = e.version;
                    String state = take(e, request("/api/status/" + e.id + "?after=" + before + "&wait=" + STATUS_WAIT_S,
                            null, (STATUS_WAIT_S + 5) * 1000));
                    failures = 0;
                    if (e.version != before) {
                        Log.i(TAG, e.id + " " + state + ", " + describe(e.skips));
                        onMarks.run();
                    }
                    if (!"working".equals(state)) return;
                } catch (StatusException x) {
                    Log.w(TAG, e.id + " marks stopped: " + x.getMessage()); // the service forgot it (it restarted)
                    return;
                } catch (IOException | JSONException x) {
                    failures++;
                    SystemClock.sleep(2000);
                }
            }
        }, "HomeAds");
        t.setDaemon(true);
        t.start();
    }

    /** Use a status answer. Its marks replace the earlier ones. Returns the service's state. */
    private static String take(Episode e, JSONObject s) throws JSONException {
        List<long[]> list = skipsOf(s);
        e.version = s.getInt("version");
        e.skips = Collections.unmodifiableList(list);
        return s.getString("state");
    }

    /** The skips in a status answer, in ms. */
    static List<long[]> skipsOf(JSONObject s) throws JSONException {
        List<long[]> list = new ArrayList<>();
        JSONArray arr = s.getJSONArray("skips");
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            long from = Math.round(o.getDouble("start") * 1000); // the service counts in seconds
            long to = Math.round(o.getDouble("end") * 1000);
            if (to > from) list.add(new long[]{from, to});
        }
        return list;
    }

    static HttpURLConnection connect(String path, int readMs) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(SERVER + path).openConnection();
        c.setConnectTimeout(CONNECT_MS);
        c.setReadTimeout(readMs);
        c.setUseCaches(false);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("Connection", "close"); // a reused connection may be dead by now
        c.setRequestProperty("Accept-Encoding", "identity"); // so that the length is the file's
        return c;
    }

    static JSONObject request(String path, @Nullable JSONObject body, int readMs) throws IOException, JSONException {
        HttpURLConnection c = connect(path, readMs);
        try {
            if (body != null) {
                byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream out = c.getOutputStream()) {
                    out.write(b);
                }
            }
            int code = c.getResponseCode();
            if (code != 200) throw new StatusException(code);
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192];
                for (int n; (n = in.read(buf)) > 0; ) all.write(buf, 0, n);
            }
            return new JSONObject(all.toString("UTF-8"));
        } finally {
            c.disconnect();
        }
    }

    // --- plain logic (tested in HomeAdsTest) ----------------------------------------------------

    /** Is enough known about the first minute to start playing? */
    static boolean openingKnown(String state, double checkedToSec, List<long[]> skips) {
        if (!"working".equals(state) || checkedToSec * 1000 >= OPENING_MS) return true;
        for (long[] r : skips) if (r[0] <= 1000) return true;
        return false;
    }

    /** The marks that do not overlap a kept part. By overlap, because the edges can move with each new list. */
    static List<long[]> without(List<long[]> skips, List<long[]> kept) {
        List<long[]> out = new ArrayList<>();
        for (long[] r : skips) {
            boolean keep = false;
            for (long[] k : kept) keep |= Math.min(r[1], k[1]) > Math.max(r[0], k[0]);
            if (!keep) out.add(r);
        }
        return out;
    }

    /** False when the address clearly names another format. */
    static boolean maybeMp3(String url) {
        String path = url.toLowerCase(Locale.US).split("[?#]", 2)[0];
        return !path.matches(".*\\.(m4a|m4b|mp4|aac|ogg|oga|opus|flac|wav)$");
    }

    static String describe(List<long[]> skips) {
        StringBuilder b = new StringBuilder(skips.size() + " skips");
        for (long[] r : skips) b.append(String.format(Locale.US, " %.1f-%.1f", r[0] / 1000.0, r[1] / 1000.0));
        return b.toString();
    }
}
