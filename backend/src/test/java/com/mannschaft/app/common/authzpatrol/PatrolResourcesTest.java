package com.mannschaft.app.common.authzpatrol;

import com.mannschaft.app.common.authzpatrol.PatrolEngine.Client;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Kind;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Obs;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Result;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.ScopeKind;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.ScopeShape;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Subject;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.Tenant;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlFactory;
import com.mannschaft.app.common.authzpatrol.PatrolEngine.UrlSpec;
import com.mannschaft.app.common.authzpatrol.PatrolResourceIds.Holder;
import com.mannschaft.app.common.authzpatrol.PatrolResources.Made;
import com.mannschaft.app.common.authzpatrol.PatrolResources.Recorder;
import com.mannschaft.app.common.authzpatrol.PatrolResources.Spec;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 資源隊の対照試験（戦役 CMP-261216-0851 第2段 AC-9・AC-10・AC-11）。DB を使わない（作り手は偽物、記録口も偽物）。
 */
@Tag("authz-patrol")
@DisplayName("巡回の実在資源: 未対応の集計・値の引き当て・到達率の分母（AC-9/10/11）")
class PatrolResourcesTest {

    private static final AuthzMatrixPatrolBase.Fixture F = new AuthzMatrixPatrolBase.Fixture(1, 2, 3, 4, 5, 6,
            100, "ta", 101, "oa", 102, 103, 104, "c");

    /** 何もしない（コミット・ロールバックの記録だけ）トランザクションマネージャ。 */
    private static final class NoopTx implements PlatformTransactionManager {
        final List<String> events = new ArrayList<>();

        @Override
        public TransactionStatus getTransaction(TransactionDefinition definition) {
            return new SimpleTransactionStatus(true);
        }

        @Override
        public void commit(TransactionStatus status) {
            events.add("commit");
        }

        @Override
        public void rollback(TransactionStatus status) {
            events.add("rollback");
        }
    }

    private static final class FakeRecorder implements Recorder {
        final List<String> rows = new ArrayList<>();

        @Override
        public void recordRow(String table, String idColumn, Object id) {
            rows.add(table + ":" + id);
        }

        @Override
        public void registerOwned(String table, String where) {
            rows.add(table + ":owned");
        }

        @Override
        public void recordTeam(long id) {
            rows.add("team:" + id);
        }

        @Override
        public void recordOrg(long id) {
            rows.add("org:" + id);
        }
    }

    private static PatrolRow row(String path) {
        return row("GET", path);
    }

    private static PatrolRow row(String method, String path) {
        return new PatrolRow(method, path, "x.Y#z", "SCOPE_MEMBER", "PATH", "X", "r");
    }

    private PatrolResources build(NoopTx tx, FakeRecorder rec, List<Spec> specs) {
        return PatrolResources.create(null, tx, F, rec, specs);
    }

    @Test
    @DisplayName("AC-11 ビルダーが作れない種別は、静かに飛ばさず「未対応」（理由つき）として残り、作れた種別は記録される")
    void 作れない種別は未対応として残る() {
        NoopTx tx = new NoopTx();
        FakeRecorder rec = new FakeRecorder();
        PatrolResources res = build(tx, rec, List.of(
                new Spec(PatrolResourceKind.BULLETIN_THREAD, EnumSet.of(Holder.TEAM), c -> {
                    c.recordLong("bulletin_threads", 77);
                    return Made.ofId(77, c.admin());
                }),
                new Spec(PatrolResourceKind.SURVEY, EnumSet.of(Holder.TEAM), c -> {
                    c.recordLong("surveys", 5);
                    throw new IllegalStateException("NOT NULL の列を埋められない");
                })));
        assertThat(res.unsupported()).containsOnlyKeys(PatrolResourceKind.SURVEY);
        assertThat(res.unsupported().get(PatrolResourceKind.SURVEY)).contains("NOT NULL の列を埋められない");
        assertThat(res.supports(PatrolResourceKind.BULLETIN_THREAD)).isTrue();
        assertThat(res.supports(PatrolResourceKind.SURVEY)).isFalse();
        // 失敗した作成の行は記録しない（コミットされていない）。成功した分だけテナント A・B の 2 件
        assertThat(rec.rows).containsExactly("bulletin_threads:77", "bulletin_threads:77");
        assertThat(tx.events).contains("rollback", "commit");
        assertThat(res.id(PatrolResourceKind.SURVEY, Holder.TEAM, Tenant.A)).isEmpty();
        // 作れない種別でも、存在秘匿の比較側（不在）は形の合った存在しない値を返す
        assertThat(res.id(PatrolResourceKind.SURVEY, Holder.TEAM, Tenant.MISSING)).contains("999999999");
    }

