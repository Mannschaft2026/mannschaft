package com.mannschaft.app.auth.repository;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.UserEmailLookup;
import com.mannschaft.app.auth.service.UserEmailRotationState;
import com.mannschaft.app.common.EncryptionServiceHolder;
import jakarta.persistence.EntityManager;
import jakarta.persistence.Query;
import java.util.List;
import java.util.Objects;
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

    private static final String MATCH = """
            ((m.active_slot = 'A' AND (u.email_lookup = :current
                OR (m.migration_state IN ('DUAL', 'VERIFIED', 'PROMOTED') AND u.email_lookup_next = :next)))
            OR (m.active_slot = 'B' AND (u.email_lookup_next = :current
                OR (m.migration_state IN ('DUAL', 'VERIFIED', 'PROMOTED') AND u.email_lookup = :next))))
            """;

    /** metadata と entity・両列を同じ SQL のスナップショットで取得する。 */
    @SuppressWarnings("unchecked")
    private Optional<UserEntity> findByEmailInternal(String email, boolean includingDeleted) {
        if (email == null) return Optional.empty();
        UserEmailLookup.SearchKeys keys = lookup.searchKeys(email);
        String sql = "SELECT u.*, m.active_slot AS snap_slot, m.migration_state AS snap_state, "
                + "m.migration_epoch AS snap_epoch, m.active_key_id AS snap_key_id, "
                + "m.lookup_key_check AS snap_key_check, m.pending_key_id AS snap_pending_id, "
                + "m.pending_key_check AS snap_pending_check, u.email_lookup AS snap_lookup_a, "
                + "u.email_lookup_next AS snap_lookup_b, u.email_ciphertext AS snap_ciphertext, "
                + "CASE WHEN u.deleted_at IS NULL THEN 0 ELSE 1 END AS snap_deleted, "
                + UserEmailRotationState.ACTIVATED_OPERATION + " AS snap_operation FROM user_email_key_metadata m LEFT JOIN users u ON " + MATCH + " "
                + (includingDeleted ? "" : "AND u.deleted_at IS NULL ")
                + "WHERE m.singleton_key = 1";
        List<Object[]> rows = entityManager.createNativeQuery(sql, "UserEmailSnapshot")
                .setParameter("current", keys.current()).setParameter("next", keys.next()).getResultList();
        if (rows.isEmpty()) throw new IllegalStateException("メール照合状態を取得できません");
        Object[] first = rows.get(0);
        var state = new UserEmailRotationState.Snapshot((String) first[1], (String) first[2],
                ((Number) first[3]).longValue(), (String) first[4], (String) first[5],
                (String) first[6], (String) first[7], ((Number) first[12]).intValue() != 0);
        rotationState.requireLookupState(state);
        UserEntity candidate = null;
        Object[] selected = null;
        for (Object[] row : rows) {
            UserEntity user = (UserEntity) row[0];
            if (user == null) continue;
            if (candidate != null && !candidate.getId().equals(user.getId())) {
                throw new IllegalStateException("メール照合の鍵版が異なる利用者を指しています");
            }
            candidate = user;
            selected = row;
        }
        if (candidate == null) return Optional.empty();
        // すでに管理中の entity が SQL 投影より古い場合は返さない。
        String slotA = (String) selected[8];
        String slotB = (String) selected[9];
        String ciphertext = (String) selected[10];
        boolean deleted = ((Number) selected[11]).intValue() != 0;
        if (!Objects.equals(candidate.getEmailLookup(), slotA)
                || !Objects.equals(candidate.getEmailLookupNext(), slotB)
                || (candidate.getDeletedAt() != null) != deleted
                || !Objects.equals(candidate.getEmail(),
                        EncryptionServiceHolder.getEncryptionService().decrypt(ciphertext))) return Optional.empty();
        var candidateValues = lookup.searchKeys(candidate.getEmail()).forSlots(state.slot(), state.hasPendingLookup());
        boolean activeA = state.slot() == UserEmailLookup.Slot.A;
        if (!matchesStored(candidateValues.a(), slotA, !activeA && "DUAL".equals(state.state()))
                || !matchesStored(candidateValues.b(), slotB, activeA && "DUAL".equals(state.state()))) {
            return Optional.empty();
        }
        if (!stillMatches(candidate.getId(), keys, state, slotA, slotB, ciphertext, includingDeleted)) {
            verifyStateUnchanged(state);
            return Optional.empty();
        }
        return Optional.of(candidate);
    }

    private static boolean matchesStored(String expected, String stored, boolean mayBeMissing) {
        return Objects.equals(expected, stored) || (mayBeMissing && stored == null);
    }

    /** 同じ状態と保存値が現時点でも成立する場合だけ返す。 */
    private boolean stillMatches(Long id, UserEmailLookup.SearchKeys keys, UserEmailRotationState.Snapshot state,
            String slotA, String slotB, String ciphertext, boolean includingDeleted) {
        String sql = "SELECT u.id FROM user_email_key_metadata m STRAIGHT_JOIN users u ON u.id = :id "
                + "WHERE m.singleton_key = 1 AND m.active_slot = :slot AND m.migration_state = :state "
                + "AND m.migration_epoch = :epoch AND m.active_key_id = :keyId AND m.lookup_key_check = :keyCheck "
                + "AND m.pending_key_id <=> :pendingId AND m.pending_key_check <=> :pendingCheck "
                + "AND (" + UserEmailRotationState.ACTIVATED_OPERATION + ") = :activatedOperation "
                + "AND " + MATCH
                + " AND (u.email_lookup <=> :storedA OR (m.migration_state = 'DUAL' AND m.active_slot = 'B' "
                + "AND :storedA IS NULL AND u.email_lookup = :next)) "
                + "AND (u.email_lookup_next <=> :storedB OR (m.migration_state = 'DUAL' AND m.active_slot = 'A' "
                + "AND :storedB IS NULL AND u.email_lookup_next = :next)) "
                + "AND BINARY u.email_ciphertext = BINARY :ciphertext "
                + (includingDeleted ? "" : "AND u.deleted_at IS NULL ");
        Query query = entityManager.createNativeQuery(sql).setParameter("id", id)
                .setParameter("slot", state.activeSlot()).setParameter("state", state.state())
                .setParameter("epoch", state.epoch()).setParameter("keyId", state.activeKeyId())
                .setParameter("keyCheck", state.activeKeyCheck()).setParameter("pendingId", state.pendingKeyId())
                .setParameter("pendingCheck", state.pendingKeyCheck())
                .setParameter("activatedOperation", state.activatedOperation() ? 1 : 0)
                .setParameter("current", keys.current())
                .setParameter("next", keys.next()).setParameter("storedA", slotA).setParameter("storedB", slotB)
                .setParameter("ciphertext", ciphertext);
        return !query.getResultList().isEmpty();
    }

    @SuppressWarnings("unchecked")
    private void verifyStateUnchanged(UserEmailRotationState.Snapshot expected) {
        List<Object[]> rows = entityManager.createNativeQuery("SELECT active_slot, migration_state, migration_epoch, "
                + "active_key_id, lookup_key_check, pending_key_id, pending_key_check, "
                + UserEmailRotationState.ACTIVATED_OPERATION
                + " FROM user_email_key_metadata m WHERE singleton_key = 1").getResultList();
        if (rows.size() != 1) throw new IllegalStateException("メール照合状態を取得できません");
        Object[] row = rows.get(0);
        var actual = new UserEmailRotationState.Snapshot(row[0] == null ? null : row[0].toString(), (String) row[1],
                ((Number) row[2]).longValue(), (String) row[3], (String) row[4], (String) row[5],
                (String) row[6], Boolean.TRUE.equals(row[7]) || (row[7] instanceof Number n && n.intValue() != 0));
        rotationState.requireLookupState(actual);
        if (!actual.equals(expected)) throw new IllegalStateException("メール照合状態が途中で変わりました");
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
