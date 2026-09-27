package com.maritime.platform.common.web.filter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpServletResponseWrapper;

/**
 * Response wrapper that tees the output stream into a byte cache capped at a
 * fixed size, while writing the real response live (no full buffering, no
 * copy-back step).
 *
 * <p>Streamed/large responses (file downloads, gzip) pass through untouched;
 * only the first bytes are retained for diagnostics.
 */
final class CappedCachingResponseWrapper extends HttpServletResponseWrapper {

    private final int cap;
    private final ByteArrayOutputStream cache = new ByteArrayOutputStream();
    private long totalBytes;
    private CachingServletOutputStream out;
    private PrintWriter writer;

    CappedCachingResponseWrapper(HttpServletResponse response, int cap) {
        super(response);
        this.cap = cap;
    }

    /** Total bytes passed through the stream (may exceed the cache cap). */
    long totalBytes() {
        return totalBytes;
    }

    @Override
    public ServletOutputStream getOutputStream() throws IOException {
        if (out == null) {
            out = new CachingServletOutputStream(
                    ((HttpServletResponse) getResponse()).getOutputStream(), cache, cap);
        }
        return out;
    }

    @Override
    public PrintWriter getWriter() {
        if (writer == null) {
            String enc = getCharacterEncoding();
            Charset charset = enc != null ? Charset.forName(enc) : StandardCharsets.UTF_8;
            try {
                writer = new PrintWriter(new java.io.OutputStreamWriter(getOutputStream(), charset));
            } catch (IOException e) {
                throw new IllegalStateException("Failed to create response writer", e);
            }
        }
        return writer;
    }

    /** Flushes the writer/tee so that everything written so far is cached. */
    void flushBeforeCapture() {
        if (writer != null) {
            writer.flush();
        }
        if (out != null) {
            try {
                out.flush();
            } catch (IOException ignored) {
                // capture best-effort; the live response stream already has the bytes
            }
        }
    }

    byte[] cachedContent() {
        return cache.toByteArray();
    }

    /**
     * ServletOutputStream that forwards every write to the real output and,
     * while the cache is under the cap, mirrors bytes into the cache. Also
     * counts the total bytes passed through.
     */
    final class CachingServletOutputStream extends ServletOutputStream {

        private final ServletOutputStream origin;
        private final ByteArrayOutputStream cache;
        private final int cap;

        CachingServletOutputStream(ServletOutputStream origin, ByteArrayOutputStream cache, int cap) {
            this.origin = origin;
            this.cache = cache;
            this.cap = cap;
        }

        @Override
        public void write(int b) throws IOException {
            origin.write(b);
            totalBytes++;
            if (cache.size() < cap) {
                cache.write(b);
            }
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            origin.write(b, off, len);
            totalBytes += len;
            int remaining = cap - cache.size();
            if (remaining > 0) {
                cache.write(b, off, Math.min(len, remaining));
            }
        }

        @Override
        public boolean isReady() {
            return origin.isReady();
        }

        @Override
        public void setWriteListener(WriteListener writeListener) {
            origin.setWriteListener(writeListener);
        }
    }
}