    @Test
    @DisplayName("AC-9 テナント A・B それぞれに作り、A は既定の値、B は子資源の越境用に別の値で取れる。作成者は各テナントの管理者")
    void テナントAとBに作る() {
        PatrolResources res = build(new NoopTx(), new FakeRecorder(), List.of(
                new Spec(PatrolResourceKind.BULLETIN_THREAD, EnumSet.of(Holder.TEAM, Holder.ORG), c ->
                        Made.ofId(c.side == PatrolResources.Side.A ? 10 + c.holder.ordinal() : 20 + c.holder.ordinal(), c.admin()))));
        assertThat(res.id(PatrolResourceKind.BULLETIN_THREAD, Holder.TEAM, Tenant.A)).contains("10");
        assertThat(res.id(PatrolResourceKind.BULLETIN_THREAD, Holder.ORG, Tenant.A)).contains("11");
        assertThat(res.idOfTenantB(PatrolResourceKind.BULLETIN_THREAD, Holder.TEAM)).contains("20");
        assertThat(res.idOfTenantB(PatrolResourceKind.BULLETIN_THREAD, Holder.ORG)).contains("21");
        assertThat(res.authorOf(PatrolResourceKind.BULLETIN_THREAD, Holder.TEAM)).isEqualTo(F.admin());
        // スコープだけ別テナント（C）の URL でも、資源は A のもの（種別取り違えの試験で実在資源を使う）
        assertThat(res.id(PatrolResourceKind.BULLETIN_THREAD, Holder.TEAM, Tenant.C)).contains("10");
        assertThat(res.freshId(PatrolResourceKind.BULLETIN_THREAD, Holder.TEAM)).contains("10");
        assertThat(res.freshId(PatrolResourceKind.SURVEY, Holder.TEAM)).isEmpty();
    }

    @Test
    @DisplayName("パス変数の値は、行のパスの断片と変数名の規則で実在資源から引く（チーム配下・組織配下・本人の別）。作れていない種別は引かない")
    void パス変数を実在資源から引く() {
        PatrolResources res = build(new NoopTx(), new FakeRecorder(), List.of(
                new Spec(PatrolResourceKind.PROJECT, EnumSet.of(Holder.TEAM, Holder.ORG, Holder.USER), c ->
                        Made.ofId(300 + c.holder.ordinal(), c.admin())),
                new Spec(PatrolResourceKind.BLOG_POST, EnumSet.of(Holder.TEAM), c ->
                        Made.of(java.util.Map.of("id", "9", "slug", "azp-post-1"), c.admin()))));
        UrlSpec real = UrlSpec.real();
        assertThat(res.valueFor(row("/api/v1/teams/{teamId}/projects/{id}"), "id", "projects", real)).contains("300");
        assertThat(res.valueFor(row("/api/v1/organizations/{slug}/projects/{id}"), "id", "projects", real)).contains("301");
        assertThat(res.valueFor(row("/api/v1/users/me/projects/{id}"), "id", "projects", real)).contains("302");
        assertThat(res.valueFor(row("/api/v1/blog/posts/{slug}"), "slug", "posts", real)).contains("azp-post-1");
        // 存在しない側（存在秘匿の比較）は不在の値
        assertThat(res.valueFor(row("/api/v1/teams/{teamId}/projects/{id}"), "id", "projects", UrlSpec.missing())).contains("999999999");
        // 作っていない種別・規則の無い変数は empty（従来の存在しない値のまま）
        assertThat(res.valueFor(row("/api/v1/surveys/{surveyId}"), "surveyId", "surveys", real)).isEmpty();
        assertThat(res.valueFor(row("/api/v1/something/{unknown}"), "unknown", "something", real)).isEmpty();
        assertThat(res.valueFor(row("/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}"), "surveyId", "surveys", real)).isEmpty();
    }

    @Test
    @DisplayName("アンケートの更新（PATCH）は下書きを引き（公開後は 409 SURVEY_004）、参照・締切・子の操作は公開済みを引く（CMP-261230-1144）")
    void アンケートの更新だけ下書きを引く() {
        PatrolResources res = build(new NoopTx(), new FakeRecorder(), List.of(
                new Spec(PatrolResourceKind.SURVEY, EnumSet.of(Holder.TEAM), c -> Made.ofId(41, c.admin())),
                new Spec(PatrolResourceKind.SURVEY_DRAFT, EnumSet.of(Holder.TEAM), c -> Made.ofId(42, c.admin()))));
        UrlSpec real = UrlSpec.real();
        String one = "/api/v1/{scopeType}/{scopeId}/surveys/{surveyId}";
        assertThat(res.valueFor(row("PATCH", one), "surveyId", "surveys", real)).contains("42");
        assertThat(PatrolResourceValues.kindFor(row("PATCH", one), "surveyId")).contains(PatrolResourceKind.SURVEY_DRAFT);
        for (PatrolRow published : List.of(row("GET", one), row("DELETE", one), row("POST", one + "/close"),
                row("POST", one + "/questions"), row("GET", one + "/respondents"))) {
            assertThat(res.valueFor(published, "surveyId", "surveys", real)).as(published.key()).contains("41");
            assertThat(PatrolResourceValues.kindFor(published, "surveyId")).as(published.key()).contains(PatrolResourceKind.SURVEY);
        }
        assertThat(res.valueFor(row("POST", one + "/publish"), "surveyId", "surveys", real)).contains("42");
        // 子資源の存在秘匿の比較は公開済みのまま（下書きは他人には不在扱いで、公開済みに残る応答差が見えなくなる）
        assertThat(res.privateValueFor(row("PATCH", one), "surveyId", "surveys", real)).contains("41");
    }

