package com.mannschaft.app.organization;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.organization.dto.UpdateOrganizationRequest;
import com.mannschaft.app.organization.service.OrganizationDetailFacade;
import com.mannschaft.app.support.test.scopecontent.AbstractSupporterScopeIT;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261010-1127: 組織の {@code PATCH /api/v1/organizations/{slug}}（公開範囲・supporterEnabled・版の照合）の結合試験
 * （実 MySQL・MockMvc。AC-1127-03〜12・14・23・24）。
 *
 * <p>E1（陣立て書 §2.1）: 組織の PATCH 全体で version を照合する。行を {@code findByIdForUpdate} で取り、照合 → 更新 → flush →
 * 確定した版で応答する。値の変わらない PATCH は版を進めない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1127 組織の PATCH（公開範囲・supporterEnabled・版の照合）")
class OrganizationUpdateIT extends AbstractSupporterScopeIT {

    private static final Scope ORG = Scope.ORGANIZATION;

    @Autowired private OrganizationDetailFacade organizationDetailFacade;

    private Resp patchOrg(Actor actor, Map<String, Object> body) throws Exception {
        return perform(patchJson(ORG, fixture.orgSlug, body), ORG, actor);
    }

    private Resp getOrg(Actor actor) throws Exception {
        return perform(get("/api/v1/organizations/{slug}", fixture.orgSlug), ORG, actor);
    }

    private Map<String, Object> snapshot() {
        return jdbc.queryForMap("SELECT name, visibility, supporter_enabled, version FROM organizations WHERE id = ?",
                fixture.orgId);
    }

    // ───────── AC-03 / 04 ─────────

