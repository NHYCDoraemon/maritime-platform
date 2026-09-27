package com.maritime.platform.common.web.filter;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;

/**
 * Read-once request wrapper that tees the input stream into a byte cache
 * capped at a fixed size.
 *
 * <p>Unlike Spring's {@code ContentCachingRequestWrapper}, caching stops at
 * the cap: oversized bodies (file uploads, large payloads) stream through
 * without being held in memory, and only the first bytes are retained for
 * diagnostics.
 */
final class CappedCachingRequestWrapper extends HttpServletRequestWrapper {

    private final int cap;
    private final ByteArrayOutputStream cache = new ByteArrayOutputStream();
    private long totalBytes;
    private CachingServletInputStream cachedStream;

    CappedCachingRequestWrapper(HttpServletRequest request, int cap) {
        super(request);
        this.cap = cap;
    }

    /** Total bytes passed through the stream (may exceed the cache cap). */
    long totalBytes() {
        return totalBytes;
    }

    @Override
    public ServletInputStream getInputStream() throws IOException {
        if (cachedStream == null) {
            cachedStream = new CachingServletInputStream(
                    ((HttpServletRequest) getRequest()).getInputStream(), cache, cap);
        }
        return cachedStream;
    }

    @Override
    public BufferedReader getReader() throws IOException {
        String enc = getCharacterEncoding();
        Charset charset = enc != null ? Charset.forName(enc) : StandardCharsets.UTF_8;
        return new BufferedReader(new InputStreamReader(getInputStream(), charset));
    }

    byte[] cachedContent() {
        return cache.toByteArray();
    }

    /**
     * ServletInputStream that forwards every read to the origin stream and,
     * while the cache is under the cap, mirrors bytes into the cache. Also
     * counts the total bytes passed through.
     */
    final class CachingServletInputStream extends ServletInputStream {

        private final InputStream origin;
        private final ByteArrayOutputStream cache;
        private final int cap;

        CachingServletInputStream(InputStream origin, ByteArrayOutputStream cache, int cap) {
            this.origin = origin;
            this.cache = cache;
            this.cap = cap;
        }

        @Override
        public int read() throws IOException {
            int b = origin.read();
            if (b >= 0) {
                totalBytes++;
                if (cache.size() < cap) {
                    cache.write(b);
                }
            }
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            int n = origin.read(b, off, len);
            if (n > 0) {
                totalBytes += n;
                int remaining = cap - cache.size();
                if (remaining > 0) {
                    cache.write(b, off, Math.min(n, remaining));
                }
            }
            return n;
        }

        @Override
        public boolean isFinished() {
            try {
                return origin.available() == 0;
            } catch (IOException e) {
                return false;
            }
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void setReadListener(ReadListener readListener) {
            throw new UnsupportedOperationException("Async reads are not supported");
        }
    }
}
