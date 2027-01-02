package com.mannschaft.app.payment.escrow;

import com.mannschaft.app.payment.FeePolicy;
import java.util.UUID;

/** 本人が確認した課金内容。Stripe 起票時の実値との照合に使う。 */
public record ApprovedChargeSnapshot(long chargeAmount, String currency, UUID payeeConnectAccountId,
        String stripeAccountId, String paymentMethodId, boolean confirmImmediately,
        long applicationFeeAmount, FeePolicy feePolicy, long recoveryAmount) { }
