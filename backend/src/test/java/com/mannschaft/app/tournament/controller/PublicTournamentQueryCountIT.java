package com.mannschaft.app.tournament.controller;

import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.tournament.FixtureResult;
import com.mannschaft.app.tournament.FixtureStatus;
import com.mannschaft.app.tournament.TournamentFormat;
import com.mannschaft.app.tournament.TournamentStatus;
import com.mannschaft.app.tournament.TournamentVisibility;
import com.mannschaft.app.tournament.entity.TournamentDivisionEntity;
import com.mannschaft.app.tournament.entity.TournamentEntity;
import com.mannschaft.app.tournament.entity.TournamentFixtureEntity;
import com.mannschaft.app.tournament.entity.TournamentMatchdayEntity;
import com.mannschaft.app.tournament.entity.TournamentParticipantEntity;
import com.mannschaft.app.tournament.entity.TournamentStandingEntity;
import com.mannschaft.app.tournament.repository.TournamentDivisionRepository;
import com.mannschaft.app.tournament.repository.TournamentFixtureRepository;
import com.mannschaft.app.tournament.repository.TournamentMatchdayRepository;
import com.mannschaft.app.tournament.repository.TournamentParticipantRepository;
import com.mannschaft.app.tournament.repository.TournamentRepository;
import com.mannschaft.app.tournament.repository.TournamentStandingRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261216-1827 PR-1 試練 AC-12: 公開大会の順位表・マトリクス・ブラケット・参加チーム・節の発行 SQL 数が、
 * 件数（参加チーム 2 と 20、節 1 と 10）で変わらないこと。
 *
 * <p>測り方: 同じ組織に小さい大会（参加 2・節 1・試合 1）と大きい大会（参加 20・節 10・試合 10）を作り、
 * 経路ごとに 1 度呼んで温め（機能フラグ等のキャッシュ）、永続化コンテキストを空にしてから
 * Hibernate {@link Statistics#getPrepareStatementCount()} を測る。行ごとの findById（N+1）があると
 * 大きい大会の方が多くなる。Statistics は SessionFactory 全体で共有するため {@link Isolated}。</p>
 */
@Isolated
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1827 AC-12 公開大会 API の SQL 数は件数で変わらない")
class PublicTournamentQueryCountIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private TournamentRepository tournamentRepository;
    @Autowired private TournamentDivisionRepository divisionRepository;
    @Autowired private TournamentParticipantRepository participantRepository;
    @Autowired private TournamentStandingRepository standingRepository;
    @Autowired private TournamentMatchdayRepository matchdayRepository;
    @Autowired private TournamentFixtureRepository fixtureRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @PersistenceContext private EntityManager em;

    private String nonce;
    private Long orgId;
    private long creator;
    private Long small;
    private Long smallDiv;
    private Long large;
    private Long largeDiv;

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_EXTENDED_SCOPE_ENABLED");
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                FeatureFlagTestSupport.clearFlagCaches(cacheManager);
            }
        });
        SecurityContextHolder.clearContext();
        nonce = Long.toUnsignedString(System.nanoTime(), Character.MAX_RADIX);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "SQL数組織" + nonce, "ptq-org-" + nonce);
        creator = 9_594_000_000L + (System.nanoTime() % 1_000_000L);
        MembershipTestHelper.insertActiveUser(em, creator);

        small = saveTournament("小さい大会" + nonce);
        smallDiv = saveDivision(small);
        build(smallDiv, 2, 1);
        large = saveTournament("大きい大会" + nonce);
        largeDiv = saveDivision(large);
        build(largeDiv, 20, 10);
        em.flush();
        em.clear();
    }

    @Test
    @DisplayName("AC-12: 順位表・マトリクス・ブラケット・参加チーム・節（公開・埋め込み）の SQL 数は参加 2/20・節 1/10 で同じ")
    void AC12_SQL数は件数で変わらない() throws Exception {
        Map<String, String[]> paths = new LinkedHashMap<>();
        paths.put("standings", pair("/divisions/%d/standings"));
        paths.put("matrix", pair("/divisions/%d/matrix"));
        paths.put("participants", pair("/divisions/%d/participants"));
        paths.put("matchdays", pair("/divisions/%d/matchdays"));
        paths.put("bracket", new String[]{base() + "/" + small + "/bracket", base() + "/" + large + "/bracket"});
        paths.put("embed-standings", new String[]{
                embed(small) + "/standings/" + smallDiv, embed(large) + "/standings/" + largeDiv});
        paths.put("embed-bracket", new String[]{embed(small) + "/bracket", embed(large) + "/bracket"});

        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, String[]> entry : paths.entrySet()) {
            long smallCount = measure(entry.getValue()[0]);
            long largeCount = measure(entry.getValue()[1]);
            System.out.printf("AC-12 実測 path=%s small=%d large=%d%n", entry.getKey(), smallCount, largeCount);
            if (smallCount != largeCount) {
                problems.add(entry.getKey() + ": 参加 2 で " + smallCount + " 本、参加 20 で " + largeCount + " 本");
            }
        }
        assertThat(problems).isEmpty();
    }

    private String[] pair(String tailFormat) {
        return new String[]{
                base() + "/" + small + String.format(tailFormat, smallDiv),
                base() + "/" + large + String.format(tailFormat, largeDiv)};
    }

    /** 1 度温めてから、永続化コンテキストを空にして 1 回分の SQL 数を測る。 */
    private long measure(String path) throws Exception {
        int warm = mockMvc.perform(get(path)).andReturn().getResponse().getStatus();
        assertThat(warm).as("%s は 200", path).isEqualTo(200);
        em.clear();
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean originallyEnabled = stats.isStatisticsEnabled();
        try {
            stats.setStatisticsEnabled(true);
            stats.clear();
            mockMvc.perform(get(path)).andReturn();
            return stats.getPrepareStatementCount();
        } finally {
            stats.setStatisticsEnabled(originallyEnabled);
            em.clear();
        }
    }

    /** 参加 n チーム（主催組織に加盟）・順位 n 行・節 m 個（各 1 試合）を作る。 */
    private void build(Long divisionId, int participants, int matchdays) {
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < participants; i++) {
            String slug = "ptq-" + divisionId + "-" + i + "-" + nonce;
            Long team = TeamOrgFixtureHelper.insertTeam(em, "SQL数チーム" + i + nonce, slug);
            TeamOrgFixtureHelper.insertTeamOrgMembership(em, team, orgId, "ACTIVE", LocalDateTime.now().minusDays(1));
            Long p = participantRepository.save(TournamentParticipantEntity.builder()
                    .divisionId(divisionId).teamId(team).seed(i + 1).build()).getId();
            standingRepository.save(TournamentStandingEntity.builder().divisionId(divisionId).participantId(p)
                    .rank(i + 1).build());
            ids.add(p);
        }
        for (int m = 0; m < matchdays; m++) {
            Long md = matchdayRepository.save(TournamentMatchdayEntity.builder().divisionId(divisionId)
                    .name("第" + (m + 1) + "節").matchdayNumber(m + 1).build()).getId();
            fixtureRepository.save(TournamentFixtureEntity.builder().matchdayId(md)
                    .homeParticipantId(ids.get((2 * m) % participants))
                    .awayParticipantId(ids.get((2 * m + 1) % participants))
                    .matchNumber(m + 1).homeScore(1).awayScore(0).result(FixtureResult.HOME_WIN)
                    .status(FixtureStatus.COMPLETED).build());
        }
    }

    private String base() {
        return "/api/v1/public/organizations/" + orgId + "/tournaments";
    }

    private String embed(Long t) {
        return "/api/v1/embed/organizations/" + orgId + "/tournaments/" + t;
    }

    private Long saveTournament(String name) {
        return tournamentRepository.save(TournamentEntity.builder()
                .organizationId(orgId).name(name).format(TournamentFormat.LEAGUE)
                .visibility(TournamentVisibility.PUBLIC).status(TournamentStatus.IN_PROGRESS)
                .createdBy(creator).build()).getId();
    }

    private Long saveDivision(Long tournamentId) {
        return divisionRepository.save(TournamentDivisionEntity.builder()
                .tournamentId(tournamentId).name("部門").build()).getId();
    }
}
