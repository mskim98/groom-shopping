package groom.backend.infrastructure.kafka;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.core.KafkaAdmin;

/**
 * 키가 놓이는 파티션의 랙 (실 Kafka 필요). 시험마다 새 토픽과 그룹을 쓰고 지운다
 */
@DisplayName("키의 파티션 랙 읽기")
class CouponKafkaLagReaderTest {

    private static final String BOOTSTRAP = "localhost:9092";

    private final KafkaLagReader reader =
            new KafkaLagReader(new KafkaAdmin(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, BOOTSTRAP)));

    @Test
    @DisplayName("프로듀서가 그 키를 실은 파티션의 랙만 센다 - 커밋이 없으면 처음부터 전부, 커밋한 만큼 줄어든다")
    void lagOfKey_키의_파티션만_센다() throws Exception {
        String topic = "coupon-lag-test-" + UUID.randomUUID();
        String group = topic + "-group";
        try (AdminClient admin = AdminClient.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, BOOTSTRAP));
             KafkaProducer<String, String> producer = new KafkaProducer<>(
                     Map.of(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, BOOTSTRAP),
                     new StringSerializer(), new StringSerializer())) {
            admin.createTopics(List.of(new NewTopic(topic, 4, (short) 1))).all().get(15, TimeUnit.SECONDS);
            try {
                int partition = -1;
                for (int i = 0; i < 3; i++) {
                    partition = producer.send(new ProducerRecord<>(topic, "42", "v")).get(15, TimeUnit.SECONDS).partition();
                }

                assertThat(reader.lagOfKey(topic, group, "42")).isEqualTo(3L);
                // 다른 파티션에 놓이는 키는 이 레코드를 세지 않는다
                String elsewhere = otherPartitionKey(producer, topic, partition);
                assertThat(reader.lagOfKey(topic, group, elsewhere)).isEqualTo(1L);

                admin.alterConsumerGroupOffsets(group, Map.of(new TopicPartition(topic, partition), new OffsetAndMetadata(2L)))
                        .all().get(15, TimeUnit.SECONDS);
                assertThat(reader.lagOfKey(topic, group, "42")).isEqualTo(1L);
                admin.alterConsumerGroupOffsets(group, Map.of(new TopicPartition(topic, partition), new OffsetAndMetadata(3L)))
                        .all().get(15, TimeUnit.SECONDS);
                assertThat(reader.lagOfKey(topic, group, "42")).isZero();
            } finally {
                admin.deleteTopics(List.of(topic)).all().get(15, TimeUnit.SECONDS);
                admin.deleteConsumerGroups(List.of(group)).all().get(15, TimeUnit.SECONDS);
            }
        }
    }

    // partition 이 아닌 곳에 놓이는 키를 찾아 한 건 싣는다
    private String otherPartitionKey(KafkaProducer<String, String> producer, String topic, int partition) throws Exception {
        for (int candidate = 43; candidate < 100; candidate++) {
            String key = String.valueOf(candidate);
            if (org.apache.kafka.common.utils.Utils.toPositive(
                    org.apache.kafka.common.utils.Utils.murmur2(key.getBytes())) % 4 != partition) {
                producer.send(new ProducerRecord<>(topic, key, "v")).get(15, TimeUnit.SECONDS);
                return key;
            }
        }
        throw new IllegalStateException("다른 파티션의 키를 찾지 못함");
    }

    @Test
    @DisplayName("읽지 못하면 0 이 아니라 -1 이다 - 0 이면 대조가 대기 중인 예약을 고아로 지운다")
    void lagOfKey_읽지_못하면_음수다() {
        assertThat(reader.lagOfKey("coupon-lag-test-missing-" + UUID.randomUUID(), "none", "1")).isEqualTo(-1L);
    }
}
