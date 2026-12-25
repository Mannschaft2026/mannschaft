package com.mannschaft.app.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.chat.ChannelMemberRole;
import com.mannschaft.app.chat.ChannelType;
import com.mannschaft.app.chat.entity.ChatChannelEntity;
import com.mannschaft.app.chat.entity.ChatChannelMemberEntity;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.timeline.PostScopeType;
import com.mannschaft.app.timeline.PostStatus;
import com.mannschaft.app.timeline.PostedAsType;
import com.mannschaft.app.timeline.entity.TimelinePostEntity;
import com.mannschaft.app.timeline.repository.TimelinePostRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 名無しさん第1弾（CMP-261222-2300）試練: 全体検索の作成者絞り込みと作成者表示（AC23・AC11、red 先行）。
 *
 * <p>正本: {@code .claude/campaigns/2026-12-24-nanashi-gungi.md} 改訂4。全体検索 {@code GET /api/v1/search} の
 * {@code authorId} 絞り込みに旧 userId を渡しても、名無しになる行（投稿のスコープに在籍しない作成者の行）は返らない。
 * 結果の {@code author} は名無しの行で id・名前とも null。POST（タイムライン）・THREAD（掲示板スレッド）・
 * MESSAGE（チーム・組織チャンネルのメッセージ）の 3 種別で固定する（各リポジトリの authorId 条件は同じ形）。</p>
 *
 * <p>FULLTEXT はコミット済みの行だけを拾うため、基底 {@link AbstractGlobalSearchIT} の作法どおり fixture を commit する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("名無しさん第1弾 試練: 全体検索の作成者絞り込みと表示（CMP-261222-2300）")
class GlobalSearchNanashiAuthorIT extends AbstractGlobalSearchIT {

    private static final String CONSONANTS = "bcdfghjklmnpqrstvwxz";

    @Autowired private TimelinePostRepository posts;
    @Autowired private JdbcTemplate jdbc;

    private final List<Long> createdPostIds = new ArrayList<>();
    private final List<Long> createdThreadIds = new ArrayList<>();
    private final List<Long> createdChannelIds = new ArrayList<>();
    /** 配下の加盟（team_org_memberships）を作ったチーム。後始末でチームより先に消す。 */
    private final List<Long> affiliatedTeamIds = new ArrayList<>();

