package com.mannschaft.app.payment;

import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** AC-11: 正当な管理者も承認なしに Stripe 返金できない。 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class RefundApprovalContractIT extends AbstractMySqlIntegrationTest {
    @Autowired private MockMvc mvc;
    @Autowired private AuthTokenService tokens;
    @Autowired private PaymentItemRepository items;
    @Autowired private MemberPaymentRepository payments;
    @MockitoBean private StripePaymentProvider stripe;
    @PersistenceContext private EntityManager em;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void 正当管理者も未承認では返金もStripe照会もしない(boolean unknownApproval) throws Exception {
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, supporter_enabled, version, slug, created_at, updated_at) VALUES ('refund approval', 'OTHER', 'PUBLIC', 'NONE', 1, 0, CONCAT('r-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())").executeUpdate();
        long org = ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name='refund approval'").getSingleResult()).longValue();
        String email = "refund-approval@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, status, is_searchable, handle_searchable, contact_approval_required, online_visibility, dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) VALUES (:ciphertext, :lookup, 'A', 'B', 'A B', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("ciphertext", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .executeUpdate();
        long admin = MembershipTestHelper.findUserIdByEmail(em, email);
        MembershipTestHelper.insertMembership(em, admin, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", null, org);
        var item = items.save(PaymentItemEntity.builder().organizationId(org).name("年会費")
                .type(PaymentItemType.ANNUAL_FEE).amount(new BigDecimal("3000.00")).currency("JPY").build());
        var payment = payments.save(MemberPaymentEntity.builder().userId(admin).paymentItemId(item.getId())
                .amountPaid(new BigDecimal("3000.00")).currency("JPY").paymentMethod(PaymentMethod.STRIPE)
                .status(PaymentStatus.PAID).stripePaymentIntentId("pi_refund_test").paidAt(LocalDateTime.now()).build());
        em.flush();
        when(stripe.createRefund(anyString(), anyLong(), anyLong())).thenReturn("re_test");
        String token = tokens.issueAccessToken(admin, List.of("USER"));
        mvc.perform(post("/api/v1/organizations/{id}/payment-items/{itemId}/payments/{pid}/refund", org, item.getId(), payment.getId())
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(unknownApproval ? "{\"transactionId\":\"" + java.util.UUID.randomUUID() + "\"}" : "{}"))
                .andExpect(status().isConflict());
        verifyNoInteractions(stripe);
    }
}
