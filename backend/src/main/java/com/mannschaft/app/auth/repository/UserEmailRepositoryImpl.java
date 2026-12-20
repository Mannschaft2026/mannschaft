package com.mannschaft.app.auth.repository;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.service.UserEmailLookup;
import jakarta.persistence.EntityManager;
import java.util.Optional;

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
        return entityManager.createNativeQuery("SELECT * FROM users WHERE email_lookup = :key LIMIT 1", UserEntity.class)
                .setParameter("key", lookup.key(email)).setMaxResults(1).getResultList().stream()
                .map(UserEntity.class::cast).findFirst();
    }
}
