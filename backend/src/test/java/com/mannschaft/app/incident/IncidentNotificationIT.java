package com.mannschaft.app.incident;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.incident.service.IncidentService;
import com.mannschaft.app.incident.service.IncidentService.ReportIncidentRequest;
import com.mannschaft.app.incident.service.IncidentSlaBatchService;
import com.mannschaft.app.incident.service.MaintenanceScheduleService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.ExtendedScopeClosed;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.cache.CacheManager;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * インシデントの通知（F07.6・CMP-261230-0855）の宛先・優先度・行き先・文面を、実 MySQL に保存された通知の行で確かめる。
 *
 * <p>通知はコミット後に非同期で作られるため、クラスに {@code @Transactional} を付けず、フィクスチャは
 * {@link TransactionTemplate} でコミットする。「出ないこと」は、同じテストの中で出るべき人に出たことと、
 * 非同期の処理が空になったことを確かめたうえで判定する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("インシデントの通知（実 DB）")
class IncidentNotificationIT extends AbstractMySqlIntegrationTest {

    private static final String REPORTED = "INCIDENT_REPORTED";
    private static final String ASSIGNED = "INCIDENT_ASSIGNED";
    private static final String ACKNOWLEDGED = "INCIDENT_ACKNOWLEDGED";
    private static final String RESOLVED = "INCIDENT_RESOLVED";
    private static final String REOPENED = "INCIDENT_REOPENED";
    private static final String CLOSED = "INCIDENT_CLOSED";
    private static final String FORCE_CLOSED = "INCIDENT_FORCE_CLOSED";
    private static final String SLA_BREACHED = "INCIDENT_SLA_BREACHED";
    private static final String FAILING_TRIGGER = "trg_incident_notification_it_fail";

    @Autowired private IncidentService incidentService;
    @Autowired private IncidentSlaBatchService batchService;
    @Autowired private MaintenanceScheduleService maintenanceScheduleService;
    @Autowired private TransactionTemplate tx;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CacheManager cacheManager;
    @Autowired @Qualifier("event-pool") private Executor eventPool;

    @PersistenceContext private EntityManager em;

    private final List<Long> scopeIds = new ArrayList<>();

    private Long teamId;
    private Long adminId;
    private Long admin2Id;
    private Long deputyId;
    private Long reporterId;
    private Long assigneeId;
    private Long unrelatedId;

    @BeforeEach
    void setUp() {
        awaitEventPoolIdle();
        teamId = insertTeam();
        adminId = insertTeamAdmin("ADMIN");
        admin2Id = insertTeamAdmin("ADMIN");
        deputyId = insertTeamAdmin("DEPUTY_ADMIN");
        reporterId = insertMember(RoleKind.MEMBER);
        assigneeId = insertMember(RoleKind.MEMBER);
        unrelatedId = insertMember(RoleKind.MEMBER);
    }

    /** コミットしたインシデント・定期メンテナンス・通知を残さない（共有 DB の他のテストのバッチに拾わせない）。 */
    @AfterEach
    void cleanUp() {
        awaitEventPoolIdle();
        jdbc.execute("DROP TRIGGER IF EXISTS " + FAILING_TRIGGER);
        for (Long scopeId : scopeIds) {
            jdbc.update("DELETE FROM notifications WHERE source_type = 'INCIDENT' AND scope_id = ?", scopeId);
            jdbc.update("DELETE FROM incident_status_histories WHERE incident_id IN "
                    + "(SELECT id FROM incidents WHERE scope_id = ?)", scopeId);
            jdbc.update("DELETE FROM incident_assignments WHERE incident_id IN "
                    + "(SELECT id FROM incidents WHERE scope_id = ?)", scopeId);
            jdbc.update("DELETE FROM incidents WHERE scope_id = ?", scopeId);
            jdbc.update("DELETE FROM incident_maintenance_schedules WHERE scope_id = ?", scopeId);
        }
    }

    // ───────── 報告（AC-1・AC-2） ─────────

    @Test
    @DisplayName("AC-1: 報告すると管理者（ADMIN・DEPUTY_ADMIN）全員に1件ずつ出る。ほかのメンバーには出ない")
    void 報告は管理者全員に出る() {
        Long id = report(reporterId, "MEDIUM", "水漏れ");

        assertRecipients(id, REPORTED, adminId, admin2Id, deputyId);
        assertThat(typesOf(id)).containsOnly(REPORTED);
        assertThat(rows(id)).allSatisfy(row -> {
            assertThat(row).containsEntry("actor_id", reporterId)
                    .containsEntry("scope_type", "TEAM").containsEntry("scope_id", teamId);
            assertThat((String) row.get("body")).contains("水漏れ");
        });
    }

    @Test
    @DisplayName("AC-1: 報告者本人が管理者なら、本人には出ず、ほかの管理者にだけ出る")
    void 報告した管理者本人には出ない() {
        Long id = report(adminId, "MEDIUM", "管理者の報告");

        assertRecipients(id, REPORTED, admin2Id, deputyId);
    }

