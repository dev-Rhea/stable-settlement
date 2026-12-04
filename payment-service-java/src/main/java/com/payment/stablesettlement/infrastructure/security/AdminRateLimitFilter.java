package com.payment.stablesettlement.infrastructure.security;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 운영 API 전용 IP 단위 요청 제한. Basic Auth(bcrypt 검증)보다 먼저 실행되어,
 * 틀린 비밀번호를 대량으로 보내 CPU 를 소모시키거나 무차별 대입하는 것을 막는다.
 * 운영 API 는 호출량이 적어 인스턴스 로컬 버킷으로 충분하다.
 */
class AdminRateLimitFilter extends OncePerRequestFilter {

    /** 서로 다른 IP 가 많이 들어와도 메모리가 계속 늘지 않도록 상한을 둔다. */
    private static final int MAX_TRACKED_CLIENTS = 10_000;

    private final int requestsPerMinute;
    private final Map<String, Bucket> buckets = new ConcurrentHashMap<>();

    AdminRateLimitFilter(int requestsPerMinute) {
        if (requestsPerMinute <= 0) {
            throw new IllegalArgumentException("admin.rate-limit.requests-per-minute must be positive");
        }
        this.requestsPerMinute = requestsPerMinute;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (buckets.size() >= MAX_TRACKED_CLIENTS) {
            buckets.clear();
        }
        Bucket bucket = buckets.computeIfAbsent(clientIp(request), ip -> newBucket());
        if (!bucket.tryConsume(1)) {
            response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
            response.setHeader("Retry-After", "60");
            return;
        }
        chain.doFilter(request, response);
    }

    private Bucket newBucket() {
        return Bucket.builder()
                .addLimit(Bandwidth.builder()
                        .capacity(requestsPerMinute)
                        .refillGreedy(requestsPerMinute, Duration.ofMinutes(1))
                        .build())
                .build();
    }

    /**
     * 운영 환경에서는 Caddy 만 외부에 열려 있고 결제 서비스 포트는 공개되지 않으므로,
     * Caddy 가 붙인 X-Forwarded-For 의 첫 값을 클라이언트 IP 로 본다.
     */
    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",")[0].trim();
        }
        return request.getRemoteAddr();
    }
}
