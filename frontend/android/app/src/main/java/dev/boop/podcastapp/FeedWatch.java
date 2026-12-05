package dev.boop.podcastapp;

import android.content.Context;
import android.content.SharedPreferences;

import androidx.work.Constraints;
import androidx.work.ExistingPeriodicWorkPolicy;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.PeriodicWorkRequest;
import androidx.work.WorkManager;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.concurrent.TimeUnit;

/** Configuration + scheduling for the background new-episode check. */
public final class FeedWatch {
    private static final String WORK_NAME = "feed-check";
    private static final String NOW_WORK_NAME = "feed-check-now";
    /** Guards every read-modify-write of the feed_watch prefs (app, worker and receivers run on different threads). */
    static final Object LOCK = new Object();

    private FeedWatch() {
    }

    private static SharedPreferences prefs(Context c) {
        return c.getSharedPreferences(FeedCheckWorker.PREFS, Context.MODE_PRIVATE);
    }

    private static JSONObject config(Context c) {
        try {
            return new JSONObject(prefs(c).getString(FeedCheckWorker.KEY_CONFIG, "{}"));
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    public static JSONObject settings(Context c) {
        JSONObject cfg = config(c);
        JSONObject out = new JSONObject();
        try {
            out.put("enabled", cfg.optBoolean("enabled", false));
            out.put("intervalHours", cfg.optInt("intervalHours", 3));
            out.put("feeds", cfg.optJSONArray("feeds") == null ? 0 : cfg.optJSONArray("feeds").length());
        } catch (JSONException ignored) {
        }
        return out;
    }

    /** Store the feed list and (re)schedule or cancel the periodic work. */
    public static void configure(Context c, boolean enabled, int intervalHours, JSONArray feeds) throws JSONException {
        synchronized (LOCK) {
            JSONObject cfg = new JSONObject();
            cfg.put("enabled", enabled);
            cfg.put("intervalHours", intervalHours);
            cfg.put("feeds", mergeKnown(feeds == null ? new JSONArray() : feeds, config(c).optJSONArray("feeds")));
            prefs(c).edit().putString(FeedCheckWorker.KEY_CONFIG, cfg.toString()).apply();
        }

        WorkManager wm = WorkManager.getInstance(c);
        if (!enabled) {
            wm.cancelUniqueWork(WORK_NAME);
            return;
        }
        PeriodicWorkRequest request = new PeriodicWorkRequest.Builder(
                FeedCheckWorker.class, Math.max(1, intervalHours), TimeUnit.HOURS)
                .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build();
        // UPDATE keeps the existing schedule's timing when only the feed list changed.
        wm.enqueueUniquePeriodicWork(WORK_NAME, ExistingPeriodicWorkPolicy.UPDATE, request);
    }

    public static void checkNow(Context c) {
        // KEEP: tapping Check now again while one is waiting or running does not start a second.
        WorkManager.getInstance(c).enqueueUniqueWork(NOW_WORK_NAME, ExistingWorkPolicy.KEEP,
                new OneTimeWorkRequest.Builder(FeedCheckWorker.class)
                        .setConstraints(new Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                        .build());
    }

    /**
     * The app's known list for each feed is its newest episodes by date. Keep what the worker learned
     * on top of it (items the app skips, a feed listed oldest-first), or they are announced again.
     */
    private static JSONArray mergeKnown(JSONArray incoming, JSONArray stored) throws JSONException {
        if (stored == null) return incoming;
        java.util.Map<String, JSONObject> byId = new java.util.HashMap<>();
        for (int i = 0; i < stored.length(); i++) {
            JSONObject f = stored.optJSONObject(i);
            if (f != null) byId.put(f.optString("id"), f);
        }
        for (int i = 0; i < incoming.length(); i++) {
            JSONObject f = incoming.getJSONObject(i);
            JSONObject old = byId.get(f.optString("id"));
            if (old == null) continue;
            f.put("known", union(f.optJSONArray("known"), old.optJSONArray("known")));
            if (old.optBoolean("baselined")) f.put("baselined", true);
        }
        return incoming;
    }

    /** a then b, without duplicates, capped at FeedCheckWorker.MAX_KNOWN. */
    private static JSONArray union(JSONArray a, JSONArray b) throws JSONException {
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        for (JSONArray arr : new JSONArray[]{a, b}) {
            for (int i = 0; arr != null && i < arr.length() && ids.size() < FeedCheckWorker.MAX_KNOWN; i++) {
                ids.add(arr.getString(i));
            }
        }
        return new JSONArray(ids);
    }

    /** The worker checked a feed: remember the GUIDs it saw and count the new ones, merged into the current config. */
    static void recordChecked(Context c, String feedId, java.util.List<String> learned, int found) throws JSONException {
        synchronized (LOCK) {
            SharedPreferences p = prefs(c);
            JSONObject cfg = config(c);
            JSONArray feeds = cfg.optJSONArray("feeds");
            for (int i = 0; feeds != null && i < feeds.length(); i++) {
                JSONObject f = feeds.getJSONObject(i);
                if (!feedId.equals(f.optString("id"))) continue;
                f.put("known", union(new JSONArray(learned), f.optJSONArray("known")));
                f.put("baselined", true);
            }
            SharedPreferences.Editor e = p.edit().putString(FeedCheckWorker.KEY_CONFIG, cfg.toString());
            if (found > 0) e.putInt(FeedCheckWorker.KEY_ALERTS, p.getInt(FeedCheckWorker.KEY_ALERTS, 0) + found);
            e.apply();
        }
    }

    /** New episodes found in the background since the app last asked. Resets to 0. */
    public static int consumeAlerts(Context c) {
        synchronized (LOCK) {
            SharedPreferences p = prefs(c);
            int n = p.getInt(FeedCheckWorker.KEY_ALERTS, 0);
            if (n != 0) p.edit().putInt(FeedCheckWorker.KEY_ALERTS, 0).apply();
            return n;
        }
    }
}
