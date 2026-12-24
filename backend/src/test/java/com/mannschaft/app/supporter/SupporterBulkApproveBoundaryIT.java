package com.mannschaft.app.supporter;

import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.http.MediaType;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261010-1128 AC-1128-28b: 一括承認の重複 ID と件数の境界（両スコープ。実 MySQL・MockMvc）。
 *
 * <p>ロック読みは IN の 1 本、処理は要求の並び順に ID → 行の対応表で 1 件ずつ。同じ ID の 2 回目は処理済みとして
 * 409 {@code SUPPORTER_004}・全件巻き戻し。件数は並びの長さ（重複も数える）で 1〜100。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1128 一括承認の重複 ID と件数の境界（AC-1128-28b）")
class SupporterBulkApproveBoundaryIT extends RestrictedSupporterItSupport {

    private Resp bulkRaw(Scope scope, String json) throws Exception {
        return perform(post(base(scope) + "/supporter-applications/bulk-approve")
                .contentType(MediaType.APPLICATION_JSON).content(json), scope, Actor.ADMIN);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-28b: [A,A]・[A,B,A] は 409 SUPPORTER_004 で全件巻き戻し（A・B とも PENDING、在籍 0）")
    void 重複IDは409(Scope scope) throws Exception {
        Long a = newUser();
        Long b = newUser();
        Long appA = insertPending(scope, a);
        Long appB = insertPending(scope, b);
        for (List<Long> ids : List.of(List.of(appA, appA), List.of(appA, appB, appA))) {
            Resp resp = bulkApprove(scope, ids);
            assertThat(resp.status()).as("%s %s", ids, resp).isEqualTo(409);
            assertThat(resp.code()).isEqualTo("SUPPORTER_004");
            assertThat(applicationStatus(appA)).isEqualTo("PENDING");
            assertThat(applicationStatus(appB)).isEqualTo("PENDING");
            assertThat(allMemberships(scope, a) + allMemberships(scope, b)).isZero();
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-28b: []・null・101 件（重複を含む並びの長さ）は 400（既存の検証エラー形式で同じコード）")
    void 件数の境界は400(Scope scope) throws Exception {
        Long a = newUser();
        Long appA = insertPending(scope, a);
        Resp empty = bulkRaw(scope, "{\"applicationIds\":[]}");
        Resp nul = bulkRaw(scope, "{\"applicationIds\":null}");
        List<Long> tooMany = new ArrayList<>();
        for (int i = 0; i < 101; i++) {
            tooMany.add(appA);
        }
        Resp over = bulkApprove(scope, tooMany);
        for (Resp resp : List.of(empty, nul, over)) {
            assertThat(resp.status()).as("%s", resp).isEqualTo(400);
            assertThat(resp.code()).isEqualTo(empty.code());
        }
        assertThat(applicationStatus(appA)).isEqualTo("PENDING");
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-1128-28b/29: 1 件・100 件（重複なし）は 204。100 件でも申請のロック読みは IN の 1 本")
    void 一件と百件は204(Scope scope) throws Exception {
        setColumn(scope, "visibility", scope == Scope.TEAM ? "SUPPORTERS_AND_ABOVE" : "PRIVATE");
        Long one = newUser();
        assertThat(bulkApprove(scope, List.of(insertPending(scope, one))).status()).isEqualTo(204);
        assertThat(activeSupporterMemberships(scope, one)).isEqualTo(1);

        List<Long> users = new ArrayList<>();
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 100; i++) {
            Long u = newUser();
            users.add(u);
            ids.add(insertPending(scope, u));
        }
        List<String> sqls;
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            Resp resp = bulkApprove(scope, ids);
            assertThat(resp.status()).as("%s", resp).isEqualTo(204);
            sqls = capture.capturedSqls().stream().map(s -> s.toLowerCase(Locale.ROOT)).toList();
        }
        assertThat(sqls.stream().filter(s -> s.contains(" supporter_applications") && s.contains("for update")).count())
                .as("申請のロック読み").isEqualTo(1);
        for (Long u : users) {
            assertThat(activeSupporterMemberships(scope, u)).isEqualTo(1);
        }
    }
}
