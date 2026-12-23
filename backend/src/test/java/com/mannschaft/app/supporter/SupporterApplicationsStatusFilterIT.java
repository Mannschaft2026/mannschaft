package com.mannschaft.app.supporter;

import com.fasterxml.jackson.databind.JsonNode;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.support.test.scopecontent.AbstractSupporterScopeIT;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

/**
 * CMP-261010-1127: サポーター申請一覧の状態の絞り込み（{@code ?status=PENDING}）の結合試験（実 MySQL・MockMvc。AC-1127-22）。
 *
 * <p>既存の一覧 API に省略可能な {@code status} を足す（無指定なら現行どおり全状態）。並び順は {@code created_at DESC, id DESC}
 * に固定し、同じ作成日時がページの境目をまたいでも重複・欠落しない。申請者は一括で引き、1 ページ 50 件でも問い合わせの本数は
 * 件数に比例しない。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261010-1127 サポーター申請一覧の状態の絞り込み（AC-1127-22）")
class SupporterApplicationsStatusFilterIT extends AbstractSupporterScopeIT {

    private Resp list(Scope scope, String status, int page, int size) throws Exception {
        var request = get("/api/v1/{path}/{slug}/supporter-applications", scope.path(), fixture.slug(scope))
                .param("page", String.valueOf(page)).param("size", String.valueOf(size));
        if (status != null) {
            request = request.param("status", status);
        }
        return perform(request, scope, Actor.ADMIN);
    }

    /** 申請を状態・作成日時を指定して直接置く。 */
    private Long insertApplication(Scope scope, String status, String createdAt) {
        Long userId = newUser();
        jdbc.update("INSERT INTO supporter_applications (scope_type, scope_id, user_id, status, created_at, updated_at) "
                + "VALUES (?, ?, ?, ?, ?, ?)", scope.name(), fixture.scopeId(scope), userId, status, createdAt, createdAt);
        return jdbc.queryForObject("SELECT MAX(id) FROM supporter_applications WHERE user_id = ?", Long.class, userId);
    }

    private static List<Long> ids(Resp resp) {
        List<Long> ids = new ArrayList<>();
        for (JsonNode node : resp.data()) {
            ids.add(node.path("id").asLong());
        }
        return ids;
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("AC-1127-22: 処理済み 50 件と古い PENDING 1 件があると、status=PENDING の 1 件目に古い申請が出る。status を省けば全状態")
    void 古いPENDINGが先頭に出る(Scope scope) throws Exception {
        Long oldPending = insertApplication(scope, "PENDING", "2026-01-01 00:00:00");
        for (int i = 0; i < 50; i++) {
            insertApplication(scope, i % 2 == 0 ? "APPROVED" : "REJECTED", "2026-06-01 00:00:00");
        }

        Resp pending = list(scope, "PENDING", 0, 50);
        assertThat(pending.status()).as("%s", pending).isEqualTo(200);
        assertThat(ids(pending)).containsExactly(oldPending);
        for (JsonNode node : pending.data()) {
            assertThat(node.path("status").asText()).isEqualTo("PENDING");
        }

        Resp all = list(scope, null, 0, 100);
        assertThat(all.status()).isEqualTo(200);
        assertThat(ids(all)).as("status を省けば全状態（現行どおり）").hasSize(51);
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("AC-1127-22: created_at DESC, id DESC の順で、同じ作成日時がページの境目をまたいでも重複・欠落しない（全ページの和 = PENDING の全件）")
    void ページの境目で重複も欠落もない(Scope scope) throws Exception {
        Set<Long> expected = new HashSet<>();
        for (int i = 0; i < 7; i++) {
            expected.add(insertApplication(scope, "PENDING", "2026-03-03 03:03:03"));
        }
        expected.add(insertApplication(scope, "PENDING", "2026-03-04 00:00:00"));
        insertApplication(scope, "APPROVED", "2026-03-05 00:00:00");

        List<Long> seen = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            Resp resp = list(scope, "PENDING", page, 3);
            assertThat(resp.status()).isEqualTo(200);
            seen.addAll(ids(resp));
        }
        assertThat(seen).as("重複なし").doesNotHaveDuplicates();
        assertThat(new HashSet<>(seen)).as("欠落なし").isEqualTo(expected);
        List<Long> sameTime = new ArrayList<>(seen.subList(1, seen.size()));
        List<Long> sorted = new ArrayList<>(sameTime);
        sorted.sort((a, b) -> Long.compare(b, a));
        assertThat(sameTime).as("同じ作成日時は id DESC").isEqualTo(sorted);
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("AC-1127-22: 不正な status は 400 COMMON_001")
    void 不正な値は400(Scope scope) throws Exception {
        Resp resp = list(scope, "WHATEVER", 0, 50);
        assertThat(resp.status()).isEqualTo(400);
        assertThat(resp.code()).isEqualTo("COMMON_001");
    }

    @ParameterizedTest
    @EnumSource(Scope.class)
    @DisplayName("AC-1127-22: 申請者は一括で引く（1 件と 50 件で問い合わせの本数が同じ）")
    void 申請者を一括で引く(Scope scope) throws Exception {
        insertApplication(scope, "PENDING", "2026-02-01 00:00:00");
        int one;
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            assertThat(list(scope, "PENDING", 0, 50).status()).isEqualTo(200);
            one = capture.totalCount();
        }
        for (int i = 0; i < 49; i++) {
            insertApplication(scope, "PENDING", "2026-02-02 00:00:00");
        }
        int fifty;
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            Resp resp = list(scope, "PENDING", 0, 50);
            assertThat(ids(resp)).hasSize(50);
            fifty = capture.totalCount();
        }
        assertThat(fifty).as("1 件 %d 本 / 50 件 %d 本", one, fifty).isEqualTo(one);
    }
}