    @ParameterizedTest(name = "緊急度 {0} → 通知の優先度 {1}")
    @CsvSource({"CRITICAL, URGENT", "HIGH, NORMAL", "MEDIUM, NORMAL", "LOW, NORMAL"})
    @DisplayName("AC-2: 緊急度が CRITICAL の報告だけ URGENT で、ほかは NORMAL")
    void 報告の優先度(String incidentPriority, String notificationPriority) {
        Long id = report(reporterId, incidentPriority, "優先度");

        assertRecipients(id, REPORTED, adminId, admin2Id, deputyId);
        assertThat(rows(id)).extracting(row -> row.get("priority")).containsOnly(notificationPriority);
    }

    // ───────── 割当（AC-3） ─────────

    @Test
    @DisplayName("AC-3: 割り当てられた人だけに出る。管理者が自分に割り当てたときは出ない")
    void 割当は本人だけに出る() {
        Long selfAssigned = insertIncident("ACKNOWLEDGED", reporterId);
        incidentService.assignIncident(selfAssigned, adminId, "USER", adminId);
        Long id = insertIncident("ACKNOWLEDGED", reporterId, admin2Id);
        incidentService.assignIncident(id, assigneeId, "USER", adminId);

        assertRecipients(id, ASSIGNED, assigneeId);
        assertThat(typesOf(id)).containsOnly(ASSIGNED);
        assertThat(rows(id)).extracting(row -> row.get("priority")).containsOnly("NORMAL");
        assertThat(rows(selfAssigned)).as("自分への割当は通知しない").isEmpty();
    }

    // ───────── 状態変更（AC-4〜AC-6） ─────────

    @Test
    @DisplayName("AC-4: 受付と解決は報告者に出る。対応開始と報告者の確認では何も出ない")
    void 受付と解決は報告者に出る() {
        Long id = insertIncident("REPORTED", reporterId, assigneeId);
        incidentService.changeStatus(id, adminId, "ACKNOWLEDGED", null);
        incidentService.changeStatus(id, assigneeId, "IN_PROGRESS", null);
        incidentService.changeStatus(id, assigneeId, "RESOLVED", null);
        incidentService.changeStatus(id, reporterId, "CONFIRMED", null);

        assertRecipients(id, ACKNOWLEDGED, reporterId);
        assertRecipients(id, RESOLVED, reporterId);
        assertThat(typesOf(id)).containsExactlyInAnyOrder(ACKNOWLEDGED, RESOLVED);
        assertThat(rows(id)).extracting(row -> row.get("priority")).containsOnly("NORMAL");
    }

    @Test
    @DisplayName("AC-5: 再オープンは担当者全員と管理者に理由つきで出る。兼任でも1件で、外部業者の行は宛先にならない")
    void 再オープンは担当者と管理者に理由つきで出る() {
        Long secondAssignee = insertMember(RoleKind.MEMBER);
        Long id = insertIncident("RESOLVED", reporterId, assigneeId, secondAssignee, admin2Id);
        jdbc.update("INSERT INTO incident_assignments (incident_id, assignee_type, external_name, created_at) "
                + "VALUES (?, 'EXTERNAL', '外部業者', NOW())", id);
        incidentService.changeStatus(id, reporterId, "REOPENED", "まだ水が漏れています");

        assertRecipients(id, REOPENED, adminId, admin2Id, deputyId, assigneeId, secondAssignee);
        assertThat(typesOf(id)).containsOnly(REOPENED);
        assertThat(rows(id)).allSatisfy(row -> {
            assertThat(row).containsEntry("priority", "HIGH").containsEntry("actor_id", reporterId);
            assertThat((String) row.get("body")).contains("まだ水が漏れています");
        });
    }

    @Test
    @DisplayName("AC-6: 確認後のクローズは報告者に LOW で出る。担当者には出ない")
    void 確認後のクローズは報告者に出る() {
        Long id = insertIncident("CONFIRMED", reporterId, assigneeId);
        incidentService.changeStatus(id, adminId, "CLOSED", null);

        assertRecipients(id, CLOSED, reporterId);
        assertThat(typesOf(id)).containsOnly(CLOSED);
        assertThat(rows(id)).extracting(row -> row.get("priority")).containsOnly("LOW");
    }

    @ParameterizedTest(name = "{0} からのクローズ")
    @ValueSource(strings = {"REPORTED", "ACKNOWLEDGED", "IN_PROGRESS", "RESOLVED", "REOPENED"})
    @DisplayName("AC-6: 確認前のクローズ（強制クローズ）は報告者と担当者に HIGH で出る。操作した管理者には出ない")
    void 強制クローズは報告者と担当者に出る(String from) {
        Long id = insertIncident(from, reporterId, assigneeId, adminId);
        incidentService.changeStatus(id, adminId, "CLOSED", "重複のため");

        assertRecipients(id, FORCE_CLOSED, reporterId, assigneeId);
        assertThat(typesOf(id)).containsOnly(FORCE_CLOSED);
        assertThat(rows(id)).extracting(row -> row.get("priority")).containsOnly("HIGH");
    }

    // ───────── SLA 超過（AC-7・AC-8） ─────────

