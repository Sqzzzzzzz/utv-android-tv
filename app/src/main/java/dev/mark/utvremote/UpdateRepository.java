package dev.mark.utvremote;

import org.json.JSONObject;
import java.io.*;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.ResponseBody;

/** HTTPS release manifest and bounded downloads; package/signature checks happen before install. */
class UpdateRepository {
    static final String DEFAULT_SOURCE = "https://raw.githubusercontent.com/Sqzzzzzzz/utv-android-tv-updates/main/release.json";
    static String source(android.content.SharedPreferences prefs) {
        String value = prefs.getString("updateSource", "").trim();
        return value.isEmpty() ? DEFAULT_SOURCE : value;
    }
    interface Progress { void onProgress(long bytes, long total); }
    static final int MAX_APK = 50 * 1024 * 1024;
    private volatile HttpRequests requests = new HttpRequests();

    private static final class Clients {
        static final OkHttpClient DOWNLOAD = HttpRequests.client(HttpRequests::https, 10, 20, 120);
        static final OkHttpClient CHECK = DOWNLOAD.newBuilder().callTimeout(15, TimeUnit.SECONDS).build();
    }
    static final class Release {
        final int code;
        final String name, url, sha256, notes;
        Release(int code, String name, String url, String sha256, String notes) {
            this.code = code; this.name = name; this.url = url; this.sha256 = sha256; this.notes = notes;
        }
    }
    static boolean https(String value) {
        try { return HttpRequests.https(URI.create(value)); }
        catch (IllegalArgumentException ignored) { return false; }
    }
    static Release parse(String text) throws IOException {
        try {
            JSONObject json = new JSONObject(text);
            Object version = json.get("versionCode");
            if (!(version instanceof Integer)) throw new IOException("Некорректный номер обновления.");
            int code = (Integer) version;
            String name = json.getString("versionName");
            String url = json.getString("apkUrl"), sha = json.getString("sha256").toLowerCase(Locale.ROOT);
            if (code <= 0 || name.trim().isEmpty() || name.length() > 80 || !https(url) || !sha.matches("[0-9a-f]{64}")) throw new IOException("Некорректные сведения об обновлении.");
            String notes = json.optString("notes");
            return new Release(code, name, url, sha, notes.substring(0, Math.min(3000, notes.length())));
        } catch (org.json.JSONException ex) { throw new IOException("Источник не выдал сведения об обновлении.", ex); }
    }
    private <T> T receive(OkHttpClient client, String url, HttpRequests.Reader<T> reader) throws IOException {
        if (!https(url)) throw new IOException("Источник обновления должен использовать HTTPS.");
        Request request = new Request.Builder().url(url).header("User-Agent", "UTV-update/0.6")
                .header("Cache-Control", "no-cache").build();
        return requests.execute(client, request, response -> {
            if (response.code() != 200 || response.body() == null)
                throw new IOException("Сервер обновлений недоступен (" + response.code() + ").");
            return reader.read(response);
        });
    }
    void cancel() {
        HttpRequests previous = requests;
        requests = new HttpRequests();
        previous.cancel();
    }
    Release check(String url) throws IOException {
        return receive(Clients.CHECK, url, response -> {
            try (InputStream input = response.body().byteStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                copy(input, out, 65536);
                return parse(out.toString(StandardCharsets.UTF_8.name()));
            }
        });
    }
    void download(Release release, File target) throws Exception { download(release, target, null); }
    void download(Release release, File target, Progress progress) throws Exception {
        boolean verified = false;
        try {
            receive(Clients.DOWNLOAD, release.url, response -> {
                ResponseBody body = response.body();
                long length = body.contentLength();
                if (length > MAX_APK) throw new IOException("Файл превышает допустимый размер.");
                try (InputStream in = body.byteStream(); OutputStream out = new FileOutputStream(target)) {
                    copy(in, out, MAX_APK, length, progress);
                }
                return null;
            });
            if (!digest(target).equals(release.sha256)) throw new IOException("Файл обновления повреждён. Загрузи его повторно.");
            verified = true;
        } finally { if (!verified) target.delete(); }
    }
    static void copy(InputStream in, OutputStream out, long limit) throws IOException {
        copy(in, out, limit, -1, null);
    }
    static void copy(InputStream in, OutputStream out, long limit, long expected, Progress progress) throws IOException {
        byte[] buffer = new byte[16384]; long total = 0, last = android.os.SystemClock.elapsedRealtime(); int length;
        if (progress != null) progress.onProgress(0, expected);
        while ((length = in.read(buffer)) != -1) {
            if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Загрузка отменена.");
            total += length; if (total > limit) throw new IOException("Файл превышает допустимый размер.");
            out.write(buffer, 0, length);
            long now = android.os.SystemClock.elapsedRealtime();
            if (progress != null && now - last >= 150) { progress.onProgress(total, expected); last = now; }
        }
        if (total == 0) throw new IOException("Получен пустой файл.");
        if (expected >= 0 && total != expected) throw new IOException("Загрузка не завершена. Повтори попытку.");
        if (progress != null) progress.onProgress(total, expected);
    }
    static String digest(File file) throws Exception {
        MessageDigest hash = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] bytes = new byte[16384]; int length;
            while ((length = in.read(bytes)) != -1) hash.update(bytes, 0, length);
        }
        StringBuilder result = new StringBuilder(); for (byte b : hash.digest()) result.append(String.format(Locale.ROOT, "%02x", b));
        return result.toString();
    }
}
