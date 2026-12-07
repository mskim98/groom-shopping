package groom.backend.infrastructure.kafka;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.utils.Utils;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.stereotype.Component;

/**
 * 컨슈머 랙을 읽는다 - 어떤 키가 놓이는 파티션에 실렸지만 그룹이 아직 커밋하지 않은 건수
 *
 * <p>랙은 파티션 단위라 같은 파티션에 놓이는 다른 키의 대기도 함께 센다. 0 인지 보는 데에는 안전한 쪽이다
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class KafkaLagReader {

    private static final long ADMIN_TIMEOUT_SECONDS = 5;

    private final KafkaAdmin kafkaAdmin;

    /**
     * @return 키의 파티션의 랙. 읽지 못하면 {@code -1} - 0 으로 돌려주면 대기 중인 요청이 없는 것으로 읽힌다
     */
    // shortcut: 부를 때마다 AdminClient 를 새로 만든다, 대조(10분 주기)의 종료 쿠폰이 수백 개를 넘으면 한 회차에 한 번 읽어 나눠 쓴다
    public long lagOfKey(String topic, String groupId, String key) {
        try (AdminClient admin = AdminClient.create(kafkaAdmin.getConfigurationProperties())) {
            // 설정값이 아니라 토픽의 실제 파티션 수로 계산한다 - 이미 있는 토픽은 설정과 다를 수 있다
            int partitions = get(admin.describeTopics(List.of(topic)).allTopicNames()).get(topic).partitions().size();
            // 프로듀서의 기본 파티셔너와 같은 식
            TopicPartition partition = new TopicPartition(topic,
                    Utils.toPositive(Utils.murmur2(key.getBytes(StandardCharsets.UTF_8))) % partitions);
            OffsetAndMetadata committed =
                    get(admin.listConsumerGroupOffsets(groupId).partitionsToOffsetAndMetadata()).get(partition);
            // 커밋이 없으면 랙 0 이 아니라 남아 있는 레코드 전부가 대기분이다
            long consumed = committed != null ? committed.offset() : offset(admin, partition, OffsetSpec.earliest());
            return Math.max(0L, offset(admin, partition, OffsetSpec.latest()) - consumed);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1L;
        } catch (ExecutionException | TimeoutException | RuntimeException e) {
            log.error("[KAFKA_LAG_READ_FAILED] topic={}, group={}, key={}, error={}", topic, groupId, key, e.toString());
            return -1L;
        }
    }

    private static long offset(AdminClient admin, TopicPartition partition, OffsetSpec spec)
            throws InterruptedException, ExecutionException, TimeoutException {
        return get(admin.listOffsets(Map.of(partition, spec)).partitionResult(partition)).offset();
    }

    private static <T> T get(org.apache.kafka.common.KafkaFuture<T> future)
            throws InterruptedException, ExecutionException, TimeoutException {
        return future.get(ADMIN_TIMEOUT_SECONDS, TimeUnit.SECONDS);
    }
}
