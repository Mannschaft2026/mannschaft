package com.mannschaft.app.billing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.token.SecretTokenVault;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

class BillingContractCardSetupAttemptsTest {
    @Test
    void onlySameContractPayerSessionAndCustomerCanRecoverRegistration() {
        var redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> values = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(values);
        var saved = new AtomicReference<String>();
        when(values.setIfAbsent(anyString(), anyString(), eq(Duration.ofMinutes(15))))
                .thenAnswer(call -> saved.compareAndSet(null, call.getArgument(1)));
        when(values.get(anyString())).thenAnswer(call -> saved.get());

        var attempts = new BillingContractCardSetupAttempts(redis, new SecretTokenVault());
        var contract = UUID.randomUUID();
        var reg = UUID.randomUUID();
        var payer = new PaymentApprovalActor(21L, "session-original");
        var registered = attempts.reserve(payer, contract, "cus_dedicated", reg);
        assertThat(registered.stripeRegistrationId()).isNotEqualTo(reg);
        assertThat(attempts.reserve(payer, contract, "cus_dedicated", reg)).isEqualTo(registered);
        assertThatThrownBy(() -> attempts.require(new PaymentApprovalActor(21L, "session-other"),
                contract, "cus_dedicated", reg)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> attempts.require(new PaymentApprovalActor(42L, "session-original"),
                contract, "cus_dedicated", reg)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> attempts.require(payer, UUID.randomUUID(), "cus_dedicated", reg))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> attempts.require(payer, contract, "cus_other", reg))
                .isInstanceOf(BusinessException.class);

        // Stripe 応答のあとで試行期限が切れた場合、応答をクライアントへ渡さない。
        saved.set(null);
        when(redis.execute(any(), any(), anyString(), anyString())).thenReturn(0L);
        assertThatThrownBy(() -> attempts.recordIssued(payer, contract, "cus_dedicated", reg, registered, "seti_test"))
                .isInstanceOf(BusinessException.class);
    }
}
