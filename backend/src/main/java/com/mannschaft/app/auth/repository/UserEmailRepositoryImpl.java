package com.mannschaft.app.auth.repository;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.UserEmailLookup;
import jakarta.persistence.EntityManager;
import java.util.Optional;
import java.util.List;

/** 通常検索と退会済みを含む検索の対象範囲を維持する。 */
public class UserEmailRepositoryImpl implements UserEmailRepository {
    private final EntityManager entityManager;
    private final UserEmailLookup lookup;

    public UserEmailRepositoryImpl(EntityManager entityManager, UserEmailLookup lookup) {
        this.entityManager = entityManager;
        this.lookup = lookup;
    }

    @Override
    public Optional<UserEntity> findByEmail(String email) {
        if (email == null) return Optional.empty();
        return entityManager.createQuery("select u from UserEntity u where u.emailLookup = :key", UserEntity.class)
                .setParameter("key", lookup.key(email)).setMaxResults(1).getResultList().stream().findFirst();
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
        if (email == null) return Optional.empty();
        return entityManager.createNativeQuery("SELECT * FROM users WHERE email_lookup = :key", UserEntity.class)
                .setParameter("key", lookup.key(email)).setMaxResults(1).getResultList().stream()
                .map(UserEntity.class::cast).findFirst();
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
