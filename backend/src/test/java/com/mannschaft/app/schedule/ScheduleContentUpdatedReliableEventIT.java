package com.mannschaft.app.schedule;

import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.entity.OrganizationEntity;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.schedule.dto.ScheduleWebhookView;
import com.mannschaft.app.schedule.dto.UpdateScheduleRequest;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.event.ScheduleContentUpdatedReliableEvent;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.schedule.service.ScheduleService;
import com.mannschaft.app.schedule.service.ScheduleWebhookViewService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.CommittedEventRecorder;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/**
 * 送信 Webhook（F09.9・CMP-261225-1649）の「予定の更新」の元になる確実配信イベントを、実 MySQL・実 commit で数える契約テスト。
 *
 * <p>チーム・組織の予定の中身が変わった更新操作 1 回につき 1 件。中身の変わらない保存、個人の予定、対象者限定・管理者のみ・
 * カスタム公開範囲の予定では 0 件。あわせて、受け手が送る直前に使う照会（{@link ScheduleWebhookViewService}）も固定する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261225-1649 予定更新の確実配信イベントの発行と照会")
class ScheduleContentUpdatedReliableEventIT extends AbstractMySqlIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Tokyo");
    private static final AtomicLong USER_SEQ = new AtomicLong(9_164_900_000L);

    @Autowired private ScheduleService scheduleService;
    @Autowired private ScheduleWebhookViewService viewService;
    @Autowired private ScheduleRepository scheduleRepository;
    @Autowired private TeamRepository teamRepository;
    @Autowired private OrganizationRepository organizationRepository;
    @Autowired private ApplicationContext context;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    private final List<Long> scheduleIds = new ArrayList<>();
    private TransactionTemplate tx;
    private Long teamId;
    private Long organizationId;
    private Long adminId;
    private LocalDateTime start;
    private CommittedEventRecorder<ScheduleContentUpdatedReliableEvent> recorder;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(transactionManager);
        String suffix = UUID.randomUUID().toString().substring(0, 18);
        teamId = teamRepository.save(TeamEntity.builder().slug("swh-" + suffix).name("予定更新の試験チーム")
                .visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true).build()).getId();
        organizationId = organizationRepository.save(OrganizationEntity.builder().slug("swh-" + suffix)
                .name("予定更新の試験組織").orgType(OrganizationEntity.OrgType.OTHER)
                .visibility(OrganizationEntity.Visibility.PUBLIC)
                .hierarchyVisibility(OrganizationEntity.HierarchyVisibility.NONE).supporterEnabled(true).build()).getId();
        adminId = USER_SEQ.incrementAndGet();
        tx.executeWithoutResult(status -> {
            MembershipTestHelper.insertActiveUser(em, adminId);
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
            MembershipTestHelper.insertMembership(em, adminId, ScopeType.ORGANIZATION, organizationId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", null, organizationId);
        });
        start = LocalDateTime.now(ZONE).plusDays(10).withHour(10).withMinute(0).withSecond(0).withNano(0);
        recorder = new CommittedEventRecorder<>(context, ScheduleContentUpdatedReliableEvent.class,
                event -> scheduleIds.contains(event.scheduleId()));
    }

    @AfterEach
    void tearDown() {
        recorder.close();
        for (int i = scheduleIds.size() - 1; i >= 0; i--) {
            jdbc.update("DELETE FROM schedule_targets WHERE schedule_id = ?", scheduleIds.get(i));
            jdbc.update("DELETE FROM schedules WHERE id = ?", scheduleIds.get(i));
        }
        jdbc.update("DELETE FROM activity_feed WHERE actor_id = ?", adminId);
        jdbc.update("DELETE FROM user_roles WHERE user_id = ?", adminId);
        jdbc.update("DELETE FROM memberships WHERE user_id = ?", adminId);
        jdbc.update("DELETE FROM users WHERE id = ?", adminId);
        jdbc.update("DELETE FROM teams WHERE id = ?", teamId);
        jdbc.update("DELETE FROM organizations WHERE id = ?", organizationId);
    }

    // ───────── 発行する ─────────

    @ParameterizedTest
    @CsvSource({"TEAM", "ORGANIZATION"})
    @DisplayName("題名を変えると 1 件だけ発行され、対象の予定とスコープを指す")
    void 題名変更で1件(String scope) {
        Long id = save(scope, b -> b);

        scheduleService.updateSchedule(id, title("新しい題名"), "THIS_ONLY", adminId);

        assertThat(recorder.events()).hasSize(1);
        ScheduleContentUpdatedReliableEvent event = recorder.events().get(0);
        assertThat(event.eventId()).isNotNull();
        assertThat(event.scheduleId()).isEqualTo(id);
        assertThat(event.teamId()).isEqualTo("TEAM".equals(scope) ? teamId : null);
        assertThat(event.organizationId()).isEqualTo("TEAM".equals(scope) ? null : organizationId);
        assertThat(event.occurredAtInstant()).isCloseTo(Instant.now(), within(Duration.ofMinutes(1)));

        scheduleService.updateSchedule(id, description("新しい説明"), "THIS_ONLY", adminId);
        assertThat(recorder.events()).as("説明だけの変更も中身の変更").hasSize(2);
        assertThat(recorder.events().get(1).eventId()).as("出来事ごとに識別子は別").isNotEqualTo(event.eventId());
    }

    @Test
    @DisplayName("繰り返しの「すべて」は子から操作しても 1 件で、親の予定を指す。「この日以降」も 1 件")
    void 繰り返しは1操作1件() {
        List<Long> series = series();

        scheduleService.updateSchedule(series.get(2), title("すべて変更"), "ALL", adminId);
        assertThat(titles(series)).containsOnly("すべて変更");
        assertThat(recorder.events()).extracting(ScheduleContentUpdatedReliableEvent::scheduleId)
                .containsExactly(series.get(0));

        scheduleService.updateSchedule(series.get(1), title("以降を変更"), "THIS_AND_FOLLOWING", adminId);
        assertThat(recorder.events()).extracting(ScheduleContentUpdatedReliableEvent::scheduleId)
                .containsExactly(series.get(0), series.get(1));
    }

    @Test
    @DisplayName("「すべて」で親と操作した回は変わらず、他の回だけが変わるときも 1 件")
    void すべてで他の回だけ変わっても1件() {
        List<Long> series = series();
        jdbc.update("UPDATE schedules SET title = '別の題名' WHERE id = ?", series.get(2));

        scheduleService.updateSchedule(series.get(1), title("元の題名"), "ALL", adminId);

        assertThat(titles(series)).containsOnly("元の題名");
        assertThat(recorder.events()).hasSize(1);
    }

    // ───────── 発行しない ─────────

    @Test
    @DisplayName("中身の変わらない保存では発行されない（単発・繰り返しの「すべて」とも。出欠設定だけの変更も含めない）")
    void 差分なしは0件() {
        Long id = save("TEAM", b -> b);
        scheduleService.updateSchedule(id, title("元の題名"), "THIS_ONLY", adminId);
        scheduleService.updateSchedule(id, title(null), "THIS_ONLY", adminId);
        scheduleService.updateSchedule(id, request(null, null, null, null, null, null, true), "THIS_ONLY", adminId);

        // 子の開始日時は親と違うので、操作した回と親を比べる実装だと差分があるように見える。
        List<Long> series = series();
        scheduleService.updateSchedule(series.get(2), title("元の題名"), "ALL", adminId);

        assertThat(recorder.events()).isEmpty();
    }

    @ParameterizedTest
    @CsvSource({"SELECTED_MEMBERS,MEMBER_PLUS,MEMBERS_ONLY", "ALL_MEMBERS,ADMIN_ONLY,MEMBERS_ONLY",
            "ALL_MEMBERS,MEMBER_PLUS,CUSTOM_TEMPLATE"})
    @DisplayName("対象者限定・管理者のみ・カスタム公開範囲の予定では発行されず、照会も「送らない」と答えて題名を返さない")
    void 限定された予定は0件(ScheduleTargetMode targetMode, MinViewRole minViewRole, ScheduleVisibility visibility) {
        for (String scope : List.of("TEAM", "ORGANIZATION")) {
            Long id = save(scope, b -> b.targetMode(targetMode).minViewRole(minViewRole).visibility(visibility));

            scheduleService.updateSchedule(id, title("限定の題名"), "THIS_ONLY", adminId);

            assertThat(titles(List.of(id))).containsExactly("限定の題名");
            assertNotDeliverable(id);
        }
        assertThat(recorder.events()).isEmpty();
    }

    @Test
    @DisplayName("題名の変更と同時に管理者のみへ絞ったときも発行されない（変更後の状態で判定する）")
    void 同時に絞れば0件() {
        Long id = save("TEAM", b -> b);

        scheduleService.updateSchedule(id, request("絞った題名", null, null, "ADMIN_ONLY", null, null, null),
                "THIS_ONLY", adminId);
        Long targeted = save("TEAM", b -> b);
        scheduleService.updateSchedule(targeted, request("絞った題名", null, null, null, "SELECTED_MEMBERS",
                List.of(adminId), null), "THIS_ONLY", adminId);

        assertThat(titles(List.of(id, targeted))).containsOnly("絞った題名");
        assertThat(recorder.events()).isEmpty();
        assertNotDeliverable(targeted);
    }

    @Test
    @DisplayName("個人の予定では発行されず、照会も「送らない」と答える")
    void 個人の予定は0件() {
        Long id = save("PERSONAL", b -> b);

        scheduleService.updateSchedule(id, title("個人の題名"), "THIS_ONLY", adminId);

        assertThat(titles(List.of(id))).containsExactly("個人の題名");
        assertThat(recorder.events()).isEmpty();
        assertNotDeliverable(id);
    }

    @Test
    @DisplayName("更新が巻き戻れば 0 件")
    void 巻き戻れば0件() {
        Long id = save("TEAM", b -> b);

        tx.executeWithoutResult(status -> {
            scheduleService.updateSchedule(id, title("巻き戻る題名"), "THIS_ONLY", adminId);
            status.setRollbackOnly();
        });

        assertThat(titles(List.of(id))).containsExactly("元の題名");
        assertThat(recorder.events()).isEmpty();
    }

    // ───────── 照会 ─────────

    @Test
    @DisplayName("照会は題名・スコープ・送ってよいことを返し、呼ぶたびに最新の状態で判定する。削除済み・存在しない予定は空")
    void 照会は最新の状態で答える() {
        Long team = save("TEAM", b -> b);
        Long org = save("ORGANIZATION", b -> b);

        assertThat(viewService.findView(team))
                .contains(new ScheduleWebhookView(team, teamId, null, true, "元の題名"));
        assertThat(viewService.findView(org))
                .contains(new ScheduleWebhookView(org, null, organizationId, true, "元の題名"));

        jdbc.update("UPDATE schedules SET min_view_role = 'ADMIN_ONLY' WHERE id = ?", team);
        assertNotDeliverable(team);

        jdbc.update("UPDATE schedules SET deleted_at = NOW() WHERE id = ?", org);
        assertThat(viewService.findView(org)).isEmpty();
        assertThat(viewService.findView(Long.MAX_VALUE)).isEmpty();
    }

    // ───────── 補助 ─────────

    private void assertNotDeliverable(Long id) {
        ScheduleWebhookView view = viewService.findView(id).orElseThrow();
        assertThat(view.deliverable()).isFalse();
        assertThat(view.title()).isNull();
    }

    private Long save(String scope, UnaryOperator<ScheduleEntity.ScheduleEntityBuilder<?, ?>> custom) {
        ScheduleEntity.ScheduleEntityBuilder<?, ?> builder = ScheduleEntity.builder().title("元の題名").startAt(start)
                .endAt(start.plusHours(1)).allDay(false).eventType(EventType.PRACTICE)
                .visibility(ScheduleVisibility.MEMBERS_ONLY).minViewRole(MinViewRole.MEMBER_PLUS)
                .status(ScheduleStatus.SCHEDULED).createdBy(adminId);
        switch (scope) {
            case "TEAM" -> builder.teamId(teamId);
            case "ORGANIZATION" -> builder.organizationId(organizationId);
            default -> builder.userId(adminId);
        }
        Long id = scheduleRepository.save(custom.apply(builder).build()).getId();
        scheduleIds.add(id);
        return id;
    }

    /** 親 1 件と翌日・翌々日の子 2 件。 */
    private List<Long> series() {
        Long parent = save("TEAM", b -> b.recurrenceRule(
                "{\"type\":\"DAILY\",\"interval\":1,\"endType\":\"COUNT\",\"count\":2}"));
        List<Long> ids = new ArrayList<>(List.of(parent));
        for (int day = 1; day <= 2; day++) {
            LocalDateTime childStart = start.plusDays(day);
            ids.add(save("TEAM", b -> b.parentScheduleId(parent).startAt(childStart).endAt(childStart.plusHours(1))));
        }
        return ids;
    }

    private List<String> titles(List<Long> ids) {
        return ids.stream().map(id -> jdbc.queryForObject("SELECT title FROM schedules WHERE id = ?", String.class, id))
                .toList();
    }

    private static UpdateScheduleRequest title(String title) {
        return request(title, null, null, null, null, null, null);
    }

    private static UpdateScheduleRequest description(String description) {
        return request(null, description, null, null, null, null, null);
    }

    private static UpdateScheduleRequest request(String title, String description, String visibility, String minViewRole,
                                                 String targetMode, List<Long> targets, Boolean attendanceRequired) {
        return new UpdateScheduleRequest(title, description, null, null, null, null, null, visibility, minViewRole, null,
                targetMode, targets, attendanceRequired, null, null, null, null, null, null, null, null);
    }
}
