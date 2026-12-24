package com.mannschaft.app.reservation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.reservation.dto.GenerateSlotsResponse;
import com.mannschaft.app.reservation.dto.SlotTemplateListResponse;
import com.mannschaft.app.reservation.dto.SlotTemplateResponse;
import com.mannschaft.app.reservation.entity.ReservationBusinessHourEntity;
import com.mannschaft.app.reservation.entity.ReservationSlotTemplateEntity;
import com.mannschaft.app.reservation.repository.ReservationBusinessHourRepository;
import com.mannschaft.app.reservation.repository.ReservationSlotTemplateRepository;
import com.mannschaft.app.reservation.service.ReservationSlotGenerationService;
import com.mannschaft.app.reservation.service.ReservationSlotTemplateService;
import com.mannschaft.app.reservation.service.ReservationTemplateStaffWarningService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261216-1048 PR-3: 予約枠テンプレの担当者が担当スタッフになれないときの、枠の自動生成・警告・通知（実 MySQL + 実 Spring MVC）。
 *
 * <ul>
 *   <li>AC3-1: 業務の操作 5 つ（テンプレの保存・営業時間の保存・日次バッチ・手動 generate・臨時営業）で、担当者になれない人の
 *       テンプレからは担当なしの枠ができ、なれる人ならその人が入る。営業時間の保存では変えた曜日のテンプレだけが対象。</li>
 *   <li>AC3-2: 既に作った枠・テンプレの担当者は補正しない。</li>
 *   <li>AC3-3: 同じテンプレについて、宛先 1 人あたりの通知は 1 件（連続・並行・臨時営業の重ね）。</li>
 *   <li>AC3-4: 解除と再通知。AC3-5: 一覧の staffAssignable と照会回数。AC3-6・AC3-10: 宛先。</li>
 *   <li>AC3-11: 生成の成否と確保（DB で確かめられる行）。AC3-12: 競合。AC3-13: 複数テンプレの集約。
 *       AC3-14: 文の数がテンプレ数に比例しない。AC3-15: 空・0 件・null。</li>
 * </ul>
 *
 * <p>生成は日付チャンクの REQUIRES_NEW で実際にコミットされ、通知は AFTER_COMMIT の非同期処理で作られる。そのため本クラスは
 * テストのトランザクションを張らず、下準備をコミットしてから操作し、作った行は後始末で消す（テストで作ったデータに限る）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1048 PR-3 テンプレの担当者の警告・自動生成・通知")
class ReservationTemplateStaffWarningIT extends AbstractMySqlIntegrationTest {

    private static final String TYPE = "RESERVATION_TEMPLATE_STAFF_UNASSIGNABLE";
    private static final String SERVE_AS_STAFF = "SERVE_AS_STAFF";
    private static final long MISSING_USER_ID = 999_999_991L;
    private static final ZoneId TEAM_ZONE = ZoneId.of("Asia/Tokyo");
    private static final LocalTime START = LocalTime.of(10, 0);
    private static final LocalTime END = LocalTime.of(11, 0);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ReservationSlotTemplateRepository templateRepository;
    @Autowired private ReservationSlotGenerationService generationService;
    @Autowired private ReservationSlotTemplateService templateService;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired private ReservationTemplateStaffWarningService warningService;
    @Autowired private ReservationBusinessHourRepository businessHourRepository;

    @PersistenceContext private EntityManager em;

    private TransactionTemplate tx;
    private final List<Long> teams = new ArrayList<>();
    private final List<Long> users = new ArrayList<>();

