package groom.backend.interfaces.payment.persistence;

import groom.backend.domain.payment.model.PaymentCompensation;
import groom.backend.domain.payment.repository.PaymentCompensationRepository;
import jakarta.persistence.EntityManager;
import groom.backend.domain.payment.model.enums.CompensationStatus;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

@Repository
@RequiredArgsConstructor
public class PaymentCompensationRepositoryImpl implements PaymentCompensationRepository {

    // 선점 조회를 원자적 단일 문장으로 묶는 SQL. SELECT 로 후보를 고르는 서브쿼리에
    // FOR UPDATE SKIP LOCKED 를 걸어 다른 인스턴스가 잠근 행을 건너뛰고,
    // 그 결과를 바로 UPDATE...RETURNING 으로 커밋해 조회와 선점 사이에 틈이 없다
    // 고른 행은 MATERIALIZED CTE 로 한 번만 정한다 - WHERE id IN (… LIMIT … SKIP LOCKED) 는 실행 계획에 따라 LIMIT 보다 많은 행을 집는다
    // 선점 시각은 DB 의 now() 가 아니라 앱이 넘기는 :now 다 - 회수 기준(:staleThreshold)도 앱 시각이라, DB 세션 시간대가 앱의 저장 기준과 다르면
    // (컨테이너: DB UTC · 앱 Asia/Seoul) 방금 선점한 행이 9시간 묵은 것으로 보여 다른 서버가 다시 집고 같은 취소를 두 번 보낸다
    private static final String ACQUIRE_RETRYABLE_SQL = """
            WITH picked AS MATERIALIZED (
                SELECT id
                FROM payment_compensation
                WHERE (status IN ('PENDING', 'FAILED') AND next_retry_at <= :now)
                   OR (status = 'PROCESSING' AND updated_at <= :staleThreshold
                       AND COALESCE(next_retry_at, :now) <= :now)
                ORDER BY next_retry_at ASC NULLS LAST
                LIMIT :limit
                FOR UPDATE SKIP LOCKED)
            UPDATE payment_compensation c
            SET status = 'PROCESSING', updated_at = :now
            FROM picked WHERE c.id = picked.id
            RETURNING c.*
            """;

    private final SpringDataPaymentCompensationRepository jpa;
    private final EntityManager entityManager;

    @Override
    public PaymentCompensation save(PaymentCompensation compensation) {
        return jpa.save(compensation);
    }

    @Override
    public Optional<PaymentCompensation> findById(UUID id) {
        return jpa.findById(id);
    }

    @Override
    public Optional<PaymentCompensation> findByPaymentId(UUID paymentId) {
        return jpa.findByPaymentId(paymentId);
    }

    @Override
    @SuppressWarnings("unchecked")
    public List<PaymentCompensation> findRetryable(LocalDateTime now, LocalDateTime staleThreshold, int limit) {
        return entityManager.createNativeQuery(ACQUIRE_RETRYABLE_SQL, PaymentCompensation.class)
                .setParameter("now", now)
                .setParameter("staleThreshold", staleThreshold)
                .setParameter("limit", limit)
                .getResultList();
    }

    // 적재 계수용 - 선점 SQL 과 같은 WHERE 이나 LIMIT·FOR UPDATE 없이 총량만 센다
    private static final String COUNT_RETRYABLE_SQL = """
            SELECT count(*) FROM payment_compensation
            WHERE (status IN ('PENDING', 'FAILED') AND next_retry_at <= :now)
               OR (status = 'PROCESSING' AND updated_at <= :staleThreshold
                   AND COALESCE(next_retry_at, :now) <= :now)
            """;

    @Override
    public long countRetryable(LocalDateTime now, LocalDateTime staleThreshold) {
        Object result = entityManager.createNativeQuery(COUNT_RETRYABLE_SQL)
                .setParameter("now", now)
                .setParameter("staleThreshold", staleThreshold)
                .getSingleResult();
        return ((Number) result).longValue();
    }

    @Override
    public long countByStatus(CompensationStatus status) {
        return jpa.countByStatus(status);
    }
}
