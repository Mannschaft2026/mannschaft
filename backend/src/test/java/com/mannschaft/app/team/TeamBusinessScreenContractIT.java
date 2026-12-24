package com.mannschaft.app.team;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.advertising.ranking.entity.EquipmentRankingEntity;
import com.mannschaft.app.advertising.ranking.repository.EquipmentRankingRepository;
import com.mannschaft.app.gamification.AwardedBy;
import com.mannschaft.app.gamification.BadgeConditionType;
import com.mannschaft.app.gamification.BadgeType;
import com.mannschaft.app.gamification.PeriodType;
import com.mannschaft.app.gamification.entity.BadgeEntity;
import com.mannschaft.app.gamification.entity.RankingSnapshotEntity;
import com.mannschaft.app.gamification.entity.UserBadgeEntity;
import com.mannschaft.app.gamification.repository.BadgeRepository;
import com.mannschaft.app.gamification.repository.RankingSnapshotRepository;
import com.mannschaft.app.gamification.repository.UserBadgeRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.performance.AggregationType;
import com.mannschaft.app.performance.MetricDataType;
import com.mannschaft.app.performance.RecordSource;
import com.mannschaft.app.performance.entity.PerformanceMetricEntity;
import com.mannschaft.app.performance.entity.PerformanceRecordEntity;
import com.mannschaft.app.performance.repository.PerformanceMetricRepository;
import com.mannschaft.app.performance.repository.PerformanceRecordRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261216-2253: チームの業務画面（サービス履歴・パフォーマンス・ポイント・備品）が使う API の応答の形と判定を、
 * 実 MySQL と実 Spring MVC の JSON で確かめる。画面が読む項目名をここで固定する。
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-2253 チーム業務画面の API 契約")
class TeamBusinessScreenContractIT extends AbstractMySqlIntegrationTest {

    private static final String MEMBER_NOT_IN_TEAM = "SERVICE_RECORD_012";
    private static final String[] RANKING_FLAGS = {"FEATURE_V9_ENABLED", "FEATURE_EQUIPMENT_RANKING_ENABLED"};

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private PerformanceMetricRepository metricRepository;
    @Autowired private PerformanceRecordRepository recordRepository;
    @Autowired private BadgeRepository badgeRepository;
    @Autowired private UserBadgeRepository userBadgeRepository;
    @Autowired private RankingSnapshotRepository rankingSnapshotRepository;
    @Autowired private EquipmentRankingRepository equipmentRankingRepository;

    @PersistenceContext private EntityManager em;

    private Long team;
    private Long otherTeam;
    private Long admin;
    private Long member;
    private Long supporter;
    private Long outsider;

