package groom.backend.infrastructure.config;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * 서버 한 대가 동시에 처리하는 요청 수의 상한. 가상 스레드는 요청마다 스레드를 주므로 DB 연결 풀(기본 50) 앞에 줄이 끝없이 길어질 수 있고,
 * 연결을 쥔 요청까지 실행 차례를 오래 기다리면 풀이 비어 있는 것처럼 놀게 된다(R134 G9 4대 멈춤 진단). 자리가 없으면 짧게 기다렸다가 503 으로 돌려보낸다
 * - 한도: 풀 크기의 4배(풀이 50 이면 200, 측정 구성의 풀 25 면 100). 풀 몫의 요청이 DB 에서 일하고 그 3배가 줄을 서는 크기다
 * - 대기: 50 ms. 이보다 오래 기다리는 요청은 어차피 p95 목표를 넘는다
 * - 제외: /actuator(상태 · 지표 수집이 부하에 막히면 안 된다), SSE(연결이 오래 열려 있다)
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ConcurrencyLimitFilter extends OncePerRequestFilter {

    private final int limit;
    private final long maxWaitMs;
    private final Semaphore permits;
    private final Counter rejected;

    public ConcurrencyLimitFilter(
            @Value("${server.concurrency.max-in-flight:#{${spring.datasource.hikari.maximum-pool-size:50} * 4}}") int limit,
            @Value("${server.concurrency.max-wait-ms:50}") long maxWaitMs,
            MeterRegistry registry) {
        this.limit = limit;
        this.maxWaitMs = maxWaitMs;
        this.permits = new Semaphore(limit);
        this.rejected = Counter.builder("http.concurrency.rejected").description("동시 요청 한도 때문에 503 으로 돌려보낸 요청").register(registry);
        Gauge.builder("http.concurrency.in_flight", permits, p -> limit - p.availablePermits()).register(registry);
    }

    int limit() {
        return limit;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String accept = request.getHeader("Accept");
        return (uri != null && uri.startsWith(request.getContextPath() + "/actuator"))
                || (accept != null && accept.contains("text/event-stream"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        if (!acquire()) {
            rejected.increment();
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
            response.setHeader("Retry-After", "1");
            return;
        }
        try {
            chain.doFilter(request, response);
        } finally {
            permits.release();
        }
    }

    private boolean acquire() {
        try {
            return permits.tryAcquire(maxWaitMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
