package com.mannschaft.app.auth.repository;

import com.mannschaft.app.auth.entity.UserEntity;
import java.util.Optional;

/** メールの照合は旧DB照合順序に対応する検索キーを使用する。 */
public interface UserEmailRepository {
    Optional<UserEntity> findByEmail(String email);
    boolean existsByEmail(String email);
    boolean existsByEmailIncludingDeleted(String email);
    Optional<UserEntity> findByEmailIncludingDeleted(String email);
}
