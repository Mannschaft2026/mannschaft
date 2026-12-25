package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.function.Supplier;

/** authがusers行を保持し、別ドメインの独立処理のcommit完了まで待つ。 */
@Service
@RequiredArgsConstructor
public class UserOperationRunner {
    private final UserRowLockService userRowLockService;

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public <T> T withActiveUser(Long userId, Supplier<T> operation) {
        if (userRowLockService.lock(userId) != UserRowLockService.UserState.ACTIVE) {
            throw new BusinessException(UserOperationErrorCode.NOT_ALLOWED);
        }
        return operation.get();
    }
    /** 二人の現役ユーザーをID順でロックし、処理の確定まで保持する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public <T> T withActiveUsers(Long first, Long second, Supplier<T> operation) {
        var states = userRowLockService.lockAll(first, second);
        if (states.size() != 2 || states.values().stream().anyMatch(s -> s != UserRowLockService.UserState.ACTIVE)) {
            throw new BusinessException(UserOperationErrorCode.NOT_ALLOWED);
        }
        return operation.get();
    }

    /** 全員が現役であることを確認し、実行結果が確定するまで昇順に取得した users 行を保持する。 */
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED)
    public <T> T withActiveUsers(List<Long> userIds, Supplier<T> operation) {
        var states = userRowLockService.lockAll(userIds.toArray(Long[]::new));
        if (states.isEmpty() || states.size() != userIds.stream().distinct().count()
                || states.values().stream().anyMatch(s -> s != UserRowLockService.UserState.ACTIVE)) {
            throw new BusinessException(UserOperationErrorCode.NOT_ALLOWED);
        }
        return operation.get();
    }
}
