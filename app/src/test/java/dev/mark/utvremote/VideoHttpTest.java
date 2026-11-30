package dev.mark.utvremote;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okio.Buffer;
import okio.BufferedSource;
import org.junit.Test;

import static org.junit.Assert.*;

public final class VideoHttpTest {
    private static final String PLAYLIST = "https://cdn.media1.ru/videos/1/master.m3u8";

    @Test public void childResourceRedirectIsCheckedBeforeAnyRequestToTheNewHost() throws Exception {
        int[] requests = {0};
        OkHttpClient client = HttpRequests.client(CatalogRepository::isMediaUri, 1, 1, 2).newBuilder().addInterceptor(chain -> {
            requests[0]++;
            return response(chain.request(), 302, ResponseBody.create(null, new byte[0]))
                    .newBuilder().header("Location", "https://other.example/video.ts").build();
        }).build();
        Request request = new Request.Builder().url("https://cdn.media1.ru/videos/1/segment.ts").build();
        assertThrows(HttpRequests.RejectedUrlException.class, () -> client.newCall(request).execute());
        assertEquals(1, requests[0]);
    }

    @Test public void largePlaylistIsRejectedWithOrWithoutContentLength() throws Exception {
        byte[] bytes = new byte[2 * 1024 * 1024 + 1];
        Request request = new Request.Builder().url(PLAYLIST).build();
        OkHttpClient known = server(200, ResponseBody.create(null, bytes));
        assertThrows(SiteHttp.ResponseTooLargeException.class, () -> known.newCall(request).execute());
        OkHttpClient unknown = server(200, new ResponseBody() {
            private final Buffer buffer = new Buffer().write(bytes);
            @Override public MediaType contentType() { return null; }
            @Override public long contentLength() { return -1; }
            @Override public BufferedSource source() { return buffer; }
        });
        try (Response response = unknown.newCall(request).execute()) {
            assertThrows(SiteHttp.ResponseTooLargeException.class, () -> response.body().bytes());
        }
    }

    @Test public void errorResponseKeepsItsStatusButBoundsDiagnosticBytes() throws Exception {
        Request request = new Request.Builder().url(PLAYLIST).build();
        try (Response response = server(503, ResponseBody.create(null, new byte[100_000])).newCall(request).execute()) {
            assertEquals(503, response.code());
            assertEquals(65536, response.body().bytes().length);
        }
    }

    @Test public void cancellingPlayerScopeInterruptsReadingAnOpenResponse() throws Exception {
        ExecutorService threads = Executors.newFixedThreadPool(2);
        HttpRequests scope = new HttpRequests();
        try (ServerSocket server = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            CountDownLatch headersRead = new CountDownLatch(1);
            Future<?> peer = threads.submit(() -> {
                try (Socket socket = server.accept()) {
                    socket.setSoTimeout(5000);
                    InputStream input = socket.getInputStream();
                    int matched = 0, next;
                    byte[] end = {'\r', '\n', '\r', '\n'};
                    while (matched < end.length && (next = input.read()) != -1)
                        matched = next == end[matched] ? matched + 1 : 0;
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 100\r\n\r\nx".getBytes(StandardCharsets.US_ASCII));
                    socket.getOutputStream().flush();
                    input.read();
                } catch (IOException ignored) { }
            });
            OkHttpClient client = scope.trackUntilClosed(new OkHttpClient.Builder().readTimeout(10, TimeUnit.SECONDS).build());
            HttpUrl url = HttpUrl.get("http://127.0.0.1:" + server.getLocalPort() + "/segment");
            Call call = scope.track(client, new Request.Builder().url(url).build());
            Future<Boolean> read = threads.submit(() -> {
                try (Response response = call.execute()) {
                    InputStream stream = response.body().byteStream();
                    if (stream.read() != 'x') return false;
                    headersRead.countDown();
                    stream.read();
                    return false;
                } catch (IOException stopped) { return true; }
            });
            assertTrue(headersRead.await(3, TimeUnit.SECONDS));
            scope.cancel();
            assertTrue(read.get(2, TimeUnit.SECONDS));
            peer.get(2, TimeUnit.SECONDS);
        } finally {
            scope.cancel();
            threads.shutdownNow();
        }
    }

    private static OkHttpClient server(int status, ResponseBody body) {
        return new OkHttpClient.Builder().addInterceptor(VideoHttp::limitResponse)
                .addInterceptor(chain -> response(chain.request(), status, body)).build();
    }

    private static Response response(Request request, int status, ResponseBody body) {
        return new Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
                .message("Fixture").body(body).build();
    }
}
