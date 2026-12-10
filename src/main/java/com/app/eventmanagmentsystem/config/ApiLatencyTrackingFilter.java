package com.app.eventmanagmentsystem.config;

import com.app.eventmanagmentsystem.service.impl.WorkerMetricsService;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Lightweight latency sampler for REST API requests under {@code /api/**}.
 * Tracks P50/P95/P99 latency without logging PII, request payloads, or tokens.
 */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
@RequiredArgsConstructor
public class ApiLatencyTrackingFilter extends OncePerRequestFilter {

    private final WorkerMetricsService metricsService;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String uri = request.getRequestURI();
        if (uri == null || !uri.startsWith("/api/")) {
            filterChain.doFilter(request, response);
            return;
        }
        long startNs = System.nanoTime();
        try {
            filterChain.doFilter(request, response);
        } finally {
            long elapsedMs = (System.nanoTime() - startNs) / 1_000_000L;
            metricsService.recordApiLatency(elapsedMs);
            if (elapsedMs >= 1000) {
                log.warn("SLOW_API_REQUEST method={} path={} status={} durationMs={}",
                        request.getMethod(), uri, response.getStatus(), elapsedMs);
            }
        }
    }
}
