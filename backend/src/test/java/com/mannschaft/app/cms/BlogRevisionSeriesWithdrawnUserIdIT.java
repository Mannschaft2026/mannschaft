package com.mannschaft.app.cms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.cms.entity.BlogPostEntity;
import com.mannschaft.app.cms.entity.BlogPostRevisionEntity;
import com.mannschaft.app.cms.entity.BlogPostSeriesEntity;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

/**
 * CMP-261218-1621 PR3（試練・red 先行）: 記事の版の履歴（{@code BlogPostRevisionService} 経由
 * {@code GET /api/v1/blog/posts/{id}/revisions}）の {@code editorId} と、シリーズ（{@code BlogSeriesService} 経由
 * {@code GET /api/v1/blog/series}・{@code PUT /api/v1/blog/series/{id}}）の {@code createdBy} に、退会者の旧ユーザー ID を出さない。
 *
 * <p><b>退会者</b>（陣立て書「退会者判定」）: users 行が無い（パージ済み）／{@code deleted_at} あり（受付中）／ID 0。
 * 凍結（{@code status=FROZEN}・未退会）は対象外。</p>
 *
 * <ul>
 *   <li>AC-6: 退会者の editorId / createdBy は null。有効ユーザーは従来どおり。</li>
 *   <li>AC-7: 全員退会者・0・null・同じ退会者の重複でも 500 にならない。</li>
 *   <li>AC-8: 受付→取消→再退会（取消後は ID が戻る）、凍結は対象外。</li>
 *   <li>AC-9: 一部欠損はその人だけ null。照会自体の例外は伝播し（500）、旧 ID も題名も返さない。</li>
 *   <li>AC-10: 未ログイン・他テナント管理者・SYSTEM_ADMIN の境界は従来どおり（応答に旧 ID を出さない）。</li>
 *   <li>AC-11: 追加照会は返却単位で最大 1 回（人数に比例しない）。全員 null・0 なら照会しない。</li>
 * </ul>
 *
 * <p><b>起動方式</b>: {@link AbstractMySqlIntegrationTest}（実 MySQL）＋ {@code @AutoConfigureMockMvc}（実 Security フィルタ。
 * 認証は先例 {@code BlogPostRevisionRestoreKeepStatusIT} と同じ {@code user(id)} の主体）。MockMvc は同じスレッドで走るため
 * テスト全体を {@code @Transactional} で包み、退会状態は users 行への SQL（受付中＝deleted_at、パージ済み＝物理削除）で作る。</p>
 *
 * <p><b>照会回数・照会失敗</b>: {@link SqlIntentCounter#captureCurrentThread(java.util.function.Consumer)}
 * （StatementInspector）で、一覧の本体（版／シリーズ）を読んだ<b>後</b>に発行された users の SELECT だけを数える・失敗させる
 * （認可判定など本体より前の照会は対象にしない）。実装がどの窓口で引いても検知できる。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1621 PR3 版の履歴 editorId・シリーズ createdBy の退会者 ID 秘匿（試練）")
class BlogRevisionSeriesWithdrawnUserIdIT extends AbstractMySqlIntegrationTest {

    private static final String REVISIONS = "/api/v1/blog/posts/{id}/revisions";
    private static final String SERIES = "/api/v1/blog/series";
    private static final Pattern SELECT_USERS = Pattern.compile("^\\s*select\\b.*\\b(from|join)\\s+users\\b",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long teamId;
    private Long otherTeamId;
    private Long adminId;
    private Long memberId;
    private Long otherAdminId;
    private Long systemAdminId;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "退会ID秘匿のチーム", "withdrawn-id-team-" + key);
        otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "退会ID秘匿の他チーム", "withdrawn-id-other-" + key);
        adminId = saveUser("admin");
        memberId = saveUser("member");
        otherAdminId = saveUser("other-admin");
        systemAdminId = saveUser("sysadmin");
        MembershipTestHelper.insertUserRole(em, adminId, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, adminId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, otherAdminId, "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertMembership(em, otherAdminId, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, systemAdminId, "SYSTEM_ADMIN", null, null);
        em.flush();
    }

    // ═════════════════════════════════════════════════════════════════════
    // 版の履歴（editorId）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("版の履歴 editorId")
    class Revisions {

        @Test
        @DisplayName("AC-6: 退会受付中・パージ済みの編集者の版は editorId が null。有効な編集者の版は従来どおり ID が出る（AC-9 一部欠損: その人だけ null）")
        void AC6_退会者のeditorIdはnull() throws Exception {
            Long pending = saveUser("rev-pending");
            Long purged = saveUser("rev-purged");
            Long post = newPost();
            Long rActive = revision(post, 1, adminId);
            Long rPending = revision(post, 2, pending);
            Long rPurged = revision(post, 3, purged);
            requestWithdrawal(pending);
            purge(purged);

            Map<Long, JsonNode> rows = revisionsById(okJson(get(REVISIONS, post), memberId));
            assertThat(rows.get(rActive).path("editorId").asLong()).isEqualTo(adminId);
            assertThat(rows.get(rPending).hasNonNull("editorId")).as("受付中の editorId").isFalse();
            assertThat(rows.get(rPurged).hasNonNull("editorId")).as("パージ済みの editorId").isFalse();
        }

        @Test
        @DisplayName("AC-7: 全版の編集者が退会者・ID 0・null・同じ退会者の重複でも 200 で、どの版にも editorId を出さない")
        void AC7_全員退会者でも500にならない() throws Exception {
            Long pending = saveUser("rev-all-pending");
            Long purged = saveUser("rev-all-purged");
            Long post = newPost();
            revision(post, 1, pending);
            revision(post, 2, pending);
            revision(post, 3, purged);
            revision(post, 4, 0L);
            revision(post, 5, null);
            requestWithdrawal(pending);
            purge(purged);

            JsonNode data = okJson(get(REVISIONS, post), memberId).path("data");
            assertThat(data.size()).isEqualTo(5);
            for (JsonNode r : data) {
                assertThat(r.hasNonNull("editorId")).as("版: %s", r).isFalse();
            }
        }

        @Test
        @DisplayName("AC-8: 受付中は null、取消後は editorId が戻り、再退会でまた null")
        void AC8_受付取消再退会() throws Exception {
            Long editor = saveUser("rev-cancel");
            Long post = newPost();
            Long rev = revision(post, 1, editor);

            requestWithdrawal(editor);
            assertThat(revisionsById(okJson(get(REVISIONS, post), memberId)).get(rev).hasNonNull("editorId")).isFalse();
            cancelWithdrawal(editor);
            assertThat(revisionsById(okJson(get(REVISIONS, post), memberId)).get(rev).path("editorId").asLong())
                    .as("取消後は ID が戻る").isEqualTo(editor);
            requestWithdrawal(editor);
            assertThat(revisionsById(okJson(get(REVISIONS, post), memberId)).get(rev).hasNonNull("editorId")).isFalse();
        }

        @Test
        @DisplayName("AC-8: 凍結（FROZEN・未退会）の編集者は対象外で editorId が出る")
        void AC8_凍結は対象外() throws Exception {
            Long frozen = saveUser("rev-frozen");
            Long post = newPost();
            Long rev = revision(post, 1, frozen);
            em.createNativeQuery("UPDATE users SET status = 'FROZEN' WHERE id = :id").setParameter("id", frozen)
                    .executeUpdate();

            assertThat(revisionsById(okJson(get(REVISIONS, post), memberId)).get(rev).path("editorId").asLong())
                    .isEqualTo(frozen);
        }

        @Test
        @DisplayName("AC-9: 版を読んだ後の利用者照会が例外なら握りつぶさず 500 で、旧 ID も版の題名も返さない")
        void AC9_照会例外は伝播する() throws Exception {
            Long pending = saveUser("rev-fail");
            Long post = newPost();
            revision(post, 1, pending);
            requestWithdrawal(pending);

            MvcResult res = performFailingUsersAfter(get(REVISIONS, post), memberId, "blog_post_revisions");
            assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(500);
            assertThat(body(res)).doesNotContain("\"editorId\"").doesNotContain("版の題1");
        }

        @Test
        @DisplayName("AC-10: 未ログインは 401、他チーム管理者・SYSTEM_ADMIN は所属外として従来どおり 404 CMS_001（同一応答）で、どれも editorId を返さない")
        void AC10_認可境界は従来どおり() throws Exception {
            Long pending = saveUser("rev-authz");
            Long post = newPost();
            revision(post, 1, pending);
            requestWithdrawal(pending);

            MvcResult anonymous = perform(get(REVISIONS, post), null);
            assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);
            MvcResult other = perform(get(REVISIONS, post), otherAdminId);
            MvcResult sysadmin = perform(get(REVISIONS, post), systemAdminId);
            assertThat(other.getResponse().getStatus()).as(body(other)).isEqualTo(404);
            assertThat(json(other).path("error").path("code").asText()).isEqualTo("CMS_001");
            assertThat(sysadmin.getResponse().getStatus()).as("SYSTEM_ADMIN は部外者と同一応答").isEqualTo(404);
            assertThat(json(sysadmin).path("error").path("code").asText()).isEqualTo("CMS_001");
            for (MvcResult r : List.of(anonymous, other, sysadmin)) {
                assertThat(body(r)).doesNotContain("\"editorId\"");
            }
            // 所属者（本人以外の一般メンバー）は従来どおり閲覧でき、退会者の editorId だけ null
            JsonNode data = okJson(get(REVISIONS, post), memberId).path("data");
            assertThat(data.get(0).hasNonNull("editorId")).isFalse();
        }

        @Test
        @DisplayName("AC-11: 版を読んだ後の利用者照会は 1 回以内で、編集者 1 人でも 8 人（有効・受付中・パージ済みの混在）でも同じ")
        void AC11_照会は1回以内() throws Exception {
            Long postOne = newPost();
            for (int i = 1; i <= 8; i++) {
                revision(postOne, i, adminId);
            }
            Long postMany = newPost();
            for (int i = 1; i <= 8; i++) {
                Long editor = saveUser("rev-many-" + i);
                revision(postMany, i, editor);
                if (i % 3 == 1) {
                    requestWithdrawal(editor);
                } else if (i % 3 == 2) {
                    purge(editor);
                }
            }

            int one = usersSelectsAfter(get(REVISIONS, postOne), memberId, "blog_post_revisions");
            int many = usersSelectsAfter(get(REVISIONS, postMany), memberId, "blog_post_revisions");
            assertThat(many).as("人数に比例しない（1 人: %d, 8 人: %d）", one, many).isEqualTo(one);
            assertThat(many).isLessThanOrEqualTo(1);
        }

        @Test
        @DisplayName("AC-11: 全版の編集者が null・0 なら利用者を照会しない")
        void AC11_全nullと0なら照会しない() throws Exception {
            Long post = newPost();
            revision(post, 1, null);
            revision(post, 2, 0L);
            revision(post, 3, null);

            assertThat(usersSelectsAfter(get(REVISIONS, post), memberId, "blog_post_revisions")).isZero();
        }
    }

    // ═════════════════════════════════════════════════════════════════════
    // シリーズ（createdBy）
    // ═════════════════════════════════════════════════════════════════════

    @Nested
    @DisplayName("シリーズ createdBy")
    class Series {

        @Test
        @DisplayName("AC-6: シリーズ一覧で、作成者が退会受付中・パージ済みのシリーズは createdBy が null。有効な作成者は従来どおり（AC-9 一部欠損: その人だけ null）")
        void AC6_一覧の退会者createdByはnull() throws Exception {
            Long pending = saveUser("ser-pending");
            Long purged = saveUser("ser-purged");
            Long sActive = series(adminId, "有効の連載");
            Long sPending = series(pending, "受付中の連載");
            Long sPurged = series(purged, "パージの連載");
            requestWithdrawal(pending);
            purge(purged);

            Map<Long, JsonNode> rows = seriesById(okJson(get(SERIES).param("teamId", teamId.toString()), memberId));
            assertThat(rows.get(sActive).path("createdBy").asLong()).isEqualTo(adminId);
            assertThat(rows.get(sPending).hasNonNull("createdBy")).as("受付中の createdBy").isFalse();
            assertThat(rows.get(sPurged).hasNonNull("createdBy")).as("パージ済みの createdBy").isFalse();
        }

        @Test
        @DisplayName("AC-6: 作成者が退会者のシリーズを管理者が更新すると 200 で、応答の createdBy は null（受付中・パージ済みの両方）")
        void AC6_更新応答の退会者createdByはnull() throws Exception {
            Long pending = saveUser("ser-upd-pending");
            Long purged = saveUser("ser-upd-purged");
            Long sPending = series(pending, "更新前A");
            Long sPurged = series(purged, "更新前B");
            requestWithdrawal(pending);
            purge(purged);

            for (Long id : List.of(sPending, sPurged)) {
                JsonNode data = okJson(put(SERIES + "/{id}", id).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"name\":\"改題\",\"description\":null}"), adminId).path("data");
                assertThat(data.path("name").asText()).isEqualTo("改題");
                assertThat(data.hasNonNull("createdBy")).as("シリーズ %d の更新応答: %s", id, data).isFalse();
            }
        }

        @Test
        @DisplayName("AC-6（対照）: 有効な作成者のシリーズの更新応答は createdBy が従来どおり出る")
        void AC6_有効作成者の更新は従来どおり() throws Exception {
            Long id = series(memberId, "有効作成者の連載");
            JsonNode data = okJson(put(SERIES + "/{id}", id).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"改題\",\"description\":null}"), adminId).path("data");
            assertThat(data.path("createdBy").asLong()).isEqualTo(memberId);
        }

        @Test
        @DisplayName("AC-7: 全シリーズの作成者が退会者・ID 0・null・同じ退会者の重複でも 200 で、どれにも createdBy を出さない")
        void AC7_全員退会者でも500にならない() throws Exception {
            Long pending = saveUser("ser-all-pending");
            Long purged = saveUser("ser-all-purged");
            series(pending, "全1");
            series(pending, "全2");
            series(purged, "全3");
            series(0L, "全4");
            series(null, "全5");
            requestWithdrawal(pending);
            purge(purged);

            JsonNode data = okJson(get(SERIES).param("teamId", teamId.toString()), memberId).path("data");
            assertThat(data.size()).isEqualTo(5);
            for (JsonNode s : data) {
                assertThat(s.hasNonNull("createdBy")).as("シリーズ: %s", s).isFalse();
            }
        }

        @Test
        @DisplayName("AC-8: 受付中は null、取消後は createdBy が戻り、再退会でまた null。凍結（未退会）は対象外")
        void AC8_受付取消再退会と凍結() throws Exception {
            Long creator = saveUser("ser-cancel");
            Long frozen = saveUser("ser-frozen");
            Long sCancel = series(creator, "取消の連載");
            Long sFrozen = series(frozen, "凍結の連載");
            em.createNativeQuery("UPDATE users SET status = 'FROZEN' WHERE id = :id").setParameter("id", frozen)
                    .executeUpdate();

            requestWithdrawal(creator);
            Map<Long, JsonNode> rows = seriesById(okJson(get(SERIES).param("teamId", teamId.toString()), memberId));
            assertThat(rows.get(sCancel).hasNonNull("createdBy")).isFalse();
            assertThat(rows.get(sFrozen).path("createdBy").asLong()).as("凍結は対象外").isEqualTo(frozen);

            cancelWithdrawal(creator);
            rows = seriesById(okJson(get(SERIES).param("teamId", teamId.toString()), memberId));
            assertThat(rows.get(sCancel).path("createdBy").asLong()).as("取消後は ID が戻る").isEqualTo(creator);

            requestWithdrawal(creator);
            rows = seriesById(okJson(get(SERIES).param("teamId", teamId.toString()), memberId));
            assertThat(rows.get(sCancel).hasNonNull("createdBy")).isFalse();
        }

        @Test
        @DisplayName("AC-9: シリーズを読んだ後の利用者照会が例外なら握りつぶさず 500 で、旧 ID もシリーズ名も返さない")
        void AC9_照会例外は伝播する() throws Exception {
            Long pending = saveUser("ser-fail");
            series(pending, "故障の連載");
            requestWithdrawal(pending);

            MvcResult res = performFailingUsersAfter(get(SERIES).param("teamId", teamId.toString()), memberId,
                    "blog_post_series");
            assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(500);
            assertThat(body(res)).doesNotContain("\"createdBy\"").doesNotContain("故障の連載");
        }

        @Test
        @DisplayName("AC-9: シリーズ更新で作成者の照会が例外なら 500 で、更新は確定しない（DB 上のシリーズ名が変わらない）")
        void AC9_更新は照会失敗時に残らない() throws Exception {
            Long pending = saveUser("ser-upd-fail");
            Long id = series(pending, "更新前の連載");
            requestWithdrawal(pending);
            em.flush();
            String before = em.find(BlogPostSeriesEntity.class, id).getName();
            em.clear();

            MvcResult res = performFailingUsersAfter(put(SERIES + "/{id}", id).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"name\":\"改題されてはならない\",\"description\":null}"), adminId,
                    "blog_post_series");
            assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(500);
            assertThat(body(res)).doesNotContain("\"createdBy\"");
            em.clear();
            assertThat(em.find(BlogPostSeriesEntity.class, id).getName()).isEqualTo(before);
        }

        @Test
        @DisplayName("AC-10: 未ログインは 401、他チーム管理者・SYSTEM_ADMIN の一覧・更新は従来どおり拒否（SYSTEM_ADMIN は部外者と同一応答）で、createdBy を返さない")
        void AC10_認可境界は従来どおり() throws Exception {
            Long pending = saveUser("ser-authz");
            Long id = series(pending, "境界の連載");
            requestWithdrawal(pending);

            MvcResult anonymous = perform(get(SERIES).param("teamId", teamId.toString()), null);
            assertThat(anonymous.getResponse().getStatus()).isEqualTo(401);

            MvcResult otherList = perform(get(SERIES).param("teamId", teamId.toString()), otherAdminId);
            MvcResult sysList = perform(get(SERIES).param("teamId", teamId.toString()), systemAdminId);
            assertThat(otherList.getResponse().getStatus()).as(body(otherList)).isBetween(400, 499);
            assertThat(sysList.getResponse().getStatus()).isEqualTo(otherList.getResponse().getStatus());
            assertThat(json(sysList).path("error").path("code").asText())
                    .isEqualTo(json(otherList).path("error").path("code").asText());

            String update = "{\"name\":\"乗っ取り\",\"description\":null}";
            MvcResult otherUpdate = perform(put(SERIES + "/{id}", id).contentType(MediaType.APPLICATION_JSON)
                    .content(update), otherAdminId);
            assertThat(otherUpdate.getResponse().getStatus()).as(body(otherUpdate)).isEqualTo(403);
            MvcResult sysUpdate = perform(put(SERIES + "/{id}", id).contentType(MediaType.APPLICATION_JSON)
                    .content(update), systemAdminId);
            assertThat(sysUpdate.getResponse().getStatus()).as(body(sysUpdate)).isEqualTo(403);

            for (MvcResult r : List.of(anonymous, otherList, sysList, otherUpdate, sysUpdate)) {
                assertThat(body(r)).doesNotContain("\"createdBy\"");
            }
        }

        @Test
        @DisplayName("AC-11: シリーズを読んだ後の利用者照会は 1 回以内で、作成者 1 人でも 8 人（混在）でも同じ。全員 null・0 なら照会しない")
        void AC11_照会は1回以内() throws Exception {
            Long otherTeam = TeamOrgFixtureHelper.insertTeam(em, "照会回数のチーム", "withdrawn-id-q-" + key);
            Long nullTeam = TeamOrgFixtureHelper.insertTeam(em, "照会回数null", "withdrawn-id-qn-" + key);
            MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, otherTeam, RoleKind.MEMBER);
            MembershipTestHelper.insertMembership(em, memberId, ScopeType.TEAM, nullTeam, RoleKind.MEMBER);
            for (int i = 0; i < 8; i++) {
                series(teamId, adminId, "一人" + i);
            }
            for (int i = 0; i < 8; i++) {
                Long creator = saveUser("ser-many-" + i);
                series(otherTeam, creator, "多人" + i);
                if (i % 3 == 1) {
                    requestWithdrawal(creator);
                } else if (i % 3 == 2) {
                    purge(creator);
                }
            }
            for (int i = 0; i < 4; i++) {
                series(nullTeam, i % 2 == 0 ? null : 0L, "null" + i);
            }
            em.flush();

            int one = usersSelectsAfter(get(SERIES).param("teamId", teamId.toString()), memberId, "blog_post_series");
            int many = usersSelectsAfter(get(SERIES).param("teamId", otherTeam.toString()), memberId,
                    "blog_post_series");
            int none = usersSelectsAfter(get(SERIES).param("teamId", nullTeam.toString()), memberId,
                    "blog_post_series");
            assertThat(many).as("人数に比例しない（1 人: %d, 8 人: %d）", one, many).isEqualTo(one);
            assertThat(many).isLessThanOrEqualTo(1);
            assertThat(none).as("全員 null・0 なら照会しない").isZero();
        }
    }

    // ------------------------------------------------------------------
    // HTTP・計測
    // ------------------------------------------------------------------

    private MvcResult perform(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
        em.flush();
        MvcResult result = mockMvc.perform(viewer == null ? request : request.with(user(viewer.toString())))
                .andReturn();
        em.flush();
        em.clear();
        return result;
    }

    private JsonNode okJson(MockHttpServletRequestBuilder request, Long viewer) throws Exception {
        MvcResult res = perform(request, viewer);
        assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        return json(res);
    }

    /** 一覧の本体（{@code bodyTable} の SELECT）より後に発行された users の SELECT の本数。 */
    private int usersSelectsAfter(MockHttpServletRequestBuilder request, Long viewer, String bodyTable)
            throws Exception {
        em.flush();
        AtomicBoolean bodyRead = new AtomicBoolean(false);
        AtomicInteger users = new AtomicInteger();
        try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
            String s = sql.toLowerCase(Locale.ROOT);
            if (bodyRead.get() && SELECT_USERS.matcher(s).find()) {
                users.incrementAndGet();
            }
            if (s.startsWith("select") && s.contains(bodyTable)) {
                bodyRead.set(true);
            }
        })) {
            MvcResult res = perform(request, viewer);
            assertThat(res.getResponse().getStatus()).as(body(res)).isEqualTo(200);
        }
        assertThat(bodyRead.get()).as("本体（%s）を読んだこと", bodyTable).isTrue();
        return users.get();
    }

    /** 一覧の本体を読んだ後の users の SELECT を失敗させて呼ぶ。 */
    private MvcResult performFailingUsersAfter(MockHttpServletRequestBuilder request, Long viewer, String bodyTable)
            throws Exception {
        em.flush();
        AtomicBoolean bodyRead = new AtomicBoolean(false);
        try (var capture = SqlIntentCounter.captureCurrentThread(sql -> {
            String s = sql.toLowerCase(Locale.ROOT);
            if (bodyRead.get() && SELECT_USERS.matcher(s).find()) {
                throw new IllegalStateException("AC-9 試練: 差し込んだ利用者照会の失敗");
            }
            if (s.startsWith("select") && s.contains(bodyTable)) {
                bodyRead.set(true);
            }
        })) {
            return perform(request, viewer);
        }
    }

    private JsonNode json(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString();
    }

    private static Map<Long, JsonNode> revisionsById(JsonNode body) {
        Map<Long, JsonNode> rows = new HashMap<>();
        body.path("data").forEach(r -> rows.put(r.path("id").asLong(), r));
        return rows;
    }

    private static Map<Long, JsonNode> seriesById(JsonNode body) {
        return revisionsById(body);
    }

    // ------------------------------------------------------------------
    // fixture
    // ------------------------------------------------------------------

    private Long saveUser(String role) {
        UserEntity entity = UserEntity.builder().email("withdrawn-id-" + role + "-" + key + "@example.com")
                .lastName("試練").firstName(role).displayName("退会ID " + role).isSearchable(false)
                .locale("ja").timezone("Asia/Tokyo").status(UserEntity.UserStatus.ACTIVE).build();
        em.persist(entity);
        em.flush();
        return entity.getId();
    }

    private void requestWithdrawal(Long userId) {
        em.flush();
        em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id").setParameter("id", userId)
                .executeUpdate();
        em.clear();
    }

    private void cancelWithdrawal(Long userId) {
        em.flush();
        em.createNativeQuery("UPDATE users SET deleted_at = NULL WHERE id = :id").setParameter("id", userId)
                .executeUpdate();
        em.clear();
    }

    /** パージ（users 行の物理削除。版・シリーズの列は孤児 ID のまま残る）。 */
    private void purge(Long userId) {
        em.flush();
        em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id").setParameter("id", userId).executeUpdate();
        em.createNativeQuery("DELETE FROM memberships WHERE user_id = :id").setParameter("id", userId).executeUpdate();
        em.createNativeQuery("DELETE FROM users WHERE id = :id").setParameter("id", userId).executeUpdate();
        em.clear();
    }

    /** チームのメンバー限定・公開済み記事（作者はチーム管理者）。 */
    private Long newPost() {
        String slug = "withdrawn-id-" + UUID.randomUUID();
        BlogPostEntity post = BlogPostEntity.builder().teamId(teamId).authorId(adminId)
                .title("版の履歴の記事 " + slug).slug(slug).body("本文 " + slug)
                .postType(PostType.BLOG).visibility(Visibility.MEMBERS_ONLY).status(PostStatus.PUBLISHED)
                .publishedAt(LocalDateTime.now().minusDays(1)).readingTimeMinutes((short) 1).build();
        em.persist(post);
        em.flush();
        return post.getId();
    }

    private Long revision(Long postId, int number, Long editorId) {
        BlogPostRevisionEntity revision = BlogPostRevisionEntity.builder().blogPostId(postId)
                .revisionNumber(number).title("版の題" + number).body("版の本文" + number).editorId(editorId).build();
        em.persist(revision);
        em.flush();
        return revision.getId();
    }

    private Long series(Long createdBy, String name) {
        return series(teamId, createdBy, name);
    }

    private Long series(Long scopeTeamId, Long createdBy, String name) {
        BlogPostSeriesEntity entity = BlogPostSeriesEntity.builder().teamId(scopeTeamId).name(name + "-" + key)
                .createdBy(createdBy).build();
        em.persist(entity);
        em.flush();
        return entity.getId();
    }
}