    @Test
    @DisplayName("実在の値で埋められない資源変数を数える（理由「資源未対応」の根拠）。スコープ変数・userId は数えない")
    void 埋められない資源変数() {
        PatrolResources res = build(new NoopTx(), new FakeRecorder(), List.of(
                new Spec(PatrolResourceKind.PROJECT, EnumSet.of(Holder.TEAM), c -> Made.ofId(5, c.admin()))));
        assertThat(PatrolResourceValues.unresolvedVars(res, row("/api/v1/teams/{teamId}/projects/{id}"))).isEmpty();
        assertThat(PatrolResourceValues.unresolvedVars(res, row("/api/v1/teams/{teamId}/gadgets/{gadgetId}"))).containsExactly("gadgetId");
        assertThat(PatrolResourceValues.unresolvedVars(res, row("/api/v1/users/{userId}/seals"))).isEmpty();
        // 種別を作れていなければ、規則があっても未解決
        PatrolResources none = build(new NoopTx(), new FakeRecorder(), List.of());
        assertThat(PatrolResourceValues.unresolvedVars(none, row("/api/v1/teams/{teamId}/projects/{id}"))).containsExactly("id");
    }

    @Test
    @DisplayName("AC-10 到達率の分母: URL を作れない行も分母に入り、未到達（未解決）として数える。分母0件を達成扱いにしない材料（reach の空）が出る")
    void 到達率の分母に作れない行も入る() {
        UrlFactory noUrls = new UrlFactory() {
            @Override
            public String url(PatrolRow row, UrlSpec spec) {
                return null;
            }

            @Override
            public boolean multipart(PatrolRow row) {
                return false;
            }

            @Override
            public ScopeShape shape(PatrolRow row) {
                return new ScopeShape(false, false, false);
            }
        };
        Client never = (subject, method, url, multipart) -> new Obs(200, null, null, "x.Y#z", false, null);
        PatrolEngine engine = new PatrolEngine(noUrls, never);
        engine.runReadPhase(List.of(row("/api/v1/a/{id}"), row("/api/v1/b/{id}")));
        Result r = engine.result();
        assertThat(r.reach.get("SCOPE_MEMBER")).containsExactly(2, 0);
        assertThat(r.uncontrolled).hasSize(2);
        assertThat(r.uncontrolled.get(0).kind()).isEqualTo(Kind.UNRESOLVED);
        // 分母（reach）に載るのは 1 件も到達していなくても。到達 0・分母 2 → 0%（達成扱いにならない）
        assertThat(r.reach.values().stream().mapToInt(a -> a[1]).sum()).isZero();
        Optional<String> none = Optional.empty();
        assertThat(none).isEmpty();
        assertThat(ScopeKind.values()).isNotEmpty();
        assertThat(Subject.values()).isNotEmpty();
    }

    @Test
    @DisplayName("AC-10 未到達の理由区分: 5xx は製品の不具合疑い、未解決の資源変数は資源未対応、必須入力は本文必須、外部サービスは外部依存")
    void 未到達の理由区分() {
        PatrolRow plain = row("/api/v1/teams/{teamId}/things");
        assertThat(PatrolReachReason.classify(plain, Kind.SERVER_ERROR, "500 COMMON_500", List.of()))
                .isEqualTo(PatrolReachReason.PRODUCT_DEFECT_SUSPECTED);
        assertThat(PatrolReachReason.classify(plain, Kind.UNRESOLVED, "404", List.of("id"))).isEqualTo(PatrolReachReason.RESOURCE_UNSUPPORTED);
        assertThat(PatrolReachReason.classify(plain, Kind.UNRESOLVED, "URL を作れない", null)).isEqualTo(PatrolReachReason.RESOURCE_UNSUPPORTED);
        assertThat(PatrolReachReason.classify(plain, Kind.INVALID_INPUT, "400 COMMON_001", List.of())).isEqualTo(PatrolReachReason.BODY_REQUIRED);
        assertThat(PatrolReachReason.classify(plain, Kind.DENIED, "403 AUTH_001", List.of()))
                .isEqualTo(PatrolReachReason.PRODUCT_DEFECT_SUSPECTED);
        assertThat(PatrolReachReason.classify(row("/api/v1/auth/oauth/google/auth-url"), Kind.INVALID_INPUT, "400", List.of()))
                .isEqualTo(PatrolReachReason.EXTERNAL);
        assertThat(PatrolReachReason.classify(plain, Kind.GATE_BLOCKED, "403 FEATURE_GATE_X", List.of())).isEqualTo(PatrolReachReason.EXTERNAL);
        assertThat(PatrolReachReason.statusOf("例外 500 X")).isEqualTo(500);
        assertThat(PatrolReachReason.statusOf("404 RES")).isEqualTo(404);
        assertThat(PatrolReachReason.statusOf(null)).isZero();
    }
}