    private Long teamId;
    private Long otherTeamId;
    private String slug;
    /** ADMIN（操作者・宛先）。 */
    private Long operator;
    /** ADMIN（宛先）。 */
    private Long admin2;
    /** MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN（宛先）。 */
    private Long deputyWith;
    /** 権限なしの DEPUTY_ADMIN（宛先ではない。担当者にはなれる）。 */
    private Long deputyWithout;
    /** 担当者になれない MEMBER。 */
    private Long badStaff;
    /** 担当者になれない MEMBER（2 人目）。 */
    private Long badStaff2;
    /** 宛先から除かれる人（AC3-10）。 */
    private final List<Long> excluded = new ArrayList<>();
    /** 他チームの ADMIN（AC3-6）。 */
    private Long otherTeamAdmin;
    /** 明日（チームの現地日）。 */
    private LocalDate tomorrow;
    /** テンプレの曜日（明日の曜日）。 */
    private ReservationDayOfWeek dow;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        tomorrow = LocalDate.now(TEAM_ZONE).plusDays(1);
        dow = ReservationDayOfWeek.from(tomorrow);
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        tx.executeWithoutResult(s -> {
            teamId = insertTeam("RSVWARN A " + suffix);
            otherTeamId = insertTeam("RSVWARN B " + suffix);
            slug = (String) em.createNativeQuery("SELECT slug FROM teams WHERE id = :id")
                    .setParameter("id", teamId).getSingleResult();
            operator = member("op", teamId, "ADMIN");
            admin2 = member("admin2", teamId, "ADMIN");
            deputyWith = member("deputy-with", teamId, "DEPUTY_ADMIN");
            MembershipTestHelper.grantTeamDeputyPermission(em, deputyWith, teamId, "MANAGE_RESERVATIONS");
            deputyWithout = member("deputy-without", teamId, "DEPUTY_ADMIN");
            badStaff = member("bad", teamId, null);
            badStaff2 = member("bad2", teamId, null);
            // AC3-10: ロールの行が残ったまま脱退した ADMIN / DEPUTY、在籍のアーカイブ、SUPPORTER 行、凍結・退会猶予・論理削除
            Long leftAdmin = member("left-admin", teamId, "ADMIN");
            exec("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' WHERE user_id = :uid", leftAdmin);
            Long leftDeputy = member("left-deputy", teamId, "DEPUTY_ADMIN");
            MembershipTestHelper.grantTeamDeputyPermission(em, leftDeputy, teamId, "MANAGE_RESERVATIONS");
            exec("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' WHERE user_id = :uid", leftDeputy);
            Long archivedAdmin = member("archived-admin", teamId, "ADMIN");
            exec("UPDATE memberships SET archived_at = UTC_TIMESTAMP(), archive_reason = 'RELOCATED', "
                    + "archive_expires_at = DATE_ADD(UTC_TIMESTAMP(), INTERVAL 1 YEAR) WHERE user_id = :uid", archivedAdmin);
            Long supporterAdmin = newUser("supporter-admin");
            MembershipTestHelper.insertMembership(em, supporterAdmin, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
            MembershipTestHelper.insertUserRole(em, supporterAdmin, "ADMIN", teamId, null);
            Long frozenAdmin = member("frozen-admin", teamId, "ADMIN");
            exec("UPDATE users SET status = 'FROZEN' WHERE id = :uid", frozenAdmin);
            Long withdrawingAdmin = member("withdrawing-admin", teamId, "ADMIN");
            exec("UPDATE users SET deleted_at = NOW() WHERE id = :uid", withdrawingAdmin);
            Long deletedDeputy = member("deleted-deputy", teamId, "DEPUTY_ADMIN");
            MembershipTestHelper.grantTeamDeputyPermission(em, deletedDeputy, teamId, "MANAGE_RESERVATIONS");
            exec("UPDATE users SET status = 'ARCHIVED', deleted_at = NOW() WHERE id = :uid", deletedDeputy);
            excluded.addAll(List.of(leftAdmin, leftDeputy, archivedAdmin, supporterAdmin, frozenAdmin,
                    withdrawingAdmin, deletedDeputy, deputyWithout, badStaff, badStaff2));
            otherTeamAdmin = member("other-admin", otherTeamId, "ADMIN");
            openAllDays(teamId);
        });
        setAuth(operator);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        tx.executeWithoutResult(s -> {
            for (Long t : teams) {
                em.createNativeQuery("DELETE FROM notifications WHERE scope_id = :tid AND notification_type = :type")
                        .setParameter("tid", t).setParameter("type", TYPE).executeUpdate();
                for (String table : List.of("reservation_slots", "reservation_slot_templates",
                        "reservation_business_hours", "reservation_lines")) {
                    em.createNativeQuery("DELETE FROM " + table + " WHERE team_id = :tid")
                            .setParameter("tid", t).executeUpdate();
                }
                em.createNativeQuery("DELETE FROM user_permission_groups WHERE group_id IN "
                        + "(SELECT id FROM permission_groups WHERE team_id = :tid)").setParameter("tid", t).executeUpdate();
                em.createNativeQuery("DELETE FROM permission_group_permissions WHERE group_id IN "
                        + "(SELECT id FROM permission_groups WHERE team_id = :tid)").setParameter("tid", t).executeUpdate();
                em.createNativeQuery("DELETE FROM permission_groups WHERE team_id = :tid")
                        .setParameter("tid", t).executeUpdate();
            }
            for (Long u : users) {
                em.createNativeQuery("DELETE FROM notifications WHERE user_id = :uid AND notification_type = :type")
                        .setParameter("uid", u).setParameter("type", TYPE).executeUpdate();
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :uid").setParameter("uid", u).executeUpdate();
                em.createNativeQuery("DELETE FROM memberships WHERE user_id = :uid").setParameter("uid", u).executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id = :uid").setParameter("uid", u).executeUpdate();
            }
            for (Long t : teams) {
                em.createNativeQuery("DELETE FROM teams WHERE id = :tid").setParameter("tid", t).executeUpdate();
            }
        });
        teams.clear();
        users.clear();
        excluded.clear();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3-1 業務の操作 5 つ
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3-1 ① テンプレの保存: 担当者になれなくなった人のテンプレを保存すると、担当なしの枠ができ応答に staffAssignable=false")
    void path1_templateSave() throws Exception {
        UUID bad = templateViaApi(badStaff);
        UUID good = templateViaApi(deputyWithout, LocalTime.of(14, 0));

        MvcResult saved = mockMvc.perform(json(patch(templatesUrl() + "/{id}", teamId, bad),
                Map.of("title", "保存し直し"))).andReturn();
        assertThat(saved.getResponse().getStatus()).as(body(saved)).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(body(saved), "$.data.template.staffAssignable")).isFalse();
        assertThat((Boolean) JsonPath.read(body(saved), "$.data.generation.failed")).isFalse();

        assertThat(slotStaff(bad)).as("担当者になれない人のテンプレの枠は担当なし").isNotEmpty().containsOnly((Long) null);
        assertThat(slotStaff(good)).as("保存したテンプレの分だけを生成する").isEmpty();

        // 担当者になれる人のテンプレも保存すると、その枠にはその人が入り、応答は staffAssignable=true
        MvcResult savedGood = mockMvc.perform(json(patch(templatesUrl() + "/{id}", teamId, good),
                Map.of("title", "保存し直し"))).andReturn();
        assertThat(savedGood.getResponse().getStatus()).as(body(savedGood)).isEqualTo(200);
        assertThat((Boolean) JsonPath.read(body(savedGood), "$.data.template.staffAssignable")).isTrue();
        assertThat(slotStaff(good)).as("担当者になれる人のテンプレの枠にはその人").isNotEmpty().containsOnly(deputyWithout);
        assertThat(notifiedAt(good)).isNull();
        assertThat(notifiedAt(bad)).as("通知の確保").isNotNull();
        awaitRecipients(1);
        assertThat(templateStaff(bad)).as("AC3-2 テンプレの担当者は補正しない").isEqualTo(badStaff);
    }

