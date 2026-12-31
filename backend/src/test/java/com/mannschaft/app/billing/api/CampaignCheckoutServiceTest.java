package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.EntitlementErrorCode;
import com.mannschaft.app.common.BusinessException;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CampaignCheckoutServiceTest {
    @ParameterizedTest
    @CsvSource({
        "2028-02-29T03:00:00Z, 2028-02-29T15:00:00Z, 0, 2028-02-29T15:00:00Z",
        "2028-02-29T03:00:00Z, 2028-02-29T15:00:00Z, 1, 2028-03-31T15:00:00Z",
        "2028-01-31T15:00:00Z, 2028-02-29T15:00:00Z, 1, 2028-02-29T15:00:00Z",
        "2026-12-21T10:00:00Z, 2026-12-31T15:00:00Z, 2, 2027-02-28T15:00:00Z"
    })
    void normalPriceResumesAtJstMonthBoundary(String order, String renewal, int months, String expected) {
        assertThat(CampaignCheckoutService.normalRenewal(Instant.parse(order), Instant.parse(renewal), months))
                .isEqualTo(Instant.parse(expected));
    }

    @ParameterizedTest
    @ValueSource(longs = {1, 25, 49})
    void refusesPositiveAmountBelowMinimum(long total) {
        assertThat(assertThrows(BusinessException.class, () -> CampaignCheckoutService.ensureMinimum(total))
                .getErrorCode()).isEqualTo(EntitlementErrorCode.CAMPAIGN_BELOW_MINIMUM);
    }

    @ParameterizedTest
    @ValueSource(longs = {0, 50, 391})
    void permitsZeroOrCollectibleAmount(long total) {
        assertThatCode(() -> CampaignCheckoutService.ensureMinimum(total)).doesNotThrowAnyException();
    }
}
