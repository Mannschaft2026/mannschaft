package com.mannschaft.app.chart.service;

import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.chart.dto.ChartStaffCandidateResponse;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * CMP-261207-0105: カルテの担当者候補 API の SQL 件数が候補者数に比例しない（N+1 にならない）ことを、実認可と実 MySQL で確かめる。
 *
 * <p>候補者 1 人のチームと 21 人のチーム（加えて候補にならない MEMBER・SUPPORTER・凍結中の ADMIN を混ぜる）で
 * {@link ChartStaffCandidateFacade#listStaffCandidates} の SQL 総数を数え、同じであることを要求する。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0105 担当者候補 API の SQL 件数（N+1 なし）")
class ChartStaffCandidateN1IT extends AbstractMySqlIntegrationTest {

    @Autowired private ChartStaffCandidateFacade facade;
    @Autowired private UserRepository users;
    @Autowired private TeamRepository teams;
    @PersistenceContext private EntityManager em;

    private Long user(String label, UserEntity.UserStatus status) {
        return users.save(UserEntity.builder().email("chart-staff-n1-" + UUID.randomUUID() + "@example.com")
                .lastName(label).firstName("試験").displayName(label).isSearchable(false)
                .status(status).locale("ja").timezone("Asia/Tokyo").build()).getId();
    }

    private Long team() {
        return teams.save(TeamEntity.builder().slug("chstn1-" + UUID.randomUUID().toString().substring(0, 8))
                .name("担当者候補試験チーム").visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true)
                .build()).getId();
    }

    private Long staff(Long teamId, String role, UserEntity.UserStatus status) {
        Long id = user(role, status);
        MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, id, role, teamId, null);
        return id;
    }

    private record Measured(List<ChartStaffCandidateResponse> candidates, int totalSql) { }

    private Measured measure(Long teamId, Long actorId) {
        em.flush();
        em.clear();
        try (var capture = SqlIntentCounter.captureCurrentThread()) {
            List<ChartStaffCandidateResponse> result = facade.listStaffCandidates(teamId, actorId);
            return new Measured(result, capture.totalCount());
        }
    }

    @Test
    @DisplayName("候補者 1 人と 21 人（非候補を混ぜる）で、担当者候補 API の SQL 総数が同じ")
    void sqlCountDoesNotGrowWithCandidates() {
        Long smallTeam = team();
        Long smallActor = staff(smallTeam, "ADMIN", UserEntity.UserStatus.ACTIVE);

        Long largeTeam = team();
        Long largeActor = staff(largeTeam, "ADMIN", UserEntity.UserStatus.ACTIVE);
        List<Long> expected = new ArrayList<>(List.of(largeActor));
        for (int i = 0; i < 20; i++) {
            expected.add(staff(largeTeam, i % 2 == 0 ? "ADMIN" : "DEPUTY_ADMIN", UserEntity.UserStatus.ACTIVE));
        }
        for (int i = 0; i < 5; i++) {
            Long member = user("MEMBER" + i, UserEntity.UserStatus.ACTIVE);
            MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, largeTeam, RoleKind.MEMBER);
            Long supporter = user("SUPPORTER" + i, UserEntity.UserStatus.ACTIVE);
            MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, largeTeam, RoleKind.SUPPORTER);
            staff(largeTeam, "ADMIN", UserEntity.UserStatus.FROZEN);
        }

        // 共通認可の初期化等を測定外にする
        facade.listStaffCandidates(smallTeam, smallActor);
        Measured small = measure(smallTeam, smallActor);
        Measured large = measure(largeTeam, largeActor);

        assertThat(small.candidates()).extracting(ChartStaffCandidateResponse::getUserId).containsExactly(smallActor);
        assertThat(large.candidates()).extracting(ChartStaffCandidateResponse::getUserId)
                .containsExactlyElementsOf(expected.stream().sorted().toList());
        assertThat(small.totalSql()).as("SQL計測が有効").isPositive();
        System.out.printf("担当者候補 SQL: 1人=%d 21人=%d%n", small.totalSql(), large.totalSql());
        assertThat(large.totalSql()).as("候補者数に比例して SQL が増えない").isEqualTo(small.totalSql());
    }
}
