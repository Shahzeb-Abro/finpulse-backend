package com.finpulse.filter;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.finpulse.dto.response.ApiResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

@Component
@Slf4j
@RequiredArgsConstructor
public class RateLimitFilter extends OncePerRequestFilter {

    private final ObjectMapper objectMapper; // Injected Spring bean (supports Java 8 LocalDateTime)

    @Value("${app.rate-limit.auth.requests-per-minute:10}")
    private int maxRequestsPerMinute;

    @Value("${app.rate-limit.auth.block-duration-minutes:15}")
    private int blockDurationMinutes;

    // Only brute-forceable endpoints should have strict 10 req/min limits
    private static final Set<String> STRICT_AUTH_PATHS = Set.of(
            "/v1/auth/login",
            "/v1/auth/register",
            "/v1/auth/forgot-password",
            "/v1/auth/reset-password"
    );

    private final ConcurrentHashMap<String, RequestTracker> requestCounts = new ConcurrentHashMap<>();

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String clientIp = getClientIp(request);
        String key = clientIp + ":" + request.getServletPath();

        RequestTracker tracker = requestCounts.compute(key, (k, existing) -> {
            if (existing == null || existing.isWindowReset(blockDurationMinutes)) {
                return new RequestTracker();
            }
            existing.increment();
            return existing;
        });

        if (tracker.getCount() > maxRequestsPerMinute) {
            log.warn("Rate limit exceeded for IP: {} on path: {}", clientIp, request.getServletPath());

            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setContentType(MediaType.APPLICATION_JSON_VALUE);

            ApiResponse<Void> apiResponse = ApiResponse.error(
                    "Too many requests. Please try again in " + blockDurationMinutes + " minutes.");

            response.getWriter().write(objectMapper.writeValueAsString(apiResponse));
            return;
        }

        filterChain.doFilter(request, response);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        // Skip /v1/auth/me, /v1/auth/logout, /v1/auth/refresh, and non-auth routes
        return !STRICT_AUTH_PATHS.contains(request.getServletPath());
    }

    private String getClientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && !xff.isEmpty()) {
            return xff.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }

    private static class RequestTracker {
        private final AtomicInteger count = new AtomicInteger(1);
        private final LocalDateTime windowStart = LocalDateTime.now();
        private volatile LocalDateTime blockedUntil = null;

        void increment() {
            count.incrementAndGet();
        }

        int getCount() {
            return count.get();
        }

        boolean isWindowReset(int blockMinutes) {
            LocalDateTime now = LocalDateTime.now();

            // If currently blocked, stay blocked until blockMinutes passes
            if (blockedUntil != null) {
                return now.isAfter(blockedUntil);
            }

            // Reset normal 1-minute window if user didn't exceed limit
            if (now.isAfter(windowStart.plusMinutes(1))) {
                return true;
            }

            return false;
        }
    }
}
