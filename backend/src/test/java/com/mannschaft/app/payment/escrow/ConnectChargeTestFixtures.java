package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.payment.FeePolicyResolver;
import com.mannschaft.app.payment.PaymentFeeCalculator;
import com.mannschaft.app.payment.connect.ConnectAccountRepository;
import com.mannschaft.app.payment.connect.PayeeScopeResolver;
import com.mannschaft.app.payment.recovery.FeeRecoveryBalanceRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import static org.mockito.Mockito.mock;

/** 本番と同じ依存を、従来の単体試験に必要な形で組み立てる。 */
final class ConnectChargeTestFixtures {
    private ConnectChargeTestFixtures() { }
    static ConnectChargeService create(EscrowTransactionRepository escrows, ConnectAccountRepository accounts,
            PaymentFeeCalculator calculator, StripePaymentProvider stripe, AccessControlService access,
            LedgerEntryRepository ledger, RefundRepository refunds, PayeeScopeResolver scopes,
            FeePolicyResolver policies, FeeRecoveryBalanceRepository balances) {
        return create(escrows, accounts, calculator, stripe, access, ledger, refunds, scopes, policies, balances,
                new PaymentRequestEscrowPersistenceService(escrows, new PaymentRequestEscrowInsertService(escrows)));
    }
    static ConnectChargeService create(EscrowTransactionRepository escrows, ConnectAccountRepository accounts,
            PaymentFeeCalculator calculator, StripePaymentProvider stripe, AccessControlService access,
            LedgerEntryRepository ledger, RefundRepository refunds, PayeeScopeResolver scopes,
            FeePolicyResolver policies, FeeRecoveryBalanceRepository balances, PaymentRequestEscrowPersistenceService persistence) {
        var gate = new ScopeContentAccessGate(access, mock(MembersOnlyTeamQuery.class));
        return new ConnectChargeService(escrows, accounts, calculator, stripe, access, ledger, refunds, scopes,
                policies, balances, persistence, gate, new EscrowRefundAccounting(escrows, refunds, ledger));
    }
}
