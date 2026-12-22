package com.mannschaft.app.filesharing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.filesharing.service.SharedFolderQueryService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261217-0206 試練（呼び出し元・実 DB・実 JWT）: 共有ファイルの作成・版の追加・削除が、確定時に契約行のロック後の値で
 * 上限を判定し（AC-23i・AC-24i）、他チームの ID を直打ちしても容量を動かさない（AC-28a・b、AC-44a・b）。
 *
 * <p>登場人物: サッカー部の部長（ADMIN）、サッカー部の副部長役の佐藤さん（サッカー部 ADMIN・野球部には所属しない）、
 * 山田さん（サッカー部 ADMIN・野球部 MEMBER）。野球部の契約・使用量ログが動かないことを、行の数と used・count で確かめる。</p>
 *
 * <p>{@code @MockitoBean} を足さない（共通の構成キー）。共有ファイルの作成・版の追加は R2 を呼ばない。準備は別の取引で
 * コミットし、{@link #cleanUp()} で消す（{@code @Transactional} を付けない）。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261217-0206 共有ファイルの確定時の上限判定と他チームの ID の直打ち（実 JWT・実 DB）")
class SharedFileQuotaCallerIT extends AbstractMySqlIntegrationTest {

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private StorageAclService storageAclService;
    @Autowired private SharedFolderQueryService folderQueryService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;

    private final List<Long> users = new ArrayList<>();
    private final List<Long> teams = new ArrayList<>();
    private final List<Long> folders = new ArrayList<>();
    private final List<Long> plans = new ArrayList<>();
    private final List<Long> subscriptions = new ArrayList<>();
    private final List<String> keys = new ArrayList<>();

    private Long soccer;
    private Long baseball;
    private Long bucho;
    private Long sato;
    private Long yamada;
    private Long soccerFolder;
    private Long baseballFolder;
    private Long soccerSub;
    private Long baseballSub;

    @BeforeEach
    void prepare() {
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            RoleSeedSupport.ensureCanonical(em, "ADMIN");
            soccer = team("0206 サッカー部");
            baseball = team("0206 野球部");
            bucho = user();
            sato = user();
            yamada = user();
            role(bucho, soccer, "ADMIN");
            role(sato, soccer, "ADMIN");
            role(yamada, soccer, "ADMIN");
            role(yamada, baseball, "MEMBER");
            soccerFolder = folder(soccer, bucho);
            baseballFolder = folder(baseball, bucho);
            soccerSub = subscription(soccer, 1_000_000L, 0L);
            baseballSub = subscription(baseball, 1_000_000L, 0L);
        });
    }

    @AfterEach
    void cleanUp() {
        for (Long folderId : folders) {
            jdbc.update("DELETE v FROM shared_file_versions v JOIN shared_files f ON f.id = v.file_id "
                    + "WHERE f.folder_id = ?", folderId);
            jdbc.update("DELETE FROM shared_files WHERE folder_id = ?", folderId);
            jdbc.update("DELETE FROM shared_folders WHERE id = ?", folderId);
        }
        for (String key : keys) {
            jdbc.update("DELETE FROM storage_acls WHERE file_key = ?", key);
        }
        for (Long id : subscriptions) {
            jdbc.update("DELETE FROM storage_usage_logs WHERE subscription_id = ?", id);
            jdbc.update("DELETE FROM storage_subscriptions WHERE id = ?", id);
        }
        for (Long id : plans) {
            jdbc.update("DELETE FROM storage_plans WHERE id = ?", id);
        }
        for (Long id : users) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", id);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", id);
            jdbc.update("DELETE FROM users WHERE id = ?", id);
        }
        for (Long id : teams) {
            jdbc.update("DELETE FROM teams WHERE id = ?", id);
        }
    }

    // ── AC-23i・AC-24i: 確定時の上限判定 ─────────────────────────────────────

    @Test
    @DisplayName("AC-23i 部長の POST /api/v1/files が上限を超えると 409 FILE_SHARING_016。shared_files・版は 0 行、ACL は PENDING、容量は不変")
    void AC23i_ファイル作成の超過は409で何も残らない() throws Exception {
        setLimit(soccerSub, 120L, 100L);
        String key = pending(bucho, StorageAclScope.team(soccer), soccerFolder);

        MvcResult result = http(json(post("/api/v1/files"), createBody(soccerFolder, key, 50L)), bucho);

        assertThat(outcome(result)).isEqualTo("409 FILE_SHARING_016");
        assertThat(count("SELECT COUNT(*) FROM shared_files WHERE folder_id = ?", soccerFolder)).isZero();
        assertThat(count("SELECT COUNT(*) FROM shared_file_versions WHERE file_key = ?", key)).isZero();
        assertThat(aclStatus(key)).isEqualTo("PENDING");
        assertUsage(soccerSub, 100L, 0, 0);
    }

    @Test
    @DisplayName("AC-23i 上限ちょうどなら作成でき、used・count・ログが 1 回だけ進む（対照）")
    void AC23i_上限ちょうどなら作成できる() throws Exception {
        setLimit(soccerSub, 150L, 100L);
        String key = pending(bucho, StorageAclScope.team(soccer), soccerFolder);

        MvcResult result = http(json(post("/api/v1/files"), createBody(soccerFolder, key, 50L)), bucho);

        assertThat(outcome(result)).isEqualTo("201");
        assertThat(count("SELECT COUNT(*) FROM shared_files WHERE folder_id = ?", soccerFolder)).isEqualTo(1);
        assertThat(aclStatus(key)).isEqualTo("CLAIMED");
        assertUsage(soccerSub, 150L, 1, 1);
    }

    @Test
    @DisplayName("AC-24i POST /api/v1/files/{id}/versions が上限を超えると FILE_SHARING_016。版の行は残らず current_version も不変、容量も不変")
    void AC24i_版の追加の超過は409で版もcurrent_versionも変わらない() throws Exception {
        long fileId = existingFile(soccerFolder, bucho, 10L);
        setLimit(soccerSub, 120L, 100L);
        String key = pending(bucho, StorageAclScope.team(soccer), soccerFolder);

        MvcResult result = http(json(post("/api/v1/files/{id}/versions", fileId), versionBody(key, 50L)), bucho);

        assertThat(outcome(result)).isEqualTo("409 FILE_SHARING_016");
        assertThat(count("SELECT COUNT(*) FROM shared_file_versions WHERE file_id = ?", fileId)).isEqualTo(1);
        assertThat(count("SELECT current_version FROM shared_files WHERE id = ?", fileId)).isEqualTo(1);
        assertThat(aclStatus(key)).isEqualTo("PENDING");
        assertUsage(soccerSub, 100L, 0, 0);
    }

    // ── AC-28a・b: 他チームの ID の直打ち ─────────────────────────────────────

    @Test
    @DisplayName("AC-28a 野球部に所属しない佐藤さんが野球部のフォルダ ID で POST /api/v1/files すると、存在しないフォルダと同じ 404 FILE_SHARING_001 で拒否され、野球部の容量は不変")
    void AC28a_他チームのフォルダへの作成は拒否され容量は不変() throws Exception {
        String key = pending(sato, StorageAclScope.team(baseball), baseballFolder);

        MvcResult result = http(json(post("/api/v1/files"), createBody(baseballFolder, key, 50L)), sato);

        // 非所属者には存在しないフォルダと同じ応答にする（存在を明かさない）
        assertThat(outcome(result)).isEqualTo("404 FILE_SHARING_001");
        assertThat(count("SELECT COUNT(*) FROM shared_files WHERE folder_id = ?", baseballFolder)).isZero();
        assertUsage(baseballSub, 0L, 0, 0);
    }

    @Test
    @DisplayName("AC-28b 佐藤さんが野球部の fileId に DELETE /api/v1/files/{id} すると、存在しないファイルと同じ 404 FILE_SHARING_002 で拒否され、ファイルも野球部の used も不変")
    void AC28b_他チームのファイルの削除は拒否され容量は不変() throws Exception {
        long fileId = existingFile(baseballFolder, bucho, 40L);
        setLimit(baseballSub, 1_000_000L, 40L);

        MvcResult result = http(delete("/api/v1/files/{id}", fileId), sato);

        // 非所属者には存在しないファイルと同じ応答にする（存在を明かさない）
        assertThat(outcome(result)).isEqualTo("404 FILE_SHARING_002");
        assertThat(count("SELECT COUNT(*) FROM shared_files WHERE id = ? AND deleted_at IS NULL", fileId)).isEqualTo(1);
        assertUsage(baseballSub, 40L, 0, 0);
    }

    // ── AC-44a・b: 両方に所属する山田さんのスコープ取り違え ───────────────────

    @Test
    @DisplayName("AC-44a 山田さんが野球部のフォルダで発行した pending キーでサッカー部のフォルダに作成すると ACL_NOT_FOUND。両チームの容量は不変")
    void AC44a_野球部で発行したキーでサッカー部に作成すると拒否() throws Exception {
        String key = pending(yamada, StorageAclScope.team(baseball), baseballFolder);

        MvcResult result = http(json(post("/api/v1/files"), createBody(soccerFolder, key, 50L)), yamada);

        assertThat(outcome(result)).isEqualTo("404 STORAGE_005");
        assertThat(count("SELECT COUNT(*) FROM shared_files WHERE folder_id IN (?, ?)", soccerFolder, baseballFolder))
                .isZero();
        assertThat(aclStatus(key)).isEqualTo("PENDING");
        assertUsage(soccerSub, 0L, 0, 0);
        assertUsage(baseballSub, 0L, 0, 0);
    }

    @Test
    @DisplayName("AC-44b 野球部では MEMBER の山田さんが野球部の fileId に版を追加すると権限なしで拒否される（既存の契約どおり 400 FILE_SHARING_015）。版・current_version・容量は不変")
    void AC44b_他チームのファイルへの版の追加は拒否() throws Exception {
        long fileId = existingFile(baseballFolder, bucho, 40L);
        setLimit(baseballSub, 1_000_000L, 40L);
        String key = pending(yamada, StorageAclScope.team(baseball), baseballFolder);

        MvcResult result = http(json(post("/api/v1/files/{id}/versions", fileId), versionBody(key, 50L)), yamada);

        // FILE_SHARING_015（権限なし）は従来から 400 で返す契約。既存のエラー契約は変えない。
        assertThat(outcome(result)).isEqualTo("400 FILE_SHARING_015");
        assertThat(count("SELECT COUNT(*) FROM shared_file_versions WHERE file_id = ?", fileId)).isEqualTo(1);
        assertThat(count("SELECT current_version FROM shared_files WHERE id = ?", fileId)).isEqualTo(1);
        assertUsage(baseballSub, 40L, 0, 0);
        assertUsage(soccerSub, 0L, 0, 0);
    }

    // ── AC-45c: B7 フォルダ削除の SQL 回数（計測） ─────────────────────────

    @Test
    @DisplayName("AC-45c B7 フォルダ削除で N 件のファイルを減算するときの契約・プランへの SELECT を数える（1 件あたりの増分が一定であることを確かめ、値は PR 本文に示す）")
    void AC45c_フォルダ削除の契約とプランへのSELECTを数える() {
        long[] perN = new long[3];
        for (int n = 1; n <= 3; n++) {
            Long folderId = folder(soccer, bucho);
            for (int i = 0; i < n; i++) {
                existingFile(folderId, bucho, 10L);
            }
            setLimit(soccerSub, 1_000_000L, 10L * n);
            jdbc.update("UPDATE storage_subscriptions SET file_count = ? WHERE id = ?", n, soccerSub);
            List<String> sqls;
            try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
                folderQueryService.deleteFolder(folderId, bucho);
                sqls = capture.capturedSqls();
            }
            perN[n - 1] = sqls.stream().map(sql -> sql.toLowerCase(java.util.Locale.ROOT))
                    .filter(sql -> sql.stripLeading().startsWith("select")
                            && (sql.contains(" storage_subscriptions ") || sql.contains(" storage_plans ")))
                    .count();
            assertUsage(soccerSub, 0L, 0, n);
            jdbc.update("DELETE FROM storage_usage_logs WHERE subscription_id = ?", soccerSub);
            jdbc.update("UPDATE storage_subscriptions SET file_count = 0 WHERE id = ?", soccerSub);
        }
        System.out.printf("CMP-261217-0206 AC-45c B7 契約・プランへの SELECT: N=1 → %d, N=2 → %d, N=3 → %d%n",
                perN[0], perN[1], perN[2]);
        assertThat(perN[0]).as("計測できている").isPositive();
        assertThat(perN[2] - perN[1]).as("1 件あたりの増分が一定").isEqualTo(perN[1] - perN[0]);
    }

    // ── 準備 ──────────────────────────────────────────────────────────────

    private Long team(String name) {
        Long id = insert("INSERT INTO teams (name, visibility, supporter_enabled, version, member_count, slug, created_at, "
                + "updated_at) VALUES ('" + name + "', 'PUBLIC', 1, 0, 0, 'q0206c-" + Long.toString(System.nanoTime(), 36) + "', NOW(), NOW())");
        teams.add(id);
        return id;
    }

    private Long user() {
        Long id = 9_261_217_300_000L + ThreadLocalRandom.current().nextLong(100_000_000L);
        MembershipTestHelper.insertActiveUser(em, id);
        users.add(id);
        return id;
    }

    private void role(Long userId, Long teamId, String role) {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        if (!"MEMBER".equals(role)) {
            // 所属ロール（MEMBER）は memberships だけで表す。管理ロールは user_roles に張る
            MembershipTestHelper.insertUserRole(em, userId, role, teamId, null);
        }
    }

    private Long folder(Long teamId, Long createdBy) {
        Long id = insert("INSERT INTO shared_folders (scope_type, team_id, name, created_by, download_disabled, version, created_at, "
                + "updated_at) VALUES ('TEAM', " + teamId + ", '0206 フォルダ " + UUID.randomUUID() + "', " + createdBy
                + ", 0, 0, NOW(), NOW())");
        folders.add(id);
        return id;
    }

    private Long subscription(Long teamId, long includedBytes, long used) {
        Long planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('0206 試練', 'TEAM', "
                + includedBytes + ", NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        plans.add(planId);
        Long id = insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, "
                + "created_at, updated_at) VALUES ('TEAM', " + teamId + ", " + planId + ", " + used + ", 0, NOW(), NOW())");
        subscriptions.add(id);
        return id;
    }

    /** 契約の基本容量と使用量を置き直す（超過課金なし）。 */
    private void setLimit(Long subscriptionId, long includedBytes, long used) {
        jdbc.update("UPDATE storage_plans p JOIN storage_subscriptions s ON s.plan_id = p.id SET p.included_bytes = ? "
                + "WHERE s.id = ?", includedBytes, subscriptionId);
        jdbc.update("UPDATE storage_subscriptions SET used_bytes = ? WHERE id = ?", used, subscriptionId);
    }

    /** 既存のファイル（版 1）を直接置く。容量には計上しない（呼び出し側で used を置く）。 */
    private long existingFile(Long folderId, Long createdBy, long size) {
        String key = "files/TEAM/0206/" + UUID.randomUUID() + ".txt";
        long fileId = insert("INSERT INTO shared_files (folder_id, name, file_key, file_size, content_type, created_by, "
                + "current_version, download_disabled, version, created_at, updated_at) VALUES (" + folderId
                + ", '0206 既存.txt', '" + key + "', " + size + ", 'text/plain', " + createdBy + ", 1, 0, 0, NOW(), NOW())");
        long versionId = insert("INSERT INTO shared_file_versions (file_id, version_number, file_key, file_size, "
                + "content_type, uploaded_by, created_at) VALUES (" + fileId + ", 1, '" + key + "', " + size
                + ", 'text/plain', " + createdBy + ", NOW())");
        claimed(key, createdBy, folderId, versionId);
        return fileId;
    }

    private String pending(Long ownerId, StorageAclScope scope, Long folderId) {
        String key = "files/TEAM/0206/" + UUID.randomUUID() + ".txt";
        keys.add(key);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> storageAclService.registerPending(key,
                ownerId, scope, "text/plain", Duration.ofMinutes(15),
                new StorageAclContentReference("SHARED_FOLDER", folderId.toString())));
        return key;
    }

    /** 既存の版の ACL を本番と同じく CLAIMED にする（削除時の releaseClaimed が通るように）。 */
    private void claimed(String key, Long ownerId, Long folderId, long versionId) {
        keys.add(key);
        Long teamId = jdbc.queryForObject("SELECT team_id FROM shared_folders WHERE id = ?", Long.class, folderId);
        StorageAclScope scope = StorageAclScope.team(teamId);
        StorageAclContentReference parent = new StorageAclContentReference("SHARED_FOLDER", folderId.toString());
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            storageAclService.registerPending(key, ownerId, scope, "text/plain", Duration.ofMinutes(15), parent);
            storageAclService.claimPending(key, ownerId, scope, parent,
                    new StorageAclAttachmentBinding("SHARED_FILE_VERSION", Long.toString(versionId)));
        });
    }

    private Long insert(String sql) {
        KeyHolder holder = new GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS), holder);
        return holder.getKey().longValue();
    }

    // ── HTTP と読み取り ──────────────────────────────────────────────────

    private static Map<String, Object> createBody(Long folderId, String key, long size) {
        Map<String, Object> body = new HashMap<>();
        body.put("folderId", folderId);
        body.put("name", "0206 議事録 " + UUID.randomUUID() + ".txt");
        body.put("fileKey", key);
        body.put("fileSize", size);
        body.put("contentType", "text/plain");
        return body;
    }

    private static Map<String, Object> versionBody(String key, long size) {
        return Map.of("fileKey", key, "fileSize", size, "contentType", "text/plain");
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
    }

    private MvcResult http(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("MEMBER")));
        return mvc.perform(request).andReturn();
    }

    private String outcome(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        if (status < 400) {
            return String.valueOf(status);
        }
        String body = result.getResponse().getContentAsString();
        String code = body.isBlank() ? null : mapper.readTree(body).path("error").path("code").asText(null);
        return code == null ? String.valueOf(status) : status + " " + code;
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String aclStatus(String key) {
        return jdbc.queryForObject("SELECT status FROM storage_acls WHERE file_key = ?", String.class, key);
    }

    private void assertUsage(Long subscriptionId, long used, int fileCount, int logs) {
        Map<String, Object> row = jdbc.queryForMap(
                "SELECT used_bytes, file_count FROM storage_subscriptions WHERE id = ?", subscriptionId);
        assertThat(((Number) row.get("used_bytes")).longValue()).as("used_bytes").isEqualTo(used);
        assertThat(((Number) row.get("file_count")).intValue()).as("file_count").isEqualTo(fileCount);
        assertThat(count("SELECT COUNT(*) FROM storage_usage_logs WHERE subscription_id = ?", subscriptionId))
                .as("使用量ログ").isEqualTo(logs);
    }
}
