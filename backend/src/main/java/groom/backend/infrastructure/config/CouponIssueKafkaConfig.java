package groom.backend.infrastructure.config;

import groom.backend.application.coupon.CouponKafkaAcceptService;
import groom.backend.application.coupon.strategy.CouponIssueStrategySelector;
import groom.backend.infrastructure.coupon.CouponKafkaConsumer;
import groom.backend.infrastructure.kafka.CouponIssueDlqProducer;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.HashMap;
import java.util.Map;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.apache.kafka.common.serialization.StringSerializer;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.ConcurrentKafkaListenerContainerFactory;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.DefaultKafkaConsumerFactory;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.core.MicrometerConsumerListener;
import org.springframework.kafka.core.MicrometerProducerListener;
import org.springframework.kafka.listener.ContainerProperties;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

/**
 * 쿠폰 발급 요청 토픽 · 발행자 · 배치 리스너 설정
 */
@Configuration
public class CouponIssueKafkaConfig {

    // 같은 배치를 다시 처리하는 간격과 횟수. 처음 1번 + 3번 뒤에도 던지면 레코드를 마감한다(CouponKafkaConsumer.abandon)
    // 마감 자체가 던지면(DB · Redis 장애) 오프셋을 넘기지 않고 다시 받는다
    private static final long RETRY_INTERVAL_MS = 1_000L;
    private static final long RETRIES = 3L;

    private final MeterRegistry meterRegistry;

    @Value("${spring.kafka.bootstrap-servers:localhost:9092}")
    private String bootstrapServers;

    // 요청 토픽의 파티션 수이자 리스너 스레드 수. 기본 4 는 stream 방식의 컨슈머 수와 같다
    // 한 쿠폰은 파티션 하나에만 실리므로 늘려도 한 쿠폰의 저장은 빨라지지 않고, 동시에 여는 쿠폰 수만큼만 나뉜다
    @Value("${coupon.issue.kafka.partitions:4}")
    private int partitions;

    // 한 번에 받아 처리하는 레코드의 상한(max.poll.records)
    @Value("${coupon.issue.batch-size:500}")
    private int batchSize;

    // 시험에서 끌 수 있다. 전략이 kafka 가 아니면 이 값과 무관하게 뜨지 않는다
    @Value("${coupon.issue.kafka.enabled:true}")
    private boolean enabled;

    public CouponIssueKafkaConfig(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    // 파티션을 선언해 두지 않으면 브로커 자동 생성 기본값(보통 1)으로 만들어져 리스너 스레드가 놀게 된다
    @Bean
    public NewTopic couponIssueRequestTopic() {
        return TopicBuilder.name(CouponKafkaAcceptService.REQUEST_TOPIC).partitions(partitions).replicas(1).build();
    }

    // 처리하지 못한 요청의 원문 보관소. 처리량이 아니라 보존이 목적이라 파티션은 1 개다
    @Bean
    public NewTopic couponIssueDlqTopic() {
        return TopicBuilder.name(CouponIssueDlqProducer.DLQ_TOPIC).partitions(1).replicas(1).build();
    }

    /**
     * 발급 요청 발행자. 결제와 갈라 둔 전용 템플릿이다
     *
     * <p>{@code max.block.ms} 는 {@code send} 가 요청 스레드를 붙드는 상한이고, {@code delivery.timeout.ms} 는 재시도를 포함한
     * 전달 포기 시각이다. {@code acks=all} + 멱등 전송 - 한 건이 사라지면 게이트를 통과한 자리가 확정되지 않는다
     */
    @Bean
    public KafkaTemplate<String, String> couponIssueKafkaTemplate() {
        Map<String, Object> props = new HashMap<>();
        props.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class);
        props.put(ProducerConfig.ACKS_CONFIG, "all");
        props.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, true);
        props.put(ProducerConfig.MAX_BLOCK_MS_CONFIG, 5_000);
        // delivery.timeout.ms >= linger.ms + request.timeout.ms 라야 기동 시 검증을 통과한다
        props.put(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG, 3_000);
        props.put(ProducerConfig.LINGER_MS_CONFIG, 5);
        props.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, 35_000);
        DefaultKafkaProducerFactory<String, String> factory = new DefaultKafkaProducerFactory<>(props);
        factory.addListener(new MicrometerProducerListener<>(meterRegistry));
        return new KafkaTemplate<>(factory);
    }

    @Bean
    public ConcurrentKafkaListenerContainerFactory<String, String> couponIssueBatchListenerContainerFactory(
            CouponIssueStrategySelector strategySelector, ObjectProvider<CouponKafkaConsumer> consumer) {
        Map<String, Object> props = new HashMap<>();
        props.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers);
        props.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        props.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG, "earliest");
        props.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        props.put(ConsumerConfig.MAX_POLL_RECORDS_CONFIG, batchSize);
        DefaultKafkaConsumerFactory<String, String> consumerFactory = new DefaultKafkaConsumerFactory<>(props);
        consumerFactory.addListener(new MicrometerConsumerListener<>(meterRegistry));

        ConcurrentKafkaListenerContainerFactory<String, String> factory = new ConcurrentKafkaListenerContainerFactory<>();
        factory.setConsumerFactory(consumerFactory);
        factory.setBatchListener(true);
        factory.setConcurrency(partitions);
        factory.setAutoStartup(enabled && "kafka".equals(strategySelector.currentName()));
        factory.getContainerProperties().setAckMode(ContainerProperties.AckMode.BATCH);
        // 배치 리스너는 재시도를 다 쓰면 복구자를 배치의 레코드마다 부른다
        factory.setCommonErrorHandler(new DefaultErrorHandler(
                (record, exception) -> consumer.getObject().abandon(record, exception),
                new FixedBackOff(RETRY_INTERVAL_MS, RETRIES)));
        return factory;
    }
}
