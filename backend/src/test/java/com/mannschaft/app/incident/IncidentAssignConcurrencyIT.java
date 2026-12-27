package com.mannschaft.app.incident;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.incident.entity.IncidentAssignmentEntity;
import com.mannschaft.app.incident.entity.IncidentEntity;
import com.mannschaft.app.incident.repository.IncidentAssignmentRepository;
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
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261225-2346: 同じ担当者の同時割当が 1 行にしかならないこと（実 MySQL・実コミット）。
 *
 * <p>複数のトランザクションを本当に並行させるため、テスト全体の自動 rollback は使わず、作った行だけを後始末する。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("incident 担当者の同時割当（CMP-261225-2346）")
class IncidentAssignConcurrencyIT extends AbstractMySqlIntegrationTest {

    private static final long SCOPE_ID = 912_251_443L;
    private static final long ADMIN_ID = 912_251_444L;
    private static final long MEMBER_ID = 912_251_445L;
    private static final int THREADS = 4;
    private static final int ROUNDS = 5;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private IncidentRepository incidentRepository;
    @Autowired private IncidentAssignmentRepository assignmentRepository;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext private EntityManager em;

    @BeforeEach
    void setUp() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            em.createNativeQuery("INSERT INTO teams (id, name, visibility, supporter_enabled, version, member_count, "
                            + "slug, created_at, updated_at) "
                            + "VALUES (:id, 'INC同時割当', 'PUBLIC', 1, 0, 0, 'inc-assign-race', NOW(), NOW())")
                    .setParameter("id", SCOPE_ID).executeUpdate();
            for (long userId : List.of(ADMIN_ID, MEMBER_ID)) {
                MembershipTestHelper.insertActiveUser(em, userId);
                MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, SCOPE_ID, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertUserRole(em, ADMIN_ID, "ADMIN", SCOPE_ID, null);
        });
    }

    @AfterEach
    void cleanUp() {
        new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            for (String sql : List.of(
                    "DELETE FROM incident_assignments WHERE incident_id IN "
                            + "(SELECT id FROM incidents WHERE scope_type = 'TEAM' AND scope_id = :id)",
                    "DELETE FROM incidents WHERE scope_type = 'TEAM' AND scope_id = :id",
                    "DELETE FROM user_roles WHERE team_id = :id",
                    "DELETE FROM memberships WHERE scope_type = 'TEAM' AND scope_id = :id",
                    "DELETE FROM teams WHERE id = :id")) {
                em.createNativeQuery(sql).setParameter("id", SCOPE_ID).executeUpdate();
            }
            em.createNativeQuery("DELETE FROM users WHERE id IN (:ids)")
                    .setParameter("ids", List.of(ADMIN_ID, MEMBER_ID)).executeUpdate();
        });
    }

    @Test
    @DisplayName("同じ利用者を同時に割り当てると、成功は 1 回だけで残りは 409、行は 1 行")
    void 同時割当でも1行() throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(THREADS);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                Long incidentId = incidentRepository.save(IncidentEntity.builder()
                        .scopeType("TEAM").scopeId(SCOPE_ID).title("同時割当").status("REPORTED").priority("MEDIUM")
                        .isSlaBreached(false).reportedBy(MEMBER_ID).build()).getId();
                CyclicBarrier barrier = new CyclicBarrier(THREADS);
                List<Future<Integer>> futures = new ArrayList<>();
                for (int i = 0; i < THREADS; i++) {
                    futures.add(executor.submit(() -> {
                        barrier.await(30, TimeUnit.SECONDS);
                        return assign(incidentId);
                    }));
                }
                List<Integer> statuses = new ArrayList<>();
                for (Future<Integer> future : futures) {
                    statuses.add(future.get(60, TimeUnit.SECONDS));
                }

                assertThat(statuses).containsExactlyInAnyOrder(200, 409, 409, 409);
                assertThat(assignmentRepository.findByIncidentId(incidentId))
                        .extracting(IncidentAssignmentEntity::getUserId).containsExactly(MEMBER_ID);
            }
        } finally {
            executor.shutdownNow();
        }
    }

    private int assign(Long incidentId) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(String.valueOf(ADMIN_ID), null, List.of()));
        try {
            return mockMvc.perform(post("/api/v1/incidents/{id}/assign", incidentId)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(
                                    Map.of("assigneeId", MEMBER_ID, "assigneeType", "USER"))))
                    .andReturn().getResponse().getStatus();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }
}