    @Test
    @DisplayName("AC-7: SLA 超過は管理者と担当者全員に URGENT で1回だけ出る。次のバッチでは重複せず、担当者0人でも管理者に出る")
    void SLA超過は一度だけ出る() {
        Long secondAssignee = insertMember(RoleKind.MEMBER);
        Long assigned = insertOverdueIncident(assigneeId, secondAssignee, admin2Id);
        Long unassigned = insertOverdueIncident();
        batchService.runSlaCheck();

        assertRecipients(assigned, SLA_BREACHED, adminId, admin2Id, deputyId, assigneeId, secondAssignee);
        assertRecipients(unassigned, SLA_BREACHED, adminId, admin2Id, deputyId);
        assertThat(rows(assigned)).allSatisfy(row ->
                assertThat(row).containsEntry("priority", "URGENT").containsEntry("actor_id", null));

        Long later = insertOverdueIncident();
        batchService.runSlaCheck();

        // 2 回目のバッチが実際に動いて通知を出したことを確かめてから、前の 2 件が増えていないことを見る
        assertRecipients(later, SLA_BREACHED, adminId, admin2Id, deputyId);
        assertRecipients(assigned, SLA_BREACHED, adminId, admin2Id, deputyId, assigneeId, secondAssignee);
        assertRecipients(unassigned, SLA_BREACHED, adminId, admin2Id, deputyId);
    }

    @Test
    @DisplayName("AC-8: 150件が同時に SLA を超過しても、全件の通知が出る")
    void 大量に超過しても全件出る() {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 150; i++) {
            ids.add(insertOverdueIncident());
        }
        batchService.runSlaCheck();

