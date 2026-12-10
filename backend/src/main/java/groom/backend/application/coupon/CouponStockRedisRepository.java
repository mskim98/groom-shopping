package groom.backend.application.coupon;

import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.RedisOperations;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.SessionCallback;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Repository;

/**
 * Redis 기반 쿠폰 재고 · 발급자 집합 · 요청 스트림 관리
 *
 * <p>kafka 접수는 같은 게이트를 스트림 적재 없이 쓴다({@link #reserve}) - 요청은 Kafka 토픽에 실린다
 *
 * <p>접수는 "중복 체크 → 재고 확인 → 차감 → 명단 등록 → 스트림 적재 → 상태 기록" 을 Lua 스크립트 한 번에 묶어
 * 서버 사이드에서 수행한다. 명령을 따로 보내면 원자성이 없어 재고만 깎이고 스트림에는 없는 요청이 생길 수 있다
 * <p>
 * 키: {@code coupon:{couponId}:stock} - 남은 재고 (INT), {@code coupon:{couponId}:issued_users} - 이미 발급받은 userId SET,
 * {@code coupon:{couponId}:req} - 확정 대기 요청 스트림, {@code coupon:{couponId}:dlq} - 처리하지 못한 요청 스트림
 */
// @Slf4j : Lombok이 log 객체 생성.
@Slf4j
// @Repository : 데이터 저장소 접근 계층임을 표시한다(여기선 DB가 아닌 Redis 접근 담당).
@Repository
// @RequiredArgsConstructor : final 필드(redisTemplate) 생성자 주입.
@RequiredArgsConstructor
public class CouponStockRedisRepository {

    // 한 쿠폰의 재고 키와 발급자 SET 키를 같은 해시 슬롯에 묶는다
    // Lua 가 두 키를 함께 다루므로, Cluster 에서 슬롯이 갈리면 CROSSSLOT 으로 항상 실패한다
    // 중괄호 안(couponId)만 슬롯 계산에 쓰이므로 두 키가 반드시 같은 노드에 놓인다
    private static final String KEY_PREFIX = "coupon:{";

    private static final String STATUS_KEY_PREFIX = "coupon:issue:status:";
    // 발행 결과를 끝내 모르는 요청의 표시(SET). 값은 requestId:couponId:userId - 재고를 되돌리지 못한 건을 조사할 때 본다
    private static final String PUBLISH_UNCERTAIN_KEY = "coupon:issue:publish-uncertain";
    private static final Duration PUBLISH_UNCERTAIN_TTL = Duration.ofDays(1);
    // 상태 키 만료. 클라이언트가 폴링하는 기간이고 지나면 UNKNOWN 으로 보인다
    private static final Duration STATUS_TTL = Duration.ofHours(1);

    public static String stockKey(Long couponId) {
        return KEY_PREFIX + couponId + "}:stock";
    }

    public static String issuedUsersKey(Long couponId) {
        return KEY_PREFIX + couponId + "}:issued_users";
    }

    public static String streamKey(Long couponId) {
        return KEY_PREFIX + couponId + "}:req";
    }

    public static String dlqKey(Long couponId) {
        return KEY_PREFIX + couponId + "}:dlq";
    }

    public static String statusKey(String requestId) {
        return STATUS_KEY_PREFIX + requestId;
    }

    /**
     * 접수 Lua. 반환 코드: 1=성공, 0=품절, -1=중복 발급, -2=미초기화.
     * KEYS[1]=재고 키, KEYS[2]=발급자 SET 키, KEYS[3]=요청 스트림 키, KEYS[4]=상태 키,
     * ARGV[1]=userId, ARGV[2]=requestId, ARGV[3]=상태 키 만료(초), ARGV[4]=처음 상태값(WAITING)
     *
     * <p>중복 검사를 재고 검사보다 앞에 둔다. 뒤에 두면 재고가 0 이 된 뒤로는
     * 이미 받은 사용자의 재요청까지 "품절"로 응답돼, 실패 집계에서 중복과 품절이 섞인다
     * 재고 소진은 이벤트 초반에 오므로 그 뒤의 요청이 다수다 - 오분류가 예외가 아니라 기본값이 된다
     *
     * <p>통과한 요청만 스트림과 상태 키에 쓴다. 거절된 요청은 아무것도 남기지 않는다
     */
    // shortcut: status 키는 {couponId} 슬롯이 아님 - 단일 Redis 에서만 한 스크립트로 동작, 클러스터로 가면 status SET 을 스크립트 밖으로 뺀다
    private static final RedisScript<Long> ENQUEUE_SCRIPT = new DefaultRedisScript<>(
            """
                    if redis.call('SISMEMBER', KEYS[2], ARGV[1]) == 1 then
                        return -1
                    end
                    local stock = tonumber(redis.call('GET', KEYS[1]))
                    if stock == nil then
                        return -2
                    end
                    if stock <= 0 then
                        return 0
                    end
                    redis.call('DECR', KEYS[1])
                    redis.call('SADD', KEYS[2], ARGV[1])
                    redis.call('XADD', KEYS[3], '*', 'userId', ARGV[1], 'requestId', ARGV[2])
                    redis.call('SET', KEYS[4], ARGV[4], 'EX', ARGV[3])
                    return 1
                    """,
            Long.class
    );

