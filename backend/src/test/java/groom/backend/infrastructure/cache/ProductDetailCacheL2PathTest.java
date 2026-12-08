package groom.backend.infrastructure.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import groom.backend.domain.product.repository.ProductQueryRepository;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

// L1 에 없는 읽기가 Redis 를 한 번만 왕복하고, 상품의 첫 접근에는 L2 를 채우지 않는지 본다
@DisplayName("상품 상세 L2 읽기 경로")
class ProductDetailCacheL2PathTest extends ProductCacheTestBase {

    @Autowired
    private ProductQueryRepository productQueryRepository;

    // 시험 대상 캐시만 쓰는 템플릿 - 공용 템플릿은 주기 작업(공유 회로 표시 등)도 불러 왕복 수를 셀 수 없다
    private StringRedisTemplate counted;

    @BeforeEach
    void countingTemplate() {
        counted = spy(new StringRedisTemplate(redis.getConnectionFactory()));
    }

    // L1 이 빈 서버
    private ProductDetailCache freshServer() {
        return new ProductDetailCache(counted, jdbc, 1000, 200);
    }

    private int stockSeenBy(ProductDetailCache cache, UUID id) {
        return cache.read(id, productQueryRepository::findById).orElseThrow().stock();
    }

    private UUID neverRead(String name) {
        UUID id = save(name, 1500, 7, false);
        redis.delete("product:" + id + ":seen");
        return id;
    }

    private void assertOneRoundTrip() {
        verify(counted, times(1)).execute(any(RedisScript.class), anyList(), any(Object[].class));
        verify(counted, never()).opsForValue();
        verify(counted, never()).hasKey(anyString());
    }

    @Test
    @DisplayName("첫 접근은 Redis 한 번 왕복이고 L2 에 본문 · 포인터 · 수량을 쓰지 않는다. 두 번째 접근(다른 서버)이 채운다")
    void 첫_접근에는_L2_를_채우지_않고_두_번째에_채운다() {
        UUID id = neverRead("l2path-a");
        ProductDetailCache first = freshServer();
        clearInvocations(counted);

        assertThat(stockSeenBy(first, id)).isEqualTo(7);

        assertOneRoundTrip();
        assertThat(pointer(id)).as("첫 접근 뒤 포인터").isNull();
        assertThat(redis.hasKey(ProductDetailCache.quantityKey(id))).as("첫 접근 뒤 수량 L2").isFalse();

        assertThat(stockSeenBy(freshServer(), id)).isEqualTo(7);

        assertThat(valueKeyBody(id)).as("두 번째 접근 뒤 L2 본문").contains("l2path-a");
        assertThat(redis.opsForValue().get(ProductDetailCache.quantityKey(id))).startsWith("7:");
    }

    @Test
    @DisplayName("L2 에 본문과 수량이 있으면 L1 이 빈 읽기는 Redis 를 한 번만 왕복하고 DB 를 읽지 않는다")
    void L2_적중은_한_번_왕복이다() {
        UUID id = save("l2path-b", 1500, 7, false);
        stockSeenBy(freshServer(), id);
        ProductDetailCache other = freshServer();
        CacheTestSupport.SQL.clear();
        clearInvocations(counted);

        assertThat(stockSeenBy(other, id)).isEqualTo(7);

        assertOneRoundTrip();
        assertThat(CacheTestSupport.SQL).isEmpty();
    }
}
