package com.mannschaft.app.payment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.auth.service.PaymentApprovalActor;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.mail.outbox.EmailOutboxRepository;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.MemberRefundAttemptEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.MemberRefundAttemptRepository;
import com.mannschaft.app.payment.repository.MemberRefundReauthorizationRepository;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.payment.service.MemberRefundApprovalService;
import com.mannschaft.app.payment.stripe.StripePaymentProvider;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 正規HTTP、署名JWT、MySQL、Valkeyで、通信断後の返金を新しいセッションから照合する。 */
class MemberRefundRecoveryRealValkeyIT extends AbstractMySqlIntegrationTest {
    private static final String INTENT = "pi_refund_recovery_it";
    private static final String CHARGE = "ch_refund_recovery_it";
    private static final String REFUND = "re_refund_recovery_it";
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private EncryptionService encryption;
    @Autowired private EmailOutboxRepository outbox;
    @Autowired private PaymentItemRepository items;
    @Autowired private MemberPaymentRepository payments;
    @Autowired private MemberRefundAttemptRepository attempts;
    @Autowired private MemberRefundReauthorizationRepository reauthorizations;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private MemberRefundApprovalService refunds;
    @Autowired private EntityManager em;
    @MockitoBean private StripePaymentProvider stripe;

    private record Fixture(ScopeContentFixture scope, Long actorId, Long itemId, Long paymentId) {
        String path() {
            return "/api/v1/organizations/" + scope.parentOrgId + "/payment-items/" + itemId + "/payments/" + paymentId + "/refund";
        }
    }

    @Test
    void 返金見積りは他のトランザクション内で開始できない() {
        var actor = new PaymentApprovalActor(1L, "session");
        var transaction = new TransactionTemplate(transactionManager);

        assertThatThrownBy(() -> transaction.execute(status -> refunds.prepare(
                MemberRefundApprovalService.Scope.ORGANIZATION, 1L, 2L, 3L, actor)))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void 返金行のロック取得は直前にWebhookが確定した会費の状態を読む() {
        var fixture = seed();
        var refundTransaction = new TransactionTemplate(transactionManager);
        var webhookTransaction = new TransactionTemplate(transactionManager);
        webhookTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        try {
            refundTransaction.executeWithoutResult(tx -> {
                var target = payments.findRefundLockTarget(fixture.paymentId(), fixture.itemId()).orElseThrow();
                assertThat(target.getPaymentIntentId()).isEqualTo(INTENT);
                webhookTransaction.executeWithoutResult(webhook ->
                        payments.findByStripePaymentIntentId(INTENT).orElseThrow().markAsRefunded(REFUND));

                var locked = payments.findForRefundUpdate(fixture.paymentId(), fixture.itemId()).orElseThrow();
                assertThat(locked.getStatus()).isEqualTo(PaymentStatus.REFUNDED);
                assertThat(locked.getStripeRefundId()).isEqualTo(REFUND);
                assertThat(locked.getRefundedAt()).isNotNull();
            });
        } finally {
            clean(fixture);
        }
    }

    @Test
    void Stripe応答が失われても再ログインと再承認から既存返金だけを確定する() throws Exception {
        try (var valkey = new GenericContainer<>("valkey/valkey:8-alpine").withExposedPorts(6379)) {
            valkey.start();
            var connection = new LettuceConnectionFactory(valkey.getHost(), valkey.getMappedPort(6379));
            connection.afterPropertiesSet();
            try {
                useValkey(new StringRedisTemplate(connection));
                var fixture = seed();
                try {
                    verifyRecovery(fixture);
                } finally {
                    clean(fixture);
                }
            } finally {
                connection.destroy();
            }
        }
    }

    private void verifyRecovery(Fixture f) throws Exception {
        var before = new StripePaymentProvider.RefundableCharge(INTENT, CHARGE, 3000, 0, "jpy", null);
        when(stripe.retrieveRefundableCharge(INTENT)).thenReturn(before);
        String oldToken = tokens.issueAccessToken(f.actorId(), List.of("USER"));
        String first = approve(f, oldToken, false);
        when(stripe.createExplicitRefund(eq(INTENT), eq(3000L), eq(f.paymentId()), eq(f.actorId()), any()))
                .thenThrow(new com.mannschaft.app.common.BusinessException(PaymentErrorCode.STRIPE_API_ERROR));
        send(f.path(), oldToken, Map.of("transactionId", first)).andExpect(status().is5xxServerError());
        var attempt = attempts.findAll().stream().filter(a -> f.paymentId().equals(a.getMemberPaymentId())).findFirst().orElseThrow();
        assertThat(attempt.getStatus()).isEqualTo(MemberRefundAttemptEntity.Status.SENDING);
        String key = "member-refund-" + attempt.getId();
        when(stripe.retrieveRefundableCharge(INTENT)).thenReturn(
                new StripePaymentProvider.RefundableCharge(INTENT, CHARGE, 3000, 3000, "jpy", null));
        when(stripe.findExplicitRefund(INTENT, key)).thenReturn(Optional.of(new StripePaymentProvider.ExplicitRefundDetails(
                REFUND, "succeeded", INTENT, CHARGE, 3000, "jpy", key, f.paymentId().toString(), f.actorId().toString())));

        String newToken = tokens.issueAccessToken(f.actorId(), List.of("USER"));
        String recovered = approve(f, newToken, true);
        String endpoint = f.path() + "/approvals/recovery/complete";
        var body = Map.of("transactionId", recovered);
        send(endpoint, oldToken, body).andExpect(status().isConflict());
        for (int retry = 0; retry < 2; retry++) {
            send(endpoint, newToken, body).andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
                    .andExpect(jsonPath("$.data.attemptId").value(attempt.getId().toString()))
                    .andExpect(jsonPath("$.data.chargeId").doesNotExist())
                    .andExpect(jsonPath("$.data.refundId").doesNotExist());
        }
        verify(stripe, times(1)).createExplicitRefund(INTENT, 3000L, f.paymentId(), f.actorId(), key);
        var confirmed = attempts.findById(attempt.getId()).orElseThrow();
        assertThat(confirmed.getApprovalId()).isEqualTo(attempt.getApprovalId());
        assertThat(confirmed.getActorUserId()).isEqualTo(f.actorId());
        assertThat(confirmed.getSessionHash()).isNull();
        assertThat(confirmed.getBindingHash()).isNull();
        assertThat(reauthorizations.findByMemberRefundAttemptId(attempt.getId())).singleElement().satisfies(row -> {
            assertThat(row.getActorUserId()).isNull();
            assertThat(row.getSessionHash()).isNull();
            assertThat(row.getBindingHash()).isNull();
        });
        send(f.path(), oldToken, Map.of("transactionId", first)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("SUCCEEDED"));
        send(f.path(), newToken, Map.of("transactionId", first)).andExpect(status().isConflict());
        assertThat(payments.findById(f.paymentId()).orElseThrow().getStatus()).isEqualTo(PaymentStatus.REFUNDED);
    }

    private String approve(Fixture f, String token, boolean recovery) throws Exception {
        String root = f.path() + "/approvals";
        var response = send(root + (recovery ? "/recovery/prepare" : "/prepare"), token, Map.of())
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.amountMinor").value(3000))
                .andReturn().getResponse();
        String id = mapper.readTree(response.getContentAsString()).path("data").path("transactionId").asText();
        assertThat(id).isNotBlank();
        send(root + "/email/send", token, Map.of("transactionId", id)).andExpect(status().isOk());
        var otp = outbox.findAll().stream().filter(row -> f.actorId().equals(row.getUserId()))
                .filter(row -> "MFA_EMAIL_OTP".equals(row.getTemplateKind()))
                .max(Comparator.comparing(row -> row.getCreatedAt())).orElseThrow();
        String code = mapper.readTree(encryption.decryptBytes(otp.getPayloadJson())).path("code").asText();
        send(root + "/email/verify", token, Map.of("transactionId", id, "code", code)).andExpect(status().isOk());
        return id;
    }

    private ResultActions send(String path, String token, Map<String, String> body) throws Exception {
        return mvc.perform(post(path).header("Authorization", "Bearer " + token).contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(body)));
    }

