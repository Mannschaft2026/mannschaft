package com.mannschaft.app.membership.authorship;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.role.entity.InviteTokenEntity;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.schedule.EventType;
import com.mannschaft.app.schedule.MinViewRole;
import com.mannschaft.app.schedule.ScheduleStatus;
import com.mannschaft.app.schedule.ScheduleVisibility;
import com.mannschaft.app.schedule.entity.ScheduleCommentEntity;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.survey.DistributionMode;
import com.mannschaft.app.survey.SurveyStatus;
import com.mannschaft.app.survey.UnrespondedVisibility;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.entity.SurveyTargetEntity;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.PostStatus;
import com.mannschaft.app.timeline.PostedAsType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * 名無しさん第1弾（CMP-261222-2300）試練・骨格: 一覧の SQL 本数が件数によらない（AC8）＋ 名無し判定が面をまたいで一致する。
 *
 * <p>正本: {@code .claude/campaigns/2026-12-24-nanashi-gungi.md} AC8（改訂1 修正・改訂2 N5 補強・改訂4 R5 補強）。
 * 各面の一覧を、投稿者がすべて別人（半数は脱退済み＝名無し）の 1 件と 50 件で叩き、Hibernate 統計の
 * prepare 数が等しいことを固定する。名無しの判定を行ごとに単件で引けば 50 件側だけ増えて落ちる。
 * 1 件と 50 件の比較は、関連データの種類（返信・リアクション・添付なし）を揃え、件数だけを変える。</p>
 *
 * <p>解決部品単体の本数（空集合 0 本／単一種別 最大 2 本／混在 最大 3 本／配下チーム込み 最大 4 本）は、部品が無い今は
 * 参照できないため骨格隊の単体 IT で固定する（本 IT は面の一覧全体の本数を固定する）。</p>
 *
 * <p>横断（AC2・AC4 を面をまたいで同じ人で確かめる）: 同じ脱退者が、タイムライン・掲示板・予定コメント・チャットで
 * 同時に名無しになり、再加入で同時に名前が戻る。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("名無しさん第1弾 試練・骨格: 一覧の SQL 本数と面をまたぐ判定の一致（CMP-261222-2300）")
class NanashiAuthorQueryCountIT extends AbstractMySqlIntegrationTest {

    private static final int LARGE = 50;


    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private String nonce;
    private Long viewerId;

