package com.mannschaft.app.tournament.roster;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.tournament.entry.TournamentEntryTemplateEntity;
import com.mannschaft.app.tournament.entry.TournamentEntryTemplateMemberEntity;
import com.mannschaft.app.tournament.entry.TournamentEntryTemplateMemberRepository;
import com.mannschaft.app.tournament.entry.TournamentEntryTemplateRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * <b>試合メンバー表の選手・役員 userId の検証と、割当可能メンバー候補 API の契約を
 * 実 MySQL の上で API 経由で検証する結合テスト（CMP-261201-2239）。</b>
 *
 * <p>不具合: FE の「選手を追加」は userId=0 の行を積むだけで、BE は在籍・存在・重複を検証せず保存していた。
 * UNIQUE(match_id, user_id) は両チームをまたぐため、両チームが userId=0 を出すと 500 になっていた。</p>
 *
 * <p>マスター裁定（2026-12-01）: 選手は正式メンバー（ADMIN/DEPUTY_ADMIN/MEMBER・SUPPORTER 不可）かつ
 * 利用可能なユーザー（凍結・論理削除は不可）に限る。役員は userId なしを許可し、付けるなら在籍正式メンバーに限る。</p>
 *
 * <p>金型: {@link FixtureRosterResubmitIT}。</p>
 */
@Isolated
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("試合メンバー表 選手・役員 userId 検証と候補 API（CMP-261201-2239）")
class FixtureRosterPlayerValidationIT extends AbstractMySqlIntegrationTest {

    private static final String ROSTER_ME = "/api/v1/tournaments/{tId}/matches/{matchId}/rosters/me";
    private static final String APPLY_TEMPLATE = ROSTER_ME + "/apply-template";
    private static final String CANDIDATES = ROSTER_ME + "/candidates";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private ObjectMapper objectMapper;
    @Autowired
    private TournamentEntryTemplateRepository templateRepository;
    @Autowired
    private TournamentEntryTemplateMemberRepository templateMemberRepository;
    @Autowired
    private TournamentEntryTemplateStaffRepository templateStaffRepository;
    @PersistenceContext
    private EntityManager em;

    private String suffix;
    private Long teamId;
    private Long opponentTeamId;
    private Long teamAdminId;
    private Long opponentAdminId;
    /** 自チームの正式メンバー（MEMBER） */
    private Long player1;
    private Long player2;
    private Long player3;
    /** 自チームと相手チームの両方に在籍する正式メンバー */
    private Long dualPlayer;
    /** 自チームの SUPPORTER */
    private Long supporter;
    /** 自チームを退団済み */
    private Long departed;
    /** 自チームの MEMBER だが凍結 */
    private Long frozen;
    /** 自チームの MEMBER だが論理削除 */
    private Long deleted;
    /** 相手チームのみの正式メンバー */
    private Long otherTeamPlayer;
    /** 自チームの一般メンバー（代表者ではない） */
    private Long plainMember;
    /** どのチームにも属さない */
    private Long outsider;
    private Long tournamentId;
    private Long participantId;
    private Long opponentParticipantId;
    private Long matchId;

