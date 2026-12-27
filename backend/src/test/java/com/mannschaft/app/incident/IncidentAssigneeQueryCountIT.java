package com.mannschaft.app.incident;

import com.mannschaft.app.incident.service.IncidentAssigneeFacade;
import com.mannschaft.app.incident.service.IncidentService;
import com.mannschaft.app.incident.service.IncidentService.IncidentAssigneeResponse;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261225-2346: 担当者候補と応答の {@code assignees} の SQL 本数が、人数に比例しないこと（N+1 なし）の試練。
 *
 * <p>数え方は {@code TeamSearchN1IT} と同じ。Statistics は SessionFactory 全体で共有されるため {@link Isolated}。</p>
 */
@Isolated
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("インシデントの担当者の表示名は一括で引く（CMP-261225-2346）")
class IncidentAssigneeQueryCountIT extends AbstractMySqlIntegrationTest {

    private static final int SMALL = 2;
    private static final int LARGE = 12;

    @Autowired private IncidentAssigneeFacade facade;
    @Autowired private IncidentService incidentService;
    @PersistenceContext private EntityManager em;

    private record Fixture(Long incidentId, List<Long> userIds) {
        Long adminId() {
            return userIds.getFirst();
        }
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("担当者候補: 2人でも12人でも SQL 本数が同じ")
    void 候補の照会本数は人数に依存しない(ScopeType type) {
        Fixture small = fixture(type, SMALL);
        Fixture large = fixture(type, LARGE);

        long smallSql = countSql(small, () -> facade.listCandidates(small.incidentId(), small.adminId()));
        long largeSql = countSql(large, () -> facade.listCandidates(large.incidentId(), large.adminId()));

        assertThat(largeSql).as("候補 %d 人でも %d 人と同じ SQL 本数", LARGE, SMALL).isEqualTo(smallSql).isPositive();
    }

    @ParameterizedTest
    @EnumSource(ScopeType.class)
    @DisplayName("応答の assignees: 担当者が2人でも12人でも SQL 本数が同じ")
    void 担当者の照会本数は人数に依存しない(ScopeType type) {
        Fixture small = fixture(type, SMALL);
        Fixture large = fixture(type, LARGE);
        assignAll(small);
        assignAll(large);

        long smallSql = countSql(small, () -> detailAssignees(small));
        long largeSql = countSql(large, () -> detailAssignees(large));

        assertThat(largeSql).as("担当者 %d 人でも %d 人と同じ SQL 本数", LARGE, SMALL).isEqualTo(smallSql).isPositive();
    }

    // ───────── 補助 ─────────

    private List<IncidentAssigneeResponse> detailAssignees(Fixture f) {
        return facade.withAssignees(incidentService.getIncident(f.incidentId(), f.adminId()), f.adminId()).assignees();
    }

    private long countSql(Fixture f, Supplier<List<IncidentAssigneeResponse>> action) {
        em.flush();
        em.clear();
        Statistics statistics = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean originallyEnabled = statistics.isStatisticsEnabled();
        try {
            statistics.setStatisticsEnabled(true);
            statistics.clear();
            List<IncidentAssigneeResponse> people = action.get();
            long count = statistics.getPrepareStatementCount();
            assertThat(people).extracting(IncidentAssigneeResponse::userId).containsExactlyElementsOf(f.userIds());
            assertThat(people).extracting(IncidentAssigneeResponse::displayName).containsOnly("担当 太郎");
            return count;
        } finally {
            statistics.setStatisticsEnabled(originallyEnabled);
            em.clear();
        }
    }

    /** 管理者1人を含む memberCount 人が在籍するスコープと、そのインシデント。 */
    private Fixture fixture(ScopeType type, int memberCount) {
        Long scopeId = insertScope(type);
        List<Long> userIds = new ArrayList<>();
        for (int i = 0; i < memberCount; i++) {
            Long userId = insertUser();
            MembershipTestHelper.insertMembership(em, userId, type, scopeId, RoleKind.MEMBER);
            userIds.add(userId);
        }
        MembershipTestHelper.insertUserRole(em, userIds.getFirst(), "ADMIN",
                type == ScopeType.TEAM ? scopeId : null, type == ScopeType.ORGANIZATION ? scopeId : null);
        em.createNativeQuery("INSERT INTO incidents (scope_type, scope_id, title, status, priority, is_sla_breached, "
                        + "reported_by, version, created_at, updated_at) "
                        + "VALUES (:type, :scopeId, '照会本数', 'REPORTED', 'MEDIUM', 0, :by, 0, NOW(), NOW())")
                .setParameter("type", type.name()).setParameter("scopeId", scopeId)
                .setParameter("by", userIds.getFirst()).executeUpdate();
        return new Fixture(lastInsertId(), userIds);
    }

    private void assignAll(Fixture f) {
        for (Long userId : f.userIds()) {
            em.createNativeQuery("INSERT INTO incident_assignments (incident_id, assignee_type, user_id, created_at) "
                            + "VALUES (:incidentId, 'USER', :userId, NOW())")
                    .setParameter("incidentId", f.incidentId()).setParameter("userId", userId).executeUpdate();
        }
    }

    private Long insertScope(ScopeType type) {
        boolean team = type == ScopeType.TEAM;
        em.createNativeQuery("INSERT INTO " + (team ? "teams" : "organizations")
                        + " (name, visibility, supporter_enabled, version, slug, "
                        + (team ? "member_count, " : "org_type, hierarchy_visibility, ") + "created_at, updated_at) "
                        + "VALUES ('INC照会', 'PUBLIC', 1, 0, CONCAT('inq-', LEFT(REPLACE(UUID(),'-',''),12)), "
                        + (team ? "0, " : "'OTHER', 'NONE', ") + "NOW(), NOW())")
                .executeUpdate();
        return lastInsertId();
    }

    private Long insertUser() {
        String email = "inc-query-" + UUID.randomUUID() + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, "
                        + "status, is_searchable, handle_searchable, contact_approval_required, online_visibility, "
                        + "dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, "
                        + "follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :lookup, '担当', '太郎', 'ニックネーム', 'ACTIVE', 1, 1, 1, 'NOBODY', "
                        + "'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("lookup", emailColumns.lookup())
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long lastInsertId() {
        return ((Number) em.createNativeQuery("SELECT LAST_INSERT_ID()").getSingleResult()).longValue();
    }
}
