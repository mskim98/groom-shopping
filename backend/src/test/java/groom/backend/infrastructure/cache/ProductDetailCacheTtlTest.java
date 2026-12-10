package groom.backend.infrastructure.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.benmanes.caffeine.cache.Cache;
import groom.backend.domain.product.model.Product;
import groom.backend.domain.product.model.enums.ProductCategory;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

// 상품 상세 캐시의 만료 시간 - 설정이 없을 때의 기본값(본문 L1 30초 · L2 5분, 수량 L1 30초, 플래시 REDIS 모드의 수량 L1 1초)과, 수량이 본문과 따로 만료되는지. Spring 은 이 빈 하나만 띄운다
@DisplayName("상품 상세 캐시 만료 시간")
class ProductDetailCacheTtlTest {

    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    @SuppressWarnings("unchecked")
    private final ValueOperations<String, String> values = mock(ValueOperations.class);
    private final UUID id = UUID.randomUUID();

// L1 에 없는 읽기는 Lua 한 번이다 - 흉내 낸 값(values)으로 같은 응답을 만든다
    private void givenReadScript() {
        when(redis.execute(any(RedisScript.class), anyList(), any(Object[].class))).thenAnswer(invocation -> {
            String pointer = values.get(ProductDetailCache.pointerKey(id));
            return Arrays.asList(null, pointer, values.get(ProductDetailCache.valueKey(id, pointer)),
                    values.get(ProductDetailCache.quantityKey(id)), values.get("product:stock:" + id), "1");
        });
    }

