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
}
