package dev.mark.utvremote;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.URI;
import java.net.SocketTimeoutException;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

/** Cancels the sockets owned by one load, even while a worker is waiting for a response. */
final class HttpRequests {
    private final Set<Call> calls = new HashSet<>();
    private boolean cancelled;

    interface Reader<T> { T read(Response response) throws IOException; }

    synchronized Call track(OkHttpClient client, Request request) {
        Call call = client.newCall(request);
        if (cancelled) call.cancel();
        else calls.add(call);
        return call;
    }

    synchronized void finished(Call call) { calls.remove(call); }

    private static final class UntrackOnClose extends okhttp3.EventListener {
        private final HttpRequests requests;
        UntrackOnClose(HttpRequests requests) { this.requests = requests; }
        @Override public void callEnd(Call call) { requests.finished(call); }
        @Override public void callFailed(Call call, IOException error) { requests.finished(call); }
    }

    OkHttpClient trackUntilClosed(OkHttpClient client) {
        return client.newBuilder().eventListener(new UntrackOnClose(this)).build();
    }

    <T> T execute(OkHttpClient client, Request request, Reader<T> reader) throws IOException {
        if (Thread.currentThread().isInterrupted()) throw new InterruptedIOException("Загрузка отменена.");
        Call call = track(client, request);
        if (call.isCanceled()) throw new InterruptedIOException("Загрузка отменена.");
        try (Response response = call.execute()) {
            return reader.read(response);
        } catch (InterruptedIOException error) {
            if (!(error instanceof SocketTimeoutException) && !isCancelled()
                    && "timeout".equals(error.getMessage())) {
                SocketTimeoutException timeout = new SocketTimeoutException("Превышено время загрузки.");
                timeout.initCause(error);
                throw timeout;
            }
            throw error;
        } finally {
            finished(call);
        }
    }

    void cancel() {
        Call[] pending;
        synchronized (this) {
            cancelled = true;
            pending = calls.toArray(new Call[0]);
            calls.clear();
        }
        for (Call call : pending) call.cancel();
    }

    synchronized boolean isCancelled() { return cancelled; }

    private static final class SharedClient {
        private static final OkHttpClient INSTANCE = new OkHttpClient.Builder()
                .followRedirects(false).followSslRedirects(false).build();
    }

    static OkHttpClient client(Predicate<URI> allowed, int connectSeconds, int readSeconds, int totalSeconds) {
        return SharedClient.INSTANCE.newBuilder().connectTimeout(connectSeconds, TimeUnit.SECONDS)
                .readTimeout(readSeconds, TimeUnit.SECONDS).callTimeout(totalSeconds, TimeUnit.SECONDS)
                .addInterceptor(redirects(allowed)).build();
    }

    static boolean https(URI url) {
        return "https".equals(url.getScheme()) && url.getHost() != null && url.getUserInfo() == null
                && (url.getPort() == -1 || url.getPort() == 443) && url.getFragment() == null;
    }

    static boolean under(URI url, String prefix) {
        String path = url.getPath();
        if (path == null || !path.startsWith(prefix) || path.indexOf('\\') >= 0) return false;
        for (String segment : path.split("/")) {
            if (segment.equals(".") || segment.equals("..")) return false;
        }
        return true;
    }

    static Interceptor redirects(Predicate<URI> allowed) {
        return chain -> {
            Request request = chain.request();
            for (int hop = 0; hop < 6; hop++) {
                if (!allowed.test(request.url().uri())) throw new RejectedUrlException();
                Response response = chain.proceed(request);
                int code = response.code();
                if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308) return response;
                String location = response.header("Location");
                response.close();
                if (location != null && location.indexOf('\\') >= 0) throw new RejectedUrlException();
                HttpUrl target = location == null ? null : request.url().resolve(location);
                if (target == null) throw new IOException("Сервер вернул перенаправление без адреса.");
                request = request.newBuilder().url(target).build();
            }
            throw new IOException("Сервер вернул слишком много перенаправлений.");
        };
    }

    static final class RejectedUrlException extends IOException {
        RejectedUrlException() { super("Неподдерживаемый адрес загрузки."); }
    }
}
