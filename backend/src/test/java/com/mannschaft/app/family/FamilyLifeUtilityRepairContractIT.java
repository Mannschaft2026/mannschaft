package com.mannschaft.app.family;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.repository.ChatChannelMemberRepository;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import com.mannschaft.app.family.entity.CoinTossResultEntity;
import com.mannschaft.app.family.entity.DutyRotationEntity;
import com.mannschaft.app.family.entity.TeamAnniversaryEntity;
import com.mannschaft.app.family.repository.CoinTossResultRepository;
import com.mannschaft.app.family.repository.DutyRotationRepository;
import com.mannschaft.app.family.repository.TeamAnniversaryRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.entity.TeamEntity;
import com.mannschaft.app.team.repository.TeamRepository;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.StreamSupport;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mockStatic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261224-0933 家族向け画面の不具合の根治（当番の作成・コイントスの共有・近日の記念日）の受け入れ契約テスト（試練）。
 *
 * <p><b>試験層</b>（TEST_CONVENTION.md §3.1.2）: 基底の MOCK を継承し、実 JWT・実 Security フィルタ・実 MySQL を通す。
 * 共有は「印を付ける短い TX → チャットへの投稿 → 失敗なら別 TX で戻す」段取りなので、テスト全体を
 * {@code @Transactional} で包まず、fixture は別 TX で commit し、{@link #所有fixtureだけ片付ける()} で自分の行だけ消す。</p>
 *
 * <p>送信の失敗（AC-8）は Bean を差し替えず（context を増やさない）、自分のチャンネルへの INSERT だけを拒む
 * トリガーで起こす。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261224-0933 家族向け画面の不具合の根治 契約テスト（試練）")
class FamilyLifeUtilityRepairContractIT extends AbstractMySqlIntegrationTest {

    private static final String TRIGGER = "trg_cmp0933_chat_send_fail";
    private static final String DISPLAY_NAME = "投げる人";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private TeamRepository teams;
    @Autowired private ChatChannelRepository channels;
    @Autowired private ChatChannelMemberRepository channelMembers;
    @Autowired private CoinTossResultRepository coinTosses;
    @Autowired private DutyRotationRepository duties;
    @Autowired private TeamAnniversaryRepository anniversaries;
    @PersistenceContext private EntityManager em;

    private final List<Long> ownedUsers = new ArrayList<>();
    private final List<Long> ownedTeams = new ArrayList<>();
    private final List<Long> ownedChannels = new ArrayList<>();

    private Long teamA;
    private Long teamB;
    private Long admin;
    private Long tosser;
    private Long otherMember;
    private Long supporter;
    private Long teamBMember;

    @BeforeEach
    void fixtureを別TXでコミットする() {
        tx(() -> {
            seedAdminRole();
            teamA = team("家族A");
            teamB = team("家族B");
            admin = user("admin", "管理する人");
            tosser = user("tosser", DISPLAY_NAME);
            otherMember = user("other", "別のメンバー");
            supporter = user("supporter", "サポーター");
            teamBMember = user("team-b", "他チームの人");
            MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamA, null);
            for (Long id : List.of(admin, tosser, otherMember)) {
                MembershipTestHelper.insertMembership(em, id, ScopeType.TEAM, teamA, RoleKind.MEMBER);
            }
            MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, teamA, RoleKind.SUPPORTER);
            MembershipTestHelper.insertMembership(em, teamBMember, ScopeType.TEAM, teamB, RoleKind.MEMBER);
            // 投げる人は両方のチームに在籍する（他チームのチャンネルに参加していても共有先にできないことを確かめるため）
            MembershipTestHelper.insertMembership(em, tosser, ScopeType.TEAM, teamB, RoleKind.MEMBER);
            return null;
        });
    }

    @AfterEach
    void 所有fixtureだけ片付ける() throws Exception {
        SecurityContextHolder.clearContext();
        dropSendFailure();
        for (Long id : ownedChannels) {
            jdbc.update("DELETE FROM chat_messages WHERE channel_id = ?", id);
            jdbc.update("DELETE FROM chat_channel_members WHERE channel_id = ?", id);
            jdbc.update("DELETE FROM chat_channels WHERE id = ?", id);
        }
        for (Long id : ownedTeams) {
            jdbc.update("DELETE FROM coin_toss_results WHERE team_id = ?", id);
            jdbc.update("DELETE FROM duty_rotations WHERE team_id = ?", id);
            jdbc.update("DELETE FROM team_anniversaries WHERE team_id = ?", id);
        }
        for (Long id : ownedUsers) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", id);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", id);
            jdbc.update("DELETE FROM users WHERE id = ?", id);
        }
        for (Long id : ownedTeams) {
            jdbc.update("DELETE FROM teams WHERE id = ?", id);
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // 当番（AC-2・AC-3・AC-4）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest
    @ValueSource(strings = {"DAILY", "WEEKLY"})
    @DisplayName("AC-2: 画面で選べる種別（DAILY / WEEKLY）は、担当メンバーを並べて作成すると 201 で一覧に並び順どおり出る")
    void ac2_日替わりと週替わりは作成できる(String rotationType) throws Exception {
        http(post("/api/v1/teams/{t}/duties", teamA), admin,
                duty(rotationType, Arrays.asList(otherMember, admin)), 201);

        JsonNode list = data(http(get("/api/v1/teams/{t}/duties", teamA), admin, null, 200));
        assertThat(list).hasSize(1);
        assertThat(list.get(0).path("rotationType").asText()).isEqualTo(rotationType);
        assertThat(longs(list.get(0).path("memberOrder"))).containsExactly(otherMember, admin);
    }

    @Test
    @DisplayName("AC-2: 種別に無い MONTHLY は 400 で、保存されない")
    void ac2_月替わりは保存できない() throws Exception {
        http(post("/api/v1/teams/{t}/duties", teamA), admin, duty("MONTHLY", List.of(admin)), 400);
        assertThat(dutyCount()).isZero();
    }

    enum InvalidOrder { 担当者0人, 他チームの利用者, SUPPORTER, null要素, 正しい人と他チームの利用者の混在 }

    private List<Long> invalidOrder(InvalidOrder kind) {
        return switch (kind) {
            case 担当者0人 -> List.of();
            case 他チームの利用者 -> List.of(teamBMember);
            case SUPPORTER -> List.of(supporter);
            case null要素 -> Arrays.asList(admin, null);
            case 正しい人と他チームの利用者の混在 -> List.of(admin, teamBMember);
        };
    }

    @ParameterizedTest
    @EnumSource(InvalidOrder.class)
    @DisplayName("AC-3: 担当者が正式メンバーでない・0人・null の作成は 400 で、保存されない")
    void ac3_不正な担当者での作成は400(InvalidOrder kind) throws Exception {
        MvcResult res = http(post("/api/v1/teams/{t}/duties", teamA), admin, duty("DAILY", invalidOrder(kind)), 400);
        assertThat(dutyCount()).isZero();
        if (kind != InvalidOrder.担当者0人 && kind != InvalidOrder.null要素) {
            assertThat(errorCode(res)).isEqualTo("FAMILY_033");
        }
    }

    @ParameterizedTest
    @EnumSource(InvalidOrder.class)
    @DisplayName("AC-3: 担当者が正式メンバーでない・0人・null の更新は 400 で、担当者は元のまま")
    void ac3_不正な担当者での更新は400(InvalidOrder kind) throws Exception {
        Long id = tx(() -> duties.save(DutyRotationEntity.builder().teamId(teamA).dutyName("ゴミ出し")
                .rotationType(RotationType.DAILY).memberOrder("[" + admin + "]").startDate(LocalDate.of(2026, 1, 1))
                .isEnabled(true).createdBy(admin).build()).getId());

        MvcResult res = http(put("/api/v1/teams/{t}/duties/{id}", teamA, id), admin,
                duty("DAILY", invalidOrder(kind)), 400);

        assertThat(duties.findById(id).orElseThrow().getMemberOrder().replace(" ", "")).isEqualTo("[" + admin + "]");
        if (kind != InvalidOrder.担当者0人 && kind != InvalidOrder.null要素) {
            assertThat(errorCode(res)).isEqualTo("FAMILY_033");
        }
    }

    @Test
    @DisplayName("AC-2: 更新で担当者の並びを変えられる")
    void ac2_更新で並びを変えられる() throws Exception {
        JsonNode created = data(http(post("/api/v1/teams/{t}/duties", teamA), admin,
                duty("DAILY", List.of(admin, otherMember)), 201));
        JsonNode updated = data(http(put("/api/v1/teams/{t}/duties/{id}", teamA, created.path("id").asLong()), admin,
                duty("WEEKLY", List.of(otherMember, admin)), 200));
        assertThat(longs(updated.path("memberOrder"))).containsExactly(otherMember, admin);
        assertThat(updated.path("rotationType").asText()).isEqualTo("WEEKLY");
    }

    @Test
    @DisplayName("AC-4: 一般メンバーの作成は、担当者の検証より先に 403")
    void ac4_一般メンバーの作成は403() throws Exception {
        MvcResult res = http(post("/api/v1/teams/{t}/duties", teamA), otherMember,
                duty("DAILY", List.of(teamBMember)), 403);
        assertThat(errorCode(res)).isEqualTo("COMMON_002");
        assertThat(dutyCount()).isZero();
    }

    // ═════════════════════════════════════════════════════════════════════
    // コイントスの共有（AC-5〜AC-8）
    // ═════════════════════════════════════════════════════════════════════

    @ParameterizedTest
    @EnumSource(value = ChannelType.class, names = {"TEAM_PUBLIC", "TEAM_PRIVATE"})
    @DisplayName("AC-5: 質問ありで共有すると、選んだチャンネルに本人の発言が1件だけ出る")
    void ac5_質問ありの共有(ChannelType type) throws Exception {
        Long channel = channel(type, teamA, false, false, tosser);
        Long toss = toss("今日の晩ご飯は？");

        JsonNode shared = data(share(toss, channel, tosser, 200));

        assertThat(shared.path("id").asLong()).isEqualTo(toss);
        assertThat(shared.path("sharedToChat").asBoolean()).isTrue();
        assertThat(shared.path("result").asText()).isEqualTo("寿司");
        assertThat(isShared(toss)).isTrue();
        assertOnlyMessage(channel, "🪙 投げる人 がコイントス！ Q: 今日の晩ご飯は？ → 寿司 🎉");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("AC-5: 質問が空文字・空白なら、質問なしの文面で出る")
    void ac5_質問が空なら質問なしの文面(String question) throws Exception {
        Long channel = channel(ChannelType.TEAM_PUBLIC, teamA, false, false, tosser);
        share(toss(question), channel, tosser, 200);
        assertOnlyMessage(channel, "🪙 投げる人 がコイントス！ → 寿司 🎉");
    }

    @Test
    @DisplayName("AC-5: 質問なし（null）の共有の文面")
    void ac5_質問なしの共有() throws Exception {
        Long channel = channel(ChannelType.TEAM_PUBLIC, teamA, false, false, tosser);
        share(toss(null), channel, tosser, 200);
        assertOnlyMessage(channel, "🪙 投げる人 がコイントス！ → 寿司 🎉");
    }

    @Test
    @DisplayName("AC-6: 共有済みをもう一度共有すると 409 で、投稿は1件のまま")
    void ac6_再共有は409() throws Exception {
        Long channel = channel(ChannelType.TEAM_PUBLIC, teamA, false, false, tosser);
        Long another = channel(ChannelType.TEAM_PUBLIC, teamA, false, false, tosser);
        Long toss = toss(null);
        share(toss, channel, tosser, 200);

        assertThat(errorCode(share(toss, channel, tosser, 409))).isEqualTo("FAMILY_009");
        assertThat(errorCode(share(toss, another, tosser, 409))).isEqualTo("FAMILY_009");

        assertThat(messageCount(channel)).isEqualTo(1);
        assertThat(messageCount(another)).isZero();
    }

    @Test
    @DisplayName("AC-6: 同じ結果を同時に2回共有しても、成功は1つ・投稿は1件")
    void ac6_並行共有でも投稿は1件() throws Exception {
        Long channel = channel(ChannelType.TEAM_PUBLIC, teamA, false, false, tosser);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 1; round <= 5; round++) {
                Long toss = toss(null);
                CyclicBarrier start = new CyclicBarrier(2);
                List<Future<Integer>> results = new ArrayList<>();
                for (int i = 0; i < 2; i++) {
                    MockHttpServletRequestBuilder request = shareRequest(toss, channel, tosser);
                    results.add(pool.submit(() -> {
                        start.await(10, TimeUnit.SECONDS);
                        return mvc.perform(request).andReturn().getResponse().getStatus();
                    }));
                }
                List<Integer> statuses = new ArrayList<>();
                for (Future<Integer> result : results) {
                    statuses.add(result.get(30, TimeUnit.SECONDS));
                }
                assertThat(statuses).as("%d 回目", round).containsExactlyInAnyOrder(200, 409);
                assertThat(messageCount(channel)).as("%d 回目の投稿数", round).isEqualTo(round);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    enum RejectedTarget { 他チームのチャンネル, アーカイブ済み, 未参加, 問い合わせ, DM, グループDM, 削除済み, 存在しない }

    @ParameterizedTest
    @EnumSource(RejectedTarget.class)
    @DisplayName("AC-7: 共有できないチャンネルは、理由を問わず一律 404 FAMILY_034 で、未共有のまま・投稿なし")
    void ac7_共有できないチャンネルは404(RejectedTarget kind) throws Exception {
        Long channel = switch (kind) {
            case 他チームのチャンネル -> channel(ChannelType.TEAM_PUBLIC, teamB, false, false, tosser);
            case アーカイブ済み -> channel(ChannelType.TEAM_PUBLIC, teamA, true, false, tosser);
            case 未参加 -> channel(ChannelType.TEAM_PUBLIC, teamA, false, false, otherMember);
            case 問い合わせ -> channel(ChannelType.TEAM_PRIVATE, teamA, false, true, tosser);
            case DM -> channel(ChannelType.DM, null, false, false, tosser, otherMember);
            case グループDM -> channel(ChannelType.GROUP_DM, null, false, false, tosser, otherMember);
            case 削除済み -> {
                Long id = channel(ChannelType.TEAM_PUBLIC, teamA, false, false, tosser);
                jdbc.update("UPDATE chat_channels SET deleted_at = NOW() WHERE id = ?", id);
                yield id;
            }
            case 存在しない -> 999_999_999L;
        };
        Long toss = toss(null);

        MvcResult res = share(toss, channel, tosser, 404);

        assertThat(errorCode(res)).isEqualTo("FAMILY_034");
        assertThat(isShared(toss)).isFalse();
        assertThat(messageCount(channel)).isZero();
    }

    @Test
    @DisplayName("AC-7: channelId が無い・null の共有は 400 で、未共有のまま")
    void ac7_channelIdなしは400() throws Exception {
        Long toss = toss(null);
        Map<String, Object> nullChannel = new LinkedHashMap<>();
        nullChannel.put("channelId", null);
        http(post("/api/v1/teams/{t}/coin-toss/{id}/share", teamA, toss), tosser, Map.of(), 400);
        http(post("/api/v1/teams/{t}/coin-toss/{id}/share", teamA, toss), tosser, nullChannel, 400);
        assertThat(isShared(toss)).isFalse();
    }

    @Test
    @DisplayName("AC-7: 実行者以外の共有は、共有先に参加していても 403 FAMILY_010 で投稿なし")
    void ac7_実行者以外は403() throws Exception {
        Long channel = channel(ChannelType.TEAM_PUBLIC, teamA, false, false, tosser, otherMember, admin);
        Long toss = toss(null);
        for (Long actor : List.of(otherMember, admin)) {
            assertThat(errorCode(share(toss, channel, actor, 403))).isEqualTo("FAMILY_010");
        }
        assertThat(isShared(toss)).isFalse();
        assertThat(messageCount(channel)).isZero();
    }

    @Test
    @DisplayName("AC-8: チャットへの送信が失敗したら成功扱いにせず未共有へ戻り、直ったあとに共有できる")
    void ac8_送信失敗で未共有に戻る() throws Exception {
        Long channel = channel(ChannelType.TEAM_PUBLIC, teamA, false, false, tosser);
        Long toss = toss(null);
        installSendFailure(channel);

        int status = mvc.perform(shareRequest(toss, channel, tosser)).andReturn().getResponse().getStatus();

        assertThat(status).isGreaterThanOrEqualTo(400);
        assertThat(isShared(toss)).isFalse();
        assertThat(messageCount(channel)).isZero();

        dropSendFailure();
        share(toss, channel, tosser, 200);
        assertThat(isShared(toss)).isTrue();
        assertThat(messageCount(channel)).isEqualTo(1);
    }

    // ═════════════════════════════════════════════════════════════════════
    // 近日の記念日（AC-10・AC-11）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC-10: 基準日 12/23 で、翌年 1/3 に来る毎年の記念日が返る（年またぎ）")
    void ac10_年末に翌年の記念日が返る() throws Exception {
        anniversary("年始の記念日", LocalDate.of(2015, 1, 3), true);
        assertThat(upcoming(LocalDate.of(2026, 12, 23))).containsExactly("年始の記念日");
    }

    @Test
    @DisplayName("AC-11: 当日と30日後は返り、31日後と前日は返らない（毎年・年またぎ）")
    void ac11_窓の両端_毎年() throws Exception {
        anniversary("前日", LocalDate.of(2010, 12, 22), true);
        anniversary("当日", LocalDate.of(2010, 12, 23), true);
        anniversary("30日後", LocalDate.of(2010, 1, 22), true);
        anniversary("31日後", LocalDate.of(2010, 1, 23), true);
        assertThat(upcoming(LocalDate.of(2026, 12, 23))).containsExactly("当日", "30日後");
    }

    @Test
    @DisplayName("AC-11: 繰り返さない記念日はその日付だけで判定する（当日・30日後は返り、過去・31日後・翌年は返らない）")
    void ac11_繰り返さない記念日() throws Exception {
        anniversary("過去の単発（同じ月日の前年）", LocalDate.of(2025, 12, 25), false);
        anniversary("前日の単発", LocalDate.of(2026, 12, 22), false);
        anniversary("当日の単発", LocalDate.of(2026, 12, 23), false);
        anniversary("30日後の単発", LocalDate.of(2027, 1, 22), false);
        anniversary("31日後の単発", LocalDate.of(2027, 1, 23), false);
        anniversary("翌々年の単発", LocalDate.of(2028, 1, 3), false);
        assertThat(upcoming(LocalDate.of(2026, 12, 23))).containsExactly("当日の単発", "30日後の単発");
    }

    @Test
    @DisplayName("AC-11: 12/31 と 1/1 の境目。次に来る日の順（登録した年月日の順ではない）に並ぶ")
    void ac11_年の境目と並び順() throws Exception {
        anniversary("元日", LocalDate.of(2001, 1, 1), true);
        anniversary("1月5日の単発", LocalDate.of(2027, 1, 5), false);
        anniversary("大みそか", LocalDate.of(2020, 12, 31), true);
        assertThat(upcoming(LocalDate.of(2026, 12, 31))).containsExactly("大みそか", "元日", "1月5日の単発");
        assertThat(upcoming(LocalDate.of(2027, 1, 1))).containsExactly("元日", "1月5日の単発");
    }

    @Test
    @DisplayName("AC-11: 2/29 の毎年の記念日は、平年は 2/28、うるう年は 2/29 に来る")
    void ac11_うるう日() throws Exception {
        anniversary("うるう日", LocalDate.of(2024, 2, 29), true);
        assertThat(upcoming(LocalDate.of(2027, 2, 28))).as("平年の 2/28 は当日").containsExactly("うるう日");
        assertThat(upcoming(LocalDate.of(2027, 3, 1))).as("平年の 3/1 は過ぎている").isEmpty();
        assertThat(upcoming(LocalDate.of(2027, 1, 28))).as("平年の31日前").isEmpty();
        assertThat(upcoming(LocalDate.of(2028, 2, 29))).as("うるう年の当日").containsExactly("うるう日");
        assertThat(upcoming(LocalDate.of(2028, 1, 29))).as("うるう年の31日前").isEmpty();
    }

    @Test
    @DisplayName("AC-11: 削除済み・他チームの記念日は返らない")
    void ac11_削除済みと他チームは返らない() throws Exception {
        Long deleted = anniversary("削除済み", LocalDate.of(2010, 1, 3), true);
        jdbc.update("UPDATE team_anniversaries SET deleted_at = NOW() WHERE id = ?", deleted);
        tx(() -> anniversaries.save(TeamAnniversaryEntity.builder().teamId(teamB).name("他チーム")
                .date(LocalDate.of(2010, 1, 3)).repeatAnnually(true).createdBy(teamBMember).build()));
        assertThat(upcoming(LocalDate.of(2026, 12, 23))).isEmpty();
    }

    @Test
    @DisplayName("AC-11: 近日の記念日の「今日」は利用者のタイムゾーンで決まる（同じ瞬間でも返る・返らないが変わる）")
    void ac11_今日は利用者のタイムゾーンで決まる() throws Exception {
        jdbc.update("UPDATE users SET timezone = 'America/Los_Angeles' WHERE id = ?", admin);
        anniversary("12/23の記念日", LocalDate.of(2010, 12, 23), true);
        anniversary("1/23の記念日", LocalDate.of(2010, 1, 23), true);
        // ロサンゼルスは 12/23 09:00、東京は 12/24 02:00
        Instant now = Instant.parse("2026-12-23T17:00:00Z");

        assertThat(upcomingAt(now, admin)).as("ロサンゼルスでは 12/23 が当日、1/23 は31日後")
                .containsExactly("12/23の記念日");
        assertThat(upcomingAt(now, otherMember)).as("東京では 12/23 は過ぎ、1/23 は30日後")
                .containsExactly("1/23の記念日");
    }

    // ═════════════════════════════════════════════════════════════════════
    // helpers
    // ═════════════════════════════════════════════════════════════════════

    /** 呼び出しスレッドの {@code LocalDate.now(..)} だけを固定し、実 API・実 SQL で近日の記念日を取る。 */
    private List<String> upcoming(LocalDate today) throws Exception {
        MvcResult res;
        try (var clock = mockStatic(LocalDate.class, call ->
                "now".equals(call.getMethod().getName()) ? today : call.callRealMethod())) {
            res = http(get("/api/v1/teams/{t}/anniversaries/upcoming", teamA), otherMember, null, 200);
        }
        return names(res);
    }

    /** 瞬間だけを固定し、{@code LocalDate.now(zone)} が渡されたゾーンの日付を返すようにして近日の記念日を取る。 */
    private List<String> upcomingAt(Instant now, Long actor) throws Exception {
        MvcResult res;
        try (var clock = mockStatic(LocalDate.class, call -> {
            if (!"now".equals(call.getMethod().getName())) {
                return call.callRealMethod();
            }
            Object[] args = call.getArguments();
            ZoneId zone = args.length == 1 && args[0] instanceof ZoneId given ? given : ZoneId.systemDefault();
            return now.atZone(zone).toLocalDate();
        })) {
            res = http(get("/api/v1/teams/{t}/anniversaries/upcoming", teamA), actor, null, 200);
        }
        return names(res);
    }

    private List<String> names(MvcResult res) throws Exception {
        return StreamSupport.stream(data(res).spliterator(), false).map(n -> n.path("name").asText()).toList();
    }

    private Long anniversary(String name, LocalDate date, boolean annually) {
        return tx(() -> anniversaries.save(TeamAnniversaryEntity.builder().teamId(teamA).name(name).date(date)
                .repeatAnnually(annually).createdBy(otherMember).build()).getId());
    }

    private Map<String, Object> duty(String rotationType, List<Long> memberOrder) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("dutyName", "お風呂掃除");
        body.put("rotationType", rotationType);
        body.put("memberOrder", memberOrder);
        body.put("startDate", "2026-12-24");
        return body;
    }

    private long dutyCount() {
        return duties.countByTeamIdAndDeletedAtIsNull(teamA);
    }

    private Long toss(String question) {
        return tx(() -> coinTosses.save(CoinTossResultEntity.builder().teamId(teamA).userId(tosser)
                .mode(CoinTossMode.CUSTOM).options("[\"カレー\",\"寿司\"]").resultIndex(1).question(question)
                .build()).getId());
    }

    private boolean isShared(Long tossId) {
        return Boolean.TRUE.equals(coinTosses.findById(tossId).orElseThrow().getSharedToChat());
    }

    private Long channel(ChannelType type, Long teamId, boolean archived, boolean inquiry, Long... members) {
        return tx(() -> {
            Long id = channels.save(ChatChannelEntity.builder().channelType(type).teamId(teamId).name("共有先")
                    .isArchived(archived).isInquiryChannel(inquiry).createdBy(admin).build()).getId();
            ownedChannels.add(id);
            for (Long member : members) {
                channelMembers.save(ChatChannelMemberEntity.builder().channelId(id).userId(member)
                        .role(ChannelMemberRole.MEMBER).build());
            }
            return id;
        });
    }

    private int messageCount(Long channelId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM chat_messages WHERE channel_id = ?", Integer.class, channelId);
    }

    private void assertOnlyMessage(Long channelId, String body) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT sender_id, posted_as_subject_type, parent_id, body FROM chat_messages WHERE channel_id = ?", channelId);
        assertThat(rows).hasSize(1);
        assertThat(((Number) rows.get(0).get("sender_id")).longValue()).isEqualTo(tosser);
        assertThat(rows.get(0).get("posted_as_subject_type")).hasToString("USER");
        assertThat(rows.get(0).get("parent_id")).isNull();
        assertThat(rows.get(0).get("body")).isEqualTo(body);
    }

    private MvcResult share(Long tossId, Long channelId, Long actor, int expectedStatus) throws Exception {
        return http(post("/api/v1/teams/{t}/coin-toss/{id}/share", teamA, tossId), actor,
                Map.of("channelId", channelId), expectedStatus);
    }

    private MockHttpServletRequestBuilder shareRequest(Long tossId, Long channelId, Long actor) throws Exception {
        return auth(post("/api/v1/teams/{t}/coin-toss/{id}/share", teamA, tossId), actor)
                .contentType(MediaType.APPLICATION_JSON)
                .content(mapper.writeValueAsString(Map.of("channelId", channelId)));
    }

    /** 自分のチャンネルへのメッセージ INSERT だけを拒む。トリガーの作成は root で行う（共有コンテナなので必ず消す）。 */
    private void installSendFailure(Long channelId) throws Exception {
        asRoot("DROP TRIGGER IF EXISTS " + TRIGGER);
        asRoot("CREATE TRIGGER " + TRIGGER + " BEFORE INSERT ON chat_messages FOR EACH ROW BEGIN IF NEW.channel_id = "
                + channelId + " THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'CMP0933 injected failure'; END IF; END");
    }

    private void dropSendFailure() throws Exception {
        asRoot("DROP TRIGGER IF EXISTS " + TRIGGER);
    }

    private static void asRoot(String sql) throws Exception {
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             Statement statement = root.createStatement()) {
            statement.execute(sql);
        }
    }

    private MvcResult http(MockHttpServletRequestBuilder request, Long actor, Object body, int expectedStatus)
            throws Exception {
        auth(request, actor);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
        }
        MvcResult res = mvc.perform(request).andReturn();
        assertThat(res.getResponse().getStatus())
                .as("HTTP status: " + res.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .isEqualTo(expectedStatus);
        return res;
    }

    private MockHttpServletRequestBuilder auth(MockHttpServletRequestBuilder request, Long actor) {
        return request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("MEMBER")));
    }

    private JsonNode body(MvcResult result) throws Exception {
        return mapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode data(MvcResult result) throws Exception {
        return body(result).path("data");
    }

    private String errorCode(MvcResult result) throws Exception {
        return body(result).path("error").path("code").asText();
    }

    private static List<Long> longs(JsonNode array) {
        return StreamSupport.stream(array.spliterator(), false).map(JsonNode::asLong).toList();
    }

    /** ADMIN は priority=2 で先に入れる（MembershipTestHelper の自動補完は priority=99 で管理者判定に届かない）。 */
    private void seedAdminRole() {
        em.createNativeQuery("INSERT INTO roles (name, display_name, priority, is_system, created_at, updated_at) "
                + "SELECT 'ADMIN', '管理者', 2, 0, NOW(), NOW() FROM DUAL "
                + "WHERE NOT EXISTS (SELECT 1 FROM roles WHERE name = 'ADMIN')").executeUpdate();
    }

    private Long user(String label, String displayName) {
        Long id = users.save(UserEntity.builder()
                .email("cmp0933-" + label + "-" + UUID.randomUUID().toString().substring(0, 8) + "@example.com")
                .lastName("試練").firstName(label).displayName(displayName).isSearchable(false)
                .status(UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo").build()).getId();
        ownedUsers.add(id);
        return id;
    }

    private Long team(String name) {
        Long id = teams.save(TeamEntity.builder().slug("cmp0933-" + UUID.randomUUID().toString().substring(0, 8))
                .name(name).visibility(TeamEntity.Visibility.PUBLIC).supporterEnabled(true).build()).getId();
        ownedTeams.add(id);
        return id;
    }

    private <T> T tx(Supplier<T> work) {
        return new TransactionTemplate(txManager).execute(status -> work.get());
    }
}
