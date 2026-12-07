package groom.backend.application.coupon;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import groom.backend.application.coupon.strategy.CouponIssueResult;
import groom.backend.application.coupon.strategy.CouponIssueStrategy;
import groom.backend.application.coupon.strategy.CouponIssueStrategySelector;
import groom.backend.application.coupon.strategy.DbLockIssueStrategy;
import groom.backend.application.coupon.strategy.KafkaIssueStrategy;
import groom.backend.application.coupon.strategy.StreamIssueStrategy;
import groom.backend.domain.auth.entity.User;
import groom.backend.domain.auth.enums.Grade;
import groom.backend.domain.auth.enums.Role;
import groom.backend.domain.coupon.repository.CouponIssueRepository;
import groom.backend.domain.coupon.repository.CouponRepository;
import groom.backend.domain.coupon.service.CouponCommonService;
import groom.backend.infrastructure.config.CouponIssueKafkaConfig;
import groom.backend.infrastructure.coupon.CouponKafkaConsumer;
import groom.backend.infrastructure.coupon.CouponStreamConsumer;
import groom.backend.interfaces.coupon.CouponController;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.kafka.listener.ConcurrentMessageListenerContainer;
import org.springframework.test.util.ReflectionTestUtils;

/**
 * 고른 전략에 따라 어느 컨슈머가 뜨는지와 비동기 접수 엔드포인트가 어디로 보내는지 (브로커 · DB 없이)
 * 실 컨텍스트에서의 확인(kafka 전략에서 리스너는 돌고 스트림 컨슈머는 서 있음)은 CouponKafkaIssueIntegrationTest 에 있다
 */
@DisplayName("쿠폰 kafka 전략 배선")
class CouponKafkaWiringTest {

    private final CouponAsyncIssueService asyncService = mock(CouponAsyncIssueService.class);
    private final CouponKafkaAcceptService kafkaAccept = mock(CouponKafkaAcceptService.class);

    private CouponIssueStrategySelector selector(String name) {
        CouponIssueWaitService waitService = mock(CouponIssueWaitService.class);
        List<CouponIssueStrategy> strategies = List.of(
                new StreamIssueStrategy(asyncService, waitService),
                new KafkaIssueStrategy(kafkaAccept, waitService),
                new DbLockIssueStrategy(mock(CouponRepository.class), mock(CouponIssueRepository.class)));
        return new CouponIssueStrategySelector(strategies, name);
    }

    @SuppressWarnings("unchecked")
    private boolean kafkaListenerStarts(String strategy, boolean enabled) {
        CouponIssueKafkaConfig config = config(enabled);
        return config.couponIssueBatchListenerContainerFactory(selector(strategy), mock(ObjectProvider.class))
                .createContainer("coupon-issue-requests").isAutoStartup();
    }

    private CouponIssueKafkaConfig config(boolean enabled) {
        CouponIssueKafkaConfig config = new CouponIssueKafkaConfig(new SimpleMeterRegistry());
        ReflectionTestUtils.setField(config, "bootstrapServers", "localhost:9092");
        ReflectionTestUtils.setField(config, "partitions", 4);
        ReflectionTestUtils.setField(config, "batchSize", 500);
        ReflectionTestUtils.setField(config, "enabled", enabled);
        return config;
    }

    private boolean streamConsumerStarts(String strategy) {
        CouponStreamConsumer consumer = new CouponStreamConsumer(mock(StringRedisTemplate.class),
                mock(CouponRepository.class), mock(CouponIssueRepository.class), mock(CouponStockRedisRepository.class),
                mock(CouponIssueFinalizer.class), mock(CouponRedisLatency.class), selector(strategy));
        return consumer.isAutoStartup();
    }

    @Test
    @DisplayName("kafka 전략이면 Kafka 리스너가 뜨고 스트림 컨슈머는 읽지 않는다")
    void kafka_전략은_리스너만_뜬다() {
        assertThat(kafkaListenerStarts("kafka", true)).isTrue();
        assertThat(streamConsumerStarts("kafka")).isFalse();
    }

    @Test
    @DisplayName("stream 전략이면 스트림 컨슈머가 읽고 Kafka 리스너는 뜨지 않는다")
    void stream_전략은_스트림_컨슈머만_뜬다() {
        assertThat(kafkaListenerStarts("stream", true)).isFalse();
        assertThat(streamConsumerStarts("stream")).isTrue();
    }

    @Test
    @DisplayName("db-lock 전략은 비동기 접수가 스트림에 싣으므로 스트림 컨슈머가 읽고 Kafka 리스너는 뜨지 않는다")
    void dbLock_전략은_스트림_컨슈머가_읽는다() {
        assertThat(kafkaListenerStarts("db-lock", true)).isFalse();
        assertThat(streamConsumerStarts("db-lock")).isTrue();
    }

    @Test
    @DisplayName("coupon.issue.kafka.enabled=false 면 kafka 전략이어도 리스너를 켜지 않는다")
    void 끄면_kafka_전략이어도_리스너가_뜨지_않는다() {
        assertThat(kafkaListenerStarts("kafka", false)).isFalse();
    }

    @Test
    @DisplayName("리스너 동시성과 요청 토픽 파티션 수는 같고, 리스너는 이 팩토리를 쓴다")
    @SuppressWarnings("unchecked")
    void 동시성은_파티션_수와_같다() throws Exception {
        CouponIssueKafkaConfig config = config(true);

        var factory = config.couponIssueBatchListenerContainerFactory(selector("kafka"), mock(ObjectProvider.class));

        assertThat(((ConcurrentMessageListenerContainer<String, String>) factory.createContainer("coupon-issue-requests"))
                .getConcurrency()).isEqualTo(4);
        assertThat(config.couponIssueRequestTopic().numPartitions()).isEqualTo(4);
        assertThat(factory.isBatchListener()).isTrue();
        KafkaListener listener = CouponKafkaConsumer.class.getMethod("consume", List.class)
                .getAnnotation(KafkaListener.class);
        assertThat(listener.containerFactory()).isEqualTo("couponIssueBatchListenerContainerFactory");
        assertThat(listener.id()).isEqualTo(CouponKafkaConsumer.LISTENER_ID);
    }

    @Test
    @DisplayName("비동기 접수 엔드포인트는 kafka 전략이면 Kafka 접수로, 아니면 스트림 접수로 보낸다")
    void 비동기_접수_엔드포인트는_전략의_접수를_쓴다() {
        User user = new User(7L, "u@test.com", "pw", "배선", Role.ROLE_USER, Grade.BRONZE, null, null);
        given(kafkaAccept.enqueue(1L, 7L)).willReturn(CouponIssueResult.accepted("by-kafka"));
        given(asyncService.enqueue(1L, 7L)).willReturn(CouponIssueResult.accepted("by-stream"));

        CouponController underKafka = new CouponController(mock(CouponCommonService.class),
                mock(CouponIssueService.class), asyncService, selector("kafka"));
        assertThat(underKafka.issueCouponAsync(user, 1L).getBody()).containsEntry("requestId", "by-kafka");
        verify(asyncService, never()).enqueue(1L, 7L);

        for (String other : List.of("stream", "db-lock")) {
            CouponController controller = new CouponController(mock(CouponCommonService.class),
                    mock(CouponIssueService.class), asyncService, selector(other));
            assertThat(controller.issueCouponAsync(user, 1L).getBody()).containsEntry("requestId", "by-stream");
        }
    }
}
