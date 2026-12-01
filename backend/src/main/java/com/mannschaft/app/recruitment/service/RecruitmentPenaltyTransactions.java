package com.mannschaft.app.recruitment.service;

import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.sql.Connection;
import java.util.Objects;

final class RecruitmentPenaltyTransactions {

    private RecruitmentPenaltyTransactions() { }

    // REQUIRED が既存トランザクションへ参加すると、メソッドで宣言した分離レベルでの新規トランザクションは始まらない。
    static void requireReadCommittedWrite() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()
                || TransactionSynchronizationManager.isCurrentTransactionReadOnly()
                || !Objects.equals(TransactionSynchronizationManager.getCurrentTransactionIsolationLevel(),
                        Connection.TRANSACTION_READ_COMMITTED)) {
            throw new IllegalStateException("Recruitment penalty changes require a read-write READ_COMMITTED transaction");
        }
    }
}
