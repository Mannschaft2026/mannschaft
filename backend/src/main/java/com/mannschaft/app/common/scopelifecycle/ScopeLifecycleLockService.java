package com.mannschaft.app.common.scopelifecycle;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorCode;
import com.mannschaft.app.common.UuidV7;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.persistence.Query;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.util.Comparator;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * スコープの論理削除と保存を、業務トランザクションと同じ InnoDB 行ロックで直列化する。
 *
 * <p>世代は論理削除専用であり、アーカイブや解除では進めない。技術的なロック行は削除後も残し、
 * 世代を戻さない。認可前の読み取りは行を作らず、認可拒否では書き込みもロック取得も生じない。
 * 業務データや他ドメインの Repository には依存しない。</p>
 */
@Service
public class ScopeLifecycleLockService {

    @PersistenceContext
    private EntityManager entityManager;

    /** 認可前・業務 TX 外から、PRIMARY の新しい取引で論理削除世代を読む。初回の行なしは世代0。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public long readGeneration(ScopeLifecycleKind scopeKind, Long scopeId) {
        List<?> rows = generationQuery(scopeKind, scopeId, false).getResultList();
        return rows.isEmpty() ? 0L : ((Number) rows.getFirst()).longValue();
    }

    /** 認可済みの書込全体を共通ロックで包む。既存の各書込サービスはこの TX に参加する。 */
    @Transactional
    public <T> T withLockedGeneration(ExpectedGeneration expected, Supplier<T> operation) {
        lockAndCheckGeneration(expected.kind(), expected.id(), expected.generation(), expected.rejectionCode());
        return operation.get();
    }

    /** 業務 TX の先頭で共通行をロックし、認可前から論理削除が割り込んでいないことを確かめる。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockAndCheckGeneration(ScopeLifecycleKind scopeKind, Long scopeId,
            long expectedGeneration, ErrorCode rejectionCode) {
        acquire(scopeKind, scopeId);
        checkGeneration(new ExpectedGeneration(scopeKind, scopeId, expectedGeneration, rejectionCode));
    }

    /**
     * 複数の親を同じ業務TXでロックする。取得順をスコープで統一し、拒否理由は呼出元の優先順で判定する。
     * 同じ親を別々に認可した場合も、両方の取得時点の世代を検証する。
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void lockAndCheckGenerations(List<ExpectedGeneration> expectedGenerations) {
        expectedGenerations.stream()
                .map(expected -> new ScopeKey(expected.kind(), expected.id()))
                .distinct()
                .sorted(Comparator.comparing(ScopeKey::kind).thenComparing(ScopeKey::id))
                .forEachOrdered(key -> acquire(key.kind(), key.id()));
        expectedGenerations.forEach(this::checkGeneration);
    }

    public record ExpectedGeneration(ScopeLifecycleKind kind, Long id, long generation, ErrorCode rejectionCode) {
    }

    private record ScopeKey(ScopeLifecycleKind kind, Long id) {
    }

    private void checkGeneration(ExpectedGeneration expected) {
        // ロック待ち前の MVCC snapshot を使わず、最新の値を locking read で読む。
        long current = ((Number) generationQuery(expected.kind(), expected.id(), true).getSingleResult()).longValue();
        if (current != expected.generation()) {
            throw new BusinessException(expected.rejectionCode());
        }
    }

    /** 論理削除 TX の先頭で共通行をロックし、同じ取引で世代を進める。rollback では世代も戻る。 */
    @Transactional(propagation = Propagation.MANDATORY)
    public void advanceGeneration(ScopeLifecycleKind scopeKind, Long scopeId) {
        acquire(scopeKind, scopeId);
        entityManager.createNativeQuery("UPDATE scope_lifecycle_locks SET generation = generation + 1 "
                        + "WHERE scope_kind = ?1 AND scope_id = ?2")
                .setParameter(1, scopeKind.name()).setParameter(2, scopeId).executeUpdate();
    }

    private void acquire(ScopeLifecycleKind scopeKind, Long scopeId) {
        // 明示解放しない。業務 TX の commit/rollback まで InnoDB が保持する。
        UUID id = UuidV7.generate();
        byte[] idBytes = ByteBuffer.allocate(16)
                .putLong(id.getMostSignificantBits()).putLong(id.getLeastSignificantBits()).array();
        entityManager.createNativeQuery("INSERT INTO scope_lifecycle_locks (id, scope_kind, scope_id, generation) "
                        + "VALUES (?1, ?2, ?3, 0) ON DUPLICATE KEY UPDATE scope_kind = scope_kind")
                .setParameter(1, idBytes).setParameter(2, scopeKind.name()).setParameter(3, scopeId).executeUpdate();
    }

    private Query generationQuery(ScopeLifecycleKind scopeKind, Long scopeId, boolean locking) {
        return entityManager.createNativeQuery("SELECT generation FROM scope_lifecycle_locks "
                        + "WHERE scope_kind = ?1 AND scope_id = ?2" + (locking ? " FOR UPDATE" : ""))
                .setParameter(1, scopeKind.name()).setParameter(2, scopeId);
    }
}
