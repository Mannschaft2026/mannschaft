package com.mannschaft.app.support.test.scopecontent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.scopecontent.ScopeContentFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Route;
import com.mannschaft.app.support.test.scopecontent.ScopeContentMatrixTable.Viewer;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261124-0159: 親チーム上限の表駆動 IT ハーネス（{@code ScopeContentAccessMatrixIT} の基底。F00 §20.6）。
 *
 * <p>各ドメイン PR はパッケージ別のサブクラス（CI シャード分散のため 1 クラスを巨大化させない）を作り、
 * {@link #matrixFile()} で自パッケージの表 {@code scope_content_matrix/<package>.yaml} を返す。
 * 表の期待値は本戦役前の実挙動のスナップショットから作る（試練の作法: まず origin/main で権限あり側を記録し、
 * 次に権限なし側＝部外者と同一応答の red を書く）。</p>
 *
 * <ul>
 *   <li><b>フィクスチャ</b>: {@link ScopeContentFixture}（非公開チームと閲覧者 8 区分）。</li>
 *   <li><b>比較器</b>: {@link #sameAsOutsider} — status・{@code error.code}・{@code error.message} の完全一致。</li>
 *   <li><b>スナップショット記録器</b>: 実行した全応答の要約を {@code build/scope-content-matrix/<package>.tsv} へ書く
 *       （権限あり側の期待値づくりと、上限の追加で変わったのが権限なし側だけであることの差分確認に使う）。</li>
 * </ul>
 */
public abstract class AbstractScopeContentAccessMatrixIT extends AbstractMySqlIntegrationTest {

    @Autowired protected MockMvc mvc;
    @Autowired protected ObjectMapper objectMapper;
    @Autowired private PlatformTransactionManager transactionManager;
    @PersistenceContext protected EntityManager em;

    protected ScopeContentFixture fixture;
    private final List<String> snapshot = new ArrayList<>();
    /** {@link #roleOnlyAdminIsConcealed} が作った「在籍なし・ADMIN ロールだけ残った人」（後始末用）。 */
    private Long roleOnlyAdminId;

    /** 自パッケージの表（{@code src/test/resources/scope_content_matrix/<package>.yaml}）。 */
    protected abstract Path matrixFile();

    /** 表の {@code params} で {@code @} から始まる値を、派生クラスが作ったデータの ID 等へ解決する。 */
    protected String resolveParam(String name, String value) {
        throw new IllegalArgumentException("未解決のパラメータ: " + name + "=" + value);
    }

    /** フィクスチャ作成後に、派生クラスが経路の対象データ（スレッド・ファイル等）を作るフック。 */
    protected void seed(ScopeContentFixture fixture) {
    }

    @BeforeEach
    void createFixture() {
        fixture = new TransactionTemplate(transactionManager).execute(t -> {
            ScopeContentFixture created = ScopeContentFixture.create(em);
            seed(created);
            return created;
        });
    }

    @AfterEach
    void deleteFixtureAndWriteSnapshot() {
        if (fixture != null) {
            new TransactionTemplate(transactionManager).executeWithoutResult(t -> {
                if (roleOnlyAdminId != null) {
                    em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :id")
                            .setParameter("id", roleOnlyAdminId).executeUpdate();
                    em.createNativeQuery("DELETE FROM users WHERE id = :id")
                            .setParameter("id", roleOnlyAdminId).executeUpdate();
                    roleOnlyAdminId = null;
                }
                fixture.delete(em);
            });
        }
        writeSnapshot();
    }

    @TestFactory
    Stream<DynamicTest> 非公開チームの閲覧者8区分() {
        ScopeContentMatrixTable table = ScopeContentMatrixTable.load(matrixFile());
        List<DynamicTest> tests = new ArrayList<>();
        for (Route route : table.routes()) {
            for (Viewer viewer : Viewer.values()) {
                tests.add(DynamicTest.dynamicTest(route.id() + " " + viewer + " " + route.expectationOf(viewer),
                        () -> verify(table.packageName(), route, viewer)));
            }
        }
        return tests.stream();
    }

    /**
     * 公開経路: 公開チームなら成功（目印が見える）、非公開チーム（MEMBERS_AND_ABOVE）では 8 区分の全員に対し、
     * 目印を返さず、不在データと同一応答（absent があれば status・code・message 完全一致）であること。
     * absent を持たない経路（一覧・集計）は、API 全体の拒否ではなく対象データの除外が契約なので（F00 §20.5.3）、
     * 非公開化後も 200 で公開中と同じ形（最上位の項目と data の型）の応答を返すこと。total があれば、
     * 総件数が totalDrop だけ減ること（F00 AC-0159-27: 件数クエリも上限で絞る）。
     */
    private void verifyPublicRoute(String pkg, Route route, Viewer viewer) throws Exception {
        Actor actor = Actor.valueOf(viewer.name());
        String hides = route.hides() == null ? null
                : (route.hides().startsWith("@") ? resolveParam("hides", route.hides()) : route.hides());
        setTeamVisibility("PUBLIC");
        Response control;
        try {
            control = perform(route, actor);
        } finally {
            setTeamVisibility("MEMBERS_AND_ABOVE");
        }
        assertThat(control.status()).as("%s %s 公開中は 2xx（対照）: %s", route.id(), viewer, control).isBetween(200, 299);
        if (hides != null) {
            assertThat(control.body()).as("%s %s 公開中は目印が見える（対照）", route.id(), viewer).contains(hides);
        }
        Response capped = perform(route, actor);
        snapshot.add(String.join("\t", pkg, route.id(), viewer.name(), String.valueOf(capped.status()),
                String.valueOf(capped.code())));
        if (hides != null) {
            assertThat(capped.body()).as("%s %s 非公開チームでは目印を返さない", route.id(), viewer).doesNotContain(hides);
        }
        if (route.absentPath() != null) {
            Route absentRoute = new Route(route.id(), route.method(), route.absentPath(), route.params(), route.expect());
            Response absent = perform(absentRoute, actor);
            assertThat(sameAsOutsider(capped, absent))
                    .as("%s %s 非公開チームでは不在データと同一応答: capped=%s absent=%s", route.id(), viewer, capped, absent)
                    .isTrue();
        } else {
            assertThat(capped.status()).as("%s %s 非公開化後も 200（対象データの除外であり API の拒否ではない）: %s",
                    route.id(), viewer, capped).isEqualTo(200);
            JsonNode controlJson = objectMapper.readTree(control.body());
            JsonNode cappedJson = objectMapper.readTree(capped.body());
            assertThat(fieldNames(cappedJson)).as("%s %s 非公開化後も公開中と同じ形（最上位の項目）", route.id(), viewer)
                    .isEqualTo(fieldNames(controlJson));
            assertThat(cappedJson.path("data").getNodeType())
                    .as("%s %s 非公開化後も公開中と同じ形（data の型）", route.id(), viewer)
                    .isEqualTo(controlJson.path("data").getNodeType());
        }
        if (route.checksKeeps()) {
            String keeps = route.keepsId().startsWith("@") ? resolveParam("keeps", route.keepsId()) : route.keepsId();
            JsonNode cappedData = objectMapper.readTree(capped.body()).path("data");
            java.util.List<String> ids = new java.util.ArrayList<>();
            cappedData.forEach(item -> ids.add(item.path("id").asText()));
            assertThat(cappedData.isArray()).as("%s %s 非公開化後の data は配列", route.id(), viewer).isTrue();
            // 対照（別の公開チーム）が残ることで、非公開化後も頁が埋まり件数クエリが走る前提も保証する
            assertThat(ids).as("%s %s 非公開化後も対照データ（他チーム）は残る", route.id(), viewer).contains(keeps);
        }
        if (route.checksTotal()) {
            JsonNode controlTotal = objectMapper.readTree(control.body()).at(route.totalPointer());
            JsonNode cappedTotal = objectMapper.readTree(capped.body()).at(route.totalPointer());
            assertThat(controlTotal.isNumber()).as("%s %s 公開中の総件数 %s が数値", route.id(), viewer,
                    route.totalPointer()).isTrue();
            assertThat(cappedTotal.isNumber()).as("%s %s 非公開化後の総件数 %s が数値", route.id(), viewer,
                    route.totalPointer()).isTrue();
            assertThat(cappedTotal.asLong()).as("%s %s 総件数は非公開チームの分（%d 件）だけ減る", route.id(), viewer,
                    route.totalDrop()).isEqualTo(controlTotal.asLong() - route.totalDrop());
        }
    }

    private static java.util.Set<String> fieldNames(JsonNode node) {
        java.util.Set<String> names = new java.util.TreeSet<>();
        node.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private void verify(String pkg, Route route, Viewer viewer) throws Exception {
        if (route.isPublicRoute()) {
            verifyPublicRoute(pkg, route, viewer);
            return;
        }
        Response actual = perform(route, Actor.valueOf(viewer.name()));
        Response outsider = viewer == Viewer.OUTSIDER ? actual : perform(route, Actor.OUTSIDER);
        snapshot.add(String.join("\t", pkg, route.id(), viewer.name(), String.valueOf(actual.status()),
                String.valueOf(actual.code())));
        String expectation = route.expectationOf(viewer);
        if (expectation.equals("ALLOW")) {
            assertThat(actual.status()).as("%s %s は本戦役前どおり 2xx", route.id(), viewer).isBetween(200, 299);
        } else if (expectation.startsWith("STATUS:")) {
            assertThat(actual.status()).as("%s %s", route.id(), viewer)
                    .isEqualTo(Integer.parseInt(expectation.substring("STATUS:".length())));
        } else {
            // 部外者の応答そのものが 200 だと code・message が両方 null で一致し、認可の全面欠落を見逃すため、先に独立に拒否を確かめる
            assertThat(isRejection(outsider))
                    .as("%s 部外者の応答は拒否（存在秘匿の 404 か契約上の 403 で error.code あり）であること: outsider=%s", route.id(), outsider)
                    .isTrue();
            assertThat(sameAsOutsider(actual, outsider))
                    .as("%s %s は部外者と同一応答であること: actual=%s outsider=%s", route.id(), viewer, actual, outsider)
                    .isTrue();
        }
    }

    /** 拒否応答（403 または 404、かつ error.code を持つ）。部外者の応答が 200 のような成功応答でないことの確認に使う。 */
    public static boolean isRejection(Response response) {
        return (response.status() == 403 || response.status() == 404) && response.code() != null;
    }

    /** 部外者と同一応答（status・error.code・error.message の完全一致）。 */
    public static boolean sameAsOutsider(Response actual, Response outsider) {
        return actual.status() == outsider.status()
                && java.util.Objects.equals(actual.code(), outsider.code())
                && java.util.Objects.equals(actual.message(), outsider.message());
    }

    /** 応答の要約（body は HTTP 応答本文そのもの。本文に出てはならない値の検査に使う）。 */
    public record Response(int status, String code, String message, String body) {
        public Response(int status, String code, String message) {
            this(status, code, message, "");
        }
    }

    /** チームの公開範囲を（コミットして）切り替える。公開経路の対照（公開中は見える）に使う。 */
    protected void setTeamVisibility(String visibility) {
        new TransactionTemplate(transactionManager).executeWithoutResult(
                t -> ScopeContentFixture.setTeamVisibility(em, fixture.teamId, visibility));
    }

    /**
     * 公開チーム（{@code SUPPORTERS_AND_ABOVE}）では、在籍サポーターの結果が本戦役前と同一（= 在籍確認を通る）であることを
     * 表の MEMBER が ALLOW の全経路で固定する（F00 §20 D. 共通: 公開チームでは本戦役前と同一）。
     * 門は非公開チームだけを上限で絞るため、ここが 403 になれば公開チームのサポーターの回帰。
     */
    protected Stream<DynamicTest> publicTeamSupporterKeepsAccess() {
        new TransactionTemplate(transactionManager).executeWithoutResult(t ->
                ScopeContentFixture.setTeamVisibility(em, fixture.teamId, "SUPPORTERS_AND_ABOVE"));
        ScopeContentMatrixTable table = ScopeContentMatrixTable.load(matrixFile());
        List<DynamicTest> tests = new ArrayList<>();
        for (Route route : table.routes()) {
            if (!"ALLOW".equals(route.expectationOf(Viewer.MEMBER))) {
                continue;
            }
            if (deniesSupporterEvenInPublicTeam(route)) {
                tests.add(DynamicTest.dynamicTest("公開チーム " + route.id() + " SUPPORTER は部外者と同一応答", () -> {
                    Response outsider = perform(route, Actor.OUTSIDER);
                    Response actual = perform(route, Actor.SUPPORTER);
                    assertThat(isRejection(outsider)).as("%s 部外者の応答は拒否: %s", route.id(), outsider).isTrue();
                    assertThat(sameAsOutsider(actual, outsider))
                            .as("%s 公開チームのサポーター: %s / 部外者: %s", route.id(), actual, outsider).isTrue();
                }));
                continue;
            }
            tests.add(DynamicTest.dynamicTest("公開チーム " + route.id() + " SUPPORTER は本戦役前どおり 2xx", () -> {
                Response actual = perform(route, Actor.SUPPORTER);
                assertThat(actual.status()).as("%s 公開チームのサポーター: %s", route.id(), actual).isBetween(200, 299);
            }));
        }
        return tests.stream();
    }

    /** 公開チームでもサポーターに見せないと決めた経路か（既定は無い。決定のある機能だけが上書きし、根拠を書く）。 */
    protected boolean deniesSupporterEvenInPublicTeam(Route route) {
        return false;
    }

    /**
     * 在籍を失って user_roles に ADMIN だけ残った人（memberships なし）は、非公開チームでも公開チームでも、
     * 表の全経路で部外者と同一応答であること（ロールだけで通る経路にも上限・在籍確認を AND する。F00 §20.4・AC-0159-94）。
     * 公開経路（hides / absent を持つ経路）は対象外（所属に依らない経路のため）。
     */
    protected Stream<DynamicTest> roleOnlyAdminIsConcealed() {
        // ScopeContentFixture が使う base+0〜9 の外（base+10〜19 は未使用）に置く
        Long staleAdmin = fixture.user(Actor.ADMIN) + 10;
        new TransactionTemplate(transactionManager).executeWithoutResult(t -> {
            MembershipTestHelper.insertActiveUser(em, staleAdmin);
            MembershipTestHelper.insertUserRole(em, staleAdmin, "ADMIN", fixture.teamId, null);
            em.flush();
        });
        roleOnlyAdminId = staleAdmin;
        ScopeContentMatrixTable table = ScopeContentMatrixTable.load(matrixFile());
        List<DynamicTest> tests = new ArrayList<>();
        for (Route route : table.routes()) {
            if (route.isPublicRoute()) {
                continue;
            }
            tests.add(DynamicTest.dynamicTest(route.id() + " 在籍なし・ADMIN ロールだけ残った人は部外者と同一応答", () -> {
                Response outsider = perform(route, Actor.OUTSIDER);
                Response stale = performAs(route, staleAdmin);
                assertThat(isRejection(outsider)).as("%s 部外者の応答は拒否: %s", route.id(), outsider).isTrue();
                assertThat(sameAsOutsider(stale, outsider))
                        .as("%s ロールだけ残った ADMIN は部外者と同一応答: stale=%s outsider=%s", route.id(), stale, outsider)
                        .isTrue();
            }));
        }
        return tests.stream();
    }

    /** 経路が要求する追加ヘッダ等（例: テナント組織の {@code X-Organization-Id}）を派生クラスが足すフック。既定は何もしない。 */
    protected MockHttpServletRequestBuilder customizeRequest(MockHttpServletRequestBuilder builder, Route route) {
        return builder;
    }

    /**
     * IDOR 検査: 自チームの URL で別チーム（他スコープ）のデータ ID を引いた応答が、不在の ID を引いた応答と
     * status・error.code・error.message まで一致し、かつ拒否であること（URL のスコープで認可して ID だけで取得する経路の検出）。
     */
    protected void assertOtherScopeIdIsConcealed(String pathTemplate, String paramName, String otherScopeId, Actor actor)
            throws Exception {
        Route present = new Route("idor", "GET", pathTemplate, Map.of(paramName, otherScopeId), java.util.Map.of());
        Route absent = new Route("idor", "GET", pathTemplate, Map.of(paramName, absentIdOf(otherScopeId)), java.util.Map.of());
        Response other = perform(present, actor);
        Response missing = perform(absent, actor);
        assertThat(isRejection(missing)).as("不在 ID の応答は拒否: %s", missing).isTrue();
        assertThat(sameAsOutsider(other, missing)).as("別スコープの ID は不在と同一応答: other=%s missing=%s", other, missing)
                .isTrue();
    }

    private static String absentIdOf(String id) {
        return id.contains("-") ? java.util.UUID.randomUUID().toString() : "999999999";
    }

    protected Response perform(Route route, Actor actor) throws Exception {
        return performAs(route, actor == null ? null : fixture.user(actor));
    }

    /** 指定の利用者 ID（null は未認証）として経路を呼ぶ。 */
    protected Response performAs(Route route, Long userId) throws Exception {
        String path = route.path()
                .replace("{teamId}", String.valueOf(fixture.teamId))
                .replace("{id}", String.valueOf(fixture.teamId))
                .replace("{slug}", fixture.teamSlug)
                .replace("{orgId}", String.valueOf(fixture.parentOrgId));
        for (Map.Entry<String, String> p : route.params().entrySet()) {
            String value = p.getValue().startsWith("@") ? resolveParam(p.getKey(), p.getValue()) : p.getValue();
            path = path.replace("{" + p.getKey() + "}", value);
        }
        MockHttpServletRequestBuilder builder = request(HttpMethod.valueOf(route.method()), path);
        if (userId != null) {
            builder = builder.with(user(String.valueOf(userId)));
        }
        builder = customizeRequest(builder, route);
        MvcResult result = mvc.perform(builder).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        String code = null;
        String message = null;
        if (!body.isBlank() && body.trim().startsWith("{")) {
            JsonNode error = objectMapper.readTree(body).path("error");
            code = error.path("code").isMissingNode() ? null : error.path("code").asText();
            message = error.path("message").isMissingNode() ? null : error.path("message").asText();
        }
        return new Response(result.getResponse().getStatus(), code, message, body);
    }

    private void writeSnapshot() {
        if (snapshot.isEmpty()) {
            return;
        }
        Path out = Paths.get("build", "scope-content-matrix", getClass().getSimpleName() + ".tsv");
        try {
            Files.createDirectories(out.getParent());
            Files.write(out, snapshot, StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