    @BeforeEach
    void setUp() {
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        RoleSeedSupport.ensureCanonical(em, "ADMIN");
        RoleSeedSupport.ensureCanonical(em, "MEMBER");

        Long orgId = insertOrganization("名簿検証ORG" + suffix);
        teamId = insertTeam("名簿検証TEAM" + suffix);
        opponentTeamId = insertTeam("名簿検証相手チーム" + suffix);
        Long orgAdminId = insertUser("orgadmin", "ACTIVE", "主催者");
        teamAdminId = insertUser("teamadmin", "ACTIVE", "代表者太郎");
        opponentAdminId = insertUser("oppadmin", "ACTIVE", "相手代表");
        player1 = insertUser("p1", "ACTIVE", "選手一郎");
        player2 = insertUser("p2", "ACTIVE", "選手二郎");
        player3 = insertUser("p3", "ACTIVE", "選手三郎");
        dualPlayer = insertUser("dual", "ACTIVE", "兼任選手");
        supporter = insertUser("supporter", "ACTIVE", "サポーター");
        departed = insertUser("departed", "ACTIVE", "退団者");
        frozen = insertUser("frozen", "FROZEN", "凍結者");
        deleted = insertUser("deleted", "ACTIVE", "削除者");
        otherTeamPlayer = insertUser("other", "ACTIVE", "相手選手");
        plainMember = insertUser("plain", "ACTIVE", "一般メンバー");
        outsider = insertUser("outsider", "ACTIVE", "部外者");

        MembershipTestHelper.insertUserRole(em, teamAdminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, teamAdminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, opponentAdminId, "ADMIN", opponentTeamId, null);
        MembershipTestHelper.insertMembership(em, opponentAdminId, ScopeType.TEAM, opponentTeamId, RoleKind.MEMBER);
        for (Long u : List.of(player1, player2, player3, dualPlayer, frozen, deleted, plainMember)) {
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, teamId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, departed, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :uid AND scope_id = :sid")
                .setParameter("uid", departed).setParameter("sid", teamId).executeUpdate();
        MembershipTestHelper.insertMembership(em, dualPlayer, ScopeType.TEAM, opponentTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, otherTeamPlayer, ScopeType.TEAM, opponentTeamId, RoleKind.MEMBER);
        em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :uid")
                .setParameter("uid", deleted).executeUpdate();

        tournamentId = insertTournament(orgId, "名簿検証大会" + suffix, orgAdminId);
        Long divisionId = insertDivision(tournamentId, "名簿検証部" + suffix);
        participantId = insertParticipant(divisionId, teamId);
        opponentParticipantId = insertParticipant(divisionId, opponentTeamId);
        Long matchdayId = insertMatchday(divisionId);
        matchId = insertMatch(matchdayId, participantId, opponentParticipantId);

        em.flush();
        em.clear();
    }

    @AfterEach
    void clearAuth() {
        SecurityContextHolder.clearContext();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC1 / AC2: 選手 userId の在籍・存在検証
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC1: userId=0 の提出は 422 TOUR_021 で、何も保存されない")
    void ac1_userId0は422で無保存() throws Exception {
        setAuth(teamAdminId);
        MvcResult r = putRoster(rosterBody(List.of(player(0L, 10)), List.of()));
        assertError(r, 422, "TOUR_021");
        assertThat(rosterUserIds()).isEmpty();
    }

    @Test
    @DisplayName("AC2: 不存在・他チーム・退団者・SUPPORTER・凍結・論理削除ユーザーは 422 TOUR_021 で無保存")
    void ac2_割当不可ユーザーは422() throws Exception {
        setAuth(teamAdminId);
        for (Long bad : List.of(999_999_999L, otherTeamPlayer, departed, supporter, frozen, deleted)) {
            MvcResult r = putRoster(rosterBody(List.of(player(player1, 9), player(bad, 10)), List.of()));
            assertError(r, 422, "TOUR_021");
        }
        assertThat(rosterUserIds()).as("失敗した提出は何も変えない").isEmpty();
    }

    @Test
    @DisplayName("AC2: 不存在ユーザーと他チームのユーザーで、応答が完全一致する（存在の秘匿）")
    void ac2_不存在と他チームは応答完全一致() throws Exception {
        setAuth(teamAdminId);
        MvcResult nonexistent = putRoster(rosterBody(List.of(player(999_999_999L, 10)), List.of()));
        MvcResult otherTeam = putRoster(rosterBody(List.of(player(otherTeamPlayer, 10)), List.of()));
        assertError(nonexistent, 422, "TOUR_021");
        assertThat(otherTeam.getResponse().getContentAsString())
                .isEqualTo(nonexistent.getResponse().getContentAsString());
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC3 / AC4: 重複・相手チームとの競合
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC3: 提出内に同じ userId が 2 回あると 400 TOUR_063")
    void ac3_提出内重複は400() throws Exception {
        setAuth(teamAdminId);
        MvcResult r = putRoster(rosterBody(List.of(player(player1, 10), player(player1, 11)), List.of()));
        assertError(r, 400, "TOUR_063");
        assertThat(rosterUserIds()).isEmpty();
    }

    @Test
    @DisplayName("AC4: 相手チームが同じ試合に提出済みの選手を出すと 409 TOUR_064（500 にならない・相手情報を含まない）")
    void ac4_相手チーム提出済みは409() throws Exception {
        setAuth(opponentAdminId);
        assertOk(putRoster(rosterBody(List.of(player(dualPlayer, 5)), List.of())), "相手チームの提出");

        setAuth(teamAdminId);
        assertOk(putRoster(rosterBody(List.of(player(player1, 10)), List.of())), "自チームの先行提出");
        MvcResult r = putRoster(rosterBody(List.of(player(player2, 9), player(dualPlayer, 11)), List.of()));
        assertError(r, 409, "TOUR_064");
        String body = r.getResponse().getContentAsString();
        assertThat(body).doesNotContain("名簿検証相手チーム").doesNotContain("兼任選手");
        assertThat(rosterUserIds()).as("失敗した提出は既存の提出を壊さない").containsExactly(player1);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC5 / AC6: 正常系・役員
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC5: 正式メンバーだけの提出は 200 で、displayName は実名")
    void ac5_正式メンバーのみ200() throws Exception {
        setAuth(teamAdminId);
        MvcResult r = putRoster(rosterBody(List.of(player(player1, 10), player(teamAdminId, 1)), List.of()));
        assertOk(r, "正常提出");
        Map<Long, String> names = responseDisplayNames(r);
        assertThat(names).containsEntry(player1, "選手一郎").containsEntry(teamAdminId, "代表者太郎");
        assertThat(rosterUserIds()).containsExactlyInAnyOrder(player1, teamAdminId);
    }

    @Test
    @DisplayName("AC6: 役員は userId なしで 200、在籍正式メンバーの userId 付きも 200、非在籍 userId 付きの新規は 422")
    void ac6_役員のuserId() throws Exception {
        setAuth(teamAdminId);
        assertOk(putRoster(rosterBody(List.of(player(player1, 10)),
                List.of(staff("監督", "外部監督", null), staff("コーチ", "身内コーチ", player2)))), "役員 userId なし/在籍");
        for (Long bad : List.of(otherTeamPlayer, supporter, departed, 0L)) {
            assertError(putRoster(rosterBody(List.of(player(player1, 10)),
                    List.of(staff("監督", "不正役員", bad)))), 422, "TOUR_021");
        }
        assertThat(staffNames()).as("失敗した提出は既存の役員を壊さない")
                .containsExactlyInAnyOrder("外部監督", "身内コーチ");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC7 / AC8: テンプレ適用
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC7: テンプレ適用は割当不可の選手を除外して 200・skippedPlayerCount 一致・役員の割当不可 userId は null 化")
    void ac7_テンプレ適用で割当不可を除外() throws Exception {
        setAuth(teamAdminId);
        UUID templateId = createTemplate(List.of(player1, supporter, departed, player2, frozen),
                List.of(new Object[]{"監督", "元所属コーチ", departed}, new Object[]{"監督", "在籍コーチ", player3}));

        MvcResult r = applyTemplate(templateId, true);
        assertOk(r, "テンプレ適用");
        assertThat(responsePlayerUserIds(r)).containsExactlyInAnyOrder(player1, player2);
        assertThat(objectMapper.readTree(r.getResponse().getContentAsString())
                .at("/data/skippedPlayerCount").asInt()).isEqualTo(3);
        em.flush();
        @SuppressWarnings("unchecked")
        List<Object[]> staffRows = em.createNativeQuery("SELECT name, user_id FROM match_roster_staff "
                        + "WHERE match_id = :mid AND participant_id = :pid ORDER BY name")
                .setParameter("mid", matchId).setParameter("pid", participantId).getResultList();
        assertThat(staffRows).hasSize(2);
        Map<String, Object> byName = new LinkedHashMap<>();
        for (Object[] row : staffRows) {
            byName.put((String) row[0], row[1]);
        }
        assertThat(byName.get("元所属コーチ")).as("割当不可の役員 userId は null 化・氏名は残る").isNull();
        assertThat(((Number) byName.get("在籍コーチ")).longValue()).isEqualTo(player3);
    }

    @Test
    @DisplayName("AC8: テンプレ適用は相手チームが提出済みの選手を除外して 200（500 にならない）")
    void ac8_テンプレ適用で相手提出済みを除外() throws Exception {
        setAuth(opponentAdminId);
        assertOk(putRoster(rosterBody(List.of(player(dualPlayer, 5)), List.of())), "相手チームの提出");

        setAuth(teamAdminId);
        UUID templateId = createTemplate(List.of(player1, dualPlayer), List.of());
        MvcResult r = applyTemplate(templateId, true);
        assertOk(r, "テンプレ適用");
        assertThat(responsePlayerUserIds(r)).containsExactly(player1);
        assertThat(objectMapper.readTree(r.getResponse().getContentAsString())
                .at("/data/skippedPlayerCount").asInt()).isEqualTo(1);
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC9: 差分方式
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC9: 保存済みの行にいる途中退団者は、変更なしの再提出で 200（差分方式）。新規追加としては 422")
    void ac9_既存行の途中退団者は再提出できる() throws Exception {
        setAuth(teamAdminId);
        insertRosterRow(participantId, player1, 10);
        insertRosterRow(participantId, departed, 11);
        em.flush();
        em.clear();

        assertOk(putRoster(rosterBody(List.of(player(player1, 10), player(departed, 11)), List.of())),
                "途中退団者を含む変更なし再提出");
        assertThat(rosterUserIds()).containsExactlyInAnyOrder(player1, departed);

        // 退団者を外してから、新規追加として入れ直すのは不可
        assertOk(putRoster(rosterBody(List.of(player(player1, 10)), List.of())), "退団者を外す");
        assertError(putRoster(rosterBody(List.of(player(player1, 10), player(departed, 11)), List.of())),
                422, "TOUR_021");
    }

    @Test
    @DisplayName("AC9: 既存の userId=0 行も再提出時には 422 で拒否される（FE で削除させる）")
    void ac9_既存のuserId0行は再提出で拒否() throws Exception {
        setAuth(teamAdminId);
        insertRosterRow(participantId, 0L, 10);
        em.flush();
        em.clear();
        assertError(putRoster(rosterBody(List.of(player(0L, 10)), List.of())), 422, "TOUR_021");
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC10 / AC11: 候補 API と認可
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC10: 候補 API は代表者に 200 で割当可能メンバーだけを返す")
    void ac10_候補APIは割当可能メンバーのみ() throws Exception {
        setAuth(teamAdminId);
        MvcResult r = mockMvc.perform(get(CANDIDATES, tournamentId, matchId)).andReturn();
        assertOk(r, "候補取得");
        Map<Long, String> names = new LinkedHashMap<>();
        for (JsonNode n : objectMapper.readTree(r.getResponse().getContentAsString()).at("/data")) {
            names.put(n.get("userId").asLong(), n.get("displayName").asText());
        }
        assertThat(names.keySet()).containsExactlyInAnyOrder(
                teamAdminId, player1, player2, player3, dualPlayer, plainMember);
        assertThat(names).containsEntry(player1, "選手一郎");
    }

    @Test
    @DisplayName("AC10: 候補 API は一般メンバーと対戦外ユーザーに 403")
    void ac10_候補APIは非代表と対戦外で403() throws Exception {
        setAuth(plainMember);
        assertError(mockMvc.perform(get(CANDIDATES, tournamentId, matchId)).andReturn(), 403, "TOUR_047");
        setAuth(outsider);
        assertError(mockMvc.perform(get(CANDIDATES, tournamentId, matchId)).andReturn(), 403, "TOUR_046");
    }

    @Test
    @DisplayName("AC11: 非代表は不正な本文でも 403 で、422・409 を返さない（PUT・テンプレ適用とも）")
    void ac11_非代表は不正ボディでも403() throws Exception {
        setAuth(opponentAdminId);
        assertOk(putRoster(rosterBody(List.of(player(dualPlayer, 5)), List.of())), "相手チームの提出");

        setAuth(plainMember);
        Map<String, Object> bad = rosterBody(
                List.of(player(0L, 10), player(0L, 11), player(dualPlayer, 12), player(otherTeamPlayer, 13)),
                List.of(staff("監督", "不正", otherTeamPlayer)));
        assertError(putRoster(bad), 403, "TOUR_047");
        assertError(applyTemplate(UUID.randomUUID(), true), 403, "TOUR_047");
        setAuth(outsider);
        assertError(putRoster(bad), 403, "TOUR_046");
    }

    @Test
    @DisplayName("締切後は不正な本文（userId=0・重複）でも 409 TOUR_048 が先に返る（検査順: 締切 → 検証）")
    void deadlinePassedComesBeforeValidation() throws Exception {
        em.createNativeQuery("UPDATE tournament_matches SET roster_deadline = :d WHERE id = :id")
                .setParameter("d", java.time.LocalDateTime.now().minusHours(1))
                .setParameter("id", matchId).executeUpdate();
        em.flush();
        em.clear();
        setAuth(teamAdminId);
        assertError(putRoster(rosterBody(List.of(player(0L, 10), player(0L, 11), player(otherTeamPlayer, 12)), List.of())),
                409, "TOUR_048");
        assertError(applyTemplate(UUID.randomUUID(), true), 409, "TOUR_048");
    }

    @Test
    @DisplayName("候補 API と提出のクエリ数は、在籍人数に比例しない")
    void queryCountDoesNotGrowWithMembers() throws Exception {
        setAuth(teamAdminId);
        long smallCandidates = countStatements(() -> mockMvc.perform(get(CANDIDATES, tournamentId, matchId)).andReturn());
        List<Long> submitIds = new ArrayList<>();
        long smallSubmit = countStatements(() -> putRoster(rosterBody(List.of(player(player1, 1), player(player2, 2)), List.of())));

        for (int i = 0; i < 30; i++) {
            Long u = insertUser("bulk" + i, "ACTIVE", "追加選手" + i);
            MembershipTestHelper.insertMembership(em, u, ScopeType.TEAM, teamId, RoleKind.MEMBER);
            submitIds.add(u);
        }
        em.flush();
        em.clear();
        long bigCandidates = countStatements(() -> mockMvc.perform(get(CANDIDATES, tournamentId, matchId)).andReturn());
        List<Map<String, Object>> many = new ArrayList<>();
        for (int i = 0; i < submitIds.size(); i++) {
            many.add(player(submitIds.get(i), 100 + i));
        }
        long bigSubmit = countStatements(() -> {
            MvcResult r = putRoster(rosterBody(many, List.of()));
            assertOk(r, "大人数の提出");
            return r;
        });
        assertThat(bigCandidates).as("候補 API のクエリ数（30 名増）").isEqualTo(smallCandidates);
        // 提出は INSERT が人数分出るため、検証のクエリ分（SELECT）が増えていないことを INSERT 件数を除いて確認する
        assertThat(bigSubmit - many.size()).as("提出のクエリ数から INSERT を除いた数").isLessThanOrEqualTo(smallSubmit - 2 + 5); // 小さい側の INSERT 2 件を除き、既存行の読み込み分の余裕 5
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC12 / AC14: 背番号範囲・表示名
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC12: 背番号が範囲外（0・1000・負数）は 400 で、500・409 にならない")
    void ac12_背番号範囲外は400() throws Exception {
        setAuth(teamAdminId);
        for (int bad : new int[]{0, -1, 1000}) {
            MvcResult r = putRoster(rosterBody(List.of(player(player1, bad)), List.of()));
            assertThat(r.getResponse().getStatus()).as("背番号 %d の本文: %s", bad,
                    r.getResponse().getContentAsString()).isEqualTo(400);
        }
        assertOk(putRoster(rosterBody(List.of(player(player1, 1), player(player2, 999)), List.of())), "境界値");
    }

    @Test
    @DisplayName("AC14: 表示名を解決できない行の displayName は null（userId=… の文字列を入れない）")
    void ac14_表示名解決不能はnull() throws Exception {
        setAuth(teamAdminId);
        insertRosterRow(participantId, deleted, 10);
        insertRosterRow(participantId, 0L, 11);
        em.flush();
        em.clear();

        MvcResult r = mockMvc.perform(get(ROSTER_ME, tournamentId, matchId)).andReturn();
        assertOk(r, "取得");
        JsonNode players = objectMapper.readTree(r.getResponse().getContentAsString()).at("/data/players");
        assertThat(players.size()).isEqualTo(2);
        for (JsonNode p : players) {
            assertThat(p.path("displayName").isNull() || p.path("displayName").isMissingNode())
                    .as("userId=%s", p.get("userId")).isTrue();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private long countStatements(java.util.concurrent.Callable<MvcResult> action) throws Exception {
        em.flush();
        em.clear();
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean original = stats.isStatisticsEnabled();
        try {
            stats.setStatisticsEnabled(true);
            stats.clear();
            action.call();
            return stats.getPrepareStatementCount();
        } finally {
            stats.setStatisticsEnabled(original);
        }
    }

    private MvcResult putRoster(Map<String, Object> body) throws Exception {
        return mockMvc.perform(put(ROSTER_ME, tournamentId, matchId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body))).andReturn();
    }

    private MvcResult applyTemplate(UUID templateId, boolean overwriteExisting) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("templateId", templateId.toString());
        body.put("overwriteExisting", overwriteExisting);
        return mockMvc.perform(post(APPLY_TEMPLATE, tournamentId, matchId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body))).andReturn();
    }

    private static void assertOk(MvcResult result, String label) throws Exception {
        assertThat(result.getResponse().getStatus())
                .as("%s の本文: %s", label, result.getResponse().getContentAsString())
                .isEqualTo(200);
    }

    private void assertError(MvcResult result, int status, String code) throws Exception {
        String content = result.getResponse().getContentAsString();
        assertThat(result.getResponse().getStatus()).as("本文: %s", content).isEqualTo(status);
        assertThat(objectMapper.readTree(content).at("/error/code").asText()).as("本文: %s", content).isEqualTo(code);
    }

    private List<Long> responsePlayerUserIds(MvcResult result) throws Exception {
        List<Long> ids = new ArrayList<>();
        for (JsonNode p : objectMapper.readTree(result.getResponse().getContentAsString()).at("/data/players")) {
            ids.add(p.get("userId").asLong());
        }
        return ids;
    }

    private Map<Long, String> responseDisplayNames(MvcResult result) throws Exception {
        Map<Long, String> names = new LinkedHashMap<>();
        for (JsonNode p : objectMapper.readTree(result.getResponse().getContentAsString()).at("/data/players")) {
            names.put(p.get("userId").asLong(), p.get("displayName").asText());
        }
        return names;
    }

    /** 自チームのエントリーテンプレ（選手・ベンチ役員 {role, name, userId}）を作る。 */
    private UUID createTemplate(List<Long> memberUserIds, List<Object[]> staffs) {
        UUID templateId = templateRepository.save(TournamentEntryTemplateEntity.builder()
                .teamId(teamId).name("名簿テンプレ" + UUID.randomUUID()).sortOrder((short) 0)
                .createdBy(teamAdminId)
                .build()).getId();
        short order = 0;
        for (Long userId : memberUserIds) {
            templateMemberRepository.save(TournamentEntryTemplateMemberEntity.builder()
                    .templateId(templateId).userId(userId).jerseyNumber(20 + order).position("FW")
                    .sortOrder(order++)
                    .build());
        }
        short staffOrder = 0;
        for (Object[] s : staffs) {
            templateStaffRepository.save(TournamentEntryTemplateStaffEntity.builder()
                    .templateId(templateId).role((String) s[0]).name((String) s[1]).userId((Long) s[2])
                    .sortOrder(staffOrder++)
                    .build());
        }
        em.flush();
        return templateId;
    }

    /** FK も検証も通さずに保存済みの名簿行を作る（既存データ・途中退団者の再現用）。 */
    private void insertRosterRow(Long pid, Long userId, int jersey) {
        em.createNativeQuery("INSERT INTO tournament_match_rosters (match_id, participant_id, user_id, "
                        + "is_starter, jersey_number, created_at) VALUES (:mid, :pid, :uid, 1, :jn, NOW())")
                .setParameter("mid", matchId).setParameter("pid", pid)
                .setParameter("uid", userId).setParameter("jn", jersey).executeUpdate();
    }

    private List<Long> rosterUserIds() {
        em.flush();
        @SuppressWarnings("unchecked")
        List<Number> rows = em.createNativeQuery("SELECT user_id FROM tournament_match_rosters "
                        + "WHERE match_id = :mid AND participant_id = :pid")
                .setParameter("mid", matchId)
                .setParameter("pid", participantId)
                .getResultList();
        return rows.stream().map(Number::longValue).toList();
    }

    private List<String> staffNames() {
        em.flush();
        @SuppressWarnings("unchecked")
        List<String> rows = em.createNativeQuery("SELECT name FROM match_roster_staff "
                        + "WHERE match_id = :mid AND participant_id = :pid")
                .setParameter("mid", matchId)
                .setParameter("pid", participantId)
                .getResultList();
        return rows;
    }

    private static Map<String, Object> player(Long userId, Integer jersey) {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("userId", userId);
        p.put("isStarter", true);
        p.put("jerseyNumber", jersey);
        p.put("position", "FW");
        return p;
    }

    private static Map<String, Object> staff(String role, String name, Long userId) {
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("role", role);
        s.put("name", name);
        s.put("userId", userId);
        return s;
    }

    private static Map<String, Object> rosterBody(List<Map<String, Object>> players, List<Map<String, Object>> staff) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("players", players);
        body.put("staff", staff);
        return body;
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    private Long insertUser(String key, String status, String displayName) {
        String email = "rv-" + key + "-" + suffix + "@example.com";
        var emailColumns = MembershipTestHelper.userEmailColumns(em, email);
        em.createNativeQuery(
                        "INSERT INTO users ("
                                + "email_ciphertext, email_lookup, last_name, first_name, display_name, status, "
                                + "is_searchable, handle_searchable, contact_approval_required, "
                                + "online_visibility, dm_receive_from, encryption_key_version, "
                                + "locale, timezone, reporting_restricted, follow_list_visibility, "
                                + "care_notification_enabled, offline_only, created_at, updated_at) "
                                + "VALUES (:email, :emailLookup, '名簿', 'テスト', :dn, :status, "
                                + "1, 1, 1, 'NOBODY', 'ANYONE', 1, 'ja', 'Asia/Tokyo', 0, 'PUBLIC', 1, 0, NOW(), NOW())")
                .setParameter("email", emailColumns.ciphertext())
                .setParameter("emailLookup", emailColumns.lookup())
                .setParameter("dn", displayName)
                .setParameter("status", status)
                .executeUpdate();
        return MembershipTestHelper.findUserIdByEmail(em, email);
    }

    private Long insertOrganization(String name) {
        em.createNativeQuery(
                        "INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                                + "supporter_enabled, version, slug, created_at, updated_at) "
                                + "VALUES (:name, 'OTHER', 'PUBLIC', 'NONE', 1, 0, "
                                + "CONCAT('rs-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertTeam(String name) {
        em.createNativeQuery(
                        "INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                                + "created_at, updated_at) "
                                + "VALUES (:name, 'PUBLIC', 1, 0, 0, "
                                + "CONCAT('rs-', LEFT(REPLACE(UUID(),'-',''),8)), NOW(), NOW())")
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    /**
     * 大会を seed する。entity の NOT NULL 列（@Builder.Default は DDL デフォルトを生成しない）を
     * すべて明示指定する（TournamentScopeContractIT 踏襲）。
     */
    private Long insertTournament(Long orgId, String name, Long createdBy) {
        em.createNativeQuery(
                        "INSERT INTO tournaments (organization_id, name, format, sport, "
                                + "win_points, draw_points, loss_points, has_draw, has_sets, "
                                + "has_extra_time, has_penalties, score_unit_label, league_round_type, "
                                + "knockout_legs, visibility, status, version, created_by, created_at, updated_at) "
                                + "VALUES (:orgId, :name, 'LEAGUE', 'SOCCER', 3, 1, 0, 1, 0, 0, 0, '点', 'SINGLE', "
                                + "1, 'PUBLIC', 'OPEN', 0, :createdBy, NOW(), NOW())")
                .setParameter("orgId", orgId)
                .setParameter("name", name)
                .setParameter("createdBy", createdBy)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM tournaments WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertDivision(Long tId, String name) {
        em.createNativeQuery(
                        "INSERT INTO tournament_divisions (tournament_id, name, level, promotion_slots, "
                                + "relegation_slots, playoff_promotion_slots, sort_order, created_at, updated_at) "
                                + "VALUES (:tid, :name, 1, 0, 0, 0, 0, NOW(), NOW())")
                .setParameter("tid", tId)
                .setParameter("name", name)
                .executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM tournament_divisions WHERE name = :name")
                .setParameter("name", name)
                .getSingleResult()).longValue();
    }

    private Long insertParticipant(Long divisionId, Long tmId) {
        em.createNativeQuery(
                        "INSERT INTO tournament_participants (division_id, team_id, status, joined_at) "
                                + "VALUES (:divId, :teamId, 'REGISTERED', NOW())")
                .setParameter("divId", divisionId)
                .setParameter("teamId", tmId)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                        "SELECT MAX(id) FROM tournament_participants WHERE division_id = :divId")
                .setParameter("divId", divisionId)
                .getSingleResult()).longValue();
    }

    private Long insertMatchday(Long divisionId) {
        em.createNativeQuery(
                        "INSERT INTO tournament_matchdays (division_id, name, matchday_number, status, "
                                + "created_at, updated_at) VALUES (:divId, :name, 1, 'SCHEDULED', NOW(), NOW())")
                .setParameter("divId", divisionId)
                .setParameter("name", "第1節" + suffix)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                        "SELECT MAX(id) FROM tournament_matchdays WHERE division_id = :divId")
                .setParameter("divId", divisionId)
                .getSingleResult()).longValue();
    }

    private Long insertMatch(Long matchdayId, Long homeParticipantId, Long awayParticipantId) {
        em.createNativeQuery(
                        "INSERT INTO tournament_matches (matchday_id, match_number, home_participant_id, "
                                + "away_participant_id, result, leg, status, version, created_at, updated_at) "
                                + "VALUES (:mdId, 1, :home, :away, 'PENDING', 1, 'SCHEDULED', 0, NOW(), NOW())")
                .setParameter("mdId", matchdayId)
                .setParameter("home", homeParticipantId)
                .setParameter("away", awayParticipantId)
                .executeUpdate();
        return ((Number) em.createNativeQuery(
                        "SELECT MAX(id) FROM tournament_matches WHERE matchday_id = :mdId")
                .setParameter("mdId", matchdayId)
                .getSingleResult()).longValue();
    }
}
