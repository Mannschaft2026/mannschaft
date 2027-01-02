package com.mannschaft.app.cms.publication;

import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.cms.entity.BlogPostPublicationRequestMediaEntity;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261207-0834 掲載申請の承認・却下の API 契約（試練）。
 *
 * <p>軍議 AC の D（承認）・E（却下）。審査の門は「認可 → version → 状態」の順（AC-75）。ロール横断は
 * ADMIN・DEPUTY の MANAGE_CONTENT 有無・MEMBER・申請者本人・SUPPORTER・部外者・SYSTEM_ADMIN 単独・他スコープの管理者。
 * 予約公開バッチの時刻境界（AC-28a・28c）はトランザクションを持たない {@code BlogPublicationScheduleIT}、
 * 直接記事との閲覧の差分（AC-23b〜d・28b）は {@code BlogPublicationVisibilityDiffIT}。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 掲載申請の承認・却下（試練）")
class BlogPublicationRequestReviewIT extends BlogPublicationItSupport {

    @Override
    protected boolean requiresCommittedSoccerTeam() {
        return true;
    }


    private UUID pendingToSoccer(long postId) {
        return pendingRequest(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
    }

    private UUID freshPending() {
        return pendingToSoccer(personalPost(c.yamada));
    }

    private void setRequestVersion(UUID id, int version) {
        inTx(() -> {
            em.createNativeQuery("UPDATE blog_post_publication_requests SET version = :v WHERE id = :id")
                    .setParameter("v", version).setParameter("id", bin(id)).executeUpdate();
            em.flush();
            em.clear();
        });
    }

    // ═════════════════════════════════════════════════════════════════════
    // D. 承認の成功と写しの形
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("D. 承認の成功と写しの形")
    class ApproveAccepted {

        @Test
        @DisplayName("AC-22: 部長が {version:1, visibility:PUBLIC} で承認すると 200、申請は APPROVED・reviewer=部長・version=2、写しはスナップショットで team_id・author_id=山田・source_post_id・publication_request_id・PUBLISHED")
        void ac22_承認と写しの行() throws Exception {
            long postId = personalPost(c.yamada, PostStatus.PUBLISHED, Visibility.PUBLIC,
                    LocalDateTime.now().minusDays(1), "審査の題名", "審査の本文", "審査の要約", null);
            UUID id = pendingToSoccer(postId);

            assertThat(outcome(approve(c.bucho, id, approveBody(1, "PUBLIC")))).isEqualTo("200");

            Map<String, Object> r = requestRow(id);
            assertThat(r.get("status")).isEqualTo("APPROVED");
            assertThat(((Number) r.get("reviewer_id")).longValue()).isEqualTo(c.bucho);
            assertThat(r.get("reviewed_at")).isNotNull();
            assertThat(r.get("approved_visibility")).isEqualTo("PUBLIC");
            assertThat(((Number) r.get("version")).intValue()).isEqualTo(2);
            Map<String, Object> copy = liveTeamCopy(postId, c.soccer);
            assertThat(copy).isNotNull();
            assertThat(copy.get("organization_id")).isNull();
            assertThat(copy.get("user_id")).isNull();
            assertThat(copy.get("social_profile_id")).isNull();
            assertThat(((Number) copy.get("author_id")).longValue()).isEqualTo(c.yamada);
            assertThat(copy.get("post_type")).isEqualTo("BLOG");
            assertThat(((Number) copy.get("source_post_id")).longValue()).isEqualTo(postId);
            assertThat(uuid(copy.get("publication_request_id"))).isEqualTo(id);
            assertThat(copy.get("title")).isEqualTo(r.get("snapshot_title"));
            assertThat(copy.get("body")).isEqualTo(r.get("snapshot_body"));
            assertThat(copy.get("excerpt")).isEqualTo(r.get("snapshot_excerpt"));
            assertThat(copy.get("cover_image_url")).isEqualTo(r.get("snapshot_cover_image_url"));
            assertThat(copy.get("visibility")).isEqualTo("PUBLIC");
            assertThat(copy.get("status")).isEqualTo("PUBLISHED");
        }

        @Test
        @DisplayName("AC-15b: 部長が自分で申請した記事を部長自身が承認すると 200 で写しができる")
        void ac15b_自己承認() throws Exception {
            long postId = personalPost(c.bucho);
            UUID id = pendingRequest(postId, c.bucho, c.soccer, null, Visibility.MEMBERS_ONLY);
            assertThat(outcome(approve(c.bucho, id, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
            assertThat(liveTeamCopy(postId, c.soccer)).isNotNull();
        }

        @Test
        @DisplayName("AC-23a: 写しの slug は掲載先で一意に自動で付き、サッカー部に同じ slug があれば別の slug になる（500 にしない）")
        void ac23a_slugの衝突() throws Exception {
            long postId = personalPost(c.yamada);
            String personalSlug = String.valueOf(postRow(postId).get("slug"));
            long teamPost = scopePost(c.soccer, null, c.bucho, PostStatus.PUBLISHED, Visibility.PUBLIC,
                    LocalDateTime.now().minusDays(1));
            inTx(() -> {
                em.createNativeQuery("UPDATE blog_posts SET slug = :s WHERE id = :id")
                        .setParameter("s", personalSlug).setParameter("id", teamPost).executeUpdate();
                em.flush();
            });
            UUID id = pendingToSoccer(postId);

            assertThat(outcome(approve(c.bucho, id, approveBody(1, "PUBLIC")))).isEqualTo("200");
            Map<String, Object> copy = liveTeamCopy(postId, c.soccer);
            assertThat(copy.get("slug")).isNotNull().isNotEqualTo(personalSlug);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM blog_posts WHERE team_id = ? AND slug = ? "
                    + "AND deleted_at IS NULL", Long.class, c.soccer, copy.get("slug"))).isEqualTo(1);
        }

        @Test
        @DisplayName("AC-24: 副部長A（MANAGE_CONTENT あり）も承認できる")
        void ac24_副部長Aは承認できる() throws Exception {
            UUID id = freshPending();
            assertThat(outcome(approve(c.deputyA, id, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
            assertThat(requestStatus(id)).isEqualTo("APPROVED");
        }

        @Test
        @DisplayName("AC-31: 承認でできた写しは ranchPublicationHistorical=true で、牧場の witness・outbox 行を作らない")
        void ac31_牧場の対象外() throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = pendingToSoccer(postId);
            flush();
            long witnesses = jdbc.queryForObject("SELECT COUNT(*) FROM blog_ranch_witnesses", Long.class);
            long outboxes = jdbc.queryForObject("SELECT COUNT(*) FROM blog_ranch_outboxes", Long.class);

            assertThat(outcome(approve(c.bucho, id, approveBody(1, "PUBLIC")))).isEqualTo("200");

            Map<String, Object> copy = liveTeamCopy(postId, c.soccer);
            assertThat(flag(copy.get("is_ranch_publication_historical"))).isTrue();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM blog_ranch_witnesses", Long.class)).isEqualTo(witnesses);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM blog_ranch_outboxes", Long.class)).isEqualTo(outboxes);
        }

        @Test
        @DisplayName("AC-32: 写しは cross_post_to_timeline=false・タイムライン投稿なし・タグなし・シリーズなし、allow_comments と public_visible は列の既定値")
        void ac32_写しが持たない項目() throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = pendingToSoccer(postId);
            assertThat(outcome(approve(c.bucho, id, approveBody(1, "PUBLIC")))).isEqualTo("200");
            Map<String, Object> copy = liveTeamCopy(postId, c.soccer);
            assertThat(flag(copy.get("cross_post_to_timeline"))).isFalse();
            assertThat(copy.get("timeline_post_id")).isNull();
            assertThat(copy.get("series_id")).isNull();
            assertThat(flag(copy.get("allow_comments"))).isFalse();
            assertThat(flag(copy.get("public_visible"))).isTrue();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM blog_post_tags WHERE blog_post_id = ?", Long.class,
                    copy.get("id"))).isZero();
        }

