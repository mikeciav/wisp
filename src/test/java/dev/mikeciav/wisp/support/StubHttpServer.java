package dev.mikeciav.wisp.support;

import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Tiny HTTP stub: queue canned responses per method and path (served in order; an exhausted
 * queue gives 404), and record every request. A response body may contain {{authorization}}, which
 * is replaced with the request's own Authorization header (to prove callers never echo it).
 */
public class StubHttpServer implements AutoCloseable {

    public record Recorded(String method, String path, String rawQuery, Map<String, String> headers, String body) {
        public String header(String name) {
            return headers.get(name.toLowerCase());
        }
    }

    private record Canned(int status, String body, Map<String, String> headers) {}

    private final HttpServer server;
    private final Map<String, Deque<Canned>> queues = new HashMap<>();
    private final List<Recorded> requests = Collections.synchronizedList(new ArrayList<>());

    public StubHttpServer() {
        try {
            server = HttpServer.create(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        server.createContext("/", ex -> {
            String body = new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            Map<String, String> headers = new HashMap<>();
            ex.getRequestHeaders().forEach((k, v) -> headers.put(k.toLowerCase(), String.join(",", v)));
            String method = ex.getRequestMethod();
            String path = ex.getRequestURI().getRawPath();
            requests.add(new Recorded(method, path, ex.getRequestURI().getRawQuery(), headers, body));
            Canned c;
            synchronized (queues) {
                Deque<Canned> q = queues.get(method + " " + path);
                c = q == null ? null : q.poll();
            }
            if (c == null) {
                c = new Canned(404, "{\"message\":\"no stub\"}", Map.of());
            }
            String text = c.body().replace("{{authorization}}", headers.getOrDefault("authorization", ""));
            byte[] out = text.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().add("Content-Type", "application/json");
            c.headers().forEach((k, v) -> ex.getResponseHeaders().add(k, v));
            ex.sendResponseHeaders(c.status(), out.length == 0 ? -1 : out.length);
            if (out.length > 0) {
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(out);
                }
            }
            ex.close();
        });
        server.start();
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Queue a response; repeated calls for the same method and path are served in order. */
    public StubHttpServer queue(String method, String path, int status, String jsonBody, Map<String, String> headers) {
        synchronized (queues) {
            queues.computeIfAbsent(method + " " + path, k -> new ArrayDeque<>())
                    .add(new Canned(status, jsonBody, headers));
        }
        return this;
    }

    public StubHttpServer queue(String method, String path, int status, String jsonBody) {
        return queue(method, path, status, jsonBody, Map.of());
    }

    public List<Recorded> requests() {
        synchronized (requests) {
            return new ArrayList<>(requests);
        }
    }

    public Recorded lastRequest() {
        List<Recorded> r = requests();
        return r.get(r.size() - 1);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
