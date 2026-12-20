package com.mannschaft.app.auth.repository;

import com.mannschaft.app.auth.entity.UserEntity;
import java.util.List;
import java.util.Optional;

/** 複数鍵版の照合結果が単一の利用者を指すことを確認する。 */
final class UserEmailLookupResult {
    private UserEmailLookupResult() { }

    static Optional<UserEntity> resolve(List<UserEntity> rows) {
        if (rows.isEmpty()) return Optional.empty();
        UserEntity first = rows.get(0);
        if (first.getId() == null) throw new IllegalStateException("メール照合結果の ID がありません");
        for (UserEntity user : rows) {
            if (!first.getId().equals(user.getId())) {
                throw new IllegalStateException("メール照合の鍵版が異なる利用者を指しています");
            }
        }
        return Optional.of(first);
    }
}
