package com.mannschaft.app.team;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.support.test.scopecontent.AbstractSupporterScopeIT;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import com.mannschaft.app.team.dto.UpdateTeamRequest;
import com.mannschaft.app.team.service.TeamVisibilityTransitionFacade;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261010-1127: チームの {@code PATCH /api/v1/teams/{slug}} の supporterEnabled（版の照合を含む）の結合試験
 * （実 MySQL・MockMvc。AC-1127-01・02・07〜12・24）。
 *
 * <p>E1（陣立て書 §2.1）: チームは、visibility に加えて supporterEnabled を指定した要求でも version を照合する。
 * 名前だけの要求は現行どおり照合しない（AC-02）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1127 チームの PATCH（supporterEnabled・版の照合）")
class TeamSupporterEnabledUpdateIT extends AbstractSupporterScopeIT {

    private static final Scope TEAM = Scope.TEAM;

    @Autowired private TeamVisibilityTransitionFacade facade;

    private Resp patchTeam(Actor actor, Map<String, Object> body) throws Exception {
        return perform(patchJson(TEAM, fixture.teamSlug, body), TEAM, actor);
    }

    private Resp getTeam(Actor actor) throws Exception {
        return perform(get("/api/v1/teams/{slug}", fixture.teamSlug), TEAM, actor);
    }

    private Map<String, Object> snapshot() {
        return jdbc.queryForMap("SELECT name, visibility, supporter_enabled, version FROM teams WHERE id = ?",
                fixture.teamId);
    }

    @Test
    @DisplayName("AC-1127-01: ADMIN と DEPUTY_ADMIN は {supporterEnabled, version} で 200。直後の GET（キャッシュ越し）が新しい値")
    void スイッチを変えられる() throws Exception {
        assertThat(getTeam(Actor.ADMIN).data().path("visibility").path("supporterEnabled").asBoolean())
                .as("キャッシュを温める").isTrue();
        for (Actor actor : actors(Actor.ADMIN, Actor.DEPUTY_ADMIN)) {
            boolean target = !supporterEnabled(TEAM);
            Resp resp = patchTeam(actor, body("supporterEnabled", target, "version", version(TEAM)));
            assertThat(resp.status()).as("%s %s", actor, resp).isEqualTo(200);
            assertThat(getTeam(Actor.ADMIN).data().path("visibility").path("supporterEnabled").asBoolean())
                    .as("%s", actor).isEqualTo(target);
        }
    }

