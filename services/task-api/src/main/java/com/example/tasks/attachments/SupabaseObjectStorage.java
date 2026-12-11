package com.example.tasks.attachments;

import java.io.ByteArrayInputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * {@link ObjectStorage} on the private Supabase Storage bucket (Storage API v1). Uploads stream
 * with chunked encoding, downloads use authenticated Range requests, and deletes are idempotent.
 * Never creates signed or public URLs. Error bodies are not propagated, so storage details do not
 * reach logs or clients.
 */
@Component
public class SupabaseObjectStorage implements ObjectStorage {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration UPLOAD_TIMEOUT = Duration.ofMinutes(5);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final StorageProperties properties;
    private final HttpClient http;

    public SupabaseObjectStorage(StorageProperties properties) {
        this.properties = properties;
        this.http = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    @Override
    public void put(String objectKey, InputStream content) throws IOException {
        HttpRequest request = authorized(objectUri("object/", objectKey))
                .timeout(UPLOAD_TIMEOUT)
                .header("Content-Type", "application/octet-stream")
                .header("x-upsert", "false")
                .POST(HttpRequest.BodyPublishers.ofInputStream(() -> content))
                .build();
        HttpResponse<Void> response = send(request, HttpResponse.BodyHandlers.discarding());
        if (response.statusCode() / 100 != 2) {
            throw new IOException("storage upload failed with status " + response.statusCode());
        }
    }

    @Override
    public InputStream open(String objectKey, long offset, long length) throws IOException {
        if (length <= 0) {
            return new ByteArrayInputStream(new byte[0]);
        }
        HttpRequest request = authorized(objectUri("object/authenticated/", objectKey))
                .timeout(REQUEST_TIMEOUT)
                .header("Range", "bytes=" + offset + "-" + (offset + length - 1))
                .GET()
                .build();
        HttpResponse<InputStream> response = send(request, HttpResponse.BodyHandlers.ofInputStream());
        int status = response.statusCode();
        if (status == 200 || status == 206) {
            InputStream body = response.body();
            // A server that ignores Range answers 200 with the whole object.
            if (status == 200 && offset > 0) {
                body.skipNBytes(offset);
            }
            return new BoundedInputStream(body, length);
        }
        response.body().close();
        if (status == 404 || status == 400) {
            // Storage reports a missing object as 404, or as 400 with a not-found body.
            throw new FileNotFoundException("storage object not found");
        }
        throw new IOException("storage download failed with status " + status);
    }

    @Override
    public void delete(String objectKey) throws IOException {
        String body = "{\"prefixes\":[\"" + jsonEscape(objectKey) + "\"]}";
        HttpRequest request = authorized(URI.create(base() + "object/" + segment(properties.bucket())))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .method("DELETE", HttpRequest.BodyPublishers.ofString(body))
                .build();
        HttpResponse<Void> response = send(request, HttpResponse.BodyHandlers.discarding());
        // Deleting by prefix succeeds with an empty result when the object is already gone.
        if (response.statusCode() / 100 != 2 && response.statusCode() != 404) {
            throw new IOException("storage delete failed with status " + response.statusCode());
        }
    }

    private HttpRequest.Builder authorized(URI uri) throws IOException {
        String key = properties.secretKey();
        if (key == null || key.isBlank()) {
            throw new IOException("storage credentials are not configured");
        }
        return HttpRequest.newBuilder(uri).header("apikey", key).header("Authorization", "Bearer " + key);
    }

    private <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
        try {
            return http.send(request, handler);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("storage request interrupted", e);
        }
    }

    private URI objectUri(String prefix, String objectKey) {
        String path = Arrays.stream(objectKey.split("/")).map(SupabaseObjectStorage::segment)
                .collect(Collectors.joining("/"));
        return URI.create(base() + prefix + segment(properties.bucket()) + "/" + path);
    }

    private String base() {
        String url = properties.url();
        return url.endsWith("/") ? url : url + "/";
    }

    private static String segment(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String jsonEscape(String value) {
        StringBuilder out = new StringBuilder(value.length());
        for (char c : value.toCharArray()) {
            if (c == '"' || c == '\\') {
                out.append('\\').append(c);
            } else if (c < 0x20) {
                out.append(String.format("\\u%04x", (int) c));
            } else {
                out.append(c);
            }
        }
        return out.toString();
    }

    /** Ends after {@code remaining} bytes even if the server sends more. */
    private static final class BoundedInputStream extends java.io.FilterInputStream {
        private long remaining;

        BoundedInputStream(InputStream in, long remaining) {
            super(in);
            this.remaining = remaining;
        }

        @Override
        public int read() throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int b = in.read();
            if (b != -1) {
                remaining--;
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (remaining <= 0) {
                return -1;
            }
            int n = in.read(buffer, offset, (int) Math.min(length, remaining));
            if (n > 0) {
                remaining -= n;
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = in.skip(Math.min(n, remaining));
            remaining -= skipped;
            return skipped;
        }

        @Override
        public int available() throws IOException {
            return (int) Math.min(in.available(), remaining);
        }
    }
}
