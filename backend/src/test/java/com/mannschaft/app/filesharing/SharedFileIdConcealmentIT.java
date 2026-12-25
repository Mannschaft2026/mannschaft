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
import org.springframework.beans.factory.annotation.Qualifier;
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
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.mvc.method.RequestMappingInfo;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.sql.Statement;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * CMP-261222-1959 試練（実 DB・実 JWT・実 Security フィルタ）: ファイル共有のフォルダ・ファイル・リンク ID を起点にする経路で、
 * 中身を見られない者（部外者・非公開チームの元管理者など）の応答を、不在 ID と同一の 404 にする
 * （docs/security/01_authorization_baseline.md §3.3.2。軍議 gungi-1959・マスター裁定 2026-12-25 Q1〜Q4 すべて A）。
 *
 * <p>経路（軍議の経路表が正本。{@link Route} がその写しで、AC-18 の番人が Controller の全マッピングと突き合わせる）:</p>
 * <ul>
 *   <li>V1 フォルダ詳細 {@code GET /files/folders/{folderId}}、V2 親フォルダ指定のフォルダ一覧
 *       {@code GET /files/folders?scope_type&scope_id&parent_id}、V3 ファイル一覧 {@code GET /files?folderId}、
 *       V4 チーム指定のフォルダ詳細 {@code GET /teams/{teamId}/folders/{folderId}}、V5 その子フォルダ一覧
 *       {@code GET /teams/{teamId}/folders/{folderId}/children}（Q1=A で 1959 に含める）。見られない者は 404 FILE_SHARING_001。</li>
 *   <li>R8 チームフォルダの更新、R9 チームフォルダの単体削除、R10 フォルダの配下ごと削除（404 FILE_SHARING_001）、
 *       R11a リンク一覧・R11b リンク作成（404 FILE_SHARING_002）、R11c リンク削除（404 FILE_SHARING_007）。</li>
 * </ul>
 *
 * <p>403 のまま固定するもの（意図した差）: 中身を見られるが権限の無い在籍者（鈴木さん・山田さん・公開チームのサポーター）の
 * 管理操作は 403 COMMON_002（Q2=A）、所属者で最低可視ロールが足りない者の V1〜V3 は 403 COMMON_002（Q3=A）。
 * V4・V5 は最低可視ロールを当てない（別 CMP 候補。本 IT は現状の 200 を固定する）。</p>
 *
 * <p>「見られない者」の例外: SYSTEM_ADMIN を兼ねる非公開チームの元部長は、V1〜V3（区分 (a) の判定。GET で SYSTEM_ADMIN の免除が効く。
 * 1725・2206 で確定し、1959 は判定を変えない）では中身が見える（200）ため対象に入れない。V4・V5 と管理操作（区分 (b)）では入れる
 * （{@link #blind}）。</p>
 *
 * <p>比較は status・error.code・error.message の 3 つ（{@link #fingerprint}）を、実在 ID と不在 ID で並べ、さらに絶対値
 * （{@link #FOLDER_NOT_FOUND} など）でも固定する（両方が壊れて偽の緑にならないように）。</p>
 *
 * <p>AC と試験の対応: AC-1・2・6・7・9・10 = {@link #ac01_blindSameAsAbsent}（AC-2 のパス詐称 = {@link #ac02_teamIdSpoofed}、
 * AC-10 のファイル削除済み = {@link #ac10b_linkOfDeletedFile}）、AC-3 = {@link #ac03_minVisibleRoleShortStays403}、
 * AC-8・11（在籍者）= {@link #ac08_ac11_noPermissionMembersStay403}、AC-11（管理者）= {@link #ac11_adminLinkOps}、
 * AC-13 = {@link #ac13_personal}、AC-16 = {@code ac16a}〜{@code ac16d}、AC-17a = {@link #ac17a_unauthenticated}、
 * AC-18 = {@link #ac18_routeTableCoversAllIdMappings}、AC-19 = {@link #ac19_routeTableExpectationsAreUnique}。
 * AC-4・5・12・14・15 は既存 IT（{@code SharedFileRoleOnlyAdminViewIT}・{@code SharedFileRoleOnlyAdminWriteIT}・
 * {@code TournamentScopedFileSharingOracleContractIT}・{@code SharedFileAuxAuthzIT}・{@code SharedFolderScopeContractIT}・
 * {@code FileSharingAuthzScopeContractIT}）、AC-17b は {@code FileSharingAuthzScopeContractIT}。</p>
 *
 * <p>AC-16 は Hibernate の {@link Statistics}（SessionFactory 全体で共有）と行ロックを測るため {@link Isolated} とする。
 * 準備は別の取引でコミットし、{@link #cleanUp()} で作った行だけを消す。{@code @MockitoBean} は外部ストレージ
 * （{@link R2StorageService}）の 1 つだけ（構成キーは {@code SharedFileRoleOnlyAdminWriteIT} と同じ）。</p>
 */
@Isolated
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261222-1959 ファイル共有のフォルダ・ファイル・リンク ID: 中身を見られない者には不在 ID と同一の 404")
class SharedFileIdConcealmentIT extends AbstractMySqlIntegrationTest {

    /** 応答の絶対値（status・error.code・error.message）。 */
    static final String FOLDER_NOT_FOUND = "404 FILE_SHARING_001 フォルダが見つかりません";
    static final String FILE_NOT_FOUND = "404 FILE_SHARING_002 ファイルが見つかりません";
    static final String LINK_NOT_FOUND = "404 FILE_SHARING_007 共有リンクが見つかりません";
    static final String NOT_MEMBER = "403 COMMON_002 この操作を行う権限がありません";
    static final String LINK_MEMBERS_ONLY = "403 FILE_SHARING_021";
    static final String OK = "200";

    private static final long FILE_SIZE = 40L;
    private static final long INITIAL_USED_BYTES = 100_000L;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private StorageAclService storageAclService;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private EntityManager em;
    @Autowired private PlatformTransactionManager transactionManager;
    @Autowired @Qualifier("requestMappingHandlerMapping") private RequestMappingHandlerMapping handlerMapping;

    /** 外部ストレージの presign だけを差し替える（CI には AWS の資格情報が無い。SharedFileRoleOnlyAdminWriteIT と同じ）。 */
    @MockitoBean private R2StorageService r2StorageService;

    private final List<Long> users = new ArrayList<>();
    private final List<Long> teams = new ArrayList<>();
    private final List<Long> organizations = new ArrayList<>();
    private final List<Long> folders = new ArrayList<>();
    private final List<Long> plans = new ArrayList<>();
    private final List<Long> subscriptions = new ArrayList<>();
    private final List<Long> permissionGroups = new ArrayList<>();
    private final List<String> keys = new ArrayList<>();
    private final Set<Long> systemAdmins = new HashSet<>();

    private Long soccer;
    private Long privateSoccer;
    private Long baseball;
    private Long org;
    private Long otherOrg;

    /** 公開サッカー部: 在籍ありの部長・副部長、ロールだけの部長・副部長、MANAGE_FILES のある山田さん、無い鈴木さん、サポーター。 */
    private Long bucho;
    private Long fukubucho;
    private Long roleOnlyBucho;
    private Long roleOnlyFukubucho;
    private Long yamada;
    private Long suzuki;
    private Long supporter;
    /** 非公開サッカー部: 在籍ありの部長・副部長、山田さん・鈴木さん、元部長・元副部長（ロールだけ）、退部した元部長、SYSTEM_ADMIN を兼ねる元部長。 */
    private Long privBucho;
    private Long privFukubucho;
    private Long privYamada;
    private Long privSuzuki;
    private Long privRoleOnlyBucho;
    private Long privRoleOnlyFukubucho;
    private Long privLeftBucho;
    private Long privSysadminBucho;
    /** 組織: 在籍ありの ADMIN・DEPUTY_ADMIN、ロールだけの ADMIN、山田さん・鈴木さん。 */
    private Long orgAdmin;
    private Long orgDeputy;
    private Long orgRoleOnlyAdmin;
    private Long orgYamada;
    private Long orgSuzuki;
    /** 部外者: 佐藤さん・野球部の部長・チームロールの無い SYSTEM_ADMIN・別組織の ADMIN。 */
    private Long sato;
    private Long yakyuBucho;
    private Long sysadmin;
    private Long otherOrgAdmin;
    /** 公開サッカー部のロールだけの部長で、凍結中・退会猶予中。 */
    private Long frozenRoleOnlyBucho;
    private Long withdrawingRoleOnlyBucho;

    private Long soccerSubscription;
    private Long privateSubscription;
    private Long orgSubscription;

    enum Scope { PUBLIC_TEAM, PRIVATE_TEAM, ORGANIZATION }

    /** 経路の種類。 */
    enum Kind {
        /** フォルダ ID 起点の読み取り（SharedFolderQueryService#authorizeView 系。最低可視ロールを当てる）。 */
        READ,
        /** チームを指定する入口の読み取り（SharedFolderService#checkFolderViewAccess。管理者を先に見ず、最低可視ロールも当てない）。 */
        TEAM_ENTRY,
        /** 管理操作（authorizeDelete 系）。 */
        MANAGE
    }

    /**
     * 経路表（軍議 gungi-1959 §1・マスター裁定 Q1〜Q3 の写し）。列は「見られない者（＝不在 ID）」「中身を見られる在籍者で
     * 権限の無い者／最低可視ロールを満たす所属者」「最低可視ロール不足の所属者」「他人の個人フォルダ・ファイル」。
     * {@code minRoleShort} が null の経路は {@code minRoleShortReason} に対象外の理由を書く（AC-19）。
     */
    enum Route {
        V1_FOLDER_DETAIL(Kind.READ, "GET", "/api/v1/files/folders/{folderId}", FOLDER_NOT_FOUND, OK, NOT_MEMBER,
                FOLDER_NOT_FOUND, null),
        V2_FOLDERS_BY_PARENT(Kind.READ, "GET", "/api/v1/files/folders", FOLDER_NOT_FOUND, OK, NOT_MEMBER,
                FOLDER_NOT_FOUND, null),
        V3_FILES_BY_FOLDER(Kind.READ, "GET", "/api/v1/files", FOLDER_NOT_FOUND, OK, NOT_MEMBER, FOLDER_NOT_FOUND, null),
        V4_TEAM_FOLDER(Kind.TEAM_ENTRY, "GET", "/api/v1/teams/{teamId}/folders/{folderId}", FOLDER_NOT_FOUND, OK, OK,
                FOLDER_NOT_FOUND, null),
        V5_TEAM_CHILDREN(Kind.TEAM_ENTRY, "GET", "/api/v1/teams/{teamId}/folders/{folderId}/children", FOLDER_NOT_FOUND,
                OK, OK, FOLDER_NOT_FOUND, null),
        R8_FOLDER_PATCH(Kind.MANAGE, "PATCH", "/api/v1/teams/{teamId}/folders/{folderId}", FOLDER_NOT_FOUND, NOT_MEMBER,
                null, FOLDER_NOT_FOUND, "管理操作は最低可視ロールを見ない（在籍者は権限の有無だけで 403）"),
        R8_FOLDER_PATCH_NAME_ONLY(Kind.MANAGE, "PATCH", "/api/v1/teams/{teamId}/folders/{folderId}", FOLDER_NOT_FOUND,
                NOT_MEMBER, null, FOLDER_NOT_FOUND, "管理操作は最低可視ロールを見ない（在籍者は権限の有無だけで 403）"),
        R9_FOLDER_DELETE(Kind.MANAGE, "DELETE", "/api/v1/teams/{teamId}/folders/{folderId}", FOLDER_NOT_FOUND, NOT_MEMBER,
                null, FOLDER_NOT_FOUND, "管理操作は最低可視ロールを見ない（在籍者は権限の有無だけで 403）"),
        R10_FOLDER_CASCADE(Kind.MANAGE, "DELETE", "/api/v1/files/folders/{folderId}", FOLDER_NOT_FOUND, NOT_MEMBER, null,
                FOLDER_NOT_FOUND, "管理操作は最低可視ロールを見ない（在籍者は権限の有無だけで 403）"),
        R11A_LINK_LIST(Kind.MANAGE, "GET", "/api/v1/files/{fileId}/links", FILE_NOT_FOUND, NOT_MEMBER, null,
                FILE_NOT_FOUND, "管理操作は最低可視ロールを見ない（在籍者は権限の有無だけで 403）"),
        R11B_LINK_CREATE(Kind.MANAGE, "POST", "/api/v1/files/{fileId}/links", FILE_NOT_FOUND, NOT_MEMBER, null,
                FILE_NOT_FOUND, "管理操作は最低可視ロールを見ない（在籍者は権限の有無だけで 403）"),
        R11C_LINK_DELETE(Kind.MANAGE, "DELETE", "/api/v1/files/{fileId}/links/{linkId}", LINK_NOT_FOUND, NOT_MEMBER, null,
                LINK_NOT_FOUND, "管理操作は最低可視ロールを見ない（在籍者は権限の有無だけで 403）");

        final Kind kind;
        final String method;
        final String path;
        /** 中身を見られない者の応答（不在 ID と同一）。 */
        final String concealed;
        /** 中身を見られる在籍者（鈴木さん・山田さん・サポーター。最低可視ロールは満たす）の応答。 */
        final String member;
        /** 所属者で最低可視ロールが足りない者の応答（null は対象外）。 */
        final String minRoleShort;
        /** 他人の個人フォルダ・ファイルの応答。 */
        final String personalOther;
        /** {@code minRoleShort} が対象外の理由。 */
        final String minRoleShortReason;

        Route(Kind kind, String method, String path, String concealed, String member, String minRoleShort,
              String personalOther, String minRoleShortReason) {
            this.kind = kind;
            this.method = method;
            this.path = path;
            this.concealed = concealed;
            this.member = member;
            this.minRoleShort = minRoleShort;
            this.personalOther = personalOther;
            this.minRoleShortReason = minRoleShortReason;
        }

        /** TeamFolderController の経路（組織・個人の入口は無い）。 */
        boolean teamOnly() {
            return path.startsWith("/api/v1/teams/");
        }

        /** Controller のマッピングの鍵（メソッドとパスの型）。 */
        String mappingKey() {
            return method + " " + path;
        }
    }

    /**
     * 経路表に載せない（1959 では変えない）ID 起点のマッピングと、その理由（AC-18・AC-19）。秘匿済みの経路は回帰だけを見る。
     */
    static final Map<String, String> OUT_OF_SCOPE = new TreeMap<>(Map.ofEntries(
            Map.entry("GET /api/v1/files/{fileId}", "秘匿済み 404 FILE_SHARING_002（CMP-261125-1108・1336）。FileSharingAuthzScopeContractIT"),
            Map.entry("PATCH /api/v1/files/{fileId}", "秘匿済み R4〜R6 404 FILE_SHARING_002（CMP-261224-2206）。SharedFileRoleOnlyAdminWriteIT"),
            Map.entry("DELETE /api/v1/files/{fileId}", "秘匿済み R7 404 FILE_SHARING_002（CMP-261224-2206）。SharedFileRoleOnlyAdminWriteIT"),
            Map.entry("GET /api/v1/files/{fileId}/download-url", "秘匿済み 404 FILE_SHARING_002（1336・1725）。SharedFileRoleOnlyAdminViewIT"),
            Map.entry("GET /api/v1/files/{fileId}/comments", "秘匿済み 404 FILE_SHARING_002（1336）。SharedFileRoleOnlyAdminViewIT"),
            Map.entry("POST /api/v1/files/{fileId}/comments", "秘匿済み 404 FILE_SHARING_002（1336）。SharedFileRoleOnlyAdminViewIT"),
            Map.entry("PATCH /api/v1/files/{fileId}/comments/{commentId}", "付帯機能の秘匿済み（CMP-261222-1602）。SharedFileAuxAuthzIT"),
            Map.entry("DELETE /api/v1/files/{fileId}/comments/{commentId}", "付帯機能の秘匿済み（CMP-261222-1602）。SharedFileAuxAuthzIT"),
            Map.entry("GET /api/v1/files/{fileId}/tags", "付帯機能の秘匿済み（CMP-261222-1602）。SharedFileAuxAuthzIT"),
            Map.entry("POST /api/v1/files/{fileId}/tags", "付帯機能の秘匿済み（CMP-261222-1602）。SharedFileAuxAuthzIT"),
            Map.entry("DELETE /api/v1/files/{fileId}/tags/{tagId}", "付帯機能の秘匿済み（CMP-261222-1602）。SharedFileAuxAuthzIT"),
            Map.entry("POST /api/v1/files/{fileId}/stars", "付帯機能の秘匿済み（CMP-261222-1602）。SharedFileAuxAuthzIT"),
            Map.entry("DELETE /api/v1/files/{fileId}/stars", "付帯機能の秘匿済み（CMP-261222-1602）。SharedFileAuxAuthzIT"),
            Map.entry("GET /api/v1/files/{fileId}/stars/me", "認証主体だけのスターを返す（fileId は検索条件に使わない）。FileSharingAuthzScopeContractIT"),
            Map.entry("GET /api/v1/files/{fileId}/versions", "秘匿済み 404 FILE_SHARING_002（1725）。SharedFileRoleOnlyAdminViewIT"),
            Map.entry("GET /api/v1/files/{fileId}/versions/{versionNumber}", "秘匿済み 404 FILE_SHARING_002（1725）。SharedFileRoleOnlyAdminViewIT"),
            Map.entry("POST /api/v1/files/{fileId}/versions", "秘匿済み R3 404 FILE_SHARING_002（CMP-261224-2206）。SharedFileRoleOnlyAdminWriteIT"),
            Map.entry("DELETE /api/v1/file-permissions/{permissionId}", "付帯機能の秘匿済み（CMP-261222-1602）。SharedFileAuxAuthzIT")));

    /** ID ではないので番人の対象にしないパス変数（スコープ ID は機密でない: F00 §20.4・01 §3.3.1。トークンは capability）。 */
    static final Set<String> NON_ID_VARIABLES = Set.of("teamId", "organizationId", "token");

    /**
     * 1 試験分のフォルダ・ファイル・リンク。
     *
     * @param folder     対象のフォルダ（ルート）
     * @param other      同じスコープの別のルートフォルダ（R8 の親の付け替え先）
     * @param child      {@code folder} の子フォルダ
     * @param file       {@code folder} 直下のファイル
     * @param childFile  {@code child} 直下のファイル
     * @param link       {@code file} の共有リンク（DB 直挿し）
     * @param folderName {@code folder} の名前（本文に漏れないことを見る）
     * @param fileName   {@code file} の名前
     */
    record Fixture(long folder, long other, long child, long file, long childFile, long link, String folderName,
                   String fileName) {
    }

    /**
     * スコープごとの人物。
     *
     * @param admin         在籍ありの部長（ADMIN）
     * @param members       中身を見られるが管理権限の無い在籍者（鈴木さん・山田さん・公開チームのサポーター）
     * @param blind         中身を見られない者（名前 → ユーザー ID）
     */
    record World(Scope scope, String scopeType, Long scopeId, Long subscriptionId, StorageAclScope aclScope, Long admin,
                 Map<String, Long> members, Map<String, Long> blind) {
    }

    private World world(Scope scope) {
        Map<String, Long> blind = new LinkedHashMap<>();
        blind.put("佐藤さん", sato);
        blind.put("野球部の部長", yakyuBucho);
        blind.put("チームロールの無い SYSTEM_ADMIN", sysadmin);
        blind.put("別組織の ADMIN", otherOrgAdmin);
        Map<String, Long> members = new LinkedHashMap<>();
        return switch (scope) {
            case PUBLIC_TEAM -> {
                blind.put("凍結中のロールだけの部長", frozenRoleOnlyBucho);
                blind.put("退会猶予中のロールだけの部長", withdrawingRoleOnlyBucho);
                members.put("鈴木さん", suzuki);
                members.put("山田さん", yamada);
                members.put("サポーター", supporter);
                yield new World(scope, "TEAM", soccer, soccerSubscription, StorageAclScope.team(soccer), bucho, members,
                        blind);
            }
            case PRIVATE_TEAM -> {
                blind.put("元部長（ロールだけ）", privRoleOnlyBucho);
                blind.put("元副部長（ロールだけ）", privRoleOnlyFukubucho);
                blind.put("退部した元部長（left_at あり）", privLeftBucho);
                blind.put("SYSTEM_ADMIN を兼ねる元部長", privSysadminBucho);
                members.put("鈴木さん", privSuzuki);
                members.put("山田さん", privYamada);
                yield new World(scope, "TEAM", privateSoccer, privateSubscription, StorageAclScope.team(privateSoccer),
                        privBucho, members, blind);
            }
            case ORGANIZATION -> {
                members.put("鈴木さん", orgSuzuki);
                members.put("山田さん", orgYamada);
                yield new World(scope, "ORGANIZATION", org, orgSubscription, StorageAclScope.organization(org), orgAdmin,
                        members, blind);
            }
        };
    }

    /**
     * 経路ごとの見られない者。チーム指定の入口（V4・V5）は管理者を先に見ないので、公開チームのロールだけの部長・副部長も
     * 佐藤さんと同じ（1725 Q3・1959 Q1=A。AC-4b）。
     */
    private Map<String, Long> blind(Route route, World w) {
        Map<String, Long> blind = new LinkedHashMap<>(w.blind());
        if (route.kind == Kind.READ) {
            // フォルダ ID 起点の読み取り（V1〜V3）は区分 (a) の判定（管理者 (a) → canAccessScopeContent (a)）で、GET では
            // SYSTEM_ADMIN の免除が効く（1725・2206 で確定。1959 は判定を変えず例外の種類だけを変える: 軍議 §2.1）。よって
            // SYSTEM_ADMIN を兼ねる非公開チームの元部長は V1〜V3 で中身が見え（200）、「見られない者」に入らない。
            // チーム指定の入口（V4・V5）と管理操作（区分 (b)）では免除が効かず、見られない者に入る。
            blind.remove("SYSTEM_ADMIN を兼ねる元部長");
        }
        if (route.kind == Kind.TEAM_ENTRY && w.scope() == Scope.PUBLIC_TEAM) {
            blind.put("公開チームのロールだけの部長", roleOnlyBucho);
            blind.put("公開チームのロールだけの副部長", roleOnlyFukubucho);
        }
        return blind;
    }

    static Stream<Arguments> routeScopes() {
        return Arrays.stream(Route.values()).flatMap(r -> Arrays.stream(Scope.values())
                .filter(s -> s != Scope.ORGANIZATION || !r.teamOnly())
                .map(s -> Arguments.of(r, s)));
    }

    static Stream<Arguments> manageRouteScopes() {
        return routeScopes().filter(a -> ((Route) a.get()[0]).kind == Kind.MANAGE);
    }

    @BeforeEach
    void prepare() {
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(invocation -> "https://storage.test.invalid/download/" + invocation.getArgument(0));
        given(r2StorageService.generateUploadUrl(anyString(), anyString(), any(Duration.class)))
                .willAnswer(invocation -> new PresignedUploadResult("https://storage.test.invalid/upload/"
                        + invocation.getArgument(0), invocation.getArgument(0), 600L));
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> {
            for (String role : List.of("SYSTEM_ADMIN", "ADMIN", "DEPUTY_ADMIN", "MEMBER", "SUPPORTER", "GUEST")) {
                RoleSeedSupport.ensureCanonical(em, role);
            }
            soccer = team("1959 サッカー部");
            privateSoccer = team("1959 非公開サッカー部");
            em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                    .setParameter("id", privateSoccer).executeUpdate();
            baseball = team("1959 野球部");
            org = organization("1959 地域クラブ");
            otherOrg = organization("1959 隣町クラブ");

            bucho = user();
            fukubucho = user();
            roleOnlyBucho = user();
            roleOnlyFukubucho = user();
            yamada = user();
            suzuki = user();
            supporter = user();
            privBucho = user();
            privFukubucho = user();
            privYamada = user();
            privSuzuki = user();
            privRoleOnlyBucho = user();
            privRoleOnlyFukubucho = user();
            privLeftBucho = user();
            privSysadminBucho = user();
            orgAdmin = user();
            orgDeputy = user();
            orgRoleOnlyAdmin = user();
            orgYamada = user();
            orgSuzuki = user();
            sato = user();
            yakyuBucho = user();
            sysadmin = user();
            otherOrgAdmin = user();
            frozenRoleOnlyBucho = user();
            withdrawingRoleOnlyBucho = user();

            scopeRole(bucho, ScopeType.TEAM, soccer, "ADMIN");
            scopeRole(fukubucho, ScopeType.TEAM, soccer, "DEPUTY_ADMIN");
            scopeRole(yamada, ScopeType.TEAM, soccer, "MEMBER");
            scopeRole(suzuki, ScopeType.TEAM, soccer, "MEMBER");
            grantMemberManageFiles(yamada, soccer, null);
            MembershipTestHelper.insertMembership(em, supporter, ScopeType.TEAM, soccer, RoleKind.SUPPORTER);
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
            scopeRole(otherOrgAdmin, ScopeType.ORGANIZATION, otherOrg, "ADMIN");
            MembershipTestHelper.insertUserRole(em, sysadmin, "SYSTEM_ADMIN", null, null);
            systemAdmins.add(sysadmin);

            // 在籍行を持たず user_roles だけに管理ロールがある管理者（公開・組織は §3.3.2 の管理者、非公開は規則 9 の元管理者）
            MembershipTestHelper.insertUserRole(em, roleOnlyBucho, "ADMIN", soccer, null);
            MembershipTestHelper.insertUserRole(em, roleOnlyFukubucho, "DEPUTY_ADMIN", soccer, null);
            MembershipTestHelper.insertUserRole(em, privRoleOnlyBucho, "ADMIN", privateSoccer, null);
            MembershipTestHelper.insertUserRole(em, privRoleOnlyFukubucho, "DEPUTY_ADMIN", privateSoccer, null);
            MembershipTestHelper.insertUserRole(em, orgRoleOnlyAdmin, "ADMIN", null, org);
            // 退部した（left_at の入った在籍行がある）非公開チームの元部長
            scopeRole(privLeftBucho, ScopeType.TEAM, privateSoccer, "ADMIN");
            em.createNativeQuery("UPDATE memberships SET left_at = NOW() WHERE user_id = :id")
                    .setParameter("id", privLeftBucho).executeUpdate();
            // SYSTEM_ADMIN を兼ねる非公開チームの元部長
            MembershipTestHelper.insertUserRole(em, privSysadminBucho, "SYSTEM_ADMIN", null, null);
            MembershipTestHelper.insertUserRole(em, privSysadminBucho, "ADMIN", privateSoccer, null);
            systemAdmins.add(privSysadminBucho);
            // 公開サッカー部のロールだけの部長で、凍結中・退会猶予中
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

    // ── AC-1・2・6・7・9・10 見られない者は不在 ID と同一 ──────────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("routeScopes")
    @DisplayName("AC-1／2／6／7／9／10 中身を見られない者（部外者・別組織の ADMIN・チームロールの無い SYSTEM_ADMIN・非公開チームの元管理者・"
            + "凍結中／退会猶予中のロールだけの部長）は、実在 ID でも不在 ID と status・code・message が一致し、絶対値も経路表どおりで、"
            + "本文にフォルダ名・ファイル名・中身を含まず、DB と外部ストレージが変わらない")
    void ac01_blindSameAsAbsent(Route route, Scope scope) throws Exception {
        World w = world(scope);
        Fixture f = fixture(w);
        String before = snapshot();
        clearInvocations(r2StorageService);

        SoftAssertions soft = new SoftAssertions();
        for (Map.Entry<String, Long> e : blind(route, w).entrySet()) {
            String absent = fingerprint(http(request(route, w, f, true, w.scopeId()), e.getValue()));
            MvcResult result = http(request(route, w, f, false, w.scopeId()), e.getValue());
            String body = result.getResponse().getContentAsString();
            soft.assertThat(fingerprint(result)).as("%s の %s（%s）は不在 ID と同一", e.getKey(), route, scope)
                    .isEqualTo(absent);
            soft.assertThat(fingerprint(result)).as("%s の %s（%s）の絶対値", e.getKey(), route, scope)
                    .isEqualTo(route.concealed);
            soft.assertThat(absent).as("前提: %s の不在 ID の絶対値（%s）", e.getKey(), route).isEqualTo(route.concealed);
            soft.assertThat(body).as("%s の %s: 本文に名前・中身を含まない", e.getKey(), route)
                    .doesNotContain(f.folderName()).doesNotContain(f.fileName()).doesNotContain("\"data\"");
        }
        soft.assertThat(snapshot()).as("AC-7 フォルダ・子孫・ファイル・版・ACL・リンク・使用量は変わらない").isEqualTo(before);
        soft.assertAll();
        if (route.kind == Kind.MANAGE) {
            verifyNoInteractions(r2StorageService);
        }
    }

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("spoofCases")
    @DisplayName("AC-2 チーム指定の入口（V4・V5）でパスの teamId を自分のチーム（野球部）に詐称しても、不在フォルダと同一の 404 FILE_SHARING_001")
    void ac02_teamIdSpoofed(Route route, Scope scope) throws Exception {
        World w = world(scope);
        Fixture f = fixture(w);
        String absent = fingerprint(http(request(route, w, f, true, baseball), yakyuBucho));
        String got = fingerprint(http(request(route, w, f, false, baseball), yakyuBucho));
        assertThat(got).as("野球部の部長が /teams/{野球部}/folders/{%s のフォルダ}", scope).isEqualTo(absent)
                .isEqualTo(FOLDER_NOT_FOUND);
    }

    static Stream<Arguments> spoofCases() {
        return Stream.of(Route.V4_TEAM_FOLDER, Route.V5_TEAM_CHILDREN).flatMap(r -> Stream.of(
                Arguments.of(r, Scope.PUBLIC_TEAM), Arguments.of(r, Scope.PRIVATE_TEAM)));
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = Scope.class, names = {"PUBLIC_TEAM", "PRIVATE_TEAM", "ORGANIZATION"})
    @DisplayName("AC-10 リンク削除（R11c）: リンクのファイルが論理削除済みなら、見られない者も在籍ありの部長も不在リンクと同一の "
            + "404 FILE_SHARING_007 で、リンクの行は残る")
    void ac10b_linkOfDeletedFile(Scope scope) throws Exception {
        World w = world(scope);
        Fixture f = fixture(w);
        jdbc.update("UPDATE shared_files SET deleted_at = NOW() WHERE id = ?", f.file());
        SoftAssertions soft = new SoftAssertions();
        Map<String, Long> actors = new LinkedHashMap<>(w.blind());
        actors.put("在籍ありの部長", w.admin());
        for (Map.Entry<String, Long> e : actors.entrySet()) {
            String absent = fingerprint(http(delete("/api/v1/files/{fileId}/links/{linkId}", f.file(), absentId()),
                    e.getValue()));
            String got = fingerprint(http(delete("/api/v1/files/{fileId}/links/{linkId}", f.file(), f.link()),
                    e.getValue()));
            soft.assertThat(got).as("%s（%s）", e.getKey(), scope).isEqualTo(absent).isEqualTo(LINK_NOT_FOUND);
        }
        soft.assertThat(count("SELECT COUNT(*) FROM shared_file_links WHERE id = ?", f.link())).as("リンクの行は残る")
                .isEqualTo(1L);
        soft.assertAll();
    }

    // ── AC-3 最低可視ロール不足の所属者は 403 のまま ─────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-3 管理者限定フォルダ（ADMINS_AND_ABOVE）に鈴木さん・山田さん・公開チームのサポーター: V1〜V3 は 403 COMMON_002 のまま"
            + "（意図した差。Q3=A）、V4・V5 は最低可視ロールを当てず 200（別 CMP 候補）")
    void ac03_minVisibleRoleShortStays403(Scope scope) throws Exception {
        World w = world(scope);
        Fixture f = fixture(w);
        jdbc.update("UPDATE shared_folders SET min_visible_role = 'ADMINS_AND_ABOVE' WHERE id = ?", f.folder());
        SoftAssertions soft = new SoftAssertions();
        for (Route route : Route.values()) {
            if (route.minRoleShort == null || (scope == Scope.ORGANIZATION && route.teamOnly())) {
                continue;
            }
            soft.assertThat(fingerprint(http(request(route, w, f, false, w.scopeId()), w.admin())))
                    .as("前提: 在籍ありの部長 %s", route).isEqualTo(OK);
            for (Map.Entry<String, Long> e : w.members().entrySet()) {
                soft.assertThat(fingerprint(http(request(route, w, f, false, w.scopeId()), e.getValue())))
                        .as("%s の %s（%s）", e.getKey(), route, scope).isEqualTo(route.minRoleShort);
            }
        }
        soft.assertAll();
    }

    // ── AC-8・11 権限の無い在籍者は 403 のまま ───────────────────────────────

    @ParameterizedTest(name = "[{0} {1}]")
    @MethodSource("manageRouteScopes")
    @DisplayName("AC-8／11 中身を見られるが管理権限の無い在籍者（鈴木さん・MANAGE_FILES のある山田さん・公開チームのサポーター）の"
            + "管理操作は 403 COMMON_002 のまま（Q2=A）で、DB が変わらない")
    void ac08_ac11_noPermissionMembersStay403(Route route, Scope scope) throws Exception {
        World w = world(scope);
        Fixture f = fixture(w);
        String before = snapshot();
        SoftAssertions soft = new SoftAssertions();
        for (Map.Entry<String, Long> e : w.members().entrySet()) {
            soft.assertThat(fingerprint(http(request(route, w, f, false, w.scopeId()), e.getValue())))
                    .as("%s の %s（%s）", e.getKey(), route, scope).isEqualTo(route.member);
        }
        soft.assertThat(snapshot()).as("DB は変わらない").isEqualTo(before);
        soft.assertAll();
    }

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(Scope.class)
    @DisplayName("AC-11 在籍ありの部長のリンク管理: 公開チーム・組織は一覧 200・作成 201・削除 204、非公開チームは作成だけ 403 FILE_SHARING_021"
            + "（認可を通った後の業務ルール）")
    void ac11_adminLinkOps(Scope scope) throws Exception {
        World w = world(scope);
        Fixture f = fixture(w);
        SoftAssertions soft = new SoftAssertions();
        soft.assertThat(outcome(http(request(Route.R11A_LINK_LIST, w, f, false, w.scopeId()), w.admin()))).as("一覧")
                .isEqualTo("200");
        String created = outcome(http(request(Route.R11B_LINK_CREATE, w, f, false, w.scopeId()), w.admin()));
        soft.assertThat(created).as("作成").isEqualTo(scope == Scope.PRIVATE_TEAM ? LINK_MEMBERS_ONLY : "201");
        soft.assertThat(outcome(http(request(Route.R11C_LINK_DELETE, w, f, false, w.scopeId()), w.admin()))).as("削除")
                .isEqualTo("204");
        soft.assertThat(count("SELECT COUNT(*) FROM shared_file_links WHERE id = ?", f.link())).as("削除したリンク").isZero();
        soft.assertAll();
    }

    // ── AC-13 個人スコープ ───────────────────────────────────────────────

    @Test
    @DisplayName("AC-13 個人: 他人の個人フォルダの V1〜V5・R8〜R10 は不在と同一の 404 FILE_SHARING_001（不変）、他人の個人ファイルの"
            + "リンク一覧・作成は 404 FILE_SHARING_002、リンク削除は 404 FILE_SHARING_007。所有者は従来どおり")
    void ac13_personal() throws Exception {
        Long owner = privYamada;
        subscription("PERSONAL", owner);
        World w = new World(Scope.PUBLIC_TEAM, "PERSONAL", owner, null, StorageAclScope.personal(owner), owner,
                Map.of(), Map.of());
        long root = folder("PERSONAL", "user_id", owner, owner, null);
        long other = folder("PERSONAL", "user_id", owner, owner, null);
        long child = folder("PERSONAL", "user_id", owner, owner, root);
        long fileId = file(root, owner, w.aclScope());
        long childFile = file(child, owner, w.aclScope());
        long link = link(fileId, owner);
        Fixture f = new Fixture(root, other, child, fileId, childFile, link, folderName(root), fileName(fileId));
        String before = snapshot();
        SoftAssertions soft = new SoftAssertions();
        Map<String, Long> others = new LinkedHashMap<>();
        others.put("佐藤さん", sato);
        others.put("公開サッカー部の部長", bucho);
        others.put("非公開サッカー部の元部長", privRoleOnlyBucho);
        others.put("チームロールの無い SYSTEM_ADMIN", sysadmin);
        for (Route route : Route.values()) {
            for (Map.Entry<String, Long> e : others.entrySet()) {
                // チーム指定の入口・チームのフォルダ管理はパスの teamId を他人の公開サッカー部にする（実体由来のスコープで判定される）
                String absent = fingerprint(http(request(route, w, f, true, soccer), e.getValue()));
                String got = fingerprint(http(request(route, w, f, false, soccer), e.getValue()));
                soft.assertThat(got).as("%s の %s（他人の個人）", e.getKey(), route).isEqualTo(absent)
                        .isEqualTo(route.personalOther);
            }
        }
        soft.assertThat(snapshot()).as("他人の操作で何も変わらない").isEqualTo(before);
        soft.assertThat(outcome(http(request(Route.V1_FOLDER_DETAIL, w, f, false, soccer), owner))).as("所有者の詳細")
                .isEqualTo("200");
        soft.assertThat(outcome(http(request(Route.R11A_LINK_LIST, w, f, false, soccer), owner))).as("所有者のリンク一覧")
                .isEqualTo("200");
        soft.assertThat(outcome(http(request(Route.R11B_LINK_CREATE, w, f, false, soccer), owner))).as("所有者のリンク作成")
                .isEqualTo("201");
        soft.assertThat(outcome(http(request(Route.R11C_LINK_DELETE, w, f, false, soccer), owner))).as("所有者のリンク削除")
                .isEqualTo("204");
        soft.assertThat(outcome(http(request(Route.R10_FOLDER_CASCADE, w, f, false, soccer), owner))).as("所有者の削除")
                .isEqualTo("204");
        soft.assertAll();
    }

    // ── AC-16 照会回数とロック ──────────────────────────────────────────

    @ParameterizedTest(name = "[{0}]")
    @EnumSource(value = Scope.class, names = {"PUBLIC_TEAM", "PRIVATE_TEAM"})
    @DisplayName("AC-16(i) 見られない者の配下ごと削除（R10）の拒否は部分木の排他ロックを取りに行かない: 別取引が子フォルダの行を FOR UPDATE で"
            + "握っていても 2 秒以内に拒否が返り、根は削除されず、応答の後に別取引から行をロックできる")
    void ac16a_rejectionDoesNotLockSubtree(Scope scope) throws Exception {
        World w = world(scope);
        Long actor = scope == Scope.PUBLIC_TEAM ? sato : privRoleOnlyBucho;
        long root = subtree(w, 3);
        List<Long> children = jdbc.queryForList("SELECT id FROM shared_folders WHERE parent_id = ?", Long.class, root);

        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        String got;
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
            Future<String> request = pool.submit(() -> fingerprint(http(delete("/api/v1/files/folders/{id}", root), actor)));
            try {
                got = request.get(2, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                got = "部分木のロック待ちで 2 秒以内に応答しない";
            }
            release.countDown();
            request.get(120, TimeUnit.SECONDS);
            holder.get(30, TimeUnit.SECONDS);
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
        assertThat(got).as("拒否はロックを待たずに返る（%s）", scope).matches("4\\d\\d .*");
        assertThat(count("SELECT COUNT(*) FROM shared_folders WHERE id = ? AND deleted_at IS NOT NULL", root))
                .as("根は削除されない").isZero();
        List<Long> all = new ArrayList<>(children);
        all.add(root);
        new TransactionTemplate(transactionManager).executeWithoutResult(s -> assertThat(jdbc.queryForList(
                "SELECT id FROM shared_folders WHERE id IN (" + join(all) + ") FOR UPDATE NOWAIT", Long.class))
                .as("応答の後に別取引から行をロックできる").hasSize(all.size()));
    }

    /*
     * AC-16(ii)・AC-20 SQL 本数の基準値（Hibernate Statistics の prepareStatementCount。同じ人物・同じデータ・同じ要求を
     * 1 回通して温めてから 2 回測り小さい方）。
     *
     * 変更前の基準 = origin/main 85ff8033ffca7e6df52cdddd251664daf4f5e020（2026-12-25 試練時）での実測。
     * 読み取り（V1〜V5）は許可・拒否とも変更前と同一であること（修正で変わるのは例外の種類だけ。軍議 §2.1）。
     * 管理操作の許可経路（R8〜R11、公開サッカー部の在籍ありの部長）も変更前と同一であること（軍議 §2.2）。
     * 管理操作の拒否経路は isMember の分だけ増えてよいが、配下の件数に依存しない（ac16c。変更前の実測は R10 の拒否で
     * 佐藤さん 4 本・鈴木さん 4 本・非公開チームの元部長 8 本、配下 1 件と 10 件で同じ）。
     * 数えるのは Hibernate が準備した文だけで、JdbcTemplate の直 SQL（在籍判定の一部など）は含まない。
     */
    static final Map<String, Long> READ_BASELINE = Map.ofEntries(
            Map.entry("V1_FOLDER_DETAIL/拒否/公開チームの佐藤さん", 4L),
            Map.entry("V1_FOLDER_DETAIL/拒否/非公開チームの元部長", 9L),
            Map.entry("V1_FOLDER_DETAIL/許可/公開チームの部長", 24L),
            Map.entry("V1_FOLDER_DETAIL/許可/公開チームの鈴木さん", 24L),
            Map.entry("V2_FOLDERS_BY_PARENT/拒否/公開チームの佐藤さん", 4L),
            Map.entry("V2_FOLDERS_BY_PARENT/拒否/非公開チームの元部長", 9L),
            Map.entry("V2_FOLDERS_BY_PARENT/許可/公開チームの部長", 8L),
            Map.entry("V2_FOLDERS_BY_PARENT/許可/公開チームの鈴木さん", 8L),
            Map.entry("V3_FILES_BY_FOLDER/拒否/公開チームの佐藤さん", 4L),
            Map.entry("V3_FILES_BY_FOLDER/拒否/非公開チームの元部長", 9L),
            Map.entry("V3_FILES_BY_FOLDER/許可/公開チームの部長", 23L),
            Map.entry("V3_FILES_BY_FOLDER/許可/公開チームの鈴木さん", 23L),
            Map.entry("V4_TEAM_FOLDER/拒否/公開チームの佐藤さん", 2L),
            Map.entry("V4_TEAM_FOLDER/拒否/非公開チームの元部長", 2L),
            Map.entry("V4_TEAM_FOLDER/許可/公開チームの部長", 3L),
            Map.entry("V4_TEAM_FOLDER/許可/公開チームの鈴木さん", 3L),
            Map.entry("V5_TEAM_CHILDREN/拒否/公開チームの佐藤さん", 2L),
            Map.entry("V5_TEAM_CHILDREN/拒否/非公開チームの元部長", 2L),
            Map.entry("V5_TEAM_CHILDREN/許可/公開チームの部長", 4L),
            Map.entry("V5_TEAM_CHILDREN/許可/公開チームの鈴木さん", 4L));

    static final Map<String, Long> MANAGE_ALLOW_BASELINE = Map.ofEntries(
            Map.entry("R8_FOLDER_PATCH", 7L),
            Map.entry("R8_FOLDER_PATCH_NAME_ONLY", 6L),
            Map.entry("R9_FOLDER_DELETE", 6L),
            Map.entry("R10_FOLDER_CASCADE", 27L),
            Map.entry("R11A_LINK_LIST", 9L),
            Map.entry("R11B_LINK_CREATE", 11L),
            Map.entry("R11C_LINK_DELETE", 8L));

    @Test
    @DisplayName("AC-16(ii) 読み取り（V1〜V5）の SQL 本数は、許可（部長・鈴木さん）・拒否（佐藤さん・非公開チームの元部長）とも変更前の実測と同一")
    void ac16b_readQueryCounts() throws Exception {
        World pub = world(Scope.PUBLIC_TEAM);
        World priv = world(Scope.PRIVATE_TEAM);
        Fixture pf = fixture(pub);
        Fixture vf = fixture(priv);
        Map<String, Long> got = new TreeMap<>();
        for (Route route : List.of(Route.V1_FOLDER_DETAIL, Route.V2_FOLDERS_BY_PARENT, Route.V3_FILES_BY_FOLDER,
                Route.V4_TEAM_FOLDER, Route.V5_TEAM_CHILDREN)) {
            got.put(route + "/拒否/公開チームの佐藤さん", measure(() -> request(route, pub, pf, false, pub.scopeId()), sato));
            got.put(route + "/拒否/非公開チームの元部長",
                    measure(() -> request(route, priv, vf, false, priv.scopeId()), privRoleOnlyBucho));
            got.put(route + "/許可/公開チームの部長", measure(() -> request(route, pub, pf, false, pub.scopeId()), bucho));
            got.put(route + "/許可/公開チームの鈴木さん", measure(() -> request(route, pub, pf, false, pub.scopeId()), suzuki));
        }
        got.forEach((k, v) -> System.out.printf("AC-16 実測 read %s=%d%n", k, v));
        assertThat(got).as("変更前（85ff8033ff）の実測と同一").isEqualTo(new TreeMap<>(READ_BASELINE));
    }

    @ParameterizedTest(name = "[{0}]")
    @MethodSource("subtreeDenyActors")
    @DisplayName("AC-16(ii) 配下ごと削除（R10）の拒否の SQL 本数は、配下 1 件と 10 件で同じ（拒否は部分木の収集より前）")
    void ac16c_manageRejectionIndependentOfSubtree(String name, Scope scope) throws Exception {
        World w = world(scope);
        Long actor = switch (name) {
            case "佐藤さん" -> sato;
            case "非公開チームの元部長" -> privRoleOnlyBucho;
            default -> suzuki;
        };
        long one = subtree(w, 1);
        long ten = subtree(w, 10);
        long countOne = measure(() -> delete("/api/v1/files/folders/{id}", one), actor);
        long countTen = measure(() -> delete("/api/v1/files/folders/{id}", ten), actor);
        System.out.printf("AC-16 実測 cascade-deny %s 配下1=%d 配下10=%d%n", name, countOne, countTen);
        assertThat(countTen).as("%s: 配下 1 件=%d と 10 件の SQL 本数", name, countOne).isEqualTo(countOne);
        assertThat(count("SELECT COUNT(*) FROM shared_folders WHERE id IN (?, ?) AND deleted_at IS NOT NULL", one, ten))
                .as("どちらも削除されない").isZero();
    }

    static Stream<Arguments> subtreeDenyActors() {
        return Stream.of(Arguments.of("佐藤さん", Scope.PUBLIC_TEAM), Arguments.of("非公開チームの元部長", Scope.PRIVATE_TEAM),
                Arguments.of("鈴木さん", Scope.PUBLIC_TEAM));
    }

    @Test
    @DisplayName("AC-16(ii) 管理操作（R8〜R11）の許可経路の SQL 本数は、公開サッカー部の在籍ありの部長で変更前の実測と同一")
    void ac16d_manageAllowQueryCounts() throws Exception {
        World w = world(Scope.PUBLIC_TEAM);
        Map<String, Long> got = new TreeMap<>();
        for (Route route : Route.values()) {
            if (route.kind != Kind.MANAGE) {
                continue;
            }
            long min = Long.MAX_VALUE;
            for (int i = 0; i < 3; i++) {
                // 破壊的な操作なので毎回新しいデータで測る。1 回目は温め
                Fixture f = fixture(w);
                long c = sqlCount(request(route, w, f, false, w.scopeId()), w.admin());
                if (i > 0) {
                    min = Math.min(min, c);
                }
            }
            got.put(route.name(), min);
        }
        got.forEach((k, v) -> System.out.printf("AC-16 実測 manage-allow %s=%d%n", k, v));
        assertThat(got).as("変更前（85ff8033ff）の実測と同一").isEqualTo(new TreeMap<>(MANAGE_ALLOW_BASELINE));
    }

    // ── AC-17a 未認証 ─────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-17a 未認証（実 Security フィルタ経由）は経路表の全経路で 401")
    void ac17a_unauthenticated() throws Exception {
        World w = world(Scope.PUBLIC_TEAM);
        Fixture f = fixture(w);
        String before = snapshot();
        SoftAssertions soft = new SoftAssertions();
        for (Route route : Route.values()) {
            for (boolean absent : List.of(false, true)) {
                soft.assertThat(mvc.perform(request(route, w, f, absent, w.scopeId())).andReturn().getResponse().getStatus())
                        .as("%s 不在=%s", route, absent).isEqualTo(401);
            }
        }
        soft.assertThat(snapshot()).as("DB は変わらない").isEqualTo(before);
        soft.assertAll();
    }

    // ── AC-18・19 番人 ─────────────────────────────────────────────────────

    @Test
    @DisplayName("AC-18 番人: filesharing の Controller の ID 付きの全マッピング（パス変数 {folderId}・{fileId}・{linkId}・{id} ほか、"
            + "スコープ ID とトークンを除く）が、経路表（Route）か対象外の一覧（理由つき）のどちらか一方に載っている。表に無い経路は赤")
    void ac18_routeTableCoversAllIdMappings() {
        Pattern variable = Pattern.compile("\\{([^}/:]+)[^}]*}");
        Set<String> actual = new TreeSet<>();
        Set<String> all = new TreeSet<>();
        for (Map.Entry<RequestMappingInfo, HandlerMethod> e : handlerMapping.getHandlerMethods().entrySet()) {
            if (!e.getValue().getBeanType().getPackageName().startsWith("com.mannschaft.app.filesharing")) {
                continue;
            }
            for (String pattern : e.getKey().getPatternValues()) {
                for (RequestMethod method : e.getKey().getMethodsCondition().getMethods()) {
                    String key = method.name() + " " + pattern;
                    all.add(key);
                    Matcher m = variable.matcher(pattern);
                    while (m.find()) {
                        if (!NON_ID_VARIABLES.contains(m.group(1))) {
                            actual.add(key);
                            break;
                        }
                    }
                }
            }
        }
        Set<String> table = Arrays.stream(Route.values()).filter(r -> r.path.contains("{folderId}")
                || r.path.contains("{fileId}") || r.path.contains("{linkId}")).map(Route::mappingKey)
                .collect(Collectors.toCollection(TreeSet::new));
        Set<String> overlap = new TreeSet<>(table);
        overlap.retainAll(OUT_OF_SCOPE.keySet());

        Set<String> missing = new TreeSet<>(actual);
        missing.removeAll(table);
        missing.removeAll(OUT_OF_SCOPE.keySet());
        Set<String> stale = new TreeSet<>(table);
        stale.addAll(OUT_OF_SCOPE.keySet());
        stale.removeAll(actual);
        Set<String> queryRoutes = Arrays.stream(Route.values()).filter(r -> !r.path.contains("{"))
                .map(Route::mappingKey).collect(Collectors.toCollection(TreeSet::new));
        Set<String> staleQuery = new TreeSet<>(queryRoutes);
        staleQuery.removeAll(all);

        SoftAssertions soft = new SoftAssertions();
        soft.assertThat(actual).as("前提: filesharing の ID 付きマッピングを拾えている").hasSizeGreaterThan(20);
        soft.assertThat(missing).as("経路表にも対象外の一覧にも無い ID 付きマッピング（1959 の経路表へ足すか、理由を書いて対象外へ）")
                .isEmpty();
        soft.assertThat(stale).as("Controller に無いのに表に残っている経路").isEmpty();
        soft.assertThat(staleQuery).as("クエリ引数で ID を受ける経路（V2・V3）が Controller にある").isEmpty();
        soft.assertThat(overlap).as("経路表と対象外の一覧の両方に載る経路（期待が一意でない）").isEmpty();
        soft.assertAll();
    }

    @Test
    @DisplayName("AC-19 経路表の全組み合わせ（経路 × 見られない者・在籍者・最低可視ロール不足・他人の個人）の期待が一意に決まり、"
            + "対象外には理由がある")
    void ac19_routeTableExpectationsAreUnique() {
        SoftAssertions soft = new SoftAssertions();
        for (Route route : Route.values()) {
            soft.assertThat(route.concealed).as("%s 見られない者", route).isIn(FOLDER_NOT_FOUND, FILE_NOT_FOUND, LINK_NOT_FOUND);
            soft.assertThat(route.member).as("%s 在籍者", route).isIn(OK, NOT_MEMBER);
            soft.assertThat(route.personalOther).as("%s 他人の個人は見られない者と同じ", route).isEqualTo(route.concealed);
            soft.assertThat(route.minRoleShort == null).as("%s 最低可視ロール不足: 期待と対象外の理由のどちらか一方", route)
                    .isEqualTo(route.minRoleShortReason != null && !route.minRoleShortReason.isBlank());
            if (route.kind == Kind.MANAGE) {
                soft.assertThat(route.member).as("%s 管理操作の在籍者は 403（Q2=A）", route).isEqualTo(NOT_MEMBER);
            } else {
                soft.assertThat(route.member).as("%s 読み取りの在籍者は 200", route).isEqualTo(OK);
            }
            if (route.kind == Kind.READ) {
                soft.assertThat(route.minRoleShort).as("%s 最低可視ロール不足は 403（Q3=A）", route).isEqualTo(NOT_MEMBER);
            }
        }
        OUT_OF_SCOPE.forEach((k, reason) -> soft.assertThat(reason).as("対象外 %s の理由", k).isNotBlank());
        soft.assertAll();
    }

    // ── 経路の要求 ───────────────────────────────────────────────────────

    /**
     * 経路の要求を作る（呼ぶたびに作り直す）。
     *
     * @param absent     true なら起点の ID を不在 ID にする（V・R8〜R10 はフォルダ、R11a・b はファイル、R11c はリンク）
     * @param pathTeamId チーム指定の経路（V4・V5・R8・R9）のパスの teamId
     */
    private MockHttpServletRequestBuilder request(Route route, World w, Fixture f, boolean absent, Long pathTeamId) {
        long folderId = absent ? absentId() : f.folder();
        long fileId = absent ? absentId() : f.file();
        return switch (route) {
            case V1_FOLDER_DETAIL -> get("/api/v1/files/folders/{folderId}", folderId);
            case V2_FOLDERS_BY_PARENT -> get("/api/v1/files/folders").param("scope_type", w.scopeType())
                    .param("scope_id", w.scopeId().toString()).param("parent_id", Long.toString(folderId));
            case V3_FILES_BY_FOLDER -> get("/api/v1/files").param("folderId", Long.toString(folderId))
                    .param("page", "0").param("size", "20");
            case V4_TEAM_FOLDER -> get("/api/v1/teams/{teamId}/folders/{folderId}", pathTeamId, folderId);
            case V5_TEAM_CHILDREN -> get("/api/v1/teams/{teamId}/folders/{folderId}/children", pathTeamId, folderId);
            case R8_FOLDER_PATCH -> json(patch("/api/v1/teams/{teamId}/folders/{folderId}", pathTeamId, folderId),
                    Map.of("name", "1959 改名フォルダ", "description", "1959 フォルダの説明", "parentId", f.other(),
                            "minVisibleRole", "ADMINS_AND_ABOVE", "downloadDisabled", true));
            case R8_FOLDER_PATCH_NAME_ONLY -> json(patch("/api/v1/teams/{teamId}/folders/{folderId}", pathTeamId,
                    folderId), Map.of("name", "1959 改名だけ"));
            case R9_FOLDER_DELETE -> delete("/api/v1/teams/{teamId}/folders/{folderId}", pathTeamId, folderId);
            case R10_FOLDER_CASCADE -> delete("/api/v1/files/folders/{folderId}", folderId);
            case R11A_LINK_LIST -> get("/api/v1/files/{fileId}/links", fileId);
            case R11B_LINK_CREATE -> json(post("/api/v1/files/{fileId}/links", fileId),
                    Map.of("expiresAt", LocalDateTime.now().plusDays(7).withNano(0).toString(), "downloadAllowed", false));
            // パスの fileId はリンクの照合に使われない（CMP-261223-0911。別のまま）。不在はリンク ID の側で作る
            case R11C_LINK_DELETE -> delete("/api/v1/files/{fileId}/links/{linkId}", f.file(),
                    absent ? absentId() : f.link());
        };
    }

    // ── 計測 ────────────────────────────────────────────────────────────

    /** 1 要求を 1 回通して温めてから 2 回測り、小さい方の SQL 本数を返す（読み取り・拒否など DB を変えない要求用）。 */
    private long measure(java.util.function.Supplier<MockHttpServletRequestBuilder> request, Long actor) throws Exception {
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean originallyEnabled = stats.isStatisticsEnabled();
        long min = Long.MAX_VALUE;
        try {
            http(request.get(), actor);
            stats.setStatisticsEnabled(true);
            for (int i = 0; i < 2; i++) {
                stats.clear();
                http(request.get(), actor);
                min = Math.min(min, stats.getPrepareStatementCount());
            }
        } finally {
            stats.setStatisticsEnabled(originallyEnabled);
        }
        return min;
    }

    /** 1 要求の SQL 本数（Hibernate の prepareStatementCount）。 */
    private long sqlCount(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        Statistics stats = em.getEntityManagerFactory().unwrap(SessionFactory.class).getStatistics();
        boolean originallyEnabled = stats.isStatisticsEnabled();
        request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, roles(actor)));
        try {
            stats.setStatisticsEnabled(true);
            stats.clear();
            MvcResult result = mvc.perform(request).andReturn();
            assertThat(result.getResponse().getStatus()).as("前提: 許可経路").isLessThan(300);
            return stats.getPrepareStatementCount();
        } finally {
            stats.setStatisticsEnabled(originallyEnabled);
        }
    }

    // ── 準備 ──────────────────────────────────────────────────────────────

    /** ルート（子フォルダ・ファイル 2 件・リンク 1 件つき）と同じスコープの別のルート。 */
    private Fixture fixture(World w) {
        String column = "TEAM".equals(w.scopeType()) ? "team_id" : "organization_id";
        long root = folder(w.scopeType(), column, w.scopeId(), w.admin(), null);
        long other = folder(w.scopeType(), column, w.scopeId(), w.admin(), null);
        long child = folder(w.scopeType(), column, w.scopeId(), w.admin(), root);
        long fileId = file(root, w.admin(), w.aclScope());
        long childFile = file(child, w.admin(), w.aclScope());
        long link = link(fileId, w.admin());
        return new Fixture(root, other, child, fileId, childFile, link, folderName(root), fileName(fileId));
    }

    /** 子フォルダを {@code children} 件（それぞれファイル 1 件つき）持つルートフォルダ。 */
    private long subtree(World w, int children) {
        String column = "TEAM".equals(w.scopeType()) ? "team_id" : "organization_id";
        long root = folder(w.scopeType(), column, w.scopeId(), w.admin(), null);
        for (int i = 0; i < children; i++) {
            long child = folder(w.scopeType(), column, w.scopeId(), w.admin(), root);
            file(child, w.admin(), w.aclScope());
        }
        return root;
    }

    private Long team(String name) {
        Long id = TeamOrgFixtureHelper.insertTeam(em, name, shortSlug("a1959-"));
        teams.add(id);
        return id;
    }

    private Long organization(String name) {
        Long id = TeamOrgFixtureHelper.insertOrganization(em, name, shortSlug("a1959o-"));
        organizations.add(id);
        return id;
    }

    private static String shortSlug(String prefix) {
        return prefix + Long.toString(System.nanoTime(), 36) + ThreadLocalRandom.current().nextInt(100);
    }

    private Long user() {
        Long id = 7_261_222_195_900L + ThreadLocalRandom.current().nextLong(100_000_000L);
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

    /** MEMBER 向けの権限グループから MANAGE_FILES を与える（SharedFileRoleOnlyAdminWriteIT と同じ作り方）。 */
    private void grantMemberManageFiles(Long userId, Long teamId, Long organizationId) {
        em.createNativeQuery("INSERT INTO permissions (name, display_name, scope, created_at, updated_at) "
                        + "SELECT 'MANAGE_FILES', 'MANAGE_FILES', 'TEAM', NOW(), NOW() FROM DUAL "
                        + "WHERE NOT EXISTS (SELECT 1 FROM permissions WHERE name = 'MANAGE_FILES')")
                .executeUpdate();
        String groupName = "w1959-pg-" + UUID.randomUUID();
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
                + "', " + scopeId + ", " + (parentId == null ? "NULL" : parentId) + ", '1959 フォルダ " + UUID.randomUUID()
                + "', '1959 元の説明', " + createdBy + ", NULL, 0, 0, NOW(), NOW())");
        folders.add(id);
        return id;
    }

    private Long subscription(String scopeType, Long scopeId) {
        Long planId = insert("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('1959 試練', '"
                + scopeType + "', 10000000, NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        plans.add(planId);
        Long id = insert("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, "
                + "created_at, updated_at) VALUES ('" + scopeType + "', " + scopeId + ", " + planId + ", "
                + INITIAL_USED_BYTES + ", 100, NOW(), NOW())");
        subscriptions.add(id);
        return id;
    }

    /** 版 1 と取り込み済み（CLAIMED）の ACL を持つファイル。 */
    private long file(Long folderId, Long createdBy, StorageAclScope scope) {
        String key = "files/1959/" + UUID.randomUUID() + ".txt";
        long fileId = insert("INSERT INTO shared_files (folder_id, name, description, file_key, file_size, content_type, "
                + "created_by, current_version, min_visible_role, download_disabled, version, created_at, updated_at) VALUES ("
                + folderId + ", '1959 議事録 " + UUID.randomUUID() + ".txt', '1959 元の説明', '" + key + "', " + FILE_SIZE
                + ", 'text/plain', " + createdBy + ", 1, NULL, 0, 0, NOW(), NOW())");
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

    /** 共有リンク（非公開チームのファイルは API で作れないので DB 直挿し）。 */
    private long link(long fileId, Long createdBy) {
        String hash = (UUID.randomUUID().toString() + UUID.randomUUID()).replace("-", "").substring(0, 64);
        return insert("INSERT INTO shared_file_links (file_id, token_hash, expires_at, access_count, created_by, created_at, "
                + "is_active, download_allowed) VALUES (" + fileId + ", '" + hash + "', NOW(6) + INTERVAL 7 DAY, 0, "
                + createdBy + ", NOW(6), 1, 0)");
    }

    private String folderName(long folderId) {
        return jdbc.queryForObject("SELECT name FROM shared_folders WHERE id = ?", String.class, folderId);
    }

    private String fileName(long fileId) {
        return jdbc.queryForObject("SELECT name FROM shared_files WHERE id = ?", String.class, fileId);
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
     * AC-5・7 の DB 不変の比較対象: 本試験のフォルダ（名前・説明・親・最低可視ロール・DL 禁止・削除・更新日時・版）、配下のファイル（同）・版、
     * 本試験の fileKey とフォルダの ACL（状態・期限・取り込み先）、リンク、使用量。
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

    private long count(String sql, Object... args) {
        Long value = jdbc.queryForObject(sql, Long.class, args);
        return value == null ? 0L : value;
    }

    // ── HTTP と読み取り ──────────────────────────────────────────────────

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
}