    private AnnotationConfigApplicationContext start(Map<String, Object> properties) {
        givenReadScript();
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
        context.registerBean(StringRedisTemplate.class, () -> redis);
        context.registerBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class));
        context.register(ProductDetailCache.class);
        context.refresh();
        return context;
    }

    private static Duration l1Ttl(ProductDetailCache cache, String field) {
        Cache<?, ?> l1 = (Cache<?, ?>) ReflectionTestUtils.getField(cache, field);
        return l1.policy().expireAfterWrite().orElseThrow().getExpiresAfter();
    }

    // 본문은 L2 에 있고 수량 L2 는 넘겨준 값을 차례로 돌려준다
    private void givenProduct(boolean flashSale, String first, String... next) throws Exception {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(ProductDetailCache.pointerKey(id))).thenReturn("1");
        when(values.get(ProductDetailCache.valueKey(id, "1"))).thenReturn(new ObjectMapper()
                .writeValueAsString(new ProductBody(id, "name", "desc", 1000, ProductCategory.GENERAL, null, flashSale)));
        when(values.get(ProductDetailCache.quantityKey(id))).thenReturn(first, next);
    }

    private int stock(ProductDetailCache cache) {
        return cache.read(id, key -> Optional.empty()).orElseThrow().stock();
    }

    @Test
    @DisplayName("설정이 없으면 본문은 L1 30초 · L2 5분, 플래시가 아닌 상품의 수량 L1 은 30초다")
    @SuppressWarnings("unchecked")
    void 기본_만료는_본문_L1_30초_L2_5분_수량_30초다() throws Exception {
        givenProduct(false, "5:REDIS");
        try (AnnotationConfigApplicationContext context = start(Map.of())) {
            ProductDetailCache cache = context.getBean(ProductDetailCache.class);
            stock(cache);

            Cache<UUID, ?> quantities = (Cache<UUID, ?>) ReflectionTestUtils.getField(cache, "quantities");
            assertThat(l1Ttl(cache, "bodies")).isEqualTo(Duration.ofSeconds(30));
            assertThat(quantities.policy().expireVariably().orElseThrow().getExpiresAfter(id).orElseThrow())
                    .isBetween(Duration.ofSeconds(29), Duration.ofSeconds(30));
            assertThat(ReflectionTestUtils.getField(ProductDetailCache.class, "VALUE_TTL")).isEqualTo(Duration.ofMinutes(5));
        }
    }

    @Test
    @DisplayName("플래시 REDIS 모드의 수량은 설정이 없어도 L1 에 1초만 남는다 - 살아 있는 재고 키가 없어 DB 값을 담았어도 같다")
    void 플래시_REDIS_모드의_수량은_1초_뒤_다시_읽는다() throws Exception {
        givenProduct(true, "10:REDIS");
        when(values.get("product:stock:" + id)).thenReturn(null, "9");
        try (AnnotationConfigApplicationContext context = start(Map.of())) {
            ProductDetailCache cache = context.getBean(ProductDetailCache.class);
            assertThat(stock(cache)).isEqualTo(10);

            Thread.sleep(1100);

            assertThat(stock(cache)).isEqualTo(9);
        }
    }

    @Test
    @DisplayName("수량을 읽는 도중 무효화 메시지가 오면 그때 읽은 수량은 L1 에 남기지 않는다")
    void 수량을_읽는_도중_무효화되면_L1_에_남기지_않는다() throws Exception {
        givenProduct(false, "5:DB");
        try (AnnotationConfigApplicationContext context = start(Map.of())) {
            ProductDetailCache cache = context.getBean(ProductDetailCache.class);
            // 첫 읽기가 옛 수량을 가져오는 사이에 다른 서버의 재고 쓰기 알림이 도착한다
            when(values.get(ProductDetailCache.quantityKey(id))).thenAnswer(invocation -> {
                cache.onEvictMessage("quantity:" + id);
                return "5:DB";
            }).thenReturn("3:DB");

            assertThat(stock(cache)).isEqualTo(5);
            assertThat(stock(cache)).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("본문 무효화 메시지는 수량 L1 도 비운다 - 플래시 여부가 바뀌면 수량의 만료 시간이 달라진다")
    void 본문_무효화는_수량_L1_도_비운다() throws Exception {
        givenProduct(false, "5:DB", "3:DB");
        try (AnnotationConfigApplicationContext context = start(Map.of())) {
            ProductDetailCache cache = context.getBean(ProductDetailCache.class);
            assertThat(stock(cache)).isEqualTo(5);

            cache.onEvictMessage("body:" + id);

            assertThat(stock(cache)).isEqualTo(3);
        }
    }

    @Test
    @DisplayName("수량은 수량 L1 만료 뒤 다시 읽고, 본문은 L1 에 남는다")
    void 수량_L1_만료뒤_수량만_다시_읽는다() throws Exception {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(ProductDetailCache.pointerKey(id))).thenReturn("1");
        when(values.get(ProductDetailCache.valueKey(id, "1"))).thenReturn(new ObjectMapper()
                .writeValueAsString(new ProductBody(id, "name", "desc", 1000, ProductCategory.GENERAL, null, false)));
        when(values.get(ProductDetailCache.quantityKey(id))).thenReturn("5:DB", "3:DB");
        try (AnnotationConfigApplicationContext context = start(Map.of(
                "product.cache.l1-ttl-ms", "60000", "product.cache.quantity-l1-ttl-ms", "100"))) {
            ProductDetailCache cache = context.getBean(ProductDetailCache.class);
            assertThat(cache.read(id, key -> Optional.empty()).orElseThrow().stock()).isEqualTo(5);

            Thread.sleep(200);

            assertThat(cache.read(id, key -> Optional.empty()).orElseThrow().stock()).isEqualTo(3);
            verify(values, times(1)).get(ProductDetailCache.valueKey(id, "1"));
        }
    }

    @Test
    @DisplayName("L2 를 읽는 도중 무효화 메시지가 오면 그때 읽은 본문은 L1 에 남기지 않는다")
    void 읽는_도중_무효화되면_L1_에_남기지_않는다() throws Exception {
        when(redis.opsForValue()).thenReturn(values);
        when(values.get(ProductDetailCache.pointerKey(id))).thenReturn("1");
        when(values.get(ProductDetailCache.quantityKey(id))).thenReturn("5:DB");
        String json = new ObjectMapper()
                .writeValueAsString(new ProductBody(id, "name", "desc", 1000, ProductCategory.GENERAL, null, false));
        try (AnnotationConfigApplicationContext context = start(Map.of())) {
            ProductDetailCache cache = context.getBean(ProductDetailCache.class);
            // 첫 읽기가 옛 값을 가져오는 사이에 다른 서버의 쓰기 알림이 도착한다
            when(values.get(ProductDetailCache.valueKey(id, "1"))).thenAnswer(invocation -> {
                cache.onEvictMessage("body:" + id);
                return json;
            }).thenReturn(json);

            cache.read(id, key -> Optional.empty());
            cache.read(id, key -> Optional.empty());

            verify(values, times(2)).get(ProductDetailCache.valueKey(id, "1"));
        }
    }

    @Test
    @DisplayName("L2 를 끄면 L1 이 빈 읽기는 Redis 를 거치지 않고 DB 에서 읽는다")
    void L2_를_끄면_DB_에서_읽고_Redis_를_쓰지_않는다() {
        try (AnnotationConfigApplicationContext context = start(Map.of("product.cache.l2-enabled", "false"))) {
            ProductDetailCache cache = context.getBean(ProductDetailCache.class);
            JdbcTemplate jdbc = context.getBean(JdbcTemplate.class);
            when(jdbc.queryForList(anyString(), eq(id))).thenReturn(List.of(Map.of("stock", 7, "stock_mode", "DB")));
            Product product = mock(Product.class);
            clearInvocations(redis); // 빈을 만들 때 Spring 이 부르는 콜백은 읽기가 아니다
            AtomicInteger loads = new AtomicInteger();

            for (int i = 0; i < 2; i++) {
                assertThat(cache.read(id, key -> {
                    loads.incrementAndGet();
                    return Optional.of(product);
                }).orElseThrow().stock()).isEqualTo(7);
            }

            assertThat(loads).as("본문은 두 번째 읽기에서 L1 적중").hasValue(1);
            verifyNoInteractions(redis);
        }
    }
}
