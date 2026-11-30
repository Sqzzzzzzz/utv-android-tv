package dev.mark.utvremote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.zip.GZIPInputStream;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import org.jsoup.HttpStatusException;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;

/** Fetch bounded HTML with the platform trust store; jsoup only parses the response. */
final class SiteHttp {
    private static final int MAX_HTML = 3 * 1024 * 1024;
    static final String USER_AGENT = "Mozilla/5.0 (Linux; Android 10; Android TV) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36";

    private static final class Client {
        static final OkHttpClient INSTANCE = HttpRequests.client(SiteHttp::allowed, 8, 10, 14);
    }

    static boolean allowed(URI url) {
        return HttpRequests.https(url) && ("www.u-tv.ru".equals(url.getHost()) || "u-tv.ru".equals(url.getHost())
                || CatalogRepository.isMediaUri(url));
    }

    static Document fetch(String address, HttpRequests requests, String retryStage) throws IOException {
        URI url;
        try { url = URI.create(address); }
        catch (IllegalArgumentException error) { throw new HttpRequests.RejectedUrlException(); }
        return fetch(url, requests, retryStage, Client.INSTANCE);
    }

    static Document fetch(URI url, HttpRequests requests, String retryStage, OkHttpClient client) throws IOException {
        // Cached episode URLs may contain a fragment in their history key. HTTP only needs the page address.
        if (url.getRawFragment() != null) {
            String address = url.toString();
            url = URI.create(address.substring(0, address.indexOf('#')));
        }
        if (!allowed(url)) throw new HttpRequests.RejectedUrlException();
        Request request = new Request.Builder().url(url.toString())
                .header("User-Agent", USER_AGENT).header("Cache-Control", "no-cache")
                .header("Accept", "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "ru-RU,ru;q=0.9,en;q=0.5")
                .header("Accept-Encoding", "gzip").header("Referer", "https://www.u-tv.ru/").build();
        try {
            return fetch(request, requests, client);
        } catch (IOException first) {
            if (retryStage == null || requests.isCancelled() || !isTransient(first)) throw first;
            try {
                return fetch(request, requests, client);
            } catch (IOException second) {
                throw new IOException(retryStage + ": повторный запрос не удался.", second);
            }
        }
    }

    private static Document fetch(Request request, HttpRequests requests, OkHttpClient client) throws IOException {
        return requests.execute(client, request, response -> {
            if (response.code() != 200) {
                throw new HttpStatusException("Сервер вернул HTTP " + response.code(), response.code(), response.request().url().toString());
            }
            if (response.body() == null) throw new IOException("Сайт вернул пустой ответ.");
            try (InputStream raw = response.body().byteStream();
                 InputStream input = "gzip".equalsIgnoreCase(response.header("Content-Encoding")) ? new GZIPInputStream(raw) : raw;
                 ByteArrayOutputStream body = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[16384];
                int length;
                while ((length = input.read(buffer)) != -1) {
                    if (requests.isCancelled() || Thread.currentThread().isInterrupted())
                        throw new InterruptedIOException("Загрузка отменена.");
                    if (body.size() + length > MAX_HTML) throw new ResponseTooLargeException();
                    body.write(buffer, 0, length);
                }
                return Jsoup.parse(new java.io.ByteArrayInputStream(body.toByteArray()), null, response.request().url().toString());
            }
        });
    }

    private static boolean isTransient(IOException error) {
        if (error instanceof SocketTimeoutException || error instanceof ConnectException || error instanceof UnknownHostException) return true;
        if (error instanceof HttpStatusException) {
            int code = ((HttpStatusException) error).getStatusCode();
            return code == 502 || code == 503 || code == 504;
        }
        return false;
    }

    static final class ResponseTooLargeException extends IOException {
        ResponseTooLargeException() { super("Ответ сайта превышает допустимый размер."); }
    }
}
