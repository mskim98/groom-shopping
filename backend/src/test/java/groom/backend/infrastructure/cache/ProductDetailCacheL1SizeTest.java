package groom.backend.infrastructure.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import groom.backend.domain.product.model.enums.ProductCategory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

// 상품 상세 L1 의 크기 상한(product.cache.l1-max-size)과 같은 서버 안의 동시 미스 합치기(product.cache.l1-single-flight, 기본 꺼짐).
// 카탈로그가 크고 한 순간 몇 개 상품에 요청이 몰리는 경우의 설정이다 - Redis 는 흉내 낸 값이다
@DisplayName("상품 상세 L1 크기 상한과 동시 미스 합치기")
class ProductDetailCacheL1SizeTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final ObjectMapper mapper = new ObjectMapper();

    // L1 에 없는 읽기의 Lua 한 번 - 키 목록의 포인터 키에서 상품 id 를 꺼내 L2 에 본문과 수량이 있는 응답을 만든다
    private void givenEveryProductInL2(Runnable beforeReply) {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(invocation -> {
            List<?> keys = invocation.getArgument(1);
            UUID id = UUID.fromString(((String) keys.get(1)).split(":")[1]);
            beforeReply.run();
            String body = mapper.writeValueAsString(new ProductBody(id, "name", "desc", 1000, ProductCategory.GENERAL, null, false));
            return Arrays.asList(null, "1", body, "5:DB", null, "1");
        });
    }

    private ProductDetailCache cache(long maxSize, boolean singleFlight) {
        return new ProductDetailCache(redis, mock(JdbcTemplate.class), 30_000, 5_000, 10_000, 30_000, maxSize, singleFlight);
    }

    private static Optional<groom.backend.domain.product.model.Product> noLoader(UUID id) {
        return Optional.empty();
    }

    @Test
    @DisplayName("상한이 10 이면 서로 다른 상품 1,000 개를 읽어도 L1 본문은 10 개 이하다")
    void 상한을_넘는_본문은_L1_에_남지_않는다() {
        givenEveryProductInL2(() -> { });
        ProductDetailCache cache = cache(10, false);

        for (int i = 0; i < 1_000; i++) {
            cache.read(UUID.randomUUID(), ProductDetailCacheL1SizeTest::noLoader);
        }

        assertThat(cache.l1BodyEntries()).isLessThanOrEqualTo(10);
    }

    @Test
    @DisplayName("상한이 0 이면 같은 상품을 두 번 읽어도 L1 에서 답하지 않고 Redis 를 두 번 읽는다")
    void 상한_0_이면_L1_을_쓰지_않는다() {
        givenEveryProductInL2(() -> { });
        ProductDetailCache cache = cache(0, false);
        UUID id = UUID.randomUUID();

        cache.read(id, ProductDetailCacheL1SizeTest::noLoader);
        cache.read(id, ProductDetailCacheL1SizeTest::noLoader);

        verify(redis, times(2)).execute(any(RedisScript.class), anyList(), any(Object[].class));
        assertThat(cache.l1BodyEntries()).isZero();
    }

    @Test
    @DisplayName("설정이 없으면 본문과 수량 L1 상한은 10만 건이고, product.cache.l1-max-size 로 둘 다 바꾼다")
    void 상한의_기본값은_10만_건이고_설정으로_바뀐다() {
        assertThat(maxima(Map.of())).containsExactly(100_000L, 100_000L);
        assertThat(maxima(Map.of("product.cache.l1-max-size", "7"))).containsExactly(7L, 7L);
    }

    private List<Long> maxima(Map<String, Object> properties) {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
            context.registerBean(StringRedisTemplate.class, () -> redis);
            context.registerBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class));
            context.register(ProductDetailCache.class);
            context.refresh();
            ProductDetailCache cache = context.getBean(ProductDetailCache.class);
            List<Long> result = new ArrayList<>();
            for (String field : List.of("bodies", "quantities")) {
                Cache<?, ?> l1 = (Cache<?, ?>) ReflectionTestUtils.getField(cache, field);
                result.add(l1.policy().eviction().orElseThrow().getMaximum());
            }
            return result;
        }
    }

    // 같은 상품을 동시에 20 번 읽는다 - 첫 요청이 Redis 응답을 기다리는 동안 나머지가 모두 들어온 뒤에 응답한다
    private int redisCallsForConcurrentReads(boolean singleFlight, Runnable duringFlight) throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        givenEveryProductInL2(() -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        ProductDetailCache cache = cache(100_000, singleFlight);
        UUID id = UUID.randomUUID();
        int readers = 20;
        CountDownLatch started = new CountDownLatch(readers);
        List<Thread> threads = new ArrayList<>();
        for (int i = 0; i < readers; i++) {
            Thread thread = Thread.ofVirtual().unstarted(() -> {
                started.countDown();
                cache.read(id, ProductDetailCacheL1SizeTest::noLoader);
            });
            threads.add(thread);
            thread.start();
        }
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        Thread.sleep(300);
        duringFlight.run();
        release.countDown();
        for (Thread thread : threads) {
            thread.join(5_000);
        }
        return org.mockito.Mockito.mockingDetails(redis).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("execute")).toList().size();
    }

    @Test
    @DisplayName("합치기를 켜면 같은 상품의 동시 미스 20 개가 Redis 를 한 번만 읽고, 끄면(기본) 20 번 읽는다")
    void 동시_미스는_켰을_때만_한_번으로_합쳐진다() throws Exception {
        assertThat(redisCallsForConcurrentReads(true, () -> { })).isEqualTo(1);
        org.mockito.Mockito.clearInvocations(redis);
        assertThat(redisCallsForConcurrentReads(false, () -> { })).isEqualTo(20);
    }

    @Test
    @DisplayName("합치기를 켜도 첫 읽기가 진행 중일 때 무효화 알림이 지나갔으면 뒤에 온 요청은 기다리지 않고 직접 읽는다")
    void 무효화가_지나간_뒤의_요청은_합쳐지지_않는다() throws Exception {
        CountDownLatch release = new CountDownLatch(1);
        givenEveryProductInL2(() -> {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        ProductDetailCache cache = cache(100_000, true);
        UUID id = UUID.randomUUID();
        Thread first = Thread.ofVirtual().start(() -> cache.read(id, ProductDetailCacheL1SizeTest::noLoader));
        Thread.sleep(200);
        cache.onEvictMessage("body:" + id);
        Thread second = Thread.ofVirtual().start(() -> cache.read(id, ProductDetailCacheL1SizeTest::noLoader));
        Thread.sleep(200);
        release.countDown();
        first.join(5_000);
        second.join(5_000);

        verify(redis, times(2)).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }
}
