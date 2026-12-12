package io.freemytv;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * My Photos from Pexels (free photos, pexels.com/api): with the person's own key sent to the TV by
 * tools/send_key.py into Secrets (never in the APK), once a day a handful of landscape photos for QUERY come through
 * the same import as the ones a computer sends. They are kept as the "service" photos (the same names as ImmichPhotos's,
 * so they are replaced as a set and never mix with tools/photos.py's, which stay). The key goes only to api.pexels.com;
 * the pictures come from images.pexels.com with nothing sent, and nothing is followed on a redirect. A TV without the
 * key does nothing here.
 */
final class PexelsPhotos {
    private PexelsPhotos() {}

    /** What to look for. */
    private static final String QUERY = "Maragogi beach";
    private static final long EVERY_MS = 24 * 3_600_000L;
    private static final long RETRY_MS = 30 * 60_000L;
    private static final long CLAIM_MS = 3_600_000L;
    private static final int COUNT = 10;
    /** The biggest photo taken (a 1.9k one is about 300 KB). */
    private static final long MAX_BYTES = 12L << 20;
    private static final String API = "https://api.pexels.com/v1/search";
    private static final String IMAGES = "https://images.pexels.com/";

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean running;
    private static volatile String key = "";
    private static volatile long checkedAt = -1;

    /** The key sent to this TV, read again every 30 s at most. */
    static boolean configured(Context c) {
        long now = SystemClock.uptimeMillis();
        if (checkedAt < 0 || now - checkedAt > 30_000) {
            key = Secrets.get(c, Secrets.PEXELS_KEY);
            checkedAt = now;
        }
        return !key.isEmpty();
    }

    private static File claim(Context app) {
        return new File(app.getFilesDir(), "pexels-sync.lock");
    }

    private static boolean take(Context app) {
        File lock = claim(app);
        if (lock.exists() && System.currentTimeMillis() - lock.lastModified() > CLAIM_MS) lock.delete();
        try {
            return lock.createNewFile();
        } catch (IOException e) {
            return false;
        }
    }

    /** Starts a sync in the background when one is due; `ready` runs on the main thread after, if photos came. */
    static void syncIfDue(Context c, Runnable ready) {
        if (!configured(c) || running) return;
        Context app = c.getApplicationContext();
        File stamp = new File(app.getFilesDir(), "pexels-sync");
        if (Math.abs(System.currentTimeMillis() - stamp.lastModified()) < EVERY_MS) return;   // 0 when never
        if (!take(app)) return;
        running = true;
        WORKER.execute(() -> {
            int n = 0;
            try {
                n = sync(app);
                AppLog.w("pexels: " + n + " photos, " + Photos.files(app).size() + " in all");
            } catch (Exception e) {
                AppLog.w("pexels: " + e.getMessage());
            } finally {
                touch(stamp, n > 0 ? System.currentTimeMillis() : System.currentTimeMillis() - EVERY_MS + RETRY_MS);
                claim(app).delete();
                running = false;
            }
            if (n > 0 && ready != null) MAIN.post(ready);
        });
    }

    private static int sync(Context app) throws Exception {
        int page = 1 + new Random().nextInt(2);
        JSONObject found = new JSONObject(request(API + "?query=" + URLEncoder.encode(QUERY, "UTF-8")
                + "&orientation=landscape&size=large&per_page=30&page=" + page));
        JSONArray list = found.optJSONArray("photos");
        if (list == null || list.length() == 0) throw new IOException("no photos for the search");
        List<JSONObject> photos = new ArrayList<>();
        for (int i = 0; i < list.length(); i++) photos.add(list.getJSONObject(i));
        Collections.shuffle(photos);
        File inbox = Photos.privateInbox(app);
        if (!inbox.isDirectory() && !inbox.mkdirs()) throw new IOException("can't create " + inbox);
        // The previous set goes as the new one comes (all of it once this one finished whole)
        List<File> previous = new ArrayList<>(Photos.fromImmich(app));
        int got = 0, failed = 0;
        for (int i = 0; i < photos.size() && got < COUNT; i++) {
            JSONObject p = photos.get(i);
            long id = p.optLong("id");
            JSONObject src = p.optJSONObject("src");
            String url = src == null ? "" : src.optString("large2x");
            if (id <= 0 || !url.startsWith(IMAGES)) continue;
            File part = new File(inbox, "." + Photos.IMMICH + "pexels" + id), done = new File(inbox, Photos.IMMICH + "pexels" + id + ".jpg");
            try {
                download(url, part);
                boolean full = Photos.count(app) >= Photos.MAX;
                if (full) {
                    if (previous.isEmpty()) break;   // all of them are tools/photos.py's
                    previous.remove(0).delete();
                }
                if (!part.renameTo(done)) continue;
                if (Photos.importWaiting(app) > 0) got++;
            } catch (IOException e) {
                failed++;
                AppLog.w("pexels: photo skipped: " + e.getMessage());
            } finally {
                part.delete();
            }
        }
        if (got > 0 && failed == 0) for (File f : previous) f.delete();
        return got;
    }

    private static HttpURLConnection open(String url, boolean withKey) throws IOException {
        HttpURLConnection http = (HttpURLConnection) new URL(url).openConnection();
        http.setInstanceFollowRedirects(false);   // the key would go along to another host
        http.setConnectTimeout(10_000);
        http.setReadTimeout(30_000);
        if (withKey) http.setRequestProperty("Authorization", key);
        http.setRequestProperty("User-Agent", "FreeMyTV");
        return http;
    }

    private static String request(String url) throws IOException {
        HttpURLConnection http = open(url, true);
        try {
            int code = http.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            try (InputStream in = http.getInputStream()) {
                java.io.ByteArrayOutputStream body = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                for (int n; (n = in.read(buf)) > 0; ) body.write(buf, 0, n);
                return body.toString("UTF-8");
            }
        } finally {
            http.disconnect();
        }
    }

    private static void download(String url, File to) throws IOException {
        HttpURLConnection http = open(url, false);
        try {
            int code = http.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            long left = MAX_BYTES;
            try (InputStream in = http.getInputStream(); OutputStream out = new FileOutputStream(to)) {
                byte[] buf = new byte[65536];
                for (int n; (n = in.read(buf)) > 0; ) {
                    if ((left -= n) < 0) throw new IOException("too big");
                    out.write(buf, 0, n);
                }
            }
        } finally {
            http.disconnect();
        }
    }

    private static void touch(File f, long when) {
        try {
            if (!f.exists()) new FileOutputStream(f).close();
            f.setLastModified(Math.max(1, when));
        } catch (IOException ignored) {
            // asked again at the next resume
        }
    }
}
