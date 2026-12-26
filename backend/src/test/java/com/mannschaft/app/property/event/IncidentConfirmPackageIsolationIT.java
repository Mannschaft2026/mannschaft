package com.mannschaft.app.property.event;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.event.IncidentStatusChangedEvent;
import com.mannschaft.app.incident.repository.IncidentRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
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
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * F07.6 の CONFIRMED への変更と、F09.13 の物件履歴パッケージ自動生成の分離の検証。
 *
 * <p>生成はコミット後の別トランザクションで動くため、クラスに {@code @Transactional} を付けず、
 * データをコミットしてから API を呼ぶ。</p>
 *
 * <p>実行者は報告者と管理者を兼ねさせる（CONFIRMED にできる役割の規則が変わっても成り立たせるため）。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("インシデントの CONFIRMED と物件履歴パッケージ自動生成の分離")
class IncidentConfirmPackageIsolationIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private IncidentRepository incidentRepository;

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    @Autowired
    private PlatformTransactionManager txManager;

    @PersistenceContext
    private EntityManager em;

    private TransactionTemplate tx;
    private Long userId;
    private Long teamId;
    private Long incidentId;

    @BeforeEach
    void setUp() {
        tx = new TransactionTemplate(txManager);
        tx.executeWithoutResult(s -> {
            em.createNativeQuery("INSERT INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                    + "SELECT 'ADMIN', '管理者', 2, 1, NOW(), NOW() FROM DUAL "
                    + "WHERE NOT EXISTS (SELECT 1 FROM roles WHERE name = 'ADMIN')").executeUpdate();
            userId = insertUser("inc-iso-" + System.nanoTime() + "@example.com");
            teamId = insertTeam();
            MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, userId, "ADMIN", teamId, null);
        });
    }

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        tx.executeWithoutResult(s -> {
            delete("DELETE FROM timeline_posts WHERE user_id = :id", userId);
            delete("DELETE FROM audit_logs WHERE team_id = :id", teamId);
            delete("DELETE FROM property_work_packages WHERE scope_id = :id AND scope_type = 'TEAM'", teamId);
            delete("DELETE FROM incident_status_histories WHERE incident_id = :id", incidentId);
            delete("DELETE FROM incidents WHERE id = :id", incidentId);
            delete("DELETE FROM user_roles WHERE user_id = :id", userId);
            delete("DELETE FROM memberships WHERE user_id = :id", userId);
            delete("DELETE FROM teams WHERE id = :id", teamId);
            delete("DELETE FROM users WHERE id = :id", userId);
        });
    }

    @Test
    @DisplayName("196字＋& のタイトル（エスケープ後 201字）でも確定は成立し、パッケージが 1 件できる")
    void エスケープで上限を1字超えるタイトル() throws Exception {
        insertIncident("あ".repeat(196) + "&", "洗面所で漏水");

        confirm();

        assertConfirmedWithHistory();
        assertThat(packageTitles()).singleElement().satisfies(title -> {
            assertThat(title.codePointCount(0, title.length())).isLessThanOrEqualTo(200);
            assertThat(title).startsWith("あ".repeat(196)).endsWith("…");
        });
        assertThat(count("SELECT COUNT(*) FROM timeline_posts WHERE user_id = :id", userId)).isEqualTo(1);
    }

    @Test
    @DisplayName("& だけ 51字のタイトルでも確定は成立し、実体参照の途中で切れないパッケージが 1 件できる")
    void アンパサンドだけのタイトル() throws Exception {
        insertIncident("&".repeat(51), "洗面所で漏水");

        confirm();

        assertConfirmedWithHistory();
        assertThat(packageTitles()).singleElement().satisfies(title ->
                assertThat(title).matches("(&amp;)+…").hasSizeLessThanOrEqualTo(200));
    }

    @Test
    @DisplayName("65,535 バイトちょうどの & 入りの説明でも確定は成立し、パッケージが 1 件できる")
    void エスケープでTEXTの上限を超える説明() throws Exception {
        String description = "あ".repeat(21_844) + "&&&";
        assertThat(description.getBytes(StandardCharsets.UTF_8)).hasSize(65_535);
        insertIncident("水漏れ", description);

        confirm();

        assertConfirmedWithHistory();
        List<?> narratives = tx.execute(s -> em.createNativeQuery(
                        "SELECT incident_narrative FROM property_work_packages WHERE incident_id = :id")
                .setParameter("id", incidentId).getResultList());
        assertThat(narratives).singleElement().satisfies(n -> {
            assertThat(((String) n).getBytes(StandardCharsets.UTF_8).length).isBetween(65_000, 65_535);
            assertThat((String) n).endsWith("…");
        });
    }

    @Test
    @DisplayName("同じ incidentId のパッケージが 2 件あっても確定は成立し、3 件目は作らない")
    void 既存パッケージが複数() throws Exception {
        insertIncident("水漏れ", "洗面所で漏水");
        tx.executeWithoutResult(s -> {
            insertExistingPackage("手動1");
            insertExistingPackage("手動2");
        });

        confirm();

        assertConfirmedWithHistory();
        assertThat(packageTitles()).containsExactlyInAnyOrder("手動1", "手動2");
        assertThat(count("SELECT COUNT(*) FROM audit_logs WHERE team_id = :id "
                + "AND event_type = 'PROPERTY_HISTORY_AUTO_CREATE_FAILED'", teamId)).isZero();
    }

    @Test
    @DisplayName("パッケージ作成が DB で失敗しても発行元はコミットされ、失敗が監査ログに残る")
    void 作成の失敗は発行元へ伝わらず監査ログに残る() {
        insertIncident("水漏れ", "洗面所で漏水");

        // 実行者 null は created_by の NOT NULL 違反になり、生成側のトランザクションが実際に失敗する
        assertThatCode(() -> tx.executeWithoutResult(s -> {
            incidentRepository.findById(incidentId).orElseThrow().changeStatus("CONFIRMED");
            eventPublisher.publishEvent(new IncidentStatusChangedEvent(
                    incidentId, "TEAM", teamId, "RESOLVED", "CONFIRMED", null));
        })).doesNotThrowAnyException();

        assertThat(incidentStatus()).isEqualTo("CONFIRMED");
        assertThat(packageTitles()).isEmpty();
        // 監査ログは別スレッドで書かれる
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            List<?> metadata = tx.execute(s -> em.createNativeQuery(
                            "SELECT CAST(metadata AS CHAR) FROM audit_logs WHERE team_id = :id "
                                    + "AND event_type = 'PROPERTY_HISTORY_AUTO_CREATE_FAILED'")
                    .setParameter("id", teamId).getResultList());
            assertThat(metadata).singleElement().satisfies(m ->
                    assertThat((String) m).contains("incident_id").contains(incidentId.toString()));
        });
    }

    @Test
    @DisplayName("発行元がロールバックしたときはパッケージを作らない")
    void 発行元のロールバックでは作らない() {
        insertIncident("水漏れ", "洗面所で漏水");

        tx.executeWithoutResult(s -> {
            eventPublisher.publishEvent(new IncidentStatusChangedEvent(
                    incidentId, "TEAM", teamId, "RESOLVED", "CONFIRMED", userId));
            s.setRollbackOnly();
        });

        assertThat(packageTitles()).isEmpty();
    }

    private void confirm() throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
        mockMvc.perform(patch("/api/v1/incidents/{id}/status", incidentId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("status", "CONFIRMED"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CONFIRMED"));
    }

    private void assertConfirmedWithHistory() {
        assertThat(incidentStatus()).isEqualTo("CONFIRMED");
        assertThat(count("SELECT COUNT(*) FROM incident_status_histories WHERE incident_id = :id "
                + "AND from_status = 'RESOLVED' AND to_status = 'CONFIRMED'", incidentId)).isEqualTo(1);
    }

    private Object incidentStatus() {
        return tx.execute(s -> em.createNativeQuery("SELECT status FROM incidents WHERE id = :id")
                .setParameter("id", incidentId).getSingleResult());
    }

    private List<String> packageTitles() {
        List<?> titles = tx.execute(s -> em.createNativeQuery(
                        "SELECT title FROM property_work_packages WHERE incident_id = :id")
                .setParameter("id", incidentId).getResultList());
        return titles.stream().map(String.class::cast).toList();
    }

    private long count(String sql, Long id) {
        return tx.execute(s -> ((Number) em.createNativeQuery(sql).setParameter("id", id).getSingleResult())
                .longValue());
    }

    private void delete(String sql, Long id) {
        em.createNativeQuery(sql).setParameter("id", id).executeUpdate();
    }

    private void insertIncident(String title, String description) {
        incidentId = tx.execute(s -> incidentRepository.save(IncidentEntity.builder()
                .scopeType("TEAM").scopeId(teamId).title(title).description(description)
                .status("RESOLVED").priority("HIGH").reportedBy(userId).build()).getId());
    }

    private void insertExistingPackage(String title) {
        em.createNativeQuery("INSERT INTO property_work_packages (scope_type, scope_id, work_type, title, "
                        + "incident_id, currency, is_disclosable, visibility, status, attachment_count, comment_count, "
                        + "created_by, version, created_at, updated_at) VALUES ('TEAM', :scopeId, 'INCIDENT', :title, "
                        + ":incidentId, 'JPY', 1, 'ADMINS_ONLY', 'PLANNED', 0, 0, :userId, 0, NOW(), NOW())")
                .setParameter("scopeId", teamId).setParameter("title", title)
                .setParameter("incidentId", incidentId).setParameter("userId", userId).executeUpdate();
    }

    private Long insertUser(String email) {
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, 'INC分離', 'テスト', 'INC分離テスト', 'ACTIVE', "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', "
                                + "1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam() {
        em.createNativeQuery(
                "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES ('INC分離チーム', 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('inc-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())").executeUpdate();
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }
}