    private Fixture seed() {
        return new TransactionTemplate(transactionManager).execute(tx -> {
            var scope = ScopeContentFixture.create(em);
            Long actor = scope.user(Actor.PARENT_ORG_ADMIN);
            em.createNativeQuery("UPDATE users SET email_verified_at = NOW(6) WHERE id = :id")
                    .setParameter("id", actor).executeUpdate();
            var item = items.saveAndFlush(PaymentItemEntity.builder().organizationId(scope.parentOrgId).name("年会費")
                    .type(PaymentItemType.ANNUAL_FEE).amount(new BigDecimal("3000.00")).currency("JPY").build());
            var payment = payments.saveAndFlush(MemberPaymentEntity.builder().userId(actor).paymentItemId(item.getId())
                    .amountPaid(new BigDecimal("3000.00")).currency("JPY").paymentMethod(PaymentMethod.STRIPE)
                    .status(PaymentStatus.PAID).stripePaymentIntentId(INTENT).paidAt(LocalDateTime.now()).build());
            return new Fixture(scope, actor, item.getId(), payment.getId());
        });
    }

    private void clean(Fixture f) {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            em.createNativeQuery("DELETE r FROM member_refund_reauthorizations r JOIN member_refund_attempts a "
                    + "ON r.member_refund_attempt_id = a.id WHERE a.member_payment_id = :id")
                    .setParameter("id", f.paymentId()).executeUpdate();
            em.createNativeQuery("DELETE FROM member_refund_attempts WHERE member_payment_id = :id")
                    .setParameter("id", f.paymentId()).executeUpdate();
            em.createNativeQuery("DELETE FROM email_outbox WHERE user_id = :id").setParameter("id", f.actorId()).executeUpdate();
            payments.deleteById(f.paymentId());
            payments.flush();
            items.deleteById(f.itemId());
            items.flush();
            f.scope().delete(em);
        });
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private void useValkey(StringRedisTemplate realRedis) {
        when(redisTemplate.opsForValue()).thenReturn(realRedis.opsForValue());
        doAnswer(invocation -> {
            Object[] raw = invocation.getRawArguments();
            return realRedis.execute((RedisScript) raw[0], (List<String>) raw[1], (Object[]) raw[2]);
        }).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(Object[].class));
    }
}
