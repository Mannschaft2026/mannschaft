package com.mannschaft.app.gamification;

import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.gamification.entity.BadgeEntity;
import com.mannschaft.app.gamification.entity.RankingSnapshotEntity;
import com.mannschaft.app.gamification.entity.UserBadgeEntity;
import com.mannschaft.app.gamification.repository.BadgeRepository;
import com.mannschaft.app.gamification.repository.RankingSnapshotRepository;
import com.mannschaft.app.gamification.repository.UserBadgeRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.TeamScopeFixture;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * F04.7 ポイント画面の契約（実 Security・実 MySQL）: 獲得バッジ数 {@code badgeCount}・獲得日 {@code earnedOn}・
 * ランキングの実名。
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("F04.7 ポイント画面の契約（獲得バッジ数・獲得日・ランキングの実名）")
class GamificationTeamScreenContractIT extends AbstractMySqlIntegrationTest {

    private static final String BASE = "/api/v1/teams/{teamId}/gamification";
    private static final String PERIOD = "2026-W10";

    @Autowired private MockMvc mockMvc;
    @Autowired private BadgeRepository badgeRepository;
    @Autowired private UserBadgeRepository userBadgeRepository;
    @Autowired private RankingSnapshotRepository rankingRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @PersistenceContext private EntityManager em;

