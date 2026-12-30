package com.mannschaft.app.common.architecture;

import com.mannschaft.app.common.architecture.MoneyServiceAuthzEntryArchTest.MoneyKind;
import com.mannschaft.app.common.architecture.MoneyServiceAuthzEntryArchTest.Rules;
import com.tngtech.archunit.core.domain.JavaClasses;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 金銭系 Service の認可経由の番人（{@link MoneyServiceAuthzEntryArchTest}・CMP-261012-2337）の本番の表の試験
 * （陣立て書 第3.1版 AC-1・AC-2・AC-3 の「帰属できない呼び出しは 0 件」・AC-4 の interface の static の除外）。
 *
 * <p>登録簿 22 件・除外表 15 件はマスター御裁可（2026-12-29・裁可事項 1）の値で、増減は表の差分として見せる。
 * 試練の時点では本番の表が空の雛形なので、本クラスの試験は未実装・件数の不一致を理由に赤になる。</p>
 */
@DisplayName("金銭系 Service の認可経由の番人（CMP-261012-2337）の本番の表（定義・登録簿・網羅性）")
@Tag(ArchUnitTestTag.ARCHUNIT)
class MoneyServiceAuthzRegistryTest {

    private static final String APP = "com.mannschaft.app.";

    /** M-A の 5 パッケージ（§2.1）。 */
    private static final Set<String> CORE_PACKAGES = Set.of(
        APP + "payment", APP + "billing", APP + "receipt", APP + "budget", APP + "shiftbudget");

    /** 登録簿 22 件（§2.1・裁可事項 1。第2版の 20 件に TicketProductEntity・RecruitmentListingEntity を加えたもの）。 */
    private static final Set<String> REGISTRY = Set.of(
        APP + "advertising.entity.AdDailyStatsEntity",
        APP + "advertising.entity.AdInvoiceEntity",
        APP + "advertising.entity.AdInvoiceItemEntity",
        APP + "advertising.campaign.entity.AdMessagingCampaign",
        APP + "advertising.entity.AdRateCardEntity",
        APP + "analytics.entity.AnalyticsDailyRevenueEntity",
        APP + "promotion.entity.CouponEntity",
        APP + "event.entity.EventTicketTypeEntity",
        APP + "facility.entity.FacilityBookingEntity",
        APP + "facility.entity.FacilityBookingEquipmentEntity",
        APP + "facility.entity.FacilityBookingPaymentEntity",
        APP + "parking.entity.ParkingSpacePriceHistoryEntity",
        APP + "parking.entity.ParkingSubleasePaymentEntity",
        APP + "promotion.entity.PromotionBillingRecordEntity",
        APP + "property.entity.PropertyWorkPackageEntity",
        APP + "recruitment.entity.RecruitmentCancellationRecordEntity",
        APP + "recruitment.entity.RecruitmentListingEntity",
        APP + "repairplan.entity.RepairQuoteCard",
        APP + "reservation.entity.ReservationMenuEntity",
        APP + "shift.entity.ShiftHourlyRateEntity",
        APP + "ticket.entity.TicketPaymentEntity",
        APP + "ticket.entity.TicketProductEntity");

    /** 除外表 15 件（§3 の M-C 母集団の未分類。出席率・進捗率と、金銭の移動が無い価格の表示・設定）。 */
    private static final Set<String> EXCLUSIONS = Set.of(
        APP + "resident.entity.PropertyListingEntity",
        APP + "todo.entity.ProjectMilestoneEntity",
        APP + "reservation.entity.ReservationSlotTemplateEntity",
        APP + "actionmemo.entity.ActionMemoEntity",
        APP + "analytics.entity.AnalyticsMonthlySnapshotEntity",
        APP + "todo.entity.ProjectEntity",
        APP + "school.entity.AttendanceRequirementRuleEntity",
        APP + "todo.entity.TodoEntity",
        APP + "reservation.entity.ReservationSlotEntity",
        APP + "school.entity.AttendanceRequirementEvaluationEntity",
        APP + "equipment.entity.EquipmentItemEntity",
        APP + "parking.entity.ParkingWatchlistEntity",
        APP + "school.entity.StudentAttendanceSummaryEntity",
        APP + "repairplan.entity.RepairPlanItem",
        APP + "recruitment.entity.RecruitmentTemplateEntity");

