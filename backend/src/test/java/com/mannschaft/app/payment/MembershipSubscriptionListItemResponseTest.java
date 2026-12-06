package com.mannschaft.app.payment;

import com.mannschaft.app.payment.dto.MembershipSubscriptionListItemResponse;
import com.mannschaft.app.payment.entity.MembershipSubscriptionEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261203-1520: 契約一覧の {@code nextBillingDate}。期末解約の予約中は次回課金が無いため null
 * （利用できる期限は {@code validUntil} が示す）。
 */
@DisplayName("契約一覧レスポンスの nextBillingDate（CMP-261203-1520）")
class MembershipSubscriptionListItemResponseTest {

    private static final LocalDate PERIOD_END = LocalDate.of(2026, 12, 31);
    private static final LocalDate SKIP_UNTIL = LocalDate.of(2027, 1, 31);

    private static MembershipSubscriptionEntity entity(boolean cancelAtPeriodEnd, LocalDate skipUntil) {
        return MembershipSubscriptionEntity.builder()
                .currentPeriodEnd(PERIOD_END)
                .cancelAtPeriodEnd(cancelAtPeriodEnd)
                .skipUntil(skipUntil)
                .build();
    }

    @Test
    @DisplayName("期末解約の予約中は nextBillingDate が null。validUntil は期末のまま")
    void 予約中は次回課金日を出さない() {
        MembershipSubscriptionListItemResponse response =
                MembershipSubscriptionListItemResponse.from(entity(true, null), "月会費", "太郎");

        assertThat(response.getNextBillingDate()).isNull();
        assertThat(response.getValidUntil()).isEqualTo(PERIOD_END);
        assertThat(response.getCancelAtPeriodEnd()).isTrue();
    }

    @Test
    @DisplayName("予約中は（スキップ中でも）nextBillingDate が null")
    void 予約中はスキップ中でもnull() {
        assertThat(MembershipSubscriptionListItemResponse.from(entity(true, SKIP_UNTIL), "月会費", "太郎")
                .getNextBillingDate()).isNull();
    }

    @Test
    @DisplayName("予約なしは従来どおり: 通常は期末、スキップ中は skipUntil")
    void 予約なしは従来どおり() {
        assertThat(MembershipSubscriptionListItemResponse.from(entity(false, null), "月会費", "太郎")
                .getNextBillingDate()).isEqualTo(PERIOD_END);
        assertThat(MembershipSubscriptionListItemResponse.from(entity(false, SKIP_UNTIL), "月会費", "太郎")
                .getNextBillingDate()).isEqualTo(SKIP_UNTIL);
    }
}
