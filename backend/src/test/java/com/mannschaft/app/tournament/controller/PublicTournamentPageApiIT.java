package com.mannschaft.app.tournament.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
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
import com.mannschaft.app.tournament.entity.TournamentIndividualRankingEntity;
import com.mannschaft.app.tournament.entity.TournamentMatchdayEntity;
import com.mannschaft.app.tournament.entity.TournamentParticipantEntity;
import com.mannschaft.app.tournament.entity.TournamentStandingEntity;
import com.mannschaft.app.tournament.entity.TournamentStatDefEntity;
import com.mannschaft.app.tournament.repository.TournamentDivisionRepository;
import com.mannschaft.app.tournament.repository.TournamentFixtureRepository;
import com.mannschaft.app.tournament.repository.TournamentIndividualRankingRepository;
import com.mannschaft.app.tournament.repository.TournamentMatchdayRepository;
import com.mannschaft.app.tournament.repository.TournamentParticipantRepository;
import com.mannschaft.app.tournament.repository.TournamentRepository;
import com.mannschaft.app.tournament.repository.TournamentStandingRepository;
import com.mannschaft.app.tournament.repository.TournamentStatDefRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.cache.CacheManager;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261216-1827 PR-1 試練: 大会の公開ページ用 API の受け入れ条件（AC-1〜11・13〜15）。
 *
 * <p>新設の公開 3 経路（部門一覧・参加チーム一覧・節ごとの結果）と、既存の公開 6 経路・埋め込み 3 経路を、
 * 実 Security フィルタ・実 MySQL・未認証（AC-13 だけログイン済み）で呼ぶ。応答は公開専用の DTO であること
 * （作成者 ID・version・スコア修正理由・user ID・"Team {id}" の代わり名が出ない）、公開でない大会・組織は
 * 不在と同じ 404 であることを確かめる。SQL 数（AC-12）は Statistics を共有するため
 * {@link PublicTournamentQueryCountIT} に分けた。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261216-1827 公開大会ページ API（公開 9 経路＋埋め込み 3 経路）")
class PublicTournamentPageApiIT extends AbstractMySqlIntegrationTest {

    private static final long ABSENT = Long.MAX_VALUE;
    private static final String FLAG = "FEATURE_EXTENDED_SCOPE_ENABLED";
    /** 公開応答に出てはならないキー（AC-4）。 */
    private static final Set<String> FORBIDDEN_KEYS = Set.of("createdBy", "version", "notes", "userId", "audit");

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private TournamentRepository tournamentRepository;
    @Autowired private TournamentDivisionRepository divisionRepository;
    @Autowired private TournamentParticipantRepository participantRepository;
    @Autowired private TournamentStandingRepository standingRepository;
    @Autowired private TournamentMatchdayRepository matchdayRepository;
    @Autowired private TournamentFixtureRepository fixtureRepository;
    @Autowired private TournamentStatDefRepository statDefRepository;
    @Autowired private TournamentIndividualRankingRepository rankingRepository;
    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @PersistenceContext private EntityManager em;

    private String nonce;
    private Long orgId;
    private Long otherOrgId;
    private Long emptyOrgId;
    private long creator;
    private long player;

    private Long teamPublic;
    private Long teamPrivate;
    private Long teamArchived;
    private Long teamOutsider;
    private String teamPublicName;
    private String teamPublicSlug;
    private String teamPrivateName;
    private String teamPrivateSlug;
    private String teamArchivedName;
    private String teamArchivedSlug;
    private String teamOutsiderName;

    private Long league;
    private String leagueName;
    private Long div1;
    private Long div2;
    private Long p1;
    private Long p2;
    private Long p3;
    private Long p4;
    private String scoreNote;

    private Long knockout;
    private Long kdiv;
    private Long kp1;

    private Long emptyTournament;

    /** 公開でない大会（visibility 5 段階＋状態 DRAFT・CANCELLED・ARCHIVED）: 大会 ID → 部門 ID。 */
    private final Map<Long, Long> hiddenTournaments = new LinkedHashMap<>();
    private final Map<Long, String> hiddenNames = new HashMap<>();
    private Long membersOnlyTournament;

    private record Resp(int status, String code, String message, String body) {
        boolean sameAs(Resp o) {
            return status == o.status && Objects.equals(code, o.code) && Objects.equals(message, o.message);
        }
    }

