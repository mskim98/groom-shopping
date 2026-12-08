package groom.backend.interfaces.payment.persistence;

import groom.backend.domain.payment.model.Payment;
import groom.backend.domain.payment.model.enums.PaymentStatus;
import groom.backend.domain.payment.repository.PaymentRepository;
import jakarta.persistence.EntityManager;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

// @Repository : 영속성 계층 빈. 도메인의 PaymentRepository 인터페이스를 JPA로 '구현'한 어댑터.
// 도메인은 인터페이스만 알고, 실제 DB 접근은 Spring Data JPA에 위임한다(의존성 역전).
@Repository
// @RequiredArgsConstructor : final 필드 생성자 주입.
@RequiredArgsConstructor
public class PaymentRepositoryImpl implements PaymentRepository {

    // private final : 실제 DB 쿼리를 수행하는 Spring Data 리포지토리. 스프링이 주입.
    private final SpringDataPaymentRepository springDataPaymentRepository;
    private final EntityManager entityManager;

    // READY 대사의 선점. FOR UPDATE SKIP LOCKED 로 집으면서 같은 문장에서 updated_at 을 지금으로 올려, 다른 인스턴스와 다음 회차가
    // 이 결제를 stale 기준(5분) 동안 다시 집지 못하게 한다. 대사가 REQUIRES_NEW 로 같은 행을 쓰므로 잠금을 대사 끝까지 쥐지 않는다
    // 한 번 집은 결제는 stale-after 가 지난 뒤에야 다시 보인다(임대). 트랜잭션 안에서 행 잠금을 쥐면 REQUIRES_NEW 쓰기가 그 잠금을 기다려 교착한다
    // 고른 행을 MATERIALIZED CTE 로 한 번만 정한다 - WHERE id IN (… LIMIT … SKIP LOCKED) 는 실행 계획에 따라 안쪽 조회가 여러 번 돌아 LIMIT 보다 많은 행을 집는다(2건 요청에 4건)
    // 임대 시각은 DB 의 now() 가 아니라 앱 시각(:now)이다 - 다음 회차의 기준도 앱 시각이라 두 기준이 다르면 임대가 지켜지지 않는다
    private static final String CLAIM_STALE_READY_SQL = """
            WITH picked AS MATERIALIZED (
                SELECT id FROM payment
                WHERE status = 'READY' AND updated_at < :cutoff
                ORDER BY updated_at ASC
                LIMIT :limit
                FOR UPDATE SKIP LOCKED)
            UPDATE payment p SET updated_at = :now
            FROM picked WHERE p.id = picked.id
            RETURNING p.*
            """;

    // PENDING 대사의 선점 - READY 대사와 같은 모양이다(MATERIALIZED CTE 로 고른 행만 FOR UPDATE SKIP LOCKED 로 집고 같은 문장에서 updated_at 을 올려 임대한다)
    // 승인 요청 표시가 없는 PENDING(주문만 만들고 결제하지 않은 행)은 대상이 아니다 - V28 의 부분 인덱스가 표시 있는 PENDING 행만 담는다
    private static final String CLAIM_STALE_PENDING_SQL = """
            WITH picked AS MATERIALIZED (
                SELECT id FROM payment
                WHERE status = 'PENDING' AND requested_at IS NOT NULL AND requested_at < :requestedBefore AND updated_at < :leasedBefore
                ORDER BY requested_at ASC
                LIMIT :limit
                FOR UPDATE SKIP LOCKED)
            UPDATE payment p SET updated_at = :now
            FROM picked WHERE p.id = picked.id
            RETURNING p.*
            """;

    @Override
    public Payment save(Payment payment) {
        return springDataPaymentRepository.save(payment);
    }

    @Override
    public Optional<Payment> findById(UUID id) {
        return springDataPaymentRepository.findById(id);
    }

    @Override
    public Optional<Payment> findByOrderId(UUID orderId) {
        return springDataPaymentRepository.findByOrderId(orderId);
    }

    @Override
    public Optional<Payment> findByPaymentKey(String paymentKey) {
        return springDataPaymentRepository.findByPaymentKeyValue(paymentKey);
    }

    @Override
    public List<Payment> findByUserId(Long userId) {
        return springDataPaymentRepository.findByUserId(userId);
    }

    @Override
    public List<Payment> findByUserIdAndStatus(Long userId, PaymentStatus status) {
        return springDataPaymentRepository.findByUserIdAndStatus(userId, status);
    }

    @Override
    public boolean existsByOrderId(UUID orderId) {
        return springDataPaymentRepository.existsByOrderId(orderId);
    }

    @Override
    @Transactional
    @SuppressWarnings("unchecked")
    public List<Payment> findStaleReady(LocalDateTime cutoff, int limit) {
        return entityManager.createNativeQuery(CLAIM_STALE_READY_SQL, Payment.class)
                .setParameter("cutoff", cutoff)
                .setParameter("now", LocalDateTime.now())
                .setParameter("limit", limit)
                .getResultList();
    }

    @Override
    @Transactional
    @SuppressWarnings("unchecked")
    public List<Payment> findStalePending(LocalDateTime requestedBefore, LocalDateTime leasedBefore, int limit) {
        return entityManager.createNativeQuery(CLAIM_STALE_PENDING_SQL, Payment.class)
                .setParameter("requestedBefore", requestedBefore)
                .setParameter("leasedBefore", leasedBefore)
                .setParameter("now", LocalDateTime.now())
                .setParameter("limit", limit)
                .getResultList();
    }

    @Override
    @Transactional
    public int markApprovalRequested(UUID paymentId, String paymentKey, LocalDateTime requestedAt) {
        return entityManager.createNativeQuery("""
                        UPDATE payment SET payment_key = :paymentKey, requested_at = :requestedAt, updated_at = :requestedAt
                        WHERE id = :id AND status = 'PENDING' AND (payment_key IS NULL OR payment_key = :paymentKey)
                        """)
                .setParameter("paymentKey", paymentKey)
                .setParameter("requestedAt", requestedAt)
                .setParameter("id", paymentId)
                .executeUpdate();
    }

    @Override
    public void delete(Payment payment) {
        springDataPaymentRepository.delete(payment);
    }

    @Override
    public void deleteById(UUID id) {
        springDataPaymentRepository.deleteById(id);
    }
}
