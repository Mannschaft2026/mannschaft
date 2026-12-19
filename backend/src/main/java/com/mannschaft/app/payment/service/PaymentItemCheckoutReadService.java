package com.mannschaft.app.payment.service;

import java.math.BigDecimal;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 決済項目の値だけを他ドメインへ提供する。 */
@Service
@RequiredArgsConstructor
public class PaymentItemCheckoutReadService {
    private final PaymentItemService items;
    public record Item(Long id, Long teamId, Long organizationId, String name, Boolean active,
                       BigDecimal amount, String currency, String stripePriceId) { }
    public Item find(Long id) {
        var item = items.findByIdOrThrow(id);
        return new Item(item.getId(), item.getTeamId(), item.getOrganizationId(), item.getName(),
                item.getIsActive(), item.getAmount(), item.getCurrency(), item.getStripePriceId());
    }
}
