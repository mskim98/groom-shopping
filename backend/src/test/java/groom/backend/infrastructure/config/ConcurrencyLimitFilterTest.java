package groom.backend.infrastructure.config;

import static org.assertj.core.api.Assertions.assertThat;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.FilterChain;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class ConcurrencyLimitFilterTest {

    private final ExecutorService pool = Executors.newCachedThreadPool();

    @AfterEach
    void tearDown() {
        pool.shutdownNow();
    }

    private static MockHttpServletRequest request(String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", uri);
        request.setContextPath("/api");
        return request;
    }

    // 요청 하나가 chain 안에서 release 가 열릴 때까지 자리를 쥐고 있게 한다
    private Future<?> holdSlot(ConcurrencyLimitFilter filter, CountDownLatch inside, CountDownLatch release) {
        return pool.submit(() -> {
            FilterChain blocking = (req, res) -> {
                inside.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            };
            filter.doFilter(request("/api/products/1"), new MockHttpServletResponse(), blocking);
            return null;
        });
    }

    @Test
    void 한도를_넘는_요청은_기다린_뒤_503으로_돌려보낸다() throws Exception {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ConcurrencyLimitFilter filter = new ConcurrencyLimitFilter(1, 30, registry);
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        holdSlot(filter, inside, release);
        assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();

        AtomicInteger reached = new AtomicInteger();
        MockHttpServletResponse response = new MockHttpServletResponse();
        long started = System.nanoTime();
        filter.doFilter(request("/api/products/2"), response, (req, res) -> reached.incrementAndGet());
        long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        release.countDown();

        assertThat(response.getStatus()).isEqualTo(503);
        assertThat(response.getHeader("Retry-After")).isEqualTo("1");
        assertThat(reached.get()).isZero();
        assertThat(waitedMs).isBetween(20L, 2_000L);
        assertThat(registry.get("http.concurrency.rejected").counter().count()).isEqualTo(1.0);
    }

    @Test
    void 대기_안에_자리가_나면_그_요청은_처리한다() throws Exception {
        ConcurrencyLimitFilter filter = new ConcurrencyLimitFilter(1, 5_000, new SimpleMeterRegistry());
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        holdSlot(filter, inside, release);
        assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();
        pool.submit(() -> {
            Thread.sleep(100);
            release.countDown();
            return null;
        });

        AtomicInteger reached = new AtomicInteger();
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request("/api/products/2"), response, (req, res) -> reached.incrementAndGet());

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(reached.get()).isEqualTo(1);
    }

    @Test
    void 처리가_예외로_끝나도_자리는_돌아온다() throws Exception {
        ConcurrencyLimitFilter filter = new ConcurrencyLimitFilter(1, 5, new SimpleMeterRegistry());
        try {
            filter.doFilter(request("/api/products/1"), new MockHttpServletResponse(), (req, res) -> {
                throw new IllegalStateException("boom");
            });
        } catch (IllegalStateException expected) {
            // 자리는 아래 요청이 확인한다
        }

        AtomicInteger reached = new AtomicInteger();
        MockHttpServletResponse response = new MockHttpServletResponse();
        filter.doFilter(request("/api/products/2"), response, (req, res) -> reached.incrementAndGet());

        assertThat(response.getStatus()).isEqualTo(200);
        assertThat(reached.get()).isEqualTo(1);
    }

    @Test
    void 상태_지표_경로와_SSE_는_한도에_걸리지_않는다() throws Exception {
        ConcurrencyLimitFilter filter = new ConcurrencyLimitFilter(1, 5, new SimpleMeterRegistry());
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        holdSlot(filter, inside, release);
        assertThat(inside.await(5, TimeUnit.SECONDS)).isTrue();

        AtomicInteger reached = new AtomicInteger();
        MockHttpServletResponse health = new MockHttpServletResponse();
        filter.doFilter(request("/api/actuator/health"), health, (req, res) -> reached.incrementAndGet());
        MockHttpServletRequest stream = request("/api/notifications/stream");
        stream.addHeader("Accept", "text/event-stream");
        MockHttpServletResponse sse = new MockHttpServletResponse();
        filter.doFilter(stream, sse, (req, res) -> reached.incrementAndGet());
        release.countDown();

        assertThat(health.getStatus()).isEqualTo(200);
        assertThat(sse.getStatus()).isEqualTo(200);
        assertThat(reached.get()).isEqualTo(2);
    }

    @Test
    void 한도의_기본값은_DB_연결_풀_크기의_4배다() {
        new ApplicationContextRunner()
                .withBean(io.micrometer.core.instrument.MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(ConcurrencyLimitFilter.class)
                .withPropertyValues("spring.datasource.hikari.maximum-pool-size=25")
                .run(context -> assertThat(context.getBean(ConcurrencyLimitFilter.class).limit()).isEqualTo(100));
        new ApplicationContextRunner()
                .withBean(io.micrometer.core.instrument.MeterRegistry.class, SimpleMeterRegistry::new)
                .withBean(ConcurrencyLimitFilter.class)
                .withPropertyValues("spring.datasource.hikari.maximum-pool-size=25", "server.concurrency.max-in-flight=7")
                .run(context -> assertThat(context.getBean(ConcurrencyLimitFilter.class).limit()).isEqualTo(7));
    }
}
