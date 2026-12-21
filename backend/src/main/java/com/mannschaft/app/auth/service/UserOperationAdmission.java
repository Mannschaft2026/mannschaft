package com.mannschaft.app.auth.service;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import javax.sql.DataSource;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

/** 本人操作の最大並行数と接続使用数を、auth トランザクション開始前に制限する。 */
public final class UserOperationAdmission {
    private final DataSource primaryDataSource;
    private final int configuredMaximum;
    private final AtomicReference<Capacity> permits = new AtomicReference<>();
    private final ThreadLocal<Boolean> entered = new ThreadLocal<>();

    public UserOperationAdmission(DataSource primaryDataSource, int configuredMaximum) {
        this.primaryDataSource = primaryDataSource;
        this.configuredMaximum = configuredMaximum;
    }

    public enum ConnectionBudget {
        TWO(2),
        THREE(3);

        private final int connections;

        ConnectionBudget(int connections) {
            this.connections = connections;
        }
    }

    public <T> T execute(Supplier<T> operation) {
        return execute(ConnectionBudget.TWO, operation);
    }

    public <T> T execute(ConnectionBudget budget, Supplier<T> operation) {
        if (budget == null || operation == null) throw new IllegalArgumentException("本人操作が指定されていません");
        if (Boolean.TRUE.equals(entered.get())
                || TransactionSynchronizationManager.isActualTransactionActive()) throw new Rejected();
        Capacity available = capacity();
        if (!available.operations().tryAcquire()) throw new Rejected();
        try {
            if (!available.connections().tryAcquire(budget.connections)) throw new Rejected();
            entered.set(true);
            try {
                return operation.get();
            } finally {
                // Runner プロキシが commit または rollback を終えて戻った後に解放する。
                entered.remove();
                available.connections().release(budget.connections);
            }
        } finally {
            available.operations().release();
        }
    }

    private Capacity capacity() {
        Capacity existing = permits.get();
        if (existing != null) return existing;
        if (configuredMaximum <= 0 || !(primaryDataSource instanceof HikariDataSource hikari)
                || hikari.isClosed()) throw new Rejected();
        int maximum = hikari.getMaximumPoolSize();
        if (maximum < 2) throw new Rejected();
        // P=2/3 は既存の一操作・二接続だけを許す。P>=4 では二接続を予備にする。
        int usable = Math.max(2, maximum - 2);
        Capacity candidate = new Capacity(new Semaphore(configuredMaximum), new Semaphore(usable));
        return permits.compareAndSet(null, candidate) ? candidate : permits.get();
    }

    private record Capacity(Semaphore operations, Semaphore connections) {}

    public static final class Rejected extends RejectedExecutionException {
        private Rejected() { super("本人操作の受付を拒否しました"); }
    }
}
