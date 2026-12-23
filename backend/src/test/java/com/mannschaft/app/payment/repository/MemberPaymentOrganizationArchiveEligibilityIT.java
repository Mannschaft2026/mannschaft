package com.mannschaft.app.payment.repository;

import static org.assertj.core.api.Assertions.assertThat;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.PaymentMethod;
import com.mannschaft.app.payment.PaymentStatus;
import com.mannschaft.app.payment.api.OrganizationArchivePaymentCheck;
import com.mannschaft.app.payment.entity.MemberPaymentEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import jakarta.persistence.EntityManager;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.UUID;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** C3: 組織に属する有効な PAID の有無を、指定された JST 日付で判定する。 */
@Transactional(isolation = Isolation.REPEATABLE_READ)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class MemberPaymentOrganizationArchiveEligibilityIT extends AbstractMySqlIntegrationTest {
    private static final LocalDate JST_DATE = LocalDate.of(2026, 10, 16);
    @Autowired private MemberPaymentRepository payments;
    @Autowired private OrganizationArchivePaymentCheck eligibility;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PaymentItemRepository items;
    @Autowired private EntityManager em;

    @BeforeAll
    void installBaselinePaymentIndexesInHibernateSchema() {
        jdbc.execute("CREATE INDEX idx_pi_organization_id ON payment_items (organization_id)");
        jdbc.execute("CREATE INDEX idx_mp_payment_item ON member_payments (payment_item_id)");
    }

    @AfterAll
    void removeFixtureIndexes() {
        jdbc.execute("DROP INDEX idx_mp_payment_item ON member_payments");
        jdbc.execute("DROP INDEX idx_pi_organization_id ON payment_items");
    }

    static Stream<Arguments> boundaries() {
        return Stream.of(
                Arguments.of("期限当日", PaymentStatus.PAID, JST_DATE, (short) 0, false, true),
                Arguments.of("猶予最終日", PaymentStatus.PAID, JST_DATE.minusDays(3), (short) 3, false, true),
                Arguments.of("猶予翌日", PaymentStatus.PAID, JST_DATE.minusDays(4), (short) 3, false, false),
                Arguments.of("無期限", PaymentStatus.PAID, null, (short) 0, false, true),
                Arguments.of("未払い", PaymentStatus.PENDING, JST_DATE, (short) 3, false, false),
                Arguments.of("取消", PaymentStatus.CANCELLED, JST_DATE, (short) 3, false, false),
                Arguments.of("返金", PaymentStatus.REFUNDED, JST_DATE, (short) 3, false, false),
                Arguments.of("削除項目", PaymentStatus.PAID, JST_DATE, (short) 3, true, false));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("boundaries")
    @DisplayName("組織の有効 PAID は期限・猶予・状態・項目削除を反映する")
    void organizationPaymentBoundary(String label, PaymentStatus status, LocalDate until,
            short grace, boolean deleted, boolean expected) {
        Long organizationId = organization();
        Long userId = user();
        PaymentItemEntity item = item(organizationId, grace);
        payment(userId, item, status, until);
        if (deleted) item.softDelete();
        em.flush();
        em.clear();
        assertThat(eligibility.hasValidPayment(organizationId, JST_DATE)).as(label).isEqualTo(expected);
    }

    @Test
    @DisplayName("別組織の有効行は影響せず、同一組織に一件でも有効行があれば存在する")
    void organizationIsolationAndMultiplePayments() {
        Long target = organization();
        Long other = organization();
        Long userId = user();
        payment(userId, item(target, (short) 0), PaymentStatus.PENDING, JST_DATE);
        payment(userId, item(other, (short) 0), PaymentStatus.PAID, JST_DATE);
        em.flush();
        em.clear();
        assertThat(eligibility.hasValidPayment(target, JST_DATE)).isFalse();
        assertThat(eligibility.hasValidPayment(other, JST_DATE)).isTrue();
        payment(userId, item(target, (short) 0), PaymentStatus.PAID, JST_DATE);
        em.flush();
        em.clear();
        assertThat(eligibility.hasValidPayment(target, JST_DATE)).isTrue();
    }

    private Long organization() {
        var org = OrganizationEntity.builder().slug("c3-" + UUID.randomUUID().toString().substring(0, 16))
                .name("C3 組織").orgType(OrganizationEntity.OrgType.COMMUNITY)
                .visibility(OrganizationEntity.Visibility.PRIVATE)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(true).build();
        em.persist(org);
        em.flush();
        return org.getId();
    }

    private Long user() {
        var user = UserEntity.builder().email("c3-" + UUID.randomUUID() + "@example.test")
                .lastName("試験").firstName("利用者").displayName("試験利用者")
                .status(UserEntity.UserStatus.ACTIVE).isSearchable(true).locale("ja").timezone("Asia/Tokyo").build();
        em.persist(user);
        em.flush();
        return user.getId();
    }

    private PaymentItemEntity item(Long organizationId, short grace) {
        return items.saveAndFlush(PaymentItemEntity.builder().organizationId(organizationId)
                .name("C3 支払い項目").type(PaymentItemType.MONTHLY_FEE)
                .amount(new BigDecimal("100.00")).currency("JPY").gracePeriodDays(grace).build());
    }

    private void payment(Long userId, PaymentItemEntity item, PaymentStatus status, LocalDate until) {
        payments.save(MemberPaymentEntity.builder().userId(userId).paymentItemId(item.getId())
                .amountPaid(new BigDecimal("100.00")).paymentMethod(PaymentMethod.STRIPE)
                .status(status).validFrom(JST_DATE.minusDays(30)).validUntil(until).build());
    }
}
