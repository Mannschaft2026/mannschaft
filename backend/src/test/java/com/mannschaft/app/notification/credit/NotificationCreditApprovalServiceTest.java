package com.mannschaft.app.notification.credit;

import com.mannschaft.app.auth.service.PaymentApprovalService;
import com.mannschaft.app.auth.service.PaymentApprovalStore;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.notification.credit.entity.NotificationCreditPackageEntity;
import com.mannschaft.app.notification.credit.repository.NotificationCreditPackageRepository;
import com.mannschaft.app.notification.credit.service.NotificationCreditApprovalService;
import com.mannschaft.app.notification.credit.service.NotificationCreditCheckoutService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.*;

/** 通知クレジットの権限・価格・商品内容を共通支払承認へ束縛する境界試験。 */
@ExtendWith(MockitoExtension.class)
class NotificationCreditApprovalServiceTest {
    @Mock private NotificationCreditPackageRepository packages;
    @Mock private PaymentApprovalService approvals;
    @Mock private AccessControlService access;
    @Mock private ExtendedScopeGate gate;
    @Mock private NotificationCreditCheckoutService checkout;
    @InjectMocks private NotificationCreditApprovalService service;
    private NotificationCreditPackageEntity pkg;

    @BeforeEach
    void prepare() {
        pkg = NotificationCreditPackageEntity.builder().name("標準").priceJpy(BigDecimal.valueOf(1000))
                .credits(100L).stripePriceId("price_test").isActive(true).build();
        ReflectionTestUtils.setField(pkg, "id", 20L);
    }

    private void allow() {
        given(gate.isOpen()).willReturn(true);
        given(access.isAdmin(1L, 10L, "ORGANIZATION")).willReturn(true);
        given(packages.findById(20L)).willReturn(Optional.of(pkg));
    }

    @Test
    void 準備はサーバーの組織金額通数Priceを束縛する() {
        allow();
        var id = UUID.randomUUID();
        given(approvals.prepare(any())).willReturn(id);
        var result = service.prepare(10L, 20L, 1L, "session");
        assertThat(result.transactionId()).isEqualTo(id);
        assertThat(result.amount()).isEqualTo(1000);
        var binding = org.mockito.ArgumentCaptor.forClass(PaymentApprovalStore.Binding.class);
        verify(approvals).prepare(binding.capture());
        assertThat(binding.getValue().scope()).isEqualTo("10");
        assertThat(binding.getValue().contents()).contains("price_test", "100");
        assertThat(binding.getValue().user()).isEqualTo("1");
        assertThat(binding.getValue().session()).isEqualTo("session");
        verifyNoInteractions(checkout);
    }

    @Test
    void Checkoutは承認消費の後に同じ価格スナップショットを渡す() {
        allow();
        UUID id = UUID.randomUUID();
        service.checkout(10L, 20L, 1L, "session", id);
        var order = inOrder(approvals, checkout);
        order.verify(approvals).consume(eq(id), any());
        order.verify(checkout).createApprovedCheckout(10L, pkg, 1L);
    }

    @Test
    void 承認不一致や再利用を拒否したときStripe入口に到達しない() {
        allow();
        doThrow(new BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002))
                .when(approvals).consume(any(), any());
        assertThatThrownBy(() -> service.checkout(10L, 20L, 1L, "session", UUID.randomUUID()))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(checkout);
    }

    @Test
    void 閉鎖や別組織や権限剥奪では準備前に拒否する() {
        given(gate.isOpen()).willReturn(false);
        assertThatThrownBy(() -> service.prepare(10L, 20L, 1L, "session"))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(access, packages, approvals, checkout);
        given(gate.isOpen()).willReturn(true);
        assertThatThrownBy(() -> service.prepare(11L, 20L, 1L, "session"))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(packages, approvals, checkout);
    }

    @Test
    void 販売終了やゼロ金額では準備できない() {
        allow();
        given(packages.findById(20L)).willReturn(Optional.of(pkg.toBuilder().isActive(false).build()));
        assertThatThrownBy(() -> service.prepare(10L, 20L, 1L, "session"))
                .isInstanceOf(BusinessException.class);
        given(packages.findById(20L)).willReturn(Optional.of(pkg.toBuilder().priceJpy(BigDecimal.ZERO).build()));
        assertThatThrownBy(() -> service.prepare(10L, 20L, 1L, "session"))
                .isInstanceOf(BusinessException.class);
        verifyNoInteractions(approvals, checkout);
    }
}
