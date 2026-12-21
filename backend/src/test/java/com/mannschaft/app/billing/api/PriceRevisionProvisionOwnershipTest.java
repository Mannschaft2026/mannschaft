package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingPriceProvisionGateway;
import com.mannschaft.app.billing.BillingPriceProvisionHeartbeatService;
import com.mannschaft.app.billing.BillingPriceProvisionRecoveryService;
import com.mannschaft.app.billing.BillingPriceReconcileStateWriter;
import com.mannschaft.app.billing.BillingPriceVersionStatus;
import com.mannschaft.app.billing.BillingProductKind;
import com.mannschaft.app.billing.BillingStripeProductRepository;
import com.mannschaft.app.billing.BillingTaxBehavior;
import com.mannschaft.app.payment.stripe.StripeEnvironmentIdentifier;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Clock;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 価格3経路で所有喪失をfail-forwardへ変換せず、次bandやPrice作成へ進まないことを検証する。 */
class PriceRevisionProvisionOwnershipTest {
    private static final String TAX_SNAPSHOT = "{\"stripeTaxCode\":\"txcd_99999999\"}";
    private final UUID revisionId = UUID.randomUUID();
    private final UUID bandId = UUID.randomUUID();
    private final BillingPriceProvisionGateway gateway = mock(BillingPriceProvisionGateway.class);
    private final BillingStripeProductRepository products = mock(BillingStripeProductRepository.class);
    private final PriceRevisionProvisionStateWriter writer = mock(PriceRevisionProvisionStateWriter.class);
    private final AtomicBoolean ownsApi = new AtomicBoolean(true);
    private final PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);

    private BillingPriceProvisionExecutionSessions sessions() {
        var heartbeat = mock(BillingPriceProvisionHeartbeatService.class);
        when(heartbeat.renew(revisionId, 1L)).thenReturn(true);
        when(gateway.withOwnershipCheck(any())).thenCallRealMethod();
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        return new BillingPriceProvisionExecutionSessions(heartbeat,
                transactions, true, () -> mock(ScheduledExecutorService.class));
    }

    private BillingPriceProvisionExecutionSessions.ApiLease apiLease() {
        return new BillingPriceProvisionExecutionSessions.ApiLease(ownsApi::get,
                response -> { throw new AssertionError("失権後に応答を書き込んではならない"); });
    }

    private void setProvisionPlan(BillingPriceVersionStatus initialStatus) {
        var target = new PriceRevisionProvisionStateWriter.BandTarget(bandId, 1000L,
                BillingTaxBehavior.EXCLUSIVE, TAX_SNAPSHOT);
        when(writer.begin(eq(revisionId), eq(0L), eq(initialStatus), any()))
                .thenReturn(new PriceRevisionProvisionStateWriter.ProvisionPlan(revisionId, 1L,
                        BillingProductKind.PLAN, "FULL", List.of(target, target)));
        when(gateway.findPriceByMetadata(revisionId, bandId)).thenAnswer(invocation -> {
            ownsApi.set(false);
            throw new IllegalStateException("通信に失敗し、その間に実行所有権も失った");
        });
    }

    @Test
    void provision_失権を失敗保存へ変換せず次bandへ進まない() {
        setProvisionPlan(BillingPriceVersionStatus.DRAFT);
        var service = new PriceRevisionProvisionService(writer, products, gateway,
                StripeEnvironmentIdentifier.forTesting("test"), sessions());

        assertThatThrownBy(() -> service.provision(revisionId, 0L, 1L, apiLease()))
                .isInstanceOf(BillingPriceProvisionExecutionSessions.OwnershipLostException.class);
        verify(gateway).findPriceByMetadata(revisionId, bandId);
        verify(gateway, never()).resolveOrCreateProduct(any());
        verify(gateway, never()).createPrice(any());
        verify(writer, never()).complete(any(), anyLong(), any(), any(), any());
    }

    @Test
    void retry_失権を失敗保存へ変換せず次bandへ進まない() {
        setProvisionPlan(BillingPriceVersionStatus.PROVISION_FAILED);
        var service = new PriceRevisionRetryProvisionService(writer, products, gateway,
                StripeEnvironmentIdentifier.forTesting("test"), sessions());

        assertThatThrownBy(() -> service.retryProvision(revisionId, 0L, 1L, apiLease()))
                .isInstanceOf(BillingPriceProvisionExecutionSessions.OwnershipLostException.class);
        verify(gateway).findPriceByMetadata(revisionId, bandId);
        verify(gateway, never()).createPrice(any());
        verify(writer, never()).complete(any(), anyLong(), any(), any(), any());
    }

    @Test
    void reconcile_失権後に次bandや終局保存へ進まない() {
        var reconcileWriter = mock(BillingPriceReconcileStateWriter.class);
        var target = new BillingPriceReconcileStateWriter.ReconcileTarget(bandId,
                BillingProductKind.PLAN, "FULL", 1000L, BillingTaxBehavior.EXCLUSIVE, TAX_SNAPSHOT);
        when(reconcileWriter.begin(eq(revisionId), eq(0L), any()))
                .thenReturn(new BillingPriceReconcileStateWriter.ReconcilePlan(revisionId, 1L, List.of(target, target)));
        when(gateway.findPriceByMetadata(revisionId, bandId)).thenAnswer(invocation -> {
            ownsApi.set(false);
            return java.util.Optional.empty();
        });
        var service = new BillingPriceProvisionRecoveryService(reconcileWriter, gateway,
                StripeEnvironmentIdentifier.forTesting("test"), Clock.systemUTC(), sessions());

        assertThatThrownBy(() -> service.reconcileProvision(revisionId, 0L, null, apiLease()))
                .isInstanceOf(BillingPriceProvisionExecutionSessions.OwnershipLostException.class);
        verify(gateway).findPriceByMetadata(revisionId, bandId);
        verify(reconcileWriter, never()).complete(any(), anyLong(), any(), any());
    }

    @Test
    void provision_開始前の失権はbeginを呼ばず短TXをロールバックする() {
        ownsApi.set(false);
        var service = new PriceRevisionProvisionService(writer, products, gateway,
                StripeEnvironmentIdentifier.forTesting("test"), sessions());

        assertThatThrownBy(() -> service.provision(revisionId, 0L, 1L, apiLease()))
                .isInstanceOf(BillingPriceProvisionExecutionSessions.OwnershipLostException.class);
        verify(writer, never()).begin(any(), anyLong(), any(), any());
        verify(transactions).rollback(any());
        verify(transactions, never()).commit(any());
        verify(gateway, never()).findPriceByMetadata(any(), any());
    }

    @Test
    void retry_開始前の失権はbeginを呼ばず短TXをロールバックする() {
        ownsApi.set(false);
        var service = new PriceRevisionRetryProvisionService(writer, products, gateway,
                StripeEnvironmentIdentifier.forTesting("test"), sessions());

        assertThatThrownBy(() -> service.retryProvision(revisionId, 0L, 1L, apiLease()))
                .isInstanceOf(BillingPriceProvisionExecutionSessions.OwnershipLostException.class);
        verify(writer, never()).begin(any(), anyLong(), any(), any());
        verify(transactions).rollback(any());
        verify(transactions, never()).commit(any());
    }

    @Test
    void reconcile_開始前の失権はbeginを呼ばず短TXをロールバックする() {
        ownsApi.set(false);
        var reconcileWriter = mock(BillingPriceReconcileStateWriter.class);
        var service = new BillingPriceProvisionRecoveryService(reconcileWriter, gateway,
                StripeEnvironmentIdentifier.forTesting("test"), Clock.systemUTC(), sessions());

        assertThatThrownBy(() -> service.reconcileProvision(revisionId, 0L, null, apiLease()))
                .isInstanceOf(BillingPriceProvisionExecutionSessions.OwnershipLostException.class);
        verify(reconcileWriter, never()).begin(any(), anyLong(), any());
        verify(transactions).rollback(any());
        verify(transactions, never()).commit(any());
    }
}
