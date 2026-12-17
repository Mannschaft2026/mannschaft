package com.mannschaft.app.cms.publication;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.cms.PostStatus;
import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.cms.Visibility;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import org.springframework.web.util.ServletRequestPathUtils;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261207-0834 掲載申請の申請・即掲載・取消の API 契約（試練）。
 *
 * <p>軍議 AC の A（申請）・B（承認不要 ON の即掲載。通知は {@code BlogPublicationNotificationIT}）・C（取消）。
 * 実 Security フィルタ・実 MySQL を通す。判定順は F06.1:1586-1597 が正本。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261207-0834 掲載申請の申請・即掲載・取消（試練）")
class BlogPublicationRequestApplyIT extends BlogPublicationItSupport {

    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    private RequestMappingHandlerMapping handlerMapping;

    // ═════════════════════════════════════════════════════════════════════
    // A. 申請
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("A. 申請の成功")
    class ApplyAccepted {

        @Test
        @DisplayName("AC-1: 自分の実名の個人記事を MEMBERS_ONLY でサッカー部へ申請すると 201・PENDING で、スナップショットは申請時点、個人記事は変わらない")
        void ac1_申請は201でPENDING() throws Exception {
            long postId = personalPost(c.yamada, PostStatus.PUBLISHED, Visibility.PUBLIC,
                    LocalDateTime.now().minusDays(1), "題名A", "本文A", "要約A", null);
            Map<String, Object> before = postRow(postId);

            MvcResult result = apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY"));

            assertThat(outcome(result)).isEqualTo("201");
            List<Map<String, Object>> rows = requestsOf(postId);
            assertThat(rows).hasSize(1);
            Map<String, Object> r = rows.get(0);
            assertThat(r.get("status")).isEqualTo("PENDING");
            assertThat(((Number) r.get("applicant_id")).longValue()).isEqualTo(c.yamada);
            assertThat(flag(r.get("auto_approved"))).isFalse();
            assertThat(r.get("reviewer_id")).isNull();
            assertThat(((Number) r.get("version")).intValue()).isEqualTo(1);
            assertThat(((Number) r.get("team_id")).longValue()).isEqualTo(c.soccer);
            assertThat(r.get("organization_id")).isNull();
            assertThat(r.get("requested_visibility")).isEqualTo("MEMBERS_ONLY");
            assertThat(r.get("snapshot_title")).isEqualTo("題名A");
            assertThat(r.get("snapshot_body")).isEqualTo("本文A");
            assertThat(r.get("snapshot_excerpt")).isEqualTo("要約A");
            assertThat(r.get("snapshot_cover_image_url")).isNull();
            assertThat(((Number) r.get("source_post_version")).intValue())
                    .isEqualTo(((Number) before.get("version")).intValue());
            Map<String, Object> after = postRow(postId);
            assertThat(after.get("status")).isEqualTo(before.get("status"));
            assertThat(after.get("visibility")).isEqualTo(before.get("visibility"));
            assertThat(after.get("version")).isEqualTo(before.get("version"));
        }

        static Stream<Object[]> personalStates() {
            return Stream.of(
                    new Object[]{PostStatus.DRAFT, Visibility.MEMBERS_ONLY, null},
                    new Object[]{PostStatus.DRAFT, Visibility.PUBLIC, LocalDateTime.now().plusDays(3)},
                    new Object[]{PostStatus.UNPUBLISHED, Visibility.PUBLIC, LocalDateTime.now().minusDays(3)},
                    new Object[]{PostStatus.PUBLISHED, Visibility.PRIVATE, LocalDateTime.now().minusDays(3)});
        }

        @ParameterizedTest(name = "AC-2: 個人記事 {0}・{1}・published_at={2}")
        @MethodSource("personalStates")
        @DisplayName("AC-2: 個人記事が DRAFT・予約中・UNPUBLISHED・PRIVATE のどれでも 201 になる")
        void ac2_個人側の状態は問わない(PostStatus status, Visibility visibility, LocalDateTime publishedAt)
                throws Exception {
            long postId = personalPost(c.yamada, status, visibility, publishedAt);
            assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY")))).isEqualTo("201");
            assertThat(countRequests(postId, "PENDING")).isEqualTo(1);
            assertThat(postRow(postId).get("status")).isEqualTo(status.name());
        }

