package groom.backend.infrastructure.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import groom.backend.domain.product.repository.ProductQueryRepository;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

// 한 서버의 상품 쓰기가 다른 서버의 L1 을 만료 전에 비우는지 - 읽는 서버는 스프링 빈(Pub/Sub 구독 중), 쓰는 서버는 같은 Redis 를 쓰는 새 인스턴스
@DisplayName("상품 캐시 서버 간 L1 무효화")
class ProductDetailCacheEvictionTest extends ProductCacheTestBase {

    private static final ObjectMapper JSON = new ObjectMapper();
    // 본문 · 수량 L1 의 만료(30초 · 1초)보다 짧다 - 이 안에 새 값이 보이면 만료가 아니라 무효화다
    private static final Duration BEFORE_EXPIRY = Duration.ofMillis(500);

    @Autowired
    private ProductQueryRepository products;

    private JsonNode read(UUID id) throws Exception {
        return JSON.readTree(mockMvc.perform(get("/v1/product/{id}", id)).andReturn().getResponse().getContentAsString());
    }

    private ProductDetailCache otherServer() {
        return new ProductDetailCache(redis, jdbc, 1000, 200);
    }

    @Test
    @DisplayName("다른 서버가 상품을 바꾸면 L1 만료를 기다리지 않고 새 이름을 읽는다")
    void 다른_서버의_수정은_본문_L1_을_비운다() throws Exception {
        UUID id = save("evict-old", 1500, 7, false);
        assertThat(read(id).get("name").asText()).isEqualTo("evict-old");
        jdbc.update("UPDATE product SET name = 'evict-new' WHERE id = ?", id);

        otherServer().switchVersion(id, products.findById(id).orElseThrow());

        await().atMost(BEFORE_EXPIRY).pollInterval(Duration.ofMillis(20))
                .until(() -> read(id).get("name").asText().equals("evict-new"));
    }

    @Test
    @DisplayName("다른 서버의 재고 쓰기는 수량 L1 을 비운다")
    void 다른_서버의_재고_쓰기는_수량_L1_을_비운다() throws Exception {
        UUID id = save("evict-qty", 1500, 7, false);
        assertThat(read(id).get("stock").asInt()).isEqualTo(7);
        jdbc.update("UPDATE product SET stock = 3 WHERE id = ?", id);

        otherServer().evictQuantity(id);

        await().atMost(BEFORE_EXPIRY).pollInterval(Duration.ofMillis(20))
                .until(() -> read(id).get("stock").asInt() == 3);
    }
}
