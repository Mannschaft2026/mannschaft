package com.mannschaft.app.incident;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.repository.IncidentRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.property.WorkType;
import com.mannschaft.app.property.entity.PropertyWorkPackageEntity;
import com.mannschaft.app.property.repository.PropertyWorkPackageRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 報告者が画面から CONFIRMED にしたとき、F09.13 の物件履歴パッケージの自動生成を伴っても API が成立することの検証。
 *
 * <p>リスナーは {@code REQUIRES_NEW} の別トランザクションで動くため、テスト全体を {@code @Transactional} にすると
 * 未コミットのインシデントが見えず、生成も競合も起きない。データをコミットしてから API を呼ぶ。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("インシデントの確認（CONFIRMED）と物件履歴パッケージの自動生成")
class IncidentConfirmPropertyPackageIT extends AbstractMySqlIntegrationTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private IncidentRepository incidentRepository;

    @Autowired
    private PropertyWorkPackageRepository packageRepository;

    @Autowired
    private PlatformTransactionManager txManager;

    @PersistenceContext
    private EntityManager em;

    private Long scopeId;
    private String scopeType;
    private Long reporterId;
    private Long incidentId;

    @AfterEach
    void cleanUp() {
        SecurityContextHolder.clearContext();
        new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            execute("DELETE FROM timeline_posts WHERE user_id = :id", reporterId);
            execute("DELETE FROM property_work_packages WHERE incident_id = :id", incidentId);
            execute("DELETE FROM incident_status_histories WHERE incident_id = :id", incidentId);
            execute("DELETE FROM incidents WHERE id = :id", incidentId);
            execute("DELETE FROM memberships WHERE user_id = :id", reporterId);
            execute("DELETE FROM " + ("TEAM".equals(scopeType) ? "teams" : "organizations") + " WHERE id = :id", scopeId);
            execute("DELETE FROM users WHERE id = :id", reporterId);
        });
    }

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("一般メンバーの報告者による CONFIRMED は 200 で保存され、パッケージが 1 件作られる")
    void 報告者の確認は成立しパッケージが作られる(String type) throws Exception {
        scopeType = type;
        new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            reporterId = insertUser("inc-confirm-" + System.nanoTime() + "@example.com");
            scopeId = "TEAM".equals(type) ? insertTeam() : insertOrganization();
            MembershipTestHelper.insertMembership(em, reporterId, ScopeType.valueOf(type), scopeId, RoleKind.MEMBER);
            incidentId = incidentRepository.save(IncidentEntity.builder()
                    .scopeType(type).scopeId(scopeId).title("水漏れ").description("洗面所で漏水")
                    .status("RESOLVED").priority("HIGH").reportedBy(reporterId).build()).getId();
        });

        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(reporterId.toString(), null, List.of()));
        mockMvc.perform(patch("/api/v1/incidents/{id}/status", incidentId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(
                                Map.of("status", "CONFIRMED", "comment", "直りました"))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("CONFIRMED"));

        new TransactionTemplate(txManager).executeWithoutResult(tx -> {
            assertThat(em.createNativeQuery("SELECT status FROM incidents WHERE id = :id")
                    .setParameter("id", incidentId).getSingleResult()).isEqualTo("CONFIRMED");
            assertThat(em.createNativeQuery("SELECT comment FROM incident_status_histories WHERE incident_id = :id")
                    .setParameter("id", incidentId).getSingleResult()).isEqualTo("直りました");
            PropertyWorkPackageEntity created =
                    packageRepository.findByIncidentIdAndDeletedAtIsNull(incidentId).orElseThrow();
            assertThat(created.getWorkType()).isEqualTo(WorkType.INCIDENT);
            assertThat(created.getScopeType()).isEqualTo(type);
            assertThat(created.getScopeId()).isEqualTo(scopeId);
        });
    }

    private void execute(String sql, Long id) {
        em.createNativeQuery(sql).setParameter("id", id).executeUpdate();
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
                                + "VALUES (:email, :emailLookup, 'INC確認', 'テスト', 'INC確認テスト', 'ACTIVE', "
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
                        + "created_at, updated_at) VALUES ('INC確認チーム', 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('inc-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())").executeUpdate();
        return lastInsertId();
    }

    private Long insertOrganization() {
        em.createNativeQuery(
                "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES ('INC確認組織', 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                        + "CONCAT('inc-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())").executeUpdate();
        return lastInsertId();
    }

    private Long lastInsertId() {
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }
}
