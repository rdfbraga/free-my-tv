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
 * My Photos from a free stock-photo service (Unsplash, else Pixabay), with the person's own key sent to the TV by
 * tools/send_key.py into Secrets (never in the APK): once a day a handful of landscape photos of beaches and landscapes (QUERIES) come through
 * the same import as the ones a computer sends. They are kept as the "service" photos (the same names as ImmichPhotos's,
 * so they are replaced as a set and never mix with tools/photos.py's, which stay). The key goes only to its service's
 * API host; the pictures come from the service's image host, and nothing is followed on a redirect. A TV without a
 * key does nothing here.
 */
final class StockPhotos {
    private StockPhotos() {}

    /** What to look for. */
    private static final String[] QUERIES = {"tropical beach", "turquoise sea aerial", "sunset beach", "beautiful landscape",
            "mountain lake", "waterfall nature", "island paradise", "coast cliffs ocean", "forest valley mist", "northern lights",
            "desert dunes", "palm trees beach", "lagoon", "alpine meadow", "volcano landscape"};
    /** Different searches in one sync, so the set is a mix of places. */
    private static final int SEARCHES = 4;
    private static final long EVERY_MS = 24 * 3_600_000L;   // new photos once a day (Photos changes the shown one every 3 hours)
    private static final long RETRY_MS = 30 * 60_000L;
    private static final long CLAIM_MS = 3_600_000L;
    private static final int COUNT = 12;
    /** The biggest photo taken (a 1.9k one is about 300 KB). */
    private static final long MAX_BYTES = 12L << 20;
    private static final String UNSPLASH_API = "https://api.unsplash.com/", UNSPLASH_IMAGES = "https://images.unsplash.com/";
    private static final String PIXABAY_API = "https://pixabay.com/api/";

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean running;
    private static volatile String unsplash = "", pixabay = "";
    private static volatile long checkedAt = -1;

    /** The key sent to this TV, read again every 30 s at most. */
    static boolean configured(Context c) {
        long now = SystemClock.uptimeMillis();
        if (checkedAt < 0 || now - checkedAt > 30_000) {
            unsplash = Secrets.get(c, Secrets.UNSPLASH_KEY);
            pixabay = Secrets.get(c, Secrets.PIXABAY_KEY);
            checkedAt = now;
        }
        return !unsplash.isEmpty() || !pixabay.isEmpty();
    }

    private static File claim(Context app) {
        return new File(app.getFilesDir(), "stock-sync.lock");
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
        File stamp = new File(app.getFilesDir(), "stock-sync");
        long age = Math.abs(System.currentTimeMillis() - stamp.lastModified());   // since 0 when never
        // Once a day, or with no photo at all (removed in Home Settings, say) as soon as a retry is allowed
        if (age < EVERY_MS && !(age >= RETRY_MS && Photos.count(app) == 0)) return;
        if (!take(app)) return;
        running = true;
        WORKER.execute(() -> {
            int n = 0;
            try {
                n = sync(app);
                AppLog.w("stock: " + n + " photos, " + Photos.files(app).size() + " in all");
            } catch (Exception e) {
                AppLog.w("stock: " + e.getMessage());
            } finally {
                touch(stamp, n > 0 ? System.currentTimeMillis() : System.currentTimeMillis() - EVERY_MS + RETRY_MS);
                claim(app).delete();
                running = false;
            }
            if (n > 0 && ready != null) MAIN.post(ready);
        });
    }

    /** One photo to take: the name it is kept under (letters, digits, - and _ only) and where it is. */
    private static final class Found {
        final String id, url, countUrl;

        Found(String id, String url, String countUrl) {
            this.id = id;
            this.url = url;
            this.countUrl = countUrl;
        }
    }

    private static List<Found> search() throws Exception {
        List<String> words = new ArrayList<>(java.util.Arrays.asList(QUERIES));
        Collections.shuffle(words);
        List<Found> out = new ArrayList<>();
        IOException last = null;
        for (int i = 0; i < SEARCHES; i++) {
            try {
                out.addAll(search(words.get(i)));
            } catch (IOException e) {
                last = e;
            }
        }
        if (out.isEmpty() && last != null) throw last;
        return out;
    }

    /** The first photos of one search (a few from each, so no search takes the whole set). */
    private static List<Found> search(String query) throws Exception {
        List<Found> out = new ArrayList<>();
        int page = 1 + new Random().nextInt(2);
        String q = URLEncoder.encode(query, "UTF-8");
        if (!unsplash.isEmpty()) {
            JSONObject found = new JSONObject(request(UNSPLASH_API + "search/photos?query=" + q
                    + "&orientation=landscape&per_page=6&page=" + page, "Client-ID " + unsplash));
            JSONArray list = found.optJSONArray("results");
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject p = list.getJSONObject(i);
                String id = p.optString("id"), raw = p.optJSONObject("urls") == null ? "" : p.getJSONObject("urls").optString("raw");
                String count = p.optJSONObject("links") == null ? "" : p.getJSONObject("links").optString("download_location");
                if (!id.matches("[A-Za-z0-9_-]{5,24}") || !raw.startsWith(UNSPLASH_IMAGES)) continue;
                // 1920 wide as a JPEG, whatever the original is
                out.add(new Found("unsplash" + id, raw + (raw.contains("?") ? "&" : "?") + "w=1920&q=80&fm=jpg&fit=max",
                        count.startsWith(UNSPLASH_API) ? count : null));
            }
        } else {
            JSONObject found = new JSONObject(request(PIXABAY_API + "?key=" + pixabay + "&q=" + q
                    + "&image_type=photo&orientation=horizontal&min_width=1600&safesearch=true&per_page=6&page=" + page, null));
            JSONArray list = found.optJSONArray("hits");
            for (int i = 0; list != null && i < list.length(); i++) {
                JSONObject p = list.getJSONObject(i);
                long id = p.optLong("id");
                String url = p.optString("largeImageURL");
                if (id <= 0 || !(url.startsWith("https://pixabay.com/") || url.startsWith("https://cdn.pixabay.com/"))) continue;
                out.add(new Found("pixabay" + id, url, null));
            }
        }
        return out;
    }

    private static int sync(Context app) throws Exception {
        List<Found> photos = search();
        if (photos.isEmpty()) throw new IOException("no photos for the search");
        Collections.shuffle(photos);
        File inbox = Photos.privateInbox(app);
        if (!inbox.isDirectory() && !inbox.mkdirs()) throw new IOException("can't create " + inbox);
        // The previous set goes as the new one comes (all of it once this one finished whole)
        List<File> previous = new ArrayList<>(Photos.fromImmich(app));
        int got = 0, failed = 0;
        for (int i = 0; i < photos.size() && got < COUNT; i++) {
            Found p = photos.get(i);
            File part = new File(inbox, "." + Photos.IMMICH + p.id), done = new File(inbox, Photos.IMMICH + p.id + ".jpg");
            try {
                download(p.url, part);
                // Unsplash asks to be told of each download (its own address; the answer is not read)
                if (p.countUrl != null) {
                    try {
                        request(p.countUrl, "Client-ID " + unsplash);
                    } catch (IOException ignored) {
                        // only a count
                    }
                }
                boolean full = Photos.count(app) >= Photos.MAX;
                if (full) {
                    if (previous.isEmpty()) break;   // all of them are tools/photos.py's
                    previous.remove(0).delete();
                }
                if (!part.renameTo(done)) continue;
                if (Photos.importWaiting(app) > 0) got++;
            } catch (IOException e) {
                failed++;
                AppLog.w("stock: photo skipped: " + e.getMessage());
            } finally {
                part.delete();
            }
        }
        if (got > 0 && failed == 0) for (File f : previous) f.delete();
        return got;
    }

    private static HttpURLConnection open(String url, String authorization) throws IOException {
        HttpURLConnection http = (HttpURLConnection) new URL(url).openConnection();
        http.setInstanceFollowRedirects(false);   // the key would go along to another host
        http.setConnectTimeout(10_000);
        http.setReadTimeout(30_000);
        if (authorization != null) http.setRequestProperty("Authorization", authorization);
        http.setRequestProperty("User-Agent", "FreeMyTV");
        return http;
    }

    private static String request(String url, String authorization) throws IOException {
        HttpURLConnection http = open(url, authorization);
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
        HttpURLConnection http = open(url, null);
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
