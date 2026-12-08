package groom.backend.application.coupon;

import groom.backend.domain.coupon.model.entity.Coupon;
import groom.backend.domain.coupon.repository.CouponIssueRepository;
import groom.backend.domain.coupon.repository.CouponRepository;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.stereotype.Service;

/**
 * Redis 소실 복구 - 발급 이력으로 재고를 되세운다
 *
 * <p>Redis 가 통째로 사라지면 재고 키 · 발급자 명단 · 요청 스트림이 함께 없어진다
 * 복원값은 {@code quantity − DB 발급 수} 다. 대기 중이던 요청은 같은 Redis 의 스트림에 있다가 재고 키와 함께 사라졌으므로
 * 따로 뺄 항목이 없고, 그 요청의 자리는 다시 열린다(클라이언트의 상태 키도 함께 사라져 UNKNOWN 으로 보인다)
 * <p>kafka 전략의 대기 요청은 토픽에 남아 있어 복원값이 그만큼 많게 선다. 랙을 빼지 않는 대신 컨슈머의 수량 상한이 초과 확정을 막고,
 * 자리를 못 얻은 요청은 품절로 마감된다
 *
 * <p>세 겹으로 막는다
 * <ol>
 *   <li>AOF {@code everysec} 로 소실 자체를 최대 1 초치로 줄인다</li>
 *   <li>그래도 사라지면 여기서 DB 발급 수로 복원한다</li>
 *   <li>복원 뒤 새 접수와 DB 경로 · 스트림 컨슈머의 수량 상한이 {@code quantity} 를 넘는 확정을 막는다</li>
 * </ol>
 *
 * <p>복구가 도는 동안 접수를 받지 않는다. 재고를 세우는 중에 요청을 받으면
 * 판정 근거가 아직 없는 상태에서 통과 여부를 정하게 된다
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CouponStockRecoveryService {

    private static final int PAGE_SIZE = 500;

    private final CouponRepository couponRepository;
    private final CouponIssueRepository couponIssueRepository;
    private final CouponStockRedisRepository couponStockRedisRepository;

    // 접수 경로가 읽는다. 복구 중에는 게이트를 돌리지 않고 503 으로 돌려보낸다
    private final AtomicBoolean recovering = new AtomicBoolean(false);

    public boolean isRecovering() {
        return recovering.get();
    }

    // 이 서버가 DB 경로로 발급해 Redis 에 아직 반영하지 않은 쿠폰. 값은 표시할 때마다 새 객체라, 반영하는 동안 들어온 표시는 지워지지 않는다
    // shortcut: 메모리에만 둔다 - 반영 전에 서버가 죽으면 그 발급분은 컨슈머의 수량 상한이 막고(FAILED), DB 에 두려면 스키마가 필요하다
    private final Map<Long, Object> bypassed = new ConcurrentHashMap<>();
    // 반영이 끝나기 전에 같은 쿠폰의 다른 접수가 게이트를 지나지 않게 쿠폰마다 잠근다
    private final Map<Long, ReentrantLock> reflecting = new ConcurrentHashMap<>();

    /** DB 경로 발급이 커밋된 뒤에 부른다 */
    public void markBypassed(Long couponId) {
        bypassed.put(couponId, new Object());
    }

    /**
     * DB 경로 발급분이 남아 있으면 Redis 의 명단 · 재고에 반영한다. 게이트를 부르기 전에 부른다
     * DB 의 발급자 전원을 읽으므로 다른 서버가 DB 경로로 발급한 것도 함께 반영된다. Redis 가 아직 끊겨 있으면 던지고 표시는 남는다
     */
    public void reflectBypassed(Long couponId) {
        if (!bypassed.containsKey(couponId)) {
            return;
        }
        ReentrantLock lock = reflecting.computeIfAbsent(couponId, id -> new ReentrantLock());
        lock.lock();
        try {
            Object mark = bypassed.get(couponId);
            if (mark == null) {
                return;
            }
            // 재고 키가 없으면 표시를 남긴다 - 복구가 이 발급보다 먼저 센 값을 심을 수 있어, 키가 선 뒤에 다시 반영한다
            if (couponStockRedisRepository.reflectIssued(couponId, couponIssueRepository.findUserIdsByCouponId(couponId))) {
                bypassed.remove(couponId, mark);
                log.warn("[COUPON_BYPASS_REFLECTED] couponId={}", couponId);
            }
        } finally {
            lock.unlock();
        }
    }

    /** 접수가 없는 서버도 반영하게 주기 검사가 부른다 */
    public void reflectAllBypassed() {
        bypassed.keySet().forEach(this::reflectBypassed);
    }

    // 마지막 검사에서 재고 키가 없는 활성 쿠폰이 있었는가. 헬스 체크가 읽기만 한다 - 키를 읽는 일은 복구 스레드가 한다
    private final AtomicBoolean stockMissing = new AtomicBoolean(false);

    public boolean isStockMissing() {
        return stockMissing.get();
    }

    /**
     * 재고 키가 없는 활성 쿠폰이 하나라도 있으면 {@link #recoverAll()} 을 돌린다
     *
     * <p>호출처는 부팅 워밍업, 헬스 체크, 주기 검사({@code coupon.recovery.check-ms})다. Redis 가 비워진 뒤 재기동 없이도 복구가 돌게 하려는 것이다
     * 키가 모두 있으면 DB 발급 수도 세지 않는다 - 헬스 체크마다 쿠폰 전체의 COUNT 를 돌릴 이유가 없다
     *
     * @return 복구를 돌렸으면 true
     */
    public boolean recoverIfStockMissing() {
        boolean missing = hasActiveCouponWithoutStock();
        stockMissing.set(missing);
        if (!missing) {
            return false;
        }
        recoverAll();
        // 복구가 예외로 끝났다면 키는 여전히 없다 - 다음 검사가 다시 시도할 때까지 그 사실을 남긴다
        stockMissing.set(hasActiveCouponWithoutStock());
        return true;
    }

    private boolean hasActiveCouponWithoutStock() {
        long lastId = 0L;
        List<Coupon> page;
        do {
            page = couponRepository.findActiveByIdGreaterThan(lastId, PageRequest.of(0, PAGE_SIZE));
            for (Coupon coupon : page) {
                if (couponStockRedisRepository.getStock(coupon.getId()) == null) {
                    return true;
                }
                lastId = coupon.getId();
            }
        } while (page.size() == PAGE_SIZE);
        return false;
    }

    /**
     * 재고 키가 사라진 활성 쿠폰을 전부 되세운다
     *
     * <p>재고를 먼저 세우고 명단은 나중에 채운다. 재고가 없으면 판정 자체가 불가능하지만
     * 명단은 없어도 {@code uq_coupon_issue_user} 가 중복을 막아 준다 - 급한 것을 먼저 세운다
     */
    public void recoverAll() {
        if (!recovering.compareAndSet(false, true)) {
            log.warn("[COUPON_RECOVERY_ALREADY_RUNNING]");
            return;
        }
        try {
            long lastId = 0L;
            int recovered = 0;
            List<Coupon> page;
            do {
                page = couponRepository.findActiveByIdGreaterThan(lastId, PageRequest.of(0, PAGE_SIZE));
                for (Coupon coupon : page) {
                    if (recoverOne(coupon)) {
                        recovered++;
                    }
                    lastId = coupon.getId();
                }
            } while (page.size() == PAGE_SIZE);
            log.info("[COUPON_RECOVERY_DONE] 복원 {}건", recovered);
        } finally {
            recovering.set(false);
        }
    }

    /**
     * @return 실제로 심었으면 true
     */
    private boolean recoverOne(Coupon coupon) {
        Long couponId = coupon.getId();
        if (couponStockRedisRepository.getStock(couponId) != null) {
            // 살아 있는 카운터다. 덮으면 게이트 통과분이 되살아난다
            return false;
        }
        long quantity = coupon.getQuantity() == null ? 0L : coupon.getQuantity();
        long confirmed = couponIssueRepository.countByCoupon_Id(couponId);
        List<Long> issuedUsers = couponIssueRepository.findUserIdsByCouponId(couponId);
        // 세고 나서 명단을 읽는 사이에 DB 경로가 발급했으면 명단이 더 크다 - 명단에 든 사람의 몫은 재고에서도 빠져야 한다
        confirmed = Math.max(confirmed, issuedUsers.size());
        long remaining = quantity - confirmed;

        if (remaining < 0) {
            // 이미 넘었다. 0 으로 막고 알린다 - 되돌리는 것은 사람이 정할 문제다
            log.error("[COUPON_OVER_ISSUED_ON_RECOVERY] couponId={}, quantity={}, confirmed={}",
                    couponId, quantity, confirmed);
            remaining = 0;
        }
        // 명단이 먼저다. 재고 키가 먼저 생기면 명단이 비어 있는 동안 이미 받은 사용자가 게이트를 다시 통과한다
        // 키가 없는 동안 접수는 NOT_INITIALIZED 로 503 을 받으므로 이 순서로 열어도 닫힌 채 복원된다
        couponStockRedisRepository.addIssuedUsers(couponId, issuedUsers);
        boolean planted = couponStockRedisRepository.initStockIfAbsent(couponId, remaining);
        if (planted) {
            log.warn("[COUPON_STOCK_RECOVERED] couponId={}, remaining={}, confirmed={}",
                    couponId, remaining, confirmed);
        }
        return planted;
    }
}
