package dev.mark.utvremote;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import okhttp3.OkHttpClient;
import okhttp3.Request;

final class PosterLoader {
    private static final int MAX_IMAGE = 8 * 1024 * 1024;
    private static final int MAX_WIDTH = 1280;
    private static final long MAX_DISK = 64L * 1024 * 1024;
    private static final long MAX_AGE = 7L * 24 * 60 * 60 * 1000;
    private static final Object DISK_LOCK = new Object();
    private static final LruCache<String, Bitmap> CACHE = new LruCache<>(16 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap value) { return value.getAllocationByteCount(); }
    };

    private static final class Client {
        static final OkHttpClient INSTANCE = HttpRequests.client(PosterLoader::allowed, 6, 8, 12);
    }

    // Original covers rarely change; keep the card-sized copy longer than site thumbnails.
    private static final long ORIGINAL_MAX_AGE = 30L * 24 * 60 * 60 * 1000;

    private static final class Target {
        final String url, page, diskKey, memoryKey, originalDiskKey, originalMemoryKey;
        final ImageView view;
        final int width;
        volatile boolean originalChecked;

        Target(String url, String page, ImageView view, int width) {
            this.url = url;
            this.page = page;
            this.view = view;
            this.width = Math.max(1, Math.min(MAX_WIDTH, width));
            diskKey = page + "|" + url;
            memoryKey = diskKey + "|" + this.width;
            originalDiskKey = "original|" + page;
            originalMemoryKey = originalDiskKey + "|" + this.width;
        }
    }

    private final ThreadPoolExecutor workers = (ThreadPoolExecutor) Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Target> targets = new ArrayList<>();
    /** The site's card thumbnails are heavily compressed WebP (30–70 KB at 1200 px); large catalogue
     *  cards always switch to the episode's original cover, as 0.6.4 did. Small filmstrips keep thumbnails. */
    private final boolean preferOriginal;
    private HttpRequests batch = new HttpRequests();
    private boolean paused, closed;

    PosterLoader() { this(false); }
    PosterLoader(boolean preferOriginal) { this.preferOriginal = preferOriginal; }

    void newBatch() {
        cancelBatch();
        batch = new HttpRequests();
        targets.clear();
    }

    void pause() {
        paused = true;
        cancelBatch();
    }

    void resume() {
        if (!paused || closed) return;
        paused = false;
        batch = new HttpRequests();
        for (Target target : targets) schedule(target);
    }

    private void cancelBatch() {
        batch.cancel();
        workers.getQueue().clear();
        main.removeCallbacksAndMessages(null);
    }

    void load(String url, String page, ImageView view, int width) {
        if (closed || (url.isEmpty() && !CatalogRepository.isEpisodePage(page))) return;
        Target target = new Target(url, page, view, width);
        view.setTag(target);
        targets.add(target);
        schedule(target);
    }

    private void schedule(Target target) {
        if (paused) return;
        Bitmap original = CACHE.get(target.originalMemoryKey);
        if (original != null) { target.view.setImageBitmap(original); return; }
        Bitmap cached = CACHE.get(target.memoryKey);
        if (cached != null) {
            target.view.setImageBitmap(cached);
            if (!wantsOriginal(target, cached)) return;
        }
        HttpRequests request = batch;
        File directory = new File(target.view.getContext().getCacheDir(), "original-posters");
        workers.execute(() -> load(target, cacheFile(directory, target.diskKey),
                cacheFile(directory, target.originalDiskKey), request, cached));
    }

    private boolean wantsOriginal(Target target, Bitmap shown) {
        return !target.originalChecked && !recentlyMissing(target.page)
                && wantsOriginal(preferOriginal, target.page, shown, target.width);
    }
    /** Pages whose original cover could not be resolved are not re-requested on every redraw. */
    private static final long MISSING_RETRY_MS = 30 * 60 * 1000L;
    private static final java.util.Map<String, Long> MISSING = new java.util.concurrent.ConcurrentHashMap<>();
    private static boolean recentlyMissing(String page) {
        Long at = MISSING.get(page);
        return at != null && android.os.SystemClock.elapsedRealtime() - at < MISSING_RETRY_MS;
    }
    static boolean wantsOriginal(boolean preferOriginal, String page, Bitmap shown, int width) {
        return CatalogRepository.isEpisodePage(page) && (preferOriginal || needsOriginal(shown, width));
    }

    private void load(Target target, File disk, File originalDisk, HttpRequests request, Bitmap cached) {
        if (request.isCancelled()) return;
        // A card-sized original from an earlier visit avoids both page requests and the large download.
        Bitmap stored = readCache(originalDisk, target.width, ORIGINAL_MAX_AGE);
        if (stored != null && !needsOriginal(stored, target.width)) {
            publishOriginal(target, stored, request);
            if (!request.isCancelled()) target.originalChecked = true;
            return;
        }
        Bitmap image = cached != null ? cached : readCache(disk, target.width, MAX_AGE);
        if (image == null && !target.url.isEmpty()) {
            try {
                byte[] data = download(target.url, request);
                image = decode(data, target.width);
                if (image != null && !request.isCancelled()) writeCache(disk, data);
            } catch (IOException ignored) { }
        }
        if (image != null) publish(target, image, request);
        if (wantsOriginal(target, image) && !request.isCancelled()) {
            // Give the other cards their thumbnails before resolving an original.
            Bitmap shown = image;
            try { workers.execute(() -> upgrade(target, originalDisk, shown, request)); }
            catch (RejectedExecutionException ignored) { }
        }
    }

    private void upgrade(Target target, File originalDisk, Bitmap shown, HttpRequests request) {
        if (request.isCancelled()) return;
        try {
            String source = new CatalogRepository().resolvePoster(target.page, request);
            Bitmap original = decode(download(source, request), target.width);
            // Never trade a sharper-sized thumbnail for a smaller original.
            int floor = shown == null ? 1 : Math.min(target.width, shown.getWidth());
            if (original != null && original.getWidth() >= floor && !request.isCancelled()) {
                publishOriginal(target, original, request);
                // Only the catalogue stores covers: a narrow filmstrip copy would make the catalogue refetch.
                if (preferOriginal) writeOriginal(originalDisk, original);
            } else if (!request.isCancelled()) MISSING.put(target.page, android.os.SystemClock.elapsedRealtime());
        } catch (IOException error) {
            // Keep the thumbnail. A missing cover is remembered; a dropped connection is retried on the next visit.
            String code = NetworkDiagnostics.code(error);
            boolean transientNetwork = code.equals("TIMEOUT") || code.equals("DNS") || code.equals("CONNECT")
                    || code.equals("HTTPS_TLS") || code.startsWith("HTTP_5");
            if (!request.isCancelled() && !transientNetwork) MISSING.put(target.page, android.os.SystemClock.elapsedRealtime());
        }
        finally { if (!request.isCancelled()) target.originalChecked = true; }
    }

    static boolean needsOriginal(Bitmap image, int width) {
        return image == null || image.getWidth() < width;
    }

    private void publish(Target target, Bitmap image, HttpRequests request) {
        if (request.isCancelled()) return;
        CACHE.put(target.memoryKey, image);
        show(target, image, request);
    }

    private void publishOriginal(Target target, Bitmap image, HttpRequests request) {
        if (request.isCancelled()) return;
        CACHE.put(target.originalMemoryKey, image);
        CACHE.remove(target.memoryKey); // the thumbnail is no longer shown for this card
        show(target, image, request);
    }

    private void show(Target target, Bitmap image, HttpRequests request) {
        main.post(() -> {
            if (!request.isCancelled() && target.view.getTag() == target) target.view.setImageBitmap(image);
        });
    }

    /** Stores the decoded, card-sized cover (~0.2 MB) instead of the 1–1.5 MB source, so the 64 MB
     *  disk cache keeps every episode of both shows. */
    private void writeOriginal(File file, Bitmap image) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        if (image.compress(Bitmap.CompressFormat.JPEG, 92, bytes)) writeCache(file, bytes.toByteArray());
    }

    static boolean allowed(URL source) {
        try { return allowed(URI.create(source.toString())); }
        catch (IllegalArgumentException ignored) { return false; }
    }

    private static boolean allowed(URI source) {
        return CatalogRepository.isThumbnailUri(source) || CatalogRepository.isOriginalPosterUri(source);
    }

    private static byte[] download(String url, HttpRequests request) throws IOException {
        URI source;
        try { source = URI.create(url); } catch (IllegalArgumentException error) { throw new IOException(error); }
        if (!allowed(source)) throw new IOException("Неподдерживаемый адрес постера.");
        Request http = new Request.Builder().url(url).header("User-Agent", SiteHttp.USER_AGENT)
                .header("Referer", "https://www.u-tv.ru/").build();
        return request.execute(Client.INSTANCE, http, response -> {
            if (response.code() != 200 || response.body() == null || response.body().contentLength() > MAX_IMAGE)
                throw new IOException("Постер недоступен.");
            try (InputStream stream = response.body().byteStream();
                 ByteArrayOutputStream bytes = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[16384];
                int count;
                while ((count = stream.read(buffer)) != -1) {
                    if (request.isCancelled() || bytes.size() + count > MAX_IMAGE)
                        throw new IOException("Загрузка постера прервана.");
                    bytes.write(buffer, 0, count);
                }
                return bytes.toByteArray();
            }
        });
    }

    static Bitmap decode(byte[] data) { return decode(data, 1920); }

    static Bitmap decode(byte[] data, int targetWidth) {
        BitmapFactory.Options size = new BitmapFactory.Options();
        size.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, size);
        if (size.outWidth <= 0 || size.outHeight <= 0 || (long) size.outWidth * size.outHeight > 32_000_000) return null;
        BitmapFactory.Options options = new BitmapFactory.Options();
        options.inSampleSize = 1;
        while (size.outWidth / options.inSampleSize > 1920 || size.outHeight / options.inSampleSize > 1080
                || size.outWidth / (options.inSampleSize * 2) >= targetWidth) {
            options.inSampleSize *= 2;
        }
        Bitmap decoded = BitmapFactory.decodeByteArray(data, 0, data.length, options);
        if (decoded == null || decoded.getWidth() <= targetWidth) return decoded;
        int height = Math.max(1, Math.round(decoded.getHeight() * targetWidth / (float) decoded.getWidth()));
        Bitmap result = Bitmap.createScaledBitmap(decoded, targetWidth, height, true);
        if (decoded != result) decoded.recycle();
        return result;
    }

    static File cacheFile(File directory, String key) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder name = new StringBuilder(hash.length * 2 + 4);
            for (byte value : hash) name.append(Character.forDigit((value >>> 4) & 15, 16))
                    .append(Character.forDigit(value & 15, 16));
            return new File(directory, name.append(".img").toString());
        } catch (java.security.NoSuchAlgorithmException error) { throw new AssertionError(error); }
    }

    private Bitmap readCache(File file, int width, long maxAge) {
        if (!file.isFile() || System.currentTimeMillis() - file.lastModified() > maxAge || file.length() > MAX_IMAGE) return null;
        try { return decode(Files.readAllBytes(file.toPath()), width); }
        catch (IOException ignored) { return null; }
    }

    private void writeCache(File file, byte[] data) {
        synchronized (DISK_LOCK) {
            File directory = file.getParentFile();
            if (!directory.isDirectory() && !directory.mkdirs()) return;
            File pending = new File(directory, file.getName() + ".tmp");
            try {
                try (FileOutputStream stream = new FileOutputStream(pending)) { stream.write(data); }
                if (!pending.renameTo(file)) pending.delete();
                File[] files = directory.listFiles((dir, name) -> name.endsWith(".img"));
                if (files == null) return;
                Arrays.sort(files, Comparator.comparingLong(File::lastModified));
                long total = 0;
                for (File item : files) total += item.length();
                for (File item : files) {
                    long length = item.length();
                    if (total > MAX_DISK && item.delete()) total -= length;
                }
            } catch (IOException ignored) { pending.delete(); }
        }
    }

    void close() {
        closed = true;
        pause();
        targets.clear();
        workers.shutdownNow();
    }
}
