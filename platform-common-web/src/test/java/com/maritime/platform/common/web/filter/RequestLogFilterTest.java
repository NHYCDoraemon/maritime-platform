package com.maritime.platform.common.web.filter;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import java.util.List;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Unit tests for {@link RequestLogFilter} request/response detail capture:
 * query string in message, request body (POST/PUT/PATCH), response body (>= 400),
 * truncation, binary/gzip placeholders, disabled modes, MDC hygiene.
 */
class RequestLogFilterTest {

    private RequestLogFilter filter;
    private MockHttpServletRequest request;
    private MockHttpServletResponse response;
    // Simulates a downstream controller: reads the request body like @RequestBody would.
    private FilterChain chain;
    private ListAppender<ILoggingEvent> appender;
    private Logger logger;

    @BeforeEach
    void setUp() {
        filter = new RequestLogFilter(true, true, 64);
        request = new MockHttpServletRequest();
        response = new MockHttpServletResponse();
        chain = (req, res) -> {
            try {
                ((HttpServletRequest) req).getInputStream().readAllBytes();
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
        logger = (Logger) LoggerFactory.getLogger(RequestLogFilter.class);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
    }

    private ILoggingEvent lastEvent() {
        List<ILoggingEvent> events = appender.list;
        assertThat(events).isNotEmpty();
        return events.get(events.size() - 1);
    }

    @Test
    void getWithoutQueryLogsPlainMessage() throws Exception {
        request.setMethod("GET");
        request.setRequestURI("/api/things");
        filter.doFilter(request, response, chain);

        assertThat(lastEvent().getFormattedMessage()).startsWith("GET /api/things 200 ");
        assertThat(lastEvent().getMDCPropertyMap()).doesNotContainKey("requestQuery");
    }

    @Test
    void getWithQueryAddsQueryToMessageAndMdc() throws Exception {
        request.setMethod("GET");
        request.setRequestURI("/api/things");
        request.setQueryString("page=1&size=20");
        filter.doFilter(request, response, chain);

        String msg = lastEvent().getFormattedMessage();
        assertThat(msg).startsWith("GET /api/things?page=1&size=20 200");
        assertThat(lastEvent().getMDCPropertyMap()).containsEntry("requestQuery", "page=1&size=20");
    }

    @Test
    void postBodyIsCapturedAsMdcField() throws Exception {
        request.setMethod("POST");
        request.setRequestURI("/api/things");
        request.setContentType("application/json");
        request.setContent("{\"name\":\"x\"}".getBytes());
        filter.doFilter(request, response, chain);

        assertThat(lastEvent().getMDCPropertyMap()).containsEntry("requestBody", "{\"name\":\"x\"}");
        // 200 response: body must NOT be captured
        assertThat(lastEvent().getMDCPropertyMap()).doesNotContainKey("responseBody");
    }

    @Test
    void getBodyIsNotCaptured() throws Exception {
        request.setMethod("GET");
        request.setRequestURI("/api/things");
        request.setContentType("application/json");
        request.setContent("should-not-appear".getBytes());
        filter.doFilter(request, response, chain);

        assertThat(lastEvent().getMDCPropertyMap()).doesNotContainKey("requestBody");
    }

    @Test
    void errorResponseBodyIsCaptured() throws Exception {
        request.setMethod("POST");
        request.setRequestURI("/api/things");
        chain = chainThatWritesResponse(400, "application/json",
                "{\"error\":\"bad param: id\"}".getBytes());
        filter.doFilter(request, response, chain);

        assertThat(lastEvent().getMDCPropertyMap())
                .containsEntry("responseBody", "{\"error\":\"bad param: id\"}");
    }

    @Test
    void okResponseBodyIsNotCaptured() throws Exception {
        request.setMethod("POST");
        request.setRequestURI("/api/things");
        chain = chainThatWritesResponse(200, "application/json", "secret-200-body".getBytes());
        filter.doFilter(request, response, chain);

        assertThat(lastEvent().getMDCPropertyMap()).doesNotContainKey("responseBody");
    }

    @Test
    void oversizedBodyIsTruncatedWithMarker() throws Exception {
        request.setMethod("POST");
        request.setRequestURI("/api/things");
        request.setContentType("application/json");
        byte[] big = new byte[200];
        for (int i = 0; i < big.length; i++) {
            big[i] = 'a';
        }
        request.setContent(big);
        filter.doFilter(request, response, chain);

        String body = lastEvent().getMDCPropertyMap().get("requestBody");
        assertThat(body).isNotNull();
        assertThat(body.length()).isLessThan(200);
        assertThat(body).contains("truncated").contains("200");
    }

    @Test
    void binaryBodyIsPlaceholderNotContent() throws Exception {
        request.setMethod("POST");
        request.setRequestURI("/api/upload");
        request.setContentType("multipart/form-data; boundary=x");
        request.setContent(new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        filter.doFilter(request, response, chain);

        String body = lastEvent().getMDCPropertyMap().get("requestBody");
        assertThat(body).isNotNull();
        assertThat(body).startsWith("<binary");
        assertThat(body).doesNotContain("\u0001");
    }

    @Test
    void gzippedResponseBodyIsPlaceholder() throws Exception {
        request.setMethod("POST");
        request.setRequestURI("/api/things");
        chain = (req, res) -> {
            ((HttpServletRequest) req).getInputStream().readAllBytes();
            HttpServletResponse r = (HttpServletResponse) res;
            r.setStatus(500);
            r.setHeader("Content-Encoding", "gzip");
            r.getOutputStream().write(new byte[] {(byte) 0x1f, (byte) 0x8b, 0x00, 0x00});
        };
        filter.doFilter(request, response, chain);

        String body = lastEvent().getMDCPropertyMap().get("responseBody");
        assertThat(body).isNotNull();
        assertThat(body).contains("gzip");
    }

    @Test
    void responseClientStillReceivesFullBody() throws Exception {
        // The tee-wrapper must not eat or truncate what the client receives.
        request.setMethod("POST");
        request.setRequestURI("/api/things");
        byte[] payload = "the-full-response-body-much-longer-than-cap".getBytes();
        chain = chainThatWritesResponse(500, "application/json", payload);
        filter.doFilter(request, response, chain);

        assertThat(response.getContentAsString()).isEqualTo(new String(payload));
    }

    @Test
    void bodyCaptureDisabledLeavesBodiesOut() throws Exception {
        filter = new RequestLogFilter(true, false, 64);
        request.setMethod("POST");
        request.setRequestURI("/api/things");
        request.setContentType("application/json");
        request.setContent("{\"password\":\"p\"}".getBytes());
        chain = chainThatWritesResponse(500, "application/json", "{\"error\":\"x\"}".getBytes());
        filter.doFilter(request, response, chain);

        ILoggingEvent e = lastEvent();
        assertThat(e.getMDCPropertyMap()).doesNotContainKeys("requestBody", "responseBody");
    }

    @Test
    void fullyDisabledFilterLogsPlainLineAndNoMdc() throws Exception {
        filter = new RequestLogFilter(false, true, 64);
        request.setMethod("GET");
        request.setRequestURI("/api/things");
        request.setQueryString("q=1");
        filter.doFilter(request, response, chain);

        assertThat(lastEvent().getFormattedMessage()).startsWith("GET /api/things 200 ");
        assertThat(lastEvent().getMDCPropertyMap()).isEmpty();
    }

    @Test
    void mdcIsCleanedUpAfterFilter() throws Exception {
        request.setMethod("POST");
        request.setRequestURI("/api/things");
        request.setQueryString("a=b");
        request.setContentType("application/json");
        request.setContent("{}".getBytes());
        chain = chainThatWritesResponse(500, null, "err".getBytes());
        filter.doFilter(request, response, chain);

        assertThat(MDC.get("requestQuery")).isNull();
        assertThat(MDC.get("requestBody")).isNull();
        assertThat(MDC.get("responseBody")).isNull();
    }

    @Test
    void downstreamStillSeesRequestBodyThroughWrapper() throws Exception {
        // The controller (here: a filter in the chain) must be able to read the body.
        request.setMethod("POST");
        request.setRequestURI("/api/things");
        request.setContentType("application/json");
        request.setContent("{\"read\":\"by-chain\"}".getBytes());
        String[] seen = new String[1];
        FilterChain downstream = (req, res) -> {
            HttpServletRequest r = (HttpServletRequest) req;
            seen[0] = new String(r.getInputStream().readAllBytes());
        };
        filter.doFilter(request, response, downstream);

        assertThat(seen[0]).isEqualTo("{\"read\":\"by-chain\"}");
        assertThat(lastEvent().getMDCPropertyMap()).containsEntry("requestBody", "{\"read\":\"by-chain\"}");
    }

    @Test
    void requestAndResponseContentTypeDefaults() throws Exception {
        // No content type set at all: JSON-ish default (capture, no placeholder).
        request.setMethod("POST");
        request.setRequestURI("/api/things");
        request.setContent("plain".getBytes());
        filter.doFilter(request, response, chain);

        assertThat(lastEvent().getMDCPropertyMap()).containsEntry("requestBody", "plain");
    }

    @Test
    void getQueryIsUrlDecodedInLog() throws Exception {
        filter = new RequestLogFilter(true, true, 512);
        request.setMethod("GET");
        request.setRequestURI("/api/process-definitions/page");
        request.setQueryString(
                "latestPerKey=true&page=1&pageSize=50&includeContent=false"
                        + "&directory=%E7%BB%BC%E5%90%88%E4%BA%8B%E5%8A%A1");
        filter.doFilter(request, response, chain);

        assertThat(lastEvent().getMDCPropertyMap()).containsEntry(
                "requestQuery",
                "latestPerKey=true&page=1&pageSize=50&includeContent=false&directory=综合事务");
        assertThat(lastEvent().getFormattedMessage())
                .contains("directory=综合事务");
    }

    @Test
    void decodeQueryKeepsRawOnInvalidEncoding() {
        assertThat(RequestLogFilter.decodeQuery("a=%E7%BB%BC&b=1")).isEqualTo("a=综&b=1");
        // %zz is not a valid escape -> fall back to the raw string
        assertThat(RequestLogFilter.decodeQuery("a=%zz&b=1")).isEqualTo("a=%zz&b=1");
        // flag-only params (no '=') are decoded too
        assertThat(RequestLogFilter.decodeQuery("verbose")).isEqualTo("verbose");
        assertThat(RequestLogFilter.decodeQuery(null)).isNull();
        assertThat(RequestLogFilter.decodeQuery("")).isEmpty();
    }

    /** Chain that simulates a controller writing a response through the wrapper. */
    private FilterChain chainThatWritesResponse(int status, String contentType, byte[] body) {
        return (req, res) -> {
            try {
                ((HttpServletRequest) req).getInputStream().readAllBytes();
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
            HttpServletResponse r = (HttpServletResponse) res;
            r.setStatus(status);
            if (contentType != null) {
                r.setContentType(contentType);
            }
            try {
                r.getOutputStream().write(body);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        };
    }
}