package groom.backend.infrastructure.coupon;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import groom.backend.application.coupon.CouponAsyncIssueService;
import groom.backend.application.coupon.CouponIssueFinalizer;
import groom.backend.application.coupon.CouponIssueStatus;
import groom.backend.application.coupon.CouponKafkaAcceptService;
import groom.backend.application.coupon.CouponStockRedisRepository;
import groom.backend.common.exception.ErrorCode;
import groom.backend.domain.coupon.repository.CouponIssueRepository;
import groom.backend.infrastructure.kafka.CouponIssueDlqProducer;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;

/**
 * 쿠폰 요청 토픽 컨슈머 - 배치를 쿠폰별로 묶어 쿠폰마다 한 트랜잭션으로 저장한다({@link CouponIssueFinalizer})
 *
 * <p>레코드 키가 couponId 라 한 쿠폰은 한 파티션, 곧 한 컨슈머 스레드가 맡는다
 *
 * <p>오프셋은 배치를 예외 없이 끝냈을 때만 커밋한다. 던진 배치는 다시 오고, 이미 들어간 행은 request_id 비교가 흡수한다.
 * 재시도를 다 쓴 레코드는 {@link #abandon} 이 마감한다 - 한 요청이 파티션을 영원히 막지 않게 한다
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class CouponKafkaConsumer {

    public static final String LISTENER_ID = "coupon-issue-kafka";

    private final ObjectMapper objectMapper;
    private final CouponIssueFinalizer finalizer;
    private final CouponIssueDlqProducer dlqProducer;
    private final CouponIssueRepository couponIssueRepository;
    private final CouponStockRedisRepository stockRepository;
    private final CouponAsyncIssueService asyncIssueService;

    /** 레코드에서 읽어 낸 것. 못 읽은 항목은 null 이다 */
    private record Parsed(Long couponId, Long userId, String requestId, boolean wellFormed) {

        // 어느 예약인지 특정할 수 있는가. requestId 없이 couponId · userId 만으로 반납하면 남의 예약을 풀 수 있다
        boolean identified() {
            return couponId != null && userId != null && requestId != null;
        }
    }

    @KafkaListener(id = LISTENER_ID, idIsGroup = false,
            topics = CouponKafkaAcceptService.REQUEST_TOPIC,
            groupId = CouponKafkaAcceptService.CONSUMER_GROUP,
            containerFactory = "couponIssueBatchListenerContainerFactory")
    public void consume(List<ConsumerRecord<String, String>> records) {
        // 쿠폰 → requestId → 요청. 같은 requestId 가 두 번 실릴 수 있다(발행 시간 초과의 재전송)
        Map<Long, Map<String, CouponIssueFinalizer.Request>> byCoupon = new LinkedHashMap<>();
        for (ConsumerRecord<String, String> record : records) {
            Parsed parsed = parse(record);
            if (!parsed.wellFormed()) {
                deadLetter(record, parsed, "unreadable-record");
                continue;
            }
            byCoupon.computeIfAbsent(parsed.couponId(), id -> new LinkedHashMap<>())
                    .putIfAbsent(parsed.requestId(), new CouponIssueFinalizer.Request(parsed.userId(), parsed.requestId()));
        }
        // 한 쿠폰의 실패가 다른 쿠폰의 저장을 막지 않게 모두 시도한 뒤 던진다
        RuntimeException failure = null;
        for (Map.Entry<Long, Map<String, CouponIssueFinalizer.Request>> entry : byCoupon.entrySet()) {
            try {
                finalizer.confirm(entry.getKey(), List.copyOf(entry.getValue().values()));
            } catch (RuntimeException e) {
                log.error("[COUPON_KAFKA_PROCESS_FAILED] couponId={}, size={}, error={}",
                        entry.getKey(), entry.getValue().size(), e.toString());
                failure = e;
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    /**
     * 재시도를 다 쓴 레코드를 마감한다. 행이 이미 커밋된 요청은 성공이고, 아니면 DLQ 에 남기고 예약을 되돌려 FAILED 로 둔다
     * 오류 처리기는 배치의 레코드 전부를 넘기므로, 저장에 성공한 쿠폰에서 이미 품절 · 중복으로 마감한 요청은 건너뛴다 -
     * 다시 되돌리면 중복 요청은 행이 있는 사용자가 명단에서 빠지고 재고가 한 번 더 오른다
     * DB 조회 · DLQ 전송 · Redis 가 던지면 그대로 올린다 - 오류 처리기가 배치를 다시 받아 아무것도 잃지 않는다
     */
    public void abandon(ConsumerRecord<?, ?> record, Exception cause) {
        @SuppressWarnings("unchecked")
        ConsumerRecord<String, String> raw = (ConsumerRecord<String, String>) record;
        Parsed parsed = parse(raw);
        if (parsed.requestId() != null
                && asyncIssueService.getStatus(parsed.requestId()).startsWith(CouponIssueStatus.FAILED_PREFIX)) {
            return;
        }
        deadLetter(raw, parsed, "retries-exhausted: " + cause);
    }

    private void deadLetter(ConsumerRecord<String, String> record, Parsed parsed, String reason) {
        boolean committed = parsed.requestId() != null
                && !couponIssueRepository.findExistingRequestIds(List.of(parsed.requestId())).isEmpty();
        if (committed) {
            // 행이 있는데 자리를 되돌리면 재고만 늘어난다
            finalizer.announce(Map.of(parsed.requestId(), CouponIssueStatus.SUCCESS),
                    parsed.userId() == null ? List.of() : List.of(parsed.userId()));
            return;
        }
        dlqProducer.send(record.key(), record.value(), reason);
        if (parsed.identified()) {
            stockRepository.rollbackIssue(parsed.couponId(), parsed.userId());
            finalizer.announce(Map.of(parsed.requestId(),
                    CouponIssueStatus.FAILED_PREFIX + ErrorCode.SERVER_ERROR.name()), List.of());
        }
    }

    // 값의 couponId 를 못 읽으면 키(couponId)로 어느 쿠폰의 예약인지 안다
    private Parsed parse(ConsumerRecord<String, String> record) {
        JsonNode node = null;
        try {
            node = record.value() == null ? null : objectMapper.readTree(record.value());
        } catch (JsonProcessingException e) {
            log.warn("[COUPON_KAFKA_BAD_JSON] offset={}, error={}", record.offset(), e.getOriginalMessage());
        }
        if (node == null) {
            return new Parsed(number(record.key()), null, null, false);
        }
        Long couponId = node.path("couponId").canConvertToLong() ? node.path("couponId").asLong() : null;
        Long userId = node.path("userId").canConvertToLong() ? node.path("userId").asLong() : null;
        String requestId = node.path("requestId").isTextual() && !node.path("requestId").asText().isBlank()
                ? node.path("requestId").asText() : null;
        boolean wellFormed = couponId != null && userId != null && requestId != null;
        return new Parsed(couponId != null ? couponId : number(record.key()), userId, requestId, wellFormed);
    }

    private static Long number(String value) {
        try {
            return value == null ? null : Long.valueOf(value);
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
