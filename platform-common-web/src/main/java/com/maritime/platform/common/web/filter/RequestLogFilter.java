package com.maritime.platform.common.web.filter;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.lang.NonNull;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Servlet filter that logs every HTTP request with method, URI, status code,
 * and elapsed time in milliseconds.
 *
 * <p>Runs after {@link TraceIdFilter} so that the traceId is already in MDC.
 *
 * <h3>Request/response detail capture</h3>
 * Beyond the basic line, the filter captures diagnostic detail as MDC fields
 * (emitted by the LogstashEncoder JSON layout via {@code includeMdcKeyName}):
 *
 * <ul>
 *   <li>{@code requestQuery} — URL query string (also inlined into the log message);</li>
 *   <li>{@code requestBody} — request body for POST/PUT/PATCH, text content types only;</li>
 *   <li>{@code responseBody} — response body, only when the status is 400 or higher.</li>
 * </ul>
 *
 * Bodies are truncated to {@code maritime.web.request-log.body-max-length}
 * characters (default 2048). Binary bodies (multipart, octet-stream) and
 * compressed responses (gzip/br/deflate) are replaced by a short placeholder
 * so log volume and memory stay bounded. Capture is opt-out via
 * {@code maritime.web.request-log.capture-body} (disable it for services whose
 * request bodies contain secrets) and the whole filter via
 * {@code maritime.web.request-log.enabled}.
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RequestLogFilter extends OncePerRequestFilter {

    public static final String MDC_QUERY = "requestQuery";
    public static final String MDC_REQUEST_BODY = "requestBody";
    public static final String MDC_RESPONSE_BODY = "responseBody";

    public static final int DEFAULT_BODY_MAX_LENGTH = 2048;

    private static final Logger LOG = LoggerFactory.getLogger(RequestLogFilter.class);

    private final boolean enabled;
    private final boolean captureBody;
    private final int bodyMaxLength;

    /** Legacy constructor: capture enabled with defaults. */
    public RequestLogFilter() {
        this(true, true, DEFAULT_BODY_MAX_LENGTH);
    }

    public RequestLogFilter(boolean enabled, boolean captureBody, int bodyMaxLength) {
        this.enabled = enabled;
        this.captureBody = captureBody;
        this.bodyMaxLength = Math.max(0, bodyMaxLength);
    }

    @Override
    protected void doFilterInternal(@NonNull HttpServletRequest request,
                                    @NonNull HttpServletResponse response,
                                    @NonNull FilterChain filterChain)
            throws ServletException, IOException {
        long start = System.currentTimeMillis();
        CappedCachingRequestWrapper requestWrapper = null;
        CappedCachingResponseWrapper responseWrapper = null;
        try {
            if (enabled && captureBody && isBodyMethod(request.getMethod())) {
                requestWrapper = new CappedCachingRequestWrapper(request, bodyMaxLength);
            }
            if (enabled && captureBody) {
                responseWrapper = new CappedCachingResponseWrapper(response, bodyMaxLength);
            }
            HttpServletRequest effectiveRequest =
                    requestWrapper != null ? requestWrapper : request;
            HttpServletResponse effectiveResponse =
                    responseWrapper != null ? responseWrapper : response;
            filterChain.doFilter(effectiveRequest, effectiveResponse);
        } finally {
            long duration = System.currentTimeMillis() - start;
            // 日志里解码 percent-encoding (中文参数可读); 解码失败回退原文
            String query = decodeQuery(request.getQueryString());
            int status = response.getStatus();
            try {
                if (enabled) {
                    if (query != null && !query.isBlank()) {
                        MDC.put(MDC_QUERY, truncate(query));
                    }
                    if (captureBody && requestWrapper != null) {
                        byte[] cached = requestWrapper.cachedContent();
                        if (cached.length > 0) {
                            putBodyMdc(MDC_REQUEST_BODY, cached,
                                    request.getContentType(), null, requestWrapper.totalBytes());
                        }
                    }
                    if (captureBody && responseWrapper != null && status >= 400) {
                        responseWrapper.flushBeforeCapture();
                        byte[] cached = responseWrapper.cachedContent();
                        if (cached.length > 0) {
                            putBodyMdc(MDC_RESPONSE_BODY, cached,
                                    response.getContentType(),
                                    response.getHeader("Content-Encoding"),
                                    responseWrapper.totalBytes());
                        }
                    }
                }
                if (query != null && !query.isBlank() && enabled) {
                    LOG.info("{} {}?{} {} {}ms",
                            request.getMethod(), request.getRequestURI(),
                            query, status, duration);
                } else {
                    LOG.info("{} {} {} {}ms",
                            request.getMethod(), request.getRequestURI(), status, duration);
                }
            } finally {
                MDC.remove(MDC_QUERY);
                MDC.remove(MDC_REQUEST_BODY);
                MDC.remove(MDC_RESPONSE_BODY);
            }
        }
    }

    private static boolean isBodyMethod(String method) {
        return "POST".equalsIgnoreCase(method)
                || "PUT".equalsIgnoreCase(method)
                || "PATCH".equalsIgnoreCase(method);
    }

    /**
     * URL-decodes the query string per parameter so logs show human-readable
     * values (e.g. Chinese directory names) instead of percent-encoding.
     * Falls back to the raw string if any segment is not valid encoded form.
     */
    static String decodeQuery(String query) {
        if (query == null || query.isEmpty()) {
            return query;
        }
        try {
            StringBuilder sb = new StringBuilder(query.length());
            for (String pair : query.split("&")) {
                int eq = pair.indexOf('=');
                if (eq < 0) {
                    sb.append(urlDecode(pair));
                } else {
                    sb.append(urlDecode(pair.substring(0, eq)))
                            .append('=')
                            .append(urlDecode(pair.substring(eq + 1)));
                }
                sb.append('&');
            }
            sb.setLength(sb.length() - 1);
            return sb.toString();
        } catch (IllegalArgumentException e) {
            return query;
        }
    }

    private static String urlDecode(String value) {
        return java.net.URLDecoder.decode(value, java.nio.charset.StandardCharsets.UTF_8);
    }

    private void putBodyMdc(String key, byte[] content, String contentType,
                            String contentEncoding, long totalBytes) {
        if (content == null || content.length == 0) {
            return;
        }
        if (contentEncoding != null && !contentEncoding.isBlank()) {
            MDC.put(key, "<" + contentEncoding.trim().toLowerCase() + " encoded, "
                    + totalBytes + " bytes>");
            return;
        }
        if (!isTextLike(contentType)) {
            String type = contentType != null ? contentType.split(";")[0].trim() : "unknown";
            MDC.put(key, "<binary " + type + ", " + totalBytes + " bytes>");
            return;
        }
        String text = new String(content, StandardCharsets.UTF_8);
        MDC.put(key, truncate(text, totalBytes));
    }

    private static boolean isTextLike(String contentType) {
        if (contentType == null || contentType.isBlank()) {
            return true;
        }
        String c = contentType.toLowerCase();
        return c.startsWith("text/")
                || c.contains("json")
                || c.contains("xml")
                || c.contains("x-www-form-urlencoded")
                || c.contains("javascript");
    }

    private String truncate(String value) {
        return truncate(value, value.length());
    }

    private String truncate(String value, long totalBytes) {
        if (bodyMaxLength > 0 && (value.length() > bodyMaxLength || totalBytes > value.length())) {
            return value.substring(0, Math.min(value.length(), bodyMaxLength))
                    + "...[truncated, total " + totalBytes + " bytes]";
        }
        return value;
    }
}
