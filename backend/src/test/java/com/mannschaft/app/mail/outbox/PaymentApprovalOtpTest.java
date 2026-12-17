package com.mannschaft.app.mail.outbox;

import com.mannschaft.app.auth.MfaEmailOtpPurpose;
import com.mannschaft.app.auth.service.MfaEmailOtpKeys;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class PaymentApprovalOtpTest {
    @Test
    void paymentPurposeHasTransactionScopedKeysAndPaymentMail() {
        var purpose = MfaEmailOtpPurpose.valueOf("PAYMENT_APPROVAL");
        assertThat(MfaEmailOtpKeys.codeKey(purpose, "transaction-a"))
                .isNotEqualTo(MfaEmailOtpKeys.codeKey(purpose, "transaction-b"))
                .isNotEqualTo(MfaEmailOtpKeys.codeKey(MfaEmailOtpPurpose.REAUTH, "transaction-a"));
        var mail = MfaEmailOtpMailRenderer.render(Map.of("code", "123456", "purpose", purpose.name()));
        assertThat(mail.subject()).contains("支払い").doesNotContain("123456");
        assertThat(mail.html()).contains("支払い", "123456");
    }
}