    /**
     * kafka 접수 Lua - {@link #ENQUEUE_SCRIPT} 에서 XADD 만 뺀 것. 반환 코드와 판정 순서가 같다
     * KEYS[1]=재고 키, KEYS[2]=발급자 SET 키, KEYS[3]=상태 키, ARGV 는 접수 Lua 와 같다
     */
    private static final RedisScript<Long> RESERVE_SCRIPT = new DefaultRedisScript<>(
            """
                    if redis.call('SISMEMBER', KEYS[2], ARGV[1]) == 1 then
                        return -1
                    end
                    local stock = tonumber(redis.call('GET', KEYS[1]))
                    if stock == nil then
                        return -2
                    end
                    if stock <= 0 then
                        return 0
                    end
                    redis.call('DECR', KEYS[1])
                    redis.call('SADD', KEYS[2], ARGV[1])
                    redis.call('SET', KEYS[3], ARGV[4], 'EX', ARGV[3])
                    return 1
                    """,
            Long.class
    );

    /**
     * 반납 Lua - 재고 키가 있을 때만 올린다. KEYS[1]=재고 키, KEYS[2]=발급자 SET 키, ARGV[1]=userId
     *
     * <p>INCR 은 없는 키를 1 로 만든다. Redis 가 비워진 직후 반납이 들어오면 재고 키가 1 로 생겨
     * 판정 근거가 없다는 신호(-2 → 503)가 사라진다. 키가 없으면 -2 를 돌려주고 아무것도 쓰지 않는다 -
     * 명단만 줄이면 복구가 DB 로 다시 세울 때 두 값이 어긋난다
     *
     * <p>명단에서 실제로 빠진 경우에만 올린다(-3 은 이미 풀린 예약). 예약 = 재고 차감 + 명단 등록이므로
     * 명단에 없으면 돌려줄 차감이 없고, 재전달된 배치가 같은 정리를 다시 불러도 재고가 한 번만 오른다
     */
    private static final RedisScript<Long> ROLLBACK_ISSUE_SCRIPT = new DefaultRedisScript<>(
            """
                    if redis.call('EXISTS', KEYS[1]) == 0 then
                        return -2
                    end
                    if redis.call('SREM', KEYS[2], ARGV[1]) == 1 then
                        return redis.call('INCRBY', KEYS[1], 1)
                    end
                    return -3
                    """,
            Long.class
    );

    private static final RedisScript<Long> ROLLBACK_STOCK_ONLY_SCRIPT = new DefaultRedisScript<>(
            """
                    if redis.call('EXISTS', KEYS[1]) == 1 then
                        return redis.call('INCRBY', KEYS[1], 1)
                    else
                        return -2
                    end
                    """,
            Long.class
    );

    /**
     * DB 에 발급 행이 있는 사용자를 명단에 넣고, 새로 들어간 수만큼 재고를 깎는다. 여러 번 · 여러 서버가 불러도 결과가 같고 재고를 올리지 않는다
     * 재고 키가 없으면 아무것도 쓰지 않는다(-2) - 그때는 복구가 DB 로 다시 세운다. KEYS[1]=재고 키, KEYS[2]=발급자 SET 키, ARGV=userId 들
     */
    private static final RedisScript<Long> REFLECT_ISSUED_SCRIPT = new DefaultRedisScript<>(
            """
                    if redis.call('EXISTS', KEYS[1]) == 0 then
                        return -2
                    end
                    local added = 0
                    for i = 1, #ARGV do
                        added = added + redis.call('SADD', KEYS[2], ARGV[i])
                    end
                    if added > 0 then
                        redis.call('DECRBY', KEYS[1], added)
                    end
                    return added
                    """,
            Long.class
    );
    private static final int REFLECT_CHUNK = 1000;

    // RedisTemplate : 스프링이 제공하는 Redis 명령 실행 도구. private final 로 안전하게 주입받는다.
    private final RedisTemplate<String, String> redisTemplate;

    /**
     * 쿠폰 재고를 초기화 (관리자가 쿠폰을 발행할 때 1회 호출)
     */
    public void initStock(Long couponId, Long quantity) {
        redisTemplate.opsForValue().set(stockKey(couponId), String.valueOf(quantity));
    }