        @Test
        @DisplayName("AC-73: 写しの author_real_name_snapshot は承認時点の掲載先の設定と申請者で決まる（サッカー部は山田さんの本名・協会は NULL）。再申請の承認でも取り直す")
        void ac73_実名スナップショット() throws Exception {
            long postId = personalPost(c.yamada);
            UUID soccer = pendingToSoccer(postId);
            UUID assoc = pendingRequest(postId, c.yamada, null, c.association, Visibility.MEMBERS_ONLY);
            assertThat(outcome(approve(c.bucho, soccer, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
            assertThat(outcome(approve(c.kaicho, assoc, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");

            String snapshot = String.valueOf(liveTeamCopy(postId, c.soccer).get("author_real_name_snapshot"));
            assertThat(snapshot).contains("山田").contains("花子").doesNotContain("部長");
            Map<String, Object> assocCopy = jdbc.queryForMap("SELECT * FROM blog_posts WHERE source_post_id = ? "
                    + "AND organization_id = ? AND deleted_at IS NULL", postId, c.association);
            assertThat(assocCopy.get("author_real_name_snapshot")).isNull();

            inTx(() -> {
                em.createNativeQuery("UPDATE users SET last_name = '山本' WHERE id = :id")
                        .setParameter("id", c.yamada).executeUpdate();
                em.flush();
            });
            UUID again = pendingToSoccer(postId);
            assertThat(outcome(approve(c.bucho, again, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
            assertThat(String.valueOf(liveTeamCopy(postId, c.soccer).get("author_real_name_snapshot")))
                    .contains("山本");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // D. 承認の拒否（認可 → version → 状態）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("D. 承認の拒否")
    class ApproveRejected {

        @Test
        @DisplayName("AC-24: 副部長B・佐藤さん・申請者の山田さん・鈴木さんは 403 COMMON_002、部外者・運営・協会の会長・不存在は同一の 404 CMS_033、協会宛てをサッカー部の部長が承認しても 404")
        void ac24_ロール横断() throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = pendingToSoccer(postId);
            String world = worldOf(postId);
            for (Long viewer : List.of(c.deputyB, c.sato, c.yamada, c.suzuki)) {
                assertThat(outcome(approve(viewer, id, approveBody(1, "PUBLIC")))).as("viewer=%d", viewer)
                        .isEqualTo("403 COMMON_002");
            }
            MvcResult missing = approve(c.bucho, UUID.randomUUID(), approveBody(1, "PUBLIC"));
            assertThat(outcome(missing)).isEqualTo("404 CMS_033");
            for (Long viewer : List.of(c.outsider, c.sysAdmin, c.kaicho)) {
                MvcResult r = approve(viewer, id, approveBody(1, "PUBLIC"));
                assertThat(outcome(r)).as("viewer=%d", viewer).isEqualTo("404 CMS_033");
                assertThat(errorMessage(r)).isEqualTo(errorMessage(missing));
            }
            assertThat(worldOf(postId)).isEqualTo(world);

            long other = personalPost(c.yamada);
            UUID assoc = pendingRequest(other, c.yamada, null, c.association, Visibility.MEMBERS_ONLY);
            assertThat(outcome(approve(c.bucho, assoc, approveBody(1, "PUBLIC")))).isEqualTo("404 CMS_033");
            assertThat(requestStatus(assoc)).isEqualTo("PENDING");
        }

        @Test
        @DisplayName("AC-25: version の不一致（古い値・0・未来の値）は 409 CMS_009 で何も変えない。version の欠落は 400")
        void ac25_version() throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = pendingToSoccer(postId);
            setRequestVersion(id, 2);
            String world = worldOf(postId);
            for (int v : new int[]{1, 0, 3}) {
                assertThat(outcome(approve(c.bucho, id, approveBody(v, "PUBLIC")))).as("version=%d", v)
                        .isEqualTo("409 CMS_009");
            }
            Map<String, Object> noVersion = new LinkedHashMap<>();
            noVersion.put("visibility", "PUBLIC");
            assertThat(outcome(approve(c.bucho, id, noVersion))).startsWith("400");
            assertThat(worldOf(postId)).isEqualTo(world);
        }

        @ParameterizedTest(name = "AC-26: {0} の承認は 409 CMS_008")
        @EnumSource(value = PublicationRequestStatus.class, names = {"APPROVED", "CANCELLED", "REJECTED", "WITHDRAWN"})
        @DisplayName("AC-26: PENDING 以外の承認は version が合っていても 409 CMS_008")
        void ac26_PENDING以外は409(PublicationRequestStatus status) throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = requestInStatus(postId, c.yamada, c.soccer, null, status);
            String world = worldOf(postId);
            assertThat(outcome(approve(c.bucho, id, approveBody(1, "PUBLIC")))).isEqualTo("409 CMS_008");
            assertThat(worldOf(postId)).isEqualTo(world);
        }

        @ParameterizedTest(name = "AC-27: visibility={0}")
        @ValueSource(strings = {"", "FOLLOWERS_ONLY", "PRIVATE", "CUSTOM", "CUSTOM_TEMPLATE", "NO_SUCH"})
        @DisplayName("AC-27: visibility の欠落と AC-4 の不可値は 400")
        void ac27_visibility(String visibility) throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = pendingToSoccer(postId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("version", 1);
            if (!visibility.isEmpty()) {
                body.put("visibility", visibility);
            }
            assertThat(outcome(approve(c.bucho, id, body))).startsWith("400");
            assertThat(requestStatus(id)).isEqualTo("PENDING");
        }

        @Test
        @DisplayName("AC-74: ①掲載先が論理削除 ②アーカイブ → 承認・却下とも 404 CMS_033 で申請は PENDING のまま・山田さんは取り消せる ③副部長A が MANAGE_CONTENT を失った → 承認・却下とも 403 COMMON_002")
        void ac74_審査時の変化() throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = pendingToSoccer(postId);
            inTx(() -> {
                em.createNativeQuery("UPDATE teams SET deleted_at = NOW() WHERE id = :id")
                        .setParameter("id", c.soccer).executeUpdate();
                em.flush();
            });
            assertThat(outcome(approve(c.bucho, id, approveBody(1, "PUBLIC")))).as("①承認").isEqualTo("404 CMS_033");
            assertThat(outcome(reject(c.bucho, id, rejectBody(1, "理由")))).as("①却下").isEqualTo("404 CMS_033");
            assertThat(liveCopies(postId)).isEmpty();
            inTx(() -> {
                em.createNativeQuery("UPDATE teams SET deleted_at = NULL, archived_at = NOW() WHERE id = :id")
                        .setParameter("id", c.soccer).executeUpdate();
                em.flush();
            });
            assertThat(outcome(approve(c.bucho, id, approveBody(1, "PUBLIC")))).as("②承認").isEqualTo("404 CMS_033");
            assertThat(outcome(reject(c.bucho, id, rejectBody(1, "理由")))).as("②却下").isEqualTo("404 CMS_033");
            assertThat(requestStatus(id)).isEqualTo("PENDING");
            assertThat(outcome(cancel(c.yamada, id))).as("② 申請者は取り消せる").isEqualTo("204");

            inTx(() -> {
                em.createNativeQuery("UPDATE teams SET archived_at = NULL WHERE id = :id")
                        .setParameter("id", c.soccer).executeUpdate();
                em.createNativeQuery("DELETE FROM user_permission_groups WHERE user_id = :u")
                        .setParameter("u", c.deputyA).executeUpdate();
                em.flush();
            });
            UUID other = freshPending();
            assertThat(outcome(approve(c.deputyA, other, approveBody(1, "PUBLIC")))).as("③承認")
                    .isEqualTo("403 COMMON_002");
            assertThat(outcome(reject(c.deputyA, other, rejectBody(1, "理由")))).as("③却下")
                    .isEqualTo("403 COMMON_002");
        }

        @Test
        @DisplayName("AC-75: 判定は「認可 → version → 状態」。副部長B は古い version・審査済みでも 403、部外者は 404 CMS_033（CMS_009・CMS_008 を返さない）")
        void ac75_判定順() throws Exception {
            UUID stale = freshPending();
            setRequestVersion(stale, 2);
            long donePost = personalPost(c.yamada);
            UUID done = requestInStatus(donePost, c.yamada, c.soccer, null, PublicationRequestStatus.APPROVED);
            assertThat(outcome(approve(c.deputyB, stale, approveBody(1, "PUBLIC")))).isEqualTo("403 COMMON_002");
            assertThat(outcome(approve(c.deputyB, done, approveBody(1, "PUBLIC")))).isEqualTo("403 COMMON_002");
            assertThat(outcome(approve(c.outsider, stale, approveBody(1, "PUBLIC")))).isEqualTo("404 CMS_033");
            assertThat(outcome(approve(c.outsider, done, approveBody(1, "PUBLIC")))).isEqualTo("404 CMS_033");
        }

        @Test
        @DisplayName("AC-28d: scheduledAt が現在時刻と同じ（秒精度）・過去は 400 COMMON_001 で何も変えない")
        void ac28d_過去の予約は400() throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = pendingToSoccer(postId);
            String world = worldOf(postId);
            OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC).truncatedTo(ChronoUnit.SECONDS);
            for (OffsetDateTime at : List.of(now, now.minusMinutes(5))) {
                Map<String, Object> body = approveBody(1, "PUBLIC");
                body.put("scheduledAt", at.toString());
                assertThat(outcome(approve(c.bucho, id, body))).isEqualTo("400 COMMON_001");
            }
            assertThat(worldOf(postId)).isEqualTo(world);
        }

        @Test
        @DisplayName("AC-34: 承認の時点で山田さんがサッカー部を脱退していたら 409 CMS_034 で PENDING・version 不変。部長は却下でき（200）、山田さんは取り消せる")
        void ac34_申請者が脱退() throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = pendingToSoccer(postId);
            UUID other = pendingToSoccer(personalPost(c.yamada));
            leaveTeam(c.yamada, c.soccer);

            assertThat(outcome(approve(c.bucho, id, approveBody(1, "PUBLIC")))).isEqualTo("409 CMS_034");
            assertThat(requestStatus(id)).isEqualTo("PENDING");
            assertThat(requestVersion(id)).isEqualTo(1);
            assertThat(liveCopies(postId)).isEmpty();
            assertThat(outcome(reject(c.bucho, id, rejectBody(1, "脱退のため")))).isEqualTo("200");
            assertThat(outcome(cancel(c.yamada, other))).isEqualTo("204");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // D. 再申請の承認と予約
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("D. 再申請の承認と予約")
    class Reapproval {

        private void editSource(long postId, String title, String body) {
            inTx(() -> {
                em.createNativeQuery("UPDATE blog_posts SET title = :t, body = :b WHERE id = :id")
                        .setParameter("t", title).setParameter("b", body).setParameter("id", postId).executeUpdate();
                em.flush();
                em.clear();
            });
        }

        @Test
        @DisplayName("AC-30a・AC-30c: 再申請の承認で写しの行 ID と slug は変わらず、中身・visibility・publication_request_id が新しい申請に替わり version が進む。旧版の申請行は APPROVED のまま version も不変")
        void ac30a_ac30c_差し替え() throws Exception {
            long postId = personalPost(c.yamada);
            Copy copy = publishedTeamCopy(postId, Visibility.MEMBERS_ONLY);
            Map<String, Object> copyBefore = postRow(copy.copyId());
            Map<String, Object> oldBefore = requestRow(copy.requestId());
            editSource(postId, "第二版の題名", "第二版の本文");
            UUID next = pendingToSoccer(postId);

            assertThat(outcome(approve(c.bucho, next, approveBody(1, "PUBLIC")))).isEqualTo("200");

            List<Map<String, Object>> copies = liveCopies(postId);
            assertThat(copies).hasSize(1);
            Map<String, Object> after = copies.get(0);
            assertThat(((Number) after.get("id")).longValue()).isEqualTo(copy.copyId());
            assertThat(after.get("slug")).isEqualTo(copyBefore.get("slug"));
            assertThat(after.get("title")).isEqualTo("第二版の題名");
            assertThat(after.get("body")).isEqualTo("第二版の本文");
            assertThat(after.get("visibility")).isEqualTo("PUBLIC");
            assertThat(uuid(after.get("publication_request_id"))).isEqualTo(next);
            assertThat(((Number) after.get("version")).intValue())
                    .isGreaterThan(((Number) copyBefore.get("version")).intValue());
            assertThat(requestRow(copy.requestId())).as("AC-30c 旧版の申請行は不変").isEqualTo(oldBefore);
            assertThat(requestStatus(next)).isEqualTo("APPROVED");
        }

        @Test
        @DisplayName("AC-30b: 再申請の承認の前後で、写しに付いたリアクション（みたよ！）・お知らせ（BLOG_POST）の登録は残る")
        void ac30b_リアクションとお知らせは残る() throws Exception {
            long postId = personalPost(c.yamada);
            Copy copy = publishedTeamCopy(postId, Visibility.MEMBERS_ONLY);
            assertThat(outcome(send(post("/api/v1/blog/posts/{postId}/reactions", copy.copyId()), c.sato, null)))
                    .startsWith("20");
            assertThat(outcome(send(post("/api/v1/teams/{teamId}/announcements", c.soccer), c.bucho,
                    Map.of("sourceType", "BLOG_POST", "sourceId", copy.copyId())))).isEqualTo("201");
            flush();
            long reactions = jdbc.queryForObject("SELECT COUNT(*) FROM blog_post_reactions WHERE blog_post_id = ?",
                    Long.class, copy.copyId());
            long announcements = jdbc.queryForObject("SELECT COUNT(*) FROM announcement_feeds WHERE source_type = "
                    + "'BLOG_POST' AND source_id = ?", Long.class, copy.copyId());
            assertThat(reactions).isEqualTo(1);
            assertThat(announcements).isEqualTo(1);
            editSource(postId, "第二版", "第二版の本文");
            UUID next = pendingToSoccer(postId);

            assertThat(outcome(approve(c.bucho, next, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");

            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM blog_post_reactions WHERE blog_post_id = ?",
                    Long.class, copy.copyId())).isEqualTo(reactions);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM announcement_feeds WHERE source_type = "
                    + "'BLOG_POST' AND source_id = ?", Long.class, copy.copyId())).isEqualTo(announcements);
            assertThat(uuid(postRow(copy.copyId()).get("publication_request_id"))).isEqualTo(next);
        }

        @Test
        @DisplayName("AC-30d: 予約中（DRAFT＋未来）の写しへの再申請を scheduledAt なしで承認すると、中身だけ差し替わり status と published_at（元の予約）は変わらない")
        void ac30d_予約中の写しの差し替え() throws Exception {
            long postId = personalPost(c.yamada);
            LocalDateTime reserved = LocalDateTime.now().plusDays(5).truncatedTo(ChronoUnit.SECONDS);
            Copy copy = copyOf(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY, PostStatus.DRAFT, reserved);
            editSource(postId, "予約中の差し替え", "予約中の本文");
            UUID next = pendingToSoccer(postId);

            assertThat(outcome(approve(c.bucho, next, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");

            Map<String, Object> after = postRow(copy.copyId());
            assertThat(after.get("title")).isEqualTo("予約中の差し替え");
            assertThat(after.get("status")).isEqualTo("DRAFT");
            assertThat(dateTime(after.get("published_at"))).isEqualTo(reserved);
            assertThat(uuid(after.get("publication_request_id"))).isEqualTo(next);
        }

        @Test
        @DisplayName("AC-30e: 既存の写し（掲載中・予約中）がある申請の承認で scheduledAt を指定すると 400 COMMON_001 で何も変えない。写しが無い初回（過去に取り下げ済みを含む）は予約できる")
        void ac30e_既存の写しへの予約は400() throws Exception {
            String future = OffsetDateTime.now(ZoneOffset.UTC).plusDays(3).truncatedTo(ChronoUnit.SECONDS).toString();
            Function<UUID, Map<String, Object>> scheduled = id -> {
                Map<String, Object> body = approveBody(1, "PUBLIC");
                body.put("scheduledAt", future);
                return body;
            };

            long published = personalPost(c.yamada);
            publishedTeamCopy(published, Visibility.MEMBERS_ONLY);
            UUID onPublished = pendingToSoccer(published);
            String worldPublished = worldOf(published);
            assertThat(outcome(approve(c.bucho, onPublished, scheduled.apply(onPublished)))).isEqualTo("400 COMMON_001");
            assertThat(worldOf(published)).isEqualTo(worldPublished);

            long reservedPost = personalPost(c.yamada);
            copyOf(reservedPost, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY, PostStatus.DRAFT,
                    LocalDateTime.now().plusDays(2));
            UUID onReserved = pendingToSoccer(reservedPost);
            String worldReserved = worldOf(reservedPost);
            assertThat(outcome(approve(c.bucho, onReserved, scheduled.apply(onReserved)))).isEqualTo("400 COMMON_001");
            assertThat(worldOf(reservedPost)).isEqualTo(worldReserved);

            long withdrawnPost = personalPost(c.yamada);
            Copy old = publishedTeamCopy(withdrawnPost, Visibility.MEMBERS_ONLY);
            inTx(() -> {
                em.createNativeQuery("UPDATE blog_posts SET deleted_at = NOW() WHERE id = :id")
                        .setParameter("id", old.copyId()).executeUpdate();
                em.createNativeQuery("UPDATE blog_post_publication_requests SET status = 'WITHDRAWN' WHERE id = :id")
                        .setParameter("id", bin(old.requestId())).executeUpdate();
                em.flush();
            });
            UUID first = pendingToSoccer(withdrawnPost);
            assertThat(outcome(approve(c.bucho, first, scheduled.apply(first)))).isEqualTo("200");
            Map<String, Object> copy = liveTeamCopy(withdrawnPost, c.soccer);
            assertThat(copy.get("status")).isEqualTo("DRAFT");
            assertThat(copy.get("published_at")).isNotNull();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // E. 却下
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("E. 却下")
    class Reject {

        @Test
        @DisplayName("AC-35a: 部長が理由つきで却下すると 200、申請は REJECTED・reviewer=部長・reviewed_at 入りで、理由が保存され応答に返る")
        void ac35a_却下() throws Exception {
            UUID id = freshPending();
            MvcResult result = reject(c.bucho, id, rejectBody(1, "写真の掲載許可を確認してください"));
            assertThat(outcome(result)).isEqualTo("200");
            Map<String, Object> r = requestRow(id);
            assertThat(r.get("status")).isEqualTo("REJECTED");
            assertThat(((Number) r.get("reviewer_id")).longValue()).isEqualTo(c.bucho);
            assertThat(r.get("reviewed_at")).isNotNull();
            assertThat(r.get("rejection_reason")).isEqualTo("写真の掲載許可を確認してください");
            assertThat(data(result).path("rejectionReason").asText()).isEqualTo("写真の掲載許可を確認してください");
        }

        @Test
        @DisplayName("AC-35b: 却下では写しを作らず、その申請の固定表の行が消える")
        void ac35b_却下で固定が外れる() throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = pendingToSoccer(postId);
            inTx(() -> {
                em.persist(BlogPostPublicationRequestMediaEntity.builder().publicationRequestId(id)
                        .s3Key("blog/PERSONAL/" + c.yamada + "/rej-" + c.key).build());
                em.flush();
            });
            assertThat(outcome(reject(c.bucho, id, rejectBody(1, "不可")))).isEqualTo("200");
            assertThat(liveCopies(postId)).isEmpty();
            assertThat(pinCount(id)).isZero();
        }

        @Test
        @DisplayName("AC-36: 理由なし・空・空白は 400、500 文字ちょうどは 200、501 文字は 400、snake_case のキーだけは理由なしとして 400")
        void ac36_理由の境界() throws Exception {
            UUID id = freshPending();
            Map<String, Object> none = new LinkedHashMap<>();
            none.put("version", 1);
            Map<String, Object> snake = new LinkedHashMap<>();
            snake.put("version", 1);
            snake.put("rejection_reason", "スネーク");
            for (Map<String, Object> body : List.of(none, rejectBody(1, ""), rejectBody(1, "   "),
                    rejectBody(1, "あ".repeat(501)), snake)) {
                assertThat(outcome(reject(c.bucho, id, body))).startsWith("400");
            }
            assertThat(requestStatus(id)).isEqualTo("PENDING");
            assertThat(outcome(reject(c.bucho, id, rejectBody(1, "あ".repeat(500))))).isEqualTo("200");
        }

        @Test
        @DisplayName("AC-37: 却下の認可・version・状態は承認と同じ判定表（副部長A 200／副部長B・MEMBER・申請者・SUPPORTER 403／部外者・運営・他スコープ・不存在 404 CMS_033／version 409 CMS_009／状態 409 CMS_008／副部長B の古い version は 403）")
        void ac37_却下の判定表() throws Exception {
            UUID id = freshPending();
            for (Long viewer : List.of(c.deputyB, c.sato, c.yamada, c.suzuki)) {
                assertThat(outcome(reject(viewer, id, rejectBody(1, "理由")))).as("viewer=%d", viewer)
                        .isEqualTo("403 COMMON_002");
            }
            for (Long viewer : List.of(c.outsider, c.sysAdmin, c.kaicho)) {
                assertThat(outcome(reject(viewer, id, rejectBody(1, "理由")))).as("viewer=%d", viewer)
                        .isEqualTo("404 CMS_033");
            }
            assertThat(outcome(reject(c.bucho, UUID.randomUUID(), rejectBody(1, "理由")))).isEqualTo("404 CMS_033");
            assertThat(outcome(reject(c.bucho, id, rejectBody(2, "理由")))).isEqualTo("409 CMS_009");
            assertThat(outcome(reject(c.deputyB, id, rejectBody(2, "理由")))).isEqualTo("403 COMMON_002");
            assertThat(requestStatus(id)).isEqualTo("PENDING");
            assertThat(outcome(reject(c.deputyA, id, rejectBody(1, "理由")))).isEqualTo("200");
            assertThat(outcome(reject(c.bucho, id, rejectBody(2, "理由")))).isEqualTo("409 CMS_008");
        }
    }
}
