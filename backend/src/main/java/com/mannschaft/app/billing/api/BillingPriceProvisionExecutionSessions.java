package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingPriceProvisionHeartbeatService;
import com.mannschaft.app.billing.BillingPriceProvisionGateway;
import com.mannschaft.app.billing.PriceRevisionErrorCode;
import com.mannschaft.app.billing.api.dto.PriceRevisionResponse;
import com.mannschaft.app.common.BusinessException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * 価格準備の世代とAPI leaseをStripe通信から独立して監視する実行セッション。
 * Stripe中はDBのTX/lockを持たず、終了時だけ状態と応答を同じ短TXで確定する。
 */
@Service
public class BillingPriceProvisionExecutionSessions {
    private static final long HEARTBEAT_INTERVAL_SECONDS = 30L;

    private final BillingPriceProvisionHeartbeatService heartbeat;
    private final TransactionTemplate completionTransaction;
    private final boolean heartbeatEnabled;
    private final Supplier<ScheduledExecutorService> schedulers;

    @Autowired
    public BillingPriceProvisionExecutionSessions(BillingPriceProvisionHeartbeatService heartbeat,
            PlatformTransactionManager transactionManager,
            @Value("${mannschaft.billing.price-revision-heartbeat-enabled:false}") boolean heartbeatEnabled) {
        this(heartbeat, transactionManager, heartbeatEnabled,
                () -> Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform()
                        .daemon().name("price-provision-heartbeat-", 0).factory()));
    }

    BillingPriceProvisionExecutionSessions(BillingPriceProvisionHeartbeatService heartbeat,
            PlatformTransactionManager transactionManager, boolean heartbeatEnabled,
            Supplier<ScheduledExecutorService> schedulers) {
        this.heartbeat = heartbeat;
        this.completionTransaction = new TransactionTemplate(transactionManager);
        this.completionTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.heartbeatEnabled = heartbeatEnabled;
        this.schedulers = schedulers;
    }

    /** API経路だけがowner延長・応答保存を渡す。自動回収と既存3引数callerはnullで実行する。 */
    public record ApiLease(BooleanSupplier renew, Consumer<PriceRevisionResponse> saveResponse) {
    }

    /** API所有権の確認とbeginの状態更新を同じ短TXに含め、失権した処理の先行commitを防ぐ。 */
    public <T> T prepare(ApiLease apiLease, Supplier<T> begin) {
        if (!heartbeatEnabled || apiLease == null) {
            return begin.get();
        }
        return completionTransaction.execute(status -> {
            try {
                if (!apiLease.renew().getAsBoolean()) {
                    throw new OwnershipLostException(null);
                }
            } catch (RuntimeException e) {
                throw e instanceof OwnershipLostException lost ? lost : new OwnershipLostException(e);
            }
            return begin.get();
        });
    }

    public Session start(UUID revisionId, long lockVersion, ApiLease apiLease) {
        Session session = new Session(revisionId, () -> heartbeat.renew(revisionId, lockVersion),
                apiLease, completionTransaction, heartbeatEnabled);
        if (heartbeatEnabled) {
            session.checkOwnership();
            ScheduledExecutorService scheduler = schedulers.get();
            session.scheduler = scheduler;
            try {
                scheduler.scheduleAtFixedRate(session::periodicHeartbeat, HEARTBEAT_INTERVAL_SECONDS,
                        HEARTBEAT_INTERVAL_SECONDS, TimeUnit.SECONDS);
            } catch (RuntimeException e) {
                session.close();
                throw e;
            }
        }
        return session;
    }

    /** 外部サービス失敗と区別し、古いworkerが後続の通信・状態保存を行うことを防ぐ。 */
    public static class OwnershipLostException extends BusinessException {
        public OwnershipLostException(Throwable cause) {
            super(PriceRevisionErrorCode.LOCK_VERSION_CONFLICT, cause);
        }
    }

    /** heartbeatと終了保存だけを直列化し、Stripe通信中はモニターを保持しない。 */
    @Slf4j
    public static final class Session implements AutoCloseable {
        private final UUID revisionId;
        private final BooleanSupplier renewRevision;
        private final ApiLease apiLease;
        private final TransactionTemplate completionTransaction;
        private final boolean heartbeatEnabled;
        private ScheduledExecutorService scheduler;
        private OwnershipLostException lostOwnership;
        private boolean closed;

        private Session(UUID revisionId, BooleanSupplier renewRevision, ApiLease apiLease,
                TransactionTemplate completionTransaction, boolean heartbeatEnabled) {
            this.revisionId = revisionId;
            this.renewRevision = renewRevision;
            this.apiLease = apiLease;
            this.completionTransaction = completionTransaction;
            this.heartbeatEnabled = heartbeatEnabled;
        }

        /** API行→revision行の順でのみ更新し、どちらかを失った時点で以後の処理を止める。 */
        public synchronized void checkOwnership() {
            if (lostOwnership != null) {
                throw lostOwnership;
            }
            if (closed) {
                throw new IllegalStateException("価格準備セッションは終了済みです");
            }
            if (!heartbeatEnabled) {
                return;
            }
            try {
                if ((apiLease != null && !apiLease.renew().getAsBoolean()) || !renewRevision.getAsBoolean()) {
                    throw new OwnershipLostException(null);
                }
            } catch (RuntimeException e) {
                lostOwnership = e instanceof OwnershipLostException lost ? lost : new OwnershipLostException(e);
                throw lostOwnership;
            }
        }

        private synchronized void periodicHeartbeat() {
            if (closed) {
                return;
            }
            try {
                checkOwnership();
            } catch (OwnershipLostException e) {
                log.warn("価格準備の実行所有権を失ったため後続通信を停止します revisionId={}", revisionId, e);
                throw e;
            }
        }

        /** 通信に失敗した場合も所有権を再確認し、失権を外部サービス失敗へ吸収させない。 */
        public <T> T callStripe(Supplier<T> action) {
            checkOwnership();
            try {
                return action.get();
            } finally {
                checkOwnership();
            }
        }

        /** Stripe実装ではSDK内の個々の呼出し・再試行にも同じ所有確認を適用する。 */
        public BillingPriceProvisionGateway ownedGateway(BillingPriceProvisionGateway gateway) {
            return heartbeatEnabled ? gateway.withOwnershipCheck(this::checkOwnership) : gateway;
        }

        /** 同じ短TXにAPI行の所有確認、終局状態、API応答本文を含める。 */
        public synchronized PriceRevisionResponse complete(Supplier<PriceRevisionResponse> writeState) {
            PriceRevisionResponse result = completionTransaction.execute(status -> {
                checkOwnership();
                PriceRevisionResponse response = writeState.get();
                if (apiLease != null) {
                    apiLease.saveResponse().accept(response);
                }
                return response;
            });
            // commit後に待機中のpulseが入り、SUCCEEDEDを失権と誤認する競合も同monitor内で閉じる。
            close();
            return result;
        }

        @Override
        public synchronized void close() {
            if (closed) {
                return;
            }
            closed = true;
            if (scheduler != null) {
                scheduler.shutdown();
            }
        }
    }
}
