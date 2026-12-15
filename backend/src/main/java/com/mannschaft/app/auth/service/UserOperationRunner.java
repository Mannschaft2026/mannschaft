package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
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
    @Transactional(propagation = Propagation.REQUIRES_NEW, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
    public <T> T withActiveUsers(Long first, Long second, Supplier<T> operation) {
        var states = userRowLockService.lockAll(first, second);
        if (states.size() != 2 || states.values().stream().anyMatch(s -> s != UserRowLockService.UserState.ACTIVE)) {
            throw new BusinessException(UserOperationErrorCode.NOT_ALLOWED);
        }
        return operation.get();
    }
}
