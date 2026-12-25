package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.UserOperationErrorCode;
import com.mannschaft.app.common.BusinessException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/** 非TX入口で受付を制限し、別Runnerのauthトランザクションへ委譲する。 */
@Service
@RequiredArgsConstructor
public class UserOperationGuard {
    private final UserOperationAdmission admission;
    private final UserOperationRunner runner;

    public <T> T withActiveUser(Long userId, Supplier<T> operation) {
        if (userId == null || operation == null) {
            throw new IllegalArgumentException("本人操作の指定が不正です");
        }
        return admit(UserOperationAdmission.ConnectionBudget.TWO, () -> runner.withActiveUser(userId, operation));
    }

    /**
     * 現役である必要のある全員をロックし、別ドメインの操作が確定するまで保持する。
     * 呼び出し側は独立トランザクションとその入れ子・コミット後の同期処理を含む接続予算を指定する。
     */
    public <T> T withActiveUsers(List<Long> userIds, UserOperationAdmission.ConnectionBudget budget,
                                 Supplier<T> operation) {
        if (userIds == null || userIds.isEmpty() || userIds.stream().anyMatch(Objects::isNull) || operation == null) {
            throw new IllegalArgumentException("本人操作の指定が不正です");
        }
        List<Long> participants = List.copyOf(userIds);
        return admit(budget, () -> runner.withActiveUsers(participants, operation));
    }

    private <T> T admit(UserOperationAdmission.ConnectionBudget budget, Supplier<T> operation) {
        try {
            return admission.execute(budget, operation);
        } catch (UserOperationAdmission.Rejected rejected) {
            throw new BusinessException(UserOperationErrorCode.UNAVAILABLE);
        }
    }
}
