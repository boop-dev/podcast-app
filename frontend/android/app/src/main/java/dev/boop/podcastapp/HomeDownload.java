package dev.boop.podcastapp;

import android.os.SystemClock;
import android.util.Log;

import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Downloads an episode from the ad skipper on the home server (see HomeAds), with the ad times that
 * fit that very file. They are kept in a small text file next to the audio, so they are there offline,
 * without the page, and long after the server has dropped the episode.
 *
 * The times fit no other copy of the episode. A later download can reuse the file's name, so they
 * carry the size of the audio they were made for and are ignored next to anything else.
 */
final class HomeDownload {
    interface Progress {
        void on(long bytes, long total);
    }

    private static final String TAG = "HomeAds";
    private static final String MARKS = ".ads";
    private static final int AUDIO_READ_MS = 75_000;        // the server waits up to a minute for the podcast's own host
    private static final long MARKS_WAIT_MS = 5 * 60_000;   // from having the audio to having all its marks; usually under 30 s
    private static final int BUSY_TRIES = 12;               // it prepares six episodes at most
    private static final int BUSY_SLEEP_MS = 5000;
    private static final int MAX_STATUS_FAILURES = 5;

    private HomeDownload() {
    }

    /**
     * Blocks, so not for the main thread. True: dest is the server's copy, with its marks if they could be had.
     * False: nothing was downloaded, and the caller gets the podcast's own copy as it would without the server.
     */
    static boolean fetch(String url, File dest, BooleanSupplier stopped, @Nullable Progress progress) {
        long t0 = SystemClock.elapsedRealtime();
        File part = null;
        marksFile(dest).delete(); // those of an earlier file by this name, also when the caller takes over
        try {
            String id = open(url, stopped);
            part = File.createTempFile(dest.getName() + ".", ".part", dest.getParentFile());
            long bytes = copy(id, part, stopped, progress);
            String found = "no marks";
            try {
                List<long[]> skips = finalMarks(id, bytes, stopped);
                writeMarks(dest, bytes, skips);
                found = HomeAds.describe(skips);
            } catch (IOException | JSONException x) { // still a good copy of the episode: keep it, and play it as it is
                marksFile(dest).delete();
                Log.w(TAG, id + " downloaded, but its marks could not be had: " + x);
            }
            if (!part.renameTo(dest)) throw new IOException("rename failed");
            Log.i(TAG, id + " downloaded from the server in " + (SystemClock.elapsedRealtime() - t0) + " ms, " + bytes + " bytes, " + found);
            return true;
        } catch (IOException | JSONException x) {
            if (part != null) part.delete();
            marksFile(dest).delete();
            Log.i(TAG, "not downloaded from the server: " + x);
            return false;
        }
    }

    private static String open(String url, BooleanSupplier stopped) throws IOException, JSONException {
        for (int i = 1; ; i++) {
            try {
                return HomeAds.request("/api/open", new JSONObject().put("url", url), 3000).getString("id");
            } catch (HomeAds.StatusException x) {
                if (x.code != 503 || i >= BUSY_TRIES || stopped.getAsBoolean()) throw x;
                SystemClock.sleep(BUSY_SLEEP_MS);
            }
        }
    }

    private static long copy(String id, File to, BooleanSupplier stopped, @Nullable Progress progress) throws IOException {
        HttpURLConnection c = HomeAds.connect("/audio/" + id, AUDIO_READ_MS);
        try {
            if (c.getResponseCode() != 200) throw new HomeAds.StatusException(c.getResponseCode());
            long total = c.getContentLengthLong(), got = 0, told = 0;
            try (InputStream in = c.getInputStream(); FileOutputStream out = new FileOutputStream(to)) {
                byte[] buf = new byte[64 * 1024];
                for (int n; (n = in.read(buf)) > 0; ) {
                    if (stopped.getAsBoolean()) throw new IOException("stopped");
                    out.write(buf, 0, n);
                    got += n;
                    long now = SystemClock.elapsedRealtime();
                    if (progress != null && (got == total || now - told >= 200)) {
                        told = now;
                        progress.on(got, total);
                    }
                }
            }
            if (got == 0 || got != total) throw new IOException("got " + got + " of " + total + " bytes"); // it ends early when its own download failed
            return got;
        } finally {
            c.disconnect();
        }
    }

    /** The marks once the whole episode is checked. Throws if they do not come, or are not for the file we have. */
    private static List<long[]> finalMarks(String id, long bytes, BooleanSupplier stopped) throws IOException, JSONException {
        long end = SystemClock.elapsedRealtime() + MARKS_WAIT_MS;
        int version = -1, failures = 0;
        while (SystemClock.elapsedRealtime() < end && !stopped.getAsBoolean()) {
            JSONObject s;
            try {
                s = HomeAds.request("/api/status/" + id + "?after=" + version + "&wait=5", null, 10_000);
            } catch (HomeAds.StatusException x) {
                throw x; // it restarted and forgot the episode
            } catch (IOException x) {
                if (++failures >= MAX_STATUS_FAILURES) throw x;
                SystemClock.sleep(2000);
                continue;
            }
            failures = 0;
            version = s.getInt("version");
            String state = s.getString("state");
            if ("failed".equals(state)) throw new IOException("the server could not check it");
            if ("done".equals(state)) {
                // The id only stands for the address: had the server started over, it would now have another copy.
                if (audioLength(id) != bytes) throw new IOException("the server has another copy by now");
                return HomeAds.skipsOf(s);
            }
        }
        throw new IOException("stopped waiting");
    }

    private static long audioLength(String id) throws IOException {
        HttpURLConnection c = HomeAds.connect("/audio/" + id, 10_000);
        try {
            c.setRequestMethod("HEAD");
            return c.getResponseCode() == 200 ? c.getContentLengthLong() : -1;
        } finally {
            c.disconnect();
        }
    }

    // --- the marks next to the audio (tested in HomeDownloadTest) ---------------------------------

    static File marksFile(File audio) {
        return new File(audio.getPath() + MARKS);
    }

    /** One line with the audio's size, then one per ad: start and end in ms. */
    static void writeMarks(File audio, long bytes, List<long[]> skips) throws IOException {
        StringBuilder b = new StringBuilder("bytes " + bytes + "\n");
        for (long[] r : skips) b.append(r[0]).append(' ').append(r[1]).append('\n');
        try (FileOutputStream out = new FileOutputStream(marksFile(audio))) {
            out.write(b.toString().getBytes(StandardCharsets.UTF_8));
        }
    }

    /** What to skip in a downloaded file: empty unless there are marks made for exactly this file. */
    static List<long[]> readMarks(File audio) {
        File f = marksFile(audio);
        if (!f.exists()) return Collections.emptyList(); // the podcast's own copy, or downloaded before this existed
        try (BufferedReader in = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            if (!("bytes " + audio.length()).equals(in.readLine())) return Collections.emptyList();
            List<long[]> out = new ArrayList<>();
            for (String line; (line = in.readLine()) != null; ) {
                String[] p = line.split(" ");
                long from = Long.parseLong(p[0]), to = Long.parseLong(p[1]);
                if (to > from) out.add(new long[]{from, to});
            }
            return out;
        } catch (IOException | RuntimeException x) { // unreadable: play everything
            return Collections.emptyList();
        }
    }
}
