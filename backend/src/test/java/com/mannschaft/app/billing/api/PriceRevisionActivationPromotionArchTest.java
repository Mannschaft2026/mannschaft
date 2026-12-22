package com.mannschaft.app.billing.api;

import com.mannschaft.app.billing.BillingPricePromotionService;
import com.mannschaft.app.common.architecture.ArchUnitTestTag;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 確定と予約済み価格版の遅延昇格を別経路に保つ。 */
@Tag(ArchUnitTestTag.ARCHUNIT)
class PriceRevisionActivationPromotionArchTest {
    @Test
    @DisplayName("確定サービスから promoteDue を直接呼ばない")
    void activationDoesNotCallPromotion() {
        JavaClass activation = new ClassFileImporter().importClasses(PriceRevisionActivationService.class)
                .get(PriceRevisionActivationService.class);
        assertThat(callsPromotion(activation)).isFalse();
    }

    @Test
    @DisplayName("負例の直接呼出を検出し、呼出のない例は許す")
    void detectsForbiddenCall() {
        var fixtures = new ClassFileImporter().importClasses(ForbiddenCaller.class, AllowedCaller.class);
        assertThat(callsPromotion(fixtures.get(ForbiddenCaller.class))).isTrue();
        assertThat(callsPromotion(fixtures.get(AllowedCaller.class))).isFalse();
    }

    private static boolean callsPromotion(JavaClass caller) {
        return caller.getMethodCallsFromSelf().stream().anyMatch(call ->
                call.getTargetOwner().isEquivalentTo(BillingPricePromotionService.class)
                        && call.getTarget().getName().equals("promoteDue"));
    }

    static class ForbiddenCaller {
        void activate(BillingPricePromotionService promoter) {
            promoter.promoteDue(null, null, null, null);
        }
    }

    static class AllowedCaller {
        void activate() { }
    }
}
