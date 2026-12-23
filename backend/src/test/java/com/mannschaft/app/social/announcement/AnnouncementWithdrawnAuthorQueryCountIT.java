package com.mannschaft.app.social.announcement;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.UserStatusLookupService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.entity.ContentPaymentGateEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.social.announcement.WithdrawnAuthorFixtures.AuthorState;
import com.mannschaft.app.social.announcement.WithdrawnAuthorProbe.Observed;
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
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261218-1643 AC-6 試練（red 先行）: 退会者照会は<b>返却ページ当たり最大1回</b>。
 *
 * <p>数えるのは退会判定の SELECT（{@link WithdrawnAuthorProbe#WITHDRAWN_LOOKUP}）だけで、認証・認可の既存照会は除く。
 * 0件・全 null/0 は0回、全員退会者・混在・同一作者50件・別作者50人は1回。複数バッチの走査・課金 HIDDEN の除外・
 * 次ページ判定の余分行があっても、照会するのは<b>最終的に返すページの作者だけ</b>（filterExisting の引数と IN の個数で確かめる）。
 * テンプレート一覧も 1件・20件とも1回。</p>
 */
@AutoConfigureMockMvc
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261218-1643 AC-6 退会者照会の回数（返却ページ当たり最大1回）")
class AnnouncementWithdrawnAuthorQueryCountIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private UserStatusLookupService userStatusLookupService;
    @PersistenceContext private EntityManager em;

    private String key;
    private Long teamId;
    private Long orgId;
    private Long member;
    private Long admin;
    private Long writer;

    @BeforeEach
    void setUp() {
        key = UUID.randomUUID().toString().substring(0, 8);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "照会回数チーム", "wd1643-qt-" + key);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "照会回数組織", "wd1643-qo-" + key);
        member = WithdrawnAuthorFixtures.saveUser(em, "wd1643-qmember-" + key);
        MembershipTestHelper.insertMembership(em, member, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, member, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        admin = WithdrawnAuthorFixtures.saveUser(em, "wd1643-qadmin-" + key);
        MembershipTestHelper.insertMembership(em, admin, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, admin, "ADMIN", teamId, null);
        writer = WithdrawnAuthorFixtures.saveUser(em, "wd1643-qwriter-" + key);
        em.flush();
    }

    // ═════════════════ 0回 ═════════════════

    @Test
    @DisplayName("AC-6 0件のページは退会判定 SELECT 0回")
    void ac6_0件は照会しない() throws Exception {
        Observed<JsonNode> res = WithdrawnAuthorProbe.observe(userStatusLookupService, () -> teamList("10", null));
        assertThat(res.value().path("data")).isEmpty();
        assertThat(res.lookupCount()).isZero();
        assertThat(res.filterExistingArgs()).as("照会対象なしなら filterExisting も呼ばないか、空で呼ぶだけ")
                .allSatisfy(arg -> assertThat(arg).isEmpty());
    }

    @Test
    @DisplayName("AC-6 全行の作者が null・0 のページは退会判定 SELECT 0回（応答は authorId=null）")
    void ac6_全nullと0は照会しない() throws Exception {
        WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId, null, AnnouncementVisibility.PUBLIC, writer);
        WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId, 0L, AnnouncementVisibility.PUBLIC, writer);

        Observed<JsonNode> res = WithdrawnAuthorProbe.observe(userStatusLookupService, () -> teamList("10", null));

        assertThat(res.value().path("data")).hasSize(2);
        for (JsonNode item : res.value().path("data")) {
            WithdrawnAuthorFixtures.assertUserId(item, "authorId", null, true, "作者 null/0");
        }
        assertThat(res.lookupCount()).isZero();
    }

    // ═════════════════ 1回 ═════════════════

    @ParameterizedTest(name = "{0}")
    @ValueSource(strings = {"全員退会者", "混在", "同一作者50件", "別作者50人"})
    @DisplayName("AC-6 全員退会者・混在・同一作者50件・別作者50人のページは退会判定 SELECT がちょうど1回（IN の個数＝作者の異なり数）")
    void ac6_返却ページ当たり1回(String pattern) throws Exception {
        Set<Long> distinctAuthors = new HashSet<>();
        int size = pattern.endsWith("50件") || pattern.endsWith("50人") ? 50 : 4;
        Long same = WithdrawnAuthorFixtures.author(em, AuthorState.PENDING);
        for (int i = 0; i < size; i++) {
            Long author = switch (pattern) {
                case "全員退会者" -> WithdrawnAuthorFixtures.author(em, i % 2 == 0 ? AuthorState.PENDING : AuthorState.PURGED);
                case "混在" -> WithdrawnAuthorFixtures.author(em, AuthorState.values()[i % 4]);
                case "同一作者50件" -> same;
                default -> WithdrawnAuthorFixtures.author(em, i % 2 == 0 ? AuthorState.ACTIVE : AuthorState.PURGED);
            };
            distinctAuthors.add(author);
            WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId, author, AnnouncementVisibility.PUBLIC,
                    writer);
        }

        Observed<JsonNode> res = WithdrawnAuthorProbe.observe(userStatusLookupService, () -> teamList("50", null));

        assertThat(res.value().path("data")).hasSize(size);
        assertThat(res.lookupCount()).as("%s: 退会判定 SELECT の回数", pattern).isEqualTo(1);
        assertThat(res.firstLookupIdCount()).as("%s: 照会した ID の個数", pattern).isEqualTo(distinctAuthors.size());
    }

    @Test
    @DisplayName("AC-6 複数バッチの走査・課金 HIDDEN の除外・次ページ判定の余分行があっても、照会は1回で最終返却ページの作者だけ")
    void ac6_最終返却ページの作者だけ照会() throws Exception {
        PaymentItemEntity item = PaymentItemEntity.builder().teamId(teamId).name("隠すための購読")
                .type(PaymentItemType.MONTHLY_FEE).amount(BigDecimal.valueOf(100)).build();
        em.persist(item);
        // 古い順に作る（一覧は新着順）: 次ページ判定の余分行 → 返却2件 → HIDDEN 3件（先頭バッチは全部 HIDDEN）
        Long extraAuthor = WithdrawnAuthorFixtures.author(em, AuthorState.PENDING);
        WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId, extraAuthor, AnnouncementVisibility.PUBLIC,
                writer);
        Long returnedWithdrawn = WithdrawnAuthorFixtures.author(em, AuthorState.PENDING);
        Long returnedActive = WithdrawnAuthorFixtures.author(em, AuthorState.ACTIVE);
        Long r1 = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId, returnedActive,
                AnnouncementVisibility.PUBLIC, writer).getId();
        Long r2 = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId, returnedWithdrawn,
                AnnouncementVisibility.PUBLIC, writer).getId();
        List<Long> hiddenAuthors = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            Long hiddenAuthor = WithdrawnAuthorFixtures.author(em, AuthorState.PENDING);
            hiddenAuthors.add(hiddenAuthor);
            Long hidden = WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId, hiddenAuthor,
                    AnnouncementVisibility.PUBLIC, writer).getId();
            em.persist(ContentPaymentGateEntity.builder().paymentItemId(item.getId()).contentType("ANNOUNCEMENT")
                    .contentId(hidden).isTitleHidden(true).createdBy(writer).build());
        }
        em.flush();

        Observed<JsonNode> res = WithdrawnAuthorProbe.observe(userStatusLookupService, () -> teamList("2", null));

        List<Long> ids = new ArrayList<>();
        res.value().path("data").forEach(n -> ids.add(n.path("id").asLong()));
        assertThat(ids).as("前提: HIDDEN を除いた新着2件").containsExactly(r2, r1);
        assertThat(res.value().path("meta").path("hasNext").asBoolean()).as("前提: 余分行で次ページあり").isTrue();
        assertThat(res.lookupCount()).as("退会判定 SELECT").isEqualTo(1);
        assertThat(res.filterExistingArgs()).as("最終返却ページの作者だけ（HIDDEN %s・余分行 %d を含めない）",
                hiddenAuthors, extraAuthor).containsExactly(Set.of(returnedWithdrawn, returnedActive));
    }

    // ═════════════════ 他の一覧経路 ═════════════════

    @Test
    @DisplayName("AC-6 組織一覧・/me も混在ページで退会判定 SELECT は1回")
    void ac6_組織一覧と個人横断も1回() throws Exception {
        for (int i = 0; i < 3; i++) {
            WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.ORGANIZATION, orgId,
                    WithdrawnAuthorFixtures.author(em, AuthorState.values()[i]), AnnouncementVisibility.PUBLIC, writer);
            WithdrawnAuthorFixtures.feed(em, AnnouncementScopeType.TEAM, teamId,
                    WithdrawnAuthorFixtures.author(em, AuthorState.values()[i + 2]), AnnouncementVisibility.PUBLIC,
                    writer);
        }
        Observed<JsonNode> org = WithdrawnAuthorProbe.observe(userStatusLookupService,
                () -> json("/api/v1/organizations/" + orgId + "/announcements", member, "limit", "50"));
        assertThat(org.value().path("data")).hasSize(3);
        assertThat(org.lookupCount()).as("組織一覧").isEqualTo(1);

        Observed<JsonNode> me = WithdrawnAuthorProbe.observe(userStatusLookupService,
                () -> json("/api/v1/announcements/me", member, "limit", "50"));
        assertThat(me.value().path("data")).hasSize(6);
        assertThat(me.lookupCount()).as("/me").isEqualTo(1);
    }

    @ParameterizedTest(name = "{0}件")
    @ValueSource(ints = {1, 20})
    @DisplayName("AC-6 テンプレート一覧は 1件・20件とも退会判定 SELECT が1回")
    void ac6_テンプレート一覧も1回(int n) throws Exception {
        for (int i = 0; i < n; i++) {
            Long creator = WithdrawnAuthorFixtures.author(em, i % 2 == 0 ? AuthorState.PENDING : AuthorState.ACTIVE);
            em.persist(AnnouncementRangeTemplateEntity.builder().scopeType(AnnouncementScopeType.TEAM).scopeId(teamId)
                    .name("回数-" + i).targetRole("MEMBERS_AND_ABOVE").createdBy(creator).build());
        }
        em.flush();

        Observed<JsonNode> res = WithdrawnAuthorProbe.observe(userStatusLookupService,
                () -> json("/api/v1/teams/" + teamId + "/announcement-templates", admin, null, null));

        assertThat(res.value().path("data")).hasSize(n);
        assertThat(res.lookupCount()).as("テンプレート一覧 %d 件", n).isEqualTo(1);
    }

    // ───────── helpers ─────────

    private JsonNode teamList(String limit, Long cursor) throws Exception {
        return cursor == null
                ? json("/api/v1/teams/" + teamId + "/announcements", member, "limit", limit)
                : json("/api/v1/teams/" + teamId + "/announcements?cursor=" + cursor, member, "limit", limit);
    }

    private JsonNode json(String path, Long viewer, String param, String value) throws Exception {
        em.flush();
        em.clear();
        var request = get(path).servletPath(path.contains("?") ? path.substring(0, path.indexOf('?')) : path)
                .with(user(viewer.toString()));
        if (param != null) {
            request = request.param(param, value);
        }
        MvcResult res = mockMvc.perform(request).andReturn();
        String body = res.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(res.getResponse().getStatus()).as(body).isEqualTo(200);
        return objectMapper.readTree(body);
    }
}
