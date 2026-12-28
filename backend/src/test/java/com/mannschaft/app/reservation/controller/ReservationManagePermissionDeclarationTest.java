package com.mannschaft.app.reservation.controller;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AnnotationTypeFilter;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.RestController;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261225-0240 試練（AC-12）: 予約ドメインの管理 API の認可宣言を reflection で固定する。
 *
 * <p>マスター裁定 2026-12-25: 予約管理ができる副管理者は、予約の管理権限 {@code MANAGE_RESERVATIONS} を持つ人だけに絞る。
 * 管理 API の {@code @PreAuthorize} は正規 SpEL {@value #MANAGE_GATE}（ADMIN と MANAGE_RESERVATIONS を持つ在籍中の
 * DEPUTY_ADMIN。{@code ReservationManageAccessGate}）に揃える。DEPUTY_ADMIN を（権限を問わず）通す腕は、呼び方の項目だけを
 * 変えられる {@code PATCH /reservation-settings}（Q1）にだけ残す（{@value #RESOURCE_NAME_ARM}。在籍を要求する。検分指摘 2）。
 * 呼び方以外の項目が 1 つでも入っていれば、本体で {@code ReservationManageAccessGate#requireManage} を通す。</p>
 *
 * <p>実際の強制（2xx/403/404 と DB の不変）は {@code ReservationManagePermissionContractIT}（実 HTTP・実 MySQL）が見る。
 * 本テストは「宣言の漏れ」と「旧 SpEL の取り残し」を、Docker なしで速く検出する番人。</p>
 */
@DisplayName("CMP-261225-0240 予約管理 API の認可宣言（MANAGE_RESERVATIONS への置換）")
class ReservationManagePermissionDeclarationTest {

    /** 管理 API の正規 SpEL。 */
    static final String MANAGE_GATE = "@reservationManageAccessGate.canManage(authentication, #teamId)";

    /** 呼び方の腕（PATCH /reservation-settings だけ。Q1）。 */
    /** 呼び方の腕（在籍中の ADMIN / DEPUTY_ADMIN。在籍の判定は予約管理の門と同じ。CMP-261225-0240 検分指摘 2）。 */
    static final String RESOURCE_NAME_ARM = "@reservationManageAccessGate.canEditResourceName(authentication, #teamId)";

    private static final String CONTROLLER_PACKAGE = "com.mannschaft.app.reservation.controller";

    /** 呼び方の腕を持つ唯一の EP。 */
    private static final String SETTINGS_PATCH = "ReservationBusinessHourController#updateReservationSetting";

    /** 管理 API（正規 SpEL を持つべき 49 本）。 */
    static final Set<String> MANAGE_ENDPOINTS = Set.of(
            "ReservationBusinessHourController#updateBusinessHours",
            "ReservationBusinessHourController#createBlockedTime",
            "ReservationBusinessHourController#updateBlockedTime",
            "ReservationBusinessHourController#getBlockedTimeImpact",
            "ReservationBusinessHourController#deleteBlockedTime",
            "ReservationGroupController#confirmGroup",
            "ReservationGroupController#completeGroup",
            "ReservationGroupController#markGroupNoShow",
            "ReservationMenuController#createMenu",
            "ReservationMenuController#updateMenu",
            "ReservationMenuController#deleteMenu",
            "ReservationNotificationRecipientController#listRecipients",
            "ReservationNotificationRecipientController#addRecipient",
            "ReservationNotificationRecipientController#updateRecipient",
            "ReservationNotificationRecipientController#deleteRecipient",
            "ReservationRecurringBlockedTimeController#listRules",
            "ReservationRecurringBlockedTimeController#createRule",
            "ReservationRecurringBlockedTimeController#updateRule",
            "ReservationRecurringBlockedTimeController#deleteRule",
            "ReservationRecurringBlockedTimeController#getImpact",
            "ReservationSlotTemplateController#listTemplates",
            "ReservationSlotTemplateController#createTemplate",
            "ReservationSlotTemplateController#updateTemplate",
            "ReservationSlotTemplateController#deleteTemplate",
            "ReservationSlotTemplateController#generate",
            "ReservationSlotTemplateController#generateSingleDay",
            "ReservationWaitlistController#count",
            "TeamEmergencyClosureController#previewClosure",
            "TeamEmergencyClosureController#sendClosure",
            "TeamEmergencyClosureController#listClosures",
            "TeamEmergencyClosureController#getConfirmations",
            "TeamReservationController#listReservations",
            "TeamReservationController#confirmReservation",
            "TeamReservationController#cancelReservation",
            "TeamReservationController#completeReservation",
            "TeamReservationController#markNoShow",
            "TeamReservationController#rescheduleReservation",
            "TeamReservationController#updateAdminNote",
            "TeamReservationController#getStats",
            "TeamReservationController#listReminders",
            "TeamReservationController#createReminder",
            "TeamReservationLineController#createLine",
            "TeamReservationLineController#updateLine",
            "TeamReservationLineController#deleteLine",
            "TeamReservationSlotController#createSlot",
            "TeamReservationSlotController#updateSlot",
            "TeamReservationSlotController#deleteSlot",
            "TeamReservationSlotController#closeSlot",
            "TeamReservationSlotController#reopenSlot");

    /** 予約ドメインの全コントローラの {@code @PreAuthorize}（「クラス#メソッド」→ SpEL）。 */
    private static Map<String, String> declarations() {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AnnotationTypeFilter(RestController.class));
        Map<String, String> found = new TreeMap<>();
        for (BeanDefinition bd : scanner.findCandidateComponents(CONTROLLER_PACKAGE)) {
            Class<?> type = load(bd.getBeanClassName());
            assertThat(type.getAnnotation(PreAuthorize.class))
                    .as("%s にクラス単位の @PreAuthorize を付けない（EP ごとに宣言する）", type.getSimpleName())
                    .isNull();
            for (Method m : type.getDeclaredMethods()) {
                PreAuthorize pa = m.getAnnotation(PreAuthorize.class);
                if (pa != null) {
                    String key = type.getSimpleName() + "#" + m.getName();
                    assertThat(found.put(key, pa.value())).as("同名の EP が重複: %s", key).isNull();
                }
            }
        }
        return found;
    }

    private static Class<?> load(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException e) {
            throw new AssertionError(name, e);
        }
    }

    @Test
    @DisplayName("管理 API は 49 本、呼び方の腕は 1 本（合計 50 本）")
    void countIsFixed() {
        assertThat(MANAGE_ENDPOINTS).hasSize(49);
        assertThat(declarations()).hasSize(50);
    }

    @Test
    @DisplayName("管理 API 49 本は正規 SpEL @reservationManageAccessGate.canManage(authentication, #teamId)")
    void manageEndpointsUseCanonicalSpel() {
        Map<String, String> decl = declarations();
        Map<String, String> wrong = new TreeMap<>();
        for (String ep : MANAGE_ENDPOINTS) {
            String spel = decl.get(ep);
            if (!MANAGE_GATE.equals(spel)) {
                wrong.put(ep, spel);
            }
        }
        assertThat(wrong).as("正規 SpEL でない管理 API").isEmpty();
    }

    @Test
    @DisplayName("PATCH /reservation-settings だけが呼び方の腕（在籍中の ADMIN / DEPUTY_ADMIN の canEditResourceName）を持つ（Q1）")
    void onlySettingsPatchKeepsResourceNameArm() {
        Map<String, String> decl = declarations();
        assertThat(decl.get(SETTINGS_PATCH)).isEqualTo(RESOURCE_NAME_ARM);
        Set<String> scopeAdmin = new TreeSet<>();
        decl.forEach((ep, spel) -> {
            if (spel.contains("isScopeAdmin") || spel.contains("isAdminOrAbove")
                    || spel.contains("canEditResourceName")) {
                scopeAdmin.add(ep);
            }
        });
        assertThat(scopeAdmin).as("DEPUTY_ADMIN を一律に通す SpEL を持つ EP").containsExactly(SETTINGS_PATCH);
    }

    @Test
    @DisplayName("宣言された EP は管理 API 49 本と呼び方の腕だけ（未知の @PreAuthorize がない）")
    void noUnknownDeclarations() {
        Set<String> expected = new TreeSet<>(MANAGE_ENDPOINTS);
        expected.add(SETTINGS_PATCH);
        assertThat(declarations().keySet()).containsExactlyInAnyOrderElementsOf(expected);
    }

    @Test
    @DisplayName("本人・会員の操作（閲覧・予約・自分のキャンセル・waitlist・緊急休業の確認）には @PreAuthorize を付けない（AC-8）")
    void memberOperationsStayOpen() {
        Map<String, String> decl = declarations();
        for (String ep : List.of(
                "TeamReservationController#getReservation",
                "TeamReservationController#createReservation",
                "ReservationGroupController#createGroup",
                "ReservationGroupController#getGroup",
                "ReservationGroupController#cancelGroup",
                "ReservationMenuController#listMenus",
                "TeamReservationLineController#listLines",
                "TeamReservationSlotController#listSlots",
                "TeamReservationSlotController#getSlot",
                "ReservationBusinessHourController#getSettings")) {
            assertThat(decl).as(ep).doesNotContainKey(ep);
        }
    }
}
