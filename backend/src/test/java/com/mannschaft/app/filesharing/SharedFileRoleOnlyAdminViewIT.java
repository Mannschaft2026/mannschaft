package com.mannschaft.app.filesharing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.common.storage.acl.StorageAclAttachmentBinding;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.filesharing.dto.ScopedSharedFileView;
import com.mannschaft.app.filesharing.service.SharedFileScopedAccess;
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
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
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
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261223-1725 試練（実 DB・実 JWT・実 Security フィルタ）: ファイル共有の閲覧で、在籍行（memberships）が無く
 * user_roles だけに ADMIN／DEPUTY_ADMIN がある管理者を在籍判定で落とさない。
 *
 * <p>受け入れ条件（軍議 gungi-1446 の AC・Codex 軍議検分の反映・マスター裁定 2026-12-23）:</p>
 * <ul>
 *   <li>公開チーム・組織: user_roles だけの部長・副部長（以下「ロールだけの管理者」）は、ファイル起点（詳細・DL URL・
 *       コメント一覧／投稿・版の一覧／詳細／追加）とフォルダ起点（フォルダ詳細・ファイル一覧・親フォルダ指定のフォルダ一覧）を、
 *       在籍のある同じロールの管理者と同じ結果で使える（docs/security/01_authorization_baseline.md §3.3.2）。</li>
 *   <li>非公開チーム（MEMBERS_AND_ABOVE）: ロールだけの管理者は F00 §20.2 規則 9 の「元管理者」で、閲覧の全経路と
 *       1602 の付帯機能（タグ・スター・コメント更新削除・ファイル権限）が部外者と同一の応答（Q1・Q2）。版の追加も部外者・不在ファイルと
 *       同一の 404（CMP-261224-2206 AC-5。2026-12-24 マスター裁定「書き込みも断る」で規則 9 の書き込みの据え置きを改めた。
 *       書き込み・管理操作の全経路は {@code SharedFileRoleOnlyAdminWriteIT}）。</li>
 *   <li>SYSTEM_ADMIN を兼ねる非公開チームの元管理者（在籍なし・ロールだけの ADMIN）: 付帯機能のうち管理者判定
 *       （{@code SharedFolderAccessGuard#canWriteFiles}。区分 (b)、免除なし）を通る GET の権限一覧（FILE・FOLDER）と、
 *       付帯機能の書き込みのすべてが、部外者・不在 ID と同一（CMP-261224-2206 Q3。AC-6e）。GET のタグ一覧は閲覧の判定（区分 (a)）
 *       だけを通るので免除が効く。公開チームの同じ兼任者は付帯機能を従来どおり使える（AC-6e 回帰）。</li>
 *   <li>スコープ ID 起点の一覧（{@code /files/folders?scope_type&scope_id}・{@code /teams/{id}/folders}・
 *       {@code /organizations/{id}/folders}）はロールだけの管理者に開かない（Q3）。</li>
 *   <li>CMP-261222-1959: フォルダ ID 起点の閲覧（フォルダ詳細・ファイル一覧・親フォルダ指定のフォルダ一覧）とチーム指定の入口
 *       （{@code /teams/{id}/folders/{folderId}}・{@code /children}）で中身を見られない者（部外者・非公開チームの元管理者・
 *       公開チームのチーム指定の入口ではロールだけの管理者）は、不在フォルダと同一の 404 {@code FILE_SHARING_001}（旧 403 COMMON_002）。
 *       スコープ ID 起点の一覧は 403 のまま。網羅は {@code SharedFileIdConcealmentIT}。</li>
 * </ul>
 *
 * <p>IT にしない AC: AC-8（大会系の応答不変）は {@code TournamentScopedFileSharingOracleContractIT}、AC-9（番人）は
 * {@code RoleOnlyAdminTeamGetParityIT}・{@code FilesharingScopeContentAccessMatrixIT}・{@code SysAdminBypassGuardTest}・
 * D-3T（{@code CrossDomainTransactionalTransitiveArchTest}）、AC-12b（容量超過 409 FILE_SHARING_016）は
 * {@code SharedFileQuotaCallerIT#AC24i_版の追加の超過は409で版もcurrent_versionも変わらない} を回帰に指定する。</p>
 *
 * <p>AC-10・AC-11d は Hibernate の {@link Statistics}（SessionFactory 全体で共有）を測るため {@link Isolated} とする。
 * 準備は別の取引でコミットし、{@link #cleanUp()} で作った行だけを消す。</p>
 *
 * <p>{@code @MockitoBean} は外部ストレージ（{@link R2StorageService}）の 1 つだけにし、認可・在籍・ロール解決は実物を通す。
 * DL URL（詳細・一覧・{@code download-url}）は {@code StorageAccessService} → {@code R2StorageService#generateDownloadUrl}
 * → {@code S3Presigner} で署名する。test プロファイルでは {@code mannschaft.storage.access-key} / {@code secret-key} が空で、
 * {@code R2Config} は AWS SDK の既定資格情報チェーンに落ちる。CI には資格情報が無いので presign が
 * {@code SdkClientException: Unable to load credentials from any of the providers in the chain} → 500 STORAGE_004 になる
 * （開発機に {@code AWS_ACCESS_KEY_ID} があると通ってしまい、この前提の欠落が隠れる）。金型は同じドメインの
 * {@code PublicFileLinkContractIT}（{@code @MockitoBean R2StorageService} だけの既存の構成キーにそろえ、構成キーを増やさない）。</p>
 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261223-1725 ファイル共有の閲覧: user_roles だけの管理者を在籍判定で落とさない（非公開チームの元管理者は部外者と同一）")
class SharedFileRoleOnlyAdminViewIT extends AbstractMySqlIntegrationTest {

    private static final String FILE_NOT_FOUND = "404 FILE_SHARING_002";
    private static final String FOLDER_NOT_FOUND = "404 FILE_SHARING_001";
    private static final String NOT_MEMBER = "403 COMMON_002";
    private static final String DOWNLOAD_DISABLED = "403 FILE_SHARING_017";
    private static final long FILE_SIZE = 40L;
    private static final long DOWNLOAD_TTL_SECONDS = 900L;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private StorageAclService storageAclService;
    @Autowired private SharedFileScopedAccess scopedAccess;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;

    /** 外部ストレージの presign だけを差し替える（理由はクラス Javadoc）。 */
    @MockitoBean private R2StorageService r2StorageService;

    private final List<Long> users = new ArrayList<>();
    private final List<Long> teams = new ArrayList<>();
    private final List<Long> organizations = new ArrayList<>();
    private final List<Long> folders = new ArrayList<>();
    private final List<Long> plans = new ArrayList<>();
    private final List<Long> subscriptions = new ArrayList<>();
    private final List<String> keys = new ArrayList<>();
    private long permissionIdFloor;

    private Long soccer;
    private Long privateSoccer;
    private Long baseball;
    private Long org;
    private Long otherOrg;

    /** 公開サッカー部の部長（在籍あり ADMIN）・副部長（在籍あり DEPUTY_ADMIN）。 */
    private Long bucho;
    private Long fukubucho;
    /** 公開サッカー部の user_roles だけの部長・副部長。 */
    private Long roleOnlyBucho;
    private Long roleOnlyFukubucho;
    /** 公開サッカー部の山田さん（MEMBER）。コメント・タグの作者に使う。 */
    private Long yamada;
    /** 非公開サッカー部の部長・副部長（在籍あり）。 */
    private Long privBucho;
    private Long privFukubucho;
    /** 非公開サッカー部の元部長・元副部長（在籍を失い user_roles だけが残った）。 */
    private Long privRoleOnlyBucho;
    private Long privRoleOnlyFukubucho;
    /** 非公開サッカー部の MEMBER。 */
    private Long privYamada;
    /** 組織の ADMIN・DEPUTY_ADMIN（在籍あり）と、user_roles だけの ADMIN・DEPUTY_ADMIN。 */
    private Long orgAdmin;
    private Long orgDeputy;
    private Long orgRoleOnlyAdmin;
    private Long orgRoleOnlyDeputy;
    /** 組織の MEMBER。 */
    private Long orgYamada;
    /** どこにも所属しない佐藤さん。 */
    private Long sato;
    /** 野球部の部長（ADMIN）。サッカー部には所属しない。 */
    private Long yakyuBucho;
    /** 別の組織の ADMIN。 */
    private Long otherOrgAdmin;
    /** チームロールも組織ロールも持たない SYSTEM_ADMIN。 */
    private Long sysadmin;
    /** SYSTEM_ADMIN を兼ね、非公開サッカー部の ADMIN ロールだけが残った元部長（在籍なし。CMP-261224-2206 Q3）。 */
    private Long privSysadminBucho;
    /** SYSTEM_ADMIN を兼ね、公開サッカー部の ADMIN ロールだけを持つ部長（在籍なし。CMP-261224-2206 の回帰）。 */
    private Long pubSysadminRoleOnlyBucho;
    /** トークンに SYSTEM_ADMIN を載せる人。 */
    private final java.util.Set<Long> systemAdmins = new java.util.HashSet<>();
    /** 公開サッカー部の user_roles だけの部長で、凍結中（status = FROZEN）。 */
    private Long frozenRoleOnlyBucho;
    /** 公開サッカー部の user_roles だけの部長で、退会猶予中（deleted_at あり）。 */
    private Long withdrawingRoleOnlyBucho;

    private Long soccerFolder;
    private Long soccerSub;
    private Long privateFolder;
    private Long privateSub;
    private Long orgFolder;
    private Long orgSub;
    private Long baseballFolder;

    private Long soccerSubscription;
    private Long privateSubscription;
    private Long orgSubscription;

    /** 試験するスコープ。 */
    enum Scope { PUBLIC_TEAM, PRIVATE_TEAM, ORGANIZATION }

    /** ロールだけの管理者のロール。 */
    enum Role { ADMIN, DEPUTY_ADMIN }

    /**
     * スコープとロールごとの人物とフォルダ。
     *
     * @param memberAdmin 在籍のある同じロールの管理者（比較の基準）
     * @param roleOnly    user_roles だけの同じロールの管理者
     * @param author      コメント・タグの作者に使う MEMBER
     */
    record World(Scope scope, Role role, String scopeType, Long scopeId, Long folderId, Long subFolderId,
                 Long subscriptionId, StorageAclScope aclScope, Long memberAdmin, Long roleOnly, Long author) {
    }

    private World world(Scope scope, Role role) {
        boolean admin = role == Role.ADMIN;
        return switch (scope) {
            case PUBLIC_TEAM -> new World(scope, role, "TEAM", soccer, soccerFolder, soccerSub, soccerSubscription,
                    StorageAclScope.team(soccer), admin ? bucho : fukubucho, admin ? roleOnlyBucho : roleOnlyFukubucho, yamada);
            case PRIVATE_TEAM -> new World(scope, role, "TEAM", privateSoccer, privateFolder, privateSub,
                    privateSubscription, StorageAclScope.team(privateSoccer), admin ? privBucho : privFukubucho,
                    admin ? privRoleOnlyBucho : privRoleOnlyFukubucho, privYamada);
            case ORGANIZATION -> new World(scope, role, "ORGANIZATION", org, orgFolder, orgSub, orgSubscription,
                    StorageAclScope.organization(org), admin ? orgAdmin : orgDeputy,
                    admin ? orgRoleOnlyAdmin : orgRoleOnlyDeputy, orgYamada);
        };
    }

    /** 公開チーム・組織 × ADMIN・DEPUTY_ADMIN（ロールだけの管理者が開けるべき組み合わせ）。 */
    static Stream<Arguments> openScopes() {
        return Stream.of(
                Arguments.of(Scope.PUBLIC_TEAM, Role.ADMIN), Arguments.of(Scope.PUBLIC_TEAM, Role.DEPUTY_ADMIN),
                Arguments.of(Scope.ORGANIZATION, Role.ADMIN), Arguments.of(Scope.ORGANIZATION, Role.DEPUTY_ADMIN));
    }

    /** 非公開チーム × ADMIN・DEPUTY_ADMIN（元管理者＝部外者と同一になるべき組み合わせ）。 */
    static Stream<Arguments> privateTeam() {
        return Stream.of(Arguments.of(Scope.PRIVATE_TEAM, Role.ADMIN), Arguments.of(Scope.PRIVATE_TEAM, Role.DEPUTY_ADMIN));
    }

    @BeforeEach
    void prepare() {
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(invocation -> "https://storage.test.invalid/download/" + invocation.getArgument(0));
        permissionIdFloor = jdbc.queryForObject("SELECT COALESCE(MAX(id), 0) FROM file_permissions", Long.class);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            for (String role : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
                RoleSeedSupport.ensureCanonical(em, role);
            }
            soccer = team("1446 サッカー部");
            privateSoccer = team("1446 非公開サッカー部");
            em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                    .setParameter("id", privateSoccer).executeUpdate();
            baseball = team("1446 野球部");
            org = organization("1446 地域クラブ");
            otherOrg = organization("1446 隣町クラブ");

            bucho = user();
            fukubucho = user();
            roleOnlyBucho = user();
            roleOnlyFukubucho = user();
            yamada = user();
            privBucho = user();
            privFukubucho = user();
            privRoleOnlyBucho = user();
            privRoleOnlyFukubucho = user();
            privYamada = user();
            orgAdmin = user();
            orgDeputy = user();
            orgRoleOnlyAdmin = user();
            orgRoleOnlyDeputy = user();
            orgYamada = user();
            sato = user();
            yakyuBucho = user();
            otherOrgAdmin = user();
            sysadmin = user();
            privSysadminBucho = user();
            pubSysadminRoleOnlyBucho = user();
            frozenRoleOnlyBucho = user();
            withdrawingRoleOnlyBucho = user();

            scopeRole(bucho, ScopeType.TEAM, soccer, "ADMIN");
            scopeRole(fukubucho, ScopeType.TEAM, soccer, "DEPUTY_ADMIN");
            scopeRole(yamada, ScopeType.TEAM, soccer, "MEMBER");
            scopeRole(privBucho, ScopeType.TEAM, privateSoccer, "ADMIN");
            scopeRole(privFukubucho, ScopeType.TEAM, privateSoccer, "DEPUTY_ADMIN");
            scopeRole(privYamada, ScopeType.TEAM, privateSoccer, "MEMBER");
            scopeRole(orgAdmin, ScopeType.ORGANIZATION, org, "ADMIN");
            scopeRole(orgDeputy, ScopeType.ORGANIZATION, org, "DEPUTY_ADMIN");
            scopeRole(orgYamada, ScopeType.ORGANIZATION, org, "MEMBER");
            scopeRole(yakyuBucho, ScopeType.TEAM, baseball, "ADMIN");
            scopeRole(otherOrgAdmin, ScopeType.ORGANIZATION, otherOrg, "ADMIN");
            MembershipTestHelper.insertUserRole(em, sysadmin, "SYSTEM_ADMIN", null, null);
            systemAdmins.add(sysadmin);
            // CMP-261224-2206 Q3: SYSTEM_ADMIN を兼ねる、在籍の無いロールだけの部長（非公開＝元部長、公開＝回帰の基準）
            MembershipTestHelper.insertUserRole(em, privSysadminBucho, "SYSTEM_ADMIN", null, null);
            MembershipTestHelper.insertUserRole(em, privSysadminBucho, "ADMIN", privateSoccer, null);
            MembershipTestHelper.insertUserRole(em, pubSysadminRoleOnlyBucho, "SYSTEM_ADMIN", null, null);
            MembershipTestHelper.insertUserRole(em, pubSysadminRoleOnlyBucho, "ADMIN", soccer, null);
            systemAdmins.add(privSysadminBucho);
            systemAdmins.add(pubSysadminRoleOnlyBucho);

            // 在籍行を持たず user_roles だけに管理ロールがある管理者（docs/security/01_authorization_baseline.md §3.3.2）
            MembershipTestHelper.insertUserRole(em, roleOnlyBucho, "ADMIN", soccer, null);
            MembershipTestHelper.insertUserRole(em, roleOnlyFukubucho, "DEPUTY_ADMIN", soccer, null);
            MembershipTestHelper.insertUserRole(em, privRoleOnlyBucho, "ADMIN", privateSoccer, null);
            MembershipTestHelper.insertUserRole(em, privRoleOnlyFukubucho, "DEPUTY_ADMIN", privateSoccer, null);
            MembershipTestHelper.insertUserRole(em, orgRoleOnlyAdmin, "ADMIN", null, org);
            MembershipTestHelper.insertUserRole(em, orgRoleOnlyDeputy, "DEPUTY_ADMIN", null, org);
            MembershipTestHelper.insertUserRole(em, frozenRoleOnlyBucho, "ADMIN", soccer, null);
            MembershipTestHelper.insertUserRole(em, withdrawingRoleOnlyBucho, "ADMIN", soccer, null);
            em.createNativeQuery("UPDATE users SET status = 'FROZEN' WHERE id = :id")
                    .setParameter("id", frozenRoleOnlyBucho).executeUpdate();
            em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", withdrawingRoleOnlyBucho).executeUpdate();
        });
        soccerFolder = folder("TEAM", "team_id", soccer, bucho, null, null, false);
        soccerSub = folder("TEAM", "team_id", soccer, bucho, soccerFolder, null, false);
        privateFolder = folder("TEAM", "team_id", privateSoccer, privBucho, null, null, false);
        privateSub = folder("TEAM", "team_id", privateSoccer, privBucho, privateFolder, null, false);
        orgFolder = folder("ORGANIZATION", "organization_id", org, orgAdmin, null, null, false);
        orgSub = folder("ORGANIZATION", "organization_id", org, orgAdmin, orgFolder, null, false);
        baseballFolder = folder("TEAM", "team_id", baseball, yakyuBucho, null, null, false);
        soccerSubscription = subscription("TEAM", soccer);
        privateSubscription = subscription("TEAM", privateSoccer);
        orgSubscription = subscription("ORGANIZATION", org);
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM file_permissions WHERE id > ?", permissionIdFloor);
        for (Long folderId : folders) {
            String files = "SELECT id FROM shared_files WHERE folder_id = " + folderId;
            jdbc.update("DELETE FROM shared_file_tags WHERE file_id IN (" + files + ")");
            jdbc.update("DELETE FROM shared_file_comments WHERE file_id IN (" + files + ")");
            jdbc.update("DELETE FROM shared_file_stars WHERE file_id IN (" + files + ")");
            jdbc.update("DELETE FROM shared_file_versions WHERE file_id IN (" + files + ")");
            jdbc.update("DELETE FROM storage_acls WHERE parent_content_reference_type = 'SHARED_FOLDER' "
                    + "AND parent_content_reference_key = ?", folderId.toString());
        }
        // 子フォルダ → 親フォルダの順に消す（作った順の逆）
        for (int i = folders.size() - 1; i >= 0; i--) {
            jdbc.update("DELETE FROM shared_files WHERE folder_id = ?", folders.get(i));
            jdbc.update("DELETE FROM shared_folders WHERE id = ?", folders.get(i));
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
        for (Long id : organizations) {
            jdbc.update("DELETE FROM organizations WHERE id = ?", id);
        }
    }

    // ── AC-1／AC-2 公開チーム・組織のロールだけの管理者（ファイル起点） ─────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-1a／AC-2a ファイル詳細: ロールだけの管理者は 200 で、本文（業務項目）が在籍ありの同ロールと同一")
    void ac01a_fileDetail(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        assertSameSuccess(() -> get("/api/v1/files/{id}", fileId), w, "ファイル詳細");
        assertThat(data(http(get("/api/v1/files/{id}", fileId), w.memberAdmin())).path("id").asLong())
                .as("前提: 対象ファイルの詳細").isEqualTo(fileId);
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-1b／AC-2b ダウンロード URL: ロールだけの管理者は 200 で URL が非空、有効期間は在籍ありの同ロールと同じ 900 秒")
    void ac01b_downloadUrl(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        MvcResult base = http(get("/api/v1/files/{id}/download-url", fileId), w.memberAdmin());
        assertThat(outcome(base)).as("前提: 在籍ありの管理者は 200").isEqualTo("200");
        MvcResult got = http(get("/api/v1/files/{id}/download-url", fileId), w.roleOnly());
        assertThat(outcome(got)).as("ロールだけの管理者").isEqualTo("200");
        assertThat(data(got).path("downloadUrl").asText("")).as("URL").isNotBlank();
        assertThat(data(got).path("expiresInSeconds").asLong()).as("有効期間")
                .isEqualTo(data(base).path("expiresInSeconds").asLong()).isEqualTo(DOWNLOAD_TTL_SECONDS);
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-1c／AC-2c コメント一覧: ロールだけの管理者は 200 で、可視 ID 集合と本文が在籍ありの同ロールと同一")
    void ac01c_listComments(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        long commentId = comment(fileId, w.author(), "1446 既存コメント");
        assertSameSuccess(() -> get("/api/v1/files/{id}/comments", fileId), w, "コメント一覧");
        assertThat(ids(http(get("/api/v1/files/{id}/comments", fileId), w.roleOnly()))).as("可視 ID 集合")
                .containsExactly(commentId);
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-1d／AC-2d コメント投稿: ロールだけの管理者は 201 で、本文・投稿者本人が応答と DB に残り、行が 1 件増える")
    void ac01d_createComment(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        long before = count("SELECT COUNT(*) FROM shared_file_comments WHERE file_id = ?", fileId);
        MvcResult got = http(json(post("/api/v1/files/{id}/comments", fileId), Map.of("body", "1446 管理者のコメント")),
                w.roleOnly());
        assertThat(outcome(got)).as("ロールだけの管理者のコメント投稿").isEqualTo("201");
        assertThat(data(got).path("body").asText()).isEqualTo("1446 管理者のコメント");
        assertThat(data(got).path("userId").asLong()).as("投稿者本人").isEqualTo(w.roleOnly());
        assertThat(count("SELECT COUNT(*) FROM shared_file_comments WHERE file_id = ?", fileId)).as("行数増分")
                .isEqualTo(before + 1);
        assertThat(count("SELECT COUNT(*) FROM shared_file_comments WHERE file_id = ? AND user_id = ? AND body = ?",
                fileId, w.roleOnly(), "1446 管理者のコメント")).as("DB の投稿者・本文").isEqualTo(1);
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-1e／AC-2e 版の一覧・版の詳細: ロールだけの管理者は 200 で、本文が在籍ありの同ロールと同一")
    void ac01e_versions(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        assertSameSuccess(() -> get("/api/v1/files/{id}/versions", fileId), w, "版の一覧");
        assertSameSuccess(() -> get("/api/v1/files/{id}/versions/{n}", fileId, 1), w, "版の詳細");
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-1f／AC-2f 版の追加: ロールだけの管理者は 201 で、投稿者本人・版番号 +1・現行版が新しい版になる（書き込みの既存契約）")
    void ac01f_createVersion(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        String key = pending(w.roleOnly(), w.aclScope(), w.folderId());
        MvcResult got = http(json(post("/api/v1/files/{id}/versions", fileId), versionBody(key)), w.roleOnly());
        assertThat(outcome(got)).as("ロールだけの管理者の版の追加").isEqualTo("201");
        assertThat(data(got).path("uploadedBy").asLong()).as("投稿者本人").isEqualTo(w.roleOnly());
        assertThat(data(got).path("versionNumber").asInt()).as("版番号").isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM shared_file_versions WHERE file_id = ?", fileId)).as("版の行数").isEqualTo(2);
        assertThat(count("SELECT current_version FROM shared_files WHERE id = ?", fileId)).as("current_version").isEqualTo(2);
        assertThat(jdbc.queryForObject("SELECT file_key FROM shared_files WHERE id = ?", String.class, fileId))
                .as("現行版のキー").isEqualTo(key);
    }

    // ── AC-1／AC-2 フォルダ起点 ────────────────────────────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-1g／AC-2g フォルダ詳細: ロールだけの管理者は 200 で、サブフォルダ・ファイルの ID 集合と本文が在籍ありの同ロールと同一")
    void ac01g_folderDetail(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        assertSameSuccess(() -> get("/api/v1/files/folders/{id}", w.folderId()), w, "フォルダ詳細");
        JsonNode detail = data(http(get("/api/v1/files/folders/{id}", w.folderId()), w.memberAdmin()));
        assertThat(idsOf(detail.path("files"))).as("前提: ファイルの ID 集合").containsExactly(fileId);
        assertThat(idsOf(detail.path("subfolders"))).as("前提: サブフォルダの ID 集合").containsExactly(w.subFolderId());
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-1h／AC-2h ファイル一覧（/files?folderId）: ロールだけの管理者は 200 で、可視 ID 集合・総件数・本文が在籍ありの同ロールと同一")
    void ac01h_listFiles(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long a = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        long b = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        assertSameSuccess(() -> listFiles(w.folderId(), 0, 20), w, "ファイル一覧");
        MvcResult base = http(listFiles(w.folderId(), 0, 20), w.memberAdmin());
        assertThat(ids(base)).as("前提: 可視 ID 集合").containsExactlyInAnyOrder(a, b);
        assertThat(meta(base).path("total").asLong()).as("前提: 総件数").isEqualTo(2);
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-1i／AC-2i フォルダ一覧（/files/folders?scope_type&scope_id&parent_id）: ロールだけの管理者は 200 で、ID 集合と本文が在籍ありの同ロールと同一")
    void ac01i_listFoldersByParent(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        assertSameSuccess(() -> listFolders(w.scopeType(), w.scopeId(), w.folderId()), w, "親フォルダ指定のフォルダ一覧");
        assertThat(ids(http(listFolders(w.scopeType(), w.scopeId(), w.folderId()), w.memberAdmin())))
                .as("前提: サブフォルダの ID 集合").containsExactly(w.subFolderId());
    }

    // ── AC-3 最低可視ロール ────────────────────────────────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-3a 最低可視ロールがフォルダ・ファイルとも null: 全閲覧経路でロールだけの管理者の応答が在籍ありの同ロールと status・code・本文まで一致")
    void ac03a_minRoleNull(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long folderId = folder(w, null, false);
        long fileId = file(folderId, w.memberAdmin(), w.aclScope(), null, false);
        assertSameAsMemberAdminOnAllRoutes(w, folderId, fileId, true);
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-3b 最低可視ロールのフォルダ継承（フォルダ ADMINS_AND_ABOVE・ファイル null）: ロールだけの管理者の応答が在籍ありの同ロールと一致")
    void ac03b_minRoleInherited(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long folderId = folder(w, "ADMINS_AND_ABOVE", false);
        long fileId = file(folderId, w.memberAdmin(), w.aclScope(), null, false);
        assertSameAsMemberAdminOnAllRoutes(w, folderId, fileId, false);
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-3c 最低可視ロールのファイル上書き（フォルダ null・ファイル ADMINS_AND_ABOVE／フォルダ ADMINS_AND_ABOVE・ファイル MEMBERS_AND_ABOVE）:"
            + " ロールだけの管理者の応答が在籍ありの同ロールと一致")
    void ac03c_minRoleOverridden(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long open = folder(w, null, false);
        long strictFile = file(open, w.memberAdmin(), w.aclScope(), "ADMINS_AND_ABOVE", false);
        assertSameAsMemberAdminOnAllRoutes(w, open, strictFile, false);
        long strict = folder(w, "ADMINS_AND_ABOVE", false);
        long looseFile = file(strict, w.memberAdmin(), w.aclScope(), "MEMBERS_AND_ABOVE", false);
        assertSameAsMemberAdminOnAllRoutes(w, strict, looseFile, false);
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-3d 一覧の可視 ID 集合・総件数・総ページ数: 最低可視ロールの混在するフォルダで、ロールだけの管理者は在籍ありの同ロールと全ページ一致")
    void ac03d_listVisibility(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long folderId = folder(w, null, false);
        for (String level : new String[]{null, "SUPPORTERS_AND_ABOVE", "MEMBERS_AND_ABOVE", "ADMINS_AND_ABOVE", "ADMINS_AND_ABOVE"}) {
            file(folderId, w.memberAdmin(), w.aclScope(), level, false);
        }
        SoftAssertions soft = new SoftAssertions();
        for (int page = 0; page < 3; page++) {
            MvcResult base = http(listFiles(folderId, page, 2), w.memberAdmin());
            soft.assertThat(outcome(base)).as("前提: 在籍ありの管理者 page=" + page).isEqualTo("200");
            MvcResult got = http(listFiles(folderId, page, 2), w.roleOnly());
            soft.assertThat(outcome(got)).as("ロールだけの管理者 page=" + page).isEqualTo("200");
            soft.assertThat(ids(got)).as("可視 ID 集合 page=" + page).isEqualTo(ids(base));
            soft.assertThat(meta(got).path("total").asLong()).as("総件数 page=" + page).isEqualTo(meta(base).path("total").asLong());
            soft.assertThat(meta(got).path("totalPages").asInt()).as("総ページ数 page=" + page)
                    .isEqualTo(meta(base).path("totalPages").asInt());
        }
        MvcResult detailBase = http(get("/api/v1/files/folders/{id}", folderId), w.memberAdmin());
        MvcResult detail = http(get("/api/v1/files/folders/{id}", folderId), w.roleOnly());
        soft.assertThat(outcome(detail)).as("フォルダ詳細").isEqualTo("200");
        soft.assertThat(idsOf(data(detail).path("files"))).as("フォルダ詳細のファイル ID 集合")
                .isEqualTo(idsOf(data(detailBase).path("files")));
        soft.assertAll();
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("privateTeam")
    @DisplayName("AC-3e 非公開チームの元管理者は、管理者限定のファイルでも不在ファイルと同一の 404 FILE_SHARING_002（403 に変わらない）")
    void ac03e_privateFormerAdminStays404(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), "ADMINS_AND_ABOVE", false);
        String absent = fingerprint(http(get("/api/v1/files/{id}", absentId()), w.roleOnly()));
        assertThat(absent).as("前提: 不在ファイル").startsWith(FILE_NOT_FOUND);
        SoftAssertions soft = new SoftAssertions();
        for (String path : fileViewPaths()) {
            soft.assertThat(fingerprint(http(get(path, fileId), w.roleOnly()))).as(path)
                    .isEqualTo(fingerprint(http(get(path, absentId()), w.roleOnly())))
                    .isEqualTo(fingerprint(http(get(path, fileId), sato)));
        }
        soft.assertAll();
    }

    // ── AC-4 ダウンロード禁止 ─────────────────────────────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-4a フォルダがダウンロード禁止: ロールだけの管理者は 403 FILE_SHARING_017 で URL を返さない（在籍ありの同ロールと同一）")
    void ac04a_folderDownloadDisabled(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long folderId = folder(w, null, true);
        long fileId = file(folderId, w.memberAdmin(), w.aclScope(), null, false);
        assertDownloadDisabled(w, fileId);
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-4b ファイルがダウンロード禁止: ロールだけの管理者は 403 FILE_SHARING_017 で URL を返さない（在籍ありの同ロールと同一）")
    void ac04b_fileDownloadDisabled(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, true);
        assertDownloadDisabled(w, fileId);
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("privateTeam")
    @DisplayName("AC-4c ダウンロード禁止ファイル: 非公開チームの元管理者・部外者は不在ファイルと同一の 404 FILE_SHARING_002 で URL を返さない")
    void ac04c_downloadDisabledConcealed(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, true);
        String absent = fingerprint(http(get("/api/v1/files/{id}/download-url", absentId()), sato));
        assertThat(absent).as("前提: 不在ファイル").startsWith(FILE_NOT_FOUND);
        assertThat(outcome(http(get("/api/v1/files/{id}/download-url", fileId), w.memberAdmin())))
                .as("前提: 在籍ありの管理者は禁止の 403").isEqualTo(DOWNLOAD_DISABLED);
        for (Long actor : List.of(w.roleOnly(), sato)) {
            MvcResult got = http(get("/api/v1/files/{id}/download-url", fileId), actor);
            assertThat(fingerprint(got)).isEqualTo(absent);
            assertThat(got.getResponse().getContentAsString()).doesNotContain("downloadUrl");
        }
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-4d 現行版の行が無い・現行版のキーが食い違う: ロールだけの管理者も在籍ありの同ロールも不在ファイルと同一の 404 FILE_SHARING_002 で URL を返さない")
    void ac04d_currentVersionMissing(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long noCurrent = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        jdbc.update("UPDATE shared_files SET current_version = 2 WHERE id = ?", noCurrent);
        long mismatched = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        jdbc.update("UPDATE shared_file_versions SET file_key = CONCAT(file_key, '.old') WHERE file_id = ?", mismatched);
        String absent = fingerprint(http(get("/api/v1/files/{id}/download-url", absentId()), w.memberAdmin()));
        assertThat(absent).as("前提: 不在ファイル").startsWith(FILE_NOT_FOUND);
        SoftAssertions soft = new SoftAssertions();
        for (long fileId : new long[]{noCurrent, mismatched}) {
            for (Long actor : List.of(w.memberAdmin(), w.roleOnly())) {
                MvcResult got = http(get("/api/v1/files/{id}/download-url", fileId), actor);
                soft.assertThat(fingerprint(got)).as("file=" + fileId + " actor=" + actor).isEqualTo(absent);
                soft.assertThat(got.getResponse().getContentAsString()).doesNotContain("downloadUrl");
            }
        }
        soft.assertAll();
    }

    // ── AC-5 部外者の応答不変 ─────────────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = Scope.class, names = {"PUBLIC_TEAM", "ORGANIZATION"})
    @DisplayName("AC-5 佐藤さん・野球部の部長・別組織の ADMIN・チームロールの無い SYSTEM_ADMIN の応答（ファイル起点は不在 ID と同一の 404 FILE_SHARING_002、"
            + "フォルダ起点も不在 ID と同一の 404 FILE_SHARING_001〔CMP-261222-1959〕）で DB も変わらない")
    void ac05_outsidersUnchanged(Scope scope) throws Exception {
        World w = world(scope, Role.ADMIN);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        comment(fileId, w.author(), "1446 既存コメント");
        String before = snapshot();
        Map<String, Long> outsiders = personas("どこにも所属しない佐藤さん", sato, "野球部の部長", yakyuBucho,
                "別の組織の ADMIN", otherOrgAdmin, "チームロールの無い SYSTEM_ADMIN", sysadmin);
        SoftAssertions soft = new SoftAssertions();
        for (Map.Entry<String, Long> e : outsiders.entrySet()) {
            for (String path : fileViewPaths()) {
                soft.assertThat(fingerprint(http(get(path, fileId), e.getValue()))).as(e.getKey() + " " + path)
                        .isEqualTo(fingerprint(http(get(path, absentId()), e.getValue()))).startsWith(FILE_NOT_FOUND);
            }
            soft.assertThat(fingerprint(http(json(post("/api/v1/files/{id}/comments", fileId), Map.of("body", "乗っ取り")),
                    e.getValue()))).as(e.getKey() + " コメント投稿")
                    .isEqualTo(fingerprint(http(json(post("/api/v1/files/{id}/comments", absentId()),
                            Map.of("body", "乗っ取り")), e.getValue())));
            // CMP-261222-1959: フォルダ起点も不在フォルダと status・code・message が一致する（旧 403 COMMON_002）
            List<MockHttpServletRequestBuilder> real = folderViewRequests(w, w.folderId());
            List<MockHttpServletRequestBuilder> absent = folderViewRequests(w, absentId());
            for (int i = 0; i < real.size(); i++) {
                String absentFingerprint = fingerprint(http(absent.get(i), e.getValue()));
                soft.assertThat(fingerprint(http(real.get(i), e.getValue()))).as(e.getKey() + " フォルダ起点 " + i)
                        .isEqualTo(absentFingerprint).startsWith(FOLDER_NOT_FOUND);
            }
        }
        soft.assertThat(snapshot()).as("DB 不変").isEqualTo(before);
        soft.assertAll();
    }

    // ── AC-6 非公開チームの元管理者 ───────────────────────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("privateTeam")
    @DisplayName("AC-6a 非公開チーム: 元管理者（ロールだけ）は閲覧の全経路で佐藤さんと status・code・message が一致。在籍ありの管理者は 200")
    void ac06a_privateViewSameAsOutsider(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        SoftAssertions soft = new SoftAssertions();
        for (String path : fileViewPaths()) {
            soft.assertThat(outcome(http(get(path, fileId), w.memberAdmin()))).as("在籍ありの管理者 " + path).isEqualTo("200");
            String outsider = fingerprint(http(get(path, fileId), sato));
            soft.assertThat(outsider).as("前提: 佐藤さん " + path).startsWith(FILE_NOT_FOUND);
            soft.assertThat(fingerprint(http(get(path, fileId), w.roleOnly()))).as("元管理者 " + path).isEqualTo(outsider);
        }
        for (MockHttpServletRequestBuilder request : folderViewRequests(w, w.folderId())) {
            soft.assertThat(outcome(http(request, w.memberAdmin()))).as("在籍ありの管理者 フォルダ起点").isEqualTo("200");
        }
        List<MockHttpServletRequestBuilder> outsiderRequests = folderViewRequests(w, w.folderId());
        List<MockHttpServletRequestBuilder> formerRequests = folderViewRequests(w, w.folderId());
        List<MockHttpServletRequestBuilder> absentRequests = folderViewRequests(w, absentId());
        for (int i = 0; i < outsiderRequests.size(); i++) {
            String outsider = fingerprint(http(outsiderRequests.get(i), sato));
            // CMP-261222-1959: 佐藤さん・元管理者・不在フォルダの三者一致（旧 403 COMMON_002 の二者一致）
            soft.assertThat(outsider).as("前提: 佐藤さん フォルダ起点 " + i).startsWith(FOLDER_NOT_FOUND)
                    .isEqualTo(fingerprint(http(absentRequests.get(i), w.roleOnly())));
            soft.assertThat(fingerprint(http(formerRequests.get(i), w.roleOnly()))).as("元管理者 フォルダ起点 " + i)
                    .isEqualTo(outsider);
        }
        soft.assertAll();
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("privateTeam")
    @DisplayName("AC-6b 非公開チーム: 元管理者のコメント投稿は佐藤さんと同じ 404 FILE_SHARING_002 で、行が増えない")
    void ac06b_privateCommentRejected(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        String before = snapshot();
        String outsider = fingerprint(http(json(post("/api/v1/files/{id}/comments", fileId), Map.of("body", "x")), sato));
        assertThat(outsider).as("前提: 佐藤さん").startsWith(FILE_NOT_FOUND);
        assertThat(fingerprint(http(json(post("/api/v1/files/{id}/comments", fileId), Map.of("body", "元部長のコメント")),
                w.roleOnly()))).isEqualTo(outsider);
        assertThat(snapshot()).as("コメントの行は増えない").isEqualTo(before);
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("privateTeam")
    @DisplayName("AC-6c（CMP-261224-2206 AC-5）非公開チーム: 元管理者の版の追加は、有効な pending があっても佐藤さん・不在ファイルと同じ"
            + " 404 FILE_SHARING_002 で、current_version は 1 のまま、版も増えず、pending は claim されない")
    void ac06c_privateVersionWriteRejected(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        String key = pending(w.roleOnly(), w.aclScope(), w.folderId());
        String outsider = fingerprint(http(json(post("/api/v1/files/{id}/versions", fileId), versionBody(key)), sato));
        String absent = fingerprint(http(json(post("/api/v1/files/{id}/versions", absentId()), versionBody(key)), w.roleOnly()));
        assertThat(outsider).as("前提: 佐藤さん").startsWith(FILE_NOT_FOUND);
        assertThat(absent).as("前提: 不在ファイル").isEqualTo(outsider);
        MvcResult got = http(json(post("/api/v1/files/{id}/versions", fileId), versionBody(key)), w.roleOnly());
        assertThat(fingerprint(got)).as("元管理者の版の追加").isEqualTo(outsider);
        assertThat(count("SELECT current_version FROM shared_files WHERE id = ?", fileId)).as("current_version").isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM shared_file_versions WHERE file_id = ?", fileId)).as("版の行数").isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT status FROM storage_acls WHERE file_key = ?", String.class, key))
                .as("pending は claim されない").isEqualTo("PENDING");
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("privateTeam")
    @DisplayName("AC-6d（Q2）非公開チーム: 元管理者の付帯機能（タグ一覧・付与・削除、スター付与・解除、コメント更新・削除、権限の一覧・付与・削除）は"
            + "佐藤さんと同じ 404 で DB が変わらない")
    void ac06d_privateAuxSameAsOutsider(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        long othersTag = tag(fileId, "1446 他人のタグ", w.author());
        long othersComment = comment(fileId, w.author(), "1446 他人のコメント");
        long ownComment = comment(fileId, w.roleOnly(), "1446 元部長が在籍中に書いたコメント");
        insert("INSERT INTO shared_file_stars (file_id, user_id, created_at) VALUES (" + fileId + ", " + w.roleOnly()
                + ", NOW(6))");
        long filePermission = permission("FILE", fileId, w.author());
        long folderPermission = permission("FOLDER", w.folderId(), w.author());

        Map<String, Supplier<MockHttpServletRequestBuilder>> ops = new LinkedHashMap<>();
        ops.put("タグ一覧", () -> get("/api/v1/files/{id}/tags", fileId));
        ops.put("タグ付与", () -> json(post("/api/v1/files/{id}/tags", fileId), Map.of("tagName", "元部長のタグ")));
        ops.put("他人のタグ削除", () -> delete("/api/v1/files/{id}/tags/{tagId}", fileId, othersTag));
        ops.put("スター付与", () -> post("/api/v1/files/{id}/stars", fileId));
        ops.put("スター解除", () -> delete("/api/v1/files/{id}/stars", fileId));
        ops.put("自分のコメント更新", () -> json(patch("/api/v1/files/{id}/comments/{cid}", fileId, ownComment),
                Map.of("body", "書き換え")));
        ops.put("自分のコメント削除", () -> delete("/api/v1/files/{id}/comments/{cid}", fileId, ownComment));
        ops.put("他人のコメント削除", () -> delete("/api/v1/files/{id}/comments/{cid}", fileId, othersComment));
        ops.put("権限一覧 FILE", () -> listPermissions("FILE", fileId));
        ops.put("権限一覧 FOLDER", () -> listPermissions("FOLDER", w.folderId()));
        ops.put("権限付与 FILE", () -> json(post("/api/v1/file-permissions"), permissionBody("FILE", fileId, sato)));
        ops.put("権限付与 FOLDER", () -> json(post("/api/v1/file-permissions"), permissionBody("FOLDER", w.folderId(), sato)));
        ops.put("権限削除 FILE", () -> delete("/api/v1/file-permissions/{id}", filePermission));
        ops.put("権限削除 FOLDER", () -> delete("/api/v1/file-permissions/{id}", folderPermission));

        String before = snapshot();
        SoftAssertions soft = new SoftAssertions();
        for (Map.Entry<String, Supplier<MockHttpServletRequestBuilder>> op : ops.entrySet()) {
            String outsider = fingerprint(http(op.getValue().get(), sato));
            soft.assertThat(outsider).as("前提: 佐藤さん " + op.getKey()).startsWith("404 ");
            soft.assertThat(fingerprint(http(op.getValue().get(), w.roleOnly()))).as("元管理者 " + op.getKey())
                    .isEqualTo(outsider);
        }
        soft.assertThat(snapshot()).as("タグ・スター・コメント・権限の行は変わらない").isEqualTo(before);
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-6e（CMP-261224-2206 Q3）非公開チーム: SYSTEM_ADMIN を兼ねる元部長（在籍なし・ロールだけの ADMIN）の付帯機能は、"
            + "管理者判定（canWriteFiles）を通る GET の権限一覧（FILE・FOLDER）を含めて、佐藤さん・不在 ID と status・code・message が"
            + "一致し、DB が変わらない")
    void ac06e_privateSysadminFormerAuxSameAsOutsider() throws Exception {
        World w = world(Scope.PRIVATE_TEAM, Role.ADMIN);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        long othersTag = tag(fileId, "2206 他人のタグ", w.author());
        long othersComment = comment(fileId, w.author(), "2206 他人のコメント");
        long ownComment = comment(fileId, privSysadminBucho, "2206 元部長が在籍中に書いたコメント");
        insert("INSERT INTO shared_file_stars (file_id, user_id, created_at) VALUES (" + fileId + ", " + privSysadminBucho
                + ", NOW(6))");
        long filePermission = permission("FILE", fileId, w.author());
        long folderPermission = permission("FOLDER", w.folderId(), w.author());
        long absent = absentId();

        // 前提: GET の閲覧（区分 (a)）では SYSTEM_ADMIN の免除が効き、元部長はタグ一覧を見られる。
        // 下の権限一覧（GET）の 404 は閲覧の前段ではなく、管理者判定（区分 (b)。免除なし）で落ちている
        MvcResult tagList = http(get("/api/v1/files/{id}/tags", fileId), privSysadminBucho);
        assertThat(outcome(tagList)).as("前提: GET のタグ一覧は免除で 200").isEqualTo("200");
        assertThat(ids(tagList)).as("前提: タグの ID 集合").containsExactly(othersTag);
        assertThat(outcome(http(listPermissions("FILE", fileId), privBucho))).as("前提: 在籍ありの部長の権限一覧 FILE")
                .isEqualTo("200");
        assertThat(outcome(http(listPermissions("FOLDER", w.folderId()), privBucho))).as("前提: 在籍ありの部長の権限一覧 FOLDER")
                .isEqualTo("200");

        // 経路名 → {対象, 不在 ID}
        Map<String, List<Supplier<MockHttpServletRequestBuilder>>> ops = new LinkedHashMap<>();
        ops.put("権限一覧 FILE（GET）", List.of(() -> listPermissions("FILE", fileId), () -> listPermissions("FILE", absent)));
        ops.put("権限一覧 FOLDER（GET）", List.of(() -> listPermissions("FOLDER", w.folderId()),
                () -> listPermissions("FOLDER", absent)));
        ops.put("タグ付与", List.of(() -> json(post("/api/v1/files/{id}/tags", fileId), Map.of("tagName", "元部長のタグ")),
                () -> json(post("/api/v1/files/{id}/tags", absent), Map.of("tagName", "元部長のタグ"))));
        ops.put("他人のタグ削除", List.of(() -> delete("/api/v1/files/{id}/tags/{tagId}", fileId, othersTag),
                () -> delete("/api/v1/files/{id}/tags/{tagId}", absent, othersTag)));
        ops.put("スター付与", List.of(() -> post("/api/v1/files/{id}/stars", fileId),
                () -> post("/api/v1/files/{id}/stars", absent)));
        ops.put("スター解除", List.of(() -> delete("/api/v1/files/{id}/stars", fileId),
                () -> delete("/api/v1/files/{id}/stars", absent)));
        ops.put("自分のコメント更新", List.of(() -> json(patch("/api/v1/files/{id}/comments/{cid}", fileId, ownComment),
                Map.of("body", "書き換え")), () -> json(patch("/api/v1/files/{id}/comments/{cid}", absent, ownComment),
                Map.of("body", "書き換え"))));
        ops.put("自分のコメント削除", List.of(() -> delete("/api/v1/files/{id}/comments/{cid}", fileId, ownComment),
                () -> delete("/api/v1/files/{id}/comments/{cid}", absent, ownComment)));
        ops.put("他人のコメント削除", List.of(() -> delete("/api/v1/files/{id}/comments/{cid}", fileId, othersComment),
                () -> delete("/api/v1/files/{id}/comments/{cid}", absent, othersComment)));
        ops.put("権限付与 FILE", List.of(() -> json(post("/api/v1/file-permissions"), permissionBody("FILE", fileId, sato)),
                () -> json(post("/api/v1/file-permissions"), permissionBody("FILE", absent, sato))));
        ops.put("権限付与 FOLDER", List.of(() -> json(post("/api/v1/file-permissions"),
                permissionBody("FOLDER", w.folderId(), sato)),
                () -> json(post("/api/v1/file-permissions"), permissionBody("FOLDER", absent, sato))));
        ops.put("権限削除 FILE", List.of(() -> delete("/api/v1/file-permissions/{id}", filePermission),
                () -> delete("/api/v1/file-permissions/{id}", absent)));
        ops.put("権限削除 FOLDER", List.of(() -> delete("/api/v1/file-permissions/{id}", folderPermission),
                () -> delete("/api/v1/file-permissions/{id}", absent)));

        String before = snapshot();
        SoftAssertions soft = new SoftAssertions();
        for (Map.Entry<String, List<Supplier<MockHttpServletRequestBuilder>>> op : ops.entrySet()) {
            String outsider = fingerprint(http(op.getValue().get(0).get(), sato));
            soft.assertThat(outsider).as("前提: 佐藤さん " + op.getKey()).startsWith("404 ");
            soft.assertThat(fingerprint(http(op.getValue().get(1).get(), privSysadminBucho))).as("不在 ID " + op.getKey())
                    .isEqualTo(outsider);
            MvcResult got = http(op.getValue().get(0).get(), privSysadminBucho);
            soft.assertThat(fingerprint(got)).as("SYSTEM_ADMIN を兼ねる元部長 " + op.getKey()).isEqualTo(outsider);
            soft.assertThat(got.getResponse().getContentAsString()).as("中身を返さない " + op.getKey())
                    .doesNotContain("\"data\"");
        }
        soft.assertThat(snapshot()).as("タグ・スター・コメント・権限の行は変わらない").isEqualTo(before);
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-6e 回帰（CMP-261224-2206）公開チーム: SYSTEM_ADMIN を兼ねる在籍の無いロールだけの部長は、付帯機能（権限一覧 FILE・FOLDER、"
            + "タグ付与・他人のタグ削除、スター付与・解除、他人のコメント削除、権限付与・削除）を従来どおり使える")
    void ac06e_publicSysadminRoleOnlyAuxUnchanged() throws Exception {
        World w = world(Scope.PUBLIC_TEAM, Role.ADMIN);
        Long actor = pubSysadminRoleOnlyBucho;
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        long othersTag = tag(fileId, "2206 他人のタグ", w.author());
        long othersComment = comment(fileId, w.author(), "2206 他人のコメント");
        long filePermission = permission("FILE", fileId, w.author());
        long folderPermission = permission("FOLDER", w.folderId(), w.author());

        MvcResult fileList = http(listPermissions("FILE", fileId), actor);
        assertThat(outcome(fileList)).as("権限一覧 FILE").isEqualTo("200");
        assertThat(ids(fileList)).as("権限一覧 FILE の ID 集合").containsExactly(filePermission);
        MvcResult folderList = http(listPermissions("FOLDER", w.folderId()), actor);
        assertThat(outcome(folderList)).as("権限一覧 FOLDER").isEqualTo("200");
        assertThat(ids(folderList)).as("権限一覧 FOLDER の ID 集合").containsExactly(folderPermission);

        assertThat(outcome(http(json(post("/api/v1/files/{id}/tags", fileId), Map.of("tagName", "2206 部長のタグ")), actor)))
                .as("タグ付与").isEqualTo("201");
        assertThat(count("SELECT COUNT(*) FROM shared_file_tags WHERE file_id = ? AND user_id = ?", fileId, actor))
                .as("タグが付く").isEqualTo(1);
        assertThat(outcome(http(delete("/api/v1/files/{id}/tags/{tagId}", fileId, othersTag), actor))).as("他人のタグ削除")
                .isEqualTo("204");
        assertThat(count("SELECT COUNT(*) FROM shared_file_tags WHERE id = ?", othersTag)).as("他人のタグが消える").isZero();
        assertThat(outcome(http(post("/api/v1/files/{id}/stars", fileId), actor))).as("スター付与").isEqualTo("201");
        assertThat(count("SELECT COUNT(*) FROM shared_file_stars WHERE file_id = ? AND user_id = ?", fileId, actor))
                .as("スター行ができる").isEqualTo(1);
        assertThat(outcome(http(delete("/api/v1/files/{id}/stars", fileId), actor))).as("スター解除").isEqualTo("204");
        assertThat(count("SELECT COUNT(*) FROM shared_file_stars WHERE file_id = ? AND user_id = ?", fileId, actor))
                .as("スター行が消える").isZero();
        assertThat(outcome(http(delete("/api/v1/files/{id}/comments/{cid}", fileId, othersComment), actor)))
                .as("他人のコメント削除").isEqualTo("204");
        assertThat(count("SELECT COUNT(*) FROM shared_file_comments WHERE id = ? AND deleted_at IS NOT NULL", othersComment))
                .as("他人のコメントが論理削除される").isEqualTo(1);
        long rowsBefore = count("SELECT COUNT(*) FROM file_permissions WHERE id > ?", permissionIdFloor);
        assertThat(outcome(http(json(post("/api/v1/file-permissions"), permissionBody("FILE", fileId, sato)), actor)))
                .as("権限付与 FILE").isEqualTo("201");
        assertThat(count("SELECT COUNT(*) FROM file_permissions WHERE id > ?", permissionIdFloor)).as("権限の行が 1 件増える")
                .isEqualTo(rowsBefore + 1);
        assertThat(outcome(http(delete("/api/v1/file-permissions/{id}", folderPermission), actor))).as("権限削除 FOLDER")
                .isEqualTo("204");
        assertThat(count("SELECT COUNT(*) FROM file_permissions WHERE id = ?", folderPermission)).as("権限の行が消える").isZero();
    }

    // ── AC-7 凍結・退会猶予中 ─────────────────────────────────────────────

    @Test
    @DisplayName("AC-7 公開チームのロールだけの部長が凍結中・退会猶予中なら、閲覧の全経路で佐藤さんと同じ応答")
    void ac07_frozenOrWithdrawing() throws Exception {
        World w = world(Scope.PUBLIC_TEAM, Role.ADMIN);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        SoftAssertions soft = new SoftAssertions();
        for (Long actor : List.of(frozenRoleOnlyBucho, withdrawingRoleOnlyBucho)) {
            for (String path : fileViewPaths()) {
                soft.assertThat(fingerprint(http(get(path, fileId), actor))).as(actor + " " + path)
                        .isEqualTo(fingerprint(http(get(path, fileId), sato)));
            }
            List<MockHttpServletRequestBuilder> a = folderViewRequests(w, w.folderId());
            List<MockHttpServletRequestBuilder> b = folderViewRequests(w, w.folderId());
            for (int i = 0; i < a.size(); i++) {
                soft.assertThat(fingerprint(http(a.get(i), actor))).as(actor + " フォルダ起点 " + i)
                        .isEqualTo(fingerprint(http(b.get(i), sato)));
            }
        }
        soft.assertAll();
    }

    // ── AC-10 性能 ─────────────────────────────────────────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-10 フォルダ詳細で今回足す管理者判定の照会回数は件数に比例しない: サブフォルダ・ファイル 1 件→10 件の SQL 増分が、"
            + "ロールだけの管理者と在籍ありの同ロールで同じで、どちらも既存の countByFolderId の N+1 の分（9 本）以下")
    void ac10_queryCount(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long one = folder(w, null, false);
        long ten = folder(w, null, false);
        for (int i = 0; i < 1; i++) {
            subFolder(w, one);
            plainFile(one, w.memberAdmin());
        }
        for (int i = 0; i < 10; i++) {
            subFolder(w, ten);
            plainFile(ten, w.memberAdmin());
        }
        long memberGrowth = measure(get("/api/v1/files/folders/{id}", ten), w.memberAdmin())
                - measure(get("/api/v1/files/folders/{id}", one), w.memberAdmin());
        long roleOnlyGrowth = measure(get("/api/v1/files/folders/{id}", ten), w.roleOnly())
                - measure(get("/api/v1/files/folders/{id}", one), w.roleOnly());
        assertThat(roleOnlyGrowth).as("1→10 件の SQL 増分（ロールだけの管理者）は在籍ありの同ロールと同じ（在籍ありの増分=%d）",
                memberGrowth).isEqualTo(memberGrowth);
        // 両者に共通して管理者判定・親チーム上限判定が件数分走る回帰（子ごとの isScopeAdminForView 等）は、一致だけでは見えない。
        // 増分の上限は既存の N+1 の分だけ: SharedFolderQueryService#getFolderDetail のサブフォルダごとの countByFolderId が
        // 1→10 件で 9 本増える（ファイルの表示名は一括解決で件数に比例しない）。これを超える増分は今回足した判定が件数に比例している。
        assertThat(memberGrowth).as("在籍ありの管理者の SQL 増分は既存の N+1（%d 本）以下", EXISTING_N_PLUS_ONE_GROWTH)
                .isLessThanOrEqualTo(EXISTING_N_PLUS_ONE_GROWTH);
        assertThat(roleOnlyGrowth).as("ロールだけの管理者の SQL 増分は既存の N+1（%d 本）以下", EXISTING_N_PLUS_ONE_GROWTH)
                .isLessThanOrEqualTo(EXISTING_N_PLUS_ONE_GROWTH);
    }

    /**
     * AC-10 の増分の上限: フォルダ詳細の既存 N+1（サブフォルダごとの {@code countByFolderId}。別 CMP で解消予定）が
     * サブフォルダ 1→10 件で増やす SQL の本数（10 − 1 = 9）。N+1 を解消したらこの値を下げる。
     */
    private static final long EXISTING_N_PLUS_ONE_GROWTH = 9L;

    // ── AC-11 SharedFileScopedAccess#viewInScope ───────────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-11a viewInScope: 公開チーム・組織のロールだけの管理者は available=true で、結果が在籍ありの同ロールと同一")
    void ac11a_viewInScopeOpen(Scope scope, Role role) {
        World w = world(scope, role);
        long a = plainFile(w.folderId(), w.memberAdmin());
        long b = plainFile(w.folderId(), w.memberAdmin());
        List<ScopedSharedFileView> base = scopedAccess.viewInScope(w.scopeType(), w.scopeId(), List.of(a, b), w.memberAdmin());
        assertThat(base).as("前提: 在籍ありの管理者").allMatch(ScopedSharedFileView::available);
        List<ScopedSharedFileView> got = scopedAccess.viewInScope(w.scopeType(), w.scopeId(), List.of(a, b), w.roleOnly());
        assertThat(got).as("ロールだけの管理者").isEqualTo(base);
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("privateTeam")
    @DisplayName("AC-11b viewInScope: 非公開チームの元管理者は available=false（在籍ありの管理者は true）")
    void ac11b_viewInScopePrivate(Scope scope, Role role) {
        World w = world(scope, role);
        long a = plainFile(w.folderId(), w.memberAdmin());
        assertThat(scopedAccess.viewInScope(w.scopeType(), w.scopeId(), List.of(a), w.memberAdmin()))
                .as("前提: 在籍ありの管理者").allMatch(ScopedSharedFileView::available);
        assertThat(scopedAccess.viewInScope(w.scopeType(), w.scopeId(), List.of(a), w.roleOnly()))
                .containsExactly(ScopedSharedFileView.unavailable(a));
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-11c viewInScope: 同スコープ・別スコープ・不在の混在要求で入力順を保ち、別スコープと不在は同一の unavailable、同スコープはロールだけの管理者に available")
    void ac11c_viewInScopeMixed(Scope scope, Role role) {
        World w = world(scope, role);
        long a = plainFile(w.folderId(), w.memberAdmin());
        long otherScope = plainFile(baseballFolder, yakyuBucho);
        long absent = absentId();
        long b = plainFile(w.folderId(), w.memberAdmin());
        List<ScopedSharedFileView> got = scopedAccess.viewInScope(w.scopeType(), w.scopeId(),
                List.of(a, otherScope, absent, b), w.roleOnly());
        assertThat(got).extracting(ScopedSharedFileView::fileId).as("入力順").containsExactly(a, otherScope, absent, b);
        assertThat(got.get(1)).as("別スコープ").isEqualTo(ScopedSharedFileView.unavailable(otherScope));
        assertThat(got.get(2)).as("不在").isEqualTo(ScopedSharedFileView.unavailable(absent));
        assertThat(got.get(0).available()).as("同スコープ 1 件目").isTrue();
        assertThat(got.get(3).available()).as("同スコープ 2 件目").isTrue();
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-11d viewInScope: 空配列は空、1 件と 10 件で SQL 数が同じ（判定回数が件数に比例しない）で全件 available")
    void ac11d_viewInScopeQueryCount(Scope scope, Role role) {
        World w = world(scope, role);
        assertThat(scopedAccess.viewInScope(w.scopeType(), w.scopeId(), List.of(), w.roleOnly())).isEmpty();
        List<Long> ten = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ten.add(plainFile(w.folderId(), w.memberAdmin()));
        }
        long countOne = measureScoped(w, List.of(ten.get(0)));
        long countTen = measureScoped(w, ten);
        assertThat(countTen).as("1 件=%d と 10 件の SQL 数", countOne).isEqualTo(countOne);
    }

    // ── AC-12a 途中失敗 ───────────────────────────────────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-12a 版の追加で ACL の claimPending が失敗（pending 無し・他人の pending）: ロールだけの管理者も在籍ありの同ロールと同じ拒否で、"
            + "版が残らず current_version・使用量が変わらない")
    void ac12a_claimFailureRollsBack(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        String othersPending = pending(w.author(), w.aclScope(), w.folderId());
        String noPending = "files/1446/" + UUID.randomUUID() + ".txt";
        String before = snapshot();
        SoftAssertions soft = new SoftAssertions();
        for (String key : List.of(noPending, othersPending)) {
            String base = outcome(http(json(post("/api/v1/files/{id}/versions", fileId), versionBody(key)), w.memberAdmin()));
            soft.assertThat(base).as("前提: 在籍ありの管理者も拒否 key=" + key).doesNotStartWith("2");
            soft.assertThat(outcome(http(json(post("/api/v1/files/{id}/versions", fileId), versionBody(key)), w.roleOnly())))
                    .as("ロールだけの管理者 key=" + key).isEqualTo(base);
        }
        soft.assertThat(snapshot()).as("版・current_version・使用量は変わらない").isEqualTo(before);
        soft.assertAll();
    }

    // ── AC-13 要求スコープと親フォルダ実体の食い違い ─────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("AC-13 フォルダ一覧で要求スコープと親フォルダ実体が異なるときは親フォルダ実体のスコープで認可する: 親の管理者（ロールだけ）は 200、"
            + "要求スコープ側の管理者（野球部の部長）は佐藤さん・不在フォルダと同じ 404 FILE_SHARING_001（CMP-261222-1959）")
    void ac13_parentScopeWins(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        // 要求スコープはロールだけの管理者が何者でもない野球部
        MvcResult base = http(listFolders("TEAM", baseball, w.folderId()), w.memberAdmin());
        assertThat(outcome(base)).as("前提: 在籍ありの管理者は親フォルダの実体で認可されて 200").isEqualTo("200");
        MvcResult got = http(listFolders("TEAM", baseball, w.folderId()), w.roleOnly());
        assertThat(outcome(got)).as("ロールだけの管理者").isEqualTo("200");
        assertThat(body(got)).as("本文").isEqualTo(body(base));
        String outsider = fingerprint(http(listFolders(w.scopeType(), w.scopeId(), w.folderId()), sato));
        assertThat(outsider).as("前提: 佐藤さん").startsWith(FOLDER_NOT_FOUND);
        assertThat(fingerprint(http(listFolders("TEAM", baseball, absentId()), yakyuBucho)))
                .as("前提: 野球部の部長が不在の親フォルダを指す").isEqualTo(outsider);
        assertThat(fingerprint(http(listFolders("TEAM", baseball, w.folderId()), yakyuBucho)))
                .as("要求スコープ（野球部）の部長が親フォルダ（%s）を指す", scope).isEqualTo(outsider);
    }

    // ── Q3 回帰: スコープ ID 起点の一覧は開かない ─────────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("openScopes")
    @DisplayName("Q3 回帰 スコープ ID 起点の一覧（/files/folders?scope_type&scope_id・/teams/{id}/folders・/organizations/{id}/folders）と"
            + "チーム指定の入口（/teams/{id}/folders/{folderId}・/children）は、ロールだけの管理者に開かず佐藤さんと同じ拒否"
            + "（スコープ ID 起点は 403 COMMON_002 のまま、チーム指定の入口は不在フォルダと同一の 404 FILE_SHARING_001。CMP-261222-1959 Q1=A）")
    void q3_scopeIdListsStayClosed(Scope scope, Role role) throws Exception {
        World w = world(scope, role);
        // 値: 拒否の期待と、不在 ID で同じ経路を作る要求（スコープ ID 起点は不在 ID の比較をしない＝null）
        Map<Supplier<MockHttpServletRequestBuilder>, Supplier<MockHttpServletRequestBuilder>> requests = new LinkedHashMap<>();
        requests.put(() -> get("/api/v1/files/folders").param("scope_type", w.scopeType())
                .param("scope_id", w.scopeId().toString()), null);
        requests.put(() -> scope == Scope.ORGANIZATION
                ? get("/api/v1/organizations/{id}/folders", w.scopeId())
                : get("/api/v1/teams/{id}/folders", w.scopeId()), null);
        if (scope == Scope.PUBLIC_TEAM) {
            // チームを指定する入口の系統（SharedFolderService#checkFolderViewAccess）も開かない（本陣裁定 2）
            long absent = absentId();
            requests.put(() -> get("/api/v1/teams/{id}/folders/{folderId}", w.scopeId(), w.folderId()),
                    () -> get("/api/v1/teams/{id}/folders/{folderId}", w.scopeId(), absent));
            requests.put(() -> get("/api/v1/teams/{id}/folders/{folderId}/children", w.scopeId(), w.folderId()),
                    () -> get("/api/v1/teams/{id}/folders/{folderId}/children", w.scopeId(), absent));
        }
        SoftAssertions soft = new SoftAssertions();
        for (Map.Entry<Supplier<MockHttpServletRequestBuilder>, Supplier<MockHttpServletRequestBuilder>> e
                : requests.entrySet()) {
            Supplier<MockHttpServletRequestBuilder> request = e.getKey();
            soft.assertThat(outcome(http(request.get(), w.memberAdmin()))).as("前提: 在籍ありの管理者").isEqualTo("200");
            String outsider = fingerprint(http(request.get(), sato));
            if (e.getValue() == null) {
                // スコープ ID 起点（チーム ID の実在は機密でない。F00 §20.4）は 403 のまま
                soft.assertThat(outsider).as("前提: 佐藤さんはスコープ ID 起点で 403").startsWith(NOT_MEMBER);
            } else {
                soft.assertThat(outsider).as("前提: 佐藤さんはチーム指定の入口で不在フォルダと同一")
                        .startsWith(FOLDER_NOT_FOUND).isEqualTo(fingerprint(http(e.getValue().get(), sato)));
            }
            soft.assertThat(fingerprint(http(request.get(), w.roleOnly()))).as("ロールだけの管理者").isEqualTo(outsider);
        }
        soft.assertAll();
    }

    // ── 未ログイン ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("未ログイン（空・null）: 閲覧の全経路が 401")
    void unauthenticated() throws Exception {
        World w = world(Scope.PUBLIC_TEAM, Role.ADMIN);
        long fileId = file(w.folderId(), w.memberAdmin(), w.aclScope(), null, false);
        SoftAssertions soft = new SoftAssertions();
        for (String path : fileViewPaths()) {
            soft.assertThat(mvc.perform(get(path, fileId)).andReturn().getResponse().getStatus()).as(path).isEqualTo(401);
        }
        for (MockHttpServletRequestBuilder request : folderViewRequests(w, w.folderId())) {
            soft.assertThat(mvc.perform(request).andReturn().getResponse().getStatus()).as("フォルダ起点").isEqualTo(401);
        }
        soft.assertAll();
    }

    // ── 検証の部品 ────────────────────────────────────────────────────────

    /** ファイル起点の閲覧経路（GET）。 */
    private static List<String> fileViewPaths() {
        return List.of("/api/v1/files/{id}", "/api/v1/files/{id}/download-url", "/api/v1/files/{id}/comments",
                "/api/v1/files/{id}/versions", "/api/v1/files/{id}/versions/1");
    }

    /** フォルダ起点の閲覧経路（フォルダ詳細・ファイル一覧・親フォルダ指定のフォルダ一覧）。呼ぶたびに作り直す。 */
    private static List<MockHttpServletRequestBuilder> folderViewRequests(World w, long folderId) {
        return List.of(get("/api/v1/files/folders/{id}", folderId), listFiles(folderId, 0, 20),
                listFolders(w.scopeType(), w.scopeId(), folderId));
    }

    /** 在籍ありの同ロールが 200 になる要求で、ロールだけの管理者も 200 かつ本文が同一。 */
    private void assertSameSuccess(Supplier<MockHttpServletRequestBuilder> request, World w, String name)
            throws Exception {
        MvcResult base = http(request.get(), w.memberAdmin());
        assertThat(outcome(base)).as("前提: 在籍ありの管理者 " + name).isEqualTo("200");
        MvcResult got = http(request.get(), w.roleOnly());
        assertThat(outcome(got)).as("ロールだけの管理者 " + name).isEqualTo("200");
        assertThat(body(got)).as(name + " の本文").isEqualTo(body(base));
    }

    private void assertSameAsMemberAdminOnAllRoutes(World w, long folderId, long fileId, boolean expectSuccess)
            throws Exception {
        SoftAssertions soft = new SoftAssertions();
        for (String path : fileViewPaths()) {
            compare(soft, () -> get(path, fileId), w, path, path.endsWith("download-url"), expectSuccess);
        }
        compare(soft, () -> get("/api/v1/files/folders/{id}", folderId), w, "フォルダ詳細", false, expectSuccess);
        compare(soft, () -> listFiles(folderId, 0, 20), w, "ファイル一覧", false, expectSuccess);
        soft.assertAll();
    }

    private void compare(SoftAssertions soft, Supplier<MockHttpServletRequestBuilder> request, World w, String name,
                         boolean urlOnly, boolean expectSuccess) throws Exception {
        MvcResult base = http(request.get(), w.memberAdmin());
        MvcResult got = http(request.get(), w.roleOnly());
        if (expectSuccess) {
            soft.assertThat(outcome(base)).as("前提: 在籍ありの管理者 " + name).isEqualTo("200");
        }
        soft.assertThat(fingerprint(got)).as(name + " の status・code・message").isEqualTo(fingerprint(base));
        if (got.getResponse().getStatus() < 300 && base.getResponse().getStatus() < 300) {
            if (urlOnly) {
                soft.assertThat(data(got).path("downloadUrl").asText("")).as(name + " URL").isNotBlank();
                soft.assertThat(data(got).path("expiresInSeconds").asLong()).as(name + " 有効期間")
                        .isEqualTo(data(base).path("expiresInSeconds").asLong());
            } else {
                soft.assertThat(body(got)).as(name + " 本文").isEqualTo(body(base));
            }
        }
    }

    private void assertDownloadDisabled(World w, long fileId) throws Exception {
        MvcResult base = http(get("/api/v1/files/{id}/download-url", fileId), w.memberAdmin());
        assertThat(outcome(base)).as("前提: 在籍ありの管理者").isEqualTo(DOWNLOAD_DISABLED);
        MvcResult got = http(get("/api/v1/files/{id}/download-url", fileId), w.roleOnly());
        assertThat(fingerprint(got)).as("ロールだけの管理者").isEqualTo(fingerprint(base));
        assertThat(got.getResponse().getContentAsString()).as("URL を返さない").doesNotContain("downloadUrl")
                .doesNotContain("http://").doesNotContain("https://");
    }

    private long measureScoped(World w, List<Long> fileIds) {
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean originallyEnabled = stats.isStatisticsEnabled();
        long min = Long.MAX_VALUE;
        try {
            scopedAccess.viewInScope(w.scopeType(), w.scopeId(), fileIds, w.roleOnly());
            stats.setStatisticsEnabled(true);
            for (int i = 0; i < 2; i++) {
                stats.clear();
                List<ScopedSharedFileView> got = scopedAccess.viewInScope(w.scopeType(), w.scopeId(), fileIds, w.roleOnly());
                long prepared = stats.getPrepareStatementCount();
                assertThat(got).as("前提: 全件 available（件数=%d）", fileIds.size()).allMatch(ScopedSharedFileView::available);
                min = Math.min(min, prepared);
            }
        } finally {
            stats.setStatisticsEnabled(originallyEnabled);
        }
        System.out.printf("AC-11d 実測 件数=%d prepareStatementCount=%d%n", fileIds.size(), min);
        return min;
    }

    /** 1 要求を 1 回通してから 2 回測り、小さい方の SQL 数を返す。応答は 200 であることが前提。 */
    private long measure(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean originallyEnabled = stats.isStatisticsEnabled();
        long min = Long.MAX_VALUE;
        request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, roles(actor)));
        try {
            mvc.perform(request).andReturn();
            stats.setStatisticsEnabled(true);
            for (int i = 0; i < 2; i++) {
                stats.clear();
                MvcResult result = mvc.perform(request).andReturn();
                long prepared = stats.getPrepareStatementCount();
                assertThat(outcome(result)).as("前提: 計測した要求は 200").isEqualTo("200");
                min = Math.min(min, prepared);
            }
        } finally {
            stats.setStatisticsEnabled(originallyEnabled);
        }
        System.out.printf("AC-10 実測 actor=%d prepareStatementCount=%d%n", actor, min);
        return min;
    }

    // ── 準備 ──────────────────────────────────────────────────────────────

    private Long team(String name) {
        Long id = TeamOrgFixtureHelper.insertTeam(em, name, shortSlug("a1446-"));
        teams.add(id);
        return id;
    }

    private Long organization(String name) {
        Long id = TeamOrgFixtureHelper.insertOrganization(em, name, shortSlug("a1446o-"));
        organizations.add(id);
        return id;
    }

    private static String shortSlug(String prefix) {
        return prefix + Long.toString(System.nanoTime(), 36) + ThreadLocalRandom.current().nextInt(100);
    }

    private Long user() {
        Long id = 7_261_223_144_000L + ThreadLocalRandom.current().nextLong(100_000_000L);
        MembershipTestHelper.insertActiveUser(em, id);
        users.add(id);
        return id;
    }

    private void scopeRole(Long userId, ScopeType scopeType, Long scopeId, String role) {
        MembershipTestHelper.insertMembership(em, userId, scopeType, scopeId, RoleKind.MEMBER);
        if (!"MEMBER".equals(role)) {
            if (scopeType == ScopeType.TEAM) {
                MembershipTestHelper.insertUserRole(em, userId, role, scopeId, null);
            } else {
                MembershipTestHelper.insertUserRole(em, userId, role, null, scopeId);
            }
        }
    }

    private Long folder(String scopeType, String scopeColumn, Long scopeId, Long createdBy, Long parentId,
                        String minVisibleRole, boolean downloadDisabled) {
        Long id = insert("INSERT INTO shared_folders (scope_type, " + scopeColumn + ", parent_id, name, created_by, "
                + "min_visible_role, download_disabled, version, created_at, updated_at) VALUES ('" + scopeType + "', "
                + scopeId + ", " + (parentId == null ? "NULL" : parentId) + ", '1446 フォルダ " + UUID.randomUUID() + "', "
                + createdBy + ", " + (minVisibleRole == null ? "NULL" : "'" + minVisibleRole + "'") + ", "
                + (downloadDisabled ? 1 : 0) + ", 0, NOW(), NOW())");
        folders.add(id);
        return id;
    }

    /** World のスコープのルートにフォルダを作る。 */
    private long folder(World w, String minVisibleRole, boolean downloadDisabled) {
        String column = "TEAM".equals(w.scopeType()) ? "team_id" : "organization_id";
        return folder(w.scopeType(), column, w.scopeId(), w.memberAdmin(), null, minVisibleRole, downloadDisabled);
    }

    private long subFolder(World w, long parentId) {
        String column = "TEAM".equals(w.scopeType()) ? "team_id" : "organization_id";
        return folder(w.scopeType(), column, w.scopeId(), w.memberAdmin(), parentId, null, false);
    }

    private Long subscription(String scopeType, Long scopeId) {
        Long planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('1446 試練', '"
                + scopeType + "', 1000000, NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        plans.add(planId);
        Long id = insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, "
                + "created_at, updated_at) VALUES ('" + scopeType + "', " + scopeId + ", " + planId + ", 0, 0, NOW(), NOW())");
        subscriptions.add(id);
        return id;
    }

    /** 版 1 と取り込み済み（CLAIMED）の ACL を持つファイル（DL URL・一覧の保存 ACL 照合に通る）。 */
    private long file(Long folderId, Long createdBy, StorageAclScope scope, String minVisibleRole, boolean downloadDisabled) {
        String key = "files/1446/" + UUID.randomUUID() + ".txt";
        long fileId = insert("INSERT INTO shared_files (folder_id, name, file_key, file_size, content_type, created_by, "
                + "current_version, min_visible_role, download_disabled, version, created_at, updated_at) VALUES ("
                + folderId + ", '1446 議事録 " + UUID.randomUUID() + ".txt', '" + key + "', " + FILE_SIZE + ", 'text/plain', "
                + createdBy + ", 1, " + (minVisibleRole == null ? "NULL" : "'" + minVisibleRole + "'") + ", "
                + (downloadDisabled ? 1 : 0) + ", 0, NOW(), NOW())");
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

    /** ACL・版を持たないファイル（フォルダ詳細の件数・viewInScope の判定だけに使う）。 */
    private long plainFile(Long folderId, Long createdBy) {
        return insert("INSERT INTO shared_files (folder_id, name, file_key, file_size, content_type, created_by, "
                + "current_version, download_disabled, version, created_at, updated_at) VALUES (" + folderId
                + ", '1446 資料 " + UUID.randomUUID() + ".txt', 'files/1446/" + UUID.randomUUID() + ".txt', " + FILE_SIZE
                + ", 'text/plain', " + createdBy + ", 1, 0, 0, NOW(), NOW())");
    }

    private String pending(Long ownerId, StorageAclScope scope, Long folderId) {
        String key = "files/1446/" + UUID.randomUUID() + ".txt";
        keys.add(key);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> storageAclService.registerPending(key,
                ownerId, scope, "text/plain", Duration.ofMinutes(15),
                new StorageAclContentReference("SHARED_FOLDER", folderId.toString())));
        return key;
    }

    private long comment(long fileId, Long userId, String body) {
        return insert("INSERT INTO shared_file_comments (file_id, user_id, body, created_at, updated_at) VALUES ("
                + fileId + ", " + userId + ", '" + body + "', NOW(6) - INTERVAL 1 HOUR, NOW(6) - INTERVAL 1 HOUR)");
    }

    private long tag(long fileId, String name, Long userId) {
        return insert("INSERT INTO shared_file_tags (file_id, tag_name, user_id, created_at) VALUES (" + fileId + ", '"
                + name + "', " + userId + ", NOW(6))");
    }

    private long permission(String targetType, long targetId, Long grantee) {
        return insert("INSERT INTO file_permissions (target_type, target_id, permission_type, permission_target_type, "
                + "permission_target_id, created_at) VALUES ('" + targetType + "', " + targetId + ", 'READ', 'USER', "
                + grantee + ", NOW(6))");
    }

    private Long insert(String sql) {
        KeyHolder holder = new GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS), holder);
        return holder.getKey().longValue();
    }

    private static long absentId() {
        return 9_000_000_000_000L + ThreadLocalRandom.current().nextLong(1_000_000L);
    }

    private static Map<String, Long> personas(Object... nameAndIds) {
        Map<String, Long> map = new LinkedHashMap<>();
        for (int i = 0; i < nameAndIds.length; i += 2) {
            map.put((String) nameAndIds[i], (Long) nameAndIds[i + 1]);
        }
        return map;
    }

    // ── DB の直読み ──────────────────────────────────────────────────────

    /** 本試験のフォルダ配下のファイル・版・コメント・タグ・スター、本試験中の file_permissions、使用量を DB から直接読んだ文字列。 */
    private String snapshot() {
        String folderIds = folders.stream().map(String::valueOf).collect(Collectors.joining(","));
        String files = "SELECT id FROM shared_files WHERE folder_id IN (" + folderIds + ")";
        String subs = subscriptions.stream().map(String::valueOf).collect(Collectors.joining(","));
        StringBuilder sb = new StringBuilder();
        sb.append("files=").append(jdbc.queryForList("SELECT id, file_key, current_version, CAST(deleted_at AS CHAR) AS d "
                + "FROM shared_files WHERE folder_id IN (" + folderIds + ") ORDER BY id"));
        sb.append("\nversions=").append(jdbc.queryForList("SELECT id, file_id, version_number, file_key "
                + "FROM shared_file_versions WHERE file_id IN (" + files + ") ORDER BY id"));
        sb.append("\ncomments=").append(jdbc.queryForList("SELECT id, file_id, user_id, body, CAST(updated_at AS CHAR) AS u, "
                + "CAST(deleted_at AS CHAR) AS d FROM shared_file_comments WHERE file_id IN (" + files + ") ORDER BY id"));
        sb.append("\ntags=").append(jdbc.queryForList("SELECT id, file_id, tag_name, user_id FROM shared_file_tags "
                + "WHERE file_id IN (" + files + ") ORDER BY id"));
        sb.append("\nstars=").append(jdbc.queryForList("SELECT id, file_id, user_id FROM shared_file_stars "
                + "WHERE file_id IN (" + files + ") ORDER BY id"));
        sb.append("\npermissions=").append(jdbc.queryForList("SELECT id, target_type, target_id, permission_target_id "
                + "FROM file_permissions WHERE id > ? ORDER BY id", permissionIdFloor));
        sb.append("\nusage=").append(jdbc.queryForList("SELECT id, used_bytes, file_count, "
                + "(SELECT COUNT(*) FROM storage_usage_logs l WHERE l.subscription_id = s.id) AS logs "
                + "FROM storage_subscriptions s WHERE id IN (" + subs + ") ORDER BY id"));
        return sb.toString();
    }

    private long count(String sql, Object... args) {
        return jdbc.queryForObject(sql, Long.class, args);
    }

    // ── HTTP と読み取り ──────────────────────────────────────────────────

    private static MockHttpServletRequestBuilder listFiles(long folderId, int page, int size) {
        return get("/api/v1/files").param("folderId", Long.toString(folderId)).param("page", Integer.toString(page))
                .param("size", Integer.toString(size));
    }

    private static MockHttpServletRequestBuilder listFolders(String scopeType, Long scopeId, long parentId) {
        return get("/api/v1/files/folders").param("scope_type", scopeType).param("scope_id", scopeId.toString())
                .param("parent_id", Long.toString(parentId));
    }

    private static MockHttpServletRequestBuilder listPermissions(String targetType, long targetId) {
        return get("/api/v1/file-permissions").param("targetType", targetType).param("targetId", Long.toString(targetId));
    }

    private static Map<String, Object> versionBody(String key) {
        return Map.of("fileKey", key, "fileSize", FILE_SIZE, "contentType", "text/plain");
    }

    private static Map<String, Object> permissionBody(String targetType, Long targetId, Long grantee) {
        Map<String, Object> body = new HashMap<>();
        body.put("targetType", targetType);
        body.put("targetId", targetId);
        body.put("permissionType", "READ");
        body.put("permissionTargetType", "USER");
        body.put("permissionTargetId", grantee);
        return body;
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder request, Object body) {
        try {
            return request.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private List<String> roles(Long actor) {
        return systemAdmins.contains(actor) ? List.of("SYSTEM_ADMIN") : List.of("MEMBER");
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

    /** 状態・error.code・error.message（成功なら状態だけ）。 */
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

    private JsonNode body(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        return body.isBlank() ? mapper.nullNode() : mapper.readTree(body);
    }

    private JsonNode data(MvcResult result) throws Exception {
        return body(result).path("data");
    }

    private JsonNode meta(MvcResult result) throws Exception {
        return body(result).path("meta");
    }

    private List<Long> ids(MvcResult result) throws Exception {
        return idsOf(data(result));
    }

    private static List<Long> idsOf(JsonNode array) {
        List<Long> values = new ArrayList<>();
        array.forEach(node -> values.add(node.path("id").asLong()));
        return values;
    }
}
