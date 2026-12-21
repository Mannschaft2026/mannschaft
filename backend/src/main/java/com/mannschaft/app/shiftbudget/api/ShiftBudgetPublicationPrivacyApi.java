package com.mannschaft.app.shiftbudget.api;

import com.mannschaft.app.shiftbudget.service.ShiftBudgetPublicationOperationJournal;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 公開予算の旧操作台帳から退会者の個人IDを消去する所有側の窓口。 */
@Component
@RequiredArgsConstructor
public class ShiftBudgetPublicationPrivacyApi {

    private final ShiftBudgetPublicationOperationJournal journal;

    /** 消去TXのコミット後に、個人IDを持つ旧操作行が残っていない場合だけ true を返す。 */
    public boolean eraseWithdrawnUserOperations(long userId) {
        return !journal.eraseWithdrawnUserOperations(userId).remaining();
    }
}