    /**
     * 키가 아직 없을 때만 재고를 심는다(SETNX). 이미 값이 있으면 건드리지 않고 {@code false} 를 반환
     *
     * <p>워밍업 전용이다. 이벤트 진행 중에는 Redis 재고가 살아 있는 카운터이고 DB 수량은
     * 커밋이 끝난 발급까지만 반영하므로, 재기동 시 {@link #initStock}(SET)으로 덮으면
     * Lua 차감은 끝났으나 DB 커밋 전인 요청 수만큼 재고가 되살아난다.
     */
    public boolean initStockIfAbsent(Long couponId, Long quantity) {
        return Boolean.TRUE.equals(
                redisTemplate.opsForValue()
                        .setIfAbsent(stockKey(couponId), String.valueOf(quantity)));
    }

    public Long getStock(Long couponId) {
        String value = redisTemplate.opsForValue().get(stockKey(couponId));
        return value == null ? null : Long.parseLong(value);
    }

    /**
     * 접수 - 판정하고 통과하면 같은 스크립트 안에서 스트림에 싣고 상태를 WAITING 으로 남긴다
     *
     * @return {@link IssueResult#SUCCESS} / {@link IssueResult#OUT_OF_STOCK} / {@link IssueResult#ALREADY_ISSUED} /
     * {@link IssueResult#NOT_INITIALIZED}
     */
    public IssueResult enqueue(Long couponId, Long userId, String requestId) {
        List<String> keys = List.of(
                stockKey(couponId),
                issuedUsersKey(couponId),
                streamKey(couponId),
                statusKey(requestId)
        );
        Long result = redisTemplate.execute(ENQUEUE_SCRIPT, keys, userId.toString(), requestId,
                String.valueOf(STATUS_TTL.toSeconds()), CouponIssueStatus.WAITING);
        return toIssueResult(result);
    }

    /**
     * kafka 접수의 게이트 - {@link #enqueue} 와 같은 판정 · 예약 · WAITING 기록이고 스트림에는 싣지 않는다
     */
    public IssueResult reserve(Long couponId, Long userId, String requestId) {
        List<String> keys = List.of(stockKey(couponId), issuedUsersKey(couponId), statusKey(requestId));
        return toIssueResult(redisTemplate.execute(RESERVE_SCRIPT, keys, userId.toString(), requestId,
                String.valueOf(STATUS_TTL.toSeconds()), CouponIssueStatus.WAITING));
    }

    /** 요청이 어디에도 실리지 않아 requestId 를 클라이언트에게 주지 않을 때 WAITING 을 지운다 */
    public void deleteStatus(String requestId) {
        redisTemplate.delete(statusKey(requestId));
    }

    /**
     * 발행 결과를 모르는 요청을 대조 대상으로 표시한다. 재고는 건드리지 않는다
     * TTL 은 키 전체에 걸린다 - 표시가 들어올 때마다 갱신되므로 마지막 표시 하루 뒤에 사라진다
     */
    public void markPublishUncertain(String requestId, Long couponId, Long userId) {
        redisTemplate.opsForSet().add(PUBLISH_UNCERTAIN_KEY, requestId + ":" + couponId + ":" + userId);
        redisTemplate.expire(PUBLISH_UNCERTAIN_KEY, PUBLISH_UNCERTAIN_TTL);
    }

    private static IssueResult toIssueResult(Long result) {
        if (result == null) {
            return IssueResult.NOT_INITIALIZED;
        }
        return switch (result.intValue()) {
            case 1 -> IssueResult.SUCCESS;
            case 0 -> IssueResult.OUT_OF_STOCK;
            case -1 -> IssueResult.ALREADY_ISSUED;
            default -> IssueResult.NOT_INITIALIZED;
        };
    }

    /**
     * Lua 결과를 DB 커밋 실패 등으로 롤백해야 할 때 사용
     */
    public void rollbackIssue(Long couponId, Long userId) {
        Long result = redisTemplate.execute(ROLLBACK_ISSUE_SCRIPT,
                List.of(stockKey(couponId), issuedUsersKey(couponId)), userId.toString());
        warnIfKeyMissing(result, couponId);
    }

    /**
     * 상태 키를 한 번의 왕복으로 쓴다
     *
     * <p>건마다 왕복하면 배치로 줄인 왕복이 여기서 그대로 되살아난다.
     * SessionCallback 을 쓰는 이유 - 템플릿이 쓰던 직렬화를 그대로 탄다. 저수준 콜백으로 바이트를 직접 넣으면
     * 폴링이 읽는 쪽과 직렬화가 갈릴 수 있고, 그러면 상태가 늘 UNKNOWN 으로 보인다
     */
    public void setStatuses(Map<String, String> statusByRequestId) {
        if (statusByRequestId.isEmpty()) {
            return;
        }
        redisTemplate.executePipelined(new SessionCallback<Object>() {
            @Override
            @SuppressWarnings("unchecked")
            public Object execute(RedisOperations operations) {
                RedisOperations<String, String> ops = (RedisOperations<String, String>) operations;
                statusByRequestId.forEach((requestId, status) ->
                        ops.opsForValue().set(statusKey(requestId), status, STATUS_TTL));
                return null;
            }
        });
    }

