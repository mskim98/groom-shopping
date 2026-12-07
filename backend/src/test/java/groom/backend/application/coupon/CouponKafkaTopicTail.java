package groom.backend.application.coupon;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.StringDeserializer;

/**
 * 만든 시점 이후에 토픽에 실린 레코드를 그룹 없이 읽는다. 토픽은 앞선 실행의 레코드를 그대로 가지므로 끝에서부터 본다
 */
public class CouponKafkaTopicTail implements AutoCloseable {

    private final KafkaConsumer<String, String> consumer;

    public CouponKafkaTopicTail(String bootstrapServers, String topic) {
        consumer = new KafkaConsumer<>(Map.of(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrapServers),
                new StringDeserializer(), new StringDeserializer());
        List<TopicPartition> partitions = consumer.partitionsFor(topic).stream()
                .map(info -> new TopicPartition(topic, info.partition())).toList();
        consumer.assign(partitions);
        consumer.seekToEnd(partitions);
        // seekToEnd 는 게으르다. position 을 읽어 지금의 끝을 확정한다
        partitions.forEach(consumer::position);
    }

    /** 그 키의 레코드가 count 건 모일 때까지 읽고, 더 오는 것이 없는지 잠깐 더 본다 */
    public List<ConsumerRecord<String, String>> recordsOf(String key, int count) {
        List<ConsumerRecord<String, String>> found = new ArrayList<>();
        long deadline = System.currentTimeMillis() + 15_000;
        while (found.size() < count && System.currentTimeMillis() < deadline) {
            collect(key, found);
        }
        collect(key, found);
        return found;
    }

    private void collect(String key, List<ConsumerRecord<String, String>> into) {
        consumer.poll(Duration.ofMillis(300)).forEach(record -> {
            if (key.equals(record.key())) {
                into.add(record);
            }
        });
    }

    @Override
    public void close() {
        consumer.close();
    }
}
