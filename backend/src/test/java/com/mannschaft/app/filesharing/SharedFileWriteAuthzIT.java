package com.mannschaft.app.filesharing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261222-1336 試練（実 DB・実 JWT）: 共有ファイルの書き込み（アップロード URL 発行・作成・版の追加・名前変更・移動・削除）を、
 * スコープでロールを持たない利用者・サポーター・ゲスト・他人の個人フォルダの利用者が行えないこと。
 *
 * <p>発見の経緯: CMP-261217-0206 の試練 AC-28a/b で、野球部に所属しない利用者が野球部のフォルダへ作成でき（201）、
 * 野球部のファイルを消せた（204）。{@code checkManageFilesPermission} が実効ロールが MEMBER のときだけ
 * MANAGE_FILES を確かめ、ロールが無い・SUPPORTER・GUEST を素通しさせ、PERSONAL は無条件に通していた。</p>
 *
 * <p>応答の契約（docs/security/01_authorization_baseline.md §3.3.2・03_role_authority_model.md §3.6）:</p>
 * <ul>
 *   <li>そのスコープの中身を見られない者（非所属者・他チームの部長・チームロールの無い SYSTEM_ADMIN・在籍の無いゲスト・
 *       他人の個人フォルダ）: 不在 ID と完全に同一の応答。フォルダ ID 起点は 404 {@code FILE_SHARING_001}、
 *       ファイル ID 起点は 404 {@code FILE_SHARING_002}（閲覧 {@code GET /api/v1/files/{id}} の秘匿と同じ）。</li>
 *   <li>中身を見られるが書く権限の無い者（MANAGE_FILES の無い MEMBER・SUPPORTER）: 既存の {@code FILE_SHARING_015}
 *       （HTTP 400。CMP-261217-0206 の AC-44b で確認した既存の契約のまま）。</li>
 *   <li>ADMIN・DEPUTY_ADMIN・MANAGE_FILES を持つ MEMBER・個人フォルダの所有者は従来どおり書ける。</li>
 * </ul>
 *
 * <p>拒否のたびに shared_files・版・使用量（used_bytes・file_count・使用量ログ）が変わらないことを確かめる。
 * {@code @MockitoBean} を足さない。準備は別の取引でコミットし、{@link #cleanUp()} で消す。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261222-1336 共有ファイルの書き込みの認可（非所属者・ロールなし・他チーム・他組織・個人フォルダ）")
class SharedFileWriteAuthzIT extends AbstractMySqlIntegrationTest {

    private static final String FOLDER_NOT_FOUND = "404 FILE_SHARING_001";
    private static final String FILE_NOT_FOUND = "404 FILE_SHARING_002";
    private static final String NO_PERMISSION = "400 FILE_SHARING_015";
    private static final long FILE_SIZE = 40L;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private StorageAclService storageAclService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;

    private final List<Long> users = new ArrayList<>();
    private final List<Long> teams = new ArrayList<>();
    private final List<Long> organizations = new ArrayList<>();
    private final List<Long> folders = new ArrayList<>();
    private final List<Long> plans = new ArrayList<>();
    private final List<Long> subscriptions = new ArrayList<>();
    private final List<Long> permissionGroups = new ArrayList<>();
    private final List<String> keys = new ArrayList<>();

    private Long soccer;
    private Long baseball;
    private Long org;

    /** サッカー部の部長（ADMIN）。 */
    private Long bucho;
    /** サッカー部の副部長（DEPUTY_ADMIN。権限グループなし）。 */
    private Long fukubucho;
    /** サッカー部の部員（MEMBER）で MANAGE_FILES を持たない。個人フォルダの所有者も兼ねる。 */
    private Long buinNoPerm;
    /** サッカー部の部員（MEMBER）で、MEMBER 向け権限グループから MANAGE_FILES を受けている。 */
    private Long buinWithPerm;
    /** サッカー部のサポーター。 */
    private Long supporter;
    /** サッカー部のゲスト（user_roles の GUEST のみ。在籍なし）。 */
    private Long guest;
    /** どのチームにも所属しない佐藤さん。 */
    private Long sato;
    /** 野球部の部長（ADMIN）。サッカー部には所属しない。 */
    private Long yakyuBucho;
    /** チームロールを持たない SYSTEM_ADMIN。 */
    private Long sysadmin;
    /** 組織の ADMIN。 */
    private Long orgAdmin;
    /** 組織の MEMBER（MANAGE_FILES なし）。 */
    private Long orgMember;

    private Long soccerFolder;
    private Long soccerFolder2;
    private Long baseballFolder;
    private Long personalFolder;
    private Long orgFolder;

    private Long soccerSub;
    private Long baseballSub;
    private Long personalSub;
    private Long orgSub;

    @BeforeEach
    void prepare() {
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            for (String role : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
                RoleSeedSupport.ensureCanonical(em, role);
            }
            soccer = team("1336 サッカー部");
            baseball = team("1336 野球部");
            org = organization("1336 地域クラブ");

            bucho = user();
            fukubucho = user();
            buinNoPerm = user();
            buinWithPerm = user();
            supporter = user();
            guest = user();
            sato = user();
            yakyuBucho = user();
            sysadmin = user();
            orgAdmin = user();
            orgMember = user();

            teamRole(bucho, soccer, "ADMIN");
            teamRole(fukubucho, soccer, "DEPUTY_ADMIN");
            teamRole(buinNoPerm, soccer, "MEMBER");
            teamRole(buinWithPerm, soccer, "MEMBER");
            grantMemberManageFiles(buinWithPerm, soccer);
            MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, soccer, RoleKind.SUPPORTER);
            MembershipTestHelper.insertUserRole(em, guest, "GUEST", soccer, null);
            teamRole(yakyuBucho, baseball, "ADMIN");
            MembershipTestHelper.insertUserRole(em, sysadmin, "SYSTEM_ADMIN", null, null);
            MembershipTestHelper.insertMembership(em, orgAdmin, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, orgAdmin, "ADMIN", null, org);
            MembershipTestHelper.insertMembership(em, orgMember, ScopeType.ORGANIZATION, org, RoleKind.MEMBER);

            soccerFolder = folder("TEAM", "team_id", soccer, bucho);
            soccerFolder2 = folder("TEAM", "team_id", soccer, bucho);
            baseballFolder = folder("TEAM", "team_id", baseball, yakyuBucho);
            personalFolder = folder("PERSONAL", "user_id", buinNoPerm, buinNoPerm);
            orgFolder = folder("ORGANIZATION", "organization_id", org, orgAdmin);

            soccerSub = subscription("TEAM", soccer);
            baseballSub = subscription("TEAM", baseball);
            personalSub = subscription("PERSONAL", buinNoPerm);
            orgSub = subscription("ORGANIZATION", org);
        });
    }

    @AfterEach
    void cleanUp() {
        for (Long folderId : folders) {
            jdbc.update("DELETE v FROM shared_file_versions v JOIN shared_files f ON f.id = v.file_id "
                    + "WHERE f.folder_id = ?", folderId);
            jdbc.update("DELETE FROM shared_files WHERE folder_id = ?", folderId);
            jdbc.update("DELETE FROM shared_folders WHERE id = ?", folderId);
            // 発行に成功してしまった場合の pending も消す（赤のときの残骸を残さない）
            jdbc.update("DELETE FROM storage_acls WHERE parent_content_reference_type = 'SHARED_FOLDER' "
                    + "AND parent_content_reference_key = ?", folderId.toString());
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
        for (Long id : permissionGroups) {
            jdbc.update("DELETE FROM user_permission_groups WHERE group_id = ?", id);
            jdbc.update("DELETE FROM permission_group_permissions WHERE group_id = ?", id);
            jdbc.update("DELETE FROM permission_groups WHERE id = ?", id);
        }
        for (Long id : users) {
            jdbc.update("DELETE FROM user_roles WHERE user_id = ?", id);
            jdbc.update("DELETE FROM memberships WHERE user_id = ?", id);
            jdbc.update("DELETE FROM users WHERE id = ?", id);
        }
        for (Long id : teams) {
            jdbc.update("DELETE FROM teams WHERE id = ?", id);
        }
        for (Long id : organizations) {
            jdbc.update("DELETE FROM organizations WHERE id = ?", id);
        }
    }

    /** サッカー部の中身を見られない者（応答は不在 ID と同一）。 */
    private Map<String, Long> concealedFromSoccer() {
        Map<String, Long> personas = new LinkedHashMap<>();
        personas.put("どこにも所属しない佐藤さん", sato);
        personas.put("野球部の部長", yakyuBucho);
        personas.put("チームロールの無い SYSTEM_ADMIN", sysadmin);
        personas.put("在籍の無いゲスト", guest);
        return personas;
    }

    /** サッカー部の中身を見られるが、書く権限の無い者（既存の FILE_SHARING_015）。 */
    private Map<String, Long> forbiddenInSoccer() {
        Map<String, Long> personas = new LinkedHashMap<>();
        personas.put("MANAGE_FILES の無い部員", buinNoPerm);
        personas.put("サポーター", supporter);
        return personas;
    }

    private Map<String, Long> allowedInSoccer() {
        Map<String, Long> personas = new LinkedHashMap<>();
        personas.put("部長（ADMIN）", bucho);
        personas.put("副部長（DEPUTY_ADMIN）", fukubucho);
        personas.put("MANAGE_FILES を持つ部員", buinWithPerm);
        return personas;
    }

    // ── チーム（サッカー部） ──────────────────────────────────────────────

    @Nested
    @DisplayName("チームのフォルダ（サッカー部）")
    class TeamScope {

        @Test
        @DisplayName("アップロード URL の発行: 中身を見られない者は不在フォルダと同一の 404 FILE_SHARING_001、見られるが権限の無い者は 400 FILE_SHARING_015")
        void presignUpload() throws Exception {
            String absent = fingerprint(http(json(post("/api/v1/files/presign-upload"), presignBody(absentId())), bucho));
            assertThat(absent).startsWith(FOLDER_NOT_FOUND);
            SoftAssertions soft = new SoftAssertions();
            concealedFromSoccer().forEach((name, actor) -> {
                String got = fingerprintQuietly(json(post("/api/v1/files/presign-upload"), presignBody(soccerFolder)), actor);
                soft.assertThat(got).as(name).isEqualTo(absent);
            });
            forbiddenInSoccer().forEach((name, actor) -> soft.assertThat(outcomeQuietly(
                    json(post("/api/v1/files/presign-upload"), presignBody(soccerFolder)), actor))
                    .as(name).isEqualTo(NO_PERMISSION));
            soft.assertThat(count("SELECT COUNT(*) FROM storage_acls WHERE parent_content_reference_key = ? "
                    + "AND parent_content_reference_type = 'SHARED_FOLDER'", soccerFolder.toString()))
                    .as("ACL の pending は作られない").isZero();
            soft.assertAll();
        }

        @Test
        @DisplayName("ファイルの作成: 拒否は応答の契約どおりで、shared_files・版・使用量は変わらない。部長・副部長・MANAGE_FILES を持つ部員は 201")
        void createFile() throws Exception {
            String absentKey = pending(bucho, StorageAclScope.team(soccer), soccerFolder);
            String absent = fingerprint(http(json(post("/api/v1/files"), createBody(absentId(), absentKey)), bucho));
            assertThat(absent).startsWith(FOLDER_NOT_FOUND);

            SoftAssertions soft = new SoftAssertions();
            concealedFromSoccer().forEach((name, actor) -> {
                String key = pending(actor, StorageAclScope.team(soccer), soccerFolder);
                soft.assertThat(fingerprintQuietly(json(post("/api/v1/files"), createBody(soccerFolder, key)), actor))
                        .as(name).isEqualTo(absent);
                soft.assertThat(aclStatus(key)).as(name + " の ACL").isEqualTo("PENDING");
            });
            forbiddenInSoccer().forEach((name, actor) -> {
                String key = pending(actor, StorageAclScope.team(soccer), soccerFolder);
                soft.assertThat(outcomeQuietly(json(post("/api/v1/files"), createBody(soccerFolder, key)), actor))
                        .as(name).isEqualTo(NO_PERMISSION);
                soft.assertThat(aclStatus(key)).as(name + " の ACL").isEqualTo("PENDING");
            });
            soft.assertThat(count("SELECT COUNT(*) FROM shared_files WHERE folder_id = ?", soccerFolder))
                    .as("拒否ではファイルが作られない").isZero();
            soft.assertAll();
            assertUsage(soccerSub, 0L, 0, 0);

            int created = 0;
            for (Map.Entry<String, Long> e : allowedInSoccer().entrySet()) {
                String key = pending(e.getValue(), StorageAclScope.team(soccer), soccerFolder);
                assertThat(outcome(http(json(post("/api/v1/files"), createBody(soccerFolder, key)), e.getValue())))
                        .as(e.getKey()).isEqualTo("201");
                created++;
            }
            assertThat(count("SELECT COUNT(*) FROM shared_files WHERE folder_id = ?", soccerFolder)).isEqualTo(created);
            assertUsage(soccerSub, FILE_SIZE * created, created, created);
        }

        @Test
        @DisplayName("版の追加: 拒否は不在ファイルと同一の 404 FILE_SHARING_002 か 400 FILE_SHARING_015 で、版・current_version・使用量は変わらない")
        void createVersion() throws Exception {
            long fileId = existingFile(soccerFolder, bucho, StorageAclScope.team(soccer));
            setUsed(soccerSub, FILE_SIZE);
            String absentKey = pending(bucho, StorageAclScope.team(soccer), soccerFolder);
            String absent = fingerprint(http(json(post("/api/v1/files/{id}/versions", absentId()),
                    versionBody(absentKey)), bucho));
            assertThat(absent).startsWith(FILE_NOT_FOUND);

            SoftAssertions soft = new SoftAssertions();
            concealedFromSoccer().forEach((name, actor) -> {
                String key = pending(actor, StorageAclScope.team(soccer), soccerFolder);
                soft.assertThat(fingerprintQuietly(json(post("/api/v1/files/{id}/versions", fileId), versionBody(key)),
                        actor)).as(name).isEqualTo(absent);
            });
            forbiddenInSoccer().forEach((name, actor) -> {
                String key = pending(actor, StorageAclScope.team(soccer), soccerFolder);
                soft.assertThat(outcomeQuietly(json(post("/api/v1/files/{id}/versions", fileId), versionBody(key)), actor))
                        .as(name).isEqualTo(NO_PERMISSION);
            });
            soft.assertThat(count("SELECT COUNT(*) FROM shared_file_versions WHERE file_id = ?", fileId))
                    .as("版は増えない").isEqualTo(1);
            soft.assertThat(count("SELECT current_version FROM shared_files WHERE id = ?", fileId))
                    .as("current_version").isEqualTo(1);
            soft.assertAll();
            assertUsage(soccerSub, FILE_SIZE, 0, 0);

            String key = pending(buinWithPerm, StorageAclScope.team(soccer), soccerFolder);
            assertThat(outcome(http(json(post("/api/v1/files/{id}/versions", fileId), versionBody(key)), buinWithPerm)))
                    .as("MANAGE_FILES を持つ部員").isEqualTo("201");
            assertThat(count("SELECT current_version FROM shared_files WHERE id = ?", fileId)).isEqualTo(2);
        }

        @Test
        @DisplayName("名前変更: 拒否は 404 FILE_SHARING_002（不在と同一）か 400 FILE_SHARING_015 で、名前は変わらない。副部長は 200")
        void rename() throws Exception {
            long fileId = existingFile(soccerFolder, bucho, StorageAclScope.team(soccer));
            String before = name(fileId);
            String absent = fingerprint(http(json(patch("/api/v1/files/{id}", absentId()), Map.of("name", "乗っ取り.txt")),
                    bucho));
            assertThat(absent).startsWith(FILE_NOT_FOUND);

            SoftAssertions soft = new SoftAssertions();
            concealedFromSoccer().forEach((name, actor) -> soft.assertThat(fingerprintQuietly(
                    json(patch("/api/v1/files/{id}", fileId), Map.of("name", "乗っ取り.txt")), actor))
                    .as(name).isEqualTo(absent));
            forbiddenInSoccer().forEach((name, actor) -> soft.assertThat(outcomeQuietly(
                    json(patch("/api/v1/files/{id}", fileId), Map.of("name", "乗っ取り.txt")), actor))
                    .as(name).isEqualTo(NO_PERMISSION));
            soft.assertThat(name(fileId)).as("名前は変わらない").isEqualTo(before);
            soft.assertAll();

            assertThat(outcome(http(json(patch("/api/v1/files/{id}", fileId), Map.of("name", "議事録（改）.txt")),
                    fukubucho))).isEqualTo("200");
            assertThat(name(fileId)).isEqualTo("議事録（改）.txt");
        }

        @Test
        @DisplayName("移動: 同じ部の別フォルダへの移動も、拒否は 404 FILE_SHARING_002 か 400 FILE_SHARING_015 で folder_id は変わらない")
        void moveWithinTeam() throws Exception {
            long fileId = existingFile(soccerFolder, bucho, StorageAclScope.team(soccer));
            String absent = fingerprint(http(json(patch("/api/v1/files/{id}", absentId()),
                    Map.of("folderId", soccerFolder2)), bucho));
            assertThat(absent).startsWith(FILE_NOT_FOUND);

            SoftAssertions soft = new SoftAssertions();
            concealedFromSoccer().forEach((name, actor) -> soft.assertThat(fingerprintQuietly(
                    json(patch("/api/v1/files/{id}", fileId), Map.of("folderId", soccerFolder2)), actor))
                    .as(name).isEqualTo(absent));
            forbiddenInSoccer().forEach((name, actor) -> soft.assertThat(outcomeQuietly(
                    json(patch("/api/v1/files/{id}", fileId), Map.of("folderId", soccerFolder2)), actor))
                    .as(name).isEqualTo(NO_PERMISSION));
            soft.assertThat(folderOf(fileId)).as("folder_id は変わらない").isEqualTo(soccerFolder);
            soft.assertAll();
        }

        @Test
        @DisplayName("移動: 自分の部のファイルを他チームのフォルダへ移す（持ち込み）と、移動先は不在フォルダと同一の 404 FILE_SHARING_001")
        void moveAcrossTeams() throws Exception {
            String absent = fingerprint(http(json(patch("/api/v1/files/{id}",
                    existingFile(soccerFolder, bucho, StorageAclScope.team(soccer))), Map.of("folderId", absentId())),
                    buinWithPerm));
            assertThat(absent).startsWith(FOLDER_NOT_FOUND);

            long soccerFile = existingFile(soccerFolder, bucho, StorageAclScope.team(soccer));
            assertThat(fingerprint(http(json(patch("/api/v1/files/{id}", soccerFile),
                    Map.of("folderId", baseballFolder)), buinWithPerm)))
                    .as("サッカー部の部員 → 野球部のフォルダ").isEqualTo(absent);
            assertThat(folderOf(soccerFile)).isEqualTo(soccerFolder);

            long baseballFile = existingFile(baseballFolder, yakyuBucho, StorageAclScope.team(baseball));
            assertThat(fingerprint(http(json(patch("/api/v1/files/{id}", baseballFile),
                    Map.of("folderId", soccerFolder)), yakyuBucho)))
                    .as("野球部の部長 → サッカー部のフォルダ").isEqualTo(absent);
            assertThat(folderOf(baseballFile)).isEqualTo(baseballFolder);
        }

        @Test
        @DisplayName("削除: 拒否は 404 FILE_SHARING_002（不在と同一）か 400 FILE_SHARING_015 で、ファイルも used も変わらない。部長・副部長・MANAGE_FILES を持つ部員は 204")
        void deleteFile() throws Exception {
            long fileId = existingFile(soccerFolder, bucho, StorageAclScope.team(soccer));
            setUsed(soccerSub, FILE_SIZE);
            String absent = fingerprint(http(delete("/api/v1/files/{id}", absentId()), bucho));
            assertThat(absent).startsWith(FILE_NOT_FOUND);

            SoftAssertions soft = new SoftAssertions();
            concealedFromSoccer().forEach((name, actor) -> soft.assertThat(fingerprintQuietly(
                    delete("/api/v1/files/{id}", fileId), actor)).as(name).isEqualTo(absent));
            forbiddenInSoccer().forEach((name, actor) -> soft.assertThat(outcomeQuietly(
                    delete("/api/v1/files/{id}", fileId), actor)).as(name).isEqualTo(NO_PERMISSION));
            soft.assertThat(count("SELECT COUNT(*) FROM shared_files WHERE id = ? AND deleted_at IS NULL", fileId))
                    .as("ファイルは残る").isEqualTo(1);
            soft.assertAll();
            assertUsage(soccerSub, FILE_SIZE, 0, 0);

            for (Map.Entry<String, Long> e : allowedInSoccer().entrySet()) {
                long target = existingFile(soccerFolder, bucho, StorageAclScope.team(soccer));
                assertThat(outcome(http(delete("/api/v1/files/{id}", target), e.getValue())))
                        .as(e.getKey()).isEqualTo("204");
                assertThat(count("SELECT COUNT(*) FROM shared_files WHERE id = ? AND deleted_at IS NULL", target))
                        .as(e.getKey()).isZero();
            }
        }
    }

    // ── 個人フォルダ ───────────────────────────────────────────────────────

    @Nested
    @DisplayName("個人フォルダ（部員の個人フォルダ）")
    class PersonalScope {

        @Test
        @DisplayName("他人の個人フォルダへの作成は不在フォルダと同一の 404 FILE_SHARING_001。所有者本人は 201")
        void createFile() throws Exception {
            String absentKey = pending(sato, StorageAclScope.personal(sato), personalFolder);
            String absent = fingerprint(http(json(post("/api/v1/files"), createBody(absentId(), absentKey)), sato));
            assertThat(absent).startsWith(FOLDER_NOT_FOUND);

            SoftAssertions soft = new SoftAssertions();
            for (Long actor : List.of(sato, bucho, sysadmin)) {
                // 個人スコープの pending は本人の個人スコープでしか発行できないため、各自の個人スコープで発行したキーを持ち込む
                String key = pending(actor, StorageAclScope.personal(actor), personalFolder);
                soft.assertThat(fingerprintQuietly(json(post("/api/v1/files"), createBody(personalFolder, key)), actor))
                        .as("userId=" + actor).isEqualTo(absent);
            }
            soft.assertThat(count("SELECT COUNT(*) FROM shared_files WHERE folder_id = ?", personalFolder)).isZero();
            soft.assertAll();
            assertUsage(personalSub, 0L, 0, 0);

            String key = pending(buinNoPerm, StorageAclScope.personal(buinNoPerm), personalFolder);
            assertThat(outcome(http(json(post("/api/v1/files"), createBody(personalFolder, key)), buinNoPerm)))
                    .isEqualTo("201");
            assertUsage(personalSub, FILE_SIZE, 1, 1);
        }

        @Test
        @DisplayName("他人の個人ファイルへの版の追加・名前変更・削除・アップロード URL の発行は不在と同一の 404。何も変わらない")
        void otherWrites() throws Exception {
            long fileId = existingFile(personalFolder, buinNoPerm, StorageAclScope.personal(buinNoPerm));
            setUsed(personalSub, FILE_SIZE);
            String before = name(fileId);
            String absentFile = fingerprint(http(delete("/api/v1/files/{id}", absentId()), sato));
            String absentFolder = fingerprint(http(json(post("/api/v1/files/presign-upload"), presignBody(absentId())), sato));

            String key = pending(sato, StorageAclScope.personal(sato), personalFolder);
            assertThat(fingerprint(http(json(post("/api/v1/files/{id}/versions", fileId), versionBody(key)), sato)))
                    .as("版の追加").isEqualTo(absentFile);
            assertThat(fingerprint(http(json(patch("/api/v1/files/{id}", fileId), Map.of("name", "乗っ取り.txt")), sato)))
                    .as("名前変更").isEqualTo(absentFile);
            assertThat(fingerprint(http(delete("/api/v1/files/{id}", fileId), sato)))
                    .as("削除").isEqualTo(absentFile);
            assertThat(fingerprint(http(json(post("/api/v1/files/presign-upload"), presignBody(personalFolder)), sato)))
                    .as("アップロード URL の発行").isEqualTo(absentFolder);

            assertThat(count("SELECT COUNT(*) FROM shared_file_versions WHERE file_id = ?", fileId)).isEqualTo(1);
            assertThat(name(fileId)).isEqualTo(before);
            assertThat(count("SELECT COUNT(*) FROM shared_files WHERE id = ? AND deleted_at IS NULL", fileId)).isEqualTo(1);
            assertUsage(personalSub, FILE_SIZE, 0, 0);
        }
    }

    // ── 組織 ───────────────────────────────────────────────────────────────

    @Nested
    @DisplayName("組織のフォルダ")
    class OrganizationScope {

        @Test
        @DisplayName("組織に所属しない者の作成・削除は不在と同一の 404、MANAGE_FILES の無い組織メンバーは 400 FILE_SHARING_015、組織の ADMIN は 201")
        void writes() throws Exception {
            long fileId = existingFile(orgFolder, orgAdmin, StorageAclScope.organization(org));
            setUsed(orgSub, FILE_SIZE);
            String absentKey = pending(sato, StorageAclScope.organization(org), orgFolder);
            String absentFolder = fingerprint(http(json(post("/api/v1/files"), createBody(absentId(), absentKey)), sato));
            String absentFile = fingerprint(http(delete("/api/v1/files/{id}", absentId()), sato));

            for (Long outsider : List.of(sato, bucho, sysadmin)) {
                String key = pending(outsider, StorageAclScope.organization(org), orgFolder);
                assertThat(fingerprint(http(json(post("/api/v1/files"), createBody(orgFolder, key)), outsider)))
                        .as("作成 userId=" + outsider).isEqualTo(absentFolder);
                assertThat(fingerprint(http(delete("/api/v1/files/{id}", fileId), outsider)))
                        .as("削除 userId=" + outsider).isEqualTo(absentFile);
            }
            String memberKey = pending(orgMember, StorageAclScope.organization(org), orgFolder);
            assertThat(outcome(http(json(post("/api/v1/files"), createBody(orgFolder, memberKey)), orgMember)))
                    .isEqualTo(NO_PERMISSION);
            assertThat(outcome(http(delete("/api/v1/files/{id}", fileId), orgMember))).isEqualTo(NO_PERMISSION);
            assertThat(count("SELECT COUNT(*) FROM shared_files WHERE folder_id = ?", orgFolder)).isEqualTo(1);
            assertThat(count("SELECT COUNT(*) FROM shared_files WHERE id = ? AND deleted_at IS NULL", fileId)).isEqualTo(1);
            assertUsage(orgSub, FILE_SIZE, 0, 0);

            String adminKey = pending(orgAdmin, StorageAclScope.organization(org), orgFolder);
            assertThat(outcome(http(json(post("/api/v1/files"), createBody(orgFolder, adminKey)), orgAdmin)))
                    .isEqualTo("201");
        }
    }

    // ── 準備 ──────────────────────────────────────────────────────────────

    private Long team(String name) {
        Long id = TeamOrgFixtureHelper.insertTeam(em, name, shortSlug("w1336-"));
        teams.add(id);
        return id;
    }

    private Long organization(String name) {
        Long id = TeamOrgFixtureHelper.insertOrganization(em, name, shortSlug("w1336o-"));
        organizations.add(id);
        return id;
    }

    /** slug 列の長さに収まる一意な slug。 */
    private static String shortSlug(String prefix) {
        return prefix + Long.toString(System.nanoTime(), 36) + ThreadLocalRandom.current().nextInt(100);
    }

    private Long user() {
        Long id = 9_261_222_100_000L + ThreadLocalRandom.current().nextLong(100_000_000L);
        MembershipTestHelper.insertActiveUser(em, id);
        users.add(id);
        return id;
    }

    private void teamRole(Long userId, Long teamId, String role) {
        MembershipTestHelper.insertMembership(em, userId, ScopeType.TEAM, teamId, RoleKind.MEMBER);
        if (!"MEMBER".equals(role)) {
            // 所属ロール（MEMBER）は memberships だけで表す。管理ロールは user_roles に張る
            MembershipTestHelper.insertUserRole(em, userId, role, teamId, null);
        }
    }

    /** MEMBER 向けの権限グループを作り、MANAGE_FILES を付けて部員に割り当てる（ADMIN が画面で付与したのと同じ状態）。 */
    private void grantMemberManageFiles(Long userId, Long teamId) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT 'MANAGE_FILES', 'MANAGE_FILES', 'TEAM', NOW(), NOW() FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'MANAGE_FILES')")
                .executeUpdate();
        String groupName = "w1336-pg-" + UUID.randomUUID();
        em.createNativeQuery("INSERT INTO permission_groups (team_id, organization_id, target_role, name, "
                        + "created_at, updated_at) VALUES (:tid, NULL, 'MEMBER', :name, NOW(), NOW())")
                .setParameter("tid", teamId).setParameter("name", groupName).executeUpdate();
        Long groupId = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :name")
                .setParameter("name", groupName).getSingleResult()).longValue();
        permissionGroups.add(groupId);
        em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                        + "SELECT :gid, p.id, NOW() FROM permissions p WHERE p.name = 'MANAGE_FILES'")
                .setParameter("gid", groupId).executeUpdate();
        em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, created_at) "
                        + "VALUES (:uid, :gid, NOW())")
                .setParameter("uid", userId).setParameter("gid", groupId).executeUpdate();
    }

    private Long folder(String scopeType, String scopeColumn, Long scopeId, Long createdBy) {
        Long id = insert("INSERT INTO shared_folders (scope_type, " + scopeColumn + ", name, created_by, download_disabled, "
                + "version, created_at, updated_at) VALUES ('" + scopeType + "', " + scopeId + ", '1336 フォルダ "
                + UUID.randomUUID() + "', " + createdBy + ", 0, 0, NOW(), NOW())");
        folders.add(id);
        return id;
    }

    private Long subscription(String scopeType, Long scopeId) {
        Long planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('1336 試練', '"
                + scopeType + "', 1000000, NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        plans.add(planId);
        Long id = insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, "
                + "created_at, updated_at) VALUES ('" + scopeType + "', " + scopeId + ", " + planId + ", 0, 0, NOW(), NOW())");
        subscriptions.add(id);
        return id;
    }

    private void setUsed(Long subscriptionId, long used) {
        jdbc.update("UPDATE storage_subscriptions SET used_bytes = ? WHERE id = ?", used, subscriptionId);
    }

    /** 既存のファイル（版 1）を直接置く。容量には計上しない（呼び出し側で used を置く）。 */
    private long existingFile(Long folderId, Long createdBy, StorageAclScope scope) {
        String key = "files/1336/" + UUID.randomUUID() + ".txt";
        long fileId = insert("INSERT INTO shared_files (folder_id, name, file_key, file_size, content_type, created_by, "
                + "current_version, download_disabled, version, created_at, updated_at) VALUES (" + folderId
                + ", '1336 議事録 " + UUID.randomUUID() + ".txt', '" + key + "', " + FILE_SIZE + ", 'text/plain', "
                + createdBy + ", 1, 0, 0, NOW(), NOW())");
        long versionId = insert("INSERT INTO shared_file_versions (file_id, version_number, file_key, file_size, "
                + "content_type, uploaded_by, created_at) VALUES (" + fileId + ", 1, '" + key + "', " + FILE_SIZE
                + ", 'text/plain', " + createdBy + ", NOW())");
        keys.add(key);
        StorageAclContentReference parent = new StorageAclContentReference("SHARED_FOLDER", folderId.toString());
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            storageAclService.registerPending(key, createdBy, scope, "text/plain", Duration.ofMinutes(15), parent);
            storageAclService.claimPending(key, createdBy, scope, parent,
                    new StorageAclAttachmentBinding("SHARED_FILE_VERSION", Long.toString(versionId)));
        });
        return fileId;
    }

    private String pending(Long ownerId, StorageAclScope scope, Long folderId) {
        String key = "files/1336/" + UUID.randomUUID() + ".txt";
        keys.add(key);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> storageAclService.registerPending(key,
                ownerId, scope, "text/plain", Duration.ofMinutes(15),
                new StorageAclContentReference("SHARED_FOLDER", folderId.toString())));
        return key;
    }

    private Long insert(String sql) {
        KeyHolder holder = new GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS), holder);
        return holder.getKey().longValue();
    }

    /** どの行にも当たらない ID（不在 ID の応答の基準）。 */
    private static long absentId() {
        return 9_000_000_000_000L + ThreadLocalRandom.current().nextLong(1_000_000L);
    }

    // ── HTTP と読み取り ──────────────────────────────────────────────────

    private static Map<String, Object> createBody(Long folderId, String key) {
        Map<String, Object> body = new HashMap<>();
        body.put("folderId", folderId);
        body.put("name", "1336 議事録 " + UUID.randomUUID() + ".txt");
        body.put("fileKey", key);
        body.put("fileSize", FILE_SIZE);
        body.put("contentType", "text/plain");
        return body;
    }

    private static Map<String, Object> versionBody(String key) {
        return Map.of("fileKey", key, "fileSize", FILE_SIZE, "contentType", "text/plain");
    }

    private static Map<String, Object> presignBody(Long folderId) {
        return Map.of("folderId", folderId, "fileName", "1336.txt", "contentType", "text/plain", "fileSize", FILE_SIZE);
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) {
        try {
            return request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private MvcResult http(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        List<String> roles = actor.equals(sysadmin) ? List.of("SYSTEM_ADMIN") : List.of("MEMBER");
        request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, roles));
        return mvc.perform(request).andReturn();
    }

    /** 状態と error.code（成功なら状態だけ）。 */
    private String outcome(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        if (status < 400) {
            return String.valueOf(status);
        }
        JsonNode error = error(result);
        String code = error == null ? null : error.path("code").asText(null);
        return code == null ? String.valueOf(status) : status + " " + code;
    }

    /** 不在 ID との一致を比べる指紋（状態・error.code・error.message）。成功なら状態だけ。 */
    private String fingerprint(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        if (status < 400) {
            return String.valueOf(status);
        }
        JsonNode error = error(result);
        return outcome(result) + " " + (error == null ? "" : error.path("message").asText(""));
    }

    private JsonNode error(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        return body.isBlank() ? null : mapper.readTree(body).path("error");
    }

    private String outcomeQuietly(MockHttpServletRequestBuilder request, Long actor) {
        try {
            return outcome(http(request, actor));
        } catch (Exception e) {
            return "例外 " + e;
        }
    }

    private String fingerprintQuietly(MockHttpServletRequestBuilder request, Long actor) {
        try {
            return fingerprint(http(request, actor));
        } catch (Exception e) {
            return "例外 " + e;
        }
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String name(long fileId) {
        return jdbc.queryForObject("SELECT name FROM shared_files WHERE id = ?", String.class, fileId);
    }

    private Long folderOf(long fileId) {
        return jdbc.queryForObject("SELECT folder_id FROM shared_files WHERE id = ?", Long.class, fileId);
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
