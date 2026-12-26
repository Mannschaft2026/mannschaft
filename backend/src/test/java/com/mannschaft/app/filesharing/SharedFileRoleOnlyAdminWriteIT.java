package com.mannschaft.app.filesharing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.storage.PresignedUploadResult;
import com.mannschaft.app.common.storage.R2StorageService;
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
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261224-2206 試練（実 DB・実 JWT・実 Security フィルタ）: 非公開チームの元管理者（在籍を失い user_roles だけに
 * ADMIN／DEPUTY_ADMIN が残った者）は、ファイル共有の書き込み・管理操作でも部外者（佐藤さん）と同じ応答になる
 * （2026-12-24 マスター裁定「書き込みも断る」。F00 §20.2 規則 9 の書き込みの改訂）。
 *
 * <p>経路（軍議 gungi-2206 の R 番号が正本）: R1 アップロード URL 発行、R2 ファイル作成、R3 版の追加、R4 名前・説明の変更、
 * R5 移動、R6 最低可視ロール・DL 禁止の変更、R7 ファイル削除、R8 チームフォルダの更新、R9 チームフォルダの単体削除、
 * R10 フォルダの配下ごと削除、R11a 共有リンク一覧（GET）、R11b 共有リンク作成、R11c 共有リンク削除。</p>
 *
 * <p>期待（マスター裁定 Q1・Q3）:</p>
 * <ul>
 *   <li>R1〜R7: 元管理者・佐藤さん・不在 ID の三者で status・error.code・error.message が一致（R1・R2 はフォルダ ID 起点の
 *       404 FILE_SHARING_001、R3〜R7 はファイル ID 起点の 404 FILE_SHARING_002。docs/security/01_authorization_baseline.md §3.3.2）。</li>
 *   <li>R8〜R11（リンク一覧 GET を含む）: 元管理者・佐藤さん・不在 ID の三者一致（CMP-261222-1959 で 2206 から持ち越した分を解消。
 *       R8〜R10 は 404 FILE_SHARING_001、R11a・b は 404 FILE_SHARING_002、R11c は不在リンクと同一の 404 FILE_SHARING_007）。
 *       中身を見られるが権限の無い在籍者（MANAGE_FILES の有無によらない）は 403 COMMON_002 のまま（1959 Q2=A）。</li>
 *   <li>SYSTEM_ADMIN を兼ねる元部長も R1〜R11 すべて佐藤さんと同じ（Q3: 管理操作は要求の種類によらず免除を効かせない。
 *       リンク一覧 GET も断る）。</li>
 *   <li>拒否時は DB（ファイル・版・ACL の状態と期限・使用量・フォルダ・子孫・リンク）が変わらず、外部ストレージ
 *       （{@link R2StorageService}）を一度も呼ばず、応答の後に別取引から対象行をロックできる（AC-2・3・4・18〜21）。</li>
 *   <li>在籍ありの管理者・公開チームと組織のロールだけの管理者・MANAGE_FILES の部員は従来どおり（AC-6〜9）。</li>
 * </ul>
 *
 * <p>AC と試験の対応: AC-1・2・11・17・18・19・21 = {@link #ac01_fileWriteRejected}（＋移動先だけ非公開の
 * {@link #ac01e_moveTargetPrivate}）、AC-3・4・16・20（拒否側）・23 = {@link #ac03_manageRejected}、AC-6 = {@link #ac06_privateMemberAdmin}、
 * AC-7・8 = {@link #ac07_ac08_roleOnlyOpenScopes}、AC-9 = {@link #ac09_manageFilesMember}・{@link #ac09_noPermissionMember}、
 * AC-10 = {@link #ac10_outsidersManage}、AC-12 = {@link #ac12_frozenOrWithdrawing}、AC-13 = {@link #ac13_folderCreateStaysClosed}、
 * AC-14 = {@code ac14a}〜{@code ac14c}、AC-16 = {@link #ac16_linkList}、AC-20（成功側）= {@link #ac20_deleteScopes}、
 * AC-22 = {@link #ac22_personal}。AC-5 は {@code SharedFileRoleOnlyAdminViewIT#ac06c_privateVersionWriteRejected}。</p>
 *
 * <p>既存 IT で担保する分（ここでは足さない）: AC-10 の R1〜R7（佐藤さん・野球部の部長・チームロールの無い SYSTEM_ADMIN・
 * ゲスト）は {@code SharedFileWriteAuthzIT}、AC-13 の付帯機能の 404 は {@code SharedFileRoleOnlyAdminViewIT#ac06d_privateAuxSameAsOutsider}、
 * 大会スコープは {@code TournamentScopedFileSharingOracleContractIT}、AC-22 の個人スコープの R1〜R7 は
 * {@code SharedFileWriteAuthzIT.PersonalScope}、AC-15（番人）は {@code RoleOnlyAdminTeamGetParityIT}・{@code SysAdminBypassGuardTest}・
 * {@code CrossDomainTransactionalTransitiveArchTest}・{@code AuthzControllerGuardArchTest}・{@code SharedFolderAccessGuardTest}・
 * {@code SharedFolderServiceTest}。</p>
 *
 * <p>AC-14 は Hibernate の {@link Statistics}（SessionFactory 全体で共有）と行ロックを測るため {@link Isolated} とする
 * （{@code SharedFileRoleOnlyAdminViewIT} と同じ）。準備は別の取引でコミットし、{@link #cleanUp()} で作った行だけを消す。</p>
 *
 * <p>{@code @MockitoBean} は外部ストレージ（{@link R2StorageService}）の 1 つだけ（構成キーは
 * {@code SharedFileRoleOnlyAdminViewIT}・{@code PublicFileLinkContractIT} と同じ）。認可・在籍・ロール解決は実物を通す。</p>
 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261224-2206 ファイル共有の書き込み・管理操作: 非公開チームの元管理者（user_roles だけ）は部外者と同一")
class SharedFileRoleOnlyAdminWriteIT extends AbstractMySqlIntegrationTest {

    private static final String FOLDER_NOT_FOUND = "404 FILE_SHARING_001";
    private static final String FILE_NOT_FOUND = "404 FILE_SHARING_002";
    private static final String NOT_MEMBER = "403 COMMON_002";
    private static final String LINK_NOT_FOUND = "404 FILE_SHARING_007";
    private static final String NO_PERMISSION = "400 FILE_SHARING_015";
    private static final String LINK_MEMBERS_ONLY = "403 FILE_SHARING_021";
    private static final long FILE_SIZE = 40L;
    private static final long INITIAL_USED_BYTES = 100_000L;
    private static final String UPLOAD_URL_PREFIX = "https://storage.test.invalid/upload/";

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private StorageAclService storageAclService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;

    /** 外部ストレージの presign だけを差し替える（CI には AWS の資格情報が無い。SharedFileRoleOnlyAdminViewIT と同じ）。 */
    @MockitoBean private R2StorageService r2StorageService;

    private final List<Long> users = new ArrayList<>();
    private final List<Long> teams = new ArrayList<>();
    private final List<Long> organizations = new ArrayList<>();
    private final List<Long> folders = new ArrayList<>();
    private final List<Long> plans = new ArrayList<>();
    private final List<Long> subscriptions = new ArrayList<>();
    private final List<Long> permissionGroups = new ArrayList<>();
    private final List<String> keys = new ArrayList<>();
    private final Set<Long> systemAdmins = new java.util.HashSet<>();

    private Long soccer;
    private Long privateSoccer;
    private Long baseball;
    private Long org;

    /** 公開サッカー部: 在籍ありの部長・副部長、ロールだけの部長・副部長、MANAGE_FILES のある山田、無い鈴木。 */
    private Long bucho;
    private Long fukubucho;
    private Long roleOnlyBucho;
    private Long roleOnlyFukubucho;
    private Long yamada;
    private Long suzuki;
    /** 非公開サッカー部: 在籍ありの部長・副部長、元部長・元副部長（ロールだけ）、MANAGE_FILES のある山田、無い鈴木。 */
    private Long privBucho;
    private Long privFukubucho;
    private Long privRoleOnlyBucho;
    private Long privRoleOnlyFukubucho;
    private Long privYamada;
    private Long privSuzuki;
    /** 非公開サッカー部の元部長で、left_at の入った在籍行が残っている（AC-17）。 */
    private Long privLeftBucho;
    /** SYSTEM_ADMIN を兼ね、非公開サッカー部の ADMIN ロールだけが残った元部長（AC-11・Q3）。 */
    private Long privSysadminBucho;
    /** 公開サッカー部の在籍ありの部長で、非公開サッカー部の ADMIN ロールだけが残った元部長（移動先だけ非公開の AC-1e）。 */
    private Long crossFormerBucho;
    /** 組織: 在籍ありの ADMIN・DEPUTY_ADMIN、ロールだけの ADMIN・DEPUTY_ADMIN、MANAGE_FILES のある山田、無い鈴木。 */
    private Long orgAdmin;
    private Long orgDeputy;
    private Long orgRoleOnlyAdmin;
    private Long orgRoleOnlyDeputy;
    private Long orgYamada;
    private Long orgSuzuki;
    /** どこにも所属しない佐藤さん・野球部の部長・チームロールの無い SYSTEM_ADMIN。 */
    private Long sato;
    private Long yakyuBucho;
    private Long sysadmin;
    /** 公開サッカー部のロールだけの部長で、凍結中・退会猶予中。 */
    private Long frozenRoleOnlyBucho;
    private Long withdrawingRoleOnlyBucho;

    private Long soccerSubscription;
    private Long privateSubscription;
    private Long orgSubscription;

    enum Scope { PUBLIC_TEAM, PRIVATE_TEAM, ORGANIZATION }

    enum Role { ADMIN, DEPUTY_ADMIN }

    /** 非公開サッカー部の元管理者の種類。 */
    enum Former { ROLE_ONLY_BUCHO, ROLE_ONLY_FUKUBUCHO, LEFT_BUCHO, SYSADMIN_BUCHO }

    /** 経路（軍議の R 番号）。 */
    enum Route {
        R1_PRESIGN, R2_CREATE, R3_VERSION, R4_RENAME, R4_DESCRIPTION, R4_MULTI, R5_MOVE, R6_VISIBILITY, R7_DELETE,
        R8_FOLDER_PATCH, R9_FOLDER_DELETE, R10_FOLDER_CASCADE, R11A_LINK_LIST, R11B_LINK_CREATE, R11C_LINK_DELETE;

        /** R1〜R7（ファイルの書き込み。不在 ID との三者一致）。 */
        boolean fileWrite() {
            return ordinal() <= R7_DELETE.ordinal();
        }

        /** フォルダ ID 起点（秘匿は FILE_SHARING_001）。 */
        boolean folderKeyed() {
            return this == R1_PRESIGN || this == R2_CREATE;
        }

        /** チームのフォルダ管理（TeamFolderController。組織版は未実装）。 */
        boolean teamOnly() {
            return this == R8_FOLDER_PATCH || this == R9_FOLDER_DELETE;
        }

        /**
         * 中身を見られない者（部外者・非公開チームの元管理者）の拒否で期待する応答の接頭辞。R8〜R11 も不在 ID と同一
         * （CMP-261222-1959: R8〜R10 はフォルダの 001、R11a・b はファイルの 002、R11c はリンクの 007）。
         */
        String rejection() {
            return switch (this) {
                case R1_PRESIGN, R2_CREATE, R8_FOLDER_PATCH, R9_FOLDER_DELETE, R10_FOLDER_CASCADE -> FOLDER_NOT_FOUND;
                case R11C_LINK_DELETE -> LINK_NOT_FOUND;
                default -> FILE_NOT_FOUND;
            };
        }

        /** 成功時の status。 */
        String success() {
            return switch (this) {
                case R1_PRESIGN, R4_RENAME, R4_DESCRIPTION, R4_MULTI, R5_MOVE, R6_VISIBILITY, R8_FOLDER_PATCH,
                     R11A_LINK_LIST -> "200";
                case R2_CREATE, R3_VERSION, R11B_LINK_CREATE -> "201";
                case R7_DELETE, R9_FOLDER_DELETE, R10_FOLDER_CASCADE, R11C_LINK_DELETE -> "204";
            };
        }
    }

    /**
     * スコープとロールごとの人物とフォルダ。
     *
     * @param memberAdmin 在籍のある同じロールの管理者
     * @param roleOnly    user_roles だけの同じロールの管理者（非公開チームでは元管理者）
     */
    record World(Scope scope, Role role, String scopeType, Long scopeId, Long subscriptionId, StorageAclScope aclScope,
                 Long memberAdmin, Long roleOnly, Long manageFilesMember, Long plainMember) {
    }

    /**
     * 1 試験分のフォルダ・ファイル・リンク・pending。
     *
     * @param folder      対象のフォルダ（ルート）
     * @param other       同じスコープの別のルートフォルダ（移動先・親の付け替え先）
     * @param child       {@code folder} の子フォルダ（空のフォルダでは null）
     * @param file        {@code folder} 直下のファイル（空のフォルダでは null）
     * @param childFile   {@code child} 直下のファイル（空のフォルダでは null）
     * @param link        {@code file} の共有リンク（DB 直挿し）
     * @param pendingKey  有効な pending の fileKey（所有者は {@code fixture} の引数）
     */
    record Fixture(long folder, long other, Long child, Long file, Long childFile, Long link, String pendingKey) {
    }

    private World world(Scope scope, Role role) {
        boolean admin = role == Role.ADMIN;
        return switch (scope) {
            case PUBLIC_TEAM -> new World(scope, role, "TEAM", soccer, soccerSubscription, StorageAclScope.team(soccer),
                    admin ? bucho : fukubucho, admin ? roleOnlyBucho : roleOnlyFukubucho, yamada, suzuki);
            case PRIVATE_TEAM -> new World(scope, role, "TEAM", privateSoccer, privateSubscription,
                    StorageAclScope.team(privateSoccer), admin ? privBucho : privFukubucho,
                    admin ? privRoleOnlyBucho : privRoleOnlyFukubucho, privYamada, privSuzuki);
            case ORGANIZATION -> new World(scope, role, "ORGANIZATION", org, orgSubscription,
                    StorageAclScope.organization(org), admin ? orgAdmin : orgDeputy,
                    admin ? orgRoleOnlyAdmin : orgRoleOnlyDeputy, orgYamada, orgSuzuki);
        };
    }

    private Long former(Former former) {
        return switch (former) {
            case ROLE_ONLY_BUCHO -> privRoleOnlyBucho;
            case ROLE_ONLY_FUKUBUCHO -> privRoleOnlyFukubucho;
            case LEFT_BUCHO -> privLeftBucho;
            case SYSADMIN_BUCHO -> privSysadminBucho;
        };
    }

    static Stream<Arguments> fileWriteCases() {
        return Arrays.stream(Route.values()).filter(Route::fileWrite)
                .flatMap(r -> Arrays.stream(Former.values()).map(f -> Arguments.of(r, f)));
    }

    static Stream<Arguments> manageCases() {
        return Arrays.stream(Route.values()).filter(r -> !r.fileWrite())
                .flatMap(r -> Arrays.stream(Former.values()).flatMap(f -> r == Route.R9_FOLDER_DELETE
                        || r == Route.R10_FOLDER_CASCADE
                        ? Stream.of(Arguments.of(r, f, true), Arguments.of(r, f, false))
                        : Stream.of(Arguments.of(r, f, true))));
    }

    static Stream<Arguments> openScopes() {
        return Stream.of(
                Arguments.of(Scope.PUBLIC_TEAM, Role.ADMIN), Arguments.of(Scope.PUBLIC_TEAM, Role.DEPUTY_ADMIN),
                Arguments.of(Scope.ORGANIZATION, Role.ADMIN), Arguments.of(Scope.ORGANIZATION, Role.DEPUTY_ADMIN));
    }

    @BeforeEach
    void prepare() {
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(invocation -> "https://storage.test.invalid/download/" + invocation.getArgument(0));
        given(r2StorageService.generateUploadUrl(anyString(), anyString(), any(Duration.class)))
                .willAnswer(invocation -> new PresignedUploadResult(UPLOAD_URL_PREFIX + invocation.getArgument(0),
                        invocation.getArgument(0), 600L));
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            for (String role : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
                RoleSeedSupport.ensureCanonical(em, role);
            }
            soccer = team("2206 サッカー部");
            privateSoccer = team("2206 非公開サッカー部");
            em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                    .setParameter("id", privateSoccer).executeUpdate();
            baseball = team("2206 野球部");
            org = organization("2206 地域クラブ");

            bucho = user();
            fukubucho = user();
            roleOnlyBucho = user();
            roleOnlyFukubucho = user();
            yamada = user();
            suzuki = user();
            privBucho = user();
            privFukubucho = user();
            privRoleOnlyBucho = user();
            privRoleOnlyFukubucho = user();
            privYamada = user();
            privSuzuki = user();
            privLeftBucho = user();
            privSysadminBucho = user();
            crossFormerBucho = user();
            orgAdmin = user();
            orgDeputy = user();
            orgRoleOnlyAdmin = user();
            orgRoleOnlyDeputy = user();
            orgYamada = user();
            orgSuzuki = user();
            sato = user();
            yakyuBucho = user();
            sysadmin = user();
            frozenRoleOnlyBucho = user();
            withdrawingRoleOnlyBucho = user();

            scopeRole(bucho, ScopeType.TEAM, soccer, "ADMIN");
            scopeRole(fukubucho, ScopeType.TEAM, soccer, "DEPUTY_ADMIN");
            scopeRole(yamada, ScopeType.TEAM, soccer, "MEMBER");
            scopeRole(suzuki, ScopeType.TEAM, soccer, "MEMBER");
            grantMemberManageFiles(yamada, soccer, null);
            scopeRole(privBucho, ScopeType.TEAM, privateSoccer, "ADMIN");
            scopeRole(privFukubucho, ScopeType.TEAM, privateSoccer, "DEPUTY_ADMIN");
            scopeRole(privYamada, ScopeType.TEAM, privateSoccer, "MEMBER");
            scopeRole(privSuzuki, ScopeType.TEAM, privateSoccer, "MEMBER");
            grantMemberManageFiles(privYamada, privateSoccer, null);
            scopeRole(orgAdmin, ScopeType.ORGANIZATION, org, "ADMIN");
            scopeRole(orgDeputy, ScopeType.ORGANIZATION, org, "DEPUTY_ADMIN");
            scopeRole(orgYamada, ScopeType.ORGANIZATION, org, "MEMBER");
            scopeRole(orgSuzuki, ScopeType.ORGANIZATION, org, "MEMBER");
            grantMemberManageFiles(orgYamada, null, org);
            scopeRole(yakyuBucho, ScopeType.TEAM, baseball, "ADMIN");
            MembershipTestHelper.insertUserRole(em, sysadmin, "SYSTEM_ADMIN", null, null);
            systemAdmins.add(sysadmin);

            // 在籍行を持たず user_roles だけに管理ロールがある管理者（公開・組織は §3.3.2 の管理者、非公開は規則 9 の元管理者）
            MembershipTestHelper.insertUserRole(em, roleOnlyBucho, "ADMIN", soccer, null);
            MembershipTestHelper.insertUserRole(em, roleOnlyFukubucho, "DEPUTY_ADMIN", soccer, null);
            MembershipTestHelper.insertUserRole(em, privRoleOnlyBucho, "ADMIN", privateSoccer, null);
            MembershipTestHelper.insertUserRole(em, privRoleOnlyFukubucho, "DEPUTY_ADMIN", privateSoccer, null);
            MembershipTestHelper.insertUserRole(em, orgRoleOnlyAdmin, "ADMIN", null, org);
            MembershipTestHelper.insertUserRole(em, orgRoleOnlyDeputy, "DEPUTY_ADMIN", null, org);
            // AC-17: 退部した（left_at の入った在籍行がある）元部長
            scopeRole(privLeftBucho, ScopeType.TEAM, privateSoccer, "ADMIN");
            em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :id")
                    .setParameter("id", privLeftBucho).executeUpdate();
            // AC-11: SYSTEM_ADMIN を兼ねる元部長（ふつうは起きない組み合わせ）
            MembershipTestHelper.insertUserRole(em, privSysadminBucho, "SYSTEM_ADMIN", null, null);
            MembershipTestHelper.insertUserRole(em, privSysadminBucho, "ADMIN", privateSoccer, null);
            systemAdmins.add(privSysadminBucho);
            // AC-1e: 公開サッカー部の部長で、非公開サッカー部ではロールだけ
            scopeRole(crossFormerBucho, ScopeType.TEAM, soccer, "ADMIN");
            MembershipTestHelper.insertUserRole(em, crossFormerBucho, "ADMIN", privateSoccer, null);
            // AC-12
            MembershipTestHelper.insertUserRole(em, frozenRoleOnlyBucho, "ADMIN", soccer, null);
            MembershipTestHelper.insertUserRole(em, withdrawingRoleOnlyBucho, "ADMIN", soccer, null);
            em.createNativeQuery("UPDATE users SET status = 'FROZEN' WHERE id = :id")
                    .setParameter("id", frozenRoleOnlyBucho).executeUpdate();
            em.createNativeQuery("UPDATE users SET deleted_at = NOW() WHERE id = :id")
                    .setParameter("id", withdrawingRoleOnlyBucho).executeUpdate();
        });
        soccerSubscription = subscription("TEAM", soccer);
        privateSubscription = subscription("TEAM", privateSoccer);
        orgSubscription = subscription("ORGANIZATION", org);
    }

    @AfterEach
    void cleanUp() {
        for (Long folderId : folders) {
            String files = "SELECT id FROM shared_files WHERE folder_id = " + folderId;
            jdbc.update("DELETE FROM shared_file_links WHERE file_id IN (" + files + ")");
            jdbc.update("DELETE FROM shared_file_versions WHERE file_id IN (" + files + ")");
            jdbc.update("DELETE FROM storage_acls WHERE parent_content_reference_type = 'SHARED_FOLDER' "
                    + "AND parent_content_reference_key = ?", folderId.toString());
        }
        for (Long folderId : folders) {
            jdbc.update("DELETE FROM shared_files WHERE folder_id = ?", folderId);
        }
        // 親の付け替え（R8）があっても消せるよう、親子の参照を外してから消す
        for (Long folderId : folders) {
            jdbc.update("UPDATE shared_folders SET parent_id = NULL WHERE id = ?", folderId);
        }
        for (Long folderId : folders) {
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

    // ── AC-1・2・11・17・18・19・21 非公開チームの元管理者のファイル書き込み（R1〜R7） ────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("fileWriteCases")
    @DisplayName("AC-1／2／11／17／18／19／21 非公開チームの元管理者（ロールだけ・left_at あり・SYSTEM_ADMIN 兼任）のファイル書き込み（R1〜R7）は、"
            + "佐藤さん・不在 ID と status・code・message が一致し、DB・ACL・使用量が変わらず、外部ストレージを呼ばず、行ロックも残らない")
    void ac01_fileWriteRejected(Route route, Former former) throws Exception {
        World w = world(Scope.PRIVATE_TEAM, Role.ADMIN);
        Long actor = former(former);
        Fixture f = fixture(w, actor, true);
        String before = snapshot();
        clearInvocations(r2StorageService);

        String outsider = fingerprint(http(request(route, w, f, false), sato));
        String absent = fingerprint(http(request(route, w, f, true), actor));
        String got = fingerprint(http(request(route, w, f, false), actor));

        SoftAssertions soft = new SoftAssertions();
        soft.assertThat(outsider).as("前提: 佐藤さん").startsWith(route.rejection());
        soft.assertThat(absent).as("前提: 不在 ID").isEqualTo(outsider);
        soft.assertThat(got).as("元管理者 %s の %s は佐藤さん・不在 ID と同一", former, route).isEqualTo(outsider);
        soft.assertThat(snapshot()).as("AC-2／18／19 DB（ファイル・版・ACL の状態と期限・使用量・フォルダ・リンク）は変わらない")
                .isEqualTo(before);
        soft.assertAll();
        // AC-18: 保存先 URL の発行・ストレージの更新・削除を一度も呼ばない（拒否は外部操作より先）
        verifyNoInteractions(r2StorageService);
        assertRowsLockable(f);
    }

    @Test
    @DisplayName("AC-1e 移動先だけ非公開: 公開チームのファイルを非公開チームのフォルダへ移すと、移動先にロールだけの元管理者は、"
            + "移動先に何者でもない部長・不在フォルダと同じ 404 FILE_SHARING_001 で、両フォルダとも変わらない")
    void ac01e_moveTargetPrivate() throws Exception {
        World pub = world(Scope.PUBLIC_TEAM, Role.ADMIN);
        World priv = world(Scope.PRIVATE_TEAM, Role.ADMIN);
        long source = folder(pub);
        long target = folder(priv);
        long controlFile = file(source, bucho, pub.aclScope(), null, false);
        long absentTargetFile = file(source, bucho, pub.aclScope(), null, false);
        long formerFile = file(source, bucho, pub.aclScope(), null, false);
        String before = snapshot();
        clearInvocations(r2StorageService);

        // 比較の基準: 移動元（公開サッカー部）は書けるが、移動先（非公開サッカー部）には何者でもない在籍ありの部長
        String control = fingerprint(http(json(patch("/api/v1/files/{id}", controlFile), Map.of("folderId", target)), bucho));
        String absent = fingerprint(http(json(patch("/api/v1/files/{id}", absentTargetFile),
                Map.of("folderId", absentId())), crossFormerBucho));
        String got = fingerprint(http(json(patch("/api/v1/files/{id}", formerFile), Map.of("folderId", target)),
                crossFormerBucho));

        SoftAssertions soft = new SoftAssertions();
        soft.assertThat(control).as("前提: 移動先に何者でもない部長").startsWith(FOLDER_NOT_FOUND);
        soft.assertThat(absent).as("前提: 不在の移動先").isEqualTo(control);
        soft.assertThat(got).as("移動先にロールだけの元部長").isEqualTo(control);
        soft.assertThat(snapshot()).as("移動元・移動先のフォルダとファイルは変わらない").isEqualTo(before);
        soft.assertAll();
        verifyNoInteractions(r2StorageService);
    }

    // ── AC-3・4・16・20・23 非公開チームの元管理者のフォルダ管理・リンク管理（R8〜R11） ──────────

    @ParameterizedTest(name = "[{0} {1} 配下あり={2}]")
    @MethodSource("manageCases")
    @DisplayName("AC-3／4／16／20／23 非公開チームの元管理者のフォルダ管理（R8〜R10）・リンク管理（R11a〜c）は、佐藤さん・不在 ID と"
            + "status・code・message が一致し（CMP-261222-1959）、対象自身・子孫・使用量・ACL・リンクが変わらない")
    void ac03_manageRejected(Route route, Former former, boolean withContents) throws Exception {
        World w = world(Scope.PRIVATE_TEAM, Role.ADMIN);
        Long actor = former(former);
        Fixture f = fixture(w, actor, withContents);
        String before = snapshot();
        clearInvocations(r2StorageService);

        MvcResult outsiderResult = http(request(route, w, f, false), sato);
        String outsider = fingerprint(outsiderResult);
        String absent = fingerprint(http(request(route, w, f, true), actor));
        MvcResult gotResult = http(request(route, w, f, false), actor);

        SoftAssertions soft = new SoftAssertions();
        soft.assertThat(outsider).as("前提: 佐藤さん").startsWith(route.rejection());
        soft.assertThat(absent).as("前提: 不在 ID").isEqualTo(outsider);
        soft.assertThat(fingerprint(gotResult)).as("元管理者 %s の %s は佐藤さん・不在 ID と同一", former, route).isEqualTo(outsider);
        soft.assertThat(gotResult.getResponse().getContentAsString()).as("リンク・フォルダの中身を返さない")
                .doesNotContain("\"data\"");
        soft.assertThat(snapshot()).as("対象フォルダ自身・子孫フォルダ・ファイル・版・ACL・使用量・リンクは変わらない").isEqualTo(before);
        soft.assertAll();
        verifyNoInteractions(r2StorageService);
        assertRowsLockable(f);
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Former.class)
    @DisplayName("AC-16 リンク一覧（GET）: 在籍ありの部長は 200 で 1 件、元管理者（SYSTEM_ADMIN 兼任を含む）とチームロールの無い SYSTEM_ADMIN は"
            + "佐藤さん・不在ファイルと同じ 404 FILE_SHARING_002 でリンクを返さない（Q3: 管理操作は GET でも免除を効かせない。CMP-261222-1959）")
    void ac16_linkList(Former former) throws Exception {
        World w = world(Scope.PRIVATE_TEAM, Role.ADMIN);
        Fixture f = fixture(w, null, true);
        MvcResult base = http(get("/api/v1/files/{id}/links", f.file()), privBucho);
        assertThat(outcome(base)).as("前提: 在籍ありの部長").isEqualTo("200");
        assertThat(ids(base)).as("前提: リンクの ID 集合").containsExactly(f.link());
        String outsider = fingerprint(http(get("/api/v1/files/{id}/links", f.file()), sato));
        assertThat(outsider).as("前提: 佐藤さん").startsWith(FILE_NOT_FOUND);
        SoftAssertions soft = new SoftAssertions();
        for (Long actor : List.of(former(former), sysadmin)) {
            soft.assertThat(fingerprint(http(get("/api/v1/files/{id}/links", absentId()), actor))).as("不在ファイル actor=" + actor)
                    .isEqualTo(outsider);
            MvcResult got = http(get("/api/v1/files/{id}/links", f.file()), actor);
            soft.assertThat(fingerprint(got)).as("actor=" + actor).isEqualTo(outsider);
            soft.assertThat(got.getResponse().getContentAsString()).as("リンクを返さない").doesNotContain("\"data\"");
        }
        soft.assertAll();
    }

    // ── AC-6 非公開チームの在籍ありの管理者 ─────────────────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("privateMemberAdminCases")
    @DisplayName("AC-6 非公開チームの在籍ありの部長・副部長は R1〜R11 が従来どおり（status・応答の業務項目・DB 効果が公開チームの在籍ありの同ロールと同一。"
            + "リンク作成だけは 403 FILE_SHARING_021）")
    void ac06_privateMemberAdmin(Route route, Role role) throws Exception {
        World priv = world(Scope.PRIVATE_TEAM, role);
        World pub = world(Scope.PUBLIC_TEAM, role);
        Map<String, Object> got = run(route, priv, priv.memberAdmin(), true);
        if (route == Route.R11B_LINK_CREATE) {
            assertThat(got.get("status")).as("非公開チームのファイルにはリンクを作らない").isEqualTo(LINK_MEMBERS_ONLY);
            assertThat(got.get("linksDelta")).as("リンクの行は増えない").isEqualTo(0L);
            return;
        }
        assertThat(got.get("status")).as("在籍ありの管理者 %s", route).isEqualTo(route.success());
        assertThat(got).as("公開チームの在籍ありの同ロールと同じ効果").isEqualTo(run(route, pub, pub.memberAdmin(), true));
    }

    static Stream<Arguments> privateMemberAdminCases() {
        return Arrays.stream(Route.values()).flatMap(r -> Stream.of(Arguments.of(r, Role.ADMIN), Arguments.of(r, Role.DEPUTY_ADMIN)));
    }

    // ── AC-7・8 公開チーム・組織のロールだけの管理者 ────────────────────────

    @ParameterizedTest(name = "[{0} {1} {2}]")
    @MethodSource("openScopeRoutes")
    @DisplayName("AC-7／8 公開チーム・組織のロールだけの部長・副部長は、status・応答の業務項目・DB 効果が在籍ありの同ロールと同一"
            + "（組織はチームのフォルダ管理 R8・R9 を除く）")
    void ac07_ac08_roleOnlyOpenScopes(Scope scope, Role role, Route route) throws Exception {
        World w = world(scope, role);
        Map<String, Object> base = run(route, w, w.memberAdmin(), true);
        assertThat(base.get("status")).as("前提: 在籍ありの管理者 %s", route).isEqualTo(route.success());
        assertThat(run(route, w, w.roleOnly(), true)).as("ロールだけの管理者").isEqualTo(base);
    }

    static Stream<Arguments> openScopeRoutes() {
        return openScopes().flatMap(a -> Arrays.stream(Route.values())
                .filter(r -> a.get()[0] != Scope.ORGANIZATION || !r.teamOnly())
                .map(r -> Arguments.of(a.get()[0], a.get()[1], r)));
    }

    // ── AC-9 MANAGE_FILES ───────────────────────────────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("allScopeRoutes")
    @DisplayName("AC-9 MANAGE_FILES を持つ山田さんは 3 スコープで R1〜R7 が在籍ありの部長と同じ効果、R8〜R11 は 403 COMMON_002 のまま")
    void ac09_manageFilesMember(Scope scope, Route route) throws Exception {
        World w = world(scope, Role.ADMIN);
        Map<String, Object> got = run(route, w, w.manageFilesMember(), true);
        if (route.fileWrite()) {
            assertThat(got).as("山田さん %s", route).isEqualTo(run(route, w, w.memberAdmin(), true));
        } else {
            assertThat(got.get("status")).as("山田さん %s", route).isEqualTo(NOT_MEMBER);
        }
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("allScopeRoutes")
    @DisplayName("AC-9 MANAGE_FILES の無い鈴木さんは 3 スコープで R1〜R7 が 400 FILE_SHARING_015、R8〜R11 は 403 COMMON_002 のまま")
    void ac09_noPermissionMember(Scope scope, Route route) throws Exception {
        World w = world(scope, Role.ADMIN);
        Fixture f = fixture(w, w.plainMember(), true);
        String before = snapshot();
        String got = fingerprint(http(request(route, w, f, false), w.plainMember()));
        assertThat(got).as("鈴木さん %s", route).startsWith(route.fileWrite() ? NO_PERMISSION : NOT_MEMBER);
        assertThat(snapshot()).as("DB は変わらない").isEqualTo(before);
    }

    static Stream<Arguments> allScopeRoutes() {
        return Arrays.stream(Scope.values()).flatMap(s -> Arrays.stream(Route.values())
                .filter(r -> s != Scope.ORGANIZATION || !r.teamOnly())
                .map(r -> Arguments.of(s, r)));
    }

    // ── AC-10 部外者 ─────────────────────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = Route.class, names = {"R8_FOLDER_PATCH", "R9_FOLDER_DELETE", "R10_FOLDER_CASCADE",
            "R11A_LINK_LIST", "R11B_LINK_CREATE", "R11C_LINK_DELETE"})
    @DisplayName("AC-10 佐藤さん・野球部の部長・チームロールの無い SYSTEM_ADMIN の公開チームのフォルダ管理・リンク管理は不在 ID と同一の 404"
            + "（CMP-261222-1959。R1〜R7 は SharedFileWriteAuthzIT）")
    void ac10_outsidersManage(Route route) throws Exception {
        World w = world(Scope.PUBLIC_TEAM, Role.ADMIN);
        Fixture f = fixture(w, null, true);
        String before = snapshot();
        SoftAssertions soft = new SoftAssertions();
        for (Long actor : List.of(sato, yakyuBucho, sysadmin)) {
            String absent = fingerprint(http(request(route, w, f, true), actor));
            soft.assertThat(fingerprint(http(request(route, w, f, false), actor))).as("actor=" + actor)
                    .isEqualTo(absent).startsWith(route.rejection());
        }
        soft.assertThat(snapshot()).isEqualTo(before);
        soft.assertAll();
    }

    // ── AC-12 凍結中・退会猶予中 ─────────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Route.class)
    @DisplayName("AC-12 公開チームのロールだけの部長が凍結中・退会猶予中なら、R1〜R11 で佐藤さん・不在 ID と同じ拒否"
            + "（R8〜R11 の不在 ID との一致は CMP-261222-1959）")
    void ac12_frozenOrWithdrawing(Route route) throws Exception {
        World w = world(Scope.PUBLIC_TEAM, Role.ADMIN);
        Fixture f = fixture(w, frozenRoleOnlyBucho, true);
        String before = snapshot();
        String outsider = fingerprint(http(request(route, w, f, false), sato));
        SoftAssertions soft = new SoftAssertions();
        soft.assertThat(outsider).as("前提: 佐藤さん").startsWith(route.rejection())
                .isEqualTo(fingerprint(http(request(route, w, f, true), sato)));
        for (Long actor : List.of(frozenRoleOnlyBucho, withdrawingRoleOnlyBucho)) {
            soft.assertThat(fingerprint(http(request(route, w, f, false), actor))).as("actor=" + actor).isEqualTo(outsider);
        }
        soft.assertThat(snapshot()).isEqualTo(before);
        soft.assertAll();
    }

    // ── AC-13 フォルダ作成（R12） ───────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Former.class)
    @DisplayName("AC-13 回帰: 非公開チームの元管理者のフォルダ作成（/teams/{id}/folders・/files/folders）は佐藤さんと同じ 403 のままで、フォルダは増えない")
    void ac13_folderCreateStaysClosed(Former former) throws Exception {
        long before = count("SELECT COUNT(*) FROM shared_folders WHERE team_id = ?", privateSoccer);
        SoftAssertions soft = new SoftAssertions();
        for (int i = 0; i < 2; i++) {
            final int route = i;
            java.util.function.Supplier<MockHttpServletRequestBuilder> request = () -> route == 0
                    ? json(post("/api/v1/teams/{id}/folders", privateSoccer), Map.of("name", "2206 元部長のフォルダ", "scopeType", "TEAM"))
                    : json(post("/api/v1/files/folders"), Map.of("name", "2206 元部長のフォルダ", "scopeType", "TEAM",
                            "scopeId", privateSoccer.toString()));
            String outsider = fingerprint(http(request.get(), sato));
            soft.assertThat(outsider).as("前提: 佐藤さん " + route).startsWith("403");
            soft.assertThat(fingerprint(http(request.get(), former(former)))).as("元管理者 " + route).isEqualTo(outsider);
        }
        soft.assertThat(count("SELECT COUNT(*) FROM shared_folders WHERE team_id = ?", privateSoccer)).isEqualTo(before);
        soft.assertAll();
    }

    // ── AC-14 照会回数・ロック ──────────────────────────────────────────

    @Test
    @DisplayName("AC-14a 非公開チームの元部長の配下ごと削除（R10）の拒否は、配下 1 件と 10 件で SQL 本数が同じ（拒否が配下件数に依存しない）")
    void ac14a_rejectionQueryCountIndependentOfSubtree() throws Exception {
        World w = world(Scope.PRIVATE_TEAM, Role.ADMIN);
        long warm = subtree(w, 1);
        sqlCount(delete("/api/v1/files/folders/{id}", warm), privRoleOnlyBucho);
        long one = subtree(w, 1);
        long ten = subtree(w, 10);
        long countOne = sqlCount(delete("/api/v1/files/folders/{id}", one), privRoleOnlyBucho);
        long countTen = sqlCount(delete("/api/v1/files/folders/{id}", ten), privRoleOnlyBucho);
        assertThat(countTen).as("配下 1 件=%d と 10 件の SQL 本数", countOne).isEqualTo(countOne);
        assertThat(count("SELECT COUNT(*) FROM shared_folders WHERE id IN (?, ?) AND deleted_at IS NOT NULL", one, ten))
                .as("どちらも削除されない").isZero();
    }

    @Test
    @DisplayName("AC-14b／21 非公開チームの元部長の配下ごと削除（R10）の拒否は、部分木の排他ロックを取りに行かない（別取引が子フォルダの行を"
            + "ロックしていても待たずに佐藤さんと同じ 404 FILE_SHARING_001 を返す。CMP-261222-1959）")
    void ac14b_rejectionDoesNotLockSubtree() throws Exception {
        World w = world(Scope.PRIVATE_TEAM, Role.ADMIN);
        long root = subtree(w, 3);
        List<Long> children = jdbc.queryForList("SELECT id FROM shared_folders WHERE parent_id = ?", Long.class, root);
        String outsider = fingerprint(http(delete("/api/v1/files/folders/{id}", root), sato));
        assertThat(outsider).as("前提: 佐藤さん（CMP-261222-1959 で不在フォルダと同一）").startsWith(FOLDER_NOT_FOUND);

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> holder = pool.submit(() -> new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
                jdbc.queryForList("SELECT id FROM shared_folders WHERE id IN (" + join(children) + ") FOR UPDATE");
                locked.countDown();
                try {
                    release.await(120, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
            assertThat(locked.await(10, TimeUnit.SECONDS)).as("前提: 子フォルダの行をロックした").isTrue();
            Future<String> request = pool.submit(() -> fingerprint(http(delete("/api/v1/files/folders/{id}", root),
                    privRoleOnlyBucho)));
            String got;
            try {
                got = request.get(10, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                got = "部分木のロック待ちで 10 秒以内に応答しない";
            }
            release.countDown();
            request.get(120, TimeUnit.SECONDS);
            holder.get(30, TimeUnit.SECONDS);
            assertThat(got).as("元部長の拒否はロックを待たない").isEqualTo(outsider);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(count("SELECT COUNT(*) FROM shared_folders WHERE id = ? AND deleted_at IS NOT NULL", root))
                .as("根は削除されない").isZero();
    }

    /*
     * AC-14c 成功時の SQL 本数（同じ人物・同じデータ・同じ計測範囲。1 回通してから別の新しいデータで 2 回測り小さい方）。
     *
     * 変更前（origin/main a3a4e69986・2026-12-24 試練時）の実測（非公開サッカー部の在籍ありの部長 privBucho。3 回とも同値）:
     *   R3 版の追加 = 18 本、R10 配下ごと削除（子フォルダ 1・ファイル 2）= 27 本、R11a リンク一覧 = 8 本。
     * 上限の根拠（照会内訳）: 修正で管理者判定に親チーム上限（ScopeContentAccessGate の isBeyondTeamContentCap）が AND される。
     * 増えるのは非公開チームの判定（teams の公開範囲 1 本）と正式メンバー判定（memberships 1 本）の最大 2 本で、件数に比例しない。
     * よって上限 = 変更前の実測 + 2。これを超える増分は判定の重複か件数比例の回帰。
     */
    private static final long BASELINE_CREATE_VERSION = 18L;
    private static final long BASELINE_CASCADE_DELETE = 27L;
    private static final long BASELINE_LINK_LIST = 8L;
    private static final long ALLOWED_GROWTH = 2L;

    @Test
    @DisplayName("AC-14c 非公開チームの在籍ありの部長の成功時の SQL 本数は、変更前の実測 + 2 本（親チーム上限の判定分）以下")
    void ac14c_successQueryCount() throws Exception {
        World w = world(Scope.PRIVATE_TEAM, Role.ADMIN);
        long version = Long.MAX_VALUE;
        long cascade = Long.MAX_VALUE;
        long links = Long.MAX_VALUE;
        for (int i = 0; i < 3; i++) {
            Fixture f = fixture(w, privBucho, true);
            long v = sqlCount(json(post("/api/v1/files/{id}/versions", f.file()), versionBody(f.pendingKey())), privBucho);
            long l = sqlCount(get("/api/v1/files/{id}/links", f.file()), privBucho);
            long c = sqlCount(delete("/api/v1/files/folders/{id}", f.folder()), privBucho);
            if (i > 0) {
                // 1 回目は温め（ロール解決などのキャッシュ）
                version = Math.min(version, v);
                links = Math.min(links, l);
                cascade = Math.min(cascade, c);
            }
        }
        System.out.printf("AC-14c 実測 createVersion=%d cascadeDelete=%d linkList=%d%n", version, cascade, links);
        SoftAssertions soft = new SoftAssertions();
        soft.assertThat(version).as("R3 版の追加（変更前 %d 本）", BASELINE_CREATE_VERSION)
                .isLessThanOrEqualTo(BASELINE_CREATE_VERSION + ALLOWED_GROWTH);
        soft.assertThat(cascade).as("R10 配下ごと削除（変更前 %d 本）", BASELINE_CASCADE_DELETE)
                .isLessThanOrEqualTo(BASELINE_CASCADE_DELETE + ALLOWED_GROWTH);
        soft.assertThat(links).as("R11a リンク一覧（変更前 %d 本）", BASELINE_LINK_LIST)
                .isLessThanOrEqualTo(BASELINE_LINK_LIST + ALLOWED_GROWTH);
        soft.assertAll();
    }

    // ── AC-20 R9 と R10 の削除範囲 ──────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = Scope.class, names = {"PUBLIC_TEAM", "PRIVATE_TEAM"})
    @DisplayName("AC-20 成功時の削除範囲: R9（/teams/{id}/folders/{id}）は対象フォルダだけを論理削除し配下と使用量は不変、"
            + "R10（/files/folders/{id}）は配下ごと論理削除して容量を解放する")
    void ac20_deleteScopes(Scope scope) throws Exception {
        World w = world(scope, Role.ADMIN);
        Map<String, Object> single = run(Route.R9_FOLDER_DELETE, w, w.memberAdmin(), true);
        assertThat(single).as("R9").containsEntry("status", "204").containsEntry("rootDeleted", true)
                .containsEntry("childDeleted", false).containsEntry("filesDeleted", 0L).containsEntry("usedDelta", 0L);
        Map<String, Object> cascade = run(Route.R10_FOLDER_CASCADE, w, w.memberAdmin(), true);
        assertThat(cascade).as("R10").containsEntry("status", "204").containsEntry("rootDeleted", true)
                .containsEntry("childDeleted", true).containsEntry("filesDeleted", 2L)
                .containsEntry("usedDelta", -2 * FILE_SIZE);
    }

    // ── AC-22 個人スコープ ──────────────────────────────────────────────

    @Test
    @DisplayName("AC-22 個人フォルダ: 所有者本人は配下ごと削除・リンク一覧ができ、他人（非公開チームの元部長・在籍ありの部長・佐藤さん）は"
            + "配下ごと削除が従来どおり 404 FILE_SHARING_001、リンク一覧は不在ファイルと同一の 404 FILE_SHARING_002（CMP-261222-1959）で何も変わらない"
            + "（R1〜R7 は SharedFileWriteAuthzIT.PersonalScope）")
    void ac22_personal() throws Exception {
        Long owner = privYamada;
        subscription("PERSONAL", owner);
        long personal = folder("PERSONAL", "user_id", owner, owner, null);
        StorageAclScope scope = StorageAclScope.personal(owner);
        long fileId = file(personal, owner, scope, null, false);
        String before = snapshot();
        SoftAssertions soft = new SoftAssertions();
        for (Long other : List.of(privRoleOnlyBucho, privBucho, sato)) {
            soft.assertThat(fingerprint(http(delete("/api/v1/files/folders/{id}", personal), other)))
                    .as("他人の配下ごと削除 actor=" + other).startsWith(FOLDER_NOT_FOUND);
            soft.assertThat(fingerprint(http(get("/api/v1/files/{id}/links", fileId), other)))
                    .as("他人のリンク一覧 actor=" + other).startsWith(FILE_NOT_FOUND)
                    .isEqualTo(fingerprint(http(get("/api/v1/files/{id}/links", absentId()), other)));
        }
        soft.assertThat(snapshot()).as("他人の操作で何も変わらない").isEqualTo(before);
        soft.assertThat(outcome(http(get("/api/v1/files/{id}/links", fileId), owner))).as("所有者のリンク一覧").isEqualTo("200");
        soft.assertThat(outcome(http(delete("/api/v1/files/folders/{id}", personal), owner))).as("所有者の削除").isEqualTo("204");
        soft.assertAll();
    }

    // ── 経路の要求 ───────────────────────────────────────────────────────

    /**
     * 経路の要求を作る（呼ぶたびに作り直す）。
     *
     * @param absent true なら対象 ID を不在 ID にする（R1・R2・R8〜R10 はフォルダ、R3〜R7・R11a・b はファイル、R11c はリンク。
     *               R11c のパスの fileId はリンクの照合に使われないので実在のまま〔CMP-261223-0911〕）
     */
    private MockHttpServletRequestBuilder request(Route route, World w, Fixture f, boolean absent) {
        long folderId = absent ? absentId() : f.folder();
        long fileId = absent ? absentId() : (f.file() == null ? absentId() : f.file());
        return switch (route) {
            case R1_PRESIGN -> json(post("/api/v1/files/presign-upload"), Map.of("folderId", folderId,
                    "fileName", "2206 議事録.txt", "contentType", "text/plain", "fileSize", FILE_SIZE));
            case R2_CREATE -> json(post("/api/v1/files"), Map.of("folderId", folderId, "name", "2206 新しい資料.txt",
                    "fileKey", f.pendingKey(), "fileSize", FILE_SIZE, "contentType", "text/plain"));
            case R3_VERSION -> json(post("/api/v1/files/{id}/versions", fileId), versionBody(f.pendingKey()));
            case R4_RENAME -> json(patch("/api/v1/files/{id}", fileId), Map.of("name", "2206 改名.txt"));
            case R4_DESCRIPTION -> json(patch("/api/v1/files/{id}", fileId), Map.of("description", "2206 説明だけ変える"));
            case R4_MULTI -> json(patch("/api/v1/files/{id}", fileId), Map.of("name", "2206 まとめて.txt",
                    "description", "2206 まとめて変える", "minVisibleRole", "ADMINS_AND_ABOVE", "downloadDisabled", true));
            case R5_MOVE -> json(patch("/api/v1/files/{id}", fileId), Map.of("folderId", f.other()));
            case R6_VISIBILITY -> json(patch("/api/v1/files/{id}", fileId),
                    Map.of("minVisibleRole", "ADMINS_AND_ABOVE", "downloadDisabled", true));
            case R7_DELETE -> delete("/api/v1/files/{id}", fileId);
            case R8_FOLDER_PATCH -> json(patch("/api/v1/teams/{t}/folders/{id}", w.scopeId(), f.folder()),
                    Map.of("name", "2206 改名フォルダ", "description", "2206 フォルダの説明", "parentId", f.other(),
                            "minVisibleRole", "ADMINS_AND_ABOVE", "downloadDisabled", true));
            case R9_FOLDER_DELETE -> delete("/api/v1/teams/{t}/folders/{id}", w.scopeId(), f.folder());
            case R10_FOLDER_CASCADE -> delete("/api/v1/files/folders/{id}", f.folder());
            case R11A_LINK_LIST -> get("/api/v1/files/{id}/links", fileId);
            case R11B_LINK_CREATE -> json(post("/api/v1/files/{id}/links", fileId),
                    Map.of("expiresAt", LocalDateTime.now().plusDays(7).withNano(0).toString(), "downloadAllowed", false));
            case R11C_LINK_DELETE -> delete("/api/v1/files/{id}/links/{linkId}",
                    f.file() == null ? absentId() : f.file(), absent ? absentId() : f.link());
        };
    }

    /**
     * 新しいデータで経路を 1 回実行し、status と、人物・ID・日時に依存しない形にした応答の業務項目・DB 効果を返す
     * （同じ経路なら人物によらず同じ値になる。Codex 軍議検分 medium-6）。
     */
    private Map<String, Object> run(Route route, World w, Long actor, boolean withContents) throws Exception {
        Fixture f = fixture(w, actor, withContents);
        long usedBefore = usedBytes(w);
        long filesBefore = count("SELECT COUNT(*) FROM shared_files WHERE folder_id = ?", f.folder());
        long linksBefore = count("SELECT COUNT(*) FROM shared_file_links WHERE file_id = ?", f.file());
        long aclBefore = count("SELECT COUNT(*) FROM storage_acls WHERE parent_content_reference_type = 'SHARED_FOLDER' "
                + "AND parent_content_reference_key = ?", Long.toString(f.folder()));
        MvcResult result = http(request(route, w, f, false), actor);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("status", outcome(result));
        JsonNode data = data(result);
        switch (route) {
            case R1_PRESIGN -> {
                String key = data.path("fileKey").asText("");
                keys.add(key);
                m.put("fileKeyInScope", key.matches("files/" + w.scopeType() + "/" + w.scopeId() + "/[0-9a-f-]{36}\\.\\w+"));
                m.put("uploadUrlForKey", data.path("uploadUrl").asText("").equals(UPLOAD_URL_PREFIX + key));
                m.put("expiresInSeconds", data.path("expiresInSeconds").asLong());
                m.put("aclDelta", count("SELECT COUNT(*) FROM storage_acls WHERE parent_content_reference_type = "
                        + "'SHARED_FOLDER' AND parent_content_reference_key = ?", Long.toString(f.folder())) - aclBefore);
                m.put("pendingOwnedByActor", count("SELECT COUNT(*) FROM storage_acls WHERE file_key = ? AND owner_id = ? "
                        + "AND status = 'PENDING'", key, actor));
            }
            case R2_CREATE -> {
                m.put("folderId", data.path("folderId").asLong() == f.folder());
                m.put("name", data.path("name").asText());
                m.put("createdByActor", data.path("createdBy").asLong() == actor);
                m.put("currentVersion", data.path("currentVersion").asInt());
                m.put("filesDelta", count("SELECT COUNT(*) FROM shared_files WHERE folder_id = ?", f.folder()) - filesBefore);
                m.put("versions", count("SELECT COUNT(*) FROM shared_file_versions WHERE file_id = ?", data.path("id").asLong()));
                m.put("aclStatus", aclStatus(f.pendingKey()));
                m.put("usedDelta", usedBytes(w) - usedBefore);
            }
            case R3_VERSION -> {
                m.put("versionNumber", data.path("versionNumber").asInt());
                m.put("uploadedByActor", data.path("uploadedBy").asLong() == actor);
                m.put("fileKey", data.path("fileKey").asText().equals(f.pendingKey()));
                m.put("currentVersion", count("SELECT current_version FROM shared_files WHERE id = ?", f.file()));
                m.put("versions", count("SELECT COUNT(*) FROM shared_file_versions WHERE file_id = ?", f.file()));
                m.put("aclStatus", aclStatus(f.pendingKey()));
                m.put("usedDelta", usedBytes(w) - usedBefore);
            }
            case R4_RENAME, R4_DESCRIPTION, R4_MULTI, R5_MOVE, R6_VISIBILITY -> {
                m.put("name", data.path("name").asText());
                m.put("description", data.path("description").asText(null));
                m.put("movedToOther", data.path("folderId").asLong() == f.other());
                m.put("minVisibleRole", data.path("minVisibleRole").asText(null));
                m.put("downloadDisabled", data.path("downloadDisabled").asBoolean());
                m.put("db", jdbc.queryForMap("SELECT name, description, folder_id = ? AS moved, min_visible_role, "
                        + "download_disabled FROM shared_files WHERE id = ?", f.other(), f.file()).toString());
            }
            case R7_DELETE -> {
                m.put("deleted", count("SELECT COUNT(*) FROM shared_files WHERE id = ? AND deleted_at IS NOT NULL", f.file()));
                m.put("usedDelta", usedBytes(w) - usedBefore);
                m.put("aclStatus", aclStatusOfFile(f.file()));
            }
            case R8_FOLDER_PATCH -> {
                m.put("name", data.path("name").asText());
                m.put("description", data.path("description").asText(null));
                m.put("parentIsOther", data.path("parentId").asLong() == f.other());
                m.put("minVisibleRole", data.path("minVisibleRole").asText(null));
                m.put("downloadDisabled", data.path("downloadDisabled").asBoolean());
                m.put("db", jdbc.queryForMap("SELECT name, description, parent_id = ? AS reparented, min_visible_role, "
                        + "download_disabled FROM shared_folders WHERE id = ?", f.other(), f.folder()).toString());
            }
            case R9_FOLDER_DELETE, R10_FOLDER_CASCADE -> {
                m.put("rootDeleted", deleted("shared_folders", f.folder()));
                m.put("childDeleted", f.child() != null && deleted("shared_folders", f.child()));
                m.put("otherDeleted", deleted("shared_folders", f.other()));
                m.put("filesDeleted", f.file() == null ? 0L : count("SELECT COUNT(*) FROM shared_files WHERE id IN (?, ?) "
                        + "AND deleted_at IS NOT NULL", f.file(), f.childFile()));
                m.put("usedDelta", usedBytes(w) - usedBefore);
                m.put("aclStatus", f.file() == null ? "-" : aclStatusOfFile(f.file()) + "/" + aclStatusOfFile(f.childFile()));
            }
            case R11A_LINK_LIST -> {
                List<Long> ids = idsOf(data);
                m.put("links", ids.size());
                m.put("isFixtureLink", ids.equals(List.of(f.link())));
                m.put("fileId", data.path(0).path("fileId").asLong() == f.file());
            }
            case R11B_LINK_CREATE -> {
                m.put("tokenIssued", !data.path("token").asText("").isBlank());
                m.put("fileId", data.path("fileId").asLong() == f.file());
                m.put("createdByActor", data.path("createdBy").asLong() == actor);
                m.put("downloadAllowed", data.path("downloadAllowed").asBoolean());
                m.put("linksDelta", count("SELECT COUNT(*) FROM shared_file_links WHERE file_id = ?", f.file()) - linksBefore);
            }
            case R11C_LINK_DELETE -> m.put("linkGone", count("SELECT COUNT(*) FROM shared_file_links WHERE id = ?", f.link()) == 0);
        }
        // 実行ごとに変わる UUID（データの名前・キー）は比較から外す
        m.replaceAll((k, v) -> v instanceof String text ? text.replaceAll("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<uuid>") : v);
        return m;
    }

    // ── 計測・ロック ────────────────────────────────────────────────────

    /** 1 要求の SQL 本数（Hibernate の prepareStatementCount）。応答は問わない。 */
    private long sqlCount(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean originallyEnabled = stats.isStatisticsEnabled();
        request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, roles(actor)));
        try {
            stats.setStatisticsEnabled(true);
            stats.clear();
            MvcResult result = mvc.perform(request).andReturn();
            long prepared = stats.getPrepareStatementCount();
            System.out.printf("AC-14 実測 actor=%d status=%s prepareStatementCount=%d%n", actor, outcome(result), prepared);
            return prepared;
        } finally {
            stats.setStatisticsEnabled(originallyEnabled);
        }
    }

    /** AC-21: 応答の後、別の取引から対象のフォルダ・ファイルの行を待たずにロックできる（拒否がロックを残さない）。 */
    private void assertRowsLockable(Fixture f) {
        List<Long> folderIds = new ArrayList<>(List.of(f.folder(), f.other()));
        if (f.child() != null) {
            folderIds.add(f.child());
        }
        List<Long> fileIds = new ArrayList<>();
        if (f.file() != null) {
            fileIds.add(f.file());
            fileIds.add(f.childFile());
        }
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            assertThat(jdbc.queryForList("SELECT id FROM shared_folders WHERE id IN (" + join(folderIds)
                    + ") FOR UPDATE NOWAIT", Long.class)).as("フォルダの行").hasSize(folderIds.size());
            if (!fileIds.isEmpty()) {
                assertThat(jdbc.queryForList("SELECT id FROM shared_files WHERE id IN (" + join(fileIds)
                        + ") FOR UPDATE NOWAIT", Long.class)).as("ファイルの行").hasSize(fileIds.size());
            }
        });
    }

    // ── 準備 ──────────────────────────────────────────────────────────────

    /**
     * 1 試験分のデータを作る: ルート（子フォルダ・ファイル 2 件・リンク 1 件つき、または空）と同じスコープの別のルート。
     *
     * @param pendingOwner 有効な pending の所有者（null なら pending を作らない）
     */
    private Fixture fixture(World w, Long pendingOwner, boolean withContents) {
        long root = folder(w);
        long other = folder(w);
        Long child = null;
        Long fileId = null;
        Long childFile = null;
        Long link = null;
        if (withContents) {
            String column = "TEAM".equals(w.scopeType()) ? "team_id" : "organization_id";
            child = folder(w.scopeType(), column, w.scopeId(), w.memberAdmin(), root);
            fileId = file(root, w.memberAdmin(), w.aclScope(), null, false);
            childFile = file(child, w.memberAdmin(), w.aclScope(), null, false);
            link = link(fileId, w.memberAdmin());
        }
        String key = pendingOwner == null ? null : pending(pendingOwner, w.aclScope(), root);
        return new Fixture(root, other, child, fileId, childFile, link, key);
    }

    /** 子フォルダを {@code children} 件（それぞれファイル 1 件つき）持つルートフォルダ。 */
    private long subtree(World w, int children) {
        long root = folder(w);
        for (int i = 0; i < children; i++) {
            long child = folder(w.scopeType(), "team_id", w.scopeId(), w.memberAdmin(), root);
            file(child, w.memberAdmin(), w.aclScope(), null, false);
        }
        return root;
    }

    private Long team(String name) {
        Long id = TeamOrgFixtureHelper.insertTeam(em, name, shortSlug("a2206-"));
        teams.add(id);
        return id;
    }

    private Long organization(String name) {
        Long id = TeamOrgFixtureHelper.insertOrganization(em, name, shortSlug("a2206o-"));
        organizations.add(id);
        return id;
    }

    private static String shortSlug(String prefix) {
        return prefix + Long.toString(System.nanoTime(), 36) + ThreadLocalRandom.current().nextInt(100);
    }

    private Long user() {
        Long id = 7_261_224_220_000L + ThreadLocalRandom.current().nextLong(100_000_000L);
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

    /** MEMBER 向けの権限グループから MANAGE_FILES を与える（SharedFileWriteAuthzIT と同じ作り方）。 */
    private void grantMemberManageFiles(Long userId, Long teamId, Long organizationId) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT 'MANAGE_FILES', 'MANAGE_FILES', 'TEAM', NOW(), NOW() FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'MANAGE_FILES')")
                .executeUpdate();
        String groupName = "w2206-pg-" + UUID.randomUUID();
        em.createNativeQuery("INSERT INTO permission_groups (team_id, organization_id, target_role, name, "
                        + "created_at, updated_at) VALUES (:tid, :oid, 'MEMBER', :name, NOW(), NOW())")
                .setParameter("tid", teamId).setParameter("oid", organizationId).setParameter("name", groupName)
                .executeUpdate();
        Long groupId = ((Number) em.createNativeQuery("SELECT id FROM permission_groups WHERE name = :name")
                .setParameter("name", groupName).getSingleResult()).longValue();
        permissionGroups.add(groupId);
        em.createNativeQuery("INSERT INTO permission_group_permissions (group_id, permission_id, created_at) "
                        + "SELECT :gid, p.id, NOW() FROM permissions p WHERE p.name = 'MANAGE_FILES'")
                .setParameter("gid", groupId).executeUpdate();
        em.createNativeQuery("INSERT INTO user_permission_groups (user_id, group_id, created_at) VALUES (:uid, :gid, NOW())")
                .setParameter("uid", userId).setParameter("gid", groupId).executeUpdate();
    }

    private Long folder(String scopeType, String scopeColumn, Long scopeId, Long createdBy, Long parentId) {
        Long id = insert("INSERT INTO shared_folders (scope_type, " + scopeColumn + ", parent_id, name, description, "
                + "created_by, min_visible_role, download_disabled, version, created_at, updated_at) VALUES ('" + scopeType
                + "', " + scopeId + ", " + (parentId == null ? "NULL" : parentId) + ", '2206 フォルダ " + UUID.randomUUID()
                + "', '2206 元の説明', " + createdBy + ", NULL, 0, 0, NOW(), NOW())");
        folders.add(id);
        return id;
    }

    /** World のスコープのルートにフォルダを作る。 */
    private long folder(World w) {
        String column = "TEAM".equals(w.scopeType()) ? "team_id" : "organization_id";
        return folder(w.scopeType(), column, w.scopeId(), w.memberAdmin(), null);
    }

    private Long subscription(String scopeType, Long scopeId) {
        Long planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('2206 試練', '"
                + scopeType + "', 10000000, NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        plans.add(planId);
        Long id = insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, "
                + "created_at, updated_at) VALUES ('" + scopeType + "', " + scopeId + ", " + planId + ", "
                + INITIAL_USED_BYTES + ", 100, NOW(), NOW())");
        subscriptions.add(id);
        return id;
    }

    /** 版 1 と取り込み済み（CLAIMED）の ACL を持つファイル。 */
    private long file(Long folderId, Long createdBy, StorageAclScope scope, String minVisibleRole, boolean downloadDisabled) {
        String key = "files/2206/" + UUID.randomUUID() + ".txt";
        long fileId = insert("INSERT INTO shared_files (folder_id, name, description, file_key, file_size, content_type, "
                + "created_by, current_version, min_visible_role, download_disabled, version, created_at, updated_at) VALUES ("
                + folderId + ", '2206 議事録 " + UUID.randomUUID() + ".txt', '2206 元の説明', '" + key + "', " + FILE_SIZE
                + ", 'text/plain', " + createdBy + ", 1, " + (minVisibleRole == null ? "NULL" : "'" + minVisibleRole + "'")
                + ", " + (downloadDisabled ? 1 : 0) + ", 0, NOW(), NOW())");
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
        String key = "files/2206/" + UUID.randomUUID() + ".txt";
        keys.add(key);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> storageAclService.registerPending(key,
                ownerId, scope, "text/plain", Duration.ofMinutes(15),
                new StorageAclContentReference("SHARED_FOLDER", folderId.toString())));
        return key;
    }

    /** 共有リンク（非公開チームのファイルは API で作れないので DB 直挿し）。 */
    private long link(long fileId, Long createdBy) {
        String hash = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").substring(0, 64);
        return insert("INSERT INTO shared_file_links (file_id, token_hash, expires_at, access_count, created_by, created_at, "
                + "is_active, download_allowed) VALUES (" + fileId + ", '" + hash + "', NOW(6) + INTERVAL 7 DAY, 0, "
                + createdBy + ", NOW(6), 1, 0)");
    }

    private Long insert(String sql) {
        KeyHolder holder = new GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, Statement.RETURN_GENERATED_KEYS), holder);
        return holder.getKey().longValue();
    }

    private static long absentId() {
        return 9_000_000_000_000L + ThreadLocalRandom.current().nextLong(1_000_000L);
    }

    private static String join(List<Long> ids) {
        return ids.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    // ── DB の直読み ──────────────────────────────────────────────────────

    /**
     * 本試験のフォルダ（名前・説明・親・最低可視ロール・DL 禁止・削除・更新日時・版）、その配下のファイル（同）・版、
     * 本試験の fileKey とフォルダの ACL（状態・期限・取り込み先）、リンク、使用量を DB から直接読んだ文字列。
     */
    private String snapshot() {
        String folderIds = join(folders);
        String files = "SELECT id FROM shared_files WHERE folder_id IN (" + folderIds + ")";
        String keyList = keys.isEmpty() ? "''" : keys.stream().map(k -> "'" + k + "'").collect(Collectors.joining(","));
        StringBuilder sb = new StringBuilder();
        sb.append("folders=").append(jdbc.queryForList("SELECT id, name, description, parent_id, min_visible_role, "
                + "download_disabled, CAST(deleted_at AS CHAR) AS d, CAST(updated_at AS CHAR) AS u, version "
                + "FROM shared_folders WHERE id IN (" + folderIds + ") ORDER BY id"));
        sb.append("\nfiles=").append(jdbc.queryForList("SELECT id, folder_id, name, description, file_key, current_version, "
                + "min_visible_role, download_disabled, CAST(deleted_at AS CHAR) AS d, CAST(updated_at AS CHAR) AS u, version "
                + "FROM shared_files WHERE folder_id IN (" + folderIds + ") ORDER BY id"));
        sb.append("\nversions=").append(jdbc.queryForList("SELECT id, file_id, version_number, file_key, file_size, uploaded_by "
                + "FROM shared_file_versions WHERE file_id IN (" + files + ") ORDER BY id"));
        sb.append("\nacls=").append(jdbc.queryForList("SELECT file_key, owner_id, status, CAST(expires_at AS CHAR) AS e, "
                + "attachment_binding_type, attachment_binding_key FROM storage_acls WHERE file_key IN (" + keyList + ") "
                + "OR (parent_content_reference_type = 'SHARED_FOLDER' AND parent_content_reference_key IN ("
                + folders.stream().map(id -> "'" + id + "'").collect(Collectors.joining(",")) + ")) ORDER BY file_key"));
        sb.append("\nlinks=").append(jdbc.queryForList("SELECT id, file_id, is_active, CAST(expires_at AS CHAR) AS e, "
                + "access_count FROM shared_file_links WHERE file_id IN (" + files + ") ORDER BY id"));
        sb.append("\nusage=").append(jdbc.queryForList("SELECT id, used_bytes, file_count, "
                + "(SELECT COUNT(*) FROM storage_usage_logs l WHERE l.subscription_id = s.id) AS logs "
                + "FROM storage_subscriptions s WHERE id IN (" + join(subscriptions) + ") ORDER BY id"));
        return sb.toString();
    }

    private long usedBytes(World w) {
        return count("SELECT used_bytes FROM storage_subscriptions WHERE id = ?", w.subscriptionId());
    }

    private String aclStatus(String key) {
        List<String> statuses = jdbc.queryForList("SELECT status FROM storage_acls WHERE file_key = ?", String.class, key);
        return statuses.isEmpty() ? "なし" : statuses.get(0);
    }

    private String aclStatusOfFile(long fileId) {
        return aclStatus(jdbc.queryForObject("SELECT file_key FROM shared_file_versions WHERE file_id = ? "
                + "AND version_number = 1", String.class, fileId));
    }

    private boolean deleted(String table, long id) {
        return count("SELECT COUNT(*) FROM " + table + " WHERE id = ? AND deleted_at IS NOT NULL", id) == 1;
    }

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0L : value;
    }

    // ── HTTP と読み取り ──────────────────────────────────────────────────

    private static Map<String, Object> versionBody(String key) {
        Map<String, Object> body = new HashMap<>();
        body.put("fileKey", key);
        body.put("fileSize", FILE_SIZE);
        body.put("contentType", "text/plain");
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

    private JsonNode data(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString();
        return body.isBlank() ? mapper.nullNode() : mapper.readTree(body).path("data");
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
