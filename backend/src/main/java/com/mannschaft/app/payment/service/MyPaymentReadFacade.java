package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.payment.dto.MemberPaymentResponse;
import com.mannschaft.app.payment.dto.MyPaymentListResponse;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;

import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 本人の支払い履歴へ表示名を付加する読み取り入口。
 *
 * <p>支払いドメインの読取トランザクションを閉じた後に、common の名前解決サービスを呼ぶ。
 * これにより payment の業務トランザクションを team / organization / auth の読取りまで広げない。</p>
 */
@Service
@RequiredArgsConstructor
public class MyPaymentReadFacade {

    private final MemberPaymentService memberPaymentService;
    private final PaymentItemRepository paymentItemRepository;
    private final NameResolverService nameResolverService;

    public Page<MyPaymentListResponse> listMyPayments(Long userId, Pageable pageable) {
        Page<MemberPaymentResponse> page = memberPaymentService.listMyPayments(userId, pageable);
        Map<Long, PaymentItemRepository.PaymentItemListContext> itemContexts = page.getContent().isEmpty() ? Map.of()
                : paymentItemRepository.findPaymentListContextsByIds(page.getContent().stream()
                        .map(MemberPaymentResponse::getPaymentItemId).distinct().toList()).stream()
                        .collect(Collectors.toMap(PaymentItemRepository.PaymentItemListContext::getId, item -> item));
        Set<Long> teamIds = itemContexts.values().stream().map(PaymentItemRepository.PaymentItemListContext::getTeamId)
                .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        Set<Long> organizationIds = itemContexts.values().stream()
                .map(PaymentItemRepository.PaymentItemListContext::getOrganizationId)
                .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        Map<Long, String> teamNames = nameResolverService.resolveTeamNames(teamIds);
        Map<Long, String> organizationNames = nameResolverService.resolveOrganizationNames(organizationIds);
        return page.map(payment -> toResponse(payment, itemContexts.get(payment.getPaymentItemId()), teamNames, organizationNames));
    }

    private MyPaymentListResponse toResponse(MemberPaymentResponse payment,
                                              PaymentItemRepository.PaymentItemListContext item,
                                              Map<Long, String> teamNames, Map<Long, String> organizationNames) {
        MyPaymentListResponse.PaymentItemDisplay paymentItem = item == null ? null
                : new MyPaymentListResponse.PaymentItemDisplay(item.getId(), item.getName(), item.getType(),
                        item.getAmount(), item.getCurrency());
        MyPaymentListResponse.ScopeDisplay scope = item == null ? null : item.getTeamId() != null
                ? new MyPaymentListResponse.ScopeDisplay("TEAM", item.getTeamId(), teamNames.get(item.getTeamId()))
                : item.getOrganizationId() != null
                        ? new MyPaymentListResponse.ScopeDisplay("ORGANIZATION", item.getOrganizationId(),
                                organizationNames.get(item.getOrganizationId()))
                        : null;
        return MyPaymentListResponse.builder()
                .id(payment.getId()).userId(payment.getUserId()).userName(payment.getUserName())
                .paymentItemId(payment.getPaymentItemId()).paymentMethod(payment.getPaymentMethod())
                .money(new MyPaymentListResponse.MyPaymentListMoney(payment.getMoney().amountPaid(), payment.getMoney().currency()))
                .statusInfo(new MyPaymentListResponse.MyPaymentListStatusInfo(payment.getStatusInfo().status(),
                        payment.getStatusInfo().validFrom(), payment.getStatusInfo().validUntil(), payment.getStatusInfo().paidAt()))
                .refund(new MyPaymentListResponse.MyPaymentListRefundInfo(payment.getRefund().stripeRefundId(),
                        payment.getRefund().stripeReceiptUrl(), payment.getRefund().refundedAt()))
                .audit(new MyPaymentListResponse.MyPaymentListAuditInfo(payment.getAudit().note(), payment.getAudit().createdAt(),
                        payment.getAudit().updatedAt()))
                .paymentItem(paymentItem).scope(scope).build();
    }
}
