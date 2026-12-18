package com.mannschaft.app.gallery;

import com.mannschaft.app.gallery.entity.PhotoAlbumEntity;
import com.mannschaft.app.gallery.repository.PhotoAlbumRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * CMP-261217-2357 SG3: アルバム一覧 {@code GET /api/v1/gallery/albums} の入力契約（試練・red 先行）。
 *
 * <p>契約: {@code teamId} と {@code organizationId} はちょうど一方を指定する（両方・どちらも無しは 400 {@code COMMON_001}）。
 * {@code page} は 0 以上・{@code size} は 1 以上（違反は 500 ではなく 400 {@code COMMON_001}）。
 * {@code size} が 100 を超えたら 100 に切り詰める（マスター裁可）。総件数は {@code meta.total}。</p>
 */
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("ギャラリー アルバム一覧の入力契約 IT（CMP-261217-2357 SG3）")
class PhotoAlbumListAlbumsContractIT extends AbstractMySqlIntegrationTest {

    private static final String URL = "/api/v1/gallery/albums";

    @Autowired private MockMvc mvc;
    @Autowired private PhotoAlbumRepository albumRepository;
    @PersistenceContext private EntityManager em;

    private Long teamId;
    private Long orgId;
    private String adminId;

    @BeforeEach
    void setUp() {
        String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        teamId = TeamOrgFixtureHelper.insertTeam(em, "GC契約チーム" + s, "gc-t-" + s);
        orgId = TeamOrgFixtureHelper.insertOrganization(em, "GC契約組織" + s, "gc-o-" + s);
        long uid = 9_610_000_000L + (long) (Math.random() * 1_000_000);
        MembershipTestHelper.insertActiveUser(em, uid);
        MembershipTestHelper.insertMembership(em, uid, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, uid, "ADMIN", teamId, null);
        MembershipTestHelper.insertMembership(em, uid, ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, uid, "ADMIN", null, orgId);
        adminId = String.valueOf(uid);
        albumRepository.save(PhotoAlbumEntity.builder().teamId(teamId).title("契約チームアルバム").build());
        albumRepository.save(PhotoAlbumEntity.builder().organizationId(orgId).title("契約組織アルバム").build());
        em.flush();
        em.clear();
    }

    @Test
    @DisplayName("teamId だけ: 200・チームのアルバム 1 件・meta.total=1")
    void teamIdだけは200() throws Exception {
        mvc.perform(get(URL).param("teamId", String.valueOf(teamId)).with(user(adminId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].title").value("契約チームアルバム"))
                .andExpect(jsonPath("$.meta.total").value(1))
                .andExpect(jsonPath("$.meta.page").value(0))
                .andExpect(jsonPath("$.meta.size").value(20));
    }

    @Test
    @DisplayName("organizationId だけ: 200・組織のアルバム 1 件・meta.total=1")
    void organizationIdだけは200() throws Exception {
        mvc.perform(get(URL).param("organizationId", String.valueOf(orgId)).with(user(adminId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].title").value("契約組織アルバム"))
                .andExpect(jsonPath("$.meta.total").value(1));
    }

    @Test
    @DisplayName("teamId と organizationId の両方指定は 400 COMMON_001（暗黙に teamId を優先しない）")
    void 両方指定は400() throws Exception {
        mvc.perform(get(URL).param("teamId", String.valueOf(teamId)).param("organizationId", String.valueOf(orgId))
                        .with(user(adminId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));
    }

    @Test
    @DisplayName("どちらも無しは 400 COMMON_001（既存挙動の固定）")
    void どちらも無しは400() throws Exception {
        mvc.perform(get(URL).with(user(adminId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));
    }

    @Test
    @DisplayName("page が負は 400 COMMON_001（500 にならない）")
    void pageが負は400() throws Exception {
        mvc.perform(get(URL).param("teamId", String.valueOf(teamId)).param("page", "-1").with(user(adminId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));
    }

    @Test
    @DisplayName("size が 0 は 400 COMMON_001（500 にならない）")
    void sizeが0は400() throws Exception {
        mvc.perform(get(URL).param("teamId", String.valueOf(teamId)).param("size", "0").with(user(adminId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));
    }

    @Test
    @DisplayName("size が負は 400 COMMON_001")
    void sizeが負は400() throws Exception {
        mvc.perform(get(URL).param("organizationId", String.valueOf(orgId)).param("size", "-5").with(user(adminId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"));
    }

    @Test
    @DisplayName("size=100 は上限ちょうどでそのまま通る")
    void size100はそのまま() throws Exception {
        mvc.perform(get(URL).param("teamId", String.valueOf(teamId)).param("size", "100").with(user(adminId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.size").value(100));
    }

    @Test
    @DisplayName("size=101 は 100 に切り詰める（meta.size=100）")
    void size101は100に切り詰め() throws Exception {
        mvc.perform(get(URL).param("teamId", String.valueOf(teamId)).param("size", "101").with(user(adminId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.size").value(100))
                .andExpect(jsonPath("$.meta.total").value(1));
    }

    @Test
    @DisplayName("size=100000 も 100 に切り詰める（組織側）")
    void 巨大sizeも100に切り詰め() throws Exception {
        mvc.perform(get(URL).param("organizationId", String.valueOf(orgId)).param("size", "100000")
                        .with(user(adminId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.size").value(100));
    }

    @Test
    @DisplayName("範囲外の page（総ページ数より先）は 200 の空配列・meta.total は変わらない")
    void 範囲外のpageは空() throws Exception {
        mvc.perform(get(URL).param("teamId", String.valueOf(teamId)).param("page", "5").with(user(adminId)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(0))
                .andExpect(jsonPath("$.meta.total").value(1))
                .andExpect(jsonPath("$.meta.page").value(5));
    }

    @Test
    @DisplayName("巨大な page（OFFSET が int を超える）は 500 でなく 400 COMMON_001・fieldErrors の field=page")
    void 巨大なpageは400() throws Exception {
        mvc.perform(get(URL).param("teamId", String.valueOf(teamId)).param("page", String.valueOf(Integer.MAX_VALUE))
                        .with(user(adminId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.code").value("COMMON_001"))
                .andExpect(jsonPath("$.error.fieldErrors[0].field").value("page"));
    }

    @Test
    @DisplayName("400 には fieldErrors が付く（page 負は field=page、size<1 は field=size）")
    void 四百にfieldErrorsが付く() throws Exception {
        mvc.perform(get(URL).param("teamId", String.valueOf(teamId)).param("page", "-1").with(user(adminId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.fieldErrors[0].field").value("page"));
        mvc.perform(get(URL).param("teamId", String.valueOf(teamId)).param("size", "0").with(user(adminId)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error.fieldErrors[0].field").value("size"));
    }

    @Test
    @DisplayName("size の境界: 1 は通り（meta.size=1）、100 は通り、101 は 100 へ丸める。巨大 size でも page=0 なら OFFSET は 0 で 200")
    void sizeの境界() throws Exception {
        for (String[] c : new String[][]{{"1", "1"}, {"100", "100"}, {"101", "100"}, {"2147483647", "100"}}) {
            mvc.perform(get(URL).param("teamId", String.valueOf(teamId)).param("size", c[0]).with(user(adminId)))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.meta.size").value(Integer.parseInt(c[1])));
        }
    }
}
