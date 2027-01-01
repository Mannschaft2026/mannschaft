package com.mannschaft.app.admin;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.entity.FeedbackSubmissionEntity;
import com.mannschaft.app.admin.entity.FeedbackSubmissionEntity.FeedbackSubmissionEntityBuilder;
import com.mannschaft.app.admin.repository.FeedbackSubmissionRepository;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * 目安箱の「誰に何が見えるか」の契約テスト（CMP-261225-1452。実 Security フィルタ・実 MySQL）。
 *
 * <ul>
 *   <li>匿名投稿の投稿者 ID は、チーム・組織の管理者・運営・本人のどの経路の応答にも出ない</li>
 *   <li>投票はその意見を見られる人だけができ、見られない人への応答は存在しない番号と本文まで一致する</li>
 *   <li>運営用 API は運営宛て（GENERAL・scope_id が NULL）だけを扱う</li>
 *   <li>非公開チームで在籍を失い、ADMIN / DEPUTY_ADMIN のロールだけが残った元管理者は、部外者と同じ扱いになる
 *       （CMP-261228-0549。公開チーム・組織は従来どおり）</li>
 *   <li>運営ダッシュボードの未対応件数は運営宛ての OPEN の件数と一致する</li>
 * </ul>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("目安箱の可視性・匿名・運営用 API の契約テスト（CMP-261225-1452）")
class FeedbackVisibilityContractIT extends AbstractMySqlIntegrationTest {

    private static final String BASE = "/api/v1/feedbacks";
    private static final String ADMIN_BASE = "/api/v1/admin/feedbacks";
    private static final String SYSTEM_BASE = "/api/v1/system-admin/feedbacks";
    private static final long NONEXISTENT_ID = 987_654_321_012L;

    private static final String RESPOND_BODY = "{\"adminResponse\":\"回答\",\"isPublicResponse\":true}";
    private static final String STATUS_BODY = "{\"status\":\"CLOSED\"}";

    /** 投票・閲覧する側の立場。ID は応答本文に紛れない桁の固定値。 */
    private enum Viewer {
        SUBMITTER(926122501L),
        ADMIN(926122502L),
        ROLE_ONLY_ADMIN(926122503L),
        DEPUTY(926122504L),
        MEMBER(926122505L),
        LEFT_MEMBER(926122506L),
        OTHER_ADMIN(926122507L),
        OUTSIDER(926122508L),
        SYSTEM_ADMIN(926122509L),
        SUPPORTER(926122510L),
        LEFT_ADMIN(926122511L),
        ROLE_ONLY_DEPUTY(926122512L),
        LEFT_DEPUTY(926122513L);

        private final Long id;

        Viewer(Long id) {
            this.id = id;
        }
    }

    private record Response(int status, String body) { }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private FeedbackSubmissionRepository feedbackRepository;
    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long organizationId;

