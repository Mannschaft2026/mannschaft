package com.mannschaft.app.search;

import com.fasterxml.jackson.databind.JsonNode;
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

/**
 * 名無しさん第1弾（CMP-261222-2300）試練: 全体検索の作成者絞り込みと作成者表示（AC23・AC11、red 先行）。
 *
 * <p>正本: {@code .claude/campaigns/2026-12-24-nanashi-gungi.md} 改訂4。全体検索 {@code GET /api/v1/search} の
 * {@code authorId} 絞り込みに旧 userId を渡しても、名無しになる行（投稿のスコープに在籍しない作成者の行）は返らない。
 * 結果の {@code author} は名無しの行で id・名前とも null。ここでは POST（タイムライン）種別で固定する
 * （THREAD・MESSAGE も同じ規則。各リポジトリの authorId 条件は同じ形）。</p>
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

    @BeforeEach
    void prepare() {
        Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.STATISTICS "
                + "WHERE table_schema = DATABASE() AND table_name = 'timeline_posts' "
                + "AND index_name = 'ft_timeline_posts_content'", Integer.class);
        if (count == null || count == 0) {
            jdbc.execute("ALTER TABLE timeline_posts ADD FULLTEXT INDEX ft_timeline_posts_content (content) "
                    + "WITH PARSER ngram");
        }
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
            return null;
        });
        createdPostIds.clear();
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

    private JsonNode hit(JsonNode body, Long id) {
        for (JsonNode r : body.path("data").path("results")) {
            if ("POST".equals(r.path("type").asText()) && r.path("id").asLong() == id) {
                return r;
            }
        }
        throw new AssertionError("POST id=" + id + " が結果に無い（応答: " + body + "）");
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