        assertAdminsNotifiedOfAll(SLA_BREACHED, ids);
    }

    @Test
    @DisplayName("AC-8・AC-13: 定期メンテナンスの件が1回のバッチで150件できても、全件の通知が出る")
    void 定期メンテナンスを大量に生成しても全件出る() {
        for (int i = 0; i < 150; i++) {
            insertMaintenanceSchedule(adminId);
        }
        batchService.runSlaCheck();

        List<Long> ids = jdbc.queryForList("SELECT id FROM incidents WHERE scope_type = 'TEAM' AND scope_id = ?",
                Long.class, teamId);
        assertThat(ids).hasSize(150);
        assertAdminsNotifiedOfAll(REPORTED, ids);
    }

    // ───────── 開けない人には出さない（AC-9） ─────────

    @Test
    @DisplayName("AC-9: 脱退・退会・凍結・SUPPORTER・他チーム・在籍の無い SYSTEM_ADMIN には出ず、今開ける人にだけ出る")
    void 開けない人には出ない() {
        Long leftAdmin = insertTeamAdmin("ADMIN");
        leave(leftAdmin);
        Long leftAssignee = insertMember(RoleKind.MEMBER);
        leave(leftAssignee);
        Long withdrawn = insertMember(RoleKind.MEMBER);
        jdbc.update("UPDATE users SET deleted_at = NOW() WHERE id = ?", withdrawn);
        Long frozenAdmin = insertTeamAdmin("ADMIN");
        jdbc.update("UPDATE users SET status = 'FROZEN' WHERE id = ?", frozenAdmin);
        Long frozenAssignee = insertMember(RoleKind.MEMBER);
        jdbc.update("UPDATE users SET status = 'FROZEN' WHERE id = ?", frozenAssignee);
        Long supporter = insertMember(RoleKind.SUPPORTER);
        Long systemAdmin = insertUser("ja");
        inTx(() -> MembershipTestHelper.insertUserRole(em, systemAdmin, "SYSTEM_ADMIN", null, null));
        Long otherTeam = insertTeam();
        Long otherTeamAdmin = insertUser("ja");
        inTx(() -> {
            MembershipTestHelper.insertMembership(em, otherTeamAdmin, ScopeType.TEAM, otherTeam, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, otherTeamAdmin, "ADMIN", otherTeam, null);
        });

        Long reopened = insertIncident("RESOLVED", reporterId, assigneeId, leftAdmin, leftAssignee, withdrawn,
                frozenAssignee, supporter, systemAdmin, otherTeamAdmin);
        incidentService.changeStatus(reopened, reporterId, "REOPENED", "理由");
        assertRecipients(reopened, REOPENED, adminId, admin2Id, deputyId, assigneeId);

        // 報告者だけが宛先の通知でも同じ。担当者には出るので、イベントが処理されたことも分かる
        for (Long reporter : List.of(leftAssignee, withdrawn, frozenAssignee, supporter, systemAdmin,
                otherTeamAdmin)) {
            Long closed = insertIncident("RESOLVED", reporter, assigneeId);
            incidentService.changeStatus(closed, adminId, "CLOSED", null);
            assertRecipients(closed, FORCE_CLOSED, assigneeId);
        }
    }

    @Test
    @DisplayName("AC-9: 非公開チームでは、正式メンバーでなく詳細を開けない人には出ず、開ける人にだけ出る")
    void 非公開チームで開けない人には出ない() {
        jdbc.update("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = ?", teamId);
        Long supporter = insertMember(RoleKind.SUPPORTER);
        Long formerAdmin = insertTeamAdmin("ADMIN");
        leave(formerAdmin);

        Long id = insertIncident("RESOLVED", supporter, assigneeId, supporter, formerAdmin);
        incidentService.changeStatus(id, adminId, "CLOSED", null);

        assertRecipients(id, FORCE_CLOSED, assigneeId);
        assertThat(incidentService.getIncident(id, assigneeId).id()).isEqualTo(id);
        for (Long excluded : List.of(supporter, formerAdmin)) {
            assertThatThrownBy(() -> incidentService.getIncident(id, excluded)).isInstanceOf(BusinessException.class);
        }
    }

    @Test
    @DisplayName("AC-9: 論理削除されたインシデントの通知は出ず、ほかの件の通知は出る")
    void 削除済みの件は出ない() {
        Long deleted = insertIncident("RESOLVED", reporterId, assigneeId);
        inTx(() -> {
            incidentService.changeStatus(deleted, reporterId, "REOPENED", "理由");
            incidentService.deleteIncident(deleted, adminId);
        });
        Long kept = insertIncident("RESOLVED", reporterId, assigneeId);
        incidentService.changeStatus(kept, reporterId, "REOPENED", "理由");

        assertRecipients(kept, REOPENED, adminId, admin2Id, deputyId, assigneeId);
        assertThat(rows(deleted)).isEmpty();
    }

    // ───────── 失敗とロールバック（AC-10） ─────────

    @Test
    @DisplayName("AC-10: 拒否された操作・ロールバックされた操作では出ず、続けて成功した操作では出る")
    void 失敗した操作では出ない() {
        Long id = insertIncident("RESOLVED", reporterId, assigneeId);
        assertThatThrownBy(() -> incidentService.changeStatus(id, reporterId, "REOPENED", " "))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> incidentService.changeStatus(id, unrelatedId, "CLOSED", null))
                .isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> incidentService.assignIncident(id, assigneeId, "USER", adminId))
                .isInstanceOf(BusinessException.class);
        tx.executeWithoutResult(status -> {
            incidentService.changeStatus(id, reporterId, "REOPENED", "取り消される理由");
            incidentService.assignIncident(id, unrelatedId, "USER", adminId);
            status.setRollbackOnly();
        });
        incidentService.changeStatus(id, adminId, "CLOSED", null);

        assertRecipients(id, FORCE_CLOSED, reporterId, assigneeId);
        assertThat(typesOf(id)).as("成功した操作の通知だけ").containsOnly(FORCE_CLOSED);
    }

    @Test
    @DisplayName("AC-10: 1人分の通知の保存に失敗しても、報告は成立し、残りの人には出る")
    void 通知の失敗で操作は失敗しない() {
        jdbc.execute("CREATE TRIGGER " + FAILING_TRIGGER + " BEFORE INSERT ON notifications FOR EACH ROW "
                + "BEGIN IF NEW.user_id = " + adminId + " THEN SIGNAL SQLSTATE '45000' "
                + "SET MESSAGE_TEXT = 'notification failure'; END IF; END");

        Long id = report(reporterId, "MEDIUM", "通知の失敗");

        assertRecipients(id, REPORTED, admin2Id, deputyId);
        assertThat(jdbc.queryForObject("SELECT status FROM incidents WHERE id = ?", String.class, id))
                .isEqualTo("REPORTED");
    }

    // ───────── 行き先（AC-11） ─────────

    @Test
    @DisplayName("AC-11: チームの通知の行き先は、そのチームの画面でその件を開く URL で、受け取った人は詳細を開ける")
    void チームの行き先() {
        String slug = jdbc.queryForObject("SELECT slug FROM teams WHERE id = ?", String.class, teamId);
        Long id = report(reporterId, "MEDIUM", "行き先");

        assertRecipients(id, REPORTED, adminId, admin2Id, deputyId);
        assertThat(rows(id)).allSatisfy(row -> {
            assertThat(row).containsEntry("action_url", "/teams/" + slug + "/incidents?incidentId=" + id);
            assertThat(incidentService.getIncident(id, (Long) row.get("user_id")).id()).isEqualTo(id);
        });
    }

    @Test
    @DisplayName("AC-1・AC-11: 組織のインシデントは組織の管理者に出て、行き先は組織の画面になる")
    void 組織の行き先() {
        Long orgId = insertOrganization();
        Long orgAdmin = insertOrganizationMember(orgId, "ADMIN");
        Long orgDeputy = insertOrganizationMember(orgId, "DEPUTY_ADMIN");
        Long orgMember = insertOrganizationMember(orgId, null);
        String slug = jdbc.queryForObject("SELECT slug FROM organizations WHERE id = ?", String.class, orgId);
        Long id = incidentService.reportIncident(orgMember,
                new ReportIncidentRequest("ORGANIZATION", orgId, null, "組織の件", null, "MEDIUM")).id();

        assertRecipients(id, REPORTED, orgAdmin, orgDeputy);
        assertThat(rows(id)).allSatisfy(row -> {
            assertThat(row).containsEntry("scope_type", "ORGANIZATION").containsEntry("scope_id", orgId)
                    .containsEntry("action_url", "/organizations/" + slug + "/incidents?incidentId=" + id);
            assertThat(incidentService.getIncident(id, (Long) row.get("user_id")).id()).isEqualTo(id);
        });
    }

    // ───────── 言語（AC-12） ─────────

    @Test
    @DisplayName("AC-12: 通知は受け取る人の言語で出る（7つの文面のうち、利用者が選べる6言語）")
    void 受信者の言語で出る() {
        Map<Long, String> expectedTitles = new LinkedHashMap<>();
        expectedTitles.put(assigneeId, "インシデントが再オープンされました");
        expectedTitles.put(insertMember(RoleKind.MEMBER, "en"), "Incident reopened");
        expectedTitles.put(insertMember(RoleKind.MEMBER, "zh"), "事件已重新打开");
        expectedTitles.put(insertMember(RoleKind.MEMBER, "ko"), "인시던트가 다시 열렸습니다");
        expectedTitles.put(insertMember(RoleKind.MEMBER, "es"), "Incidente reabierto");
        expectedTitles.put(insertMember(RoleKind.MEMBER, "de"), "Vorfall wiedereröffnet");
        Long id = insertIncident("RESOLVED", reporterId, expectedTitles.keySet().toArray(Long[]::new));
        incidentService.changeStatus(id, reporterId, "REOPENED", "REASON-1");

        List<Long> expected = new ArrayList<>(expectedTitles.keySet());
        expected.addAll(List.of(adminId, admin2Id, deputyId));
        assertRecipients(id, REOPENED, expected.toArray(Long[]::new));
        Map<Long, String> actualTitles = new LinkedHashMap<>();
        rows(id).forEach(row -> actualTitles.put((Long) row.get("user_id"), (String) row.get("title")));
        assertThat(actualTitles).containsAllEntriesOf(expectedTitles);
        assertThat(rows(id)).allSatisfy(row ->
                assertThat((String) row.get("body")).contains("通知検証", "REASON-1"));
        assertThat(rows(id)).filteredOn(row -> expectedTitles.containsKey((Long) row.get("user_id")))
                .extracting(row -> row.get("body")).as("本文も言語ごとに違う（管理者は日本語なので除く）")
                .doesNotHaveDuplicates().hasSize(6);
    }

    // ───────── 本文の先頭の種別と名前（CMP-261230-1619） ─────────

    @ParameterizedTest(name = "{0} の件")
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("1619 AC-1: 8種すべての通知の本文の先頭に、種別とチーム名・組織名が入る")
    void 全種別の本文に種別と名前が入る(String scopeType) {
        boolean team = "TEAM".equals(scopeType);
        Long scopeId = team ? teamId : insertOrganization();
        Long actor = team ? adminId : insertOrganizationMember(scopeId, "ADMIN");
        Long reporter = team ? reporterId : insertOrganizationMember(scopeId, null);
        Long assignee = team ? assigneeId : insertOrganizationMember(scopeId, null);
        String prefix = team ? "チーム「INC通知チーム」: " : "組織「INC通知組織」: ";

        Long reported = incidentService.reportIncident(reporter,
                new ReportIncidentRequest(scopeType, scopeId, null, "通知検証", null, "MEDIUM")).id();
        Long assigned = insertIncident(scopeType, scopeId, "ACKNOWLEDGED", reporter);
        incidentService.assignIncident(assigned, assignee, "USER", actor);
        Long acknowledged = insertIncident(scopeType, scopeId, "REPORTED", reporter);
        incidentService.changeStatus(acknowledged, actor, "ACKNOWLEDGED", null);
        Long resolved = insertIncident(scopeType, scopeId, "IN_PROGRESS", reporter, assignee);
        incidentService.changeStatus(resolved, assignee, "RESOLVED", null);
        Long reopened = insertIncident(scopeType, scopeId, "RESOLVED", reporter, assignee);
        incidentService.changeStatus(reopened, reporter, "REOPENED", "理由");
        Long closed = insertIncident(scopeType, scopeId, "CONFIRMED", reporter);
        incidentService.changeStatus(closed, actor, "CLOSED", null);
        Long forceClosed = insertIncident(scopeType, scopeId, "REPORTED", reporter);
        incidentService.changeStatus(forceClosed, actor, "CLOSED", null);
        Long breached = insertIncident(scopeType, scopeId, "ACKNOWLEDGED", reporter, assignee);
        jdbc.update("UPDATE incidents SET sla_deadline = DATE_SUB(NOW(), INTERVAL 2 DAY) WHERE id = ?", breached);
        batchService.runSlaCheck();

        Map<Long, String> expected = new LinkedHashMap<>();
        expected.put(reported, REPORTED);
        expected.put(assigned, ASSIGNED);
        expected.put(acknowledged, ACKNOWLEDGED);
        expected.put(resolved, RESOLVED);
        expected.put(reopened, REOPENED);
        expected.put(closed, CLOSED);
        expected.put(forceClosed, FORCE_CLOSED);
        expected.put(breached, SLA_BREACHED);
        expected.forEach((id, type) -> {
            await().atMost(15, TimeUnit.SECONDS).until(() -> !recipients(id, type).isEmpty());
            awaitEventPoolIdle();
            assertThat(rows(id)).as(type).isNotEmpty().allSatisfy(row ->
                    assertThat((String) row.get("body")).startsWith(prefix).contains("通知検証"));
        });
    }

    @Test
    @DisplayName("1619 AC-2: 同じ名前のチームと組織の同じ件名の件は、本文で見分けられる")
    void 同名のチームと組織は本文で見分けられる() {
        Long orgId = insertOrganization();
        Long orgAdmin = insertOrganizationMember(orgId, "ADMIN");
        Long orgReporter = insertOrganizationMember(orgId, null);
        jdbc.update("UPDATE teams SET name = '同じ名前' WHERE id = ?", teamId);
        jdbc.update("UPDATE organizations SET name = '同じ名前' WHERE id = ?", orgId);

        Long teamIncident = report(reporterId, "MEDIUM", "同じ件名");
        Long orgIncident = incidentService.reportIncident(orgReporter,
                new ReportIncidentRequest("ORGANIZATION", orgId, null, "同じ件名", null, "MEDIUM")).id();

        assertRecipients(teamIncident, REPORTED, adminId, admin2Id, deputyId);
        assertRecipients(orgIncident, REPORTED, orgAdmin);
        assertThat(rows(teamIncident)).extracting(row -> row.get("body"))
                .containsOnly("チーム「同じ名前」: 「同じ件名」が報告されました。内容を確認してください。");
        assertThat(rows(orgIncident)).extracting(row -> row.get("body"))
                .containsOnly("組織「同じ名前」: 「同じ件名」が報告されました。内容を確認してください。");
    }

    @Test
    @DisplayName("1619 AC-3: 接頭辞も受け取る人の言語で出て、日本語が混ざらない")
    void 接頭辞も受信者の言語で出る() {
        Map<Long, String> expected = new LinkedHashMap<>();
        expected.put(assigneeId, "チーム「TEAM-A」: 「TITLE-1」が再オープンされました。理由: REASON-1");
        expected.put(insertMember(RoleKind.MEMBER, "en"),
                "Team \"TEAM-A\": \"TITLE-1\" has been reopened. Reason: REASON-1");
        expected.put(insertMember(RoleKind.MEMBER, "zh"), "团队“TEAM-A”：“TITLE-1”已重新打开。原因：REASON-1");
        expected.put(insertMember(RoleKind.MEMBER, "ko"),
                "팀 \"TEAM-A\": \"TITLE-1\" 인시던트가 다시 열렸습니다. 사유: REASON-1");
        expected.put(insertMember(RoleKind.MEMBER, "es"),
                "Equipo «TEAM-A»: Se ha reabierto el incidente «TITLE-1». Motivo: REASON-1");
        expected.put(insertMember(RoleKind.MEMBER, "de"),
                "Team „TEAM-A“: „TITLE-1“ wurde wiedereröffnet. Grund: REASON-1");
        Long id = insertIncident("RESOLVED", reporterId, expected.keySet().toArray(Long[]::new));
        jdbc.update("UPDATE teams SET name = 'TEAM-A' WHERE id = ?", teamId);
        jdbc.update("UPDATE incidents SET title = 'TITLE-1' WHERE id = ?", id);
        incidentService.changeStatus(id, reporterId, "REOPENED", "REASON-1");

        List<Long> all = new ArrayList<>(expected.keySet());
        all.addAll(List.of(adminId, admin2Id, deputyId));
        assertRecipients(id, REOPENED, all.toArray(Long[]::new));
        Map<Long, String> actual = new LinkedHashMap<>();
        rows(id).forEach(row -> actual.put((Long) row.get("user_id"), (String) row.get("body")));
        assertThat(actual).containsAllEntriesOf(expected);
    }

    // ───────── 定期メンテナンス（AC-13） ─────────

    @Test
    @DisplayName("AC-13: バッチが作った定期メンテナンスの件は、予定の作成者を含む管理者全員に出る")
    void 定期メンテナンスの自動生成() {
        insertMaintenanceSchedule(adminId);
        batchService.runSlaCheck();

        Long id = onlyIncidentOfTeam();
        assertRecipients(id, REPORTED, adminId, admin2Id, deputyId);
        assertThat(rows(id)).allSatisfy(row -> {
            assertThat(row).containsEntry("actor_id", null).containsEntry("priority", "NORMAL");
            assertThat((String) row.get("body")).contains("月次点検");
        });
    }

    @Test
    @DisplayName("AC-13: 手動で作った定期メンテナンスの件は、ボタンを押した人を除き、予定の作成者を含む管理者に出る")
    void 定期メンテナンスの手動生成() {
        Long scheduleId = insertMaintenanceSchedule(adminId);
        Long id = maintenanceScheduleService.triggerManually(scheduleId, deputyId).id();

        assertRecipients(id, REPORTED, adminId, admin2Id);
        assertThat(rows(id)).allSatisfy(row -> assertThat(row).containsEntry("actor_id", deputyId));
    }

    // ───────── 機能の閉鎖（AC-14） ─────────

    @Test
    @ExtendedScopeClosed
    @DisplayName("AC-14: 機能が閉じている間は通知を作らず、開いてからの操作では出る")
    void 閉じている間は出ない() {
        Long whileClosed = report(reporterId, "CRITICAL", "閉鎖中");
        Long assignedWhileClosed = insertIncident("ACKNOWLEDGED", reporterId);
        incidentService.assignIncident(assignedWhileClosed, assigneeId, "USER", adminId);
        Long reopenedWhileClosed = insertIncident("RESOLVED", reporterId, assigneeId);
        incidentService.changeStatus(reopenedWhileClosed, reporterId, "REOPENED", "閉鎖中");
        Long overdueWhileClosed = insertOverdueIncident(assigneeId);
        batchService.runSlaCheck();
        awaitEventPoolIdle();

        assertThat(jdbc.update("UPDATE feature_flags SET is_enabled = 1 WHERE flag_key = ?",
                ExtendedScopeClosed.CLOSURE_KEY)).isEqualTo(1);
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        Long afterOpen = report(reporterId, "CRITICAL", "開放後");

        assertRecipients(afterOpen, REPORTED, adminId, admin2Id, deputyId);
        for (Long id : List.of(whileClosed, assignedWhileClosed, reopenedWhileClosed, overdueWhileClosed)) {
            assertThat(rows(id)).isEmpty();
        }
    }

    // ───────── 長さの上限（AC-15） ─────────

    @ParameterizedTest(name = "{0} の受信者")
    @ValueSource(strings = {"ja", "en", "zh", "ko", "es", "de"})
    @DisplayName("AC-15・1619 AC-4: 名前100字・件名200字・理由500字でも、どの言語でも切れずに保存できる")
    void 長い件名と理由でも保存できる(String locale) {
        String title = "件".repeat(200);
        String reason = "由".repeat(500);
        String name = "名".repeat(100);
        Long recipient = insertMember(RoleKind.MEMBER, locale);
        Long id = insertIncident("RESOLVED", reporterId, recipient);
        jdbc.update("UPDATE teams SET name = ? WHERE id = ?", name, teamId);
        jdbc.update("UPDATE incidents SET title = ? WHERE id = ?", title, id);
        incidentService.changeStatus(id, reporterId, "REOPENED", reason);

        assertRecipients(id, REOPENED, adminId, admin2Id, deputyId, recipient);
        assertThat(rows(id)).allSatisfy(row -> assertThat((String) row.get("body")).contains(name, title, reason));

        // 組織の接頭辞は、チームより長い言語がある
        Long orgId = insertOrganization();
        Long orgReporter = insertOrganizationMember(orgId, null);
        Long orgRecipient = insertOrganizationMember(orgId, null);
        jdbc.update("UPDATE users SET locale = ? WHERE id = ?", locale, orgRecipient);
        jdbc.update("UPDATE organizations SET name = ? WHERE id = ?", name, orgId);
        Long orgIncident = insertIncident("ORGANIZATION", orgId, "RESOLVED", orgReporter, orgRecipient);
        jdbc.update("UPDATE incidents SET title = ? WHERE id = ?", title, orgIncident);
        incidentService.changeStatus(orgIncident, orgReporter, "REOPENED", reason);

        assertRecipients(orgIncident, REOPENED, orgRecipient);
        assertThat(rows(orgIncident)).allSatisfy(row ->
                assertThat((String) row.get("body")).contains(name, title, reason));
    }

    // ───────── 検証の補助 ─────────

    /** 指定した種別の通知が、ちょうどこの人たちに1件ずつ出ていることを、非同期の処理が終わったあとまで確かめる。 */
    private void assertRecipients(Long incidentId, String type, Long... expected) {
        await().atMost(15, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(recipients(incidentId, type)).containsExactlyInAnyOrder(expected));
        awaitEventPoolIdle();
        assertThat(recipients(incidentId, type)).containsExactlyInAnyOrder(expected);
    }

    /** 管理者3人のそれぞれに、すべての件の通知が1件ずつ出ていることを確かめる。 */
    private void assertAdminsNotifiedOfAll(String type, List<Long> incidentIds) {
        // 失われた通知は後から届かないので、非同期の処理が空になってから数える
        awaitEventPoolIdle();
        for (Long admin : List.of(adminId, admin2Id, deputyId)) {
            assertThat(jdbc.queryForList("SELECT source_id FROM notifications WHERE source_type = 'INCIDENT' "
                    + "AND scope_id = ? AND notification_type = ? AND user_id = ?", Long.class, teamId, type, admin))
                    .containsExactlyInAnyOrderElementsOf(incidentIds);
        }
    }

    private List<Long> recipients(Long incidentId, String type) {
        return jdbc.queryForList("SELECT user_id FROM notifications WHERE source_type = 'INCIDENT' "
                + "AND source_id = ? AND notification_type = ?", Long.class, incidentId, type);
    }

    private List<Map<String, Object>> rows(Long incidentId) {
        return jdbc.queryForList("SELECT user_id, notification_type, priority, title, body, scope_type, scope_id, "
                + "action_url, actor_id FROM notifications WHERE source_type = 'INCIDENT' AND source_id = ?",
                incidentId);
    }

    private List<String> typesOf(Long incidentId) {
        return rows(incidentId).stream().map(row -> (String) row.get("notification_type")).toList();
    }

    private void awaitEventPoolIdle() {
        ThreadPoolTaskExecutor pool = (ThreadPoolTaskExecutor) eventPool;
        await().atMost(120, TimeUnit.SECONDS).until(() ->
                pool.getThreadPoolExecutor().getQueue().isEmpty() && pool.getActiveCount() == 0);
    }

    // ───────── フィクスチャ ─────────

    private Long report(Long userId, String priority, String title) {
        return incidentService.reportIncident(userId,
                new ReportIncidentRequest("TEAM", teamId, null, title, "本文", priority)).id();
    }

    private Long insertIncident(String status, Long reportedBy, Long... assignees) {
        return insertIncident("TEAM", teamId, status, reportedBy, assignees);
    }

    private Long insertIncident(String scopeType, Long scopeId, String status, Long reportedBy, Long... assignees) {
        return tx.execute(s -> {
            em.createNativeQuery("INSERT INTO incidents (scope_type, scope_id, title, description, status, priority, "
                            + "is_sla_breached, reported_by, version, created_at, updated_at) "
                            + "VALUES (:scopeType, :scopeId, '通知検証', '本文', :status, 'MEDIUM', 0, :reportedBy, 0, "
                            + "NOW(), NOW())")
                    .setParameter("scopeType", scopeType)
                    .setParameter("scopeId", scopeId).setParameter("status", status)
                    .setParameter("reportedBy", reportedBy).executeUpdate();
            Long id = lastInsertId();
            Arrays.stream(assignees).forEach(userId -> em.createNativeQuery(
                            "INSERT INTO incident_assignments (incident_id, assignee_type, user_id, created_at) "
                                    + "VALUES (:id, 'USER', :userId, NOW())")
                    .setParameter("id", id).setParameter("userId", userId).executeUpdate());
            return id;
        });
    }

    private Long insertOverdueIncident(Long... assignees) {
        Long id = insertIncident("ACKNOWLEDGED", reporterId, assignees);
        jdbc.update("UPDATE incidents SET sla_deadline = DATE_SUB(NOW(), INTERVAL 2 DAY) WHERE id = ?", id);
        return id;
    }

    private Long insertMaintenanceSchedule(Long createdBy) {
        return tx.execute(s -> {
            em.createNativeQuery("INSERT INTO incident_maintenance_schedules (scope_type, scope_id, name, "
                            + "cron_expression, next_execution_date, is_active, created_by, version, created_at, "
                            + "updated_at) VALUES ('TEAM', :scopeId, '月次点検', '0 0 9 1 * *', "
                            + "DATE_SUB(CURDATE(), INTERVAL 2 DAY), 1, :createdBy, 0, NOW(), NOW())")
                    .setParameter("scopeId", teamId).setParameter("createdBy", createdBy).executeUpdate();
            return lastInsertId();
        });
    }

    private Long onlyIncidentOfTeam() {
        return jdbc.queryForObject("SELECT id FROM incidents WHERE scope_type = 'TEAM' AND scope_id = ?",
                Long.class, teamId);
    }

    private Long insertTeamAdmin(String roleName) {
        Long userId = insertMember(RoleKind.MEMBER);
        inTx(() -> MembershipTestHelper.insertUserRole(em, userId, roleName, teamId, null));
        return userId;
    }

    private Long insertMember(RoleKind roleKind) {
        return insertMember(roleKind, "ja");
    }

    private Long insertMember(RoleKind roleKind, String locale) {
        Long userId = insertUser(locale);
        inTx(() -> MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, roleKind));
        return userId;
    }

    private Long insertOrganizationMember(Long orgId, String roleName) {
        Long userId = insertUser("ja");
        inTx(() -> {
            MembershipTestHelper.insertMembership(em, userId, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
            if (roleName != null) {
                MembershipTestHelper.insertUserRole(em, userId, roleName, null, orgId);
            }
        });
        return userId;
    }

    private void leave(Long userId) {
        jdbc.update("UPDATE memberships SET left_at = NOW() WHERE user_id = ? AND scope_type = 'TEAM' "
                + "AND scope_id = ?", userId, teamId);
    }

    private Long insertUser(String locale) {
        String email = "incident-notification-" + System.nanoTime() + "@example.com";
        return tx.execute(s -> {
            var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
            em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, "
                            + "display_name, status, is_searchable, handle_searchable, contact_approval_required, "
                            + "online_visibility, dm_receive_from, encryption_key_version, locale, timezone, "
                            + "reporting_restricted, follow_list_visibility, care_notification_enabled, offline_only, "
                            + "created_at, updated_at) VALUES (:email, :emailLookup, 'INC通知', 'テスト', "
                            + "'INC通知テスト', 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, :locale, 'Asia/Tokyo', 0, "
                            + "'PUBLIC', 1, 0, NOW(), NOW())")
                    .setParameter("email", emailColumns.ciphertext())
                    .setParameter("emailLookup", emailColumns.lookup())
                    .setParameter("locale", locale)
                    .executeUpdate();
            return MembershipTestHelper.findUserIdByEmail(em, email);
        });
    }

    private Long insertTeam() {
        return insertScope("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                + "created_at, updated_at) VALUES ('INC通知チーム', 'PUBLIC', 1, 0, 0, "
                + "CONCAT('incn-', LEFT(REPLACE(UUID(),'-',''),12)), NOW(), NOW())");
    }

    private Long insertOrganization() {
        return insertScope("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                + "supporter_enabled, version, slug, created_at, updated_at) "
                + "VALUES ('INC通知組織', 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                + "CONCAT('incn-', LEFT(REPLACE(UUID(),'-',''),12)), NOW(), NOW())");
    }

    private Long insertScope(String sql) {
        Long id = tx.execute(s -> {
            em.createNativeQuery(sql).executeUpdate();
            return lastInsertId();
        });
        scopeIds.add(id);
        return id;
    }

    private Long lastInsertId() {
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }

    private void inTx(Runnable work) {
        tx.executeWithoutResult(s -> work.run());
    }
}
