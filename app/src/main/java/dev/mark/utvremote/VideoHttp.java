package dev.mark.utvremote;

import androidx.annotation.OptIn;
import androidx.media3.common.util.UnstableApi;
import androidx.media3.datasource.DataSource;
import androidx.media3.datasource.okhttp.OkHttpDataSource;
import java.io.IOException;
import java.util.Collections;
import java.util.Locale;
import okhttp3.Interceptor;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import okio.ForwardingSource;
import okio.Okio;

/** The same HTTPS allowlist applies to the master playlist, variants, keys and segments. */
@OptIn(markerClass = UnstableApi.class)
final class VideoHttp {
    private static final long MAX_PLAYLIST = 2 * 1024 * 1024;
    private static final long MAX_SEGMENT = 32L * 1024 * 1024;
    private static final long MAX_ERROR = 64 * 1024;

    private static final class Clients {
        static final OkHttpClient PLAYBACK = client(12, 15, 30);
        static final OkHttpClient PREVIEW = client(6, 6, 10);
    }

    private static OkHttpClient client(int connect, int read, int total) {
        return HttpRequests.client(CatalogRepository::isMediaUri, connect, read, total)
                .newBuilder().addInterceptor(VideoHttp::limitResponse).build();
    }

    static DataSource.Factory factory(String episode, boolean preview, HttpRequests requests) {
        OkHttpClient client = requests.trackUntilClosed(preview ? Clients.PREVIEW : Clients.PLAYBACK);
        return new OkHttpDataSource.Factory(request -> requests.track(client, request))
                .setUserAgent(SiteHttp.USER_AGENT)
                .setDefaultRequestProperties(Collections.singletonMap("Referer", episode));
    }

    static Response limitResponse(Interceptor.Chain chain) throws IOException {
        Response response = chain.proceed(chain.request());
        int code = response.code();
        ResponseBody body = response.body();
        if (body == null || code == 301 || code == 302 || code == 303 || code == 307 || code == 308) return response;
        if (!response.isSuccessful()) {
            try (Response original = response) {
                byte[] prefix = original.peekBody(MAX_ERROR).bytes();
                return original.newBuilder().body(ResponseBody.create(body.contentType(), prefix)).build();
            }
        }
        String path = response.request().url().encodedPath().toLowerCase(Locale.ROOT);
        MediaType type = body.contentType();
        boolean playlist = path.endsWith(".m3u8") || (type != null && type.subtype().contains("mpegurl"));
        long limit = playlist ? MAX_PLAYLIST : MAX_SEGMENT;
        if (body.contentLength() > limit) {
            response.close();
            throw new SiteHttp.ResponseTooLargeException();
        }
        BufferedSource bounded = Okio.buffer(new ForwardingSource(body.source()) {
            private long remaining = limit;
            @Override public long read(Buffer sink, long count) throws IOException {
                long read = super.read(sink, Math.min(count, remaining + 1));
                if (read > remaining) throw new SiteHttp.ResponseTooLargeException();
                if (read > 0) remaining -= read;
                return read;
            }
        });
        return response.newBuilder().body(new ResponseBody() {
            @Override public MediaType contentType() { return body.contentType(); }
            @Override public long contentLength() { return body.contentLength(); }
            @Override public BufferedSource source() { return bounded; }
        }).build();
    }
}
