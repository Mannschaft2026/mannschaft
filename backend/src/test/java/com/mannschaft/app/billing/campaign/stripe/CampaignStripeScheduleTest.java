package com.mannschaft.app.billing.campaign.stripe;

import static org.junit.jupiter.api.Assertions.*;
import com.stripe.param.SubscriptionScheduleCreateParams;
import com.stripe.param.checkout.SessionCreateParams;
import com.stripe.param.common.EmptyParam;
import java.util.Map;
import org.junit.jupiter.api.Test;

class CampaignStripeScheduleTest {
    @Test void setupUsesCustomerAndCopiesCorrelationToIntent() {
        var p = CampaignStripeSchedule.setupParams(new CampaignStripeSchedule.Setup("cus", "https://a", "https://b", 100, Map.of("claim", "x")));
        assertEquals(SessionCreateParams.Mode.SETUP, p.getMode());
        assertEquals("cus", p.getCustomer());
        assertEquals("x", p.getSetupIntentData().getMetadata().get("claim"));
    }
    @Test void discountedPhaseEndsAndNormalPhaseClearsDiscountBeforeRelease() {
        var p = CampaignStripeSchedule.scheduleParams(new CampaignStripeSchedule.Schedule("cus", "pm", "price", "tax", "coupon", 100, 200, Map.of()));
        assertEquals(SubscriptionScheduleCreateParams.EndBehavior.RELEASE, p.getEndBehavior());
        assertEquals(2, p.getPhases().size());
        assertEquals(200L, p.getPhases().get(0).getEndDate());
        assertEquals(EmptyParam.EMPTY, p.getPhases().get(1).getDiscounts());
        assertEquals(1L, p.getPhases().get(1).getIterations());
        assertEquals("price", p.getPhases().get(1).getItems().get(0).getPrice());
    }
    @Test void setupIntentRequiresMatchingCustomerAndExposesStatusAndPaymentMethod() {
        var intent = new com.stripe.model.SetupIntent();
        intent.setId("seti"); intent.setCustomer("cus"); intent.setStatus("succeeded"); intent.setPaymentMethod("pm");
        var facts = CampaignStripeSchedule.setupIntent(intent, "cus");
        assertEquals("succeeded", facts.status());
        assertEquals("pm", facts.paymentMethod());
        assertThrows(IllegalStateException.class, () -> CampaignStripeSchedule.setupIntent(intent, "other"));
    }
    @Test void invalidPeriodFailsClosed() {
        assertThrows(IllegalArgumentException.class, () -> CampaignStripeSchedule.scheduleParams(new CampaignStripeSchedule.Schedule("c", "p", "p", "t", "c", 100, 100, Map.of())));
        assertThrows(IllegalArgumentException.class, () -> CampaignStripeSchedule.scheduleParams(new CampaignStripeSchedule.Schedule("c", "p", "p", "t", null, 100, 99, Map.of())));
        org.junit.jupiter.api.Assertions.assertDoesNotThrow(() -> CampaignStripeSchedule.scheduleParams(new CampaignStripeSchedule.Schedule("c", "p", "p", "t", null, 100, 100, Map.of())));
    }

    @Test void nearBoundaryCancelFailsBeforeExternalCall() {
        assertThrows(IllegalStateException.class, () -> new CampaignStripeSchedule().cancelPendingSchedule(
                "sub_sched_test", "cus_test", java.time.Instant.now().plusSeconds(60), "operation"));
    }

    @Test void active停止後の金額条件が変わったら不一致にする() {
        var before = phase("price", "pm", "tax");
        var after = phase("price", "pm", "tax");
        assertTrue(CampaignStripeSchedule.samePhaseTerms(before, after));
        after.getItems().get(0).setPrice("other");
        assertFalse(CampaignStripeSchedule.samePhaseTerms(before, after));
        after = phase("price", "pm", "other-tax");
        assertFalse(CampaignStripeSchedule.samePhaseTerms(before, after));
        after = phase("price", "other-pm", "tax");
        assertFalse(CampaignStripeSchedule.samePhaseTerms(before, after));
    }

    private static com.stripe.model.SubscriptionSchedule.Phase phase(String price, String pm, String taxId) {
        var phase = new com.stripe.model.SubscriptionSchedule.Phase();
        var item = new com.stripe.model.SubscriptionSchedule.Phase.Item();
        item.setPrice(price); item.setQuantity(1L);
        var tax = new com.stripe.model.TaxRate(); tax.setId(taxId);
        phase.setStartDate(100L); phase.setDefaultPaymentMethod(pm);
        phase.setItems(java.util.List.of(item)); phase.setDefaultTaxRates(java.util.List.of(tax));
        return phase;
    }
}