    @BeforeEach
    void setUp() {
        nonce = UUID.randomUUID().toString().substring(0, 8);
        viewerId = user();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    // ═════════════════════════════════════════════════════════════════════
    // AC8: 面ごとの一覧の SQL 本数（1 件と 50 件）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC8: タイムライン（TEAM のみ）のフィードは 1 件と 50 件で SQL 本数が同じ")
    void AC8_タイムラインTEAM() throws Exception {
        assertConstant(n -> {
            Long team = team();
            viewerIn(ScopeType.TEAM, team);
            for (int i = 0; i < n; i++) {
                timelinePost(PostScopeType.TEAM, team, author(ScopeType.TEAM, team, i));
            }
            return "/api/v1/timeline/feed?scopeType=TEAM&scopeId=" + team + "&limit=50";
        }, "data.posts");
    }

    @Test
    @DisplayName("AC8: タイムライン（ORG のみ）のフィードは 1 件と 50 件で SQL 本数が同じ")
    void AC8_タイムラインORG() throws Exception {
        assertConstant(n -> {
            Long org = organization();
            viewerIn(ScopeType.ORGANIZATION, org);
            for (int i = 0; i < n; i++) {
                timelinePost(PostScopeType.ORGANIZATION, org, author(ScopeType.ORGANIZATION, org, i));
            }
            return "/api/v1/timeline/feed?scopeType=ORGANIZATION&scopeId=" + org + "&limit=50";
        }, "data.posts");
    }

    @Test
    @DisplayName("AC8: TEAM と ORG が混在する個人集約フィード（/my）は 2 件（TEAM 1・ORG 1）と 50 件で SQL 本数が同じ")
    void AC8_タイムライン混在() throws Exception {
        // 少数側も TEAM と ORG の投稿を 1 件ずつ持たせ、解決の種別数を揃える（件数だけを変える）
        assertConstant(n -> {
            Long viewer = user();
            viewerId = viewer;
            Long team = team();
            Long org = organization();
            MembershipTestHelper.insertMembership(em, viewer, ScopeType.TEAM, team, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, viewer, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
            timelinePost(PostScopeType.ORGANIZATION, org, author(ScopeType.ORGANIZATION, org, 1));
            for (int i = 1; i < n; i++) {
                if (i % 2 == 1) {
                    timelinePost(PostScopeType.TEAM, team, author(ScopeType.TEAM, team, i));
                } else {
                    timelinePost(PostScopeType.ORGANIZATION, org, author(ScopeType.ORGANIZATION, org, i));
                }
            }
            return "/api/v1/timeline/my?limit=50";
        }, "data.posts", 2);
    }

    @Test
    @DisplayName("AC8: 多数のチーム（50）から各 1 件が並ぶ個人集約フィード（/my）は、2 チームのときと SQL 本数が同じ（スコープ数に依らない）")
    void AC8_タイムライン多数スコープ() throws Exception {
        // 操作可否（isMine / canEdit / canDelete）の在籍・管理者の判定をスコープごとに引けば、50 チーム側だけ増えて落ちる。
        // 各チームの 1 件目は閲覧者本人の投稿（在籍の判定）、残りは他人の投稿（管理者資格の判定）にする。
        assertConstant(n -> {
            Long viewer = user();
            viewerId = viewer;
            for (int i = 0; i < n; i++) {
                Long team = team();
                MembershipTestHelper.insertMembership(em, viewer, ScopeType.TEAM, team, RoleKind.MEMBER);
                timelinePost(PostScopeType.TEAM, team, i == 0 ? viewer : author(ScopeType.TEAM, team, i));
            }
            return "/api/v1/timeline/my?limit=50";
        }, "data.posts", 2);
    }

    @Test
    @DisplayName("AC8: 掲示板のスレッド一覧は 1 件と 50 件で SQL 本数が同じ")
    void AC8_掲示板() throws Exception {
        assertConstant(n -> {
            Long team = team();
            viewerIn(ScopeType.TEAM, team);
            for (int i = 0; i < n; i++) {
                em.persist(BulletinThreadEntity.builder().scopeType(com.mannschaft.app.bulletin.ScopeType.TEAM)
                        .scopeId(team).authorId(author(ScopeType.TEAM, team, i)).title("件数試験" + i).body("本文")
                        .build());
            }
            // size を件数より大きくする（満杯ページだけ件数クエリが走る Spring Data の挙動で差が出ないように）
            return "/api/v1/teams/" + team + "/bulletin/threads?size=100";
        }, "data");
    }

    @Test
    @DisplayName("AC8: 予定コメント一覧は 1 件と 50 件で SQL 本数が同じ")
    void AC8_予定コメント() throws Exception {
        assertConstant(n -> {
            Long team = team();
            viewerIn(ScopeType.TEAM, team);
            ScheduleEntity schedule = ScheduleEntity.builder().teamId(team).title("件数試験")
                    .startAt(LocalDateTime.of(2027, 2, 1, 10, 0)).endAt(LocalDateTime.of(2027, 2, 1, 12, 0))
                    .eventType(EventType.PRACTICE).visibility(ScheduleVisibility.MEMBERS_ONLY)
                    .minViewRole(MinViewRole.MEMBER_PLUS).status(ScheduleStatus.SCHEDULED)
                    .attendanceRequired(false).allowProxyAttendance(true).isProxyAutoAccept(false)
                    .createdBy(viewerId).build();
            em.persist(schedule);
            for (int i = 0; i < n; i++) {
                em.persist(ScheduleCommentEntity.builder().scheduleId(schedule.getId())
                        .userId(author(ScopeType.TEAM, team, i)).body("件数試験" + i).depth(0).build());
            }
            return "/api/v1/schedules/" + schedule.getId() + "/comments?size=50";
        }, "data");
    }

    @Test
    @DisplayName("AC8: チャット（TEAM_PUBLIC）のメッセージ一覧は 1 件と 50 件で SQL 本数が同じ")
    void AC8_チャットTEAM() throws Exception {
        assertConstant(n -> chatChannel(ChannelType.TEAM_PUBLIC, n), "data");
    }

    @Test
    @DisplayName("AC8: チャット（ORG_PUBLIC）のメッセージ一覧は 1 件と 50 件で SQL 本数が同じ")
    void AC8_チャットORG() throws Exception {
        assertConstant(n -> chatChannel(ChannelType.ORG_PUBLIC, n), "data");
    }

    @Test
    @DisplayName("AC8: 招待カードが並ぶチャットのメッセージ一覧は、カード 1 件と 50 件で SQL 本数が同じ（トークン・在籍をまとめて引く）")
    void AC8_チャット招待カード() throws Exception {
        assertConstant(n -> {
            Long team = team();
            viewerIn(ScopeType.TEAM, team);
            ChatChannelEntity channel = ChatChannelEntity.builder().channelType(ChannelType.TEAM_PUBLIC).teamId(team)
                    .name("件数試験").isPrivate(false).createdBy(viewerId).build();
            em.persist(channel);
            em.persist(ChatChannelMemberEntity.builder().channelId(channel.getId()).userId(viewerId)
                    .role(ChannelMemberRole.OWNER).build());
            Long roleId = ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = 'MEMBER'")
                    .getSingleResult()).longValue();
            for (int i = 0; i < n; i++) {
                Long target = user();
                if (i % 2 == 1) {
                    // 半数は承諾済み（JOINED）、残りは承諾待ち（PENDING）
                    MembershipTestHelper.insertMembership(em, target, ScopeType.TEAM, team, RoleKind.MEMBER);
                }
                InviteTokenEntity token = InviteTokenEntity.builder()
                        .tokenHash((UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", ""))
                        .teamId(team).roleId(roleId).expiresAt(LocalDateTime.now().plusDays(7)).usedCount(0)
                        .createdBy(viewerId).targetUserId(target).build();
                em.persist(token);
                em.persist(ChatMessageEntity.builder().channelId(channel.getId()).senderId(viewerId)
                        .messageType("INVITE_CARD").inviteTokenId(token.getId()).body("招待" + i).build());
            }
            return "/api/v1/chat/channels/" + channel.getId() + "/messages?limit=50";
        }, "data");
    }

    @Test
    @DisplayName("AC8: 同一 DM・同一宛先で招待先のチームが異なる招待カードは、カード 1 件と 50 件で SQL 本数が同じ（招待先ごとに照会しない）")
    void AC8_チャット招待カード_異なる招待先チーム() throws Exception {
        assertConstant(n -> inviteCardsInDm(n, true), "data");
    }

    @Test
    @DisplayName("AC8: 同一 DM・同一宛先で招待先の組織が異なる招待カードは、カード 1 件と 50 件で SQL 本数が同じ（招待先ごとに照会しない）")
    void AC8_チャット招待カード_異なる招待先組織() throws Exception {
        assertConstant(n -> inviteCardsInDm(n, false), "data");
    }

    @Test
    @DisplayName("AC8: アンケートの回答者一覧（TARGETED）は 1 件と 50 件で SQL 本数が同じ")
    void AC8_アンケート() throws Exception {
        assertConstant(n -> {
            String slug = "nnq-" + UUID.randomUUID().toString().substring(0, 12);
            Long team = team(slug);
            viewerIn(ScopeType.TEAM, team);
            MembershipTestHelper.insertUserRole(em, viewerId, "ADMIN", team, null);
            SurveyEntity survey = SurveyEntity.builder().scopeType("TEAM").scopeId(team).title("件数試験")
                    .status(SurveyStatus.PUBLISHED).distributionMode(DistributionMode.TARGETED)
                    .unrespondedVisibility(UnrespondedVisibility.CREATOR_AND_ADMIN).createdBy(viewerId).build();
            em.persist(survey);
            for (int i = 0; i < n; i++) {
                em.persist(SurveyTargetEntity.builder().surveyId(survey.getId())
                        .userId(author(ScopeType.TEAM, team, i)).build());
            }
            return "/api/v1/teams/" + slug + "/surveys/" + survey.getId() + "/respondents";
        }, "data");
    }

    @Test
    @DisplayName("AC25/AC8: 組織の判定に配下チームを含めても、組織フィードは 1 件と 50 件で SQL 本数が同じ")
    void AC8_組織の配下チーム込み() throws Exception {
        assertConstant(n -> {
            Long org = organization();
            Long child = team();
            viewerIn(ScopeType.ORGANIZATION, org);
            em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, invited_at, "
                            + "created_at) VALUES (:t, :o, 'ACTIVE', NOW(), NOW())")
                    .setParameter("t", child).setParameter("o", org).executeUpdate();
            for (int i = 0; i < n; i++) {
                // 偶数は配下チームだけに在籍（R5 で本名）、奇数は配下チームを抜けた人（名無し）
                timelinePost(PostScopeType.ORGANIZATION, org, author(ScopeType.TEAM, child, i));
            }
            return "/api/v1/timeline/feed?scopeType=ORGANIZATION&scopeId=" + org + "&limit=50";
        }, "data.posts");
    }

    // ═════════════════════════════════════════════════════════════════════
    // 横断: 同じ人の名無し判定が面をまたいで一致する（AC2・AC4）
    // ═════════════════════════════════════════════════════════════════════

    @Test
    @DisplayName("AC2/AC4 横断: 同じ脱退者が4面すべてで同時に名無しになり、再加入で4面すべて同時に名前が戻る")
    void 横断_四面で判定が一致する() throws Exception {
        Long team = team();
        viewerIn(ScopeType.TEAM, team);
        MembershipTestHelper.insertUserRole(em, viewerId, "ADMIN", team, null);
        Long person = user();
        MembershipTestHelper.insertMembership(em, person, ScopeType.TEAM, team, RoleKind.MEMBER);
        timelinePost(PostScopeType.TEAM, team, person);
        em.persist(BulletinThreadEntity.builder().scopeType(com.mannschaft.app.bulletin.ScopeType.TEAM)
                .scopeId(team).authorId(person).title("横断").body("本文").build());
        ScheduleEntity schedule = ScheduleEntity.builder().teamId(team).title("横断")
                .startAt(LocalDateTime.of(2027, 2, 2, 10, 0)).endAt(LocalDateTime.of(2027, 2, 2, 12, 0))
                .eventType(EventType.PRACTICE).visibility(ScheduleVisibility.MEMBERS_ONLY)
                .minViewRole(MinViewRole.MEMBER_PLUS).status(ScheduleStatus.SCHEDULED).attendanceRequired(false)
                .allowProxyAttendance(true).isProxyAutoAccept(false).createdBy(viewerId).build();
        em.persist(schedule);
        em.persist(ScheduleCommentEntity.builder().scheduleId(schedule.getId()).userId(person).body("横断")
                .depth(0).build());
        ChatChannelEntity channel = ChatChannelEntity.builder().channelType(ChannelType.TEAM_PUBLIC).teamId(team)
                .name("横断").isPrivate(false).createdBy(viewerId).build();
        em.persist(channel);
        em.persist(ChatChannelMemberEntity.builder().channelId(channel.getId()).userId(viewerId)
                .role(ChannelMemberRole.OWNER).build());
        em.persist(ChatMessageEntity.builder().channelId(channel.getId()).senderId(person).body("横断").build());
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :u AND scope_id = :s "
                + "AND scope_type = 'TEAM'").setParameter("u", person).setParameter("s", team).executeUpdate();
        em.flush();
        em.clear();

        List<String> urls = List.of(
                "/api/v1/timeline/feed?scopeType=TEAM&scopeId=" + team + "&limit=50",
                "/api/v1/teams/" + team + "/bulletin/threads?size=50",
                "/api/v1/schedules/" + schedule.getId() + "/comments?size=50",
                "/api/v1/chat/channels/" + channel.getId() + "/messages?limit=50");
        for (String url : urls) {
            String body = fetch(url);
            assertThat(body).as("脱退後は %s に本名が出ない", url).doesNotContain(displayName(person));
            assertThat(body).as("脱退後は %s に名無しの行がある", url).contains("\"anonymous\":true");
        }

        MembershipTestHelper.insertMembership(em, person, ScopeType.TEAM, team, RoleKind.MEMBER);
        em.flush();
        em.clear();
        for (String url : urls) {
            String body = fetch(url);
            assertThat(body).as("再加入後は %s に名前が戻る", url).contains(displayName(person));
            assertThat(body).as("再加入後は %s に名無しの行が無い", url).doesNotContain("\"anonymous\":true");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    /**
     * 1 件側と 50 件側を別スコープに作り、温め（同形の別スコープ 1 回）の後で両方の prepare 数を測って比べる。
     *
     * @param seeder 件数を受け取ってデータを作り、叩く URL を返す
     * @param path   応答の配列の位置（件数の確認用。"data" か "data.posts"）
     */
    private void assertConstant(SeedFunction seeder, String path) throws Exception {
        assertConstant(seeder, path, 1);
    }

    private void assertConstant(SeedFunction seeder, String path, int smallN) throws Exception {
        Long defaultViewer = viewerId;
        String warmUp = seeder.seed(smallN);
        Long warmUpViewer = viewerId;
        viewerId = defaultViewer;
        String small = seeder.seed(smallN);
        Long smallViewer = viewerId;
        viewerId = defaultViewer;
        String large = seeder.seed(LARGE);
        Long largeViewer = viewerId;
        em.flush();
        em.clear();
        viewerId = warmUpViewer;
        fetch(warmUp);

        viewerId = smallViewer;
        long smallCount = measure(small, path, smallN);
        viewerId = largeViewer;
        long largeCount = measure(large, path, LARGE);
        viewerId = defaultViewer;
        assertThat(largeCount).as("SQL 本数 %s件=%s / %s件=%s（名無しの判定を行ごとに引いていないこと）",
                smallN, smallCount, LARGE, largeCount).isEqualTo(smallCount);
    }

    private long measure(String url, String path, int expectedRows) throws Exception {
        em.clear();
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        stats.setStatisticsEnabled(true);
        stats.clear();
        String body = fetch(url);
        long count = stats.getPrepareStatementCount();
        JsonNode rows = objectMapper.readTree(body);
        for (String segment : path.split("\\.")) {
            rows = rows.path(segment);
        }
        assertThat(rows.size()).as("%s の件数", url).isEqualTo(expectedRows);
        return count;
    }

    @FunctionalInterface
    private interface SeedFunction {
        String seed(int n) throws Exception;
    }

    private String fetch(String url) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(viewerId.toString(), null, List.of()));
        MockHttpServletResponse res = mockMvc.perform(get(url)).andReturn().getResponse();
        String body = res.getContentAsString(StandardCharsets.UTF_8);
        assertThat(res.getStatus()).as("GET %s の応答: %s", url, body).isEqualTo(200);
        return body;
    }

    private String chatChannel(ChannelType type, int n) {
        boolean team = type == ChannelType.TEAM_PUBLIC;
        Long scope = team ? team() : organization();
        ScopeType scopeType = team ? ScopeType.TEAM : ScopeType.ORGANIZATION;
        viewerIn(scopeType, scope);
        ChatChannelEntity channel = ChatChannelEntity.builder().channelType(type)
                .teamId(team ? scope : null).organizationId(team ? null : scope)
                .name("件数試験").isPrivate(false).createdBy(viewerId).build();
        em.persist(channel);
        em.persist(ChatChannelMemberEntity.builder().channelId(channel.getId()).userId(viewerId)
                .role(ChannelMemberRole.OWNER).build());
        for (int i = 0; i < n; i++) {
            em.persist(ChatMessageEntity.builder().channelId(channel.getId())
                    .senderId(author(scopeType, scope, i)).body("件数試験" + i).build());
        }
        return "/api/v1/chat/channels/" + channel.getId() + "/messages?limit=50";
    }

    /**
     * 招待カードの実運用の形（2 人の DM に、発行者から同じ宛先への招待カードが並ぶ）で、招待先だけを n 個に分ける。
     * 奇数番の招待先には宛先が既に在籍（JOINED）、偶数番は承諾待ち（PENDING）。招待先の数に比例して照会すれば 50 件側だけ増える。
     *
     * @param n    カード（＝招待先）の数
     * @param team true なら招待先はチーム、false なら組織
     */
    private String inviteCardsInDm(int n, boolean team) {
        Long target = user();
        ChatChannelEntity dm = ChatChannelEntity.builder().channelType(ChannelType.DM).isPrivate(true)
                .createdBy(viewerId).build();
        em.persist(dm);
        em.persist(ChatChannelMemberEntity.builder().channelId(dm.getId()).userId(viewerId)
                .role(ChannelMemberRole.MEMBER).build());
        em.persist(ChatChannelMemberEntity.builder().channelId(dm.getId()).userId(target)
                .role(ChannelMemberRole.MEMBER).build());
        for (int i = 0; i < n; i++) {
            Long scope = team ? team() : organization();
            ScopeType scopeType = team ? ScopeType.TEAM : ScopeType.ORGANIZATION;
            viewerIn(scopeType, scope);
            if (i % 2 == 1) {
                MembershipTestHelper.insertMembership(em, target, scopeType, scope, RoleKind.MEMBER);
            }
            // roles は統合テスト環境では空で、所属の INSERT（MembershipTestHelper）が冪等に seed する。その後で引く
            Long roleId = ((Number) em.createNativeQuery("SELECT id FROM roles WHERE name = 'MEMBER'")
                    .getSingleResult()).longValue();
            InviteTokenEntity token = InviteTokenEntity.builder()
                    .tokenHash((UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", ""))
                    .teamId(team ? scope : null).organizationId(team ? null : scope).roleId(roleId)
                    .expiresAt(LocalDateTime.now().plusDays(7)).usedCount(0)
                    .createdBy(viewerId).targetUserId(target).build();
            em.persist(token);
            em.persist(ChatMessageEntity.builder().channelId(dm.getId()).senderId(viewerId)
                    .messageType("INVITE_CARD").inviteTokenId(token.getId()).body("[招待カード]").build());
        }
        return "/api/v1/chat/channels/" + dm.getId() + "/messages?limit=50";
    }

    /** 投稿者を 1 人作る。偶数番は在籍のまま、奇数番は脱退済み（名無しの行になる）。 */
    private Long author(ScopeType scopeType, Long scopeId, int index) {
        Long id = user();
        MembershipTestHelper.insertMembership(em, id, scopeType, scopeId, RoleKind.MEMBER);
        if (index % 2 == 1) {
            em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :u")
                    .setParameter("u", id).executeUpdate();
        }
        return id;
    }

    private void viewerIn(ScopeType scopeType, Long scopeId) {
        MembershipTestHelper.insertMembership(em, viewerId, scopeType, scopeId, RoleKind.MEMBER);
    }

    private void timelinePost(PostScopeType scopeType, Long scopeId, Long author) {
        em.persist(TimelinePostEntity.builder().scopeType(scopeType).scopeId(scopeId).userId(author)
                .postedAsType(PostedAsType.USER).content("件数試験").status(PostStatus.PUBLISHED).build());
    }

    private String displayName(Long userId) {
        return "名無QC" + userId + "-" + nonce;
    }

    private Long user() {
        UserEntity entity = UserEntity.builder().email("nnqc-" + UUID.randomUUID() + "@example.com")
                .lastName("件数").firstName("試験").displayName("仮").status(UserEntity.UserStatus.ACTIVE)
                .isSearchable(false).locale("ja").timezone("Asia/Tokyo").build();
        em.persist(entity);
        em.flush();
        em.createNativeQuery("UPDATE users SET display_name = :n WHERE id = :id")
                .setParameter("n", displayName(entity.getId())).setParameter("id", entity.getId()).executeUpdate();
        return entity.getId();
    }

    private Long team() {
        return team("nnq-" + UUID.randomUUID().toString().substring(0, 12));
    }

    private Long team(String slug) {
        em.createNativeQuery("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, "
                        + "created_at, updated_at) VALUES ('件数試験', 'PUBLIC', 1, 0, 0, :slug, NOW(), NOW())")
                .setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM teams WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }

    private Long organization() {
        String slug = "nnqo-" + UUID.randomUUID().toString().substring(0, 12);
        em.createNativeQuery("INSERT INTO organizations (name, org_type, visibility, hierarchy_visibility, "
                        + "supporter_enabled, version, slug, created_at, updated_at) "
                        + "VALUES ('件数試験', 'OTHER', 'PUBLIC', 'NONE', 1, 0, :slug, NOW(), NOW())")
                .setParameter("slug", slug).executeUpdate();
        return ((Number) em.createNativeQuery("SELECT id FROM organizations WHERE slug = :slug")
                .setParameter("slug", slug).getSingleResult()).longValue();
    }
}