    @Test
    @DisplayName("AC-1127-03: ADMIN と DEPUTY_ADMIN は {visibility, version} で 200。直後の GET が新しい値。不正な値は 400 COMMON_001")
    void 組織の公開範囲を変えられる() throws Exception {
        for (Actor actor : actors(Actor.ADMIN, Actor.DEPUTY_ADMIN)) {
            String target = "PUBLIC".equals(visibility(ORG)) ? "PRIVATE" : "PUBLIC";
            Resp resp = patchOrg(actor, body("visibility", target, "version", version(ORG)));
            assertThat(resp.status()).as("%s %s", actor, resp).isEqualTo(200);
            assertThat(getOrg(Actor.ADMIN).data().path("visibility").path("visibility").asText()).isEqualTo(target);
        }
        Map<String, Object> before = snapshot();
        Resp invalid = patchOrg(Actor.ADMIN, body("visibility", "SECRET", "version", version(ORG)));
        assertThat(invalid.status()).isEqualTo(400);
        assertThat(invalid.code()).isEqualTo("COMMON_001");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-1127-04: ADMIN と DEPUTY_ADMIN は {supporterEnabled, version} で 200。直後の GET（キャッシュ越し）が新しい値")
    void 組織のサポーター受け入れを変えられる() throws Exception {
        assertThat(getOrg(Actor.ADMIN).data().path("visibility").path("supporterEnabled").asBoolean())
                .as("キャッシュを温める").isTrue();
        for (Actor actor : actors(Actor.ADMIN, Actor.DEPUTY_ADMIN)) {
            boolean target = !supporterEnabled(ORG);
            Resp resp = patchOrg(actor, body("supporterEnabled", target, "version", version(ORG)));
            assertThat(resp.status()).as("%s %s", actor, resp).isEqualTo(200);
            assertThat(getOrg(Actor.ADMIN).data().path("visibility").path("supporterEnabled").asBoolean())
                    .as("%s", actor).isEqualTo(target);
        }
    }

    // ───────── AC-05 / 06 / 23 版の照合 ─────────

    @Test
    @DisplayName("AC-1127-05: 古い version の PATCH（全項目）は 409 COMMON_003 で、どの項目も変わらない")
    void 古い版は全項目を拒否する() throws Exception {
        setColumn(ORG, "version", 3);
        Map<String, Object> before = snapshot();

        Resp resp = patchOrg(Actor.ADMIN, body("name", "古い版の名前", "visibility", "PRIVATE",
                "supporterEnabled", false, "version", 2));

        assertThat(resp.status()).as("%s", resp).isEqualTo(409);
        assertThat(resp.code()).isEqualTo("COMMON_003");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-1127-06: 値が変わる PATCH の応答の metadata.version は更新前より進み、直後の GET の版と一致する")
    void 応答の版は確定した版() throws Exception {
        long before = version(ORG);

        Resp resp = patchOrg(Actor.ADMIN, body("supporterEnabled", false, "version", before));

        assertThat(resp.status()).as("%s", resp).isEqualTo(200);
        long responded = resp.data().path("metadata").path("version").asLong();
        assertThat(responded).as("応答の版は flush 後の値").isGreaterThan(before);
        assertThat(getOrg(Actor.ADMIN).data().path("metadata").path("version").asLong()).isEqualTo(responded);
        assertThat(version(ORG)).isEqualTo(responded);
    }

    @Test
    @DisplayName("AC-1127-23: お気に入りからの組織名の変更（名前だけの PATCH）は最新の版なら 200、古い版なら 409")
    void 名前だけの変更も版を照合する() throws Exception {
        long current = version(ORG);
        assertThat(patchOrg(Actor.ADMIN, body("name", "新しい名前", "version", current)).status()).isEqualTo(200);
        assertThat(name(ORG)).isEqualTo("新しい名前");

        Resp stale = patchOrg(Actor.ADMIN, body("name", "古い版の名前", "version", current));
        assertThat(stale.status()).as("%s", stale).isEqualTo(409);
        assertThat(stale.code()).isEqualTo("COMMON_003");
        assertThat(name(ORG)).isEqualTo("新しい名前");
    }

    // ───────── AC-07 続けての保存 ─────────

    @Test
    @DisplayName("AC-1127-07: GET で取り直した版で続けて保存すると、公開範囲→スイッチ・スイッチ→公開範囲のどちらの順でも 200")
    void 取り直した版で続けて保存できる() throws Exception {
        assertThat(patchOrg(Actor.ADMIN, body("visibility", "PRIVATE", "version", getVersion())).status()).isEqualTo(200);
        assertThat(patchOrg(Actor.ADMIN, body("supporterEnabled", false, "version", getVersion())).status()).isEqualTo(200);
        assertThat(patchOrg(Actor.ADMIN, body("supporterEnabled", true, "version", getVersion())).status()).isEqualTo(200);
        assertThat(patchOrg(Actor.ADMIN, body("visibility", "PUBLIC", "version", getVersion())).status()).isEqualTo(200);
        assertThat(visibility(ORG)).isEqualTo("PUBLIC");
        assertThat(supporterEnabled(ORG)).isTrue();
    }

    private long getVersion() throws Exception {
        return getOrg(Actor.ADMIN).data().path("metadata").path("version").asLong();
    }

    // ───────── AC-08 並行 ─────────

    @Test
    @DisplayName("AC-1127-08: 同じ正しい版で値を変える 2 本を同時に送ると、片方だけ 200・もう片方は 409。最終状態は 200 の側の値")
    void 並行のPATCHは片方だけ通る() throws Exception {
        long v = version(ORG);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        UpdateOrganizationRequest first = objectMapper.convertValue(
                body("visibility", "PRIVATE", "name", "先に通る名前", "version", v), UpdateOrganizationRequest.class);
        Future<Object> a = holdInTransaction(
                () -> organizationDetailFacade.updateOrganization(fixture.orgId, first), held, release);
        try {
            assertThat(held.await(30, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            Future<Resp> b = async(() -> patchOrg(Actor.DEPUTY_ADMIN,
                    body("supporterEnabled", false, "name", "後の名前", "version", v)));
            awaitScopeRowLockWait(ORG, b);
            release.countDown();
            a.get(60, java.util.concurrent.TimeUnit.SECONDS);
            Resp second = b.get(60, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(second.status()).as("%s", second).isEqualTo(409);
            assertThat(second.code()).isEqualTo("COMMON_003");
        } finally {
            release.countDown();
        }
        assertThat(visibility(ORG)).isEqualTo("PRIVATE");
        assertThat(name(ORG)).isEqualTo("先に通る名前");
        assertThat(supporterEnabled(ORG)).as("409 の側の値は入らない").isTrue();
    }

    // ───────── AC-09 同値 ─────────

    @Test
    @DisplayName("AC-1127-09: 同じ値の PATCH は 200 で版は進まず、同じ版でもう一度送っても 200。変更があった後の同じ版は 409")
    void 同値のPATCHは版を進めない() throws Exception {
        long v = version(ORG);
        assertThat(patchOrg(Actor.ADMIN, body("visibility", "PUBLIC", "supporterEnabled", true, "version", v)).status())
                .isEqualTo(200);
        assertThat(version(ORG)).isEqualTo(v);
        assertThat(patchOrg(Actor.ADMIN, body("visibility", "PUBLIC", "version", v)).status()).isEqualTo(200);
        assertThat(version(ORG)).isEqualTo(v);

        assertThat(patchOrg(Actor.ADMIN, body("supporterEnabled", false, "version", v)).status()).isEqualTo(200);
        Resp again = patchOrg(Actor.ADMIN, body("supporterEnabled", false, "version", v));
        assertThat(again.status()).as("1 回目に変更があれば同じ版の 2 回目は 409: %s", again).isEqualTo(409);
        assertThat(again.code()).isEqualTo("COMMON_003");
    }

    // ───────── AC-10 null・未指定・境界 ─────────

    @Test
    @DisplayName("AC-1127-10: 未指定・null は値を保つ。false は false にする。version 0 は正しい版")
    void nullと未指定とfalse() throws Exception {
        setColumn(ORG, "version", 0);
        assertThat(patchOrg(Actor.ADMIN, body("name", "名前だけ", "version", 0)).status()).as("version 0").isEqualTo(200);
        assertThat(visibility(ORG)).isEqualTo("PUBLIC");
        assertThat(supporterEnabled(ORG)).isTrue();

        assertThat(patchOrg(Actor.ADMIN, body("supporterEnabled", null, "visibility", null, "version", version(ORG)))
                .status()).isEqualTo(200);
        assertThat(visibility(ORG)).isEqualTo("PUBLIC");
        assertThat(supporterEnabled(ORG)).as("null は変えない").isTrue();

        assertThat(patchOrg(Actor.ADMIN, body("supporterEnabled", false, "version", version(ORG))).status())
                .isEqualTo(200);
        assertThat(supporterEnabled(ORG)).as("false は false にする（未指定と同じにしない）").isFalse();
    }

    @Test
    @DisplayName("AC-1127-10: version が null・欠落なら 400 で何も変わらない")
    void 版の欠落は400() throws Exception {
        Map<String, Object> before = snapshot();
        Resp nullVersion = patchOrg(Actor.ADMIN, body("supporterEnabled", false, "version", null));
        Resp missing = patchOrg(Actor.ADMIN, body("supporterEnabled", false));
        assertThat(nullVersion.status()).isEqualTo(400);
        assertThat(missing.status()).isEqualTo(400);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-1127-10: アーカイブ済みは ORG_003 で何も変わらない。論理削除済み・不存在は 404")
    void アーカイブと削除() throws Exception {
        jdbc.update("UPDATE organizations SET archived_at = NOW() WHERE id = ?", fixture.orgId);
        Map<String, Object> before = snapshot();
        Resp archived = patchOrg(Actor.ADMIN, body("supporterEnabled", false, "version", version(ORG)));
        assertThat(archived.code()).as("%s", archived).isEqualTo("ORG_003");
        assertThat(snapshot()).isEqualTo(before);

        jdbc.update("UPDATE organizations SET archived_at = NULL, deleted_at = NOW() WHERE id = ?", fixture.orgId);
        assertThat(patchOrg(Actor.ADMIN, body("supporterEnabled", false, "version", version(ORG))).status())
                .isEqualTo(404);
        assertThat(perform(patchJson(ORG, "c27-no-such-org", body("supporterEnabled", false, "version", 0)),
                ORG, Actor.ADMIN).status()).isEqualTo(404);
    }

    // ───────── AC-11 認可 ─────────

    @Test
    @DisplayName("AC-1127-11: MEMBER・SUPPORTER・GUEST・他組織の ADMIN・SYSTEM_ADMIN 単独は 403 COMMON_002 で何も変わらない。未ログインは 401")
    void 権限の無い人は変えられない() throws Exception {
        Map<String, Object> before = snapshot();
        for (Actor actor : actors(Actor.MEMBER, Actor.SUPPORTER, Actor.GUEST, Actor.GUEST_ENROLLED, Actor.OTHER_ADMIN,
                Actor.SYSTEM_ADMIN)) {
            Resp resp = patchOrg(actor, body("visibility", "PRIVATE", "supporterEnabled", false, "version", version(ORG)));
            assertThat(resp.status()).as("%s %s", actor, resp).isEqualTo(403);
            assertThat(resp.code()).as("%s", actor).isEqualTo("COMMON_002");
        }
        assertThat(performAs(patchJson(ORG, fixture.orgSlug, body("visibility", "PRIVATE", "version", version(ORG))),
                null).status()).isEqualTo(401);
        assertThat(snapshot()).isEqualTo(before);
    }

    // ───────── AC-12 経路ごとの期待値 ─────────

    @Test
    @DisplayName("AC-1127-12: 部外者と SYSTEM_ADMIN 単独の応答は経路ごとに一致する（内部詳細・公開詳細・PATCH。PRIVATE・不存在・論理削除済み）")
    void 部外者とSYSTEM_ADMINは同じ応答() throws Exception {
        setColumn(ORG, "visibility", "PRIVATE");
        for (Actor actor : actors(Actor.OUTSIDER, Actor.SYSTEM_ADMIN)) {
            Resp detail = getOrg(actor);
            assertThat(detail.status()).as("%s", actor).isEqualTo(403);
            assertThat(detail.code()).as("%s", actor).isEqualTo("VISIBILITY_001");
            Resp patch = patchOrg(actor, body("visibility", "PUBLIC", "version", version(ORG)));
            assertThat(patch.status()).as("%s", actor).isEqualTo(403);
            assertThat(patch.code()).as("%s", actor).isEqualTo("COMMON_002");
            Resp absentPatch = perform(patchJson(ORG, "c27-no-such-org", body("visibility", "PUBLIC", "version", 0)),
                    ORG, actor);
            assertThat(absentPatch.status()).as("%s", actor).isEqualTo(404);
        }
        Resp outsiderPublic = perform(get("/api/v1/public/organizations/{slug}", fixture.orgSlug), ORG, Actor.OUTSIDER);
        Resp sysPublic = perform(get("/api/v1/public/organizations/{slug}", fixture.orgSlug), ORG, Actor.SYSTEM_ADMIN);
        Resp absentPublic = perform(get("/api/v1/public/organizations/{slug}", "c27-no-such-org"), ORG, Actor.OUTSIDER);
        assertThat(outsiderPublic.status()).isEqualTo(404);
        assertThat(outsiderPublic.code()).isEqualTo("PUBLIC_001");
        assertThat(outsiderPublic.json()).as("PRIVATE の公開詳細は不存在と同じ本文").isEqualTo(absentPublic.json());
        assertThat(sysPublic.json()).isEqualTo(outsiderPublic.json());

        jdbc.update("UPDATE organizations SET deleted_at = NOW() WHERE id = ?", fixture.orgId);
        for (Actor actor : actors(Actor.OUTSIDER, Actor.SYSTEM_ADMIN)) {
            Resp deleted = getOrg(actor);
            assertThat(deleted.status()).as("%s", actor).isEqualTo(404);
            assertThat(deleted.code()).as("%s", actor).isEqualTo("ORG_001");
        }
    }

    // ───────── AC-14 公開範囲の反映 ─────────

    @Test
    @DisplayName("AC-1127-14: PUBLIC→PRIVATE で部外者は 403・検索から消え・公開詳細は 404 PUBLIC_001。所属者は見える。件数は変わらない。PUBLIC に戻すと元どおり")
    void 公開範囲の反映() throws Exception {
        Long pendingUser = newUser();
        insertPending(ORG, pendingUser);
        Map<String, Object> countsBefore = counts();
        String keyword = jdbc.queryForObject("SELECT name FROM organizations WHERE id = ?", String.class, fixture.orgId);
        assertThat(searchHits(keyword)).isEqualTo(1);

        assertThat(patchOrg(Actor.ADMIN, body("visibility", "PRIVATE", "version", version(ORG))).status()).isEqualTo(200);

        Resp outsider = getOrg(Actor.OUTSIDER);
        assertThat(outsider.status()).isEqualTo(403);
        assertThat(outsider.code()).isEqualTo("VISIBILITY_001");
        assertThat(searchHits(keyword)).as("組織検索から消える").isZero();
        Resp pub = perform(get("/api/v1/public/organizations/{slug}", fixture.orgSlug), ORG, Actor.OUTSIDER);
        assertThat(pub.status()).isEqualTo(404);
        assertThat(pub.code()).isEqualTo("PUBLIC_001");
        for (Actor actor : actors(Actor.MEMBER, Actor.SUPPORTER, Actor.GUEST)) {
            assertThat(getOrg(actor).status()).as("%s は引き続き閲覧できる", actor).isEqualTo(200);
        }
        assertThat(counts()).as("在籍・サポーター・PENDING・招待の件数は変わらない（D1: 後始末しない）").isEqualTo(countsBefore);

        assertThat(patchOrg(Actor.ADMIN, body("visibility", "PUBLIC", "version", version(ORG))).status()).isEqualTo(200);
        assertThat(getOrg(Actor.OUTSIDER).status()).isEqualTo(200);
        assertThat(searchHits(keyword)).isEqualTo(1);
        assertThat(counts()).isEqualTo(countsBefore);
    }

    private int searchHits(String keyword) throws Exception {
        JsonNode data = perform(get("/api/v1/organizations/search").param("keyword", keyword), ORG, Actor.OUTSIDER)
                .data();
        int hits = 0;
        for (JsonNode node : data) {
            if (fixture.orgSlug.equals(node.path("slug").asText()) || fixture.orgSlug.equals(node.path("id").asText())) {
                hits++;
            }
        }
        return hits;
    }

    private Map<String, Object> counts() {
        return jdbc.queryForMap("SELECT "
                + "(SELECT COUNT(*) FROM memberships WHERE scope_type = 'ORGANIZATION' AND scope_id = ? AND left_at IS NULL) AS live, "
                + "(SELECT COUNT(*) FROM memberships WHERE scope_type = 'ORGANIZATION' AND scope_id = ? AND role_kind = 'SUPPORTER' AND left_at IS NULL) AS supporters, "
                + "(SELECT COUNT(*) FROM supporter_applications WHERE scope_type = 'ORGANIZATION' AND scope_id = ? AND status = 'PENDING') AS pending, "
                + "(SELECT COUNT(*) FROM invite_tokens WHERE organization_id = ? AND revoked_at IS NULL) AS invites",
                fixture.orgId, fixture.orgId, fixture.orgId, fixture.orgId);
    }

    // ───────── AC-24 性能 ─────────

    @Test
    @DisplayName("AC-1127-24: 組織の PATCH の SQL の本数は、サポーター数・申請数（0・1・1,000 件）に比例しない")
    void PATCHの本数は件数に比例しない() throws Exception {
        List<Integer> counts = new ArrayList<>();
        int seeded = 0;
        for (int target : new int[]{0, 1, 1000}) {
            seedSupportersAndApplications(target - seeded);
            seeded = target;
            boolean next = !supporterEnabled(ORG);
            try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
                assertThat(patchOrg(Actor.ADMIN, body("supporterEnabled", next, "version", version(ORG))).status())
                        .isEqualTo(200);
                counts.add(capture.totalCount());
            }
        }
        assertThat(counts).as("0・1・1,000 件での本数 %s", counts).containsOnly(counts.get(0));
    }

    /** サポーターの在籍と PENDING の申請を n 件ずつ足す（利用者は後始末の対象に入れる）。 */
    private void seedSupportersAndApplications(int n) {
        for (int i = 0; i < n; i++) {
            Long supporter = newUser();
            jdbc.update("INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, created_at, "
                    + "updated_at) VALUES (?, 'ORGANIZATION', ?, 'SUPPORTER', NOW(), NOW(), NOW())", supporter, fixture.orgId);
            insertPending(ORG, newUser());
        }
    }
}