    @BeforeEach
    void setUp() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        team = insertTeam("TBSC A " + suffix);
        otherTeam = insertTeam("TBSC B " + suffix);
        admin = insertUser("tbsc-admin-" + suffix, "管理 花子");
        MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, team, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", team, null);
        member = insertUser("tbsc-member-" + suffix, "会員 太郎");
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, team, RoleKind.MEMBER);
        supporter = insertUser("tbsc-supporter-" + suffix, "応援 次郎");
        MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, team, RoleKind.SUPPORTER);
        outsider = insertUser("tbsc-outsider-" + suffix, "他所 三郎");
        MembershipTestHelper.insertMembership(em, outsider, ScopeType.TEAM, otherTeam, RoleKind.MEMBER);
        em.flush();
        em.clear();
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
        setAuth(admin);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    @Nested
    @DisplayName("サービス履歴")
    class ServiceRecords {

        @Test
        @DisplayName("作成・一覧・詳細・更新・複製・メンバー履歴が対象者の表示名（memberDisplayName）を返す")
        void returnsMemberDisplayName() throws Exception {
            MvcResult created = perform(json(post(records()), recordBody(member, null)), 201);
            assertThat((String) read(created, "$.data.memberDisplayName")).isEqualTo("会員 太郎");
            assertThat((String) read(created, "$.data.note")).isEqualTo("メモ");
            Long id = ((Number) read(created, "$.data.id")).longValue();
            perform(json(post(records()), recordBody(admin, null)), 201);

            MvcResult list = perform(get(records()), 200);
            List<Map<String, Object>> rows = read(list, "$.data");
            assertThat(rows).extracting(r -> r.get("memberDisplayName"))
                    .containsExactlyInAnyOrder("会員 太郎", "管理 花子");

            assertThat((String) read(perform(get(records() + "/" + id), 200), "$.data.memberDisplayName"))
                    .isEqualTo("会員 太郎");
            assertThat((String) read(perform(json(put(records() + "/" + id), recordBody(member, null)), 200),
                    "$.data.memberDisplayName")).isEqualTo("会員 太郎");
            assertThat((String) read(perform(json(post(records() + "/" + id + "/duplicate"),
                    Map.of("staffUserId", admin)), 201), "$.data.memberDisplayName")).isEqualTo("会員 太郎");
            List<String> history = read(perform(get("/api/v1/teams/" + team + "/members/" + member
                    + "/service-history"), 200), "$.data[*].memberDisplayName");
            assertThat(history).isNotEmpty().containsOnly("会員 太郎");
        }

        @Test
        @DisplayName("自分の履歴が対象者の表示名を返す")
        void myRecordsReturnsMemberDisplayName() throws Exception {
            perform(json(put(records() + "/settings"),
                    Map.of("isDashboardEnabled", true, "isReactionEnabled", false)), 200);
            Map<String, Object> body = recordBody(member, null);
            body.put("status", "CONFIRMED");
            perform(json(post(records()), body), 201);
            setAuth(member);
            List<String> names = read(perform(get("/api/v1/service-records/me?teamId=" + team), 200),
                    "$.data[*].memberDisplayName");
            assertThat(names).containsExactly("会員 太郎");
        }

        @Test
        @DisplayName("チームの正式メンバーでない人（他チーム・サポーター・脱退・退会手続き中・存在しない ID）を対象者にすると 422 で行が増えない")
        void rejectsNonMember() throws Exception {
            Long left = insertUser("tbsc-left-" + UUID.randomUUID(), "脱退 四郎");
            MembershipTestHelper.insertMembership(em, left, ScopeType.TEAM, team, RoleKind.MEMBER);
            em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' WHERE user_id = :u")
                    .setParameter("u", left).executeUpdate();
            Long withdrawing = insertUser("tbsc-withdrawing-" + UUID.randomUUID(), "退会 五郎");
            MembershipTestHelper.insertMembership(em, withdrawing, ScopeType.TEAM, team, RoleKind.MEMBER);
            em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :u")
                    .setParameter("u", withdrawing).executeUpdate();
            for (Long target : List.of(outsider, supporter, left, withdrawing, 999_999_999L)) {
                // 担当者も不適格にして、対象者の判定が先に立つことも確かめる
                MvcResult result = perform(json(post(records()), recordBody(target, outsider)), 422);
                assertThat((String) read(result, "$.error.code")).isEqualTo(MEMBER_NOT_IN_TEAM);
            }
            assertThat(recordCount()).isZero();
        }

        @Test
        @DisplayName("作成権限の無いメンバーは、対象者が不適格でも 403（権限の判定が先）")
        void permissionComesFirst() throws Exception {
            setAuth(member);
            perform(json(post(records()), recordBody(outsider, null)), 403);
        }

        @Test
        @DisplayName("一括作成: ALL_OR_NOTHING は 1 行も残さず 422、BEST_EFFORT は不適格の行だけ FAILED")
        void bulk() throws Exception {
            List<Map<String, Object>> rows = List.of(recordBody(member, null), recordBody(outsider, null),
                    recordBody(member, null));
            MvcResult all = perform(json(post(records() + "/bulk"),
                    Map.of("mode", "ALL_OR_NOTHING", "records", rows)), 422);
            assertThat((String) read(all, "$.error.code")).isEqualTo(MEMBER_NOT_IN_TEAM);
            assertThat(recordCount()).isZero();

            MvcResult best = perform(json(post(records() + "/bulk"),
                    Map.of("mode", "BEST_EFFORT", "records", rows)), 207);
            List<String> statuses = read(best, "$.data.results[*].status");
            assertThat(statuses).containsExactly("SUCCESS", "FAILED", "SUCCESS");
            assertThat(recordCount()).isEqualTo(2);
        }

        @Test
        @DisplayName("一括作成 ALL_OR_NOTHING: 前の行の担当者が不適格でも、後の行の対象者の不適格を先に返す")
        void bulkChecksMembersFirst() throws Exception {
            MvcResult result = perform(json(post(records() + "/bulk"), Map.of("mode", "ALL_OR_NOTHING",
                    "records", List.of(recordBody(member, outsider), recordBody(outsider, null)))), 422);
            assertThat((String) read(result, "$.error.code")).isEqualTo(MEMBER_NOT_IN_TEAM);
        }

        @Test
        @DisplayName("更新: 対象者をチーム外の人や存在しない ID へ変えると同じ 422 で氏名を返さず、変えなければ脱退した人の記録も直せる")
        void updateRejectsChangingToNonMember() throws Exception {
            Object id = read(perform(json(post(records()), recordBody(member, null)), 201), "$.data.id");
            for (Long target : List.of(outsider, 999_999_999L)) {
                MvcResult result = perform(json(put(records() + "/" + id), recordBody(target, null)), 422);
                assertThat((String) read(result, "$.error.code")).isEqualTo(MEMBER_NOT_IN_TEAM);
                assertThat(result.getResponse().getContentAsString(java.nio.charset.StandardCharsets.UTF_8))
                        .doesNotContain("memberDisplayName");
            }
            em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' WHERE user_id = :u")
                    .setParameter("u", member).executeUpdate();
            em.flush();
            em.clear();
            perform(json(put(records() + "/" + id), recordBody(member, null)), 200);
        }

        private String records() {
            return "/api/v1/teams/" + team + "/service-records";
        }

        private Map<String, Object> recordBody(Long memberUserId, Long staffUserId) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("memberUserId", memberUserId);
            body.put("staffUserId", staffUserId);
            body.put("serviceDate", LocalDate.now().toString());
            body.put("title", "TBSC 記録");
            body.put("note", "メモ");
            return body;
        }

        private long recordCount() {
            em.flush();
            return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM service_records WHERE team_id = :t")
                    .setParameter("t", team).getSingleResult()).longValue();
        }
    }

    @Nested
    @DisplayName("パフォーマンス")
    class Performance {

        @Test
        @DisplayName("各指標が最高記録（MIN は最小・LATEST と記録なしは null）と件数を返す")
        void returnsTeamBestAndRecordCount() throws Exception {
            insertMetric("合計", AggregationType.SUM, "3", "12", "8");
            insertMetric("タイム", AggregationType.MIN, "11.5", "10.2", "13");
            insertMetric("体重", AggregationType.LATEST, "60", "62");
            insertMetric("記録なし", AggregationType.MAX);
            setAuth(member);
            MvcResult result = perform(get("/api/v1/teams/" + team + "/performance/stats"), 200);
            assertMetric(result, "合計", "12", 3);
            assertMetric(result, "タイム", "10.2", 3);
            assertMetric(result, "体重", null, 2);
            assertMetric(result, "記録なし", null, 0);
        }

        private void assertMetric(MvcResult result, String name, String best, int count) throws Exception {
            List<Map<String, Object>> found = read(result, "$.data.metrics[?(@.name=='" + name + "')]");
            assertThat(found).hasSize(1);
            assertThat(found.get(0)).as(name).containsKeys("teamBest", "recordCount");
            Object actual = found.get(0).get("teamBest");
            if (best == null) {
                assertThat(actual).as(name).isNull();
            } else {
                assertThat(new BigDecimal(actual.toString())).as(name).isEqualByComparingTo(best);
            }
            assertThat(found.get(0).get("recordCount")).as(name).isEqualTo(count);
        }

        private void insertMetric(String name, AggregationType type, String... values) {
            Long metricId = metricRepository.save(PerformanceMetricEntity.builder().teamId(team).name(name)
                    .unit("u").dataType(MetricDataType.DECIMAL).aggregationType(type).build()).getId();
            for (String value : values) {
                recordRepository.save(PerformanceRecordEntity.builder().metricId(metricId).userId(member)
                        .recordedDate(LocalDate.now()).value(new BigDecimal(value)).source(RecordSource.ADMIN)
                        .recordedBy(admin).build());
            }
        }
    }

    @Nested
    @DisplayName("ポイント")
    class Gamification {

        @Test
        @DisplayName("ポイントの要約の badgeCount が、自分のバッジ一覧の件数と一致する（同じバッジの重複取得と他チームのバッジは数えない）")
        void badgeCountMatchesMyBadges() throws Exception {
            Long badge = insertBadge(team, "皆勤");
            award(badge, "2026-10");
            award(badge, "2026-11");
            award(insertBadge(team, "MVP"), "2026-11");
            award(insertBadge(otherTeam, "他チーム"), "2026-11");
            setAuth(member);
            assertThat((Integer) read(perform(get("/api/v1/teams/" + team + "/gamification/points/me"), 200),
                    "$.data.badgeCount")).isEqualTo(2);
            List<Object> badges = read(perform(get("/api/v1/teams/" + team + "/gamification/badges/me"), 200),
                    "$.data");
            assertThat(badges).hasSize(2);
        }

        @Test
        @DisplayName("バッジが無ければ badgeCount は 0")
        void badgeCountZero() throws Exception {
            setAuth(member);
            assertThat((Integer) read(perform(get("/api/v1/teams/" + team + "/gamification/points/me"), 200),
                    "$.data.badgeCount")).isZero();
        }

        @Test
        @DisplayName("ランキングが利用者 ID ではなく表示名を返す")
        void rankingReturnsDisplayName() throws Exception {
            openFlags("FEATURE_GAMIFICATION_ENABLED");
            rankingSnapshotRepository.save(RankingSnapshotEntity.builder().scopeType("TEAM").scopeId(team)
                    .periodType(PeriodType.MONTHLY).periodLabel("2026-12").userId(member)
                    .totalPoints(120).rankPosition(1).build());
            setAuth(member);
            MvcResult result = perform(get("/api/v1/teams/" + team
                    + "/gamification/rankings?periodType=MONTHLY&periodLabel=2026-12"), 200);
            assertThat((String) read(result, "$.data[0].displayName")).isEqualTo("会員 太郎");
            assertThat((Integer) read(result, "$.data[0].totalPoints")).isEqualTo(120);
            assertThat((Integer) read(result, "$.data[0].rankPosition")).isEqualTo(1);
        }

        private Long insertBadge(Long teamId, String name) {
            return badgeRepository.save(BadgeEntity.builder().scopeType("TEAM").scopeId(teamId).name(name)
                    .badgeType(BadgeType.values()[0])
                    .conditionType(BadgeConditionType.values()[0]).build()).getId();
        }

        private void award(Long badgeId, String period) {
            userBadgeRepository.save(UserBadgeEntity.builder().badgeId(badgeId).userId(member)
                    .earnedOn(LocalDate.of(2026, 11, 1)).periodLabel(period).awardedBy(AwardedBy.values()[0]).build());
        }
    }

    @Nested
    @DisplayName("備品のランキング")
    class EquipmentTrending {

        @Test
        @DisplayName("機能が無効のチームで停止すると optOut=true を返し、再開すると false に戻る")
        void featureDisabled() throws Exception {
            assertStopAndResume(null);
        }

        @Test
        @DisplayName("テンプレート未設定のチームで停止すると optOut=true を返し、再開すると false に戻る")
        void templateMissing() throws Exception {
            openFlags(RANKING_FLAGS);
            assertStopAndResume(null);
        }

        @Test
        @DisplayName("一度も集計していないとき、エラーにせず空のランキングと optOut を返し、停止と再開ができる")
        void notCalculatedYet() throws Exception {
            em.createNativeQuery("DELETE FROM equipment_rankings").executeUpdate();
            em.createNativeQuery("UPDATE teams SET template = 'SPORTS' WHERE id = :t")
                    .setParameter("t", team).executeUpdate();
            em.clear();
            openFlags(RANKING_FLAGS);
            assertStopAndResume("SPORTS");
        }

        @Test
        @DisplayName("集計済みのチームは従来どおりランキングを返す")
        void calculated() throws Exception {
            String template = "TBSC";
            em.createNativeQuery("UPDATE teams SET template = :tpl WHERE id = :t")
                    .setParameter("tpl", template).setParameter("t", team).executeUpdate();
            em.clear();
            equipmentRankingRepository.save(EquipmentRankingEntity.builder().teamTemplate(template)
                    .category("__ALL__").rank((short) 1).itemName("ビブス").normalizedName("ビブス").teamCount(9)
                    .totalQuantity(10).consumeEventCount(1).score(BigDecimal.ONE)
                    .calculatedAt(LocalDateTime.of(2026, 12, 1, 3, 0)).build());
            openFlags(RANKING_FLAGS);
            MvcResult result = perform(get(trending()), 200);
            assertThat((String) read(result, "$.data.ranking[0].itemName")).isEqualTo("ビブス");
            assertThat((String) read(result, "$.data.calculatedAt")).isNotNull();
        }

        @Test
        @DisplayName("有効な Amazon 設定が掲載場所ごとに複数あっても落ちず、未設定（プレースホルダ）でないタグで補充リンクを作る")
        void multipleAmazonConfigs() throws Exception {
            em.createNativeQuery("DELETE FROM affiliate_configs").executeUpdate();
            for (String[] row : new String[][] {{"PLACEHOLDER_AMAZON_TAG", "DASHBOARD_TILE"}, {"tbsc-22", "IN_FEED"}}) {
                em.createNativeQuery("INSERT INTO affiliate_configs (provider, tag_id, placement, display_priority, is_active) "
                        + "VALUES ('AMAZON', :tag, :placement, 0, 1)")
                        .setParameter("tag", row[0]).setParameter("placement", row[1]).executeUpdate();
            }
            em.createNativeQuery("UPDATE teams SET template = 'TBSC' WHERE id = :t").setParameter("t", team).executeUpdate();
            em.clear();
            equipmentRankingRepository.save(EquipmentRankingEntity.builder().teamTemplate("TBSC")
                    .category("__ALL__").rank((short) 1).itemName("ビブス").normalizedName("ビブス").teamCount(9)
                    .totalQuantity(10).consumeEventCount(1).score(BigDecimal.ONE).amazonAsin("B01234567X")
                    .calculatedAt(LocalDateTime.of(2026, 12, 1, 3, 0)).build());
            openFlags(RANKING_FLAGS);
            assertThat((String) read(perform(get(trending()), 200), "$.data.ranking[0].replenishUrl"))
                    .isEqualTo("https://www.amazon.co.jp/dp/B01234567X?tag=tbsc-22");
        }

        private void assertStopAndResume(String template) throws Exception {
            assertTrending(false, template);
            perform(post(trending() + "/opt-out"), null);
            assertTrending(true, template);
            perform(delete(trending() + "/opt-out"), null);
            assertTrending(false, template);
        }

        private void assertTrending(boolean optOut, String template) throws Exception {
            em.flush();
            em.clear();
            MvcResult result = perform(get(trending()), 200);
            assertThat((Boolean) read(result, "$.data.optOut")).isEqualTo(optOut);
            assertThat((String) read(result, "$.data.teamTemplate")).isEqualTo(template);
            assertThat((List<?>) read(result, "$.data.ranking")).isEmpty();
            assertThat((String) read(result, "$.data.calculatedAt")).isNull();
        }

        private String trending() {
            return "/api/v1/teams/" + team + "/equipment/trending";
        }
    }

    /** 行はテストのトランザクションと一緒に戻る。キャッシュは tearDown で落とす。 */
    private void openFlags(String... keys) {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, keys);
    }

    /** status が null のときは 2xx であることだけを見る。 */
    private MvcResult perform(MockHttpServletRequestBuilder request, Integer status) throws Exception {
        MvcResult result = mockMvc.perform(request).andReturn();
        int actual = result.getResponse().getStatus();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        if (status == null) {
            assertThat(actual).as(body).isBetween(200, 299);
        } else {
            assertThat(actual).as(body).isEqualTo(status);
        }
        return result;
    }

    private static <T> T read(MvcResult result, String path) throws Exception {
        return JsonPath.read(result.getResponse().getContentAsString(StandardCharsets.UTF_8), path);
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder builder, Object body) throws Exception {
        return builder.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertUser(String key, String displayName) {
        String email = key + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery("INSERT INTO users (email_ciphertext, email_lookup, last_name, first_name, display_name, "
                        + "status, is_searchable, handle_searchable, contact_approval_required, online_visibility, "
                        + "dm_receive_from, encryption_key_version, locale, timezone, reporting_restricted, "
                        + "follow_list_visibility, care_notification_enabled, offline_only, created_at, updated_at) "
                        + "VALUES (:email, :lookup, 'TBSC', 'テスト', :name, 'ACTIVE', 1, 1, 1, 'NOBODY', 'ANYONE', 1, "
                        + "'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext()).setParameter("lookup", emailColumns.lookup())
                .setParameter("name", displayName).executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertTeam(String name) {
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES (:name, 'PUBLIC', 1, 0, 0, "
                        + "CONCAT('s-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name).getSingleResult()).longValue();
    }
}
