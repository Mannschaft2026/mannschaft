package com.mannschaft.app.gallery;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.gallery.entity.PhotoAlbumEntity;
import com.mannschaft.app.gallery.repository.PhotoAlbumRepository;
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
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261217-2357 SG4: アルバム一覧の可視性マトリクス（試練）。HTTP ステータスではなく、実データを作って
 * 返却 ID の集合・件数（{@code meta.total}）・{@code q} 検索の結果まで照合する。
 *
 * <p>チームと組織の両スコープに 3 段階（全メンバー・サポーター以上・管理者のみ）のアルバムを 1 件ずつ作り、
 * ADMIN・DEPUTY_ADMIN・MEMBER・SUPPORTER・GUEST・部外者・他チーム・他組織の各閲覧者に見える ID を検査する。
 * 他スコープのアルバムが混ざらないこと、非所属は 200 の空（total=0）、未認証は 401 であること。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("ギャラリー アルバム一覧の可視性マトリクス IT（CMP-261217-2357 SG4）")
class PhotoAlbumVisibilityMatrixIT extends AbstractMySqlIntegrationTest {

    private enum Viewer { ADMIN, DEPUTY_ADMIN, MEMBER, SUPPORTER, GUEST, OUTSIDER, OTHER_TEAM_MEMBER, OTHER_ORG_MEMBER }

    private enum Level { ALL, SUP, ADM }

    private static final String URL = "/api/v1/gallery/albums";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private PhotoAlbumRepository albumRepository;
    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long orgId;
    private Long otherTeamId;
    private Long otherOrgId;
    private final Map<Viewer, Long> teamViewers = new EnumMap<>(Viewer.class);
    private final Map<Viewer, Long> orgViewers = new EnumMap<>(Viewer.class);
    private final Map<Level, Long> teamAlbums = new EnumMap<>(Level.class);
    private final Map<Level, Long> orgAlbums = new EnumMap<>(Level.class);
    /** 他スコープのアルバム（どの閲覧者にも、対象スコープの一覧へは混ざらないこと）。 */
    private final List<Long> foreignAlbumIds = new ArrayList<>();

