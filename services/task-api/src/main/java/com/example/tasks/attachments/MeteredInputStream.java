package com.example.tasks.attachments;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Counts and hashes every byte read from a source and stops one byte past {@code limit}, so an
 * oversized upload is never read further than that. Remembers whether a failure came from the
 * source (a dropped client or storage connection) or from the limit, and can keep the last
 * bytes read for trailer checks such as a ZIP end-of-central-directory record.
 */
final class MeteredInputStream extends FilterInputStream {

    private final long limit;
    private final MessageDigest sha256;
    private final byte[] tail;
    private int tailLength;
    private int tailStart;
    private long count;
    private boolean exceeded;
    private IOException sourceFailure;

    MeteredInputStream(InputStream source, long limit) {
        this(source, limit, 0);
    }

    MeteredInputStream(InputStream source, long limit, int tailCapacity) {
        super(source);
        this.limit = limit;
        this.tail = new byte[tailCapacity];
        try {
            this.sha256 = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    @Override
    public int read() throws IOException {
        byte[] one = new byte[1];
        int n;
        do {
            n = read(one, 0, 1);
        } while (n == 0);
        return n == -1 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(byte[] buffer, int offset, int length) throws IOException {
        if (exceeded) {
            throw new LimitExceededException();
        }
        if (length == 0) {
            return 0;
        }
        int allowed = (int) Math.min(length, limit + 1 - count);
        int n;
        try {
            n = in.read(buffer, offset, allowed);
        } catch (IOException e) {
            sourceFailure = e;
            throw e;
        }
        if (n > 0) {
            count += n;
            sha256.update(buffer, offset, n);
            keepTail(buffer, offset, n);
            if (count > limit) {
                exceeded = true;
                throw new LimitExceededException();
            }
        }
        return n;
    }

    @Override
    public long skip(long n) throws IOException {
        // Skipped bytes must still be counted and hashed.
        byte[] scratch = new byte[(int) Math.min(8192, Math.max(n, 1))];
        long skipped = 0;
        while (skipped < n) {
            int read = read(scratch, 0, (int) Math.min(scratch.length, n - skipped));
            if (read == -1) {
                break;
            }
            skipped += read;
        }
        return skipped;
    }

    @Override
    public boolean markSupported() {
        return false;
    }

    @Override
    public synchronized void mark(int readlimit) {
        // Not supported: every byte is read exactly once.
    }

    @Override
    public synchronized void reset() throws IOException {
        throw new IOException("mark/reset not supported");
    }

    /** Reads the rest of the source. */
    void drain() throws IOException {
        byte[] buffer = new byte[8192];
        while (read(buffer, 0, buffer.length) != -1) {
            // counted and hashed by read
        }
    }

    long count() {
        return count;
    }

    boolean exceeded() {
        return exceeded;
    }

    /** The source's own failure, or null when reading failed for another reason or not at all. */
    IOException sourceFailure() {
        return sourceFailure;
    }

    /** {@code sha256:<64 hex>} over every byte read so far. */
    String checksum() {
        try {
            MessageDigest copy = (MessageDigest) sha256.clone();
            return "sha256:" + HexFormat.of().formatHex(copy.digest());
        } catch (CloneNotSupportedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The last bytes read, oldest first, up to the tail capacity. */
    byte[] tail() {
        byte[] out = new byte[tailLength];
        for (int i = 0; i < tailLength; i++) {
            out[i] = tail[(tailStart + i) % tail.length];
        }
        return out;
    }

    private void keepTail(byte[] buffer, int offset, int n) {
        if (tail.length == 0) {
            return;
        }
        int from = n > tail.length ? offset + n - tail.length : offset;
        for (int i = from; i < offset + n; i++) {
            if (tailLength < tail.length) {
                tail[(tailStart + tailLength) % tail.length] = buffer[i];
                tailLength++;
            } else {
                tail[tailStart] = buffer[i];
                tailStart = (tailStart + 1) % tail.length;
            }
        }
    }

    /** Thrown once the source has more than {@code limit} bytes. */
    static final class LimitExceededException extends IOException {
        LimitExceededException() {
            super("size limit exceeded");
        }
    }
}
