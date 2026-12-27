package com.mannschaft.app.supporter;

import com.mannschaft.app.common.token.SecretTokenVault;
import org.springframework.beans.factory.annotation.Autowired;

import com.mannschaft.app.support.test.LockDataPageResidency;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.scopecontent.AbstractSupporterScopeIT;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Actor;
import com.mannschaft.app.support.test.scopecontent.SupporterScopeFixture.Scope;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261010-1128 の結合試験の共通部品（実 MySQL・MockMvc。{@link AbstractSupporterScopeIT} の構成をそのまま継承する）。
 *
 * <p>限定公開（申請可の段）3 種 = チーム {@code GUESTS_AND_ABOVE}・{@code SUPPORTERS_AND_ABOVE}、組織 {@code PRIVATE}
 * （陣立て書 §2.0）。入口 API は {@code GET /api/v1/{teams|organizations}/{slug}/supporter-entry}（§2.1-1）。</p>
 *
 * <p>試験で作ったブロック・招待の claim・記事は {@link #deleteRestrictedSupporterRows()} で消す（基底の後始末より先に走る）。</p>
 */
abstract class RestrictedSupporterItSupport extends AbstractSupporterScopeIT {

    /** どのスコープにも無い slug（不在の基準）。 */
    static final String NO_SUCH_SLUG = "c28-no-such-scope";

    /** 限定公開（申請可の段）の 1 組。 */
    record Restricted(Scope scope, String visibility) {
        @Override
        public String toString() {
            return scope + " " + visibility;
        }
    }

    /** 限定公開 3 種。 */
    static Stream<Restricted> restricted() {
        return Stream.of(new Restricted(Scope.TEAM, "GUESTS_AND_ABOVE"),
                new Restricted(Scope.TEAM, "SUPPORTERS_AND_ABOVE"),
                new Restricted(Scope.ORGANIZATION, "PRIVATE"));
    }

    /** 限定公開 3 種 ＋ 比較用 PUBLIC（両スコープ）。 */
    static Stream<Restricted> restrictedAndPublic() {
        return Stream.concat(restricted(), Stream.of(new Restricted(Scope.TEAM, "PUBLIC"),
                new Restricted(Scope.ORGANIZATION, "PUBLIC")));
    }

    /** 両スコープの代表の限定公開（チーム SUPPORTERS_AND_ABOVE・組織 PRIVATE）。 */
    static Stream<Restricted> restrictedPerScope() {
        return Stream.of(new Restricted(Scope.TEAM, "SUPPORTERS_AND_ABOVE"),
                new Restricted(Scope.ORGANIZATION, "PRIVATE"));
    }

    /**
     * {@code users} の統計を実際の行数にそろえる（CMP-261225-1104）。
     *
     * <p>一括承認は申請者の行を {@code WHERE id IN (...) ORDER BY id FOR UPDATE} で取る。表の作り直しの直後は統計が実際の行数に
     * 追いつかず、4 行以下と見積もられると MySQL は範囲検索ではなく主キーの全走査を選ぶ（{@code FORCE INDEX} でも変わらない）。
     * そのときブロック側が握る ADMIN の行で先に待つため、対象者の行の待ちを見る {@link #awaitUsersRowLockWait} が成立しない。
     * fixture の利用者は 5 人以上いるので、作った後に統計を取り直せば範囲検索に決まる。</p>
     */
    @BeforeEach
    void refreshUsersStatistics() {
        jdbc.queryForList("ANALYZE TABLE users");
    }

    @AfterEach
    void deleteRestrictedSupporterRows() {
        List<Long> teams = List.of(fixture.teamId, fixture.otherTeamId);
        List<Long> orgs = List.of(fixture.orgId, fixture.otherOrgId);
        jdbc.update("DELETE FROM team_blocks WHERE team_id IN (?, ?)", teams.get(0), teams.get(1));
        jdbc.update("DELETE FROM organization_blocks WHERE organization_id IN (?, ?)", orgs.get(0), orgs.get(1));
        jdbc.update("DELETE c FROM invite_token_claims c JOIN invite_tokens t ON t.id = c.token_id "
                + "WHERE t.team_id IN (?, ?) OR t.organization_id IN (?, ?)", teams.get(0), teams.get(1), orgs.get(0),
                orgs.get(1));
        jdbc.update("DELETE FROM blog_posts WHERE team_id IN (?, ?) OR organization_id IN (?, ?)", teams.get(0),
                teams.get(1), orgs.get(0), orgs.get(1));
    }

    // ───────── 前提を作る ─────────

    /** 公開範囲を置き、受け入れを ON にする（直接書き換え。アプリの更新経路は別の試練が見る）。 */
    protected void restrict(Restricted target) {
        setColumn(target.scope(), "visibility", target.visibility());
        setColumn(target.scope(), "supporter_enabled", true);
    }

    protected void insertBlock(Scope scope, Long userId) {
        if (scope == Scope.TEAM) {
            jdbc.update("INSERT INTO team_blocks (team_id, user_id, blocked_by, created_at) VALUES (?, ?, ?, NOW())",
                    fixture.teamId, userId, fixture.user(scope, Actor.ADMIN));
        } else {
            jdbc.update("INSERT INTO organization_blocks (organization_id, user_id, blocked_by, created_at) "
                    + "VALUES (?, ?, ?, NOW())", fixture.orgId, userId, fixture.user(scope, Actor.ADMIN));
        }
    }

    protected Long roleId(String name) {
        RoleSeedSupport.ensureCanonical(jdbc, name);
        return jdbc.queryForObject("SELECT id FROM roles WHERE name = ?", Long.class, name);
    }

    // ───────── HTTP ─────────

    protected String base(Scope scope) {
        return "/api/v1/" + scope.path() + "/" + fixture.slug(scope);
    }

    protected MockHttpServletRequestBuilder entry(Scope scope, String slug) {
        return get("/api/v1/{path}/{slug}/supporter-entry", scope.path(), slug);
    }

    protected Resp entryAs(Scope scope, String slug, Long userId) throws Exception {
        return performAs(entry(scope, slug), userId);
    }

    protected Resp followAs(Scope scope, Long userId) throws Exception {
        return performAs(post(base(scope) + "/follow"), userId);
    }

    protected Resp unfollowAs(Scope scope, Long userId) throws Exception {
        return performAs(delete(base(scope) + "/follow"), userId);
    }

    protected Resp followStatusAs(Scope scope, Long userId) throws Exception {
        return performAs(get(base(scope) + "/follow/status"), userId);
    }

    protected Resp detailAs(Scope scope, Long userId) throws Exception {
        return performAs(get(base(scope)), userId);
    }

    protected Resp approve(Scope scope, Long applicationId) throws Exception {
        return perform(post(base(scope) + "/supporter-applications/{id}/approve", applicationId), scope, Actor.ADMIN);
    }

    protected Resp reject(Scope scope, Long applicationId) throws Exception {
        return perform(post(base(scope) + "/supporter-applications/{id}/reject", applicationId), scope, Actor.ADMIN);
    }

    protected MockHttpServletRequestBuilder bulkApproveRequest(Scope scope, List<Long> applicationIds) throws Exception {
        java.util.Map<String, Object> body = new java.util.HashMap<>();
        body.put("applicationIds", applicationIds);
        return post(base(scope) + "/supporter-applications/bulk-approve").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(body));
    }

    protected Resp bulkApprove(Scope scope, List<Long> applicationIds) throws Exception {
        return perform(bulkApproveRequest(scope, applicationIds), scope, Actor.ADMIN);
    }

    protected Resp block(Scope scope, Long target) throws Exception {
        return perform(post(base(scope) + "/blocks").contentType(MediaType.APPLICATION_JSON)
                .content(objectMapper.writeValueAsString(Map.of("userId", target))), scope, Actor.ADMIN);
    }

    /** 共有招待を ADMIN が発行し、トークンを返す。 */
    protected String issueInvite(Scope scope, String roleName) throws Exception {
        Long roleId = roleId(roleName);
        Resp issued = perform(post(base(scope) + "/invite-tokens").contentType(MediaType.APPLICATION_JSON)
                .content("{\"roleId\":" + roleId + ",\"expiresIn\":\"7d\",\"maxUses\":null}"), scope, Actor.ADMIN);
        assertThat(issued.status()).as("招待の発行 %s", issued).isEqualTo(201);
        return issued.data().path("token").asText();
    }

    protected Resp joinInvite(String token, Long userId) throws Exception {
        return performAs(post("/api/v1/invite/{token}/join", token), userId);
    }

    protected Resp previewInvite(String token, Long userId) throws Exception {
        return performAs(get("/api/v1/invite/{token}", token), userId);
    }

    @Autowired private SecretTokenVault secretTokenVault;

    /** 招待トークンの行（平文から hash を引いて探す）の列を更新する。 */
    protected void updateInvite(String token, String assignments, Object... args) {
        Object[] all = java.util.Arrays.copyOf(args, args.length + 1);
        all[args.length] = secretTokenVault.hash(token);
        jdbc.update("UPDATE invite_tokens SET " + assignments + " WHERE token_hash = ?", all);
    }

    /** 招待トークンの使用回数。 */
    protected Long inviteUsedCount(String token) {
        return jdbc.queryForObject("SELECT used_count FROM invite_tokens WHERE token_hash = ?", Long.class,
                secretTokenVault.hash(token));
    }

    // ───────── DB の観測 ─────────

    protected Long applicationIdOf(Scope scope, Long userId) {
        return jdbc.queryForObject("SELECT id FROM supporter_applications WHERE scope_type = ? AND scope_id = ? "
                + "AND user_id = ?", Long.class, scope.name(), fixture.scopeId(scope), userId);
    }

    protected String applicationStatus(Long applicationId) {
        List<String> rows = jdbc.queryForList("SELECT status FROM supporter_applications WHERE id = ?", String.class,
                applicationId);
        return rows.isEmpty() ? null : rows.get(0);
    }

    protected long activeSupporterMemberships(Scope scope, Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE scope_type = ? AND scope_id = ? "
                + "AND user_id = ? AND role_kind = 'SUPPORTER' AND left_at IS NULL", Long.class, scope.name(),
                fixture.scopeId(scope), userId);
    }

    protected List<String> activeRoleKinds(Scope scope, Long userId) {
        return jdbc.queryForList("SELECT role_kind FROM memberships WHERE scope_type = ? AND scope_id = ? "
                + "AND user_id = ? AND left_at IS NULL", String.class, scope.name(), fixture.scopeId(scope), userId);
    }

    protected List<String> userRoleNames(Scope scope, Long userId) {
        String column = scope == Scope.TEAM ? "team_id" : "organization_id";
        return jdbc.queryForList("SELECT r.name FROM user_roles ur JOIN roles r ON r.id = ur.role_id "
                + "WHERE ur.user_id = ? AND ur." + column + " = ?", String.class, userId, fixture.scopeId(scope));
    }

    protected long allMemberships(Scope scope, Long userId) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM memberships WHERE scope_type = ? AND scope_id = ? "
                + "AND user_id = ?", Long.class, scope.name(), fixture.scopeId(scope), userId);
    }

    /** 応答の要点（status・error.code・error.message）。存在秘匿の一致比較に使う。 */
    protected static String shape(Resp resp) {
        String message = resp.json() == null ? null : resp.json().path("error").path("message").asText(null);
        return resp.status() + " " + resp.code() + " " + message;
    }

    // ───────── 並行の観測（performance_schema。LOCK_DATA で絞る直前に LockDataPageResidency.touch を呼ぶ） ─────────

    /** 利用者の users 行のロックを待つ取引が 1 本以上になるまで待つ（相手が先に終わったら失敗）。 */
    protected void awaitUsersRowLockWait(Long userId, Future<?> contender) throws Exception {
        String sql = "SELECT COUNT(DISTINCT w.REQUESTING_ENGINE_TRANSACTION_ID) FROM performance_schema.data_lock_waits w "
                + "JOIN performance_schema.data_locks l "
                + "ON l.ENGINE = w.ENGINE AND l.ENGINE_LOCK_ID = w.REQUESTING_ENGINE_LOCK_ID "
                + "WHERE l.OBJECT_SCHEMA = DATABASE() AND l.LOCK_TYPE = 'RECORD' AND l.OBJECT_NAME = 'users' "
                + "AND (l.LOCK_DATA = ? OR l.LOCK_DATA LIKE CONCAT('%, ', ?))";
        String id = String.valueOf(userId);
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement statement = root.prepareStatement(sql)) {
            statement.setString(1, id);
            statement.setString(2, id);
            await("users の行のロック待ちに入る")
                    .atMost(Duration.ofSeconds(30))
                    .pollInterval(Duration.ofMillis(20))
                    .failFast("ロック待ちに入る前に処理が終わった（users 行のロックで直列化されていない）", contender::isDone)
                    .until(() -> {
                        LockDataPageResidency.touch(root, "users", userId);
                        try (ResultSet rs = statement.executeQuery()) {
                            return rs.next() && rs.getInt(1) >= 1;
                        }
                    });
        }
    }

    /** 指定の表・主キーの行に、与えられた（GRANTED の）行ロックがいくつあるか。 */
    protected long grantedRowLocks(String table, Long id) throws Exception {
        String sql = "SELECT COUNT(*) FROM performance_schema.data_locks WHERE OBJECT_SCHEMA = DATABASE() "
                + "AND OBJECT_NAME = ? AND LOCK_TYPE = 'RECORD' AND LOCK_STATUS = 'GRANTED' "
                + "AND (LOCK_DATA = ? OR LOCK_DATA LIKE CONCAT('%, ', ?))";
        try (Connection root = DriverManager.getConnection(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword());
             PreparedStatement statement = root.prepareStatement(sql)) {
            statement.setString(1, table);
            statement.setString(2, String.valueOf(id));
            statement.setString(3, String.valueOf(id));
            LockDataPageResidency.touch(root, table, id);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next() ? rs.getLong(1) : 0L;
            }
        }
    }
}
