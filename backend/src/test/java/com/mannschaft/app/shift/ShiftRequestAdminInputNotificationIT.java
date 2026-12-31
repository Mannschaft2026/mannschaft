package com.mannschaft.app.shift;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.shift.entity.ShiftRequestEntity;
import com.mannschaft.app.shift.entity.ShiftScheduleEntity;
import com.mannschaft.app.shift.repository.ShiftRequestRepository;
import com.mannschaft.app.shift.repository.ShiftScheduleRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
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
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 管理者入力（CMP-261204-2259）の本人への通知の実 DB 検証（AC-5・試練）。
 *
 * <ul>
 *   <li>管理者が新規入力・変更・削除すると、希望の持ち主にだけ {@code SHIFT_REQUEST_ADMIN_INPUT} が作られる
 *       （遷移先は FE に実在する {@code /my/shifts}）。操作した管理者・他のメンバーには作られない。</li>
 *   <li>本人が自分で更新したとき・拒否された操作では作られない。</li>
 * </ul>
 *
 * <p>クラスに {@code @Transactional} は付けない（コミットが起きないと AFTER_COMMIT が発火せず偽の緑になる）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261204-2259 管理者入力の本人通知（試練）")
class ShiftRequestAdminInputNotificationIT extends AbstractMySqlIntegrationTest {

    private static final String TYPE = "SHIFT_REQUEST_ADMIN_INPUT";
    private static final LocalDate DAY = LocalDate.of(2026, 11, 2);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private ShiftScheduleRepository scheduleRepository;
    @Autowired private ShiftRequestRepository requestRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private TransactionTemplate transactionTemplate;
    @PersistenceContext private EntityManager em;

