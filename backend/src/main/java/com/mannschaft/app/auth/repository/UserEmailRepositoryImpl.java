package com.mannschaft.app.auth.repository;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.UserEmailLookup;
import com.mannschaft.app.auth.service.UserEmailRotationState;
import jakarta.persistence.EntityManager;
import java.util.List;
import java.util.Optional;

/** 通常検索と退会済みを含む検索の対象範囲を維持する。 */
public class UserEmailRepositoryImpl implements UserEmailRepository {
    private final EntityManager entityManager;
    private final UserEmailLookup lookup;
    private final UserEmailRotationState rotationState;

    public UserEmailRepositoryImpl(EntityManager entityManager, UserEmailLookup lookup,
            UserEmailRotationState rotationState) {
        this.entityManager = entityManager;
        this.lookup = lookup;
        this.rotationState = rotationState;
    }

    @Override
    public Optional<UserEntity> findByEmail(String email) {
        return findByEmailInternal(email, false);
    }

    @Override
    public boolean existsByEmail(String email) {
        return findByEmail(email).isPresent();
    }

    @Override
    public boolean existsByEmailIncludingDeleted(String email) {
        return findByEmailIncludingDeleted(email).isPresent();
    }

    @Override
    public Optional<UserEntity> findByEmailIncludingDeleted(String email) {
        return findByEmailInternal(email, true);
    }

    /** metadata と候補 ID を同じ SQL のスナップショットから取得する。 */
    @SuppressWarnings("unchecked")
    private Optional<UserEntity> findByEmailInternal(String email, boolean includingDeleted) {
        if (email == null) return Optional.empty();
        UserEmailLookup.SearchKeys keys = lookup.searchKeys(email);
        String sql = "SELECT m.active_slot, m.migration_state, m.migration_epoch, m.active_key_id, "
                + "m.lookup_key_check, m.pending_key_id, m.pending_key_check, u.id "
                + "FROM user_email_key_metadata m LEFT JOIN users u ON ("
                + "(m.migration_state = 'SINGLE' AND m.active_slot = 'A' AND u.email_lookup = :a) OR "
                + "(m.migration_state = 'DUAL' AND m.active_slot = 'A' "
                + "AND (u.email_lookup = :a OR u.email_lookup_next = :b))) "
                + (includingDeleted ? "" : "AND u.deleted_at IS NULL ")
                + "WHERE m.singleton_key = 1";
        List<Object[]> rows = entityManager.createNativeQuery(sql)
                .setParameter("a", keys.a()).setParameter("b", keys.b()).getResultList();
        if (rows.isEmpty()) throw new IllegalStateException("メール照合状態を取得できません");
        Object[] first = rows.get(0);
        var state = new UserEmailRotationState.Snapshot(first[0] == null ? null : first[0].toString(), (String) first[1],
                ((Number) first[2]).longValue(), (String) first[3], (String) first[4],
                (String) first[5], (String) first[6]);
        rotationState.requireLookupState(state);
        Long id = null;
        for (Object[] row : rows) {
            if (row[7] == null) continue;
            long candidate = ((Number) row[7]).longValue();
            if (id != null && id.longValue() != candidate) {
                throw new IllegalStateException("メール照合の鍵版が異なる利用者を指しています");
            }
            id = candidate;
        }
        if (id == null) return Optional.empty();
        if (includingDeleted) {
            return entityManager.createNativeQuery("SELECT * FROM users WHERE id = :id", UserEntity.class)
                    .setParameter("id", id).setMaxResults(1).getResultList().stream()
                    .map(UserEntity.class::cast).findFirst();
        }
        return entityManager.createQuery("SELECT u FROM UserEntity u WHERE u.id = :id", UserEntity.class)
                .setParameter("id", id).setMaxResults(1).getResultList().stream().findFirst();
    }

    /** DUAL 対応準備。異なる ID への一致は選び取らず異常にする。 */
    @SuppressWarnings("unchecked")
    Optional<UserEntity> findByLookupSlots(String slotA, String slotB, boolean includingDeleted) {
        if (slotA == null || slotB == null) {
            throw new IllegalArgumentException("メール照合の両スロットが必要です");
        }
        String sql = "SELECT * FROM users WHERE (email_lookup = :a OR email_lookup_next = :b)"
                + (includingDeleted ? "" : " AND deleted_at IS NULL");
        List<UserEntity> rows = entityManager.createNativeQuery(sql, UserEntity.class)
                .setParameter("a", slotA).setParameter("b", slotB).getResultList();
        return UserEmailLookupResult.resolve(rows);
    }
}