    @BeforeEach
    void setUp() {
        String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "VMチーム" + s, "vm-t-" + s);
        otherTeamId = TeamOrgFixtureHelper.insertTeam(em, "VM他チーム" + s, "vm-x-" + s);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "VM組織" + s, "vm-o-" + s);
        otherOrgId = TeamOrgFixtureHelper.insertOrganization(em, "VM他組織" + s, "vm-p-" + s);

        long base = 9_620_000_000L + ThreadLocalRandom.current().nextLong(0, 9_000_000L) * 40;
        long next = base;
        for (Viewer v : Viewer.values()) {
            teamViewers.put(v, next);
            MembershipTestHelper.insertActiveUser(em, next++);
        }
        for (Viewer v : Viewer.values()) {
            orgViewers.put(v, next);
            MembershipTestHelper.insertActiveUser(em, next++);
        }
        seedRoles(ScopeType.TEAM, teamId, otherTeamId, teamViewers);
        seedRoles(ScopeType.ORGANIZATION, orgId, otherOrgId, orgViewers);

        for (Level l : Level.values()) {
            teamAlbums.put(l, album(teamId, null, "VMチーム-" + l));
            orgAlbums.put(l, album(null, orgId, "VM組織-" + l));
            foreignAlbumIds.add(album(otherTeamId, null, "VM他チーム-" + l));
            foreignAlbumIds.add(album(null, otherOrgId, "VM他組織-" + l));
        }
        em.flush();
        em.clear();
    }

    /** 閲覧者区分ごとの所属を作る。OTHER_TEAM_MEMBER・OTHER_ORG_MEMBER は「別スコープの ADMIN」。 */
    private void seedRoles(ScopeType type, Long scopeId, Long otherScopeId, Map<Viewer, Long> users) {
        Long teamScope = type == ScopeType.TEAM ? scopeId : null;
        Long orgScope = type == ScopeType.ORGANIZATION ? scopeId : null;
        MembershipTestHelper.insertMembership(em, users.get(Viewer.ADMIN), type, scopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, users.get(Viewer.ADMIN), "ADMIN", teamScope, orgScope);
        MembershipTestHelper.insertMembership(em, users.get(Viewer.DEPUTY_ADMIN), type, scopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, users.get(Viewer.DEPUTY_ADMIN), "DEPUTY_ADMIN", teamScope, orgScope);
        MembershipTestHelper.insertMembership(em, users.get(Viewer.MEMBER), type, scopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertMembership(em, users.get(Viewer.SUPPORTER), type, scopeId, RoleKind.SUPPORTER);
        MembershipTestHelper.insertUserRole(em, users.get(Viewer.GUEST), "GUEST", teamScope, orgScope);
        // 別スコープの管理者（部外者の一種。他テナントの管理者権限が持ち込めないことの検査）
        Long otherTeam = type == ScopeType.TEAM ? otherScopeId : null;
        Long otherOrg = type == ScopeType.ORGANIZATION ? otherScopeId : null;
        MembershipTestHelper.insertMembership(em, users.get(Viewer.OTHER_TEAM_MEMBER), type, otherScopeId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, users.get(Viewer.OTHER_TEAM_MEMBER), "ADMIN", otherTeam, otherOrg);
        // 反対側の種別（チームの閲覧者なら組織、組織の閲覧者ならチーム）に所属する人
        ScopeType crossType = type == ScopeType.TEAM ? ScopeType.ORGANIZATION : ScopeType.TEAM;
        Long crossScope = type == ScopeType.TEAM ? otherOrgId : otherTeamId;
        MembershipTestHelper.insertMembership(em, users.get(Viewer.OTHER_ORG_MEMBER), crossType, crossScope, RoleKind.MEMBER);
    }

    private Long album(Long team, Long org, String title) {
        Level level = Level.valueOf(title.substring(title.lastIndexOf('-') + 1));
        AlbumVisibility v = switch (level) {
            case ALL -> AlbumVisibility.ALL_MEMBERS;
            case SUP -> AlbumVisibility.SUPPORTERS_AND_ABOVE;
            case ADM -> AlbumVisibility.ADMIN_ONLY;
        };
        return albumRepository.save(PhotoAlbumEntity.builder().teamId(team).organizationId(org)
                .title(title).visibility(v).build()).getId();
    }

    /** 期待: 閲覧者ごとに見えるアルバム段階。 */
    private static List<Level> expectedLevels(Viewer v) {
        return switch (v) {
            // 「管理者のみ」は管理者と副管理者（F06.2・CMP-261230-0622）
            case ADMIN, DEPUTY_ADMIN -> List.of(Level.ALL, Level.SUP, Level.ADM);
            // MEMBER・SUPPORTER・GUEST は管理者のみの ADM を見ない。GUEST はサポーター以上も見ない
            case MEMBER, SUPPORTER -> List.of(Level.ALL, Level.SUP);
            case GUEST -> List.of(Level.ALL);
            case OUTSIDER, OTHER_TEAM_MEMBER, OTHER_ORG_MEMBER -> List.of();
        };
    }

    private JsonNode list(Long userId, String scopeParam, Long scopeId, String... extra) throws Exception {
        var req = get(URL).param(scopeParam, String.valueOf(scopeId));
        for (int i = 0; i + 1 < extra.length; i += 2) {
            req = req.param(extra[i], extra[i + 1]);
        }
        if (userId != null) {
            req = req.with(user(String.valueOf(userId)));
        }
        MvcResult r = mvc.perform(req).andReturn();
        assertThat(r.getResponse().getStatus()).as("一覧は 200 (user=%s %s=%s)", userId, scopeParam, scopeId).isEqualTo(200);
        return objectMapper.readTree(r.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private static TreeSet<Long> ids(JsonNode body) {
        TreeSet<Long> ids = new TreeSet<>();
        body.path("data").forEach(n -> ids.add(n.path("id").asLong()));
        return ids;
    }

    private TreeSet<Long> expectedIds(Viewer v, Map<Level, Long> albums) {
        TreeSet<Long> out = new TreeSet<>();
        expectedLevels(v).forEach(l -> out.add(albums.get(l)));
        return out;
    }

    @Test
    @DisplayName("チームスコープ: 閲覧者 8 区分ごとに、返る ID の集合と meta.total が期待どおり（他スコープは混ざらない）")
    void チームスコープの可視性マトリクス() throws Exception {
        for (Viewer v : Viewer.values()) {
            JsonNode body = list(teamViewers.get(v), "teamId", teamId);
            assertThat(ids(body)).as("チーム %s の返却 ID", v).isEqualTo(expectedIds(v, teamAlbums));
            assertThat(body.path("meta").path("total").asLong()).as("チーム %s の meta.total", v)
                    .isEqualTo(expectedLevels(v).size());
            assertThat(ids(body)).as("他スコープのアルバムは混ざらない").doesNotContainAnyElementsOf(foreignAlbumIds);
        }
    }

    @Test
    @DisplayName("組織スコープ: 閲覧者 8 区分ごとに、返る ID の集合と meta.total が期待どおり（他スコープは混ざらない）")
    void 組織スコープの可視性マトリクス() throws Exception {
        for (Viewer v : Viewer.values()) {
            JsonNode body = list(orgViewers.get(v), "organizationId", orgId);
            assertThat(ids(body)).as("組織 %s の返却 ID", v).isEqualTo(expectedIds(v, orgAlbums));
            assertThat(body.path("meta").path("total").asLong()).as("組織 %s の meta.total", v)
                    .isEqualTo(expectedLevels(v).size());
            assertThat(ids(body)).as("他スコープのアルバムは混ざらない").doesNotContainAnyElementsOf(foreignAlbumIds);
        }
    }

    @Test
    @DisplayName("q 検索: 見えないアルバムは検索でも出ない（MEMBER が ADM を検索しても 0 件・ADMIN は 1 件）")
    void 検索でも見えないアルバムは出ない() throws Exception {
        JsonNode memberHit = list(teamViewers.get(Viewer.MEMBER), "teamId", teamId, "q", "ADM");
        assertThat(ids(memberHit)).as("MEMBER は管理者のみのアルバムを検索で得られない").isEmpty();
        assertThat(memberHit.path("meta").path("total").asLong()).isZero();

        JsonNode adminHit = list(teamViewers.get(Viewer.ADMIN), "teamId", teamId, "q", "ADM");
        assertThat(ids(adminHit)).containsExactly(teamAlbums.get(Level.ADM));
        assertThat(adminHit.path("meta").path("total").asLong()).isEqualTo(1);

        JsonNode orgMember = list(orgViewers.get(Viewer.MEMBER), "organizationId", orgId, "q", "SUP");
        assertThat(ids(orgMember)).containsExactly(orgAlbums.get(Level.SUP));

        JsonNode orgGuest = list(orgViewers.get(Viewer.GUEST), "organizationId", orgId, "q", "SUP");
        assertThat(ids(orgGuest)).as("GUEST はサポーター以上のアルバムを検索で得られない").isEmpty();

        // 他スコープの管理者が、共通接頭辞 "VM" で検索しても他スコープのアルバムは出ない
        JsonNode otherAdmin = list(teamViewers.get(Viewer.OTHER_TEAM_MEMBER), "teamId", teamId, "q", "VM");
        assertThat(ids(otherAdmin)).isEmpty();
        assertThat(otherAdmin.path("meta").path("total").asLong()).isZero();
    }

    @Test
    @DisplayName("ページング: ADMIN が size=2 で取ると data は 2 件・meta.total は 3 のまま、2 ページ目に残り 1 件")
    void ページングでも総件数は可視件数() throws Exception {
        JsonNode p0 = list(teamViewers.get(Viewer.ADMIN), "teamId", teamId, "size", "2", "page", "0");
        JsonNode p1 = list(teamViewers.get(Viewer.ADMIN), "teamId", teamId, "size", "2", "page", "1");
        assertThat(p0.path("data").size()).isEqualTo(2);
        assertThat(p1.path("data").size()).isEqualTo(1);
        assertThat(p0.path("meta").path("total").asLong()).isEqualTo(3);
        assertThat(p0.path("meta").path("totalPages").asInt()).isEqualTo(2);
        TreeSet<Long> all = ids(p0);
        all.addAll(ids(p1));
        assertThat(all).isEqualTo(expectedIds(Viewer.ADMIN, teamAlbums));
    }

    @Test
    @DisplayName("eventDate が同じ（null 含む）アルバムが多数あっても、ページをまたいで重複も欠落もなく id 降順で並ぶ（検索あり・なし）")
    void 同順位でもページをまたいで重複も欠落もしない() throws Exception {
        List<Long> tied = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            tied.add(albumRepository.save(PhotoAlbumEntity.builder().teamId(teamId).title("同順位-" + i)
                    .eventDate(i < 4 ? null : java.time.LocalDate.of(2026, 1, 1)).build()).getId());
        }
        em.flush();
        em.clear();
        for (String q : new String[]{null, "同順位"}) {
            List<Long> collected = new ArrayList<>();
            long total = -1;
            for (int page = 0; page < 5; page++) {
                JsonNode body = q == null
                        ? list(teamViewers.get(Viewer.ADMIN), "teamId", teamId, "size", "2", "page", String.valueOf(page))
                        : list(teamViewers.get(Viewer.ADMIN), "teamId", teamId, "size", "2", "page", String.valueOf(page), "q", q);
                total = body.path("meta").path("total").asLong();
                body.path("data").forEach(n -> collected.add(n.path("id").asLong()));
            }
            assertThat(collected).as("q=%s 重複なし", q).doesNotHaveDuplicates();
            assertThat(total).as("q=%s total", q).isEqualTo(q == null ? 10 : 7);
            assertThat(collected).as("q=%s 欠落なし", q).hasSize((int) total);
            List<Long> nullDates = tied.subList(0, 4);
            List<Long> sortedNull = new ArrayList<>(nullDates);
            sortedNull.sort(java.util.Comparator.reverseOrder());
            List<Long> actualNull = collected.stream().filter(nullDates::contains).toList();
            assertThat(actualNull).as("q=%s 同順位は id 降順", q).isEqualTo(sortedNull);
        }
    }

    @Test
    @DisplayName("未認証は 401（チーム・組織とも。データは返らない）")
    void 未認証は401() throws Exception {
        for (String[] p : new String[][]{{"teamId", String.valueOf(teamId)}, {"organizationId", String.valueOf(orgId)}}) {
            MvcResult r = mvc.perform(MockMvcRequestBuilders.get(URL).param(p[0], p[1])).andReturn();
            assertThat(r.getResponse().getStatus()).as("未認証 %s は 401", p[0]).isEqualTo(401);
            assertThat(r.getResponse().getContentAsString(StandardCharsets.UTF_8)).doesNotContain("VM");
        }
    }
}