    @Test
    @DisplayName("AC3-1 ② 営業時間の保存: 変えた曜日のテンプレだけが検知・生成の対象")
    void path2_businessHoursSave() throws Exception {
        ReservationDayOfWeek otherDow = ReservationDayOfWeek.from(tomorrow.plusDays(1));
        tx.executeWithoutResult(s -> exec("UPDATE reservation_business_hours SET is_open = 0 "
                + "WHERE team_id = :uid AND day_of_week IN ('" + dow.name() + "', '" + otherDow.name() + "')", teamId));
        UUID changed = template(badStaff, dow, START);
        UUID untouched = template(badStaff2, otherDow, START);

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("dayOfWeek", dow.name());
        entry.put("isOpen", true);
        entry.put("openTime", "09:00");
        entry.put("closeTime", "18:00");
        entry.put("endsNextDay", false);
        MvcResult result = mockMvc.perform(json(put("/api/v1/teams/{teamId}/reservation-settings/business-hours", teamId),
                Map.of("hours", List.of(entry)))).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);

        assertThat(slotStaff(changed)).as("変えた曜日: 担当なしで生成").isNotEmpty().containsOnly((Long) null);
        assertThat(notifiedAt(changed)).isNotNull();
        assertThat(slotStaff(untouched)).as("変えていない曜日: 生成しない").isEmpty();
        assertThat(notifiedAt(untouched)).as("変えていない曜日: 警告もしない").isNull();
        awaitRecipients(1);
    }

    @Test
    @DisplayName("AC3-1 ③ 日次バッチ（差分生成）: 担当なしの枠と通知。担当者になれる人のテンプレはその人")
    void path3_batch() {
        UUID bad = template(badStaff, dow, START);
        UUID good = template(deputyWithout, dow, LocalTime.of(14, 0));

        generationService.generateDiffForTeam(teamId);

        assertThat(slotStaff(bad)).isNotEmpty().containsOnly((Long) null);
        assertThat(slotStaff(good)).isNotEmpty().containsOnly(deputyWithout);
        assertThat(notifiedAt(bad)).isNotNull();
        assertThat(notifiedAt(good)).isNull();
        awaitRecipients(1);
    }

    @Test
    @DisplayName("AC3-1 ④ 手動 generate（API）: 担当なしの枠と通知")
    void path4_manualGenerate() throws Exception {
        UUID bad = template(badStaff, dow, START);
        UUID good = template(deputyWithout, dow, LocalTime.of(14, 0));

        MvcResult result = mockMvc.perform(json(post(templatesUrl() + "/generate", teamId), Map.of("weeks", 1)))
                .andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);

        assertThat(slotStaff(bad)).isNotEmpty().containsOnly((Long) null);
        assertThat(slotStaff(good)).isNotEmpty().containsOnly(deputyWithout);
        assertThat(notifiedAt(bad)).isNotNull();
        awaitRecipients(1);
    }

    @Test
    @DisplayName("AC3-1 ⑤ 臨時営業（API）: 定休日でも担当なしの枠と通知")
    void path5_singleDay() throws Exception {
        tx.executeWithoutResult(s -> exec("UPDATE reservation_business_hours SET is_open = 0 WHERE team_id = :uid", teamId));
        UUID bad = template(badStaff, dow, START);
        UUID good = template(deputyWithout, dow, LocalTime.of(14, 0));

        MvcResult result = mockMvc.perform(json(post(templatesUrl() + "/generate-single-day", teamId),
                Map.of("date", tomorrow.plusDays(7).toString(), "sourceDayOfWeek", dow.name()))).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);

        assertThat(slotStaff(bad)).hasSize(2).containsOnly((Long) null);
        assertThat(slotStaff(good)).hasSize(2).containsOnly(deputyWithout);
        assertThat(notifiedAt(bad)).isNotNull();
        awaitRecipients(1);
    }

    @Test
    @DisplayName("AC3-2 既に作った枠の担当者は、その人が担当者になれなくなっても変わらない")
    void existingSlotsKeepStaff() {
        UUID tpl = template(admin2, dow, START);
        generationService.generateForTeam(teamId, 1, operator);
        assertThat(slotStaff(tpl)).isNotEmpty().containsOnly(admin2);

        leave(admin2);
        generationService.generateForTeam(teamId, 2, operator);

        List<Long> staff = slotStaff(tpl);
        assertThat(staff).as("1 週目（既存）は残り、2 週目（新規）は担当なし").contains(admin2).contains((Long) null);
        assertThat(templateStaff(tpl)).isEqualTo(admin2);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3-3 / AC3-4 回数と解除
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3-3 バッチの 2 回・臨時営業の重ね・手動 generate の重ねでも、宛先 1 人あたり 1 件")
    void onlyOnce_sequential() {
        template(badStaff, dow, START);
        generationService.generateDiffForTeam(teamId);
        generationService.generateDiffForTeam(teamId);
        generationService.generateSingleDay(teamId, tomorrow.plusDays(14), dow, operator);
        generationService.generateSingleDay(teamId, tomorrow.plusDays(21), dow, operator);
        generationService.generateForTeam(teamId, 4, operator);
        awaitRecipients(1);
        sleepForAsync();
        assertRecipients(1);
    }

    @Test
    @DisplayName("AC3-3 保存時の生成とバッチ・臨時営業の並行でも、宛先 1 人あたり 1 件")
    void onlyOnce_concurrent() throws Exception {
        UUID tpl = template(badStaff, dow, START);
        ReservationSlotTemplateEntity entity = tx.execute(s -> templateRepository.findById(tpl).orElseThrow());
        ExecutorService pool = Executors.newFixedThreadPool(3);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<CompletableFuture<GenerateSlotsResponse>> futures = List.of(
                    CompletableFuture.supplyAsync(() -> afterLatch(start, () ->
                            generationService.generateForTemplate(teamId, entity, operator)), pool),
                    CompletableFuture.supplyAsync(() -> afterLatch(start, () ->
                            generationService.generateDiffForTeam(teamId)), pool),
                    CompletableFuture.supplyAsync(() -> afterLatch(start, () ->
                            generationService.generateSingleDay(teamId, tomorrow.plusDays(7), dow, operator)), pool));
            start.countDown();
            for (CompletableFuture<GenerateSlotsResponse> f : futures) {
                f.get(60, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
        awaitRecipients(1);
        sleepForAsync();
        assertRecipients(1);
    }

    @Test
    @DisplayName("AC3-4 外す・直すと列が NULL に戻り、資格の回復でも戻る。再び担当者になれなくなれば再び 1 回だけ通知する")
    void resetAndRenotify() throws Exception {
        UUID tpl = template(badStaff, dow, START);
        generationService.generateForTeam(teamId, 1, operator);
        assertThat(notifiedAt(tpl)).isNotNull();
        awaitRecipients(1);

        // 外す（clearStaffUserId=true）→ NULL
        MvcResult cleared = mockMvc.perform(json(patch(templatesUrl() + "/{id}", teamId, tpl),
                Map.of("clearStaffUserId", true))).andReturn();
        assertThat(cleared.getResponse().getStatus()).as(body(cleared)).isEqualTo(200);
        assertThat(notifiedAt(tpl)).as("外すと NULL").isNull();
        assertThat(JsonPath.<Object>read(body(cleared), "$.data.template.staffAssignable")).as("担当者なしは null").isNull();

        // 担当者になれない人を直接戻し、再び検知 → 2 回目の通知
        setTemplateStaff(tpl, badStaff);
        generationService.generateForTeam(teamId, 2, operator);
        assertThat(notifiedAt(tpl)).isNotNull();
        awaitRecipients(2);

        // 直す（担当者になれる人へ変更）→ NULL
        MvcResult fixed = mockMvc.perform(json(patch(templatesUrl() + "/{id}", teamId, tpl),
                Map.of("staffUserId", deputyWithout))).andReturn();
        assertThat(fixed.getResponse().getStatus()).as(body(fixed)).isEqualTo(200);
        assertThat(notifiedAt(tpl)).as("直すと NULL").isNull();
        assertThat((Boolean) JsonPath.read(body(fixed), "$.data.template.staffAssignable")).isTrue();

        // 本人の資格の回復: badStaff を担当者にし、テンプレをその人にしてから検知（列が立つ）→ 資格を与えて生成 → NULL
        setTemplateStaff(tpl, badStaff);
        generationService.generateForTeam(teamId, 3, operator);
        assertThat(notifiedAt(tpl)).isNotNull();
        awaitRecipients(3);
        Long groupId = tx.execute(s -> MembershipTestHelper.assignPermissionGroup(em, badStaff, teamId, null, "MEMBER",
                SERVE_AS_STAFF));
        // 保存時の生成（外す・直すの PATCH）で horizon 内のセルは作り終えているので、試験で作った枠を消してから生成し直す
        tx.executeWithoutResult(s -> em.createNativeQuery("DELETE FROM reservation_slots WHERE team_id = :tid")
                .setParameter("tid", teamId).executeUpdate());
        generationService.generateForTeam(teamId, 4, operator);
        assertThat(notifiedAt(tpl)).as("資格が戻った後の生成で NULL").isNull();
        assertThat(slotStaff(tpl)).as("資格が戻った後の枠には担当者が入る").contains(badStaff);

        // 再び資格を失う → 4 回目の通知（1 回だけ）
        tx.executeWithoutResult(s -> {
            em.createNativeQuery("DELETE FROM user_permission_groups WHERE group_id = :gid")
                    .setParameter("gid", groupId).executeUpdate();
        });
        generationService.generateSingleDay(teamId, tomorrow.plusDays(35), dow, operator);
        generationService.generateSingleDay(teamId, tomorrow.plusDays(42), dow, operator);
        awaitRecipients(4);
        sleepForAsync();
        assertRecipients(4);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3-5 一覧
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3-5 一覧の staffAssignable: なれない人 false・なれる人 true・null・存在しない利用者（不明なユーザー・false）・共有")
    void list_staffAssignable() throws Exception {
        UUID bad = template(badStaff, dow, LocalTime.of(9, 0));
        UUID good = template(deputyWithout, dow, LocalTime.of(10, 0));
        UUID shared = template(deputyWithout, dow, LocalTime.of(11, 0));
        UUID none = template(null, dow, LocalTime.of(12, 0));
        UUID missing = template(MISSING_USER_ID, dow, LocalTime.of(13, 0));

        MvcResult result = mockMvc.perform(get(templatesUrl(), teamId)).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        String json = body(result);
        assertThat(field(json, bad, "staffAssignable")).isEqualTo(false);
        assertThat(field(json, good, "staffAssignable")).isEqualTo(true);
        assertThat(field(json, shared, "staffAssignable")).isEqualTo(true);
        assertThat(json).as("担当者なしは null を明示する").contains("\"staffAssignable\":null");
        assertThat(field(json, none, "staffAssignable")).isNull();
        assertThat(field(json, missing, "staffAssignable")).isEqualTo(false);
        assertThat(field(json, missing, "staffName")).isEqualTo("不明なユーザー");
        assertThat(field(json, good, "staffName")).isEqualTo(field(json, shared, "staffName"));
    }

    @Test
    @DisplayName("AC3-5 空の一覧は 200・空配列")
    void list_empty() throws Exception {
        MvcResult result = mockMvc.perform(get(templatesUrl(), teamId)).andReturn();
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        assertThat(JsonPath.<List<Object>>read(body(result), "$.data.templates")).isEmpty();
    }

    @Test
    @DisplayName("AC3-5 担当者が全員違う 5 件と 20 件で、一覧の SELECT の回数が同じ")
    void list_queryCountConstant() {
        int five = measureList(5);
        int twenty = measureList(20);
        assertThat(twenty).as("5 件=%d, 20 件=%d", five, twenty).isEqualTo(five);
    }

    @Test
    @DisplayName("AC3-5 作成の応答も staffAssignable を返す（なれる人は true、担当者なしは null）")
    void createResponse_staffAssignable() throws Exception {
        MvcResult withStaff = mockMvc.perform(json(post(templatesUrl(), teamId),
                templateBody(deputyWithout, LocalTime.of(9, 0)))).andReturn();
        assertThat(withStaff.getResponse().getStatus()).as(body(withStaff)).isEqualTo(201);
        assertThat((Boolean) JsonPath.read(body(withStaff), "$.data.template.staffAssignable")).isTrue();
        MvcResult noStaff = mockMvc.perform(json(post(templatesUrl(), teamId),
                templateBody(null, LocalTime.of(12, 0)))).andReturn();
        assertThat(noStaff.getResponse().getStatus()).as(body(noStaff)).isEqualTo(201);
        assertThat(JsonPath.<Object>read(body(noStaff), "$.data.template.staffAssignable")).isNull();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3-6 / AC3-10 宛先、AC3-13 集約
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3-6/3-10/3-13 宛先は在籍中の ADMIN と MANAGE_RESERVATIONS の DEPUTY だけ。複数のテンプレは 1 件にまとめ件数を出す")
    void recipients_andAggregation() {
        template(badStaff, dow, START);
        template(badStaff2, dow, LocalTime.of(14, 0));
        generationService.generateForTeam(teamId, 1, operator);

        awaitRecipients(1);
        sleepForAsync();
        Map<Long, List<String[]>> byUser = notifications();
        assertThat(byUser.keySet()).containsExactlyInAnyOrder(operator, admin2, deputyWith);
        for (Long u : excluded) {
            assertThat(byUser).as("除外 %d", u).doesNotContainKey(u);
        }
        assertThat(byUser).doesNotContainKey(otherTeamAdmin);
        for (List<String[]> rows : byUser.values()) {
            assertThat(rows).hasSize(1);
            assertThat(rows.get(0)[0]).as("本文に件数").contains("2");
            assertThat(rows.get(0)[1]).as("遷移先").isEqualTo("/teams/" + slug + "/reservations");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3-11 生成の成否と確保
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3-11 無効なテンプレを保存した後の自動生成: 生成 0・通知なし・列は変わらない")
    void inactiveTemplate_noWarning() throws Exception {
        UUID tpl = template(badStaff, dow, START);
        MvcResult result = mockMvc.perform(json(patch(templatesUrl() + "/{id}", teamId, tpl),
                Map.of("isActive", false))).andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        assertThat((Integer) JsonPath.read(body(result), "$.data.generation.generatedCount")).isZero();
        assertThat(notifiedAt(tpl)).isNull();
        sleepForAsync();
        assertRecipients(0);
    }

    @Test
    @DisplayName("AC3-11 バッチの対象期間が空（from > horizonTo）: 生成 0・通知なし")
    void batch_emptyRange_noWarning() {
        UUID tpl = template(deputyWithout, dow, START);
        LocalDate horizonTo = tomorrow.plusDays(27);
        generationService.generateSingleDay(teamId, horizonTo, dow, operator);
        setTemplateStaff(tpl, badStaff);

        GenerateSlotsResponse response = generationService.generateDiffForTeam(teamId);
        assertThat(response.getGeneratedCount()).isZero();
        assertThat(notifiedAt(tpl)).isNull();
        sleepForAsync();
        assertRecipients(0);
    }

    @Test
    @DisplayName("AC3-11 その曜日が定休日: 生成 0・通知なし・列は変わらない")
    void closedDay_noWarning() {
        tx.executeWithoutResult(s -> exec("UPDATE reservation_business_hours SET is_open = 0 "
                + "WHERE team_id = :uid AND day_of_week = '" + dow.name() + "'", teamId));
        UUID tpl = template(badStaff, dow, START);
        GenerateSlotsResponse response = generationService.generateForTeam(teamId, 4, operator);
        assertThat(response.getGeneratedCount()).isZero();
        assertThat(notifiedAt(tpl)).isNull();
        sleepForAsync();
        assertRecipients(0);
    }

    @Test
    @DisplayName("AC3-11 セルがすべて生成済み: 生成 0 でも 1 回通知し列が立つ")
    void allCellsExisting_stillWarns() {
        UUID tpl = template(deputyWithout, dow, START);
        generationService.generateForTeam(teamId, 1, operator);
        setTemplateStaff(tpl, badStaff);
        GenerateSlotsResponse response = generationService.generateForTeam(teamId, 1, operator);
        assertThat(response.getGeneratedCount()).isZero();
        assertThat(notifiedAt(tpl)).isNotNull();
        awaitRecipients(1);
    }

    @Test
    @DisplayName("AC3-11 翌日までに直した: 担当ありで生成し列は NULL に戻る")
    void fixedBeforeNextRun_resets() {
        UUID tpl = template(badStaff, dow, START);
        generationService.generateForTeam(teamId, 1, operator);
        assertThat(notifiedAt(tpl)).isNotNull();
        setTemplateStaff(tpl, deputyWithout);
        generationService.generateForTeam(teamId, 2, operator);
        assertThat(notifiedAt(tpl)).isNull();
        assertThat(slotStaff(tpl)).contains(deputyWithout);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3-12 競合
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3-12 担当者以外の項目を保存しても確保済みの列は消えない（updatable=false）")
    void nonStaffUpdate_keepsColumn() {
        UUID tpl = template(badStaff, dow, START);
        ReservationSlotTemplateEntity stale = tx.execute(s -> templateRepository.findById(tpl).orElseThrow());
        assertThat(stale.getStaffWarningNotifiedAt()).isNull();
        generationService.generateForTeam(teamId, 1, operator);
        assertThat(notifiedAt(tpl)).isNotNull();

        // 列が NULL だった時点の古いエンティティで、担当者以外の項目を保存する
        tx.executeWithoutResult(s -> {
            stale.changeTitle("古い値での保存");
            templateRepository.save(stale);
        });
        assertThat(notifiedAt(tpl)).as("古い値（NULL）で上書きされない").isNotNull();
    }

    @Test
    @DisplayName("AC3-12 担当者の変更と同時に走った生成（古い担当者の判定）は、新しい担当者について確保も解除もしない")
    void staleJudgement_doesNotTouchNewStaff() throws Exception {
        UUID tpl = template(badStaff, dow, START);
        generationService.generateForTeam(teamId, 1, operator);
        LocalDateTime claimed = notifiedAt(tpl);
        assertThat(claimed).isNotNull();

        // 古い判定: 「担当者 deputyWithout は担当者になれる」→ 解除を試みるが、行の担当者は badStaff なので 0 行
        assertThat(warningService.claimAndPublish(teamId, Map.of(), Map.of(tpl, deputyWithout), List.of(operator))
                .resetCount()).isZero();
        assertThat(notifiedAt(tpl)).isEqualTo(claimed);

        // 古い判定: 「担当者 badStaff2 はなれない」→ 行の担当者は badStaff2 ではないので確保しない
        setTemplateStaff(tpl, deputyWithout);
        clearNotified(tpl);
        assertThat(warningService.claimAndPublish(teamId, Map.of(tpl, badStaff2), Map.of(), List.of(operator))
                .claimedCount()).isZero();
        assertThat(notifiedAt(tpl)).isNull();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3-14 文の数
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3-14 担当資格の SELECT は 1 実行 1 本、確保と解除は最大 3 本で、テンプレ数に比例しない")
    void statementCount_constant() {
        Measured five = measureGeneration(5);
        Measured twenty = measureGeneration(20);
        assertThat(five.staffJudgement).as("担当資格の照会").isEqualTo(1);
        assertThat(twenty.staffJudgement).isEqualTo(1);
        assertThat(five.lock).as("FOR UPDATE").isEqualTo(1);
        assertThat(twenty.lock).isEqualTo(1);
        assertThat(five.update).as("UPDATE").isLessThanOrEqualTo(2);
        assertThat(twenty.update).isEqualTo(five.update);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3-15 空・0 件・null
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3-15 全テンプレの担当者が null: 全部担当なし、警告・通知なし、資格の SQL なし")
    void allNull_noJudgementSql() {
        UUID tpl = template(null, dow, START);
        List<String> sqls;
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            generationService.generateForTeam(teamId, 1, operator);
            sqls = capture.capturedSqls();
        }
        assertThat(sqls).noneMatch(sql -> sql.toLowerCase().contains("target_role = 'member'"));
        assertThat(slotStaff(tpl)).isNotEmpty().containsOnly((Long) null);
        sleepForAsync();
        assertRecipients(0);
    }

    @Test
    @DisplayName("AC3-15 宛先が 0 人: 生成は成功し確保しない。宛先ができれば次の検知で通知する")
    void noRecipients_noClaim() {
        Long lonelyTeam = tx.execute(s -> {
            Long t = insertTeam("RSVWARN lonely " + UUID.randomUUID().toString().substring(0, 8));
            openAllDays(t);
            return t;
        });
        Long lonelyMember = tx.execute(s -> member("lonely", lonelyTeam, null));
        UUID tpl = templateOf(lonelyTeam, lonelyMember, dow, START);

        GenerateSlotsResponse response = generationService.generateForTeam(lonelyTeam, 1, null);
        assertThat(response.getGeneratedCount()).isPositive();
        assertThat(notifiedAt(tpl)).as("宛先 0 人なら確保しない").isNull();

        Long newAdmin = tx.execute(s -> member("lonely-admin", lonelyTeam, "ADMIN"));
        generationService.generateForTeam(lonelyTeam, 2, null);
        assertThat(notifiedAt(tpl)).isNotNull();
        await().atMost(Duration.ofSeconds(10)).until(() -> countFor(newAdmin) == 1);
    }

    @Test
    @DisplayName("AC3-15 物理削除された利用者の ID が残るテンプレ: 担当者になれない扱いで、外すことができる")
    void missingUser_canBeCleared() throws Exception {
        UUID tpl = template(MISSING_USER_ID, dow, START);
        generationService.generateForTeam(teamId, 1, operator);
        assertThat(slotStaff(tpl)).isNotEmpty().containsOnly((Long) null);
        assertThat(notifiedAt(tpl)).isNotNull();
        MvcResult cleared = mockMvc.perform(json(patch(templatesUrl() + "/{id}", teamId, tpl),
                Map.of("clearStaffUserId", true))).andReturn();
        assertThat(cleared.getResponse().getStatus()).as(body(cleared)).isEqualTo(200);
        assertThat(templateStaff(tpl)).isNull();
        assertThat(notifiedAt(tpl)).isNull();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 測定
    // ═════════════════════════════════════════════════════════════════════

    private record Measured(int staffJudgement, int lock, int update) { }

    private Measured measureGeneration(int n) {
        Long t = tx.execute(s -> {
            Long created = insertTeam("RSVWARN gen " + n + " " + UUID.randomUUID().toString().substring(0, 8));
            member("gen-admin-" + n, created, "ADMIN");
            openAllDays(created);
            return created;
        });
        for (int i = 0; i < n; i++) {
            int index = i;
            Long staff = tx.execute(s -> member("gen-staff-" + n + "-" + index, t, null));
            templateOf(t, staff, ReservationDayOfWeek.values()[i % 7], LocalTime.of(9, 0).plusMinutes(60L * (i / 7)));
        }
        List<String> sqls;
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            generationService.generateForTeam(t, 1, null);
            sqls = capture.capturedSqls();
        }
        int judgement = (int) sqls.stream().map(String::toLowerCase)
                .filter(sql -> sql.contains("target_role = 'member'")).count();
        int lock = (int) sqls.stream().map(String::toLowerCase)
                .filter(sql -> sql.contains("reservation_slot_templates") && sql.contains("for update")).count();
        int update = (int) sqls.stream().map(String::toLowerCase)
                .filter(sql -> sql.startsWith("update reservation_slot_templates")).count();
        return new Measured(judgement, lock, update);
    }

    private int measureList(int n) {
        Long t = tx.execute(s -> insertTeam("RSVWARN list " + n + " " + UUID.randomUUID().toString().substring(0, 8)));
        for (int i = 0; i < n; i++) {
            int index = i;
            Long staff = tx.execute(s -> member("list-staff-" + n + "-" + index, t, index % 2 == 0 ? "ADMIN" : null));
            templateOf(t, staff, ReservationDayOfWeek.values()[i % 7], LocalTime.of(9, 0).plusMinutes(60L * (i / 7)));
        }
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            SlotTemplateListResponse response = tx.execute(s -> templateService.listTemplates(t));
            assertThat(response.getTemplates()).hasSize(n);
            assertThat(response.getTemplates()).extracting(SlotTemplateResponse::getStaffAssignable)
                    .doesNotContainNull();
            return (int) capture.capturedSqls().stream()
                    .filter(sql -> sql.trim().toLowerCase().startsWith("select")).count();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // フィクスチャ
    // ═════════════════════════════════════════════════════════════════════

    private UUID templateViaApi(Long staff) throws Exception {
        return templateViaApi(staff, START);
    }

    private UUID templateViaApi(Long staff, LocalTime start) throws Exception {
        // 担当者なしで API から作り（保存時の生成は担当なしになる）、生成された枠を消してから担当者を直接書き込む
        MvcResult created = mockMvc.perform(json(post(templatesUrl(), teamId), templateBody(null, start))).andReturn();
        assertThat(created.getResponse().getStatus()).as(body(created)).isEqualTo(201);
        UUID id = UUID.fromString(JsonPath.read(body(created), "$.data.template.id"));
        tx.executeWithoutResult(s -> em.createNativeQuery("DELETE FROM reservation_slots WHERE team_id = :tid")
                .setParameter("tid", teamId).executeUpdate());
        setTemplateStaff(id, staff);
        return id;
    }

    private Map<String, Object> templateBody(Long staff, LocalTime start) {
        Map<String, Object> body = new HashMap<>();
        body.put("dayOfWeek", dow.name());
        body.put("startTime", start.toString());
        body.put("endTime", start.plusHours(1).toString());
        body.put("staffUserId", staff);
        body.put("title", "RSVWARN");
        return body;
    }

    private UUID template(Long staff, ReservationDayOfWeek day, LocalTime start) {
        return templateOf(teamId, staff, day, start);
    }

    private UUID templateOf(Long team, Long staff, ReservationDayOfWeek day, LocalTime start) {
        return tx.execute(s -> templateRepository.save(ReservationSlotTemplateEntity.builder()
                .teamId(team)
                .dayOfWeek(day)
                .startTime(start)
                .endTime(start.plusHours(1))
                .staffUserId(staff)
                .title("RSVWARN")
                .createdBy(operator)
                .build()).getId());
    }

    private void setTemplateStaff(UUID id, Long staff) {
        tx.executeWithoutResult(s -> em.createNativeQuery(
                        "UPDATE reservation_slot_templates SET staff_user_id = :s WHERE HEX(id) = :hex")
                .setParameter("s", staff).setParameter("hex", hex(id)).executeUpdate());
    }

    private void clearNotified(UUID id) {
        tx.executeWithoutResult(s -> em.createNativeQuery(
                        "UPDATE reservation_slot_templates SET staff_warning_notified_at = NULL WHERE HEX(id) = :hex")
                .setParameter("hex", hex(id)).executeUpdate());
    }

    private LocalDateTime notifiedAt(UUID id) {
        Object value = tx.execute(s -> em.createNativeQuery(
                        "SELECT staff_warning_notified_at FROM reservation_slot_templates WHERE HEX(id) = :hex")
                .setParameter("hex", hex(id)).getSingleResult());
        if (value == null) {
            return null;
        }
        return value instanceof java.sql.Timestamp ts ? ts.toLocalDateTime() : (LocalDateTime) value;
    }

    private Long templateStaff(UUID id) {
        Object value = tx.execute(s -> em.createNativeQuery(
                        "SELECT staff_user_id FROM reservation_slot_templates WHERE HEX(id) = :hex")
                .setParameter("hex", hex(id)).getSingleResult());
        return value == null ? null : ((Number) value).longValue();
    }

    @SuppressWarnings("unchecked")
    private List<Long> slotStaff(UUID templateId) {
        List<Object> rows = tx.execute(s -> em.createNativeQuery(
                        "SELECT staff_user_id FROM reservation_slots WHERE HEX(template_id) = :hex")
                .setParameter("hex", hex(templateId)).getResultList());
        List<Long> result = new ArrayList<>();
        for (Object row : rows) {
            result.add(row == null ? null : ((Number) row).longValue());
        }
        return result;
    }

    private static String hex(UUID id) {
        return id.toString().replace("-", "").toUpperCase();
    }

    private void leave(Long userId) {
        tx.executeWithoutResult(s ->
                exec("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' WHERE user_id = :uid", userId));
    }

    /** 宛先 3 人（operator・admin2・deputyWith）それぞれに expected 件届くまで待つ。 */
    private void awaitRecipients(int expected) {
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> assertRecipients(expected));
    }

    private void assertRecipients(int expected) {
        Map<Long, List<String[]>> byUser = notifications();
        for (Long u : List.of(operator, admin2, deputyWith)) {
            assertThat(byUser.getOrDefault(u, List.of())).as("宛先 %d の通知件数", u).hasSize(expected);
        }
    }

    private long countFor(Long userId) {
        return tx.execute(s -> ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM notifications WHERE user_id = :uid AND notification_type = :type")
                .setParameter("uid", userId).setParameter("type", TYPE).getSingleResult()).longValue());
    }

    @SuppressWarnings("unchecked")
    private Map<Long, List<String[]>> notifications() {
        List<Object[]> rows = tx.execute(s -> em.createNativeQuery(
                        "SELECT user_id, body, action_url FROM notifications "
                                + "WHERE notification_type = :type AND scope_id = :tid ORDER BY id")
                .setParameter("type", TYPE).setParameter("tid", teamId).getResultList());
        Map<Long, List<String[]>> byUser = new HashMap<>();
        for (Object[] row : rows) {
            byUser.computeIfAbsent(((Number) row[0]).longValue(), k -> new ArrayList<>())
                    .add(new String[]{(String) row[1], (String) row[2]});
        }
        return byUser;
    }

    /** 非同期の通知が「後から増えない」ことを確かめるための短い待ち。 */
    private static void sleepForAsync() {
        try {
            Thread.sleep(1_500);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static <T> T afterLatch(CountDownLatch latch, java.util.function.Supplier<T> body) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return body.get();
    }

    private Object field(String json, UUID id, String name) {
        List<Object> values = JsonPath.read(json, "$.data.templates[?(@.id == '" + id + "')]." + name);
        assertThat(values).as("テンプレ %s", id).hasSize(1);
        return values.get(0);
    }

    private String templatesUrl() {
        return "/api/v1/teams/{teamId}/reservation-slot-templates";
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Object body) throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private void openAllDays(Long team) {
        // 時刻は Hibernate の変換で書く（native の TIME リテラルは JVM と DB のタイムゾーン差でずれて読まれる）
        for (ReservationDayOfWeek day : ReservationDayOfWeek.values()) {
            businessHourRepository.save(ReservationBusinessHourEntity.builder()
                    .teamId(team)
                    .dayOfWeek(day.name())
                    .isOpen(true)
                    .openTime(LocalTime.of(9, 0))
                    .closeTime(LocalTime.of(18, 0))
                    .endsNextDay(false)
                    .build());
        }
    }

    private void exec(String sql, Long id) {
        em.createNativeQuery(sql).setParameter("uid", id).executeUpdate();
    }

    /** 在籍（MEMBER 種別）とロールを持つ利用者を作る。role が null なら MEMBER のまま。 */
    private Long member(String key, Long team, String role) {
        Long id = newUser(key);
        MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, team, RoleKind.MEMBER);
        if (role != null) {
            MembershipTestHelper.insertUserRole(em, id, role, team, null);
        }
        return id;
    }

    private Long newUser(String key) {
        String email = "rsvwarn-" + key + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'RSVWARN', 'テスト', 'RSVWARN テスト', 'ACTIVE', "
                                + "1, 1, 1, "
                                + "'NOBODY', 'ANYONE', 1, "
                                + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        Long id = MembershipTestHelper.findUserIdByEmail(em, email);
        users.add(id);
        return id;
    }

    private Long insertTeam(String name) {
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('w-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        Long id = ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
        teams.add(id);
        return id;
    }
}
