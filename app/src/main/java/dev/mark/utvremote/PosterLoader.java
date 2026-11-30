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

    private static final class Target {
        final String url, page, diskKey, memoryKey;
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
        }
    }

    private final ThreadPoolExecutor workers = (ThreadPoolExecutor) Executors.newFixedThreadPool(3);
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<Target> targets = new ArrayList<>();
    private HttpRequests batch = new HttpRequests();
    private boolean paused, closed;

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
        Bitmap cached = CACHE.get(target.memoryKey);
        if (cached != null) {
            target.view.setImageBitmap(cached);
            if (!needsOriginal(cached, target.width) || target.originalChecked || !CatalogRepository.isEpisodePage(target.page)) return;
        }
        HttpRequests request = batch;
        File directory = new File(target.view.getContext().getCacheDir(), "original-posters");
        workers.execute(() -> load(target, cacheFile(directory, target.diskKey), request, cached));
    }

    private void load(Target target, File disk, HttpRequests request, Bitmap cached) {
        if (request.isCancelled()) return;
        Bitmap image = cached != null ? cached : readCache(disk, target.width);
        if (image == null && !target.url.isEmpty()) {
            try {
                byte[] data = download(target.url, request);
                image = decode(data, target.width);
                if (image != null && !request.isCancelled()) writeCache(disk, data);
            } catch (IOException ignored) { }
        }
        if (image != null) publish(target, image, request);
        if (needsOriginal(image, target.width) && !target.originalChecked
                && CatalogRepository.isEpisodePage(target.page) && !request.isCancelled()) {
            Bitmap fallback = image;
            // Give the other cards their thumbnails before resolving an original.
            try { workers.execute(() -> upgrade(target, disk, fallback, request)); }
            catch (RejectedExecutionException ignored) { }
        }
    }

    private void upgrade(Target target, File disk, Bitmap fallback, HttpRequests request) {
        if (request.isCancelled()) return;
        try {
            String source = new CatalogRepository().resolvePoster(target.page, request);
            byte[] data = download(source, request);
            Bitmap original = decode(data, target.width);
            if (original != null && (fallback == null || original.getWidth() > fallback.getWidth()) && !request.isCancelled()) {
                publish(target, original, request);
                writeCache(disk, data);
            }
        } catch (IOException ignored) { }
        finally { if (!request.isCancelled()) target.originalChecked = true; }
    }

    static boolean needsOriginal(Bitmap image, int width) {
        return image == null || image.getWidth() < width;
    }

    private void publish(Target target, Bitmap image, HttpRequests request) {
        if (request.isCancelled()) return;
        CACHE.put(target.memoryKey, image);
        main.post(() -> {
            if (!request.isCancelled() && target.view.getTag() == target) target.view.setImageBitmap(image);
        });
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

    private Bitmap readCache(File file, int width) {
        if (!file.isFile() || System.currentTimeMillis() - file.lastModified() > MAX_AGE || file.length() > MAX_IMAGE) return null;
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