    @Test
    @DisplayName("AC-1127-02: supporterEnabled を指定した要求の古い version は 409 COMMON_003 で何も変わらない")
    void スイッチの古い版は409() throws Exception {
        setColumn(TEAM, "version", 5);
        Map<String, Object> before = snapshot();

        Resp resp = patchTeam(Actor.ADMIN, body("supporterEnabled", false, "version", 4));

        assertThat(resp.status()).as("%s", resp).isEqualTo(409);
        assertThat(resp.code()).isEqualTo("COMMON_003");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-1127-02: 名前だけの要求は version を照合しない（現行どおり）。visibility を指定した古い版は 409（0159 のまま）")
    void 名前だけと公開範囲は現行どおり() throws Exception {
        setColumn(TEAM, "version", 5);
        assertThat(patchTeam(Actor.ADMIN, body("name", "古い版でも通る名前", "version", 1)).status()).isEqualTo(200);
        assertThat(name(TEAM)).isEqualTo("古い版でも通る名前");
        Resp visibilityStale = patchTeam(Actor.ADMIN, body("visibility", "GUESTS_AND_ABOVE", "version", 1));
        assertThat(visibilityStale.status()).isEqualTo(409);
        assertThat(visibilityStale.code()).isEqualTo("COMMON_003");
    }

    @Test
    @DisplayName("AC-1127-07: GET で取り直した版で続けて保存すると、公開範囲→スイッチ・スイッチ→公開範囲のどちらの順でも 200")
    void 取り直した版で続けて保存できる() throws Exception {
        assertThat(patchTeam(Actor.ADMIN, body("visibility", "GUESTS_AND_ABOVE", "version", getVersion())).status())
                .isEqualTo(200);
        assertThat(patchTeam(Actor.ADMIN, body("supporterEnabled", false, "version", getVersion())).status())
                .isEqualTo(200);
        assertThat(patchTeam(Actor.ADMIN, body("supporterEnabled", true, "version", getVersion())).status())
                .isEqualTo(200);
        assertThat(patchTeam(Actor.ADMIN, body("visibility", "PUBLIC", "version", getVersion())).status())
                .isEqualTo(200);
        assertThat(visibility(TEAM)).isEqualTo("PUBLIC");
        assertThat(supporterEnabled(TEAM)).isTrue();
    }

    private long getVersion() throws Exception {
        return getTeam(Actor.ADMIN).data().path("metadata").path("version").asLong();
    }

    @Test
    @DisplayName("AC-1127-08: 同じ正しい版で supporterEnabled を変える 2 本を同時に送ると、片方だけ 200・もう片方は 409。最終状態は 200 の側の値")
    void 並行のPATCHは片方だけ通る() throws Exception {
        long v = version(TEAM);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        UpdateTeamRequest first = objectMapper.convertValue(
                body("supporterEnabled", false, "name", "先に通る名前", "version", v), UpdateTeamRequest.class);
        Future<Object> a = holdInTransaction(
                () -> facade.updateTeam(fixture.teamId, first, fixture.user(TEAM, Actor.ADMIN)), held, release);
        try {
            assertThat(held.await(30, TimeUnit.SECONDS)).isTrue();
            Future<Resp> b = async(() -> patchTeam(Actor.DEPUTY_ADMIN,
                    body("supporterEnabled", false, "name", "後の名前", "version", v)));
            awaitScopeRowLockWait(TEAM, b);
            release.countDown();
            a.get(60, TimeUnit.SECONDS);
            Resp second = b.get(60, TimeUnit.SECONDS);
            assertThat(second.status()).as("%s", second).isEqualTo(409);
            assertThat(second.code()).isEqualTo("COMMON_003");
        } finally {
            release.countDown();
        }
        assertThat(name(TEAM)).isEqualTo("先に通る名前");
        assertThat(supporterEnabled(TEAM)).isFalse();
    }

    @Test
    @DisplayName("AC-1127-09: 同じ値の PATCH は 200 で版は進まない。1 回目に変更があれば同じ版の 2 回目（supporterEnabled 指定）は 409")
    void 同値のPATCHは版を進めない() throws Exception {
        long v = version(TEAM);
        assertThat(patchTeam(Actor.ADMIN, body("supporterEnabled", true, "version", v)).status()).isEqualTo(200);
        assertThat(version(TEAM)).isEqualTo(v);
        assertThat(patchTeam(Actor.ADMIN, body("supporterEnabled", true, "version", v)).status()).isEqualTo(200);
        assertThat(version(TEAM)).isEqualTo(v);

        assertThat(patchTeam(Actor.ADMIN, body("supporterEnabled", false, "version", v)).status()).isEqualTo(200);
        Resp again = patchTeam(Actor.ADMIN, body("supporterEnabled", false, "version", v));
        assertThat(again.status()).as("%s", again).isEqualTo(409);
        assertThat(again.code()).isEqualTo("COMMON_003");
    }

    @Test
    @DisplayName("AC-1127-10: supporterEnabled の null は変えない・false は false にする。version null・欠落は 400。アーカイブ済みは TEAM_002・削除済みは 404")
    void nullとfalseと境界() throws Exception {
        setColumn(TEAM, "version", 0);
        assertThat(patchTeam(Actor.ADMIN, body("supporterEnabled", null, "version", 0)).status()).isEqualTo(200);
        assertThat(supporterEnabled(TEAM)).isTrue();
        assertThat(patchTeam(Actor.ADMIN, body("supporterEnabled", false, "version", version(TEAM))).status())
                .as("version 0 は正しい版").isEqualTo(200);
        assertThat(supporterEnabled(TEAM)).isFalse();

        Map<String, Object> before = snapshot();
        assertThat(patchTeam(Actor.ADMIN, body("supporterEnabled", true, "version", null)).status()).isEqualTo(400);
        assertThat(patchTeam(Actor.ADMIN, body("supporterEnabled", true)).status()).isEqualTo(400);
        assertThat(snapshot()).isEqualTo(before);

        jdbc.update("UPDATE teams SET archived_at = NOW() WHERE id = ?", fixture.teamId);
        Resp archived = patchTeam(Actor.ADMIN, body("supporterEnabled", true, "version", version(TEAM)));
        assertThat(archived.code()).as("%s", archived).isEqualTo("TEAM_002");
        assertThat(snapshot()).isEqualTo(before);

        jdbc.update("UPDATE teams SET archived_at = NULL, deleted_at = NOW() WHERE id = ?", fixture.teamId);
        assertThat(patchTeam(Actor.ADMIN, body("supporterEnabled", true, "version", version(TEAM))).status())
                .isEqualTo(404);
    }

    @Test
    @DisplayName("AC-1127-11: MEMBER・SUPPORTER・GUEST・他チームの ADMIN・SYSTEM_ADMIN 単独は 403 COMMON_002 で何も変わらない。未ログインは 401")
    void 権限の無い人は変えられない() throws Exception {
        Map<String, Object> before = snapshot();
        for (Actor actor : actors(Actor.MEMBER, Actor.SUPPORTER, Actor.GUEST, Actor.GUEST_ENROLLED, Actor.OTHER_ADMIN,
                Actor.SYSTEM_ADMIN)) {
            Resp resp = patchTeam(actor, body("supporterEnabled", false, "version", version(TEAM)));
            assertThat(resp.status()).as("%s %s", actor, resp).isEqualTo(403);
            assertThat(resp.code()).as("%s", actor).isEqualTo("COMMON_002");
        }
        assertThat(performAs(patchJson(TEAM, fixture.teamSlug, body("supporterEnabled", false, "version",
                version(TEAM))), null).status()).isEqualTo(401);
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-1127-12: チームの 3 つの限定公開で、部外者と SYSTEM_ADMIN 単独は内部詳細 403 VISIBILITY_001・公開詳細は不存在と同じ 404 TEAM_001 で一致する")
    void 部外者とSYSTEM_ADMINは同じ応答() throws Exception {
        Resp absentPublic = perform(get("/api/v1/public/teams/{slug}", "c27-no-such-team"), TEAM, Actor.OUTSIDER);
        for (String restricted : List.of("GUESTS_AND_ABOVE", "SUPPORTERS_AND_ABOVE", "MEMBERS_AND_ABOVE")) {
            setColumn(TEAM, "visibility", restricted);
            Resp outsider = getTeam(Actor.OUTSIDER);
            Resp sys = getTeam(Actor.SYSTEM_ADMIN);
            assertThat(outsider.status()).as(restricted).isEqualTo(403);
            assertThat(outsider.code()).as(restricted).isEqualTo("VISIBILITY_001");
            assertThat(sys.status()).as(restricted).isEqualTo(outsider.status());
            assertThat(sys.code()).as(restricted).isEqualTo(outsider.code());
            for (Actor actor : actors(Actor.OUTSIDER, Actor.SYSTEM_ADMIN)) {
                Resp pub = perform(get("/api/v1/public/teams/{slug}", fixture.teamSlug), TEAM, actor);
                assertThat(pub.status()).as("%s %s", restricted, actor).isEqualTo(404);
                assertThat(pub.code()).as("%s %s", restricted, actor).isEqualTo("TEAM_001");
                assertThat(pub.json()).as("%s %s", restricted, actor).isEqualTo(absentPublic.json());
                Resp patch = patchTeam(actor, body("supporterEnabled", false, "version", version(TEAM)));
                assertThat(patch.status()).as("%s %s", restricted, actor).isEqualTo(403);
                assertThat(patch.code()).as("%s %s", restricted, actor).isEqualTo("COMMON_002");
            }
        }
        jdbc.update("UPDATE teams SET deleted_at = NOW() WHERE id = ?", fixture.teamId);
        for (Actor actor : actors(Actor.OUTSIDER, Actor.SYSTEM_ADMIN)) {
            Resp deleted = getTeam(actor);
            assertThat(deleted.status()).as("%s", actor).isEqualTo(404);
            assertThat(deleted.code()).as("%s", actor).isEqualTo("TEAM_001");
        }
    }

    @Test
    @DisplayName("AC-1127-24: チームの supporterEnabled の PATCH の SQL の本数は、サポーター数・申請数（0・1・1,000 件）に比例しない")
    void PATCHの本数は件数に比例しない() throws Exception {
        List<Integer> counts = new ArrayList<>();
        int seeded = 0;
        for (int target : new int[]{0, 1, 1000}) {
            for (int i = seeded; i < target; i++) {
                Long supporter = newUser();
                jdbc.update("INSERT INTO memberships (user_id, scope_type, scope_id, role_kind, joined_at, created_at, "
                        + "updated_at) VALUES (?, 'TEAM', ?, 'SUPPORTER', NOW(), NOW(), NOW())", supporter, fixture.teamId);
                insertPending(TEAM, newUser());
            }
            seeded = target;
            boolean next = !supporterEnabled(TEAM);
            try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
                assertThat(patchTeam(Actor.ADMIN, body("supporterEnabled", next, "version", version(TEAM))).status())
                        .isEqualTo(200);
                counts.add(capture.totalCount());
            }
        }
        assertThat(counts).as("0・1・1,000 件での本数 %s", counts).containsOnly(counts.get(0));
    }
}
