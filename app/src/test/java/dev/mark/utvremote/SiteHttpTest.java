package dev.mark.utvremote;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.jsoup.HttpStatusException;
import org.jsoup.nodes.Document;
import org.junit.Test;

import static org.junit.Assert.*;

public final class SiteHttpTest {
    private static final URI BASE = URI.create(Show.MAMA.url());
    private static final byte[] HTML = "<html><meta charset='utf-8'><a href='episodes/1/'>1 сезон 1 серия</a></html>"
            .getBytes(StandardCharsets.UTF_8);

    private static final class Server {
        final List<Request> requests = new ArrayList<>();
        final OkHttpClient client;

        Server(Reply... replies) {
            client = HttpRequests.client(SiteHttp::allowed, 1, 1, 3).newBuilder()
                    .addInterceptor(chain -> {
                        int index = requests.size();
                        requests.add(chain.request());
                        if (index >= replies.length) throw new AssertionError("Unexpected request " + chain.request().url());
                        return replies[index].respond(chain.request());
                    }).build();
        }

        Document fetch(String retryStage) throws IOException {
            return SiteHttp.fetch(BASE, new HttpRequests(), retryStage, client);
        }
    }

    private interface Reply { Response respond(Request request) throws IOException; }

    private static Reply response(int code, String location, String encoding, byte[] body) {
        return request -> {
            Response.Builder response = new Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                    .code(code).message("Fixture").body(ResponseBody.create(null, body));
            if (location != null) response.header("Location", location);
            if (encoding != null) response.header("Content-Encoding", encoding);
            return response.build();
        };
    }

    private static Reply html() { return response(200, null, null, HTML); }

    private static byte[] gzip(byte[] body) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bytes)) { gzip.write(body); }
        return bytes.toByteArray();
    }

    @Test public void browserHeadersAndUtf8ArePreserved() throws Exception {
        Server server = new Server(html());
        Document page = server.fetch(null);
        assertEquals("1 сезон 1 серия", page.selectFirst("a").text());
        assertEquals(BASE + "episodes/1/", page.selectFirst("a").absUrl("href"));
        assertEquals(SiteHttp.USER_AGENT, server.requests.get(0).header("User-Agent"));
        assertEquals("gzip", server.requests.get(0).header("Accept-Encoding"));
    }

    @Test public void gzipResponsesAreDecodedBeforeParsing() throws Exception {
        Server server = new Server(response(200, null, "gzip", gzip(HTML)));
        assertTrue(server.fetch(null).text().contains("1 сезон"));
    }

    @Test public void resolvesRelativeLinksAgainstTheFinalRedirectUrl() throws Exception {
        Server server = new Server(response(302, "/shows/mama-v-16/new/", null, HTML), html());
        Document page = server.fetch(null);
        assertEquals(BASE + "new/episodes/1/", page.selectFirst("a").absUrl("href"));
        assertEquals(BASE + "new/", server.requests.get(1).url().toString());
    }

    @Test public void fetchesSavedEpisodeLinksWithFragmentsWithoutChangingTheirQuery() throws Exception {
        Server server = new Server(html());
        String address = BASE + "episodes/1/?ref=old%23link";
        SiteHttp.fetch(URI.create(address + "#player"), new HttpRequests(), null, server.client);
        assertEquals(address, server.requests.get(0).url().toString());
    }

    @Test public void rejectsUntrustedRedirectsBeforeContactingThem() throws Exception {
        for (String url : Arrays.asList("http://www.u-tv.ru/shows/mama-v-16/", "https://other.example/page",
                "https://user@media.u-tv.ru/videos/1", "https://media.u-tv.ru:444/videos/1",
                "https://media.u-tv.ru/other/1", "https://cdn.media1.ru/videos/a/%2e%2e/%2e%2e/other")) {
            Server server = new Server(response(302, url, null, HTML));
            assertThrows(IOException.class, () -> server.fetch(null));
            assertEquals(1, server.requests.size());
        }
    }

    @Test public void acceptsTheOfficialEdgePlayerRedirect() throws Exception {
        Server server = new Server(response(307, "https://media.u-tv.ru/videos/1", null, HTML), html());
        assertTrue(server.fetch(null).text().contains("серия"));
        assertEquals("media.u-tv.ru", server.requests.get(1).url().host());
    }

    @Test public void redirectLoopsAreBounded() {
        Reply[] loop = new Reply[6];
        Arrays.fill(loop, response(302, "?again=1", null, HTML));
        Server server = new Server(loop);
        assertThrows(IOException.class, () -> server.fetch(null));
        assertEquals(6, server.requests.size());
    }

    @Test public void decompressedSizeIsBounded() throws Exception {
        Server server = new Server(response(200, null, "gzip", gzip(new byte[3 * 1024 * 1024 + 1])));
        assertThrows(SiteHttp.ResponseTooLargeException.class, () -> server.fetch(null));
    }

    @Test public void catalogRetriesTransientGatewayErrors() throws Exception {
        Server server = new Server(response(503, null, null, HTML), html());
        assertTrue(server.fetch("Каталог").text().contains("серия"));
        assertEquals(2, server.requests.size());
    }

    @Test public void playbackPageRetriesOneTimeout() throws Exception {
        Server server = new Server(request -> { throw new SocketTimeoutException("Timed out"); }, html());
        assertTrue(server.fetch("Страница выпуска").text().contains("серия"));
        assertEquals(2, server.requests.size());
    }

    @Test public void playbackPageStopsAfterTwoTimeoutsAndReportsStage() {
        SocketTimeoutException second = new SocketTimeoutException("Still timed out");
        Server server = new Server(request -> { throw new SocketTimeoutException("Timed out"); }, request -> { throw second; });
        IOException error = assertThrows(IOException.class, () -> server.fetch("Страница видеоплеера"));
        assertTrue(error.getMessage().contains("Страница видеоплеера"));
        assertSame(second, error.getCause());
        assertEquals(2, server.requests.size());
    }

    @Test public void preservesHttpStatusWithoutRetryingRejection() {
        Server server = new Server(response(403, null, null, HTML));
        HttpStatusException error = assertThrows(HttpStatusException.class, () -> server.fetch("Страница выпуска"));
        assertEquals(403, error.getStatusCode());
        assertEquals(1, server.requests.size());
    }

    @Test public void cancelledRequestsCannotStartOrRetry() {
        Server server = new Server(html());
        HttpRequests requests = new HttpRequests();
        requests.cancel();
        assertThrows(java.io.InterruptedIOException.class, () -> SiteHttp.fetch(BASE, requests, "Каталог", server.client));
        assertTrue(server.requests.isEmpty());
    }
}