    @BeforeEach
    void setUp() {
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, FLAG);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                FeatureFlagTestSupport.clearFlagCaches(cacheManager);
            }
        });
        SecurityContextHolder.clearContext();
        nonce = Long.toUnsignedString(System.nanoTime(), Character.MAX_RADIX);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "公開ページ組織" + nonce, "ptp-org-" + nonce);
        otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "別組織" + nonce, "ptp-oth-" + nonce);
        emptyOrgId = TeamOrgFixtureHelper.insertOrganization(em, "大会なし組織" + nonce, "ptp-emp-" + nonce);
        creator = 9_593_000_000L + (System.nanoTime() % 1_000_000L);
        player = creator + 1;
        MembershipTestHelper.insertActiveUser(em, creator);
        MembershipTestHelper.insertActiveUser(em, player);

        teamPublicName = "公開チーム" + nonce;
        teamPublicSlug = "ptp-pub-" + nonce;
        teamPublic = TeamOrgFixtureHelper.insertTeam(em, teamPublicName, teamPublicSlug);
        teamPrivateName = "非公開チーム" + nonce;
        teamPrivateSlug = "ptp-pri-" + nonce;
        teamPrivate = TeamOrgFixtureHelper.insertTeam(em, teamPrivateName, teamPrivateSlug);
        em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                .setParameter("id", teamPrivate).executeUpdate();
        teamArchivedName = "アーカイブ済みチーム" + nonce;
        teamArchivedSlug = "ptp-arc-" + nonce;
        teamArchived = TeamOrgFixtureHelper.insertTeam(em, teamArchivedName, teamArchivedSlug);
        em.createNativeQuery("UPDATE teams SET archived_at = NOW() WHERE id = :id")
                .setParameter("id", teamArchived).executeUpdate();
        teamOutsiderName = "未加盟チーム" + nonce;
        teamOutsider = TeamOrgFixtureHelper.insertTeam(em, teamOutsiderName, "ptp-out-" + nonce);
        for (Long team : List.of(teamPublic, teamPrivate, teamArchived)) {
            TeamOrgFixtureHelper.insertTeamOrgMembership(em, team, orgId, "ACTIVE", LocalDateTime.now().minusDays(3));
        }

        // リーグ戦: 部門 2 つ（表示順 1・2）。一部に参加 4 チーム・順位・節 1 つと試合 1 つ・個人成績・ランキング。
        leagueName = "公開リーグ" + nonce;
        league = saveTournament(orgId, leagueName, TournamentVisibility.PUBLIC, TournamentStatus.OPEN,
                TournamentFormat.LEAGUE);
        statDefRepository.save(TournamentStatDefEntity.builder().tournamentId(league).name("得点")
                .statKey("goals").rankingLabel("得点王").build());
        div1 = saveDivision(league, "一部", 1);
        div2 = saveDivision(league, "二部", 2);
        p1 = saveParticipant(div1, teamPublic, 1);
        p2 = saveParticipant(div1, teamPrivate, 2);
        p3 = saveParticipant(div1, teamArchived, 3);
        p4 = saveParticipant(div1, teamOutsider, 4);
        int rank = 1;
        for (Long p : List.of(p1, p2, p3, p4)) {
            standingRepository.save(TournamentStandingEntity.builder().divisionId(div1).participantId(p)
                    .rank(rank).points(10 - rank).build());
            rank++;
        }
        Long md1 = matchdayRepository.save(TournamentMatchdayEntity.builder().divisionId(div1).name("第1節")
                .matchdayNumber(1).build()).getId();
        scoreNote = "スコア修正の理由" + nonce;
        Long f1 = fixtureRepository.save(TournamentFixtureEntity.builder().matchdayId(md1)
                .homeParticipantId(p1).awayParticipantId(p2).matchNumber(1)
                .scheduledDatetime(LocalDateTime.of(2026, 12, 1, 10, 0))
                .homeScore(2).awayScore(1).result(FixtureResult.HOME_WIN).status(FixtureStatus.COMPLETED)
                .notes(scoreNote).build()).getId();
        em.createNativeQuery("INSERT INTO tournament_match_player_stats (match_id, participant_id, user_id, "
                        + "stat_key, value_int) VALUES (:m, :p, :u, 'goals', 2)")
                .setParameter("m", f1).setParameter("p", p1).setParameter("u", player).executeUpdate();
        rankingRepository.save(TournamentIndividualRankingEntity.builder().tournamentId(league).userId(player)
                .participantId(p1).statKey("goals").rank(1).totalValueInt(2).matchesPlayed(1).build());

        // トーナメント戦: 1 回戦の枠が BYE、2 回戦の枠は未確定（両者 null）。
        knockout = saveTournament(orgId, "公開トーナメント" + nonce, TournamentVisibility.PUBLIC,
                TournamentStatus.IN_PROGRESS, TournamentFormat.KNOCKOUT);
        kdiv = saveDivision(knockout, "本戦", 1);
        kp1 = saveParticipant(kdiv, teamPublic, 1);
        Long kmd = matchdayRepository.save(TournamentMatchdayEntity.builder().divisionId(kdiv).name("1回戦")
                .matchdayNumber(1).build()).getId();
        fixtureRepository.save(TournamentFixtureEntity.builder().matchdayId(kmd).homeParticipantId(kp1)
                .matchNumber(1).result(FixtureResult.BYE).status(FixtureStatus.COMPLETED).build());
        fixtureRepository.save(TournamentFixtureEntity.builder().matchdayId(kmd).matchNumber(2).build());

        emptyTournament = saveTournament(orgId, "部門なし大会" + nonce, TournamentVisibility.PUBLIC,
                TournamentStatus.OPEN, TournamentFormat.LEAGUE);

        for (TournamentVisibility v : TournamentVisibility.values()) {
            if (v == TournamentVisibility.PUBLIC) {
                continue;
            }
            Long t = saveHidden("非公開大会" + v + nonce, v, TournamentStatus.OPEN);
            if (v == TournamentVisibility.MEMBERS_AND_ABOVE) {
                membersOnlyTournament = t;
            }
        }
        for (TournamentStatus s : List.of(TournamentStatus.DRAFT, TournamentStatus.CANCELLED,
                TournamentStatus.ARCHIVED)) {
            saveHidden("非公開状態大会" + s + nonce, TournamentVisibility.PUBLIC, s);
        }
        em.flush();
        em.clear();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ═════════════════════════════════════════════════════════════════
    // AC-1〜3: 新設 3 経路
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-1: 公開大会の部門一覧は未認証で 200、id・名前・表示順を表示順に返す")
    void AC1_部門一覧は未認証で200_id名前表示順() throws Exception {
        Resp resp = call(base(orgId) + "/" + league + "/divisions");
        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        JsonNode data = data(resp);
        assertThat(data.size()).isEqualTo(2);
        assertThat(data.get(0).path("id").asLong()).isEqualTo(div1);
        assertThat(data.get(0).path("name").asText()).isEqualTo("一部");
        assertThat(data.get(0).path("sortOrder").asInt()).isEqualTo(1);
        assertThat(data.get(1).path("id").asLong()).isEqualTo(div2);
        assertThat(data.get(1).path("name").asText()).isEqualTo("二部");
        assertThat(data.get(1).path("sortOrder").asInt()).isEqualTo(2);
    }

    @Test
    @DisplayName("AC-2: 参加チーム一覧は 200。表示名は名前解決（未解決は null）、参加状態あり、"
            + "slug は公開チームだけ、user ID・連絡先なし")
    void AC2_参加チーム一覧は200_表示名と公開slugと参加状態() throws Exception {
        Resp resp = call(base(orgId) + "/" + league + "/divisions/" + div1 + "/participants");
        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        Map<Long, JsonNode> byId = byParticipantId(data(resp));
        assertThat(byId).containsOnlyKeys(p1, p2, p3, p4);

        assertThat(text(byId.get(p1), "displayName")).isEqualTo(teamPublicName);
        assertThat(text(byId.get(p1), "teamSlug")).isEqualTo(teamPublicSlug);
        assertThat(text(byId.get(p1), "status")).isEqualTo("REGISTERED");
        // D-3: 主催組織に加盟中の非公開チームは名前だけ出し、slug（リンク）は返さない。
        // アーカイブ済みのチームは名前も null（F08.7:718・ログイン後画面と同じ。殿裁定 2026-12-30）
        assertThat(text(byId.get(p2), "displayName")).isEqualTo(teamPrivateName);
        assertThat(text(byId.get(p2), "teamSlug")).isNull();
        // アーカイブ済みのチームは F08.7 の名前解決（主催組織に ACTIVE 加盟中の未アーカイブのチームだけ）で解決されない
        assertThat(text(byId.get(p3), "displayName")).isNull();
        assertThat(text(byId.get(p3), "teamSlug")).isNull();
        // 主催組織に加盟していないチームは名前解決しない（null。"Team {id}" の代わり名も出さない）
        assertThat(text(byId.get(p4), "displayName")).isNull();
        assertThat(text(byId.get(p4), "teamSlug")).isNull();
        assertThat(resp.body()).doesNotContain(teamOutsiderName).doesNotContain(teamArchivedName)
                .doesNotContain("Team " + teamOutsider)
                .doesNotContain(teamPrivateSlug).doesNotContain(teamArchivedSlug);
        assertThat(keysIn(data(resp))).doesNotContainAnyElementsOf(
                List.of("userId", "email", "phone", "contact", "members", "createdBy"));
    }

    @Test
    @DisplayName("AC-3: 節ごとの結果は 200。対戦チーム表示名・日時・スコア・状態を返し、notes と個人成績の user ID を含まない")
    void AC3_節ごとの結果は200_notesとuserIdを含まない() throws Exception {
        Resp resp = call(base(orgId) + "/" + league + "/divisions/" + div1 + "/matchdays");
        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        JsonNode data = data(resp);
        assertThat(data.size()).isEqualTo(1);
        JsonNode md = data.get(0);
        assertThat(md.path("name").asText()).isEqualTo("第1節");
        assertThat(md.path("matchdayNumber").asInt()).isEqualTo(1);
        JsonNode match = md.path("matches").get(0);
        assertThat(text(match.path("home"), "displayName")).isEqualTo(teamPublicName);
        assertThat(text(match.path("away"), "displayName")).isEqualTo(teamPrivateName);
        assertThat(match.path("homeScore").asInt()).isEqualTo(2);
        assertThat(match.path("awayScore").asInt()).isEqualTo(1);
        assertThat(match.path("status").asText()).isEqualTo("COMPLETED");
        // 日時はサーバーの壁時計（JST）10:00 の瞬間として出る（既存の日時直列化と同じ瞬間）
        assertThat(java.time.Instant.parse(match.path("scheduledDatetime").asText()))
                .isEqualTo(LocalDateTime.of(2026, 12, 1, 10, 0).atZone(java.time.ZoneId.of("Asia/Tokyo")).toInstant());
        assertThat(resp.body()).doesNotContain(scoreNote);
        assertThat(keysIn(data)).doesNotContain("notes", "userId");
    }

    // ═════════════════════════════════════════════════════════════════
    // AC-4: 全 12 経路の応答に内部情報が出ない
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-4: 公開 9 経路と埋め込み 3 経路の応答に createdBy・version・notes・userId・\"Team {id}\" が出ない")
    void AC4_全12経路の応答に内部情報が出ない() throws Exception {
        List<String> paths = new ArrayList<>(allPaths(orgId, league, div1));
        paths.add(base(orgId) + "/" + knockout + "/bracket");
        paths.add(embed(orgId, knockout) + "/bracket");
        List<String> problems = new ArrayList<>();
        for (String path : paths) {
            Resp resp = call(path);
            if (resp.status() != 200) {
                problems.add(path + " status=" + resp.status() + " " + resp.body());
                continue;
            }
            Set<String> keys = keysIn(objectMapper.readTree(resp.body()));
            for (String forbidden : FORBIDDEN_KEYS) {
                if (keys.contains(forbidden)) {
                    problems.add(path + " にキー " + forbidden + " が出ている");
                }
            }
            for (Long team : List.of(teamPublic, teamPrivate, teamArchived, teamOutsider)) {
                if (resp.body().contains("Team " + team)) {
                    problems.add(path + " に代わり名 \"Team " + team + "\" が出ている");
                }
            }
            if (resp.body().contains(scoreNote)) {
                problems.add(path + " にスコア修正理由が出ている");
            }
        }
        assertThat(problems).isEmpty();
    }

    // ═════════════════════════════════════════════════════════════════
    // AC-5〜8: 存在秘匿・束縛・ID 形式
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-5: PUBLIC 以外の 5 段階と DRAFT・CANCELLED・ARCHIVED の大会は一覧に出ず、全公開・埋め込み経路で不在と同じ 404")
    void AC5_公開でない大会は一覧に出ず全経路で不在と同じ404() throws Exception {
        assertThat(hiddenTournaments).hasSize(8);
        Resp list = call(base(orgId) + "?size=100");
        assertThat(list.status()).as("%s", list).isEqualTo(200);
        for (String name : hiddenNames.values()) {
            assertThat(list.body()).doesNotContain(name);
        }
        List<String> absentPaths = allPaths(orgId, ABSENT, ABSENT);
        for (Map.Entry<Long, Long> hidden : hiddenTournaments.entrySet()) {
            List<String> hiddenPaths = allPaths(orgId, hidden.getKey(), hidden.getValue());
            // 一覧（0 番）を除く 11 経路
            for (int i = 1; i < hiddenPaths.size(); i++) {
                assertConcealed(hiddenPaths.get(i), absentPaths.get(i), hiddenNames.get(hidden.getKey()));
            }
        }
    }

    @Test
    @DisplayName("AC-6: 非公開・PROVISIONED・アーカイブ（停止）・削除済みの組織の大会は一覧・詳細・埋め込みすべて 404（公開組織 API と同じコード）")
    void AC6_公開でない組織の大会は全経路404_公開組織APIと同じコード() throws Exception {
        Map<String, String> states = new LinkedHashMap<>();
        states.put("PRIVATE", "UPDATE organizations SET visibility = 'PRIVATE' WHERE id = :id");
        states.put("PROVISIONED", "UPDATE organizations SET lifecycle_status = 'PROVISIONED' WHERE id = :id");
        states.put("ARCHIVED", "UPDATE organizations SET archived_at = NOW() WHERE id = :id");
        states.put("DELETED", "UPDATE organizations SET deleted_at = NOW() WHERE id = :id");
        for (Map.Entry<String, String> state : states.entrySet()) {
            String slug = "ptp-st-" + state.getKey().toLowerCase() + "-" + nonce;
            Long org = TeamOrgFixtureHelper.insertOrganization(em, "状態組織" + state.getKey() + nonce, slug);
            String name = "組織状態の大会" + state.getKey() + nonce;
            Long t = saveTournament(org, name, TournamentVisibility.PUBLIC, TournamentStatus.OPEN,
                    TournamentFormat.LEAGUE);
            Long d = saveDivision(t, "部門", 1);
            em.createNativeQuery(state.getValue()).setParameter("id", org).executeUpdate();
            em.flush();
            em.clear();

            Resp orgApi = call("/api/v1/public/organizations/" + slug);
            assertThat(orgApi.status()).as("%s 公開組織 API %s", state.getKey(), orgApi).isEqualTo(404);
            for (String path : allPaths(org, t, d)) {
                Resp resp = call(path);
                assertThat(resp.status()).as("%s %s %s", state.getKey(), path, resp).isEqualTo(404);
                assertThat(resp.code()).as("%s %s は公開組織 API と同じコード", state.getKey(), path)
                        .isEqualTo(orgApi.code());
                assertThat(resp.body()).doesNotContain(name);
            }
        }
    }

    @Test
    @DisplayName("AC-6: 組織の位置に非公開組織の slug と存在しない slug を入れても、全 12 経路でステータスとエラーコードが同じ")
    void AC6_非公開組織のslugと存在しないslugで応答が同じ() throws Exception {
        String privateSlug = "ptp-priv-slug-" + nonce;
        Long privateOrg = TeamOrgFixtureHelper.insertOrganization(em, "非公開slug組織" + nonce, privateSlug);
        Long t = saveTournament(privateOrg, "非公開slugの大会" + nonce, TournamentVisibility.PUBLIC,
                TournamentStatus.OPEN, TournamentFormat.LEAGUE);
        Long d = saveDivision(t, "部門", 1);
        em.createNativeQuery("UPDATE organizations SET visibility = 'PRIVATE' WHERE id = :id")
                .setParameter("id", privateOrg).executeUpdate();
        em.flush();
        em.clear();
        String absentSlug = "ptp-absent-slug-" + nonce;
        Resp orgApiAbsent = call("/api/v1/public/organizations/" + absentSlug);
        List<String> paths = allPaths(privateOrg, t, d);
        for (int i = 0; i < paths.size(); i++) {
            String bySlug = paths.get(i).replace("/organizations/" + privateOrg + "/",
                    "/organizations/" + privateSlug + "/");
            String byAbsent = paths.get(i).replace("/organizations/" + privateOrg + "/",
                    "/organizations/" + absentSlug + "/");
            assertThat(bySlug).as("slug へ置き換えた").contains(privateSlug);
            assertThat(byAbsent).as("slug へ置き換えた").contains(absentSlug);
            Resp priv = call(bySlug);
            Resp absent = call(byAbsent);
            assertThat(priv.status()).as("%s %s", bySlug, priv).isEqualTo(404);
            assertThat(absent.status()).as("%s %s", byAbsent, absent).isEqualTo(404);
            assertThat(priv.code()).as("%s 非公開 slug と存在しない slug のコード", bySlug).isEqualTo(absent.code());
            assertThat(priv.message()).as("%s 非公開 slug と存在しない slug のメッセージ", bySlug)
                    .isEqualTo(absent.message());
            // 本文の全体も比べる。ErrorResponse は error.code・error.message・error.fieldErrors だけで、時刻・リクエスト ID 等の
            // 可変の値を持たないため、何も除かずに JSON として等しいことを求める（キーの順序の差は JSON 比較で吸収）
            assertThat(objectMapper.readTree(priv.body())).as("%s 非公開 slug と存在しない slug の本文", bySlug)
                    .isEqualTo(objectMapper.readTree(absent.body()));
            assertThat(absent.code()).as("公開組織 API と同じコード").isEqualTo(orgApiAbsent.code());
        }
    }

    @Test
    @DisplayName("AC-7: 別組織の orgId・別大会の divId に差し替えると 404（新 3 経路・順位表・マトリクス）")
    void AC7_別組織と別大会部門への差し替えは404() throws Exception {
        for (String tail : List.of("/divisions", "/divisions/" + div1 + "/participants",
                "/divisions/" + div1 + "/matchdays", "/divisions/" + div1 + "/standings",
                "/divisions/" + div1 + "/matrix")) {
            Resp swapped = call(base(otherOrgId) + "/" + league + tail);
            Resp absent = call(base(otherOrgId) + "/" + ABSENT + tail);
            assertThat(swapped.status()).as("%s %s", tail, swapped).isEqualTo(404);
            assertThat(swapped.sameAs(absent)).as("%s swapped=%s absent=%s", tail, swapped, absent).isTrue();
            assertThat(swapped.body()).doesNotContain(leagueName);
        }
        for (String tail : List.of("participants", "matchdays", "standings", "matrix")) {
            Resp mixed = call(base(orgId) + "/" + league + "/divisions/" + kdiv + "/" + tail);
            Resp absent = call(base(orgId) + "/" + league + "/divisions/" + ABSENT + "/" + tail);
            assertThat(mixed.status()).as("%s %s", tail, mixed).isEqualTo(404);
            assertThat(mixed.sameAs(absent)).as("%s mixed=%s absent=%s", tail, mixed, absent).isTrue();
        }
    }

    @Test
    @DisplayName("AC-8: 存在しない ID は 404、数値でない大会・部門 ID は 400（新 3 経路。組織の位置の非数値は PUBLIC_001 の 404）")
    void AC8_存在しないIDは404_数値でないIDは400() throws Exception {
        assertThat(call(base(ABSENT) + "/" + league + "/divisions").status()).isEqualTo(404);
        assertThat(call(base(orgId) + "/" + ABSENT + "/divisions").status()).isEqualTo(404);
        for (String tail : List.of("participants", "matchdays")) {
            assertThat(call(base(orgId) + "/" + league + "/divisions/" + ABSENT + "/" + tail).status())
                    .as(tail).isEqualTo(404);
            assertThat(call(base(orgId) + "/" + ABSENT + "/divisions/" + div1 + "/" + tail).status())
                    .as(tail).isEqualTo(404);
            assertThat(call(base(orgId) + "/" + league + "/divisions/abc/" + tail).status()).as(tail).isEqualTo(400);
            assertThat(call(base(orgId) + "/x1/divisions/" + div1 + "/" + tail).status()).as(tail).isEqualTo(400);
            // 組織の位置は slug も受ける既存規約（ScopeSlugIdConverter）。解決できない非数値は
            // 非公開組織と同じ PUBLIC_001 の 404（AC-6 の実在の漏れを防ぐ）
            Resp nonNumericOrg = call("/api/v1/public/organizations/no-such-org-" + nonce + "/tournaments/" + league
                    + "/divisions/" + div1 + "/" + tail);
            assertThat(nonNumericOrg.status()).as(tail).isEqualTo(404);
            assertThat(nonNumericOrg.code()).as(tail).isEqualTo("PUBLIC_001");
        }
        assertThat(call(base(orgId) + "/abc/divisions").status()).isEqualTo(400);
    }

    // ═════════════════════════════════════════════════════════════════
    // AC-9〜11
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-9: 一覧とランキングの page・size は丸める（page<0→0、size<=0→既定、>100→100）。meta は丸め後の値")
    void AC9_一覧とランキングのpageとsizeは丸める() throws Exception {
        assertMeta(base(orgId) + "?page=-1&size=0", 0, 20);
        assertMeta(base(orgId) + "?page=0&size=100", 0, 100);
        assertMeta(base(orgId) + "?page=0&size=101", 0, 100);
        assertMeta(base(orgId) + "?page=-3&size=-5", 0, 20);
        String rankings = base(orgId) + "/" + league + "/rankings/goals";
        assertMeta(rankings + "?page=-1&size=0", 0, 50);
        assertMeta(rankings + "?page=0&size=100", 0, 100);
        assertMeta(rankings + "?page=0&size=500", 0, 100);
        Resp rounded = call(rankings + "?page=-2&size=1000");
        assertThat(data(rounded).size()).isEqualTo(1);
    }

    @Test
    @DisplayName("AC-10: 大会・部門・参加チーム・節が 0 件、順位未計算でも 200 と空配列")
    void AC10_0件と順位未計算は200と空配列() throws Exception {
        Resp list = call(base(emptyOrgId));
        assertThat(list.status()).as("%s", list).isEqualTo(200);
        assertThat(data(list).isArray()).isTrue();
        assertThat(data(list).size()).isZero();
        assertThat(objectMapper.readTree(list.body()).path("meta").path("total").asLong()).isZero();

        assertEmptyArray(base(orgId) + "/" + emptyTournament + "/divisions");
        assertEmptyArray(base(orgId) + "/" + emptyTournament + "/bracket");
        assertEmptyArray(base(orgId) + "/" + emptyTournament + "/rankings/goals");
        assertEmptyArray(base(orgId) + "/" + league + "/divisions/" + div2 + "/participants");
        assertEmptyArray(base(orgId) + "/" + league + "/divisions/" + div2 + "/matchdays");
        assertEmptyArray(base(orgId) + "/" + league + "/divisions/" + div2 + "/standings");
        assertEmptyArray(embed(orgId, league) + "/standings/" + div2);
        Resp matrix = call(base(orgId) + "/" + league + "/divisions/" + div2 + "/matrix");
        assertThat(matrix.status()).as("%s", matrix).isEqualTo(200);
        assertThat(data(matrix).path("participants").size()).isZero();
        assertThat(data(matrix).path("cells").size()).isZero();
    }

    @Test
    @DisplayName("AC-11: FEATURE_EXTENDED_SCOPE_ENABLED が OFF なら新 3 経路も既存の公開大会 API と同じ閉鎖応答")
    void AC11_機能フラグOFFで新3経路も既存と同じ閉鎖応答() throws Exception {
        featureFlagRepository.findByFlagKey(FLAG).ifPresent(flag -> {
            flag.updateFlag(false, null);
            featureFlagRepository.save(flag);
        });
        em.flush();
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);

        Resp closedList = call(base(orgId));
        assertThat(closedList.status()).as("閉鎖時は 200 にならない %s", closedList).isNotEqualTo(200);
        for (String path : List.of(base(orgId) + "/" + league + "/divisions",
                base(orgId) + "/" + league + "/divisions/" + div1 + "/participants",
                base(orgId) + "/" + league + "/divisions/" + div1 + "/matchdays")) {
            Resp resp = call(path);
            assertThat(resp.sameAs(closedList)).as("%s resp=%s list=%s", path, resp, closedList).isTrue();
            assertThat(resp.body()).doesNotContain(teamPublicName).doesNotContain("一部");
        }
    }

    // ═════════════════════════════════════════════════════════════════
    // AC-13〜15
    // ═════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-13: 組織・非公開チームのメンバーとしてログインして呼んでも、公開範囲は未認証と同じ")
    void AC13_ログイン済みでも公開範囲は未認証と同じ() throws Exception {
        long member = creator + 2;
        MembershipTestHelper.insertActiveUser(em, member);
        MembershipTestHelper.insertMembership(em, member, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamPrivate, RoleKind.MEMBER);
        em.flush();
        em.clear();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(Long.toString(member), null, List.of()));

        Resp list = call(base(orgId) + "?size=100");
        assertThat(list.status()).as("%s", list).isEqualTo(200);
        assertThat(list.body()).doesNotContain(hiddenNames.get(membersOnlyTournament));
        Long membersDiv = hiddenTournaments.get(membersOnlyTournament);
        List<String> memberPaths = allPaths(orgId, membersOnlyTournament, membersDiv);
        List<String> absentPaths = allPaths(orgId, ABSENT, ABSENT);
        for (int i = 1; i < memberPaths.size(); i++) {
            assertConcealed(memberPaths.get(i), absentPaths.get(i), hiddenNames.get(membersOnlyTournament));
        }
        Resp participants = call(base(orgId) + "/" + league + "/divisions/" + div1 + "/participants");
        assertThat(text(byParticipantId(data(participants)).get(p2), "teamSlug"))
                .as("非公開チームのメンバーでも公開ページには slug を出さない").isNull();
    }

    @Test
    @DisplayName("AC-14: ブラケットの各枠にチーム表示名を返し、BYE・未確定の枠は null（公開・埋め込み）")
    void AC14_ブラケットの各枠にチーム表示名_BYEと未確定はnull() throws Exception {
        for (String path : List.of(base(orgId) + "/" + knockout + "/bracket", embed(orgId, knockout) + "/bracket")) {
            Resp resp = call(path);
            assertThat(resp.status()).as("%s %s", path, resp).isEqualTo(200);
            JsonNode data = data(resp);
            assertThat(data.size()).isEqualTo(2);
            assertThat(text(data.get(0).path("home"), "displayName")).as(path).isEqualTo(teamPublicName);
            assertThat(text(data.get(0).path("home"), "teamSlug")).as(path).isEqualTo(teamPublicSlug);
            assertThat(text(data.get(0).path("away"), "displayName")).as("BYE の枠 %s", path).isNull();
            assertThat(data.get(0).path("result").asText()).isEqualTo("BYE");
            assertThat(text(data.get(1).path("home"), "displayName")).as("未確定の枠 %s", path).isNull();
            assertThat(text(data.get(1).path("away"), "displayName")).as("未確定の枠 %s", path).isNull();
        }
    }

    @Test
    @DisplayName("AC-15: 新 3 経路のレート制限区分は 部門・参加チーム = TOURNAMENT_LIST、節 = TOURNAMENT_AGGREGATE")
    void AC15_新3経路のレート制限区分() throws Exception {
        // 対照: 既存の一覧・順位表の区分が観測できること（フィルタが通っていることの確認）
        assertThat(rateLimitZones(base(orgId))).contains("public-api:TOURNAMENT_LIST");
        assertThat(rateLimitZones(base(orgId) + "/" + league + "/divisions/" + div1 + "/standings"))
                .contains("public-api:TOURNAMENT_AGGREGATE");

        assertThat(rateLimitZones(base(orgId) + "/" + league + "/divisions"))
                .containsExactly("public-api:TOURNAMENT_LIST");
        assertThat(rateLimitZones(base(orgId) + "/" + league + "/divisions/" + div1 + "/participants"))
                .containsExactly("public-api:TOURNAMENT_LIST");
        assertThat(rateLimitZones(base(orgId) + "/" + league + "/divisions/" + div1 + "/matchdays"))
                .containsExactly("public-api:TOURNAMENT_AGGREGATE");
    }

    // ═════════════════════════════════════════════════════════════════
    // 補助
    // ═════════════════════════════════════════════════════════════════

    /** 一覧（0 番）・詳細・部門・参加チーム・節・順位表・マトリクス・ランキング・ブラケット・埋め込み 3 本の順。 */
    private List<String> allPaths(Long org, Long t, Long d) {
        String b = base(org);
        return List.of(
                b,
                b + "/" + t,
                b + "/" + t + "/divisions",
                b + "/" + t + "/divisions/" + d + "/participants",
                b + "/" + t + "/divisions/" + d + "/matchdays",
                b + "/" + t + "/divisions/" + d + "/standings",
                b + "/" + t + "/divisions/" + d + "/matrix",
                b + "/" + t + "/rankings/goals",
                b + "/" + t + "/bracket",
                embed(org, t) + "/standings/" + d,
                embed(org, t) + "/bracket",
                embed(org, t) + "/rankings/goals");
    }

    private void assertConcealed(String concealedPath, String absentPath, String name) throws Exception {
        Resp concealed = call(concealedPath);
        Resp absent = call(absentPath);
        assertThat(absent.status()).as("不在は 404: %s %s", absentPath, absent).isEqualTo(404);
        assertThat(concealed.sameAs(absent)).as("%s concealed=%s absent=%s", concealedPath, concealed, absent)
                .isTrue();
        if (name != null) {
            assertThat(concealed.body()).doesNotContain(name);
        }
    }

    private void assertMeta(String path, int page, int size) throws Exception {
        Resp resp = call(path);
        assertThat(resp.status()).as("%s %s", path, resp).isEqualTo(200);
        JsonNode meta = objectMapper.readTree(resp.body()).path("meta");
        assertThat(meta.path("page").asInt()).as("%s meta.page", path).isEqualTo(page);
        assertThat(meta.path("size").asInt()).as("%s meta.size", path).isEqualTo(size);
    }

    private void assertEmptyArray(String path) throws Exception {
        Resp resp = call(path);
        assertThat(resp.status()).as("%s %s", path, resp).isEqualTo(200);
        assertThat(data(resp).isArray()).as(path).isTrue();
        assertThat(data(resp).size()).as(path).isZero();
    }

    /**
     * 1 回呼び、レート制限の Valkey 呼び出し（StringRedisTemplate#execute のキー）から区分名を取り出す。
     * 基底が Mock 化している StringRedisTemplate の Lua 実行をスタブしてキーを記録する
     * （{@code ActivityStatsRateLimitIT} と同じ手。Bean の差し替えを足さない）。
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private List<String> rateLimitZones(String path) throws Exception {
        List<String> redisKeys = new ArrayList<>();
        Mockito.when(redisTemplate.execute(ArgumentMatchers.any(RedisScript.class), ArgumentMatchers.anyList(),
                        ArgumentMatchers.anyString()))
                .thenAnswer(inv -> {
                    for (Object key : (List<?>) inv.getArgument(1)) {
                        redisKeys.add(String.valueOf(key));
                    }
                    return 1L;
                });
        // 本番の DispatcherServlet（"/" 割り当て）では servletPath が全パスになる。MockMvc の既定は空で、
        // フィルタ（getServletPath で区分を引く）が素通しになるため、本番と同じ値を与える。
        String servletPath = path.contains("?") ? path.substring(0, path.indexOf('?')) : path;
        mockMvc.perform(get(path).servletPath(servletPath)).andReturn();
        List<String> zones = new ArrayList<>();
        for (String k : redisKeys) {
            // 形式: mannschaft:rate:{zone}:{ip:… | u:…}:{windowStart}
            String rest = k.substring("mannschaft:rate:".length());
            int subject = Math.max(rest.indexOf(":ip:"), rest.indexOf(":u:"));
            zones.add(subject > 0 ? rest.substring(0, subject) : rest);
        }
        return zones;
    }

    private static String base(Long org) {
        return "/api/v1/public/organizations/" + org + "/tournaments";
    }

    private static String embed(Long org, Long t) {
        return "/api/v1/embed/organizations/" + org + "/tournaments/" + t;
    }

    private Resp call(String path) throws Exception {
        var result = mockMvc.perform(get(path)).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String code = null;
        String message = null;
        if (!body.isBlank() && body.trim().startsWith("{")) {
            JsonNode error = objectMapper.readTree(body).path("error");
            code = error.path("code").isMissingNode() ? null : error.path("code").asText();
            message = error.path("message").isMissingNode() ? null : error.path("message").asText();
        }
        return new Resp(result.getResponse().getStatus(), code, message, body);
    }

    private JsonNode data(Resp resp) throws Exception {
        return objectMapper.readTree(resp.body()).path("data");
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.path(field);
        return value == null || value.isMissingNode() || value.isNull() ? null : value.asText();
    }

    private static Map<Long, JsonNode> byParticipantId(JsonNode array) {
        Map<Long, JsonNode> result = new HashMap<>();
        for (JsonNode node : array) {
            result.put(node.path("participantId").asLong(), node);
        }
        return result;
    }

    /** JSON 木に現れるすべてのキー名。 */
    private static Set<String> keysIn(JsonNode node) {
        Set<String> keys = new java.util.HashSet<>();
        collectKeys(node, keys);
        return keys;
    }

    private static void collectKeys(JsonNode node, Set<String> keys) {
        if (node.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                keys.add(field.getKey());
                collectKeys(field.getValue(), keys);
            }
        } else if (node.isArray()) {
            for (JsonNode child : node) {
                collectKeys(child, keys);
            }
        }
    }

    private Long saveTournament(Long org, String name, TournamentVisibility visibility, TournamentStatus status,
                                TournamentFormat format) {
        return tournamentRepository.save(TournamentEntity.builder()
                .organizationId(org).name(name).format(format)
                .visibility(visibility).status(status).createdBy(creator).build()).getId();
    }

    private Long saveHidden(String name, TournamentVisibility visibility, TournamentStatus status) {
        Long t = saveTournament(orgId, name, visibility, status, TournamentFormat.LEAGUE);
        Long d = saveDivision(t, "非公開部門", 1);
        saveParticipant(d, teamPublic, 1);
        hiddenTournaments.put(t, d);
        hiddenNames.put(t, name);
        return t;
    }

    private Long saveDivision(Long tournamentId, String name, int sortOrder) {
        return divisionRepository.save(TournamentDivisionEntity.builder()
                .tournamentId(tournamentId).name(name).sortOrder(sortOrder).build()).getId();
    }

    private Long saveParticipant(Long divisionId, Long teamId, int seed) {
        return participantRepository.save(TournamentParticipantEntity.builder()
                .divisionId(divisionId).teamId(teamId).seed(seed).build()).getId();
    }
}