    @BeforeEach
    void setUp() {
        for (Viewer viewer : Viewer.values()) {
            MembershipTestHelper.insertActiveUser(em, viewer.id);
        }
        String nonce = Long.toUnsignedString(System.nanoTime(), Character.MAX_RADIX);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "目安箱可視性" + nonce, "fbvis-t-" + nonce);
        organizationId = TeamOrgFixtureHelper.insertOrganization(em, "目安箱可視性" + nonce, "fbvis-o-" + nonce);
        Long otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "目安箱別" + nonce, "fbvis-u-" + nonce);
        Long otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "目安箱別" + nonce, "fbvis-p-" + nonce);

        for (Viewer viewer : List.of(Viewer.SUBMITTER, Viewer.ADMIN, Viewer.DEPUTY, Viewer.MEMBER, Viewer.LEFT_MEMBER,
                Viewer.LEFT_ADMIN, Viewer.LEFT_DEPUTY)) {
            joinBoth(viewer, RoleKind.MEMBER);
        }
        joinBoth(Viewer.SUPPORTER, RoleKind.SUPPORTER);
        for (Viewer viewer : List.of(Viewer.LEFT_MEMBER, Viewer.LEFT_ADMIN, Viewer.LEFT_DEPUTY)) {
            leaveBoth(viewer);
        }
        for (Viewer viewer : List.of(Viewer.ADMIN, Viewer.ROLE_ONLY_ADMIN, Viewer.LEFT_ADMIN)) {
            MembershipTestHelper.insertUserRole(em, viewer.id, "ADMIN", teamId, null);
            MembershipTestHelper.insertUserRole(em, viewer.id, "ADMIN", null, organizationId);
        }
        for (Viewer viewer : List.of(Viewer.DEPUTY, Viewer.ROLE_ONLY_DEPUTY, Viewer.LEFT_DEPUTY)) {
            MembershipTestHelper.insertUserRole(em, viewer.id, "DEPUTY_ADMIN", teamId, null);
            MembershipTestHelper.insertUserRole(em, viewer.id, "DEPUTY_ADMIN", null, organizationId);
        }
        MembershipTestHelper.insertMembership(
                em, Viewer.OTHER_ADMIN.id, ScopeType.TEAM, otherTeamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(
                em, Viewer.OTHER_ADMIN.id, ScopeType.ORGANIZATION, otherOrgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, Viewer.OTHER_ADMIN.id, "ADMIN", otherTeamId, null);
        MembershipTestHelper.insertUserRole(em, Viewer.OTHER_ADMIN.id, "ADMIN", null, otherOrgId);
        MembershipTestHelper.insertUserRole(em, Viewer.SYSTEM_ADMIN.id, "SYSTEM_ADMIN", null, null);
        em.flush();
        em.clear();
    }

    // ── 匿名の投稿者 ID ──

    @ParameterizedTest(name = "{0} 宛て・匿名={1}")
    @CsvSource({"TEAM,true", "TEAM,false", "ORGANIZATION,true", "ORGANIZATION,false", "GENERAL,true", "GENERAL,false"})
    @DisplayName("投稿者 ID は非匿名のときだけ、投稿直後・本人の一覧・管理側の一覧・回答・状態変更の応答に出る")
    void 投稿者IDは非匿名のときだけ出る(String scopeType, boolean anonymous) throws Exception {
        boolean general = "GENERAL".equals(scopeType);
        Viewer manager = general ? Viewer.SYSTEM_ADMIN : Viewer.ADMIN;
        String manageBase = general ? SYSTEM_BASE : ADMIN_BASE;
        MockHttpServletRequestBuilder list = get(manageBase);
        if (!general) {
            list.param("scopeType", scopeType).param("scopeId", scopeIdOf(scopeType).toString());
        }

        Response created = call(Viewer.SUBMITTER, post(BASE).contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(objectMapper.createObjectNode()
                        .put("scopeType", scopeType).put("scopeId", scopeIdOf(scopeType))
                        .put("category", "IDEA").put("title", "題").put("body", "本文")
                        .put("isAnonymous", anonymous))));
        assertThat(created.status()).isEqualTo(201);
        long id = json(created).at("/data/id").asLong();
        flushAndClear();

        assertSubmittedBy(json(created).at("/data"), created, anonymous);
        Response mine = call(Viewer.SUBMITTER, get(BASE + "/me"));
        assertSubmittedBy(rowOf(mine, id), mine, anonymous);
        Response listed = call(manager, list);
        assertSubmittedBy(rowOf(listed, id), listed, anonymous);
        Response statusChanged = call(manager, patchJson(manageBase + "/" + id + "/status", "{\"status\":\"IN_PROGRESS\"}"));
        assertSubmittedBy(json(statusChanged).at("/data"), statusChanged, anonymous);
        Response responded = call(manager, patchJson(manageBase + "/" + id + "/respond", RESPOND_BODY));
        assertSubmittedBy(json(responded).at("/data"), responded, anonymous);

        // 悪質投稿の追跡用に DB には残る
        flushAndClear();
        assertThat(feedbackRepository.findById(id).orElseThrow().getSubmittedBy()).isEqualTo(Viewer.SUBMITTER.id);
    }

    // ── 投票できる人 ──

    @ParameterizedTest(name = "{0} 宛て × {1}: 非公開={2} 公開回答付き={3}")
    @CsvSource({
            "TEAM,SUBMITTER,201,201", "TEAM,ADMIN,201,201", "TEAM,ROLE_ONLY_ADMIN,201,201", "TEAM,DEPUTY,201,201",
            "TEAM,MEMBER,404,201", "TEAM,SUPPORTER,404,201", "TEAM,LEFT_MEMBER,404,404", "TEAM,OTHER_ADMIN,404,404",
            "TEAM,OUTSIDER,404,404", "TEAM,SYSTEM_ADMIN,404,404",
            "ORGANIZATION,SUBMITTER,201,201", "ORGANIZATION,ADMIN,201,201", "ORGANIZATION,ROLE_ONLY_ADMIN,201,201",
            "ORGANIZATION,DEPUTY,201,201", "ORGANIZATION,MEMBER,404,201",
            "ORGANIZATION,SUPPORTER,404,201", "ORGANIZATION,LEFT_MEMBER,404,404",
            "ORGANIZATION,OTHER_ADMIN,404,404", "ORGANIZATION,OUTSIDER,404,404", "ORGANIZATION,SYSTEM_ADMIN,404,404",
            "GENERAL,SUBMITTER,201,201", "GENERAL,SYSTEM_ADMIN,201,201", "GENERAL,ADMIN,404,201",
            "GENERAL,DEPUTY,404,201", "GENERAL,MEMBER,404,201", "GENERAL,LEFT_MEMBER,404,201",
            "GENERAL,OUTSIDER,404,201"
    })
    @DisplayName("投票はその意見を見られる人だけができ、拒否は存在しない番号と本文まで同じ")
    void 投票できる人(String scopeType, Viewer viewer, int privateStatus, int publicStatus) throws Exception {
        assertVote(viewer, saveOpen(scopeType, scopeIdOf(scopeType)), privateStatus);
        assertVote(viewer, savePublicResponse(scopeType, FeedbackStatus.RESPONDED), publicStatus);
    }

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"TEAM", "ORGANIZATION"})
    @DisplayName("投稿者本人は脱退後も自分の意見に投票できる")
    void 投稿者本人は脱退後も投票できる(String scopeType) throws Exception {
        leaveBoth(Viewer.SUBMITTER);
        assertVote(Viewer.SUBMITTER, saveOpen(scopeType, scopeIdOf(scopeType)), 201);
    }

    @ParameterizedTest(name = "{0} 宛て × {1}")
    @CsvSource({"TEAM,MEMBER", "ORGANIZATION,MEMBER", "GENERAL,OUTSIDER"})
    @DisplayName("公開回答付きの判定: 公開回答が実在すれば状態によらず可。回答が無い・非公開の回答は不可")
    void 公開回答付きの判定(String scopeType, Viewer viewer) throws Exception {
        assertVote(viewer, savePublicResponse(scopeType, FeedbackStatus.CLOSED), 201);
        assertVote(viewer, savePublicResponse(scopeType, FeedbackStatus.IN_PROGRESS), 201);
        // 状態変更 API は回答を伴わずに RESPONDED へ進められる。状態だけで公開扱いにしない
        assertVote(viewer, save(base(scopeType, scopeIdOf(scopeType)).status(FeedbackStatus.RESPONDED)), 404);
        assertVote(viewer, save(base(scopeType, scopeIdOf(scopeType))
                .status(FeedbackStatus.RESPONDED).isPublicResponse(true)), 404);
        assertVote(viewer, save(responded(scopeType, FeedbackStatus.RESPONDED).isPublicResponse(false)), 404);
    }

    @ParameterizedTest(name = "scopeType={0} scopeId あり={1}")
    @CsvSource({"TEAM,false", "ORGANIZATION,false", "PLATFORM,false", "COMMITTEE,true", "GENERAL,true"})
    @DisplayName("宛先が壊れた行は誰が投票しても 404 で、500 にならない")
    void 宛先が壊れた行は404(String scopeType, boolean withScopeId) throws Exception {
        for (Viewer viewer : List.of(Viewer.SUBMITTER, Viewer.ADMIN, Viewer.SYSTEM_ADMIN)) {
            Long id = save(responded(scopeType, FeedbackStatus.RESPONDED).scopeId(withScopeId ? teamId : null));
            assertVote(viewer, id, 404);
        }
    }

    @Test
    @DisplayName("見える間の二重投票は 409、見えなくなった後は投票済みでも 404（可視性の判定が先）")
    void 可視性の判定は重複の判定より先() throws Exception {
        Long id = savePublicResponse("TEAM", FeedbackStatus.RESPONDED);
        assertThat(call(Viewer.MEMBER, votes(id)).status()).isEqualTo(201);

        Response duplicate = call(Viewer.MEMBER, votes(id));
        assertThat(duplicate.status()).isEqualTo(409);
        assertThat(json(duplicate).at("/error/code").asText()).isEqualTo("ADMIN_FB_005");

        leaveBoth(Viewer.MEMBER);
        assertSameAsNonexistent(call(Viewer.MEMBER, votes(id)), call(Viewer.MEMBER, votes(NONEXISTENT_ID)));
        assertThat(countVotes(id)).isEqualTo(1);
    }

    @Test
    @DisplayName("脱退後も自分の票は取り消せる。票が無ければ意見の有無によらず同じ 404")
    void 脱退後も取り消せる() throws Exception {
        Long id = savePublicResponse("TEAM", FeedbackStatus.RESPONDED);
        assertThat(call(Viewer.MEMBER, votes(id)).status()).isEqualTo(201);
        leaveBoth(Viewer.MEMBER);

        assertThat(call(Viewer.MEMBER, delete(BASE + "/" + id + "/votes")).status()).isEqualTo(204);
        assertThat(countVotes(id)).isZero();

        Response existing = call(Viewer.MEMBER, delete(BASE + "/" + id + "/votes"));
        Response nonexistent = call(Viewer.MEMBER, delete(BASE + "/" + NONEXISTENT_ID + "/votes"));
        assertThat(existing.status()).isEqualTo(404);
        assertThat(json(existing).at("/error/code").asText()).isEqualTo("ADMIN_FB_006");
        assertThat(existing).isEqualTo(nonexistent);
    }

    // ── 在籍を失ってロールだけが残った元管理者（CMP-261228-0549） ──

    @ParameterizedTest(name = "{0}")
    @EnumSource(value = Viewer.class, names = {"ROLE_ONLY_ADMIN", "LEFT_ADMIN", "ROLE_ONLY_DEPUTY", "LEFT_DEPUTY"})
    @DisplayName("非公開チームの元管理者は、一覧・回答・状態変更・投票のどれでも部外者と同じ応答になり、行と票は変わらない")
    void 非公開チームの元管理者は部外者と同じ(Viewer viewer) throws Exception {
        makeTeamMembersOnly();
        Long open = saveOpen("TEAM", teamId);
        Long responded = savePublicResponse("TEAM", FeedbackStatus.RESPONDED);

        Response list = call(viewer, listOf("TEAM"));
        assertThat(list.status()).as(list.body()).isEqualTo(403);
        assertThat(json(list).at("/error/code").asText()).isEqualTo("COMMON_002");
        assertThat(list).isEqualTo(call(Viewer.OUTSIDER, listOf("TEAM")));

        for (Long id : List.of(open, responded)) {
            String before = row(id);
            for (String[] request : new String[][]{{"/respond", RESPOND_BODY}, {"/status", STATUS_BODY}}) {
                Response actual = call(viewer, patchJson(ADMIN_BASE + "/" + id + request[0], request[1]));
                assertSameAsNonexistent(actual,
                        call(viewer, patchJson(ADMIN_BASE + "/" + NONEXISTENT_ID + request[0], request[1])));
                assertThat(actual).isEqualTo(
                        call(Viewer.OUTSIDER, patchJson(ADMIN_BASE + "/" + id + request[0], request[1])));
                flushAndClear();
                assertThat(row(id)).as(request[0]).isEqualTo(before);
            }
            assertVote(viewer, id, 404);
        }
    }

    @Test
    @DisplayName("非公開チームの元管理者も、投稿者本人としてなら自分の意見に投票できる")
    void 非公開チームの元管理者も自分の意見には投票できる() throws Exception {
        makeTeamMembersOnly();
        assertVote(Viewer.LEFT_ADMIN, save(base("TEAM", teamId).submittedBy(Viewer.LEFT_ADMIN.id)), 201);
    }

    @ParameterizedTest(name = "{0} 宛て 非公開チーム={1} × {2}")
    @CsvSource({
            "TEAM,true,ADMIN", "TEAM,true,DEPUTY",
            "TEAM,false,ROLE_ONLY_ADMIN", "TEAM,false,LEFT_ADMIN", "TEAM,false,ROLE_ONLY_DEPUTY", "TEAM,false,LEFT_DEPUTY",
            "ORGANIZATION,true,ROLE_ONLY_ADMIN", "ORGANIZATION,true,LEFT_ADMIN",
            "ORGANIZATION,true,ROLE_ONLY_DEPUTY", "ORGANIZATION,true,LEFT_DEPUTY"
    })
    @DisplayName("非公開チームに在籍中の管理者と、公開チーム・組織の管理者は、従来どおり一覧・投票・状態変更・回答ができる")
    void 在籍中の管理者と公開チームと組織は従来どおり(String scopeType, boolean membersOnly, Viewer viewer) throws Exception {
        if (membersOnly) {
            makeTeamMembersOnly();
        }
        Long id = saveOpen(scopeType, scopeIdOf(scopeType));

        Response list = call(viewer, listOf(scopeType));
        assertThat(list.status()).as(list.body()).isEqualTo(200);
        assertThat(rowOf(list, id).get("title").asText()).isEqualTo("題");
        assertVote(viewer, id, 201);
        assertThat(call(viewer, patchJson(ADMIN_BASE + "/" + id + "/status", "{\"status\":\"IN_PROGRESS\"}")).status())
                .isEqualTo(200);
        assertThat(call(viewer, patchJson(ADMIN_BASE + "/" + id + "/respond", RESPOND_BODY)).status()).isEqualTo(200);
        flushAndClear();
        assertThat(feedbackRepository.findById(id).orElseThrow().getRespondedBy()).isEqualTo(viewer.id);
    }

    // ── 運営用 API ──

    @ParameterizedTest(name = "scopeType={0} scopeId あり={1}")
    @CsvSource({"TEAM,true", "ORGANIZATION,true", "GENERAL,true", "PLATFORM,false"})
    @DisplayName("運営用の回答・状態変更は運営宛て以外を存在しない番号と同じ 404 にし、行を変えない")
    void 運営用APIは運営宛てだけを扱う(String scopeType, boolean withScopeId) throws Exception {
        Long scopeId = withScopeId ? ("ORGANIZATION".equals(scopeType) ? organizationId : teamId) : null;
        Long open = save(base(scopeType, scopeId));
        Long responded = save(responded(scopeType, FeedbackStatus.RESPONDED).scopeId(scopeId));

        for (Long id : List.of(open, responded)) {
            String before = row(id);
            for (String[] request : new String[][]{
                    {"/respond", RESPOND_BODY}, {"/status", STATUS_BODY}, {"/status", "{\"status\":\"INVALID\"}"}}) {
                assertSameAsNonexistent(
                        call(Viewer.SYSTEM_ADMIN, patchJson(SYSTEM_BASE + "/" + id + request[0], request[1])),
                        call(Viewer.SYSTEM_ADMIN, patchJson(SYSTEM_BASE + "/" + NONEXISTENT_ID + request[0], request[1])));
                flushAndClear();
                assertThat(row(id)).as(scopeType + request[0]).isEqualTo(before);
            }
        }
    }

    @Test
    @DisplayName("運営用の回答・状態変更は運営宛てなら従来どおり動く（回答済みへの再回答は 409）")
    void 運営宛ては従来どおり操作できる() throws Exception {
        Long id = saveOpen("GENERAL", null);
        assertThat(call(Viewer.SYSTEM_ADMIN, patchJson(SYSTEM_BASE + "/" + id + "/respond", RESPOND_BODY)).status())
                .isEqualTo(200);
        assertThat(call(Viewer.SYSTEM_ADMIN, patchJson(SYSTEM_BASE + "/" + id + "/respond", RESPOND_BODY)).status())
                .isEqualTo(409);
        assertThat(call(Viewer.SYSTEM_ADMIN, patchJson(SYSTEM_BASE + "/" + id + "/status", STATUS_BODY)).status())
                .isEqualTo(200);
        flushAndClear();
        FeedbackSubmissionEntity saved = feedbackRepository.findById(id).orElseThrow();
        assertThat(saved.getStatus()).isEqualTo(FeedbackStatus.CLOSED);
        assertThat(saved.getAdminResponse()).isEqualTo("回答");
    }

    @Test
    @DisplayName("運営ダッシュボードの未対応件数は、DB の運営宛て OPEN の件数と一致する")
    void 未対応件数は運営宛てのOPENと一致する() throws Exception {
        saveOpen("GENERAL", null);
        saveOpen("GENERAL", null);
        savePublicResponse("GENERAL", FeedbackStatus.CLOSED);
        saveOpen("TEAM", teamId);
        long expected = ((Number) em.createNativeQuery("SELECT COUNT(*) FROM feedback_submissions "
                + "WHERE scope_type = 'GENERAL' AND scope_id IS NULL AND status = 'OPEN'").getSingleResult()).longValue();
        assertThat(expected).isGreaterThanOrEqualTo(2);

        Response dashboard = call(Viewer.SYSTEM_ADMIN, get("/api/v1/system-admin/dashboard"));

        assertThat(dashboard.status()).isEqualTo(200);
        assertThat(json(dashboard).at("/data/openFeedbacks").asLong()).isEqualTo(expected);
    }

    // ── helpers ──

    private void assertVote(Viewer viewer, Long feedbackId, int expectedStatus) throws Exception {
        Response response = call(viewer, votes(feedbackId));
        assertThat(response.status()).as(viewer + " の投票: " + row(feedbackId)).isEqualTo(expectedStatus);
        if (expectedStatus == 201) {
            assertThat(countVotes(feedbackId)).isEqualTo(1);
        } else {
            assertSameAsNonexistent(response, call(viewer, votes(NONEXISTENT_ID)));
            assertThat(countVotes(feedbackId)).isZero();
        }
    }

    private void assertSameAsNonexistent(Response actual, Response nonexistent) throws Exception {
        assertThat(nonexistent.status()).isEqualTo(404);
        assertThat(json(nonexistent).at("/error/code").asText()).isEqualTo("ADMIN_FB_003");
        assertThat(actual).isEqualTo(nonexistent);
    }

    private void assertSubmittedBy(JsonNode row, Response response, boolean anonymous) {
        assertThat(response.status()).isBetween(200, 201);
        assertThat(row.has("submittedBy")).as(response.body()).isTrue();
        assertThat(row.get("isAnonymous").asBoolean()).isEqualTo(anonymous);
        if (anonymous) {
            assertThat(row.get("submittedBy").isNull()).as(response.body()).isTrue();
            assertThat(response.body()).doesNotContain(Viewer.SUBMITTER.id.toString());
        } else {
            assertThat(row.get("submittedBy").asLong()).isEqualTo(Viewer.SUBMITTER.id);
        }
    }

    private JsonNode rowOf(Response response, long id) throws Exception {
        for (JsonNode row : json(response).at("/data")) {
            if (row.get("id").asLong() == id) {
                return row;
            }
        }
        throw new AssertionError("一覧に id=" + id + " が無い: " + response.body());
    }

    private Response call(Viewer viewer, MockHttpServletRequestBuilder request) throws Exception {
        List<SimpleGrantedAuthority> authorities = viewer == Viewer.SYSTEM_ADMIN
                ? List.of(new SimpleGrantedAuthority("ROLE_SYSTEM_ADMIN")) : List.of();
        var response = mockMvc.perform(request.with(authentication(
                        new UsernamePasswordAuthenticationToken(viewer.id.toString(), null, authorities))))
                .andReturn().getResponse();
        return new Response(response.getStatus(), response.getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode json(Response response) throws Exception {
        return objectMapper.readTree(response.body());
    }

    private MockHttpServletRequestBuilder listOf(String scopeType) {
        return get(ADMIN_BASE).param("scopeType", scopeType).param("scopeId", scopeIdOf(scopeType).toString());
    }

    /** チームを非公開（正式メンバー以上だけが中身を見られる公開範囲）にする。 */
    private void makeTeamMembersOnly() {
        assertThat(em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                .setParameter("id", teamId).executeUpdate()).isEqualTo(1);
        flushAndClear();
    }

    private static MockHttpServletRequestBuilder votes(long id) {
        return post(BASE + "/" + id + "/votes");
    }

    private static MockHttpServletRequestBuilder patchJson(String path, String body) {
        return patch(path).contentType(MediaType.APPLICATION_JSON).content(body);
    }

    private Long scopeIdOf(String scopeType) {
        return switch (scopeType) {
            case "TEAM" -> teamId;
            case "ORGANIZATION" -> organizationId;
            default -> null;
        };
    }

    private FeedbackSubmissionEntityBuilder<?, ?> base(String scopeType, Long scopeId) {
        return FeedbackSubmissionEntity.builder().scopeType(scopeType).scopeId(scopeId)
                .category("IDEA").title("題").body("本文").submittedBy(Viewer.SUBMITTER.id);
    }

    private FeedbackSubmissionEntityBuilder<?, ?> responded(String scopeType, FeedbackStatus status) {
        return base(scopeType, scopeIdOf(scopeType)).status(status).adminResponse("回答")
                .respondedBy(Viewer.ADMIN.id).respondedAt(LocalDateTime.of(2026, 12, 1, 10, 0)).isPublicResponse(true);
    }

    private Long saveOpen(String scopeType, Long scopeId) {
        return save(base(scopeType, scopeId));
    }

    private Long savePublicResponse(String scopeType, FeedbackStatus status) {
        return save(responded(scopeType, status));
    }

    private Long save(FeedbackSubmissionEntityBuilder<?, ?> builder) {
        Long id = feedbackRepository.saveAndFlush(builder.build()).getId();
        em.clear();
        return id;
    }

    private void joinBoth(Viewer viewer, RoleKind roleKind) {
        MembershipTestHelper.insertMembership(em, viewer.id, ScopeType.TEAM, teamId, roleKind);
        MembershipTestHelper.insertMembership(em, viewer.id, ScopeType.ORGANIZATION, organizationId, roleKind);
    }

    private void leaveBoth(Viewer viewer) {
        em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :userId")
                .setParameter("userId", viewer.id).executeUpdate();
        em.clear();
    }

    private long countVotes(Long feedbackId) {
        em.flush();
        return ((Number) em.createNativeQuery("SELECT COUNT(*) FROM feedback_votes WHERE feedback_id = :id")
                .setParameter("id", feedbackId).getSingleResult()).longValue();
    }

    private String row(Long id) {
        return (String) em.createNativeQuery("SELECT CONCAT_WS('|', scope_type, IFNULL(scope_id, 'null'), status, "
                        + "IFNULL(admin_response, 'null'), IFNULL(responded_by, 'null'), IFNULL(responded_at, 'null'), "
                        + "is_public_response + 0) FROM feedback_submissions WHERE id = :id")
                .setParameter("id", id).getSingleResult();
    }

    private void flushAndClear() {
        em.flush();
        em.clear();
    }
}
