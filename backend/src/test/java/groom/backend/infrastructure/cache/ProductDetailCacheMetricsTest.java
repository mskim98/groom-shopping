package groom.backend.infrastructure.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import groom.backend.domain.product.model.enums.ProductCategory;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Metrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.Arrays;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;

// 상품 상세 본문 캐시의 L1 · L2 적중 계수 - Spring 없이 Redis 를 흉내 내 읽는다
@DisplayName("상품 상세 캐시 적중 지표")
class ProductDetailCacheMetricsTest {

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final UUID id = UUID.randomUUID();
    private ProductDetailCache cache;
    private ValueOperations<String, String> values;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() throws Exception {
        Metrics.addRegistry(registry);
        values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        givenReadScript();
        when(values.get(ProductDetailCache.pointerKey(id))).thenReturn("1");
        when(values.get(ProductDetailCache.valueKey(id, "1"))).thenReturn(new ObjectMapper()
                .writeValueAsString(new ProductBody(id, "name", "desc", 1000, ProductCategory.GENERAL, null, false)));
        when(values.get(ProductDetailCache.quantityKey(id))).thenReturn("5:DB");
        // 전역 레지스트리는 같은 이름의 게이지를 처음 등록한 것만 남긴다 - 앞선 시험의 캐시가 만든 것을 걷어낸다
        Metrics.globalRegistry.find("product.detail.cache.l1.entries").gauges().forEach(Metrics.globalRegistry::remove);
        cache = new ProductDetailCache(redis, mock(JdbcTemplate.class), 60_000, 200);
    }

// L1 에 없는 읽기는 Lua 한 번이다 - 흉내 낸 값(values)으로 같은 응답을 만든다
    private void givenReadScript() {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(invocation -> {
            String pointer = values.get(ProductDetailCache.pointerKey(id));
            return Arrays.asList(null, pointer, values.get(ProductDetailCache.valueKey(id, pointer)),
                    values.get(ProductDetailCache.quantityKey(id)), values.get("product:stock:" + id), "1");
        });
    }

    @AfterEach
    void tearDown() {
        registry.getMeters().forEach(Metrics.globalRegistry::remove);
        Metrics.removeRegistry(registry);
    }

    private void read() {
        assertThat(cache.read(id, key -> Optional.empty())).isPresent();
    }

    private double count(String name) {
        Counter counter = registry.find(name).counter();
        return counter == null ? 0 : counter.count();
    }

    private double entries(String name) {
        Gauge gauge = registry.find("product.detail.cache.l1.entries").tag("cache", name).gauge();
        return gauge == null ? -1 : gauge.value();
    }

    @Test
    @DisplayName("L1 에 담긴 본문 · 수량 항목 수를 게이지로 낸다")
    void L1_항목수를_게이지로_낸다() {
        read();

        assertThat(entries("body")).isEqualTo(1);
        assertThat(entries("quantity")).isEqualTo(1);
    }

    @Test
    @DisplayName("L1 적중은 L1 적중 계수만 올리고 L2 계수는 그대로다")
    void read_L1_적중은_L1_계수만_올린다() {
        read();
        double l2Hits = count("product.detail.cache.l2.hit");
        double l1Hits = count("product.detail.cache.l1.hit");

        read();

        assertThat(count("product.detail.cache.l1.hit") - l1Hits).isEqualTo(1);
        assertThat(count("product.detail.cache.l2.hit") - l2Hits).isZero();
    }

    @Test
    @DisplayName("L1 에 없어 L2 에서 읽으면 L1 부적중과 L2 적중을 올린다")
    void read_L2_적중은_L2_계수를_올린다() {
        read();

        assertThat(count("product.detail.cache.l1.miss")).isEqualTo(1);
        assertThat(count("product.detail.cache.l2.hit")).isEqualTo(1);
        assertThat(count("product.detail.cache.l1.hit")).isZero();
        assertThat(count("product.detail.cache.l2.miss")).isZero();
    }
}