    private final JavaClasses classes = ProductionClasses.get();
    private final Rules rules = MoneyServiceAuthzEntryArchTest.RULES;

    @Test
    @DisplayName("AC-1: アプリのルートと M-A の 5 パッケージ")
    void ルートとMAのパッケージ() {
        assertThat(rules.appRootPackage()).isEqualTo("com.mannschaft.app");
        assertThat(rules.coreMoneyPackages()).containsExactlyInAnyOrderElementsOf(CORE_PACKAGES);
    }

    @Test
    @DisplayName("AC-1: 登録簿は御裁可の 22 件")
    void 登録簿は22件() {
        assertThat(rules.moneyEntities()).hasSize(22).containsExactlyInAnyOrderElementsOf(REGISTRY);
    }

    @Test
    @DisplayName("AC-2: 除外表は 15 件で、理由はすべて空白でない")
    void 除外表は15件() {
        assertThat(rules.excludedEntities()).hasSize(15);
        assertThat(rules.excludedEntities().keySet()).containsExactlyInAnyOrderElementsOf(EXCLUSIONS);
        assertThat(rules.excludedEntities().values()).allMatch(reason -> !reason.isBlank());
    }

    @Test
    @DisplayName("AC-1: 本番の登録簿に不備が無い（不在・金額の型が無い・Repository 0・M-B 0・M-A の空パッケージ）")
    void 登録簿に不備が無い() {
        assertThat(MoneyServiceAuthzEntryArchTest.registryProblems(classes, rules)).isEmpty();
    }

    @Test
    @DisplayName("AC-1: M-A の各パッケージに金銭系 Service が 1 つ以上あり、M-B も 1 つ以上ある")
    void MAの各パッケージとMBは空でない() {
        Map<String, MoneyKind> services = MoneyServiceAuthzEntryArchTest.moneyServices(classes, rules);
        for (String core : CORE_PACKAGES) {
            assertThat(services).as(core)
                .anySatisfy((fqn, kind) -> {
                    assertThat(fqn).startsWith(core + ".");
                    assertThat(kind).isEqualTo(MoneyKind.M_A);
                });
        }
        assertThat(services).containsValue(MoneyKind.M_B);
    }

    @Test
    @DisplayName("AC-2: 母集団（M-A の外の金額らしい @Entity）は登録簿と除外表をちょうど合わせた 37 件で、本番の網羅性に不備が無い")
    void 網羅性() {
        Set<String> expected = new HashSet<>(REGISTRY);
        expected.addAll(EXCLUSIONS);
        assertThat(MoneyServiceAuthzEntryArchTest.moneyEntityPopulation(classes, rules))
            .hasSize(37).containsExactlyInAnyOrderElementsOf(expected);
        assertThat(MoneyServiceAuthzEntryArchTest.coverageProblems(classes, rules)).isEmpty();
    }

    @Test
    @DisplayName("AC-3: 本番で EP に帰属できない Controller 側の呼び出しは 0 件")
    void 帰属できない呼び出しは0件() {
        assertThat(MoneyServiceAuthzEntryArchTest.unattributedEntryCalls(classes, rules)).isEmpty();
    }

    @Test
    @DisplayName("AC-4: interface の static メソッド（StripePaymentProvider#notificationCreditCheckoutReference）は γ の対象にしない")
    void interfaceのstaticは対象外() {
        assertThat(MoneyServiceAuthzEntryArchTest.violations(classes, rules))
            .isNotEmpty()
            .noneMatch(line -> line.contains(".notificationCreditCheckoutReference("));
    }
}
