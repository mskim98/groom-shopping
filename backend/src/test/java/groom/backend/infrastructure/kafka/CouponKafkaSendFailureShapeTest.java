package groom.backend.infrastructure.kafka;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.net.ServerSocket;
import java.util.Map;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.StringSerializer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.kafka.KafkaException;
import org.springframework.kafka.core.DefaultKafkaProducerFactory;
import org.springframework.kafka.core.KafkaTemplate;

// 쿠폰 접수가 기대는 실제 클라이언트의 모양 - 브로커 없이(닫힌 포트) 실제 KafkaTemplate 이 던지는지 실패한 future 를 주는지 본다
@DisplayName("kafka 전송 실패의 실제 모양")
class CouponKafkaSendFailureShapeTest {

    @Test
    @DisplayName("메타데이터를 max.block.ms 안에 못 받으면 KafkaTemplate.send 가 동기로 던진다")
    void send_메타데이터_대기_초과는_동기로_던진다() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        DefaultKafkaProducerFactory<String, String> factory = new DefaultKafkaProducerFactory<>(Map.of(
                ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, "127.0.0.1:" + closedPort,
                ProducerConfig.MAX_BLOCK_MS_CONFIG, 200,
                ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, StringSerializer.class,
                ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, StringSerializer.class));
        factory.setPhysicalCloseTimeout(1);
        try {
            KafkaTemplate<String, String> template = new KafkaTemplate<>(factory);

            Throwable thrown = catchThrowable(() -> template.send("coupon-issue-requests", "1", "{}"));

            assertThat(thrown).isInstanceOf(KafkaException.class).hasRootCauseInstanceOf(TimeoutException.class);
        } finally {
            factory.destroy();
        }
    }
}