    /**
     * 요청 스트림에 남은 항목 수(XLEN). 컨슈머가 확정하고 ack 한 항목은 스트림에서 지우므로 이 값이 곧 확정 대기분이다
     */
    public long streamLength(Long couponId) {
        Long size = redisTemplate.opsForStream().size(streamKey(couponId));
        return size == null ? 0L : size;
    }

    /**
     * 재고만 되돌린다. 발급자 SET 은 건드리지 않는다
     *
     * <p>DB 유니크 제약에 막힌 경우에 쓴다. 이미 쿠폰을 가진 사용자를 SET 에서 빼면
     * 게이트가 그를 다시 통과시켜 같은 실패를 무한 반복한다
     */
    public void rollbackStockOnly(Long couponId) {
        Long result = redisTemplate.execute(ROLLBACK_STOCK_ONLY_SCRIPT, List.of(stockKey(couponId)));
        warnIfKeyMissing(result, couponId);
    }

    // 키가 없어 반납하지 못한 경우다. 복구가 quantity − DB 발급 수로 다시 세우므로 이 반납분은 그 값에 이미 반영된다
    private void warnIfKeyMissing(Long result, Long couponId) {
        if (result != null && result == -2L) {
            log.warn("[COUPON_ROLLBACK_SKIPPED_KEY_MISSING] couponId={}", couponId);
        }
    }

    /**
     * 발급자 SET 에 사용자들을 더한다. 지우고 다시 만들지 않는다
     *
     * <p>합집합인 이유 : 재기동 시점에 Lua 게이트는 통과했으나 DB 커밋 전인 예약이 SET 에 있을 수 있다
     * DEL 후 DB 로 재구축하면 그 예약이 사라져 같은 사용자가 다시 통과한다 (재고 SETNX 와 같은 이유)
     *
     * @return 실제로 추가된 멤버 수 (이미 있던 것은 세지 않는다)
     */
    public long addIssuedUsers(Long couponId, Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return 0L;
        }
        String[] members = userIds.stream().map(String::valueOf).toArray(String[]::new);
        Long added = redisTemplate.opsForSet().add(issuedUsersKey(couponId), members);
        return added == null ? 0L : added;
    }

    /**
     * 게이트 밖(DB 경로)에서 발급된 사용자를 명단과 재고에 반영한다
     *
     * @return 재고 키가 없어 아무것도 쓰지 않았으면 false
     */
    public boolean reflectIssued(Long couponId, List<Long> userIds) {
        List<String> keys = List.of(stockKey(couponId), issuedUsersKey(couponId));
        for (int from = 0; from < userIds.size(); from += REFLECT_CHUNK) {
            Object[] chunk = userIds.subList(from, Math.min(from + REFLECT_CHUNK, userIds.size()))
                    .stream().map(String::valueOf).toArray();
            Long added = redisTemplate.execute(REFLECT_ISSUED_SCRIPT, keys, chunk);
            if (added != null && added == -2L) {
                return false;
            }
        }
        return true;
    }

    /** 발급자 SET 크기(SCARD). 보정 배치의 대조식에 쓴다 */
    public long countIssuedUsers(Long couponId) {
        Long size = redisTemplate.opsForSet().size(issuedUsersKey(couponId));
        return size == null ? 0L : size;
    }

    /** 발급자 SET 전량(SMEMBERS). 종료된 쿠폰의 고아 예약 회수에만 쓴다 */
    public Set<String> getIssuedUsers(Long couponId) {
        Set<String> members = redisTemplate.opsForSet().members(issuedUsersKey(couponId));
        return members == null ? Set.of() : members;
    }

    /** 발급자 SET 에서 제거(SREM). 제거된 멤버 수를 반환한다 */
    public long removeIssuedUsers(Long couponId, Collection<Long> userIds) {
        if (userIds == null || userIds.isEmpty()) {
            return 0L;
        }
        Object[] members = userIds.stream().map(String::valueOf).toArray();
        Long removed = redisTemplate.opsForSet().remove(issuedUsersKey(couponId), members);
        return removed == null ? 0L : removed;
    }

    public enum IssueResult {
        SUCCESS,
        OUT_OF_STOCK,
        ALREADY_ISSUED,
        NOT_INITIALIZED
    }
}