    @BeforeEach
    void prepare() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.STATISTICS "
                + "WHERE table_schema = DATABASE() AND table_name = 'timeline_posts' "
                + "AND index_name = 'ft_timeline_posts_content'", Integer.class);
        if (count == null || count == 0) {
            jdbc.execute("ALTER TABLE timeline_posts ADD FULLTEXT INDEX ft_timeline_posts_content (content) "
                    + "WITH PARSER ngram");
        }
        ensureFulltext("bulletin_threads", "ft_bulletin_threads_title_body", "(title, body)");
        ensureFulltext("chat_messages", "ft_msg_body", "(body)");
        StringBuilder sb = new StringBuilder("zn");
        for (int i = 0; i < 8; i++) {
            sb.append(CONSONANTS.charAt(ThreadLocalRandom.current().nextInt(CONSONANTS.length())));
        }
        kw = sb.toString();
    }

    @AfterEach
    void cleanUpPosts() {
        inTx(() -> {
            for (Long id : createdPostIds) {
                em.createNativeQuery("DELETE FROM timeline_posts WHERE id = :id").setParameter("id", id)
                        .executeUpdate();
            }
            for (Long id : createdThreadIds) {
                em.createNativeQuery("DELETE FROM bulletin_threads WHERE id = :id").setParameter("id", id)
                        .executeUpdate();
            }
            for (Long teamId : affiliatedTeamIds) {
                em.createNativeQuery("DELETE FROM team_org_memberships WHERE team_id = :id").setParameter("id", teamId)
                        .executeUpdate();
            }
            for (Long channelId : createdChannelIds) {
                for (String sql : List.of(
                        "DELETE FROM chat_messages WHERE channel_id = :id",
                        "DELETE FROM chat_channel_members WHERE channel_id = :id",
                        "DELETE FROM chat_channels WHERE id = :id")) {
                    em.createNativeQuery(sql).setParameter("id", channelId).executeUpdate();
                }
            }
            return null;
        });
        createdPostIds.clear();
        createdThreadIds.clear();
        createdChannelIds.clear();
        affiliatedTeamIds.clear();
    }

    @Test
    @DisplayName("AC23: 旧 userId を authorId に指定しても、名無しになる行は返らない（在籍者の絞り込みは今どおり）")
    void AC23_旧userIdの作成者絞り込みで名無し行が返らない() throws Exception {
        Long team = publicTeam("名無し検索-" + kw);
        Long viewer = viewer("nanashi-viewer");
        teamMember(viewer, team);
        Long leaver = user("名無し検索の脱退者" + kw);
        teamMember(leaver, team);
        Long stayer = user("名無し検索の在籍者" + kw);
        teamMember(stayer, team);
        Long leftPost = post(team, leaver, kw + " 脱退者の投稿");
        Long stayPost = post(team, stayer, kw + " 在籍者の投稿");
        leave(leaver, team);

        JsonNode byLeaver = search(viewer, Map.of("q", kw, "type", "POST", "authorId", leaver.toString()));
        assertThat(resultIds(byLeaver, "POST")).as("旧 userId から名無しの行へ辿れない").doesNotContain(leftPost);
        assertThat(typeCount(byLeaver, "POST")).as("件数にも数えない").isZero();

        JsonNode byStayer = search(viewer, Map.of("q", kw, "type", "POST", "authorId", stayer.toString()));
        assertThat(resultIds(byStayer, "POST")).as("在籍者の絞り込みは今どおり").containsExactly(stayPost);
    }

    @Test
    @DisplayName("AC23: 絞り込みなしの結果で、名無しの行の author は id・名前・アバターとも null（在籍者は今どおり）")
    void AC23_結果の作成者は名無し() throws Exception {
        Long team = publicTeam("名無し検索表示-" + kw);
        Long viewer = viewer("nanashi-viewer2");
        teamMember(viewer, team);
        String leaverName = "名無し検索表示の脱退者" + kw;
        Long leaver = user(leaverName);
        teamMember(leaver, team);
        Long stayer = user("名無し検索表示の在籍者" + kw);
        teamMember(stayer, team);
        Long leftPost = post(team, leaver, kw + " 脱退者の投稿");
        Long stayPost = post(team, stayer, kw + " 在籍者の投稿");
        leave(leaver, team);

        JsonNode body = search(viewer, kw, "POST");
        JsonNode anonymous = hit(body, leftPost);
        assertThat(anonymous.path("author").path("id").isNull()).as("名無しの行の author.id は null: %s", anonymous)
                .isTrue();
        assertThat(anonymous.path("author").path("displayName").isNull()).isTrue();
        assertThat(anonymous.path("author").path("avatarUrl").isNull()).isTrue();
        assertThat(body.toString()).doesNotContain(leaverName);
        assertThat(hit(body, stayPost).path("author").path("id").asLong()).isEqualTo(stayer);
    }

    @Test
    @DisplayName("AC23(THREAD): 旧 userId の作成者絞り込みで名無しのスレッドは返らず、結果の作成者は id・名前・アバターとも null")
    void AC23_THREAD_名無しの作成者() throws Exception {
        Long team = publicTeam("名無し検索スレ-" + kw);
        Long viewer = viewer("nanashi-thread-viewer");
        teamMember(viewer, team);
        String leaverName = "名無し検索スレの脱退者" + kw;
        Long leaver = user(leaverName);
        teamMember(leaver, team);
        Long stayer = user("名無し検索スレの在籍者" + kw);
        teamMember(stayer, team);
        Long leftThread = thread(team, leaver, kw + " 脱退者のスレ");
        Long stayThread = thread(team, stayer, kw + " 在籍者のスレ");
        leave(leaver, team);

        JsonNode byLeaver = search(viewer, Map.of("q", kw, "type", "THREAD", "authorId", leaver.toString()));
        assertThat(resultIds(byLeaver, "THREAD")).as("旧 userId から名無しの行へ辿れない").doesNotContain(leftThread);
        assertThat(typeCount(byLeaver, "THREAD")).as("件数にも数えない").isZero();
        JsonNode byStayer = search(viewer, Map.of("q", kw, "type", "THREAD", "authorId", stayer.toString()));
        assertThat(resultIds(byStayer, "THREAD")).as("在籍者の絞り込みは今どおり").containsExactly(stayThread);

        JsonNode body = search(viewer, kw, "THREAD");
        assertAnonymous(hit(body, "THREAD", leftThread));
        assertThat(body.toString()).doesNotContain(leaverName);
        assertThat(hit(body, "THREAD", stayThread).path("author").path("id").asLong()).isEqualTo(stayer);
    }

    @Test
    @DisplayName("AC23(MESSAGE): 旧 userId の送信者絞り込みで名無しのメッセージは返らず、結果の送信者は id・名前・アバターとも null")
    void AC23_MESSAGE_名無しの送信者() throws Exception {
        Long team = publicTeam("名無し検索チャ-" + kw);
        Long viewer = viewer("nanashi-message-viewer");
        teamMember(viewer, team);
        String leaverName = "名無し検索チャの脱退者" + kw;
        Long leaver = user(leaverName);
        teamMember(leaver, team);
        Long stayer = user("名無し検索チャの在籍者" + kw);
        teamMember(stayer, team);
        Long channel = teamChannel(team, viewer, leaver, stayer);
        Long leftMessage = message(channel, leaver, kw + " 脱退者の発言");
        Long stayMessage = message(channel, stayer, kw + " 在籍者の発言");
        leave(leaver, team);

        JsonNode byLeaver = search(viewer, Map.of("q", kw, "type", "MESSAGE", "authorId", leaver.toString()));
        assertThat(resultIds(byLeaver, "MESSAGE")).as("旧 userId から名無しの行へ辿れない")
                .doesNotContain(leftMessage);
        assertThat(typeCount(byLeaver, "MESSAGE")).as("件数にも数えない").isZero();
        JsonNode byStayer = search(viewer, Map.of("q", kw, "type", "MESSAGE", "authorId", stayer.toString()));
        assertThat(resultIds(byStayer, "MESSAGE")).as("在籍者の絞り込みは今どおり").containsExactly(stayMessage);

        JsonNode body = search(viewer, kw, "MESSAGE");
        assertAnonymous(hit(body, "MESSAGE", leftMessage));
        assertThat(body.toString()).doesNotContain(leaverName);
        assertThat(hit(body, "MESSAGE", stayMessage).path("author").path("id").asLong()).isEqualTo(stayer);
    }

    @Test
    @DisplayName("AC23/AC25(THREAD): 組織のスレッドは、組織直属・配下チーム経由（R5）の作成者が本名、配下を外れたチーム経由は名無しで、絞り込みの結果と件数もそれに従う")
    void AC23_THREAD_組織直属と配下チーム経由() throws Exception {
        OrgFixture f = orgFixture("スレ");
        Long direct = orgThread(f.org(), f.direct(), kw + " 直属のスレ");
        Long viaStay = orgThread(f.org(), f.viaStay(), kw + " 配下チーム経由のスレ");
        Long viaDetached = orgThread(f.org(), f.viaDetached(), kw + " 外れるチーム経由のスレ");
        assertOrgAuthorship(f, "THREAD", direct, viaStay, viaDetached);
    }

    @Test
    @DisplayName("AC23/AC25(MESSAGE): 組織のチャットは、組織直属・配下チーム経由（R5）の送信者が本名、配下を外れたチーム経由は名無しで、絞り込みの結果と件数もそれに従う")
    void AC23_MESSAGE_組織直属と配下チーム経由() throws Exception {
        OrgFixture f = orgFixture("チャ");
        Long channel = orgChannel(f.org(), f.viewer(), f.direct(), f.viaStay(), f.viaDetached());
        Long direct = message(channel, f.direct(), kw + " 直属の発言");
        Long viaStay = message(channel, f.viaStay(), kw + " 配下チーム経由の発言");
        Long viaDetached = message(channel, f.viaDetached(), kw + " 外れるチーム経由の発言");
        assertOrgAuthorship(f, "MESSAGE", direct, viaStay, viaDetached);
    }

    @Test
    @DisplayName("AC11: タイムライン内検索（/api/v1/timeline/search）でも、名無しの行は user・author の識別子と本名を返さず、在籍者は今どおり")
    void AC11_タイムライン内検索でも名無し() throws Exception {
        Long team = publicTeam("名無しTL検索-" + kw);
        Long viewer = viewer("nanashi-tl-search-viewer");
        teamMember(viewer, team);
        String leaverName = "名無しTL検索の脱退者" + kw;
        Long leaver = user(leaverName);
        teamMember(leaver, team);
        Long stayer = user("名無しTL検索の在籍者" + kw);
        teamMember(stayer, team);
        Long leftPost = post(team, leaver, kw + " 脱退者の投稿");
        Long stayPost = post(team, stayer, kw + " 在籍者の投稿");
        leave(leaver, team);

        String raw = http(get("/api/v1/timeline/search").param("q", kw).param("limit", "50"), viewer)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode data = mapper.readTree(raw).path("data");
        JsonNode anonymous = null;
        JsonNode named = null;
        for (JsonNode p : data) {
            if (p.path("id").asLong() == leftPost) {
                anonymous = p;
            } else if (p.path("id").asLong() == stayPost) {
                named = p;
            }
        }
        assertThat(anonymous).as("検索に名無しの行が出る（応答: %s）", raw).isNotNull();
        assertThat(named).as("検索に在籍者の行が出る").isNotNull();
        assertThat(anonymous.path("user").path("anonymous").asBoolean(false)).as("user.anonymous=true: %s", anonymous)
                .isTrue();
        assertThat(anonymous.path("user").path("id").isNull() || anonymous.path("user").path("id").isMissingNode())
                .isTrue();
        assertThat(anonymous.path("author").path("userId").isNull()
                || anonymous.path("author").path("userId").isMissingNode()).as("author.userId は null").isTrue();
        assertThat(raw).doesNotContain(leaverName);
        assertThat(named.path("user").path("id").asLong()).isEqualTo(stayer);
        assertThat(named.path("user").path("anonymous").asBoolean(true)).isFalse();
    }

    /** 組織・配下に残るチーム・配下を外れるチームと、閲覧者（直属）・直属の作成者・各チーム経由の作成者。 */
    private record OrgFixture(Long org, Long detachedTeam, Long viewer, Long direct, Long viaStay, Long viaDetached,
                              String viaDetachedName) {
    }

    private OrgFixture orgFixture(String label) {
        Long org = publicOrg("名無し検索組織" + label + "-" + kw);
        Long stayTeam = publicTeam("名無し検索配下" + label + "-" + kw);
        Long detachedTeam = publicTeam("名無し検索外れる" + label + "-" + kw);
        affiliate(stayTeam, org);
        affiliate(detachedTeam, org);
        Long viewer = viewer("nanashi-org-" + label);
        orgMember(viewer, org);
        Long direct = user("名無し検索組織直属" + label + kw);
        orgMember(direct, org);
        Long viaStay = user("名無し検索配下経由" + label + kw);
        teamMember(viaStay, stayTeam);
        String viaDetachedName = "名無し検索外れる経由" + label + kw;
        Long viaDetached = user(viaDetachedName);
        teamMember(viaDetached, detachedTeam);
        return new OrgFixture(org, detachedTeam, viewer, direct, viaStay, viaDetached, viaDetachedName);
    }

    /**
     * 配下を外す前は 3 人とも本名で辿れ、外した後は外れたチーム経由の人だけが名無し（絞り込みで返らず件数にも数えない）。
     * 組織直属と、配下に残るチーム経由（R5）は外した後も本名のまま。
     */
    private void assertOrgAuthorship(OrgFixture f, String type, Long direct, Long viaStay, Long viaDetached)
            throws Exception {
        JsonNode before = search(f.viewer(), Map.of("q", kw, "type", type, "authorId", f.viaDetached().toString()));
        assertThat(resultIds(before, type)).as("配下を外す前は配下チーム経由の作成者で辿れる").containsExactly(viaDetached);
        assertThat(typeCount(before, type)).isEqualTo(1);

        detach(f.detachedTeam());

        for (Long[] pair : new Long[][] {{f.direct(), direct}, {f.viaStay(), viaStay}}) {
            JsonNode byAuthor = search(f.viewer(), Map.of("q", kw, "type", type, "authorId", pair[0].toString()));
            assertThat(resultIds(byAuthor, type)).as("組織直属・配下に残るチーム経由は本名のまま辿れる")
                    .containsExactly(pair[1]);
            assertThat(typeCount(byAuthor, type)).isEqualTo(1);
        }
        JsonNode byDetached = search(f.viewer(),
                Map.of("q", kw, "type", type, "authorId", f.viaDetached().toString()));
        assertThat(resultIds(byDetached, type)).as("配下を外れたチーム経由の作成者からは名無しの行へ辿れない").isEmpty();
        assertThat(typeCount(byDetached, type)).as("件数にも数えない").isZero();

        JsonNode all = search(f.viewer(), kw, type);
        assertThat(resultIds(all, type)).as("絞り込みなしでは 3 行とも出る")
                .containsExactlyInAnyOrder(direct, viaStay, viaDetached);
        assertThat(typeCount(all, type)).isEqualTo(3);
        assertThat(hit(all, type, direct).path("author").path("id").asLong()).isEqualTo(f.direct());
        assertThat(hit(all, type, viaStay).path("author").path("id").asLong()).as("R5: 配下チーム経由は本名")
                .isEqualTo(f.viaStay());
        assertAnonymous(hit(all, type, viaDetached));
        assertThat(all.toString()).doesNotContain(f.viaDetachedName());
    }

    private void affiliate(Long teamId, Long orgId) {
        inTx(() -> em.createNativeQuery("INSERT INTO team_org_memberships (team_id, organization_id, status, "
                        + "invited_at, created_at) VALUES (:t, :o, 'ACTIVE', NOW(), NOW())")
                .setParameter("t", teamId).setParameter("o", orgId).executeUpdate());
        affiliatedTeamIds.add(teamId);
    }

    private void detach(Long teamId) {
        inTx(() -> em.createNativeQuery("DELETE FROM team_org_memberships WHERE team_id = :t")
                .setParameter("t", teamId).executeUpdate());
    }

    private Long orgThread(Long orgId, Long authorId, String title) {
        Long id = inTx(() -> {
            BulletinThreadEntity thread = BulletinThreadEntity.builder().scopeType(ScopeType.ORGANIZATION)
                    .scopeId(orgId).authorId(authorId).title(title).body(title).build();
            em.persist(thread);
            em.flush();
            return thread.getId();
        });
        createdThreadIds.add(id);
        return id;
    }

    private Long orgChannel(Long orgId, Long... members) {
        Long id = inTx(() -> {
            ChatChannelEntity channel = ChatChannelEntity.builder().channelType(ChannelType.ORG_PUBLIC)
                    .organizationId(orgId).name("och-" + kw).isPrivate(false).createdBy(members[0]).build();
            em.persist(channel);
            em.flush();
            for (int i = 0; i < members.length; i++) {
                em.persist(ChatChannelMemberEntity.builder().channelId(channel.getId()).userId(members[i])
                        .role(i == 0 ? ChannelMemberRole.OWNER : ChannelMemberRole.MEMBER).build());
            }
            return channel.getId();
        });
        createdChannelIds.add(id);
        return id;
    }

    private static void assertAnonymous(JsonNode hit) {
        assertThat(hit.path("author").path("id").isNull()).as("名無しの行の author.id は null: %s", hit).isTrue();
        assertThat(hit.path("author").path("displayName").isNull()).isTrue();
        assertThat(hit.path("author").path("avatarUrl").isNull()).isTrue();
    }

    private JsonNode hit(JsonNode body, Long id) {
        return hit(body, "POST", id);
    }

    private JsonNode hit(JsonNode body, String type, Long id) {
        for (JsonNode r : body.path("data").path("results")) {
            if (type.equals(r.path("type").asText()) && r.path("id").asLong() == id) {
                return r;
            }
        }
        throw new AssertionError(type + " id=" + id + " が結果に無い（応答: " + body + "）");
    }

    private Long thread(Long teamId, Long authorId, String title) {
        Long id = inTx(() -> {
            BulletinThreadEntity thread = BulletinThreadEntity.builder().scopeType(ScopeType.TEAM).scopeId(teamId)
                    .authorId(authorId).title(title).body(title).build();
            em.persist(thread);
            em.flush();
            return thread.getId();
        });
        createdThreadIds.add(id);
        return id;
    }

    private Long teamChannel(Long teamId, Long... members) {
        Long id = inTx(() -> {
            ChatChannelEntity channel = ChatChannelEntity.builder().channelType(ChannelType.TEAM_PUBLIC)
                    .teamId(teamId).name("ch-" + kw).isPrivate(false).createdBy(members[0]).build();
            em.persist(channel);
            em.flush();
            for (int i = 0; i < members.length; i++) {
                em.persist(ChatChannelMemberEntity.builder().channelId(channel.getId()).userId(members[i])
                        .role(i == 0 ? ChannelMemberRole.OWNER : ChannelMemberRole.MEMBER).build());
            }
            return channel.getId();
        });
        createdChannelIds.add(id);
        return id;
    }

    private Long message(Long channelId, Long senderId, String body) {
        return inTx(() -> {
            ChatMessageEntity message = ChatMessageEntity.builder().channelId(channelId).senderId(senderId)
                    .body(body).build();
            em.persist(message);
            em.flush();
            return message.getId();
        });
    }

    private void ensureFulltext(String table, String index, String columns) {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.STATISTICS "
                + "WHERE table_schema = DATABASE() AND table_name = ? AND index_name = ?", Integer.class, table, index);
        if (count == null || count == 0) {
            jdbc.execute("ALTER TABLE " + table + " ADD FULLTEXT INDEX " + index + " " + columns
                    + " WITH PARSER ngram");
        }
    }

    private Long post(Long teamId, Long userId, String content) {
        Long id = inTx(() -> posts.saveAndFlush(TimelinePostEntity.builder().scopeType(PostScopeType.TEAM)
                .scopeId(teamId).userId(userId).postedAsType(PostedAsType.USER).content(content)
                .status(PostStatus.PUBLISHED).build()).getId());
        createdPostIds.add(id);
        return id;
    }

    private void leave(Long userId, Long teamId) {
        inTx(() -> em.createNativeQuery("UPDATE memberships SET left_at = NOW(), leave_reason = 'SELF' "
                        + "WHERE user_id = :u AND scope_type = 'TEAM' AND scope_id = :t AND left_at IS NULL")
                .setParameter("u", userId).setParameter("t", teamId).executeUpdate());
    }
}