    private Long adminId;
    private Long memberId;
    private Long member2Id;
    /** MANAGE_SHIFTS 付きの DEPUTY_ADMIN（CMP-261229-1304 M-3: 権限あり副部長の管理者入力の通知）。 */
    private Long deputyWithId;
    private Long scheduleId;

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_SHIFT_ENABLED");
        transactionTemplate.executeWithoutResult(tx -> {
            String sfx = String.valueOf(System.nanoTime());
            Long teamId = insertTeam("ai-notify-team-" + sfx);
            adminId = insertUser("ai-admin-" + sfx + "@example.com", "管理 太郎");
            memberId = insertUser("ai-member-" + sfx + "@example.com", "メンバー 花子");
            member2Id = insertUser("ai-member2-" + sfx + "@example.com", "メンバー 次郎");
            deputyWithId = insertUser("ai-deputy-" + sfx + "@example.com", "副部長 三郎");
            for (Long uid : List.of(adminId, memberId, member2Id, deputyWithId)) {
                MembershipTestHelper.insertMembership(em, uid, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
            MembershipTestHelper.insertUserRole(em, deputyWithId, "DEPUTY_ADMIN", teamId, null);
            MembershipTestHelper.grantTeamDeputyPermission(em, deputyWithId, teamId, "MANAGE_SHIFTS");
            scheduleId = scheduleRepository.save(ShiftScheduleEntity.builder()
                    .teamId(teamId)
                    .title("管理者入力通知 " + sfx)
                    .periodType(ShiftPeriodType.WEEKLY)
                    .startDate(LocalDate.of(2026, 11, 1))
                    .endDate(LocalDate.of(2026, 11, 7))
                    .status(ShiftScheduleStatus.ADJUSTING)
                    .requestDeadline(LocalDateTime.now().minusDays(1))
                    .createdBy(adminId)
                    .build()).getId();
        });
    }

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("新規入力: 持ち主にだけ通知され、遷移先は /my/shifts、本文に操作者名と日付を含む")
    void 新規入力は持ち主に通知() throws Exception {
        setAuth(adminId);
        Long requestId = adminInput(memberId);

        assertRecipients(requestId, List.of(memberId));
        assertThat(column("action_url", requestId, memberId)).isEqualTo("/my/shifts");
        assertThat(column("title", requestId, memberId)).isEqualTo("管理者があなたのシフト希望を入力しました");
        assertThat(column("body", requestId, memberId)).contains("管理 太郎").contains(DAY.toString());
    }

    @Test
    @DisplayName("変更・削除: それぞれの文言で持ち主にだけ通知される")
    void 変更と削除も持ち主に通知() throws Exception {
        Long requestId = insertSelfRequest(memberId);

        setAuth(adminId);
        mockMvc.perform(patch("/api/v1/shifts/requests/{id}", requestId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("preference", "ABSOLUTE_REST"))))
                .andExpect(status().isOk());
        assertRecipients(requestId, List.of(memberId));
        assertThat(column("title", requestId, memberId)).isEqualTo("管理者があなたのシフト希望を変更しました");

        mockMvc.perform(delete("/api/v1/shifts/requests/{id}", requestId)).andExpect(status().isNoContent());
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(titles(requestId, memberId)).contains("管理者があなたのシフト希望を削除しました"));
        assertThat(recipients(requestId)).containsOnly(memberId);
    }

    @Test
    @DisplayName("CMP-261229-1304（M-3）: 権限あり副部長の変更・削除も、それぞれの文言で持ち主にだけ通知され、本文に操作者名を含む")
    void 権限あり副部長の変更と削除も持ち主に通知() throws Exception {
        Long requestId = insertSelfRequest(memberId);

        setAuth(deputyWithId);
        mockMvc.perform(patch("/api/v1/shifts/requests/{id}", requestId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("preference", "ABSOLUTE_REST"))))
                .andExpect(status().isOk());
        assertRecipients(requestId, List.of(memberId));
        assertThat(column("title", requestId, memberId)).isEqualTo("管理者があなたのシフト希望を変更しました");
        assertThat(column("body", requestId, memberId)).contains("副部長 三郎");

        mockMvc.perform(delete("/api/v1/shifts/requests/{id}", requestId)).andExpect(status().isNoContent());
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(titles(requestId, memberId)).contains("管理者があなたのシフト希望を削除しました"));
        assertThat(recipients(requestId)).containsOnly(memberId);
    }

    @Test
    @DisplayName("本人の更新・拒否された操作では通知されない")
    void 本人の更新と拒否は通知しない() throws Exception {
        Long requestId = insertSelfRequest(memberId);

        // 期限後の ADJUSTING なので本人の更新は 409（本人経路は COLLECTING のみ）。どちらにせよ通知は無い。
        setAuth(memberId);
        mockMvc.perform(patch("/api/v1/shifts/requests/{id}", requestId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("preference", "AVAILABLE"))))
                .andExpect(status().isConflict());
        // CMP-261229-1304: 他人の希望を閲覧できない一般メンバーの変更は、不在の希望と同一の 404（拒否なので通知は無い）。
        setAuth(member2Id);
        mockMvc.perform(patch("/api/v1/shifts/requests/{id}", requestId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("preference", "AVAILABLE"))))
                .andExpect(status().isNotFound());

        await().during(2, TimeUnit.SECONDS).atMost(4, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(recipients(requestId)).isEmpty());
    }

    // ── 検証ヘルパー ──

    private void assertRecipients(Long requestId, List<Long> expected) {
        await().atMost(10, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(recipients(requestId)).containsExactlyInAnyOrderElementsOf(expected));
        await().during(2, TimeUnit.SECONDS).atMost(5, TimeUnit.SECONDS).untilAsserted(() ->
                assertThat(recipients(requestId)).containsExactlyInAnyOrderElementsOf(expected));
    }

    @SuppressWarnings("unchecked")
    private List<Long> recipients(Long requestId) {
        return transactionTemplate.execute(tx -> {
            List<Number> rows = em.createNativeQuery(
                            "SELECT user_id FROM notifications WHERE notification_type = :t "
                                    + "AND source_type = 'SHIFT_REQUEST' AND source_id = :sid")
                    .setParameter("t", TYPE).setParameter("sid", requestId).getResultList();
            return rows.stream().map(Number::longValue).toList();
        });
    }

    @SuppressWarnings("unchecked")
    private List<String> titles(Long requestId, Long recipient) {
        return transactionTemplate.execute(tx -> (List<String>) em.createNativeQuery(
                        "SELECT title FROM notifications WHERE notification_type = :t "
                                + "AND source_type = 'SHIFT_REQUEST' AND source_id = :sid AND user_id = :uid")
                .setParameter("t", TYPE).setParameter("sid", requestId).setParameter("uid", recipient)
                .getResultList());
    }

    private String column(String column, Long requestId, Long recipient) {
        return transactionTemplate.execute(tx -> (String) em.createNativeQuery(
                        "SELECT " + column + " FROM notifications WHERE notification_type = :t "
                                + "AND source_type = 'SHIFT_REQUEST' AND source_id = :sid AND user_id = :uid "
                                + "ORDER BY id DESC LIMIT 1")
                .setParameter("t", TYPE).setParameter("sid", requestId).setParameter("uid", recipient)
                .getSingleResult());
    }

    // ── 操作ヘルパー ──

    private Long adminInput(Long target) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("scheduleId", scheduleId);
        body.put("userId", target);
        body.put("slotDate", DAY.toString());
        body.put("preference", "PREFERRED");
        MvcResult result = mockMvc.perform(post("/api/v1/shifts/requests/admin-input")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(body)))
                .andExpect(status().isCreated())
                .andReturn();
        return ((Number) JsonPath.read(result.getResponse().getContentAsString(), "$.data.id")).longValue();
    }

    private Long insertSelfRequest(Long userId) {
        return transactionTemplate.execute(tx -> requestRepository.save(ShiftRequestEntity.builder()
                .scheduleId(scheduleId).userId(userId).slotDate(DAY)
                .preference(ShiftPreference.PREFERRED).build()).getId());
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    // ── フィクスチャ ──

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertUser(String email, String displayName) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, "
                                + "created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, '通知', 'テスト', :dn, 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, "
                                + "NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .setParameter("dn", displayName)
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }
}
