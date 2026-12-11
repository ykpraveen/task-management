package com.example.tasks.attachments;

import java.io.IOException;
import java.io.InputStream;

/**
 * The private attachment bucket. Deliberately has no method that produces a URL: every byte a
 * user receives is streamed through the task API after a fresh authorization check (FR-027).
 */
public interface ObjectStorage {

    /** Streams {@code content} to {@code objectKey}. A failing source may leave a partial object behind. */
    void put(String objectKey, InputStream content) throws IOException;

    /** Opens {@code length} bytes from {@code offset}; the caller closes the stream. */
    InputStream open(String objectKey, long offset, long length) throws IOException;

    /** Deletes an object; a missing object is not an error. */
    void delete(String objectKey) throws IOException;
}
