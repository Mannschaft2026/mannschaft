package com.mannschaft.app.filesharing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.RoleSeedSupport;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import org.assertj.core.api.SoftAssertions;
import org.hibernate.SessionFactory;
import org.hibernate.stat.Statistics;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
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
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261222-1602 試練（実 DB・実 JWT・実 Security フィルタ）: ファイル共有の付帯機能
 * （タグ・ファイル権限・スター・コメント）の更新／削除の認可。
 *
 * <p>発見の経緯: TEAM / ORGANIZATION / PERSONAL のフォルダでは、タグ（一覧・付与・削除）・ファイル権限（一覧・付与・削除）・
 * スター（付与・解除）・コメント（更新・削除）が {@code FolderScopeAccessGuard}（大会以外は何もしない）しか通っておらず、
 * 非所属者でも読み書きでき、パスの fileId と子 ID（tagId・commentId）の照合も、付けた本人・作者の確認も無かった。</p>
 *
 * <p>受け入れ条件（軍議 gungi-1602 の AC とマスター裁定 2026-12-23）:</p>
 * <ul>
 *   <li>中身を見られない者（非所属の佐藤さん・他チーム／他組織の管理者・チームロールの無い SYSTEM_ADMIN・他人の個人フォルダ）:
 *       不在 ID と状態・code・message まで同一の 404（ファイル起点 {@code FILE_SHARING_002}、フォルダ起点 {@code FILE_SHARING_001}、
 *       権限 ID 起点 {@code FILE_SHARING_004}）。</li>
 *   <li>中身を見られるが権限の無い所属者: 400 {@code FILE_SHARING_015}（Q4）。</li>
 *   <li>管理者 = ADMIN・DEPUTY_ADMIN・MANAGE_FILES を持つ MEMBER（個人フォルダは所有者）（Q3）。タグ付与・権限の一覧／付与／削除は管理者だけ（Q1・Q5）。
 *       タグ削除は付けた本人＋管理者（Q1）。コメント編集は作者本人だけで管理者も 015（Q2）。コメント削除は作者＋管理者、
 *       作者退会（user_id NULL）は管理者だけ（Q3）。スター付与・解除は閲覧できる人だけ（Q6）。</li>
 *   <li>最低可視ロール未満の所属者: 403 {@code COMMON_002}（AC-12）。</li>
 * </ul>
 *
 * <p>拒否のたびに shared_file_tags・shared_file_comments（body・updated_at・deleted_at）・shared_file_stars・file_permissions を
 * DB から直接読み、前後で同じであることを確かめる（{@link #snapshot()}）。{@code @MockitoBean} は足さない。準備は別の取引で
 * コミットし、{@link #cleanUp()} で消す。</p>
 *
 * <p>AC-13（SQL 数）は Hibernate の {@link Statistics} を測るため、SessionFactory 全体で共有される統計を他の試験と取り合わないよう
 * {@link Isolated} とする。</p>
 *
 * <p>IT にしない AC: AC-11（大会スコープ不変）は {@code TournamentScopedFileSharingOracleContractIT}・
 * {@code FileSharingAuthzScopeContractIT} §5、AC-14（ArchUnit・D-3T）は archTest、AC-15 は文書更新で確かめる。</p>
 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261222-1602 共有ファイルの付帯機能（タグ・ファイル権限・スター・コメント）の更新／削除の認可")
class SharedFileAuxAuthzIT extends AbstractMySqlIntegrationTest {

    private static final String FOLDER_NOT_FOUND = "404 FILE_SHARING_001";
    private static final String FILE_NOT_FOUND = "404 FILE_SHARING_002";
    private static final String PERMISSION_NOT_FOUND = "404 FILE_SHARING_004";
    private static final String STAR_NOT_FOUND = "404 FILE_SHARING_005";
    private static final String COMMENT_NOT_FOUND = "404 FILE_SHARING_006";
    private static final String TAG_NOT_FOUND = "404 FILE_SHARING_008";
    private static final String STAR_ALREADY_EXISTS = "409 FILE_SHARING_009";
    private static final String TAG_ALREADY_EXISTS = "409 FILE_SHARING_010";
    private static final String NO_PERMISSION = "400 FILE_SHARING_015";
    private static final String BELOW_MIN_VISIBLE_ROLE = "403 COMMON_002";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;

    private final List<Long> users = new ArrayList<>();
    private final List<Long> teams = new ArrayList<>();
    private final List<Long> organizations = new ArrayList<>();
    private final List<Long> folders = new ArrayList<>();
    private final List<Long> permissionGroups = new ArrayList<>();
    /** 準備前の file_permissions の最大 ID。これより後の行は本試験が作ったもの（行の増減・掃除に使う）。 */
    private long permissionIdFloor;

    private Long soccer;
    private Long baseball;
    private Long org;
    private Long otherOrg;

    /** サッカー部の部長（ADMIN）。 */
    private Long bucho;
    /** サッカー部の副部長（DEPUTY_ADMIN）。 */
    private Long fukubucho;
    /** サッカー部の鈴木さん（MEMBER＋MANAGE_FILES）。 */
    private Long suzuki;
    /** サッカー部の山田さん（MEMBER。MANAGE_FILES なし）。個人フォルダの所有者も兼ねる。 */
    private Long yamada;
    /** サッカー部のサポーター。 */
    private Long supporter;
    /** どこにも所属しない佐藤さん。 */
    private Long sato;
    /** 野球部の部長（ADMIN）。サッカー部には所属しない。 */
    private Long yakyuBucho;
    /** チームロールも組織ロールも持たない SYSTEM_ADMIN。 */
    private Long sysadmin;
    /** 組織の ADMIN。 */
    private Long orgAdmin;
    /** 組織の DEPUTY_ADMIN。 */
    private Long orgDeputy;
    /** 組織の MEMBER＋MANAGE_FILES。 */
    private Long orgSuzuki;
    /** 組織の MEMBER（MANAGE_FILES なし）。 */
    private Long orgYamada;
    /** 組織のサポーター。 */
    private Long orgSupporter;
    /** 別の組織の ADMIN。 */
    private Long otherOrgAdmin;
    /** サッカー部の ADMIN で、在籍行（memberships）を持たず user_roles だけにある管理者。 */
    private Long teamRoleOnlyAdmin;
    /** サッカー部の DEPUTY_ADMIN で、user_roles だけにある管理者。 */
    private Long teamRoleOnlyDeputy;
    /** 組織の ADMIN で、user_roles だけにある管理者。 */
    private Long orgRoleOnlyAdmin;
    /** 組織の DEPUTY_ADMIN で、user_roles だけにある管理者。 */
    private Long orgRoleOnlyDeputy;

    private Long soccerFolder;
    private Long orgFolder;
    private Long personalFolder;

    /** スコープ別の試験。 */
    enum Scope { TEAM, ORGANIZATION, PERSONAL }

    /**
     * スコープごとの人物とフォルダ。
     *
     * @param managers  管理者（書き込める人。TEAM / ORGANIZATION は ADMIN・DEPUTY_ADMIN・MANAGE_FILES を持つ MEMBER、PERSONAL は所有者）
     * @param viewOnly  中身を見られるが管理者でない所属者（MANAGE_FILES の無い MEMBER・サポーター）。PERSONAL は空
     * @param concealed 中身を見られない者（不在 ID と同一の 404）
     * @param author    コメント・タグの作者に使う「権限の無い所属者」（PERSONAL は所有者）
     */
    record World(Scope scope, Long folderId, Map<String, Long> managers, Map<String, Long> viewOnly,
                 Map<String, Long> concealed, Long author) {

        /** 代表の管理者（部長・組織の ADMIN・所有者）。 */
        Long manager() {
            return managers.values().iterator().next();
        }

        /** 鈴木さんの役（MANAGE_FILES を持つ MEMBER。PERSONAL は所有者）。 */
        Long tagger() {
            Long last = null;
            for (Long id : managers.values()) {
                last = id;
            }
            return last;
        }

        Map<String, Long> viewers() {
            Map<String, Long> all = new LinkedHashMap<>(managers);
            all.putAll(viewOnly);
            return all;
        }
    }

    private World world(Scope scope) {
        return switch (scope) {
            case TEAM -> new World(scope, soccerFolder,
                    personas("部長（ADMIN）", bucho, "副部長（DEPUTY_ADMIN）", fukubucho, "鈴木さん（MEMBER＋MANAGE_FILES）", suzuki),
                    personas("山田さん（MEMBER）", yamada, "サポーター", supporter),
                    personas("どこにも所属しない佐藤さん", sato, "野球部の部長", yakyuBucho, "チームロールの無い SYSTEM_ADMIN", sysadmin),
                    yamada);
            case ORGANIZATION -> new World(scope, orgFolder,
                    personas("組織の ADMIN", orgAdmin, "組織の DEPUTY_ADMIN", orgDeputy, "組織の MEMBER＋MANAGE_FILES", orgSuzuki),
                    personas("組織の MEMBER", orgYamada, "組織のサポーター", orgSupporter),
                    personas("どこにも所属しない佐藤さん", sato, "別の組織の ADMIN", otherOrgAdmin, "組織ロールの無い SYSTEM_ADMIN", sysadmin),
                    orgYamada);
            case PERSONAL -> new World(scope, personalFolder,
                    personas("個人フォルダの所有者（山田さん）", yamada),
                    personas(),
                    personas("どこにも所属しない佐藤さん", sato, "サッカー部の部長（他人の個人フォルダ）", bucho,
                            "SYSTEM_ADMIN（他人の個人フォルダ）", sysadmin),
                    yamada);
        };
    }

    private static Map<String, Long> personas(Object... nameAndIds) {
        Map<String, Long> map = new LinkedHashMap<>();
        for (int i = 0; i < nameAndIds.length; i += 2) {
            map.put((String) nameAndIds[i], (Long) nameAndIds[i + 1]);
        }
        return map;
    }

    @BeforeEach
    void prepare() {
        permissionIdFloor = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM file_permissions", Long.class);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            for (String role : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
                RoleSeedSupport.ensureCanonical(em, role);
            }
            soccer = team("1602 サッカー部");
            baseball = team("1602 野球部");
            org = organization("1602 地域クラブ");
            otherOrg = organization("1602 隣町クラブ");

            bucho = user();
            fukubucho = user();
            suzuki = user();
            yamada = user();
            supporter = user();
            sato = user();
            yakyuBucho = user();
            sysadmin = user();
            orgAdmin = user();
            orgDeputy = user();
            orgSuzuki = user();
            orgYamada = user();
            orgSupporter = user();
            otherOrgAdmin = user();
            teamRoleOnlyAdmin = user();
            teamRoleOnlyDeputy = user();
            orgRoleOnlyAdmin = user();
            orgRoleOnlyDeputy = user();

            scopeRole(bucho, ScopeType.TEAM, soccer, "ADMIN");
            scopeRole(fukubucho, ScopeType.TEAM, soccer, "DEPUTY_ADMIN");
            scopeRole(suzuki, ScopeType.TEAM, soccer, "MEMBER");
            grantMemberManageFiles(suzuki, "team_id", soccer);
            scopeRole(yamada, ScopeType.TEAM, soccer, "MEMBER");
            MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, soccer, RoleKind.SUPPORTER);
            scopeRole(yakyuBucho, ScopeType.TEAM, baseball, "ADMIN");
            MembershipTestHelper.insertUserRole(em, sysadmin, "SYSTEM_ADMIN", null, null);

            scopeRole(orgAdmin, ScopeType.ORGANIZATION, org, "ADMIN");
            scopeRole(orgDeputy, ScopeType.ORGANIZATION, org, "DEPUTY_ADMIN");
            scopeRole(orgSuzuki, ScopeType.ORGANIZATION, org, "MEMBER");
            grantMemberManageFiles(orgSuzuki, "organization_id", org);
            scopeRole(orgYamada, ScopeType.ORGANIZATION, org, "MEMBER");
            MembershipTestHelper.insertMembership(em, orgSupporter, ScopeType.ORGANIZATION, org, RoleKind.SUPPORTER);
            scopeRole(otherOrgAdmin, ScopeType.ORGANIZATION, otherOrg, "ADMIN");
            // 在籍行を持たず user_roles だけに管理ロールがある管理者（docs/security/01_authorization_baseline.md §3.3.2）
            MembershipTestHelper.insertUserRole(em, teamRoleOnlyAdmin, "ADMIN", soccer, null);
            MembershipTestHelper.insertUserRole(em, teamRoleOnlyDeputy, "DEPUTY_ADMIN", soccer, null);
            MembershipTestHelper.insertUserRole(em, orgRoleOnlyAdmin, "ADMIN", null, org);
            MembershipTestHelper.insertUserRole(em, orgRoleOnlyDeputy, "DEPUTY_ADMIN", null, org);
        });
        soccerFolder = folder("TEAM", "team_id", soccer, bucho);
        orgFolder = folder("ORGANIZATION", "organization_id", org, orgAdmin);
        personalFolder = folder("PERSONAL", "user_id", yamada, yamada);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM file_permissions WHERE id > ?", permissionIdFloor);
        for (Long folderId : folders) {
            String files = "SELECT id FROM shared_files WHERE folder_id = " + folderId;
            jdbc.update("DELETE FROM shared_file_tags WHERE file_id IN (" + files + ")");
            jdbc.update("DELETE FROM shared_file_comments WHERE file_id IN (" + files + ")");
            jdbc.update("DELETE FROM shared_file_stars WHERE file_id IN (" + files + ")");
            jdbc.update("DELETE FROM shared_files WHERE folder_id = ?", folderId);
            jdbc.update("DELETE FROM shared_folders WHERE id = ?", folderId);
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

    // ── タグ ─────────────────────────────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-1 タグ一覧: 中身を見られない者は不在ファイルと同一の 404 FILE_SHARING_002、所属者（閲覧できる人）は 200 でタグが返る")
    void ac01_listTags(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        tag(fileId, "1602 既存タグ", w.tagger());
        String before = snapshot();

        SoftAssertions soft = new SoftAssertions();
        String absent = fingerprint(http(get("/api/v1/files/{id}/tags", absentId()), w.manager()));
        soft.assertThat(absent).as("前提: 不在ファイルのタグ一覧は 404 FILE_SHARING_002").startsWith(FILE_NOT_FOUND);
        w.concealed().forEach((name, actor) -> soft.assertThat(
                fingerprintQuietly(get("/api/v1/files/{id}/tags", fileId), actor)).as(name).isEqualTo(absent));
        for (Map.Entry<String, Long> e : w.viewers().entrySet()) {
            MvcResult result = http(get("/api/v1/files/{id}/tags", fileId), e.getValue());
            soft.assertThat(outcome(result)).as(e.getKey()).isEqualTo("200");
            soft.assertThat(dataTexts(result, "tagName")).as(e.getKey() + " に返るタグ").containsExactly("1602 既存タグ");
        }
        soft.assertThat(snapshot()).as("一覧では何も変わらない").isEqualTo(before);
        soft.assertAll();
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-2 タグ付与: 中身を見られない者は 404 FILE_SHARING_002（不在と同一）、権限の無い所属者は 400 FILE_SHARING_015 で行は増えない。管理者（個人フォルダは所有者）は 201")
    void ac02_addTag(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        String before = snapshot();

        SoftAssertions soft = new SoftAssertions();
        String absent = fingerprintQuietly(json(post("/api/v1/files/{id}/tags", absentId()), tagBody("乗っ取り")), w.manager());
        soft.assertThat(absent).as("前提: 不在ファイルへのタグ付与は 404 FILE_SHARING_002").startsWith(FILE_NOT_FOUND);
        w.concealed().forEach((name, actor) -> soft.assertThat(fingerprintQuietly(
                json(post("/api/v1/files/{id}/tags", fileId), tagBody("乗っ取り")), actor)).as(name).isEqualTo(absent));
        w.viewOnly().forEach((name, actor) -> soft.assertThat(outcomeQuietly(
                json(post("/api/v1/files/{id}/tags", fileId), tagBody("乗っ取り")), actor)).as(name).isEqualTo(NO_PERMISSION));
        soft.assertThat(snapshot()).as("拒否ではタグが付かない（shared_file_tags 不変）").isEqualTo(before);
        soft.assertAll();

        int added = 0;
        for (Map.Entry<String, Long> e : w.managers().entrySet()) {
            assertThat(outcome(http(json(post("/api/v1/files/{id}/tags", fileId), tagBody("議事録 " + added)), e.getValue())))
                    .as(e.getKey()).isEqualTo("201");
            added++;
        }
        assertThat(count("SELECT COUNT(*) FROM shared_file_tags WHERE file_id = ?", fileId)).isEqualTo(added);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-3 タグ削除: 見られない者は 404 FILE_SHARING_002（不在と同一）、他人のタグを権限の無い所属者が消すと 400 FILE_SHARING_015、"
            + "別ファイルの tagId は不在 tagId と同一の 404 FILE_SHARING_008。付けた本人・管理者は 204")
    void ac03_removeTag(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        long otherFileId = file(w);
        long taggersTag = tag(fileId, "鈴木さんのタグ", w.tagger());
        long otherFileTag = tag(otherFileId, "別ファイルのタグ", w.tagger());
        String before = snapshot();

        SoftAssertions soft = new SoftAssertions();
        // 不在ファイル＋不在 tagId を基準にする（実在の tagId を使うと、fileId を照合しない今の実装では基準の要求でタグが消える）
        String absent = fingerprintQuietly(delete("/api/v1/files/{id}/tags/{tagId}", absentId(), absentId()), w.manager());
        soft.assertThat(absent).as("前提: 不在ファイルのタグ削除は 404 FILE_SHARING_002").startsWith(FILE_NOT_FOUND);
        w.concealed().forEach((name, actor) -> soft.assertThat(fingerprintQuietly(
                delete("/api/v1/files/{id}/tags/{tagId}", fileId, taggersTag), actor)).as(name).isEqualTo(absent));
        w.viewOnly().forEach((name, actor) -> soft.assertThat(outcomeQuietly(
                delete("/api/v1/files/{id}/tags/{tagId}", fileId, taggersTag), actor)).as(name + " が鈴木さんのタグを消す")
                .isEqualTo(NO_PERMISSION));

        String absentTag = fingerprintQuietly(delete("/api/v1/files/{id}/tags/{tagId}", fileId, absentId()), w.manager());
        soft.assertThat(absentTag).as("前提: 不在 tagId は 404 FILE_SHARING_008").startsWith(TAG_NOT_FOUND);
        soft.assertThat(fingerprintQuietly(delete("/api/v1/files/{id}/tags/{tagId}", fileId, otherFileTag), w.manager()))
                .as("パスのファイルに付いていない（別ファイルの）tagId").isEqualTo(absentTag);
        soft.assertThat(snapshot()).as("拒否ではタグが消えない（shared_file_tags 不変）").isEqualTo(before);
        soft.assertAll();

        long ownTag = tag(fileId, "山田さん自身のタグ", w.author());
        assertThat(outcome(http(delete("/api/v1/files/{id}/tags/{tagId}", fileId, ownTag), w.author())))
                .as("付けた本人").isEqualTo("204");
        assertThat(count("SELECT COUNT(*) FROM shared_file_tags WHERE id = ?", ownTag)).isZero();
        int i = 0;
        for (Map.Entry<String, Long> e : w.managers().entrySet()) {
            long target = tag(fileId, "消されるタグ " + i++, w.author());
            assertThat(outcome(http(delete("/api/v1/files/{id}/tags/{tagId}", fileId, target), e.getValue())))
                    .as(e.getKey() + " が他人のタグを消す").isEqualTo("204");
            assertThat(count("SELECT COUNT(*) FROM shared_file_tags WHERE id = ?", target)).as(e.getKey()).isZero();
        }
        assertThat(count("SELECT COUNT(*) FROM shared_file_tags WHERE id IN (?, ?)", taggersTag, otherFileTag))
                .as("対象外のタグは残る").isEqualTo(2);
    }

    // ── スター ───────────────────────────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-4 スター付与/解除: 見られない者・不在ファイル・ゴミ箱のファイルは 404 FILE_SHARING_002（不在と同一）で行は変わらない。"
            + "閲覧できる人は 201/204 で他人のスター行は変わらない")
    void ac04_stars(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        long trashed = trashedFile(w);
        // 他人のスター行（個人フォルダは閲覧できる人が所有者だけなので置かない）
        Long starHolder = w.viewers().size() > 1 ? w.tagger() : null;
        Long othersStar = starHolder == null ? null : star(fileId, starHolder);
        // 退部などで閲覧できなくなった者の古いスター行（Q6: 閲覧できない者は外せない）
        w.concealed().values().forEach(actor -> star(fileId, actor));
        String before = snapshot();

        SoftAssertions soft = new SoftAssertions();
        String absentAdd = fingerprintQuietly(post("/api/v1/files/{id}/stars", absentId()), w.author());
        String absentRemove = fingerprintQuietly(delete("/api/v1/files/{id}/stars", absentId()), w.author());
        soft.assertThat(absentAdd).as("前提: 不在ファイルへのスター付与は 404 FILE_SHARING_002").startsWith(FILE_NOT_FOUND);
        soft.assertThat(absentRemove).as("前提: 不在ファイルのスター解除は 404 FILE_SHARING_002").startsWith(FILE_NOT_FOUND);
        soft.assertThat(fingerprintQuietly(post("/api/v1/files/{id}/stars", trashed), w.author()))
                .as("ゴミ箱のファイルへのスター付与").isEqualTo(absentAdd);
        w.concealed().forEach((name, actor) -> {
            soft.assertThat(fingerprintQuietly(delete("/api/v1/files/{id}/stars", fileId), actor))
                    .as(name + " の解除").isEqualTo(absentRemove);
            soft.assertThat(fingerprintQuietly(post("/api/v1/files/{id}/stars", fileId), actor))
                    .as(name + " の付与").isEqualTo(absentAdd);
        });
        soft.assertThat(snapshot()).as("拒否ではスター行が変わらない（shared_file_stars 不変）").isEqualTo(before);
        soft.assertAll();

        for (Map.Entry<String, Long> e : w.viewers().entrySet()) {
            if (e.getValue().equals(starHolder)) {
                continue; // 他人のスター行の持ち主は触らない
            }
            assertThat(outcome(http(post("/api/v1/files/{id}/stars", fileId), e.getValue()))).as(e.getKey() + " の付与")
                    .isEqualTo("201");
            assertThat(outcome(http(delete("/api/v1/files/{id}/stars", fileId), e.getValue()))).as(e.getKey() + " の解除")
                    .isEqualTo("204");
        }
        if (othersStar != null) {
            assertThat(count("SELECT COUNT(*) FROM shared_file_stars WHERE id = ?", othersStar)).as("他人のスター行")
                    .isEqualTo(1);
        }
    }

    // ── コメント ─────────────────────────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-5 コメント更新: 見られない者は 404 FILE_SHARING_002（不在と同一）、作者以外（管理者を含む）は 400 FILE_SHARING_015、"
            + "別ファイルの commentId・論理削除済みは不在 commentId と同一の 404 FILE_SHARING_006。作者本人は 200")
    void ac05_updateComment(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        long otherFileId = file(w);
        long authorsComment = comment(fileId, w.author(), "山田さんのコメント");
        long otherFileComment = comment(otherFileId, w.author(), "別ファイルのコメント");
        long deletedComment = comment(fileId, w.author(), "消したコメント");
        jdbc.update("UPDATE shared_file_comments SET deleted_at = NOW(6) - INTERVAL 30 MINUTE WHERE id = ?", deletedComment);
        String before = snapshot();

        SoftAssertions soft = new SoftAssertions();
        String absent = fingerprintQuietly(json(patch("/api/v1/files/{id}/comments/{cid}", absentId(), absentId()),
                commentBody("乗っ取り")), w.manager());
        soft.assertThat(absent).as("前提: 不在ファイルのコメント更新は 404 FILE_SHARING_002").startsWith(FILE_NOT_FOUND);
        w.concealed().forEach((name, actor) -> soft.assertThat(fingerprintQuietly(
                json(patch("/api/v1/files/{id}/comments/{cid}", fileId, authorsComment), commentBody("乗っ取り")), actor))
                .as(name).isEqualTo(absent));
        w.viewers().forEach((name, actor) -> {
            if (!actor.equals(w.author())) {
                soft.assertThat(outcomeQuietly(json(patch("/api/v1/files/{id}/comments/{cid}", fileId, authorsComment),
                        commentBody("書き換え")), actor)).as(name + "（作者でない）").isEqualTo(NO_PERMISSION);
            }
        });
        String absentComment = fingerprintQuietly(json(patch("/api/v1/files/{id}/comments/{cid}", fileId, absentId()),
                commentBody("乗っ取り")), w.author());
        soft.assertThat(absentComment).as("前提: 不在 commentId は 404 FILE_SHARING_006").startsWith(COMMENT_NOT_FOUND);
        soft.assertThat(fingerprintQuietly(json(patch("/api/v1/files/{id}/comments/{cid}", fileId, otherFileComment),
                commentBody("乗っ取り")), w.author())).as("別ファイルの commentId").isEqualTo(absentComment);
        soft.assertThat(fingerprintQuietly(json(patch("/api/v1/files/{id}/comments/{cid}", fileId, deletedComment),
                commentBody("乗っ取り")), w.author())).as("論理削除済みの commentId").isEqualTo(absentComment);
        soft.assertThat(snapshot()).as("拒否では本文・updated_at・deleted_at が変わらない").isEqualTo(before);
        soft.assertAll();

        String updatedAtBefore = commentColumn(authorsComment, "updated_at");
        assertThat(outcome(http(json(patch("/api/v1/files/{id}/comments/{cid}", fileId, authorsComment),
                commentBody("作者が直した本文")), w.author()))).as("作者本人").isEqualTo("200");
        assertThat(commentColumn(authorsComment, "body")).isEqualTo("作者が直した本文");
        assertThat(commentColumn(authorsComment, "updated_at")).as("updated_at は進む").isGreaterThan(updatedAtBefore);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-6 コメント削除: 見られない者は 404 FILE_SHARING_002（不在と同一）、作者でも管理者でもない所属者は 400 FILE_SHARING_015、"
            + "別ファイルの commentId は 404 FILE_SHARING_006。作者・管理者は 204、作者退会（user_id NULL）は管理者だけ 204")
    void ac06_deleteComment(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        long otherFileId = file(w);
        long authorsComment = comment(fileId, w.author(), "山田さんのコメント");
        long taggersComment = comment(fileId, w.tagger(), "鈴木さんのコメント");
        long orphan = comment(fileId, null, "退会した人のコメント");
        long otherFileComment = comment(otherFileId, w.author(), "別ファイルのコメント");
        String before = snapshot();

        SoftAssertions soft = new SoftAssertions();
        String absent = fingerprintQuietly(delete("/api/v1/files/{id}/comments/{cid}", absentId(), absentId()), w.manager());
        soft.assertThat(absent).as("前提: 不在ファイルのコメント削除は 404 FILE_SHARING_002").startsWith(FILE_NOT_FOUND);
        w.concealed().forEach((name, actor) -> {
            soft.assertThat(fingerprintQuietly(delete("/api/v1/files/{id}/comments/{cid}", fileId, authorsComment), actor))
                    .as(name).isEqualTo(absent);
            soft.assertThat(fingerprintQuietly(delete("/api/v1/files/{id}/comments/{cid}", fileId, orphan), actor))
                    .as(name + "（作者退会のコメント）").isEqualTo(absent);
        });
        w.viewOnly().forEach((name, actor) -> {
            long target = actor.equals(w.author()) ? taggersComment : authorsComment;
            soft.assertThat(outcomeQuietly(delete("/api/v1/files/{id}/comments/{cid}", fileId, target), actor))
                    .as(name + " が他人のコメントを消す").isEqualTo(NO_PERMISSION);
            soft.assertThat(outcomeQuietly(delete("/api/v1/files/{id}/comments/{cid}", fileId, orphan), actor))
                    .as(name + " が作者退会のコメントを消す").isEqualTo(NO_PERMISSION);
        });
        String absentComment = fingerprintQuietly(delete("/api/v1/files/{id}/comments/{cid}", fileId, absentId()), w.manager());
        soft.assertThat(absentComment).as("前提: 不在 commentId は 404 FILE_SHARING_006").startsWith(COMMENT_NOT_FOUND);
        soft.assertThat(fingerprintQuietly(delete("/api/v1/files/{id}/comments/{cid}", fileId, otherFileComment), w.manager()))
                .as("別ファイルの commentId").isEqualTo(absentComment);
        soft.assertThat(snapshot()).as("拒否では deleted_at が入らない（shared_file_comments 不変）").isEqualTo(before);
        soft.assertAll();

        assertThat(outcome(http(delete("/api/v1/files/{id}/comments/{cid}", fileId, authorsComment), w.author())))
                .as("作者本人").isEqualTo("204");
        assertSoftDeleted(authorsComment);
        int i = 0;
        for (Map.Entry<String, Long> e : w.managers().entrySet()) {
            long others = comment(fileId, w.author(), "消されるコメント " + i);
            long orphanForManager = comment(fileId, null, "退会した人のコメント " + i++);
            assertThat(outcome(http(delete("/api/v1/files/{id}/comments/{cid}", fileId, others), e.getValue())))
                    .as(e.getKey() + " が他人のコメントを消す").isEqualTo("204");
            assertSoftDeleted(others);
            assertThat(outcome(http(delete("/api/v1/files/{id}/comments/{cid}", fileId, orphanForManager), e.getValue())))
                    .as(e.getKey() + " が作者退会のコメントを消す").isEqualTo("204");
            assertSoftDeleted(orphanForManager);
        }
    }

    // ── ファイル権限 ─────────────────────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-7 権限一覧（FILE/FOLDER）: 見られない者は不在 targetId と同一の 404（FILE は FILE_SHARING_002、FOLDER は FILE_SHARING_001）、"
            + "管理者でない所属者は 400 FILE_SHARING_015、管理者は 200 で行が返る")
    void ac07_listPermissions(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        long filePermission = permission("FILE", fileId);
        long folderPermission = permission("FOLDER", w.folderId());
        String before = snapshot();

        SoftAssertions soft = new SoftAssertions();
        for (String[] target : List.of(new String[] {"FILE", Long.toString(fileId), FILE_NOT_FOUND},
                new String[] {"FOLDER", w.folderId().toString(), FOLDER_NOT_FOUND})) {
            String type = target[0];
            String absent = fingerprintQuietly(listPermissions(type, absentId()), w.manager());
            soft.assertThat(absent).as("前提: 不在 %s の権限一覧は %s", type, target[2]).startsWith(target[2]);
            w.concealed().forEach((name, actor) -> soft.assertThat(fingerprintQuietly(
                    listPermissions(type, Long.parseLong(target[1])), actor)).as(type + " " + name).isEqualTo(absent));
            w.viewOnly().forEach((name, actor) -> soft.assertThat(outcomeQuietly(
                    listPermissions(type, Long.parseLong(target[1])), actor)).as(type + " " + name).isEqualTo(NO_PERMISSION));
            long expectedId = "FILE".equals(type) ? filePermission : folderPermission;
            for (Map.Entry<String, Long> e : w.managers().entrySet()) {
                MvcResult result = http(listPermissions(type, Long.parseLong(target[1])), e.getValue());
                soft.assertThat(outcome(result)).as(type + " " + e.getKey()).isEqualTo("200");
                soft.assertThat(dataTexts(result, "id")).as(type + " " + e.getKey()).containsExactly(Long.toString(expectedId));
            }
        }
        soft.assertThat(snapshot()).as("一覧では何も変わらない").isEqualTo(before);
        soft.assertAll();
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-8a 権限付与（正常）: 管理者（個人フォルダは所有者）は FILE・FOLDER とも 201 で行が 1 件増え、内容が要求どおり")
    void ac08a_createPermission(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        for (Map.Entry<String, Long> e : w.managers().entrySet()) {
            for (Object[] target : List.of(new Object[] {"FILE", fileId}, new Object[] {"FOLDER", w.folderId()})) {
                long rowsBefore = count("SELECT COUNT(*) FROM file_permissions WHERE id > ?", permissionIdFloor);
                MvcResult result = http(json(post("/api/v1/file-permissions"),
                        permissionBody((String) target[0], (Long) target[1], "WRITE", "USER", sato)), e.getValue());
                assertThat(outcome(result)).as(e.getKey() + " " + target[0]).isEqualTo("201");
                assertThat(count("SELECT COUNT(*) FROM file_permissions WHERE id > ?", permissionIdFloor))
                        .as("行は 1 件増える").isEqualTo(rowsBefore + 1);
                long id = mapper.readTree(result.getResponse().getContentAsString()).path("data").path("id").asLong();
                Map<String, Object> row = jdbc.queryForMap("SELECT target_type, target_id, permission_type, "
                        + "permission_target_type, permission_target_id FROM file_permissions WHERE id = ?", id);
                assertThat(row.get("target_type")).isEqualTo(target[0]);
                assertThat(((Number) row.get("target_id")).longValue()).isEqualTo((Long) target[1]);
                assertThat(row.get("permission_type")).isEqualTo("WRITE");
                assertThat(row.get("permission_target_type")).isEqualTo("USER");
                assertThat(((Number) row.get("permission_target_id")).longValue()).isEqualTo(sato);
            }
        }
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-8b 権限付与（拒否）: AC-7 と同じ応答（見られない者は不在 targetId と同一の 404、管理者でない所属者は 400 FILE_SHARING_015）で行は増えない")
    void ac08b_createPermissionRejected(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        String before = snapshot();

        SoftAssertions soft = new SoftAssertions();
        for (Object[] target : List.of(new Object[] {"FILE", fileId, FILE_NOT_FOUND},
                new Object[] {"FOLDER", w.folderId(), FOLDER_NOT_FOUND})) {
            String type = (String) target[0];
            String absent = fingerprintQuietly(json(post("/api/v1/file-permissions"),
                    permissionBody(type, absentId(), "ADMIN", "USER", sato)), w.manager());
            soft.assertThat(absent).as("前提: 不在 %s への権限付与は %s", type, target[2]).startsWith((String) target[2]);
            w.concealed().forEach((name, actor) -> soft.assertThat(fingerprintQuietly(json(post("/api/v1/file-permissions"),
                    permissionBody(type, (Long) target[1], "ADMIN", "USER", actor)), actor)).as(type + " " + name)
                    .isEqualTo(absent));
            w.viewOnly().forEach((name, actor) -> soft.assertThat(outcomeQuietly(json(post("/api/v1/file-permissions"),
                    permissionBody(type, (Long) target[1], "ADMIN", "USER", actor)), actor)).as(type + " " + name)
                    .isEqualTo(NO_PERMISSION));
        }
        soft.assertThat(snapshot()).as("拒否では file_permissions が増えない").isEqualTo(before);
        soft.assertAll();
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-8c 権限付与（入力不正）: targetType が null・空・空白・FOO・小文字（file/folder）、targetId 欠落は管理者でも 400 で行は増えない")
    void ac08c_createPermissionInvalidTarget(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        String before = snapshot();

        SoftAssertions soft = new SoftAssertions();
        List<Object[]> invalid = new ArrayList<>();
        invalid.add(new Object[] {"targetType が null", null, fileId});
        invalid.add(new Object[] {"targetType が空", "", fileId});
        invalid.add(new Object[] {"targetType が空白", "   ", fileId});
        invalid.add(new Object[] {"targetType が FOO", "FOO", fileId});
        invalid.add(new Object[] {"targetType が小文字の file", "file", fileId});
        invalid.add(new Object[] {"targetType が小文字の folder", "folder", w.folderId()});
        invalid.add(new Object[] {"targetId の欠落（FILE）", "FILE", null});
        invalid.add(new Object[] {"targetId の欠落（FOLDER）", "FOLDER", null});
        for (Object[] c : invalid) {
            soft.assertThat(statusQuietly(json(post("/api/v1/file-permissions"),
                    permissionBody((String) c[1], (Long) c[2], "READ", "USER", sato)), w.manager()))
                    .as((String) c[0]).isEqualTo(400);
        }
        soft.assertThat(snapshot()).as("入力不正では file_permissions が増えない").isEqualTo(before);
        soft.assertAll();
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-9 権限削除: 見られない者が実在の permissionId を消すと不在 ID と同一の 404 FILE_SHARING_004、管理者でない所属者は 400 FILE_SHARING_015 で行は残る。管理者は 204")
    void ac09_deletePermission(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        long filePermission = permission("FILE", fileId);
        long folderPermission = permission("FOLDER", w.folderId());
        String before = snapshot();

        SoftAssertions soft = new SoftAssertions();
        String absent = fingerprintQuietly(delete("/api/v1/file-permissions/{id}", absentId()), w.manager());
        soft.assertThat(absent).as("前提: 不在の権限 ID は 404 FILE_SHARING_004").startsWith(PERMISSION_NOT_FOUND);
        for (long permissionId : List.of(filePermission, folderPermission)) {
            w.concealed().forEach((name, actor) -> soft.assertThat(fingerprintQuietly(
                    delete("/api/v1/file-permissions/{id}", permissionId), actor)).as(name).isEqualTo(absent));
            w.viewOnly().forEach((name, actor) -> soft.assertThat(outcomeQuietly(
                    delete("/api/v1/file-permissions/{id}", permissionId), actor)).as(name).isEqualTo(NO_PERMISSION));
        }
        soft.assertThat(snapshot()).as("拒否では file_permissions が消えない").isEqualTo(before);
        soft.assertAll();

        for (Map.Entry<String, Long> e : w.managers().entrySet()) {
            for (long target : List.of(permission("FILE", fileId), permission("FOLDER", w.folderId()))) {
                assertThat(outcome(http(delete("/api/v1/file-permissions/{id}", target), e.getValue())))
                        .as(e.getKey()).isEqualTo("204");
                assertThat(count("SELECT COUNT(*) FROM file_permissions WHERE id = ?", target)).isZero();
            }
        }
    }

    // ── 未認証 ───────────────────────────────────────────────────────────

    /** AC-10 の対象 10 操作。 */
    enum Op {
        LIST_TAGS, ADD_TAG, REMOVE_TAG, ADD_STAR, REMOVE_STAR, UPDATE_COMMENT, DELETE_COMMENT,
        LIST_PERMISSIONS, CREATE_PERMISSION, DELETE_PERMISSION
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Op.class)
    @DisplayName("AC-10 未認証: 対象 10 操作はすべて 401 で、何も変わらない")
    void ac10_unauthenticated(Op op) throws Exception {
        World w = world(Scope.TEAM);
        long fileId = file(w);
        long tagId = tag(fileId, "既存タグ", w.tagger());
        long commentId = comment(fileId, w.author(), "既存コメント");
        star(fileId, w.author());
        long permissionId = permission("FILE", fileId);
        String before = snapshot();

        MockHttpServletRequestBuilder request = switch (op) {
            case LIST_TAGS -> get("/api/v1/files/{id}/tags", fileId);
            case ADD_TAG -> json(post("/api/v1/files/{id}/tags", fileId), tagBody("乗っ取り"));
            case REMOVE_TAG -> delete("/api/v1/files/{id}/tags/{tagId}", fileId, tagId);
            case ADD_STAR -> post("/api/v1/files/{id}/stars", fileId);
            case REMOVE_STAR -> delete("/api/v1/files/{id}/stars", fileId);
            case UPDATE_COMMENT -> json(patch("/api/v1/files/{id}/comments/{cid}", fileId, commentId), commentBody("乗っ取り"));
            case DELETE_COMMENT -> delete("/api/v1/files/{id}/comments/{cid}", fileId, commentId);
            case LIST_PERMISSIONS -> listPermissions("FILE", fileId);
            case CREATE_PERMISSION -> json(post("/api/v1/file-permissions"), permissionBody("FILE", fileId, "ADMIN", "USER", sato));
            case DELETE_PERMISSION -> delete("/api/v1/file-permissions/{id}", permissionId);
        };
        assertThat(mvc.perform(request).andReturn().getResponse().getStatus()).as(op.name()).isEqualTo(401);
        assertThat(snapshot()).as("未認証では何も変わらない").isEqualTo(before);
    }

    // ── 最低可視ロール ───────────────────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = Scope.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-12 最低可視ロール未満の所属者: 管理者限定のファイルに対する付帯操作は、自分のもの・他人のもの・MANAGE_FILES の有無を問わず"
            + " 403 COMMON_002 で何も変わらない（閲覧認可を先に当てる）")
    void ac12_belowMinVisibleRole(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        jdbc.update("UPDATE shared_files SET min_visible_role = 'ADMINS_AND_ABOVE' WHERE id = ?", fileId);
        long ownTag = tag(fileId, "山田さんのタグ", w.author());
        long taggersTag = tag(fileId, "鈴木さんのタグ", w.tagger());
        long ownComment = comment(fileId, w.author(), "山田さんのコメント");
        long taggersComment = comment(fileId, w.tagger(), "鈴木さんのコメント");
        long filePermission = permission("FILE", fileId);
        star(fileId, w.author());
        String before = snapshot();

        Long yamadaRole = w.author();
        Long suzukiRole = w.tagger();
        List<Object[]> ops = new ArrayList<>();
        // 権限の無い所属者（山田さん）: 自分のもの
        ops.add(new Object[] {"山田さん: タグ一覧", yamadaRole, get("/api/v1/files/{id}/tags", fileId)});
        ops.add(new Object[] {"山田さん: 自分のタグの削除", yamadaRole, delete("/api/v1/files/{id}/tags/{tagId}", fileId, ownTag)});
        ops.add(new Object[] {"山田さん: スター付与", yamadaRole, post("/api/v1/files/{id}/stars", fileId)});
        ops.add(new Object[] {"山田さん: 自分のスターの解除", yamadaRole, delete("/api/v1/files/{id}/stars", fileId)});
        ops.add(new Object[] {"山田さん: 自分のコメントの更新", yamadaRole,
                json(patch("/api/v1/files/{id}/comments/{cid}", fileId, ownComment), commentBody("書き換え"))});
        ops.add(new Object[] {"山田さん: 自分のコメントの削除", yamadaRole,
                delete("/api/v1/files/{id}/comments/{cid}", fileId, ownComment)});
        // 権限の無い所属者（山田さん）: 他人のもの（015 ではなく 403。閲覧認可が先）
        ops.add(new Object[] {"山田さん: 他人のタグの削除", yamadaRole,
                delete("/api/v1/files/{id}/tags/{tagId}", fileId, taggersTag)});
        ops.add(new Object[] {"山田さん: 他人のコメントの更新", yamadaRole,
                json(patch("/api/v1/files/{id}/comments/{cid}", fileId, taggersComment), commentBody("書き換え"))});
        ops.add(new Object[] {"山田さん: 他人のコメントの削除", yamadaRole,
                delete("/api/v1/files/{id}/comments/{cid}", fileId, taggersComment)});
        // MANAGE_FILES を持つ MEMBER（鈴木さん）: 書き込める人でも最低可視ロールに届かなければ 403
        ops.add(new Object[] {"鈴木さん: タグ付与", suzukiRole,
                json(post("/api/v1/files/{id}/tags", fileId), tagBody("付けられないタグ"))});
        ops.add(new Object[] {"鈴木さん: 自分のタグの削除", suzukiRole,
                delete("/api/v1/files/{id}/tags/{tagId}", fileId, taggersTag)});
        ops.add(new Object[] {"鈴木さん: 他人のタグの削除", suzukiRole, delete("/api/v1/files/{id}/tags/{tagId}", fileId, ownTag)});
        ops.add(new Object[] {"鈴木さん: 他人のコメントの削除", suzukiRole,
                delete("/api/v1/files/{id}/comments/{cid}", fileId, ownComment)});
        ops.add(new Object[] {"鈴木さん: 権限一覧（FILE）", suzukiRole, listPermissions("FILE", fileId)});
        ops.add(new Object[] {"鈴木さん: 権限付与（FILE）", suzukiRole,
                json(post("/api/v1/file-permissions"), permissionBody("FILE", fileId, "READ", "USER", sato))});
        ops.add(new Object[] {"鈴木さん: 権限削除（FILE）", suzukiRole, delete("/api/v1/file-permissions/{id}", filePermission)});

        SoftAssertions soft = new SoftAssertions();
        for (Object[] op : ops) {
            soft.assertThat(outcomeQuietly((MockHttpServletRequestBuilder) op[2], (Long) op[1])).as((String) op[0])
                    .isEqualTo(BELOW_MIN_VISIBLE_ROLE);
        }
        soft.assertThat(snapshot()).as("最低可視ロール未満では何も変わらない").isEqualTo(before);
        soft.assertAll();
    }

    // ── 性能（SQL 数） ───────────────────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-13a タグ一覧の SQL 数は、タグが 0・1・50 件（50 件は性能用データ）で同じ")
    void ac13a_listTagsQueryCount(Scope scope) throws Exception {
        World w = world(scope);
        Map<Integer, Long> measured = new LinkedHashMap<>();
        warmUp(get("/api/v1/files/{id}/tags", file(w)), w.manager());
        for (int n : List.of(0, 1, 50)) {
            long fileId = file(w);
            for (int i = 0; i < n; i++) {
                tag(fileId, "性能用タグ " + i, w.tagger());
            }
            measured.put(n, measure(get("/api/v1/files/{id}/tags", fileId), w.manager(), n));
        }
        assertConstant(measured);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-13b 権限一覧（FILE）の SQL 数は、権限が 0・1・50 件（50 件は性能用データ）で同じ")
    void ac13b_listFilePermissionsQueryCount(Scope scope) throws Exception {
        World w = world(scope);
        Map<Integer, Long> measured = new LinkedHashMap<>();
        warmUp(listPermissions("FILE", file(w)), w.manager());
        for (int n : List.of(0, 1, 50)) {
            long fileId = file(w);
            for (int i = 0; i < n; i++) {
                permission("FILE", fileId);
            }
            measured.put(n, measure(listPermissions("FILE", fileId), w.manager(), n));
        }
        assertConstant(measured);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-13c 権限一覧（FOLDER）の SQL 数は、権限が 0・1・50 件（50 件は性能用データ）で同じ")
    void ac13c_listFolderPermissionsQueryCount(Scope scope) throws Exception {
        World w = world(scope);
        Map<Integer, Long> measured = new LinkedHashMap<>();
        warmUp(listPermissions("FOLDER", w.folderId()), w.manager());
        for (int n : List.of(0, 1, 50)) {
            long folderId = sameScopeFolder(scope);
            for (int i = 0; i < n; i++) {
                permission("FOLDER", folderId);
            }
            measured.put(n, measure(listPermissions("FOLDER", folderId), w.manager(), n));
        }
        assertConstant(measured);
    }

    // ── 境界・既存契約 ───────────────────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-16 タグ 0 件のファイルのタグ一覧は、閲覧できる人に 200 []")
    void ac16_emptyTags(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        SoftAssertions soft = new SoftAssertions();
        for (Map.Entry<String, Long> e : w.viewers().entrySet()) {
            MvcResult result = http(get("/api/v1/files/{id}/tags", fileId), e.getValue());
            soft.assertThat(outcome(result)).as(e.getKey()).isEqualTo("200");
            soft.assertThat(dataTexts(result, "id")).as(e.getKey()).isEmpty();
        }
        soft.assertAll();
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-17 権限 0 件の FILE・FOLDER の権限一覧は、管理者に 200 []")
    void ac17_emptyPermissions(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        for (MockHttpServletRequestBuilder request : List.of(listPermissions("FILE", fileId),
                listPermissions("FOLDER", w.folderId()))) {
            MvcResult result = http(request, w.manager());
            assertThat(outcome(result)).isEqualTo("200");
            assertThat(dataTexts(result, "id")).isEmpty();
        }
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-18 自分のスターが無いファイルのスター解除は 404 FILE_SHARING_005 で、他人のスター行は変わらない")
    void ac18_removeAbsentOwnStar(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        if (!w.tagger().equals(w.author())) {
            star(fileId, w.tagger());
        }
        String before = snapshot();
        assertThat(outcome(http(delete("/api/v1/files/{id}/stars", fileId), w.author()))).isEqualTo(STAR_NOT_FOUND);
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-19 スターの再付与は 409 FILE_SHARING_009 で行は増えない")
    void ac19_starTwice(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        assertThat(outcome(http(post("/api/v1/files/{id}/stars", fileId), w.author()))).isEqualTo("201");
        String before = snapshot();
        assertThat(outcome(http(post("/api/v1/files/{id}/stars", fileId), w.author()))).isEqualTo(STAR_ALREADY_EXISTS);
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-20 同じ人が同名のタグを再付与すると 409 FILE_SHARING_010 で行は増えない")
    void ac20_tagTwice(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        assertThat(outcome(http(json(post("/api/v1/files/{id}/tags", fileId), tagBody("議事録")), w.manager())))
                .isEqualTo("201");
        String before = snapshot();
        assertThat(outcome(http(json(post("/api/v1/files/{id}/tags", fileId), tagBody("議事録")), w.manager())))
                .isEqualTo(TAG_ALREADY_EXISTS);
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-21 タグ名は 50 文字まで 201、51 文字・空白だけは 400 で行は増えない")
    void ac21_tagNameLength(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        assertThat(outcome(http(json(post("/api/v1/files/{id}/tags", fileId), tagBody("あ".repeat(50))), w.manager())))
                .as("50 文字").isEqualTo("201");
        String before = snapshot();
        assertThat(http(json(post("/api/v1/files/{id}/tags", fileId), tagBody("い".repeat(51))), w.manager())
                .getResponse().getStatus()).as("51 文字").isEqualTo(400);
        assertThat(http(json(post("/api/v1/files/{id}/tags", fileId), tagBody("   ")), w.manager())
                .getResponse().getStatus()).as("空白だけ").isEqualTo(400);
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-22 コメント更新の本文は 2,000 字ちょうどで 200、2,001 字は 400 で本文は変わらない（既存契約）")
    void ac22_commentBodyLength(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        long commentId = comment(fileId, w.author(), "元の本文");
        assertThat(outcome(http(json(patch("/api/v1/files/{id}/comments/{cid}", fileId, commentId),
                commentBody("か".repeat(2000))), w.author()))).as("2,000 字").isEqualTo("200");
        String before = snapshot();
        assertThat(http(json(patch("/api/v1/files/{id}/comments/{cid}", fileId, commentId),
                commentBody("き".repeat(2001))), w.author()).getResponse().getStatus()).as("2,001 字").isEqualTo(400);
        assertThat(snapshot()).isEqualTo(before);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-23 権限付与の permissionType・permissionTargetType が enum に無い値（大小文字違いを含む）は管理者でも 400 で行は増えない")
    void ac23_invalidPermissionEnums(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        String before = snapshot();
        SoftAssertions soft = new SoftAssertions();
        for (String[] c : List.of(new String[] {"FOO", "USER"}, new String[] {"read", "USER"},
                new String[] {"READ", "BAR"}, new String[] {"READ", "user"})) {
            soft.assertThat(statusQuietly(json(post("/api/v1/file-permissions"),
                    permissionBody("FILE", fileId, c[0], c[1], sato)), w.manager()))
                    .as("permissionType=%s permissionTargetType=%s", c[0], c[1]).isEqualTo(400);
        }
        soft.assertThat(snapshot()).isEqualTo(before);
        soft.assertAll();
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-24 コメント削除は deleted_at が入り行は物理削除されない。更新は本文と updated_at が DB で変わる")
    void ac24_commentPersistence(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        long updated = comment(fileId, w.author(), "直す前");
        long deleted = comment(fileId, w.author(), "消す前");
        String updatedAtBefore = commentColumn(updated, "updated_at");

        assertThat(outcome(http(json(patch("/api/v1/files/{id}/comments/{cid}", fileId, updated), commentBody("直した後")),
                w.author()))).isEqualTo("200");
        assertThat(commentColumn(updated, "body")).isEqualTo("直した後");
        assertThat(commentColumn(updated, "updated_at")).isGreaterThan(updatedAtBefore);
        assertThat(commentColumn(updated, "deleted_at")).isNull();

        assertThat(outcome(http(delete("/api/v1/files/{id}/comments/{cid}", fileId, deleted), w.author()))).isEqualTo("204");
        assertSoftDeleted(deleted);
        assertThat(commentColumn(deleted, "body")).as("本文は残る").isEqualTo("消す前");
    }

    // ── Codex 検分の追補 ─────────────────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = Scope.class, names = {"TEAM", "ORGANIZATION"})
    @DisplayName("AC-25 在籍行を持たず user_roles だけに ADMIN／DEPUTY_ADMIN がある管理者は、タグ付与・削除、コメント削除、権限の一覧・付与・削除、"
            + "スター付与・解除ができる（管理者の判定を在籍判定より先に行う。§3.3.2）")
    void ac25_roleOnlyAdmins(Scope scope) throws Exception {
        World w = world(scope);
        Map<String, Long> roleOnly = scope == Scope.TEAM
                ? personas("user_roles だけの ADMIN", teamRoleOnlyAdmin, "user_roles だけの DEPUTY_ADMIN", teamRoleOnlyDeputy)
                : personas("user_roles だけの組織 ADMIN", orgRoleOnlyAdmin, "user_roles だけの組織 DEPUTY_ADMIN", orgRoleOnlyDeputy);
        SoftAssertions soft = new SoftAssertions();
        int i = 0;
        for (Map.Entry<String, Long> e : roleOnly.entrySet()) {
            String name = e.getKey();
            Long actor = e.getValue();
            long fileId = file(w);
            long othersTag = tag(fileId, "他人のタグ " + i, w.author());
            long othersComment = comment(fileId, w.author(), "他人のコメント " + i);
            long filePermission = permission("FILE", fileId);
            long folderPermission = permission("FOLDER", w.folderId());
            i++;
            soft.assertThat(outcomeQuietly(get("/api/v1/files/{id}/tags", fileId), actor)).as(name + " タグ一覧").isEqualTo("200");
            soft.assertThat(outcomeQuietly(json(post("/api/v1/files/{id}/tags", fileId), tagBody("管理者のタグ")), actor))
                    .as(name + " タグ付与").isEqualTo("201");
            soft.assertThat(outcomeQuietly(delete("/api/v1/files/{id}/tags/{tagId}", fileId, othersTag), actor))
                    .as(name + " 他人のタグ削除").isEqualTo("204");
            soft.assertThat(outcomeQuietly(delete("/api/v1/files/{id}/comments/{cid}", fileId, othersComment), actor))
                    .as(name + " 他人のコメント削除").isEqualTo("204");
            soft.assertThat(outcomeQuietly(listPermissions("FILE", fileId), actor)).as(name + " 権限一覧 FILE").isEqualTo("200");
            soft.assertThat(outcomeQuietly(listPermissions("FOLDER", w.folderId()), actor)).as(name + " 権限一覧 FOLDER")
                    .isEqualTo("200");
            soft.assertThat(outcomeQuietly(json(post("/api/v1/file-permissions"),
                    permissionBody("FILE", fileId, "READ", "USER", sato)), actor)).as(name + " 権限付与 FILE").isEqualTo("201");
            soft.assertThat(outcomeQuietly(json(post("/api/v1/file-permissions"),
                    permissionBody("FOLDER", w.folderId(), "READ", "USER", sato)), actor)).as(name + " 権限付与 FOLDER")
                    .isEqualTo("201");
            soft.assertThat(outcomeQuietly(delete("/api/v1/file-permissions/{id}", filePermission), actor))
                    .as(name + " 権限削除 FILE").isEqualTo("204");
            soft.assertThat(outcomeQuietly(delete("/api/v1/file-permissions/{id}", folderPermission), actor))
                    .as(name + " 権限削除 FOLDER").isEqualTo("204");
            soft.assertThat(outcomeQuietly(post("/api/v1/files/{id}/stars", fileId), actor)).as(name + " スター付与")
                    .isEqualTo("201");
            soft.assertThat(outcomeQuietly(delete("/api/v1/files/{id}/stars", fileId), actor)).as(name + " スター解除")
                    .isEqualTo("204");
        }
        soft.assertAll();
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-26 変更前の API で保存された小文字の target_type（file／folder）の権限行は、大小文字を区別せず解決して認可する:"
            + " 管理者は 204、権限の無い所属者は 400 FILE_SHARING_015、見られない者は不在と同一の 404 FILE_SHARING_004")
    void ac26_legacyLowercaseTargetType(Scope scope) throws Exception {
        World w = world(scope);
        long fileId = file(w);
        long lowerFile = permission("file", fileId);
        long lowerFolder = permission("folder", w.folderId());
        String before = snapshot();

        SoftAssertions soft = new SoftAssertions();
        String absent = fingerprintQuietly(delete("/api/v1/file-permissions/{id}", absentId()), w.manager());
        soft.assertThat(absent).as("前提: 不在の権限 ID は 404 FILE_SHARING_004").startsWith(PERMISSION_NOT_FOUND);
        for (long permissionId : List.of(lowerFile, lowerFolder)) {
            w.concealed().forEach((name, actor) -> soft.assertThat(fingerprintQuietly(
                    delete("/api/v1/file-permissions/{id}", permissionId), actor)).as(name).isEqualTo(absent));
            w.viewOnly().forEach((name, actor) -> soft.assertThat(outcomeQuietly(
                    delete("/api/v1/file-permissions/{id}", permissionId), actor)).as(name).isEqualTo(NO_PERMISSION));
        }
        soft.assertThat(snapshot()).as("拒否では file_permissions が消えない").isEqualTo(before);
        for (long permissionId : List.of(lowerFile, lowerFolder)) {
            soft.assertThat(outcomeQuietly(delete("/api/v1/file-permissions/{id}", permissionId), w.manager()))
                    .as("管理者が小文字の行 %d を消す", permissionId).isEqualTo("204");
        }
        soft.assertThat(count("SELECT COUNT(*) FROM file_permissions WHERE id IN (?, ?)", lowerFile, lowerFolder))
                .as("小文字の行は管理者の削除で消える").isZero();
        soft.assertAll();
    }

    // ── 準備 ──────────────────────────────────────────────────────────────

    private Long team(String name) {
        Long id = TeamOrgFixtureHelper.insertTeam(em, name, shortSlug("a1602-"));
        teams.add(id);
        return id;
    }

    private Long organization(String name) {
        Long id = TeamOrgFixtureHelper.insertOrganization(em, name, shortSlug("a1602o-"));
        organizations.add(id);
        return id;
    }

    private static String shortSlug(String prefix) {
        return prefix + Long.toString(System.nanoTime(), 36) + ThreadLocalRandom.current().nextInt(100);
    }

    private Long user() {
        Long id = 9_261_222_160_000L + ThreadLocalRandom.current().nextLong(100_000_000L);
        MembershipTestHelper.insertActiveUser(em, id);
        users.add(id);
        return id;
    }

    private void scopeRole(Long userId, ScopeType scopeType, Long scopeId, String role) {
        MembershipTestHelper.insertMembership(em, userId, scopeType, scopeId, RoleKind.MEMBER);
        if (!"MEMBER".equals(role)) {
            // 所属ロール（MEMBER）は memberships だけで表す。管理ロールは user_roles に張る
            if (scopeType == ScopeType.TEAM) {
                MembershipTestHelper.insertUserRole(em, userId, role, scopeId, null);
            } else {
                MembershipTestHelper.insertUserRole(em, userId, role, null, scopeId);
            }
        }
    }

    /** MEMBER 向けの権限グループを作り、MANAGE_FILES を付けて割り当てる（ADMIN が画面で付与したのと同じ状態）。 */
    private void grantMemberManageFiles(Long userId, String scopeColumn, Long scopeId) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT 'MANAGE_FILES', 'MANAGE_FILES', 'TEAM', NOW(), NOW() FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'MANAGE_FILES')")
                .executeUpdate();
        String groupName = "a1602-pg-" + UUID.randomUUID();
        em.createNativeQuery("INSERT INTO permission_groups (" + scopeColumn + ", target_role, name, "
                        + "created_at, updated_at) VALUES (:sid, 'MEMBER', :name, NOW(), NOW())")
                .setParameter("sid", scopeId).setParameter("name", groupName).executeUpdate();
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
                + "version, created_at, updated_at) VALUES ('" + scopeType + "', " + scopeId + ", '1602 フォルダ "
                + UUID.randomUUID() + "', " + createdBy + ", 0, 0, NOW(), NOW())");
        folders.add(id);
        return id;
    }

    /** 同じスコープにもう 1 つフォルダを作る（AC-13c の件数別フォルダ）。 */
    private Long sameScopeFolder(Scope scope) {
        return switch (scope) {
            case TEAM -> folder("TEAM", "team_id", soccer, bucho);
            case ORGANIZATION -> folder("ORGANIZATION", "organization_id", org, orgAdmin);
            case PERSONAL -> folder("PERSONAL", "user_id", yamada, yamada);
        };
    }

    /** ファイルを直接置く（タグ・コメント・スター・権限の対象。中身・容量・ACL は本試験の対象外）。 */
    private long file(World w) {
        return insert("INSERT INTO shared_files (folder_id, name, file_key, file_size, content_type, created_by, "
                + "current_version, download_disabled, version, created_at, updated_at) VALUES (" + w.folderId()
                + ", '1602 議事録 " + UUID.randomUUID() + ".txt', 'files/1602/" + UUID.randomUUID() + ".txt', 40, "
                + "'text/plain', " + w.manager() + ", 1, 0, 0, NOW(), NOW())");
    }

    /** ゴミ箱（論理削除済み）のファイル。 */
    private long trashedFile(World w) {
        long id = file(w);
        jdbc.update("UPDATE shared_files SET deleted_at = NOW(6) WHERE id = ?", id);
        return id;
    }

    private long tag(long fileId, String name, Long userId) {
        return insert("INSERT INTO shared_file_tags (file_id, tag_name, user_id, created_at) VALUES (" + fileId + ", '"
                + name + "', " + userId + ", NOW(6))");
    }

    /** コメント（created_at・updated_at は 1 時間前。更新で updated_at が進むことを見分けるため）。userId が null なら作者退会。 */
    private long comment(long fileId, Long userId, String body) {
        return insert("INSERT INTO shared_file_comments (file_id, user_id, body, created_at, updated_at) VALUES ("
                + fileId + ", " + (userId == null ? "NULL" : userId) + ", '" + body
                + "', NOW(6) - INTERVAL 1 HOUR, NOW(6) - INTERVAL 1 HOUR)");
    }

    private long star(long fileId, Long userId) {
        return insert("INSERT INTO shared_file_stars (file_id, user_id, created_at) VALUES (" + fileId + ", " + userId
                + ", NOW(6))");
    }

    private long permission(String targetType, long targetId) {
        return insert("INSERT INTO file_permissions (target_type, target_id, permission_type, permission_target_type, "
                + "permission_target_id, created_at) VALUES ('" + targetType + "', " + targetId + ", 'READ', 'USER', "
                + yamada + ", NOW(6))");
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

    // ── DB の直読み ──────────────────────────────────────────────────────

    /**
     * 本試験のフォルダ配下のファイルに付くタグ・コメント（本文・updated_at・deleted_at）・スター、
     * および本試験中に存在した file_permissions の全行を、DB から直接読んだ文字列。拒否の前後で比べる。
     */
    private String snapshot() {
        String folderIds = folders.stream().map(String::valueOf).collect(Collectors.joining(","));
        String files = "SELECT id FROM shared_files WHERE folder_id IN (" + folderIds + ")";
        StringBuilder sb = new StringBuilder();
        sb.append("tags=").append(jdbc.queryForList("SELECT id, file_id, tag_name, user_id FROM shared_file_tags "
                + "WHERE file_id IN (" + files + ") ORDER BY id"));
        sb.append("\ncomments=").append(jdbc.queryForList("SELECT id, file_id, user_id, body, "
                + "CAST(updated_at AS CHAR) AS updated_at, CAST(deleted_at AS CHAR) AS deleted_at FROM shared_file_comments "
                + "WHERE file_id IN (" + files + ") ORDER BY id"));
        sb.append("\nstars=").append(jdbc.queryForList("SELECT id, file_id, user_id FROM shared_file_stars "
                + "WHERE file_id IN (" + files + ") ORDER BY id"));
        sb.append("\npermissions=").append(jdbc.queryForList("SELECT id, target_type, target_id, permission_type, "
                + "permission_target_type, permission_target_id FROM file_permissions WHERE id > ? ORDER BY id",
                permissionIdFloor));
        return sb.toString();
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    private String commentColumn(long commentId, String column) {
        return jdbc.queryForObject("SELECT CAST(" + column + " AS CHAR) FROM shared_file_comments WHERE id = ?",
                String.class, commentId);
    }

    private void assertSoftDeleted(long commentId) {
        assertThat(count("SELECT COUNT(*) FROM shared_file_comments WHERE id = ?", commentId))
                .as("コメント %d は物理削除されない", commentId).isEqualTo(1);
        assertThat(commentColumn(commentId, "deleted_at")).as("コメント %d の deleted_at", commentId).isNotNull();
    }

    // ── SQL 数の計測（AC-13） ────────────────────────────────────────────

    /** 計測の前に同じ人物・同じ経路を 1 回通し、初回だけの照会（機能フラグ・キャッシュの読み込み）を計測区間から外す。 */
    private void warmUp(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        http(request, actor);
    }

    /**
     * fixture 作成を終えたあとの 1 要求だけを計測区間とし、Hibernate が準備した SQL 数を返す。偶発的な並走の照会を
     * 拾わないよう 2 回測って小さい方を採る。応答は 200 で件数が {@code expectedSize} であることも確かめる。
     */
    private long measure(MockHttpServletRequestBuilder request, Long actor, int expectedSize) throws Exception {
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean originallyEnabled = stats.isStatisticsEnabled();
        long min = Long.MAX_VALUE;
        try {
            request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, roles(actor)));
            stats.setStatisticsEnabled(true);
            for (int i = 0; i < 2; i++) {
                stats.clear();
                MvcResult result = mvc.perform(request).andReturn();
                long prepared = stats.getPrepareStatementCount();
                assertThat(outcome(result)).as("前提: 計測した要求は 200").isEqualTo("200");
                assertThat(dataTexts(result, "id")).as("前提: 件数").hasSize(expectedSize);
                min = Math.min(min, prepared);
            }
        } finally {
            stats.setStatisticsEnabled(originallyEnabled);
        }
        System.out.printf("AC-13 実測 件数=%d prepareStatementCount=%d%n", expectedSize, min);
        return min;
    }

    private static void assertConstant(Map<Integer, Long> measured) {
        assertThat(measured.values().stream().distinct().count())
                .as("件数別の SQL 数 %s は件数に比例せず同じ", measured).isEqualTo(1L);
    }

    // ── HTTP と読み取り ──────────────────────────────────────────────────

    private static Map<String, Object> tagBody(String tagName) {
        return Map.of("tagName", tagName);
    }

    private static Map<String, Object> commentBody(String body) {
        return Map.of("body", body);
    }

    private static Map<String, Object> permissionBody(String targetType, Long targetId, String permissionType,
                                                      String permissionTargetType, Long permissionTargetId) {
        Map<String, Object> body = new HashMap<>();
        if (targetType != null) {
            body.put("targetType", targetType);
        }
        if (targetId != null) {
            body.put("targetId", targetId);
        }
        body.put("permissionType", permissionType);
        body.put("permissionTargetType", permissionTargetType);
        body.put("permissionTargetId", permissionTargetId);
        return body;
    }

    private static MockHttpServletRequestBuilder listPermissions(String targetType, long targetId) {
        return get("/api/v1/file-permissions").param("targetType", targetType).param("targetId", Long.toString(targetId));
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) {
        try {
            return request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> roles(Long actor) {
        return actor.equals(sysadmin) ? List.of("SYSTEM_ADMIN") : List.of("MEMBER");
    }

    private MvcResult http(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, roles(actor)));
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

    private List<String> dataTexts(MvcResult result, String field) throws Exception {
        List<String> values = new ArrayList<>();
        String body = result.getResponse().getContentAsString();
        if (body.isBlank()) {
            return values;
        }
        mapper.readTree(body).path("data").forEach(node -> values.add(node.path(field).asText()));
        return values;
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

    private int statusQuietly(MockHttpServletRequestBuilder request, Long actor) {
        try {
            return http(request, actor).getResponse().getStatus();
        } catch (Exception e) {
            return -1;
        }
    }
}
