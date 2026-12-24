package com.mannschaft.app.activity;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.activity.repository.ActivityResultRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.repository.ScheduleRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** testTXを持たず、独立HTTPトランザクションの競合と途中失敗のcommit後状態を検証する。 */
@AutoConfigureMockMvc
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class ActivityScheduleSyncConcurrencyIntegrationTest extends AbstractMySqlIntegrationTest {
    private static final long AUTHOR = 940200101L;
    private static final long OPERATOR = 940200103L;
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper json;
    @Autowired private ScheduleRepository schedules;
    @Autowired private ActivityResultRepository activities;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;
    private TransactionTemplate tx;
    private Long teamId;
    private Long scheduleId;
    private boolean authorOwned;
    private boolean operatorOwned;
    /** 予定専用権限テストが作った MEMBER ユーザー（後始末で消す）。 */
    private Long createdMemberId;
    /** このクラスが新規に足した permissions 行の名前（元から在った行は触らない）。 */
    private final List<String> createdPermissionNames = new java.util.ArrayList<>();
    /** このクラスが新規に足した MEMBER の role_permissions 行の権限名（元から在った行は触らない）。 */
    private final List<String> createdMemberCeilingNames = new java.util.ArrayList<>();

    @BeforeEach
    void setup() {
        tx = new TransactionTemplate(transactionManager);
        tx.executeWithoutResult(status -> {
            insertOwnedUser(AUTHOR);
            em.createNativeQuery("INSERT INTO teams(name,visibility,supporter_enabled,version,member_count,slug,created_at,updated_at) VALUES('同期競合試練','PUBLIC',1,0,0,CONCAT('sync-c-',LEFT(REPLACE(UUID(),'-',''),8)),NOW(),NOW())").executeUpdate();
            teamId = ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
            MembershipTestHelper.insertMembership(em, AUTHOR, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, AUTHOR, "ADMIN", teamId, null);
            scheduleId = schedules.saveAndFlush(ScheduleEntity.builder().teamId(teamId).title("予定由来")
                    .startAt(LocalDateTime.of(2026, 10, 10, 23, 0)).endAt(LocalDateTime.of(2026, 10, 11, 1, 0))
                    .eventType(EventType.PRACTICE).visibility(ScheduleVisibility.MEMBERS_ONLY)
                    .minViewRole(MinViewRole.MEMBER_PLUS).status(ScheduleStatus.SCHEDULED).createdBy(AUTHOR).build()).getId();
        });
        authorOwned = true;
    }

    @AfterEach
    void cleanup() {
        if (!authorOwned && !operatorOwned) return;
        tx.executeWithoutResult(status -> {
            // 先に足した天井（role_permissions）→ 権限（permissions）の順で、自分が足した行だけを消す。
            // 残すと後続クラスの天井用意（ON DUPLICATE KEY UPDATE）と組み合わさり、is_default=0 の行が
            // 他クラスの前提を崩す（CI で AdminScopeControllersAuthzContractIT の member-permissions が 500）。
            for (String name : createdMemberCeilingNames) {
                em.createNativeQuery("DELETE rp FROM role_permissions rp JOIN roles r ON r.id=rp.role_id JOIN permissions p ON p.id=rp.permission_id WHERE r.name='MEMBER' AND p.name=:name")
                        .setParameter("name", name).executeUpdate();
            }
            for (String name : createdPermissionNames) {
                em.createNativeQuery("DELETE FROM permissions WHERE name=:name").setParameter("name", name).executeUpdate();
            }
            if (authorOwned) {
                // member-permissions の PUT が commit したスコープ上書きと認可キャッシュ世代を消す。
                em.createNativeQuery("DELETE FROM team_role_permissions WHERE scope_type='TEAM' AND scope_id=:id").setParameter("id", teamId).executeUpdate();
                em.createNativeQuery("DELETE FROM role_permission_cache_generations WHERE scope_type='TEAM' AND scope_id=:id").setParameter("id", teamId).executeUpdate();
                em.createNativeQuery("DELETE FROM activity_participants WHERE activity_result_id IN (SELECT id FROM activity_results WHERE schedule_id=:id)").setParameter("id", scheduleId).executeUpdate();
                em.createNativeQuery("DELETE FROM activity_results WHERE schedule_id=:id").setParameter("id", scheduleId).executeUpdate();
                em.createNativeQuery("DELETE FROM schedules WHERE id=:id").setParameter("id", scheduleId).executeUpdate();
                em.createNativeQuery("DELETE FROM memberships WHERE scope_type='TEAM' AND scope_id=:id").setParameter("id", teamId).executeUpdate();
                em.createNativeQuery("DELETE FROM user_roles WHERE team_id=:id").setParameter("id", teamId).executeUpdate();
                em.createNativeQuery("DELETE FROM teams WHERE id=:id").setParameter("id", teamId).executeUpdate();
            }
            if (operatorOwned) {
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id=:id AND team_id IS NULL AND organization_id IS NULL AND role_id=(SELECT id FROM roles WHERE name='SYSTEM_ADMIN')")
                        .setParameter("id", OPERATOR).executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id=:id").setParameter("id", OPERATOR).executeUpdate();
            }
            if (createdMemberId != null) {
                em.createNativeQuery("DELETE FROM users WHERE id=:id").setParameter("id", createdMemberId).executeUpdate();
            }
            if (authorOwned) {
                em.createNativeQuery("DELETE FROM users WHERE id=:id").setParameter("id", AUTHOR).executeUpdate();
            }
        });
        authorOwned = false;
        operatorOwned = false;
        createdMemberId = null;
        createdPermissionNames.clear();
        createdMemberCeilingNames.clear();
    }

    private void insertOwnedUser(long userId) {
        Number existing = (Number) em.createNativeQuery("SELECT COUNT(*) FROM users WHERE id=:id")
                .setParameter("id", userId).getSingleResult();
        assertThat(existing.longValue()).as("試験用ユーザーの事前不在: %s", userId).isZero();
        MembershipTestHelper.insertActiveUser(em, userId);
        Number inserted = (Number) em.createNativeQuery("SELECT ROW_COUNT()").getSingleResult();
        assertThat(inserted.longValue()).as("試験用ユーザーの新規作成: %s", userId).isEqualTo(1);
    }

    @Test
    void 同時作成は独立TXでも一件だけcommitする() throws Exception {
        var start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { start.await(); return create(); });
            var second = pool.submit(() -> { start.await(); return create(); });
            start.countDown();
            long id = first.get(30, TimeUnit.SECONDS).path("id").asLong();
            assertThat(second.get(30, TimeUnit.SECONDS).path("id").asLong()).isEqualTo(id);
            Integer count = tx.execute(status -> activities.findAllByScheduleIdOrderByIdAsc(scheduleId).size());
            assertThat(count).isEqualTo(1);
        }
    }

    @Test
    void 予定保存後の同期検証失敗は両方rollbackする() throws Exception {
        JsonNode activity = create();
        Map<String, Object> update = Map.of("title", "保存されない予定", "startAt", "2026-10-12T23:00:00+09:00", "endAt", "2026-10-13T01:00:00+09:00",
                "allowProxyAttendance", true, "isProxyAutoAccept", true);
        var previewResult = mvc.perform(post("/api/v1/teams/{team}/schedules/{schedule}/activity-sync-preview", teamId, scheduleId)
                .with(user(Long.toString(AUTHOR))).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("scheduleUpdate", update, "updateScope", "THIS_ONLY"))))
                .andExpect(status().isOk()).andReturn();
        JsonNode preview = json.readTree(previewResult.getResponse().getContentAsString()).path("data");
        var body = new java.util.HashMap<>(update);
        // 終了日を選ばないと開始日だけが終了日を越える。apply中の検証失敗を作る。
        body.put("syncConfirmation", Map.of("expectedScheduleState", preview.get("expectedScheduleState"), "activities",
                List.of(Map.of("id", activity.path("id").asLong(), "version", activity.path("version").asLong(), "applyFields", List.of("activityDate")))));
        mvc.perform(patch("/api/v1/teams/{team}/schedules/{schedule}", teamId, scheduleId)
                .with(user(Long.toString(AUTHOR))).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isBadRequest());
        String title = tx.execute(status -> schedules.findById(scheduleId).orElseThrow().getTitle());
        LocalDate date = tx.execute(status -> activities.findById(activity.path("id").asLong()).orElseThrow().getActivityDate());
        assertThat(title).isEqualTo("予定由来");
        assertThat(date).isEqualTo(LocalDate.of(2026, 10, 10));
        tx.executeWithoutResult(status -> {
            var schedule = schedules.findById(scheduleId).orElseThrow();
            assertThat(schedule.getAllowProxyAttendance()).isFalse();
            assertThat(schedule.getIsProxyAutoAccept()).isFalse();
        });
    }

    private JsonNode create() throws Exception {
        var result = mvc.perform(post("/api/v1/activities/draft-from-schedule").with(user(Long.toString(AUTHOR)))
                .param("scope_type", "TEAM").param("scope_id", teamId.toString()).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("scheduleId", scheduleId)))).andExpect(status().isOk()).andReturn();
        return json.readTree(result.getResponse().getContentAsString()).path("data");
    }

    @Test
    void 参加者変更はversionを進め古い同期確認を拒否する() throws Exception {
        JsonNode activity = create();
        var update = Map.<String, Object>of("title", "競合予定", "allowProxyAttendance", true, "isProxyAutoAccept", true);
        var result = mvc.perform(post("/api/v1/teams/{team}/schedules/{schedule}/activity-sync-preview", teamId, scheduleId)
                .with(user(Long.toString(AUTHOR))).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("scheduleUpdate", update))))
                .andExpect(status().isOk()).andReturn();
        var preview = json.readTree(result.getResponse().getContentAsString()).path("data");
        mvc.perform(post("/api/v1/activities/{id}/participants", activity.path("id").asLong())
                .with(user(Long.toString(AUTHOR))).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("userIds", List.of(AUTHOR)))))
                .andExpect(status().isOk());
        var body = new java.util.HashMap<>(update);
        body.put("syncConfirmation", Map.of("expectedScheduleState", preview.get("expectedScheduleState"), "activities",
                List.of(Map.of("id", activity.path("id").asLong(), "version", activity.path("version").asLong(), "applyFields", List.of("title")))));
        mvc.perform(patch("/api/v1/teams/{team}/schedules/{schedule}", teamId, scheduleId)
                .with(user(Long.toString(AUTHOR))).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isConflict());
        Long version = tx.execute(status -> activities.findById(activity.path("id").asLong()).orElseThrow().getVersion());
        assertThat(version).isGreaterThan(activity.path("version").asLong());
        tx.executeWithoutResult(status -> {
            var schedule = schedules.findById(scheduleId).orElseThrow();
            assertThat(schedule.getAllowProxyAttendance()).isFalse();
            assertThat(schedule.getIsProxyAutoAccept()).isFalse();
        });
    }

    @Test
    void 予定専用権限のMEMBERは独立TXでpreviewと予定だけをcommitできる() throws Exception {
        JsonNode activity = create();
        long member = 940200102L;
        tx.executeWithoutResult(status -> {
            insertOwnedUser(member);
            createdMemberId = member;
            MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            for (String permission : List.of("MANAGE_SCHEDULES", "MANAGE_FILES", "MANAGE_POSTS")) {
                int permissionInserted = em.createNativeQuery("INSERT INTO permissions(name,display_name,scope,created_at,updated_at) SELECT :name,:name,'TEAM',NOW(),NOW() FROM DUAL WHERE NOT EXISTS(SELECT 1 FROM permissions WHERE name=:name)")
                        .setParameter("name", permission).executeUpdate();
                if (permissionInserted > 0) createdPermissionNames.add(permission);
                int ceilingInserted = em.createNativeQuery("INSERT INTO role_permissions(role_id,permission_id,is_default,created_at) SELECT r.id,p.id,0,NOW() FROM roles r CROSS JOIN permissions p WHERE r.name='MEMBER' AND p.name=:name AND NOT EXISTS(SELECT 1 FROM role_permissions rp WHERE rp.role_id=r.id AND rp.permission_id=p.id)")
                        .setParameter("name", permission).executeUpdate();
                if (ceilingInserted > 0) createdMemberCeilingNames.add(permission);
            }
            activities.findById(activity.path("id").asLong()).orElseThrow().publish();
        });
        setMemberSchedulePermission(true);
        var update = Map.<String, Object>of("title", "予定担当の保存", "allowProxyAttendance", true, "isProxyAutoAccept", false);
        var preview = mvc.perform(post("/api/v1/teams/{team}/schedules/{schedule}/activity-sync-preview", teamId, scheduleId)
                .with(user(Long.toString(member))).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("scheduleUpdate", update))))
                .andExpect(status().isOk()).andReturn();
        assertThat(json.readTree(preview.getResponse().getContentAsString()).path("data").path("activities").size()).isZero();
        mvc.perform(patch("/api/v1/teams/{team}/schedules/{schedule}", teamId, scheduleId)
                .with(user(Long.toString(member))).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(update))).andExpect(status().isOk());
        String scheduleTitle = tx.execute(status -> schedules.findById(scheduleId).orElseThrow().getTitle());
        String activityTitle = tx.execute(status -> activities.findById(activity.path("id").asLong()).orElseThrow().getTitle());
        Long activityVersion = tx.execute(status -> activities.findById(activity.path("id").asLong()).orElseThrow().getVersion());
        assertThat(scheduleTitle).isEqualTo("予定担当の保存");
        tx.executeWithoutResult(status -> {
            var schedule = schedules.findById(scheduleId).orElseThrow();
            assertThat(schedule.getAllowProxyAttendance()).isTrue();
            assertThat(schedule.getIsProxyAutoAccept()).isFalse();
        });
        assertThat(activityTitle).isEqualTo("予定由来");
        assertThat(activityVersion).isEqualTo(activity.path("version").asLong() + 1);
        setMemberSchedulePermission(false);
        mvc.perform(post("/api/v1/teams/{team}/schedules/{schedule}/activity-sync-preview", teamId, scheduleId)
                .with(user(Long.toString(member))).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("scheduleUpdate", update))))
                .andExpect(status().isForbidden());
        mvc.perform(patch("/api/v1/teams/{team}/schedules/{schedule}", teamId, scheduleId)
                .with(user(Long.toString(member))).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("title", "拒否後保存なし")))).andExpect(status().isForbidden());
        String afterDenied = tx.execute(status -> schedules.findById(scheduleId).orElseThrow().getTitle());
        assertThat(afterDenied).isEqualTo("予定担当の保存");
    }

    private void setMemberSchedulePermission(boolean enabled) throws Exception {
        mvc.perform(put("/api/v1/admin/member-permissions").with(user(Long.toString(AUTHOR)))
                .param("scopeType", "TEAM").param("scopeId", teamId.toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"permissions\":[{\"name\":\"MANAGE_SCHEDULES\",\"enabled\":" + enabled
                        + "},{\"name\":\"MANAGE_FILES\",\"enabled\":false},{\"name\":\"MANAGE_POSTS\",\"enabled\":false}]}"))
                .andExpect(status().isOk());
    }

    @Test
    void 終了処理は所有管理者を回収し別の管理者を残す() throws Exception {
        long operator = 940200103L;
        long sentinel = 940200104L;
        tx.executeWithoutResult(status -> {
            Number existing = (Number) em.createNativeQuery("SELECT COUNT(*) FROM users WHERE id IN (:operator, :sentinel)")
                    .setParameter("operator", operator).setParameter("sentinel", sentinel).getSingleResult();
            assertThat(existing.longValue()).isZero();
            MembershipTestHelper.insertActiveUser(em, sentinel);
            MembershipTestHelper.insertUserRole(em, sentinel, "SYSTEM_ADMIN", null, null);
        });
        try {
            活動スコープ非所属のSYSTEM_ADMINは非所属者と同じく拒否され何もcommitしない();
            cleanup();
            tx.executeWithoutResult(status -> {
                Number own = (Number) em.createNativeQuery("SELECT COUNT(*) FROM user_roles WHERE user_id=:id")
                        .setParameter("id", operator).getSingleResult();
                Number other = (Number) em.createNativeQuery("SELECT COUNT(*) FROM user_roles WHERE user_id=:id")
                        .setParameter("id", sentinel).getSingleResult();
                Number ownUser = (Number) em.createNativeQuery("SELECT COUNT(*) FROM users WHERE id=:id")
                        .setParameter("id", operator).getSingleResult();
                assertThat(own.longValue()).isZero();
                assertThat(ownUser.longValue()).isZero();
                assertThat(other.longValue()).isEqualTo(1);
            });
        } finally {
            tx.executeWithoutResult(status -> {
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id=:id").setParameter("id", sentinel).executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id=:id").setParameter("id", sentinel).executeUpdate();
            });
        }
    }

    @Test
    void 後始末は未所有の固定IDユーザーと権限を残す() {
        boolean created = Boolean.TRUE.equals(tx.execute(status -> {
            Number existing = (Number) em.createNativeQuery("SELECT COUNT(*) FROM users WHERE id=:id")
                    .setParameter("id", OPERATOR).getSingleResult();
            if (existing.longValue() != 0) return false;
            MembershipTestHelper.insertActiveUser(em, OPERATOR);
            MembershipTestHelper.insertUserRole(em, OPERATOR, "SYSTEM_ADMIN", null, null);
            return true;
        }));
        assertThat(created).as("試験用IDの事前不在").isTrue();
        try {
            cleanup();
            Number users = tx.execute(status -> (Number) em.createNativeQuery("SELECT COUNT(*) FROM users WHERE id=:id")
                    .setParameter("id", OPERATOR).getSingleResult());
            Number roles = tx.execute(status -> (Number) em.createNativeQuery("SELECT COUNT(*) FROM user_roles WHERE user_id=:id")
                    .setParameter("id", OPERATOR).getSingleResult());
            assertThat(users.longValue()).as("未所有ユーザー").isEqualTo(1);
            assertThat(roles.longValue()).as("未所有権限").isEqualTo(1);
        } finally {
            tx.executeWithoutResult(status -> {
                em.createNativeQuery("DELETE FROM user_roles WHERE user_id=:id").setParameter("id", OPERATOR).executeUpdate();
                em.createNativeQuery("DELETE FROM users WHERE id=:id").setParameter("id", OPERATOR).executeUpdate();
            });
        }
    }

    /**
     * docs/security/03 §3.6: 所属の無い SYSTEM_ADMIN は非所属者と同じ扱い。
     * 戦役 Z-A PR4 で所属スナップショットの SYSTEM_ADMIN 素通しを、戦役 Z-C1 で予定保存（PATCH・ScheduleService）の
     * 直書き素通しを撤去したため、活動スコープ非所属の運営アカウントは予定の同期確認（activity-sync-preview）も
     * 予定保存も非所属者と完全に同じ応答で拒否され、予定・活動記録は変わらない。
     */
    @Test
    @org.junit.jupiter.api.DisplayName("§3.6: 活動スコープ非所属のSYSTEM_ADMINは同期確認も予定保存も非所属者と同じ応答で拒否され予定も活動記録も変わらない")
    void 活動スコープ非所属のSYSTEM_ADMINは非所属者と同じく拒否され何もcommitしない() throws Exception {
        JsonNode activity = create();
        var update = Map.of("title", "運営の予定保存");
        tx.executeWithoutResult(status -> insertOwnedUser(OPERATOR));
        operatorOwned = true;
        var outsiderPreview = preview(OPERATOR, update);
        var outsiderPatch = patchSchedule(OPERATOR, update);
        tx.executeWithoutResult(status -> MembershipTestHelper.insertUserRole(em, OPERATOR, "SYSTEM_ADMIN", null, null));
        var adminPreview = preview(OPERATOR, update);
        var adminPatch = patchSchedule(OPERATOR, update);
        // 止まる箇所: ActivityScheduleFacade.preview → requireSource → assertCanView（MEMBERS_ONLY の予定・所属なし）
        // = NOT_A_MEMBER → 403 VISIBILITY_001。管理判定（checkScheduleManagementAccess）の手前で止まる。
        assertThat(outsiderPreview.getStatus()).as("非所属者の同期確認は閲覧権限で拒否").isEqualTo(403);
        assertThat(json.readTree(outsiderPreview.getContentAsString()).path("error").path("code").asText())
                .isEqualTo("VISIBILITY_001");
        assertThat(outsiderPatch.getStatus()).as("非所属者の予定保存は管理権限で拒否").isEqualTo(403);
        assertThat(adminPreview.getStatus()).isEqualTo(outsiderPreview.getStatus());
        assertThat(adminPreview.getContentAsString()).isEqualTo(outsiderPreview.getContentAsString());
        assertThat(adminPatch.getStatus()).isEqualTo(outsiderPatch.getStatus());
        assertThat(adminPatch.getContentAsString()).isEqualTo(outsiderPatch.getContentAsString());
        String scheduleTitle = tx.execute(status -> schedules.findById(scheduleId).orElseThrow().getTitle());
        String activityTitle = tx.execute(status -> activities.findById(activity.path("id").asLong()).orElseThrow().getTitle());
        Long activityVersion = tx.execute(status -> activities.findById(activity.path("id").asLong()).orElseThrow().getVersion());
        assertThat(scheduleTitle).isEqualTo("予定由来");
        assertThat(activityTitle).isEqualTo("予定由来");
        assertThat(activityVersion).isEqualTo(activity.path("version").asLong());
    }

    private org.springframework.mock.web.MockHttpServletResponse patchSchedule(long userId, Map<String, String> update) throws Exception {
        return mvc.perform(patch("/api/v1/teams/{team}/schedules/{schedule}", teamId, scheduleId)
                .with(user(Long.toString(userId))).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(update))).andReturn().getResponse();
    }

    private org.springframework.mock.web.MockHttpServletResponse preview(long userId, Map<String, String> update) throws Exception {
        return mvc.perform(post("/api/v1/teams/{team}/schedules/{schedule}/activity-sync-preview", teamId, scheduleId)
                .with(user(Long.toString(userId))).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("scheduleUpdate", update)))).andReturn().getResponse();
    }
}