    private TeamScopeFixture fx;

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, "FEATURE_GAMIFICATION_ENABLED");
        fx = new TeamScopeFixture(em, null);
    }

    @AfterEach
    void clearFlagCaches() {
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    @Test
    @DisplayName("badgeCount は badges/me の件数と一致する（繰り返し獲得は 1 種類・他チームと他人と削除済みは数えない・無効化は数える）")
    void badgeCount_matchesMyBadges() throws Exception {
        assertCounts(fx.member, 0);

        BadgeEntity repeatable = badge(fx.teamA, "皆勤", true);
        award(repeatable, fx.member, LocalDate.of(2026, 3, 1));
        award(repeatable, fx.member, LocalDate.of(2026, 5, 9));
        award(repeatable, fx.member, LocalDate.of(2026, 4, 2));
        BadgeEntity inactive = badge(fx.teamA, "旧バッジ", false);
        award(inactive, fx.member, LocalDate.of(2026, 1, 1));
        BadgeEntity deleted = badge(fx.teamA, "削除済み", true);
        award(deleted, fx.member, LocalDate.of(2026, 1, 2));
        deleted.softDelete();
        badgeRepository.saveAndFlush(deleted);
        award(badge(fx.teamB, "他チーム", true), fx.member, LocalDate.of(2026, 1, 3));
        award(badge(fx.teamA, "他人だけ", true), fx.otherMember, LocalDate.of(2026, 1, 4));
        em.flush();
        em.clear();

        assertCounts(fx.member, 2);
        assertCounts(fx.otherMember, 1);
        assertCounts(fx.admin, 0);
        assertCounts(fx.supporter, 0);
        assertCounts(fx.systemAdminMember, 0);
    }

    @Test
    @DisplayName("badges/me: 既存の項目は平たいまま、earnedOn（繰り返し獲得は最新日）が付く。ほかのバッジ API には付かない")
    void myBadges_earnedOn() throws Exception {
        BadgeEntity repeatable = badge(fx.teamA, "皆勤", true);
        award(repeatable, fx.member, LocalDate.of(2026, 3, 1));
        award(repeatable, fx.member, LocalDate.of(2026, 5, 9));
        award(repeatable, fx.member, LocalDate.of(2026, 4, 2));

        Map<String, Object> mine = JsonPath.read(call(fx.member, "/badges/me", 200), "$.data[0]");
        assertThat(mine).containsEntry("earnedOn", "2026-05-09").containsEntry("name", "皆勤")
                .containsEntry("id", repeatable.getId().intValue()).containsEntry("iconEmoji", "🏅")
                .containsEntry("badgeType", "SPECIAL").containsEntry("isRepeatable", true)
                .containsKeys("conditionType", "conditionValue", "conditionPeriod", "iconKey", "isSystem", "isActive",
                        "version");
        Map<String, Object> others = JsonPath.read(call(fx.admin, "/badges/users/" + fx.member, 200), "$.data[0]");
        assertThat(others).containsEntry("name", "皆勤").doesNotContainKey("earnedOn");
        Map<String, Object> listed = JsonPath.read(call(fx.admin, "/badges", 200), "$.data[0]");
        assertThat(listed).doesNotContainKey("earnedOn");
        assertThat(mine.keySet()).containsAll(others.keySet()).hasSize(others.size() + 1);
    }

    @Test
    @DisplayName("ランキング: displayName は実名（userId の文字列でない）で、利用者の照会は人数に比例しない")
    void ranking_realNames() throws Exception {
        snapshot(fx.otherMember, 1, 50);
        int one = userSelects();
        snapshot(fx.member, 2, 40);
        snapshot(fx.admin, 3, 30);
        String body = call(fx.member, "/rankings?periodType=WEEKLY&periodLabel=" + PERIOD, 200);
        assertThat((List<String>) JsonPath.read(body, "$.data[*].displayName"))
                .containsExactly("佐藤 花子", "山田 太郎", "管理 一郎");
        assertThat((List<Integer>) JsonPath.read(body, "$.data[*].rankPosition")).containsExactly(1, 2, 3);
        assertThat((List<Integer>) JsonPath.read(body, "$.data[*].totalPoints")).containsExactly(50, 40, 30);
        assertThat(userSelects()).isEqualTo(one);
    }

    @Test
    @DisplayName("他チームの ADMIN・無所属の SYSTEM_ADMIN は 403 COMMON_002")
    void outsiders_areForbidden() throws Exception {
        for (Long actor : List.of(fx.teamBAdmin, fx.systemAdmin)) {
            for (String path : List.of("/points/me", "/badges/me", "/rankings")) {
                assertThat((String) JsonPath.read(call(actor, path, 403), "$.error.code")).isEqualTo("COMMON_002");
            }
        }
    }

    private void assertCounts(Long actor, int expected) throws Exception {
        Map<String, Object> summary = JsonPath.read(call(actor, "/points/me", 200), "$.data");
        List<Object> badges = JsonPath.read(call(actor, "/badges/me", 200), "$.data");
        assertThat(badges).hasSize(expected);
        assertThat(summary).containsEntry("badgeCount", expected)
                .containsKeys("totalPoints", "weeklyPoints", "monthlyPoints", "yearlyPoints");
    }

    private int userSelects() throws Exception {
        em.flush();
        em.clear();
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            call(fx.member, "/rankings?periodType=WEEKLY&periodLabel=" + PERIOD, 200);
            return (int) capture.capturedSqls().stream()
                    .filter(sql -> sql.toLowerCase().contains("from users ")).count();
        }
    }

    private BadgeEntity badge(Long teamId, String name, boolean active) {
        return badgeRepository.saveAndFlush(BadgeEntity.builder().scopeType("TEAM").scopeId(teamId).name(name)
                .badgeType(BadgeType.SPECIAL).conditionType(BadgeConditionType.MANUAL).iconEmoji("🏅")
                .isRepeatable(true).isActive(active).build());
    }

    private void award(BadgeEntity badge, Long userId, LocalDate earnedOn) {
        userBadgeRepository.saveAndFlush(UserBadgeEntity.builder().badgeId(badge.getId()).userId(userId)
                .earnedOn(earnedOn).periodLabel(earnedOn.toString()).awardedBy(AwardedBy.ADMIN).build());
    }

    private void snapshot(Long userId, int rank, int points) {
        rankingRepository.saveAndFlush(RankingSnapshotEntity.builder().scopeType("TEAM").scopeId(fx.teamA)
                .periodType(PeriodType.WEEKLY).periodLabel(PERIOD).userId(userId).totalPoints(points)
                .rankPosition(rank).build());
    }

    private String call(Long actor, String path, int expectedStatus) throws Exception {
        var response = mockMvc.perform(get(BASE + path, fx.teamA).with(user(actor.toString()))).andReturn().getResponse();
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(path + " " + body).isEqualTo(expectedStatus);
        return body;
    }
}
