package com.maritime.platform.common.web.config;

import com.maritime.platform.common.web.advice.TraceIdResponseAdvice;
import com.maritime.platform.common.web.filter.GatewayUserContextFilter;
import com.maritime.platform.common.web.filter.RequestLogFilter;
import com.maritime.platform.common.web.filter.TraceIdFilter;
import com.maritime.platform.common.web.handler.GlobalExceptionHandler;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;

/**
 * Auto-configuration that registers Web layer beans (GlobalExceptionHandler,
 * TraceIdFilter, RequestLogFilter) in Spring Boot services.
 *
 * <p>Only activates for Servlet-based web applications.
 * Gateway (WebFlux) must provide its own reactive equivalents.
 *
 * <p>{@link RequestLogFilter} is configurable via:
 * <ul>
 *   <li>{@code maritime.web.request-log.enabled} (default {@code true}) — master switch;</li>
 *   <li>{@code maritime.web.request-log.capture-body} (default {@code true}) — capture request/response
 *       bodies as MDC fields (disable for services whose bodies contain secrets);</li>
 *   <li>{@code maritime.web.request-log.body-max-length} (default {@code 2048}) — capture truncation.</li>
 * </ul>
 */
@AutoConfiguration
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class WebAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    TraceIdFilter traceIdFilter() {
        return new TraceIdFilter();
    }

    @Bean
    @ConditionalOnMissingBean
    RequestLogFilter requestLogFilter(
            @Value("${maritime.web.request-log.enabled:true}") boolean enabled,
            @Value("${maritime.web.request-log.capture-body:true}") boolean captureBody,
            @Value("${maritime.web.request-log.body-max-length:2048}") int bodyMaxLength) {
        return new RequestLogFilter(enabled, captureBody, bodyMaxLength);
    }

    @Bean
    @ConditionalOnMissingBean
    GatewayUserContextFilter gatewayUserContextFilter() {
        return new GatewayUserContextFilter();
    }

    @Bean
    @ConditionalOnMissingBean
    TraceIdResponseAdvice traceIdResponseAdvice() {
        return new TraceIdResponseAdvice();
    }

    @Bean
    @ConditionalOnMissingBean
    GlobalExceptionHandler globalExceptionHandler() {
        return new GlobalExceptionHandler();
    }
}