        @Test
        @DisplayName("AC-10: 同じ記事・同じ掲載先に PENDING があると 409 CMS_032、協会への申請は 201（掲載先ごとに独立）")
        void ac10_PENDINGの重複は409() throws Exception {
            long postId = personalPost(c.yamada);
            assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY")))).isEqualTo("201");
            assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "PUBLIC")))).isEqualTo("409 CMS_032");
            assertThat(outcome(apply(c.yamada, postId, toOrg(c.association, "MEMBERS_ONLY")))).isEqualTo("201");
            assertThat(countRequests(postId, "PENDING")).isEqualTo(2);
        }

        @ParameterizedTest(name = "AC-12: {0} の後の申請は新しい行")
        @EnumSource(value = PublicationRequestStatus.class, names = {"REJECTED", "CANCELLED", "WITHDRAWN"})
        @DisplayName("AC-12: REJECTED・CANCELLED・WITHDRAWN の後の申請は 201 で新しい行を作り、既存の行は変わらない")
        void ac12_終わった申請の後は新しい行(PublicationRequestStatus done) throws Exception {
            long postId = personalPost(c.yamada);
            UUID old = requestInStatus(postId, c.yamada, c.soccer, null, done);
            Map<String, Object> oldBefore = requestRow(old);

            MvcResult result = apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY"));

            assertThat(outcome(result)).isEqualTo("201");
            assertThat(requestsOf(postId)).hasSize(2);
            assertThat(requestIdOf(result)).isNotEqualTo(old);
            assertThat(requestRow(old)).isEqualTo(oldBefore);
        }

        @Test
        @DisplayName("AC-13: 掲載中の写しがある記事への申請（再申請）は 201・PENDING で、写しの中身・URL・publication_request_id は旧版のまま")
        void ac13_再申請は旧版を変えない() throws Exception {
            long postId = personalPost(c.yamada);
            Copy copy = publishedTeamCopy(postId, Visibility.MEMBERS_ONLY);
            Map<String, Object> copyBefore = postRow(copy.copyId());

            assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "PUBLIC")))).isEqualTo("201");

            assertThat(countRequests(postId, "PENDING")).isEqualTo(1);
            Map<String, Object> copyAfter = postRow(copy.copyId());
            assertThat(copyAfter.get("slug")).isEqualTo(copyBefore.get("slug"));
            assertThat(copyAfter.get("body")).isEqualTo(copyBefore.get("body"));
            assertThat(copyAfter.get("version")).isEqualTo(copyBefore.get("version"));
            assertThat(uuid(copyAfter.get("publication_request_id"))).isEqualTo(copy.requestId());
        }

        @Test
        @DisplayName("AC-14: 申請の応答に申請 ID・状態・掲載先・能力フラグ（PENDING の申請者に canCancel=true）を載せる")
        void ac14_応答の形() throws Exception {
            long postId = personalPost(c.yamada);
            MvcResult result = apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY"));
            assertThat(outcome(result)).isEqualTo("201");
            JsonNode data = data(result);
            assertThat(UUID.fromString(data.path("id").asText())).isEqualTo(uuid(requestsOf(postId).get(0).get("id")));
            assertThat(data.path("status").asText()).isEqualTo("PENDING");
            assertThat(data.path("teamId").asLong()).isEqualTo(c.soccer);
            assertThat(data.path("organizationId").isNull() || data.path("organizationId").isMissingNode()).isTrue();
            assertThat(data.path("canCancel").asBoolean(false)).isTrue();
        }

        @Test
        @DisplayName("AC-15a: 部長が自分の個人記事をサッカー部へ申請すると 201・PENDING（スコープ管理者の自己申請を許す）")
        void ac15a_管理者の自己申請() throws Exception {
            long postId = personalPost(c.bucho);
            assertThat(outcome(apply(c.bucho, postId, toTeam(c.soccer, "MEMBERS_ONLY")))).isEqualTo("201");
            assertThat(countRequests(postId, "PENDING")).isEqualTo(1);
        }

        @Test
        @DisplayName("AC-66: 要約・カバー NULL の記事と、題名 200・本文 50,000・要約 500 文字の記事は欠損・切り詰めなく申請でき、承認後の写しの 4 項目がスナップショットと一致する")
        void ac66_境界の長さ() throws Exception {
            long empty = personalPost(c.yamada, PostStatus.DRAFT, Visibility.MEMBERS_ONLY, null, "空の項目", "本文だけ",
                    null, null);
            String title = "題".repeat(200);
            String body = "本".repeat(50_000);
            String excerpt = "要".repeat(500);
            long full = personalPost(c.yamada, PostStatus.DRAFT, Visibility.MEMBERS_ONLY, null, title, body, excerpt,
                    null);
            for (long postId : new long[]{empty, full}) {
                MvcResult applied = apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY"));
                assertThat(outcome(applied)).isEqualTo("201");
                UUID id = requestIdOf(applied);
                Map<String, Object> r = requestRow(id);
                Map<String, Object> src = postRow(postId);
                assertThat(r.get("snapshot_title")).isEqualTo(src.get("title"));
                assertThat(r.get("snapshot_body")).isEqualTo(src.get("body"));
                assertThat(r.get("snapshot_excerpt")).isEqualTo(src.get("excerpt"));
                assertThat(r.get("snapshot_cover_image_url")).isEqualTo(src.get("cover_image_url"));
                assertThat(outcome(approve(c.bucho, id, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
                Map<String, Object> copy = liveTeamCopy(postId, c.soccer);
                assertThat(copy).isNotNull();
                assertThat(copy.get("title")).isEqualTo(r.get("snapshot_title"));
                assertThat(copy.get("body")).isEqualTo(r.get("snapshot_body"));
                assertThat(copy.get("excerpt")).isEqualTo(r.get("snapshot_excerpt"));
                assertThat(copy.get("cover_image_url")).isEqualTo(r.get("snapshot_cover_image_url"));
            }
            assertThat(String.valueOf(liveTeamCopy(full, c.soccer).get("body"))).hasSize(50_000);
        }

        @Test
        @DisplayName("AC-67: 申請後に個人記事を編集・非公開化しても、申請行のスナップショットと version は変わらず、承認でできる写しは申請時の内容。掲載中の写しも個人側の変更で変わらない")
        void ac67_申請後の個人側の変更は審査対象を変えない() throws Exception {
            long postId = personalPost(c.yamada, PostStatus.PUBLISHED, Visibility.PUBLIC,
                    LocalDateTime.now().minusDays(1), "申請時の題名", "申請時の本文", "申請時の要約", null);
            Copy association = copyOf(postId, c.yamada, null, c.association, Visibility.MEMBERS_ONLY,
                    PostStatus.PUBLISHED, LocalDateTime.now().minusHours(1));
            Map<String, Object> assocBefore = postRow(association.copyId());
            MvcResult applied = apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY"));
            assertThat(outcome(applied)).isEqualTo("201");
            UUID id = requestIdOf(applied);
            Map<String, Object> before = requestRow(id);

            int version = ((Number) postRow(postId).get("version")).intValue();
            Map<String, Object> edit = new LinkedHashMap<>();
            edit.put("title", "直した題名");
            edit.put("body", "直した本文");
            edit.put("version", version);
            assertThat(outcome(send(put(MY_POSTS + "/{id}", postId), c.yamada, edit))).isEqualTo("200");
            assertThat(outcome(send(patch(MY_POSTS + "/{id}/publish", postId), c.yamada,
                    Map.of("status", "UNPUBLISHED")))).startsWith("2");

            Map<String, Object> after = requestRow(id);
            assertThat(after.get("snapshot_title")).isEqualTo(before.get("snapshot_title"));
            assertThat(after.get("snapshot_body")).isEqualTo(before.get("snapshot_body"));
            assertThat(after.get("version")).isEqualTo(before.get("version"));
            assertThat(outcome(approve(c.bucho, id, approveBody(1, "MEMBERS_ONLY")))).isEqualTo("200");
            Map<String, Object> copy = liveTeamCopy(postId, c.soccer);
            assertThat(copy.get("title")).isEqualTo("申請時の題名");
            assertThat(copy.get("body")).isEqualTo("申請時の本文");
            Map<String, Object> assocAfter = postRow(association.copyId());
            assertThat(assocAfter.get("title")).isEqualTo(assocBefore.get("title"));
            assertThat(assocAfter.get("version")).isEqualTo(assocBefore.get("version"));
        }
    }

    @Nested
    @DisplayName("A. 申請の拒否")
    class ApplyRejected {

        @Test
        @DisplayName("AC-3: 未認証は申請・取消・承認・却下・取り下げの 5 経路のどれでも 401 で、経路は実在し、何も変えない")
        void ac3_未認証は401() throws Exception {
            long postId = personalPost(c.yamada);
            UUID pending = pendingRequest(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
            Copy copy = publishedTeamCopy(personalPost(c.yamada), Visibility.PUBLIC);
            String world = worldOf(postId);

            List<String[]> routes = List.of(
                    new String[]{"POST", MY_POSTS + "/" + postId + "/publication-requests"},
                    new String[]{"DELETE", MY_REQUESTS + "/" + pending},
                    new String[]{"PATCH", REVIEW + "/" + pending + "/approve"},
                    new String[]{"PATCH", REVIEW + "/" + pending + "/reject"},
                    new String[]{"DELETE", PUBLICATIONS + "/" + copy.copyId()});
            List<String> unmapped = new ArrayList<>();
            for (String[] route : routes) {
                if (!mapped(route[0], route[1])) {
                    unmapped.add(route[0] + " " + route[1]);
                }
            }
            assertThat(unmapped).as("Controller に割り当てられていない経路").isEmpty();

            assertThat(outcome(send(post(routes.get(0)[1]), null, toTeam(c.soccer, "MEMBERS_ONLY")))).startsWith("401");
            assertThat(outcome(send(delete(routes.get(1)[1]), null, null))).startsWith("401");
            assertThat(outcome(send(patch(routes.get(2)[1]), null, approveBody(1, "PUBLIC")))).startsWith("401");
            assertThat(outcome(send(patch(routes.get(3)[1]), null, rejectBody(1, "理由")))).startsWith("401");
            assertThat(outcome(send(delete(routes.get(4)[1]), null, null))).startsWith("401");
            assertThat(worldOf(postId)).isEqualTo(world);
            assertThat(postRow(copy.copyId()).get("deleted_at")).isNull();
        }

        static Stream<Map<String, Object>> invalidBodies() {
            List<Map<String, Object>> list = new ArrayList<>();
            Map<String, Object> none = new LinkedHashMap<>();
            none.put("requestedVisibility", "MEMBERS_ONLY");
            list.add(none);
            Map<String, Object> both = new LinkedHashMap<>();
            both.put("teamId", 1L);
            both.put("organizationId", 1L);
            both.put("requestedVisibility", "MEMBERS_ONLY");
            list.add(both);
            for (String v : new String[]{null, "FOLLOWERS_ONLY", "PRIVATE", "CUSTOM", "CUSTOM_TEMPLATE", "NO_SUCH"}) {
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("teamId", -1L);
                if (v != null) {
                    body.put("requestedVisibility", v);
                }
                list.add(body);
            }
            return list.stream();
        }

        @ParameterizedTest(name = "AC-4: {0}")
        @MethodSource("invalidBodies")
        @DisplayName("AC-4: 掲載先なし・両方・閲覧範囲なし・不可値・enum 外は 400 COMMON_001 で何も作らない")
        void ac4_入力不正は400(Map<String, Object> raw) throws Exception {
            long postId = personalPost(c.yamada);
            Map<String, Object> body = new LinkedHashMap<>(raw);
            body.computeIfPresent("teamId", (k, v) -> c.soccer);
            body.computeIfPresent("organizationId", (k, v) -> c.association);
            assertThat(outcome(apply(c.yamada, postId, body))).isEqualTo("400 COMMON_001");
            assertThat(requestsOf(postId)).isEmpty();
        }

        @ParameterizedTest(name = "AC-4: 受け付ける閲覧範囲 {0}")
        @ValueSource(strings = {"PUBLIC", "MEMBERS_ONLY", "SUPPORTERS_AND_ABOVE", "MEMBERS_AND_ABOVE",
                "ADMINS_AND_ABOVE", "SCOPE_AFFILIATED"})
        @DisplayName("AC-4: 受け付ける閲覧範囲は 6 つ")
        void ac4_受け付ける6値(String visibility) throws Exception {
            long postId = personalPost(c.yamada);
            assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, visibility)))).isEqualTo("201");
        }

        @Test
        @DisplayName("AC-5: 掲載先チームが不存在・削除済み・アーカイブ済み・未所属・SUPPORTER のみは、どれも同一の 404 CMS_024。組織は同一の 404 CMS_025。掲載先の判定は記事より先")
        void ac5_掲載先の門() throws Exception {
            long postId = personalPost(c.yamada);
            long suzukiPost = personalPost(c.suzuki);
            Long[] t = inTx(() -> {
                Long deletedTeam = TeamOrgFixtureHelper.insertTeam(em, "削除済み", "pr-del-" + c.key);
                Long archivedTeam = TeamOrgFixtureHelper.insertTeam(em, "アーカイブ済み", "pr-arc-" + c.key);
                Long deletedOrg = TeamOrgFixtureHelper.insertOrganization(em, "削除済み組織", "pr-delo-" + c.key);
                Long archivedOrg = TeamOrgFixtureHelper.insertOrganization(em, "アーカイブ組織", "pr-arco-" + c.key);
                Long foreignOrg = TeamOrgFixtureHelper.insertOrganization(em, "他組織", "pr-forg-" + c.key);
                for (Long team : new Long[]{deletedTeam, archivedTeam}) {
                    MembershipTestHelper.insertMembership(em, c.yamada, ScopeType.TEAM, team, RoleKind.MEMBER);
                }
                for (Long org : new Long[]{deletedOrg, archivedOrg}) {
                    MembershipTestHelper.insertMembership(em, c.yamada, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
                }
                em.createNativeQuery("UPDATE teams SET deleted_at = NOW() WHERE id = :id")
                        .setParameter("id", deletedTeam).executeUpdate();
                em.createNativeQuery("UPDATE teams SET archived_at = NOW() WHERE id = :id")
                        .setParameter("id", archivedTeam).executeUpdate();
                em.createNativeQuery("UPDATE organizations SET deleted_at = NOW() WHERE id = :id")
                        .setParameter("id", deletedOrg).executeUpdate();
                em.createNativeQuery("UPDATE organizations SET archived_at = NOW() WHERE id = :id")
                        .setParameter("id", archivedOrg).executeUpdate();
                em.flush();
                return new Long[]{deletedTeam, archivedTeam, deletedOrg, archivedOrg, foreignOrg};
            });

            MvcResult teamMissing = apply(c.yamada, postId, toTeam(MISSING_ID, "MEMBERS_ONLY"));
            assertThat(outcome(teamMissing)).isEqualTo("404 CMS_024");
            String teamMessage = errorMessage(teamMissing);
            for (MvcResult r : List.of(
                    apply(c.yamada, postId, toTeam(t[0], "MEMBERS_ONLY")),
                    apply(c.yamada, postId, toTeam(t[1], "MEMBERS_ONLY")),
                    apply(c.yamada, postId, toTeam(c.baseball, "MEMBERS_ONLY")),
                    apply(c.suzuki, suzukiPost, toTeam(c.soccer, "MEMBERS_ONLY")),
                    apply(c.yamada, MISSING_ID, toTeam(c.baseball, "MEMBERS_ONLY")))) {
                assertThat(outcome(r)).isEqualTo("404 CMS_024");
                assertThat(errorMessage(r)).isEqualTo(teamMessage);
            }
            MvcResult orgMissing = apply(c.yamada, postId, toOrg(MISSING_ID, "MEMBERS_ONLY"));
            assertThat(outcome(orgMissing)).isEqualTo("404 CMS_025");
            String orgMessage = errorMessage(orgMissing);
            for (MvcResult r : List.of(
                    apply(c.yamada, postId, toOrg(t[2], "MEMBERS_ONLY")),
                    apply(c.yamada, postId, toOrg(t[3], "MEMBERS_ONLY")),
                    apply(c.yamada, postId, toOrg(t[4], "MEMBERS_ONLY")))) {
                assertThat(outcome(r)).isEqualTo("404 CMS_025");
                assertThat(errorMessage(r)).isEqualTo(orgMessage);
            }
            assertThat(requestsOf(postId)).isEmpty();
            assertThat(requestsOf(suzukiPost)).isEmpty();
        }

        @Test
        @DisplayName("CMP-261216-1649 AC-61d: 運営（SYSTEM_ADMIN。サッカー部・協会に未所属）が自分の個人記事を申請すると、"
                + "サッカー部へは 404 CMS_024、協会へは 404 CMS_025 で、申請の行は作られない（SYSTEM_ADMIN も特別扱いしない）")
        void ac61d_システム管理者でも未所属の掲載先は404() throws Exception {
            long adminPost = personalPost(c.sysAdmin);

            MvcResult team = apply(c.sysAdmin, adminPost, toTeam(c.soccer, "MEMBERS_ONLY"));
            assertThat(outcome(team)).isEqualTo("404 CMS_024");
            assertThat(errorMessage(team)).as("不存在のチームと同じ応答")
                    .isEqualTo(errorMessage(apply(c.yamada, personalPost(c.yamada), toTeam(MISSING_ID, "MEMBERS_ONLY"))));

            MvcResult org = apply(c.sysAdmin, adminPost, toOrg(c.association, "MEMBERS_ONLY"));
            assertThat(outcome(org)).isEqualTo("404 CMS_025");
            assertThat(errorMessage(org)).as("不存在の組織と同じ応答")
                    .isEqualTo(errorMessage(apply(c.yamada, personalPost(c.yamada), toOrg(MISSING_ID, "MEMBERS_ONLY"))));

            assertThat(requestsOf(adminPost)).isEmpty();
        }

        @Test
        @DisplayName("AC-6: 記事が不存在・チームの直接記事・写し・見えない他人の下書きは、どれも同一の 404 CMS_001")
        void ac6_記事の門は404() throws Exception {
            long teamPost = scopePost(c.soccer, null, c.bucho, PostStatus.PUBLISHED, Visibility.PUBLIC,
                    LocalDateTime.now().minusDays(1));
            Copy copy = publishedTeamCopy(personalPost(c.yamada), Visibility.PUBLIC);
            long satoDraft = personalPost(c.sato);

            MvcResult missing = apply(c.yamada, MISSING_ID, toTeam(c.soccer, "MEMBERS_ONLY"));
            assertThat(outcome(missing)).isEqualTo("404 CMS_001");
            for (long id : new long[]{teamPost, copy.copyId(), satoDraft}) {
                MvcResult r = apply(c.yamada, id, toTeam(c.soccer, "MEMBERS_ONLY"));
                assertThat(outcome(r)).as("postId=%d", id).isEqualTo("404 CMS_001");
                assertThat(errorMessage(r)).isEqualTo(errorMessage(missing));
            }
            assertThat(requestsOf(satoDraft)).isEmpty();
        }

        @Test
        @DisplayName("AC-7: 山田さんが閲覧できる佐藤さんの公開中の個人記事を申請すると 403 COMMON_002")
        void ac7_他人の見える記事は403() throws Exception {
            long satoPublic = personalPost(c.sato, PostStatus.PUBLISHED, Visibility.PUBLIC,
                    LocalDateTime.now().minusDays(1));
            assertThat(outcome(apply(c.yamada, satoPublic, toTeam(c.soccer, "MEMBERS_ONLY"))))
                    .isEqualTo("403 COMMON_002");
            assertThat(requestsOf(satoPublic)).isEmpty();
        }

        @Test
        @DisplayName("AC-8: ソーシャルプロフィール名義の記事は 403 CMS_012")
        void ac8_匿名名義は403() throws Exception {
            long social = socialProfilePost(c.yamada, Visibility.PUBLIC);
            assertThat(outcome(apply(c.yamada, social, toTeam(c.soccer, "MEMBERS_ONLY")))).isEqualTo("403 CMS_012");
            assertThat(requestsOf(social)).isEmpty();
        }

        @Test
        @DisplayName("AC-9: 有料（visibility=CUSTOM）の記事は 409 CMS_031")
        void ac9_有料は409() throws Exception {
            long paid = personalPost(c.yamada, PostStatus.PUBLISHED, Visibility.CUSTOM,
                    LocalDateTime.now().minusDays(1));
            assertThat(outcome(apply(c.yamada, paid, toTeam(c.soccer, "MEMBERS_ONLY")))).isEqualTo("409 CMS_031");
            assertThat(requestsOf(paid)).isEmpty();
        }

        @Test
        @DisplayName("AC-65: 拒否条件が重なるときは判定順の上の行が勝つ（①400 ②404 CMS_024 ③403 COMMON_002 ④403 CMS_012 ⑤409 CMS_031）")
        void ac65_判定順() throws Exception {
            Map<String, Object> both = new LinkedHashMap<>();
            both.put("teamId", c.soccer);
            both.put("organizationId", c.association);
            both.put("requestedVisibility", "MEMBERS_ONLY");
            assertThat(outcome(apply(c.yamada, MISSING_ID, both))).as("①").isEqualTo("400 COMMON_001");

            long paid = personalPost(c.yamada, PostStatus.PUBLISHED, Visibility.CUSTOM, LocalDateTime.now().minusDays(1));
            assertThat(outcome(apply(c.yamada, paid, toTeam(c.baseball, "MEMBERS_ONLY")))).as("②")
                    .isEqualTo("404 CMS_024");

            long satoSocial = socialProfilePost(c.sato, Visibility.PUBLIC);
            assertThat(outcome(apply(c.yamada, satoSocial, toTeam(c.soccer, "MEMBERS_ONLY")))).as("③")
                    .isEqualTo("403 COMMON_002");

            long socialPaid = socialProfilePost(c.yamada, Visibility.CUSTOM);
            assertThat(outcome(apply(c.yamada, socialPaid, toTeam(c.soccer, "MEMBERS_ONLY")))).as("④")
                    .isEqualTo("403 CMS_012");

            requestInStatus(paid, c.yamada, c.soccer, null, PublicationRequestStatus.PENDING);
            assertThat(outcome(apply(c.yamada, paid, toTeam(c.soccer, "MEMBERS_ONLY")))).as("⑤")
                    .isEqualTo("409 CMS_031");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // B. 承認不要 ON の即掲載
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("B. 承認不要 ON の即掲載")
    class AutoApprove {

        @Test
        @DisplayName("AC-16a: 承認不要 ON の申請は 201 で APPROVED・auto_approved・reviewer_id=NULL・reviewed_at=申請時刻、写しは即時 PUBLISHED で visibility は希望どおり")
        void ac16a_即掲載() throws Exception {
            setAutoApprove(c.soccer, null, true);
            long postId = personalPost(c.yamada, PostStatus.DRAFT, Visibility.MEMBERS_ONLY, null, "即掲載の題名",
                    "即掲載の本文", null, null);
            LocalDateTime before = LocalDateTime.now().minusSeconds(5);

            MvcResult result = apply(c.yamada, postId, toTeam(c.soccer, "SUPPORTERS_AND_ABOVE"));

            assertThat(outcome(result)).isEqualTo("201");
            Map<String, Object> r = requestsOf(postId).get(0);
            assertThat(r.get("status")).isEqualTo("APPROVED");
            assertThat(flag(r.get("auto_approved"))).isTrue();
            assertThat(r.get("reviewer_id")).isNull();
            assertThat(r.get("reviewed_at")).isNotNull();
            assertThat(dateTime(r.get("reviewed_at"))).isAfter(before);
            Map<String, Object> copy = liveTeamCopy(postId, c.soccer);
            assertThat(copy).isNotNull();
            assertThat(data(result).path("copyPostId").asLong()).isEqualTo(((Number) copy.get("id")).longValue());
            assertThat(copy.get("status")).isEqualTo("PUBLISHED");
            assertThat(copy.get("visibility")).isEqualTo("SUPPORTERS_AND_ABOVE");
            assertThat(copy.get("title")).isEqualTo("即掲載の題名");
            assertThat(uuid(copy.get("publication_request_id"))).isEqualTo(uuid(r.get("id")));
        }

        @Test
        @DisplayName("AC-70: ①OFF で作った PENDING は ON にしても自動承認されない ②その状態の同じ掲載先への申請は 409 CMS_032 ③掲載中の写しがある記事の ON への再申請は同じ写しの ID・slug のまま即時に差し替わる")
        void ac70_承認不要の切り替え() throws Exception {
            long postId = personalPost(c.yamada);
            assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "MEMBERS_ONLY")))).isEqualTo("201");
            setAutoApprove(c.soccer, null, true);
            assertThat(countRequests(postId, "PENDING")).as("①").isEqualTo(1);
            assertThat(liveCopies(postId)).as("①").isEmpty();
            assertThat(outcome(apply(c.yamada, postId, toTeam(c.soccer, "PUBLIC")))).as("②").isEqualTo("409 CMS_032");

            long published = personalPost(c.yamada, PostStatus.DRAFT, Visibility.MEMBERS_ONLY, null, "新しい題名",
                    "新しい本文", null, null);
            Copy copy = publishedTeamCopy(published, Visibility.MEMBERS_ONLY);
            Map<String, Object> copyBefore = postRow(copy.copyId());
            MvcResult re = apply(c.yamada, published, toTeam(c.soccer, "PUBLIC"));
            assertThat(outcome(re)).as("③").isEqualTo("201");
            List<Map<String, Object>> copies = liveCopies(published);
            assertThat(copies).as("③ 写しは増えない").hasSize(1);
            Map<String, Object> after = copies.get(0);
            assertThat(((Number) after.get("id")).longValue()).isEqualTo(copy.copyId());
            assertThat(after.get("slug")).isEqualTo(copyBefore.get("slug"));
            assertThat(after.get("visibility")).isEqualTo("PUBLIC");
            assertThat(uuid(after.get("publication_request_id"))).isEqualTo(requestIdOf(re));
            assertThat(requestStatus(copy.requestId())).as("旧申請は APPROVED のまま（AC-30c と同じ）").isEqualTo("APPROVED");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // C. 取消
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("C. 申請の取消")
    class Cancel {

        @Test
        @DisplayName("AC-19: 自分の PENDING の申請を取り消すと 204 で CANCELLED になり、その申請の固定表の行が消える")
        void ac19_取消は204() throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = pendingRequest(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
            inTx(() -> {
                em.persist(com.mannschaft.app.cms.entity.BlogPostPublicationRequestMediaEntity.builder()
                        .publicationRequestId(id).s3Key("blog/PERSONAL/" + c.yamada + "/pin-" + c.key).build());
                em.flush();
            });
            assertThat(pinCount(id)).isEqualTo(1);

            assertThat(outcome(cancel(c.yamada, id))).isEqualTo("204");
            assertThat(requestStatus(id)).isEqualTo("CANCELLED");
            assertThat(pinCount(id)).isZero();
        }

        @Test
        @DisplayName("AC-20: 佐藤さん・部長（他人の申請）・不存在の requestId・不正な UUID は、どれも同一の 404 CMS_033")
        void ac20_他人の申請は404() throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = pendingRequest(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
            MvcResult missing = cancel(c.yamada, UUID.randomUUID());
            assertThat(outcome(missing)).isEqualTo("404 CMS_033");
            for (MvcResult r : List.of(cancel(c.sato, id), cancel(c.bucho, id), cancel(c.yamada, "not-a-uuid"))) {
                assertThat(outcome(r)).isEqualTo("404 CMS_033");
                assertThat(errorMessage(r)).isEqualTo(errorMessage(missing));
            }
            assertThat(requestStatus(id)).isEqualTo("PENDING");
            assertThat(requestVersion(id)).isEqualTo(1);
        }

        @ParameterizedTest(name = "AC-21: {0} の取消は 409 CMS_008")
        @EnumSource(value = PublicationRequestStatus.class, names = {"APPROVED", "REJECTED", "CANCELLED", "WITHDRAWN"})
        @DisplayName("AC-21: 自分の申請でも APPROVED・REJECTED・CANCELLED・WITHDRAWN は 409 CMS_008 で何も変えない")
        void ac21_PENDING以外の取消は409(PublicationRequestStatus status) throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = requestInStatus(postId, c.yamada, c.soccer, null, status);
            String world = worldOf(postId);
            assertThat(outcome(cancel(c.yamada, id))).isEqualTo("409 CMS_008");
            assertThat(worldOf(postId)).isEqualTo(world);
        }

        @Test
        @DisplayName("AC-72: サッカー部を脱退した後でも、自分の PENDING の申請を取り消せる（204）")
        void ac72_脱退後も取り消せる() throws Exception {
            long postId = personalPost(c.yamada);
            UUID id = pendingRequest(postId, c.yamada, c.soccer, null, Visibility.MEMBERS_ONLY);
            leaveTeam(c.yamada, c.soccer);
            assertThat(outcome(cancel(c.yamada, id))).isEqualTo("204");
            assertThat(requestStatus(id)).isEqualTo("CANCELLED");
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // ヘルパー
    // ═════════════════════════════════════════════════════════════════════

    private boolean mapped(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        ServletRequestPathUtils.parseAndCache(request);
        try {
            HandlerExecutionChain chain = handlerMapping.getHandler(request);
            return chain != null && chain.getHandler() instanceof HandlerMethod;
        } catch (Exception e) {
            return false;
        }
    }
}
