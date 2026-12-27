package com.mannschaft.app.filesharing;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.service.AuthTokenService;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.common.visibility.perf.SqlIntentCounter;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFileVersionEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.filesharing.repository.SharedFileRepository;
import com.mannschaft.app.filesharing.repository.SharedFileVersionRepository;
import com.mannschaft.app.filesharing.repository.SharedFolderRepository;
import com.mannschaft.app.filesharing.service.SharedFolderService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.organization.repository.OrganizationRepository;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.team.repository.TeamRepository;
import com.mannschaft.app.tournament.TournamentContactOracleFixture;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import static com.mannschaft.app.tournament.TournamentContactOracleFixture.ABSENT_ID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * CMP-261116-0726 大会連絡スペースの存在オラクル是正 — 大会ファイル置き場・ファイル共有の受け入れテスト（試練・red）。
 *
 * <p>対象（設計書 §3「フォルダ・公開設定」「ファイル共有（TournamentFolderScopeAccessGuard 経由）」表）:</p>
 * <ul>
 *   <li>AC-8: {@code GET/POST /api/v1/tournaments/{t}/folders}・{@code .../divisions/{d}/folders}
 *       （GET は permitAll）。閲覧権なし（未認証含む）は大会／ディビジョン不在と同一の 404 TOUR_029、
 *       閲覧可・書込不可は 403 TOUR_031。</li>
 *   <li>AC-9: 大会スコープのフォルダ ID／ファイル ID を受けるファイル共有 EP。閲覧権なしは不在フォルダ
 *       （404 FILE_SHARING_001）／不在ファイル（404 FILE_SHARING_002）と同一。閲覧可・投稿不可は 403 TOUR_031。
 *       子リソース ID（commentId/tagId/linkId/permissionId）を受ける EP は本戦役対象外。</li>
 *   <li>AC-17（フォルダ側）: T2=BULLETIN 公開／T3=BULLETIN 非公開・CHAT 公開。フォルダは BULLETIN 基準で判定する。</li>
 *   <li>AC-19（フォルダ）: BULLETIN スペースだけが欠落／論理削除された大会では、参加チーム代表のフォルダ作成も
 *       404 TOUR_029 で DB 不変。</li>
 * </ul>
 *
 * <p><b>red の根拠（origin/main 33066499df）</b>: {@code TournamentContactAccessService#checkView} は閲覧権なしに
 * 403 TOUR_030、{@code checkPost} は投稿権なしに一律 403 TOUR_031 を返す（実在が漏れる）。大会フォルダ一覧の
 * 不在は TOUR_001／TOUR_002 で、閲覧拒否とコードが違う。{@code checkPost} はスペースの存在を見ないため
 * AC-19 の大会でも参加チーム代表のフォルダ作成が 201 で通る。</p>
 *
 * <p>判定は {@code FriendContentForwardExistenceOracleContractIT#assertSameAsMissing} の型（status・error.code・
 * error.message・本文全体の一致）＋ 副作用 COUNT 不変。実 JWT・実 Security フィルタ・実 MySQL（TEST_CONVENTION §3.1.2）。</p>
 */
@AutoConfigureMockMvc(addFilters = true)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("CMP-261116-0726 大会ファイル置き場・ファイル共有の存在オラクル是正（実JWT/filter）")
class TournamentScopedFileSharingOracleContractIT extends AbstractMySqlIntegrationTest {

    /** 不在フォルダ ID（対照群）。 */
    private static final long ABSENT_FOLDER = ABSENT_ID - 11;
    /** 不在ファイル ID（対照群）。 */
    private static final long ABSENT_FILE = ABSENT_ID - 12;

    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private AuthTokenService tokens;
    @Autowired private PlatformTransactionManager txManager;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private UserRepository users;
    @Autowired private TeamRepository teams;
    @Autowired private OrganizationRepository organizations;
    @Autowired private SharedFolderRepository folderRepository;
    @Autowired private SharedFileRepository fileRepository;
    @Autowired private SharedFileVersionRepository versionRepository;
    @Autowired private StorageAclService storageAclService;
    @Autowired private SharedFolderService sharedFolderService;
    @PersistenceContext private EntityManager em;

    private TournamentContactOracleFixture f;
    private String suffix;
    /** CMP-261224-1829: 大会スコープ外（チーム・組織・個人・数値一致の直挿し）に作った行の ID。所有行だけ消す。 */
    private final List<Long> owned1829 = new ArrayList<>();

    /** T1（非公開）のフォルダ・ファイル。 */
    private Long folderT1;
    private Long fileT1;
    /** D1（非公開）のフォルダ・ファイル。 */
    private Long folderD1;
    private Long fileD1;
    /** T2（BULLETIN 公開）のフォルダ・ファイル。 */
    private Long folderT2;
    private Long fileT2;
    /** T3（BULLETIN 非公開・CHAT 公開）のフォルダ・ファイル。 */
    private Long folderT3;
    private Long fileT3;

    @BeforeEach
    void fixtureを別TXでcommitする() {
        f = new TournamentContactOracleFixture(em, jdbc, txManager, users, organizations, teams, "CMP0726FS");
        f.setUp();
        suffix = UUID.randomUUID().toString().substring(0, 8);
        f.tx(() -> {
            folderT1 = folder(FileScopeType.TOURNAMENT, f.t1, "T1");
            fileT1 = file(folderT1, "t1.pdf");
            folderD1 = folder(FileScopeType.TOURNAMENT_DIVISION, f.d1, "D1");
            fileD1 = file(folderD1, "d1.pdf");
            folderT2 = folder(FileScopeType.TOURNAMENT, f.t2, "T2");
            fileT2 = file(folderT2, "t2.pdf");
            folderT3 = folder(FileScopeType.TOURNAMENT, f.t3, "T3");
            fileT3 = file(folderT3, "t3.pdf");
            return null;
        });
    }

    @AfterEach
    void 所有行だけ片付ける() {
        try {
            String scopes = scopeCondition();
            String folderIds = "SELECT id FROM (SELECT id FROM shared_folders WHERE " + scopes + ") fx";
            String fileIds = "SELECT id FROM (SELECT id FROM shared_files WHERE folder_id IN (" + folderIds + ")) fy";
            jdbc.update("DELETE FROM file_permissions WHERE (target_type = 'FILE' AND target_id IN (" + fileIds
                    + ")) OR (target_type = 'FOLDER' AND target_id IN (" + folderIds + "))");
            for (String child : List.of("shared_file_stars", "shared_file_comments", "shared_file_tags",
                    "shared_file_links", "shared_file_versions")) {
                jdbc.update("DELETE FROM " + child + " WHERE file_id IN (" + fileIds + ")");
            }
            jdbc.update("DELETE FROM shared_files WHERE folder_id IN (" + folderIds + ")");
            jdbc.update("DELETE FROM shared_folders WHERE " + scopes);
            // CMP-261224-1829: 大会スコープ外に作った行（追跡した ID と、fixture の利用者が作った行）を消す。
            jdbc.update("DELETE FROM shared_folders WHERE id IN (" + idList(owned1829) + ")");
            jdbc.update("DELETE FROM shared_folders WHERE created_by IN (" + idList(f.userIds()) + ")");
            jdbc.update("DELETE FROM storage_acls WHERE owner_id IN (" + idList(f.userIds()) + ")");
            f.cleanup();
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    // ========================================================================
    // AC-8: 大会／ディビジョンのフォルダ一覧（permitAll）・作成
    // ========================================================================

    @Test
    @DisplayName("AC-8: 閲覧権なし（部外者・主催組織一般・他テナントADMIN・辞退/失格チーム代表）の大会フォルダ一覧は不在大会と同一の 404 TOUR_029")
    void ac8_閲覧権なしの大会フォルダ一覧は不在と同一() throws Exception {
        for (Long actor : f.nonViewers()) {
            assertSameAsMissing(get("/api/v1/tournaments/{t}/folders", f.t1),
                    get("/api/v1/tournaments/{t}/folders", ABSENT_ID), actor, "TOUR_029");
        }
    }

    @Test
    @DisplayName("AC-8: 未認証の非公開大会フォルダ一覧（permitAll）は不在大会と同一の 404 TOUR_029、公開大会は 200")
    void ac8_未認証の大会フォルダ一覧() throws Exception {
        assertSameAsMissing(get("/api/v1/tournaments/{t}/folders", f.t1),
                get("/api/v1/tournaments/{t}/folders", ABSENT_ID), null, "TOUR_029");
        assertSameAsMissing(get("/api/v1/tournaments/{t}/divisions/{d}/folders", f.t1, f.d1),
                get("/api/v1/tournaments/{t}/divisions/{d}/folders", f.t1, ABSENT_ID), null, "TOUR_029");

        MvcResult pub = http(get("/api/v1/tournaments/{t}/folders", f.t2), null);
        assertThat(pub.getResponse().getStatus()).as(body(pub)).isEqualTo(200);
        assertThat(body(pub)).contains(folderName("T2"));
    }

    @Test
    @DisplayName("AC-8: 閲覧権なしのディビジョンフォルダ一覧は不在ディビジョンと同一の 404 TOUR_029（帰属違いのパスも同一）")
    void ac8_閲覧権なしのディビジョンフォルダ一覧は不在と同一() throws Exception {
        for (Long actor : f.nonViewers()) {
            assertSameAsMissing(get("/api/v1/tournaments/{t}/divisions/{d}/folders", f.t1, f.d1),
                    get("/api/v1/tournaments/{t}/divisions/{d}/folders", f.t1, ABSENT_ID), actor, "TOUR_029");
        }
        // 帰属違い（D1 は T1 配下。T5 配下のパスで叩く）は主催 ADMIN でも不在と同一。
        assertSameAsMissing(get("/api/v1/tournaments/{t}/divisions/{d}/folders", f.t5, f.d1),
                get("/api/v1/tournaments/{t}/divisions/{d}/folders", f.t5, ABSENT_ID), f.orgAdminId, "TOUR_029");
    }

    @Test
    @DisplayName("AC-8: 閲覧権なしの大会／ディビジョンフォルダ作成は不在と同一の 404 TOUR_029 で、フォルダ行が作られない")
    void ac8_閲覧権なしのフォルダ作成は不在と同一で行なし() throws Exception {
        Map<String, Object> before = snapshot();
        for (Long actor : f.nonViewers()) {
            assertSameAsMissing(createTournamentFolder(f.t1, "越境T"), createTournamentFolder(ABSENT_ID, "越境T"),
                    actor, "TOUR_029");
            assertSameAsMissing(createDivisionFolder(f.t1, f.d1, "越境D"),
                    createDivisionFolder(f.t1, ABSENT_ID, "越境D"), actor, "TOUR_029");
        }
        assertThat(snapshot()).as("副作用なし").isEqualTo(before);
    }

    @Test
    @DisplayName("AC-8: 閲覧可・書込不可（参加チーム一般メンバー）のフォルダ作成は 403 TOUR_031 で、フォルダ行が作られない")
    void ac8_閲覧可書込不可のフォルダ作成は403() throws Exception {
        Map<String, Object> before = snapshot();
        assertRejected(createTournamentFolder(f.t1, "一般T"), f.pMemberId, 403, "TOUR_031");
        assertRejected(createDivisionFolder(f.t1, f.d1, "一般D"), f.pMemberId, 403, "TOUR_031");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-8/AC-13: 未認証のフォルダ作成は実在・不在とも同一の 401")
    void ac8_未認証のフォルダ作成は同一の401() throws Exception {
        assertSameUnauthenticated(createTournamentFolder(f.t1, "未認証"), createTournamentFolder(ABSENT_ID, "未認証"));
        assertSameUnauthenticated(createDivisionFolder(f.t1, f.d1, "未認証"),
                createDivisionFolder(f.t1, ABSENT_ID, "未認証"));
    }

    @Test
    @DisplayName("AC-12: 主催ADMIN・参加チーム代表/一般はフォルダ一覧 200、主催ADMIN・参加チーム代表/副代表は作成 201。"
            + "Z-C1: SYSTEM_ADMIN は閲覧権なしとして不在と同一の 404")
    void ac12_正常系のフォルダ一覧と作成() throws Exception {
        // 戦役 Z-C1: 旧テストは sysAdminId も一覧 200 としていた（運営アカウントの素通し）。除去後は部外者と同じ 404。
        MvcResult saT = http(get("/api/v1/tournaments/{t}/folders", f.t1), f.sysAdminId);
        assertThat(saT.getResponse().getStatus()).as(body(saT)).isEqualTo(404);
        MvcResult saD = http(get("/api/v1/tournaments/{t}/divisions/{d}/folders", f.t1, f.d1), f.sysAdminId);
        assertThat(saD.getResponse().getStatus()).as(body(saD)).isEqualTo(404);
        for (Long actor : List.of(f.orgAdminId, f.pAdminId, f.pMemberId)) {
            MvcResult t = http(get("/api/v1/tournaments/{t}/folders", f.t1), actor);
            assertThat(t.getResponse().getStatus()).as("actor=" + actor + " " + body(t)).isEqualTo(200);
            assertThat(body(t)).contains(folderName("T1"));
            MvcResult d = http(get("/api/v1/tournaments/{t}/divisions/{d}/folders", f.t1, f.d1), actor);
            assertThat(d.getResponse().getStatus()).as("actor=" + actor + " " + body(d)).isEqualTo(200);
        }
        int i = 0;
        for (Long actor : List.of(f.orgAdminId, f.pAdminId, f.pDeputyId)) {
            MvcResult t = http(createTournamentFolder(f.t1, "正常T" + i), actor);
            assertThat(t.getResponse().getStatus()).as("actor=" + actor + " " + body(t)).isEqualTo(201);
            MvcResult d = http(createDivisionFolder(f.t1, f.d1, "正常D" + i), actor);
            assertThat(d.getResponse().getStatus()).as("actor=" + actor + " " + body(d)).isEqualTo(201);
            i++;
        }
    }

    // ========================================================================
    // AC-17（フォルダ側）: BULLETIN 公開／非公開でフォルダ側の判定が分かれる
    // ========================================================================

    @Test
    @DisplayName("AC-17: T2（BULLETIN公開・CHAT非公開）の部外者はフォルダ一覧 200・ファイル詳細 200、作成・ファイル削除は 403 TOUR_031")
    void ac17_BULLETIN公開の大会は閲覧可で書込403() throws Exception {
        Map<String, Object> before = snapshot();
        MvcResult listed = http(get("/api/v1/tournaments/{t}/folders", f.t2), f.outsiderId);
        assertThat(listed.getResponse().getStatus()).as(body(listed)).isEqualTo(200);
        MvcResult detail = http(get("/api/v1/files/{id}", fileT2), f.outsiderId);
        assertThat(detail.getResponse().getStatus()).as(body(detail)).isEqualTo(200);

        assertRejected(createTournamentFolder(f.t2, "公開越境"), f.outsiderId, 403, "TOUR_031");
        assertRejected(delete("/api/v1/files/{id}", fileT2), f.outsiderId, 403, "TOUR_031");
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-17: T3（BULLETIN非公開・CHAT公開）の部外者はフォルダ一覧・作成とも不在と同一の 404 TOUR_029、ファイル詳細は不在ファイルと同一")
    void ac17_BULLETIN非公開の大会は不在と同一() throws Exception {
        Map<String, Object> before = snapshot();
        assertSameAsMissing(get("/api/v1/tournaments/{t}/folders", f.t3),
                get("/api/v1/tournaments/{t}/folders", ABSENT_ID), f.outsiderId, "TOUR_029");
        assertSameAsMissing(createTournamentFolder(f.t3, "CHAT公開越境"), createTournamentFolder(ABSENT_ID, "CHAT公開越境"),
                f.outsiderId, "TOUR_029");
        assertSameAsMissing(get("/api/v1/files/{id}", fileT3), get("/api/v1/files/{id}", ABSENT_FILE),
                f.outsiderId, "FILE_SHARING_002");
        assertSameAsMissing(get("/api/v1/files/folders/{id}", folderT3), get("/api/v1/files/folders/{id}", ABSENT_FOLDER),
                f.outsiderId, "FILE_SHARING_001");
        assertThat(snapshot()).isEqualTo(before);
    }

    // ========================================================================
    // AC-19（フォルダ）: BULLETIN スペースのみ欠落／論理削除
    // ========================================================================

    @Test
    @DisplayName("AC-19: BULLETIN スペース行なしの大会（T4m）で参加チーム代表・副代表のフォルダ作成は不在と同一の 404 TOUR_029 で DB 不変")
    void ac19_BULLETINスペース欠落のフォルダ作成は404() throws Exception {
        Map<String, Object> before = snapshot();
        for (Long actor : List.of(f.pAdminId, f.pDeputyId)) {
            assertSameAsMissing(createTournamentFolder(f.t4Missing, "欠落"), createTournamentFolder(ABSENT_ID, "欠落"),
                    actor, "TOUR_029");
        }
        assertThat(snapshot()).isEqualTo(before);
        assertThat(countFolders("TOURNAMENT", f.t4Missing)).isZero();
    }

    @Test
    @DisplayName("AC-19: BULLETIN スペース論理削除の大会（T4d）で参加チーム代表・副代表のフォルダ作成は不在と同一の 404 TOUR_029 で DB 不変")
    void ac19_BULLETINスペース論理削除のフォルダ作成は404() throws Exception {
        Map<String, Object> before = snapshot();
        for (Long actor : List.of(f.pAdminId, f.pDeputyId)) {
            assertSameAsMissing(createTournamentFolder(f.t4Deleted, "論削"), createTournamentFolder(ABSENT_ID, "論削"),
                    actor, "TOUR_029");
        }
        assertThat(snapshot()).isEqualTo(before);
        assertThat(countFolders("TOURNAMENT", f.t4Deleted)).isZero();
    }

    // ========================================================================
    // AC-9: 大会スコープのフォルダ ID／ファイル ID を受けるファイル共有 EP
    // ========================================================================

    @Test
    @DisplayName("AC-9: 閲覧系のフォルダID EP（ファイル一覧・フォルダ詳細・子フォルダ一覧・権限一覧FOLDER）は閲覧権なしに不在フォルダと同一の 404 FILE_SHARING_001")
    void ac9_閲覧系フォルダIDEPは不在フォルダと同一() throws Exception {
        Map<String, Object> before = snapshot();
        for (Long actor : f.nonViewers()) {
            for (Map.Entry<String, Function<Long, MockHttpServletRequestBuilder>> ep : folderViewEps().entrySet()) {
                for (Long folder : List.of(folderT1, folderD1)) {
                    assertSameAsMissing(ep.getValue().apply(folder), ep.getValue().apply(ABSENT_FOLDER), actor,
                            "FILE_SHARING_001", ep.getKey());
                }
            }
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-9: 閲覧系のファイルID EP（詳細・DL URL・コメント・タグ・版一覧・スター・権限一覧FILE）は閲覧権なしに不在ファイルと同一の 404 FILE_SHARING_002、行は増えない")
    void ac9_閲覧系ファイルIDEPは不在ファイルと同一() throws Exception {
        Map<String, Object> before = snapshot();
        for (Long actor : f.nonViewers()) {
            for (Map.Entry<String, Function<Long, MockHttpServletRequestBuilder>> ep : fileViewEps().entrySet()) {
                for (Long file : List.of(fileT1, fileD1)) {
                    assertSameAsMissing(ep.getValue().apply(file), ep.getValue().apply(ABSENT_FILE), actor,
                            "FILE_SHARING_002", ep.getKey());
                }
            }
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-9: 投稿系のフォルダID EP（ファイル登録・presign・フォルダ削除・権限付与FOLDER）は閲覧権なしに不在フォルダと同一の 404 FILE_SHARING_001、DB・ACL 不変")
    void ac9_投稿系フォルダIDEPは不在フォルダと同一() throws Exception {
        Map<String, Object> before = snapshot();
        for (Long actor : f.nonViewers()) {
            for (Map.Entry<String, Function<Long, MockHttpServletRequestBuilder>> ep : folderPostEps().entrySet()) {
                for (Long folder : List.of(folderT1, folderD1)) {
                    assertSameAsMissing(ep.getValue().apply(folder), ep.getValue().apply(ABSENT_FOLDER), actor,
                            "FILE_SHARING_001", ep.getKey());
                }
            }
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-9: 投稿系のファイルID EP（更新・削除・版追加・リンク一覧/発行・権限付与FILE）は閲覧権なしに不在ファイルと同一の 404 FILE_SHARING_002、DB 不変")
    void ac9_投稿系ファイルIDEPは不在ファイルと同一() throws Exception {
        Map<String, Object> before = snapshot();
        for (Long actor : f.nonViewers()) {
            for (Map.Entry<String, Function<Long, MockHttpServletRequestBuilder>> ep : filePostEps().entrySet()) {
                for (Long file : List.of(fileT1, fileD1)) {
                    assertSameAsMissing(ep.getValue().apply(file), ep.getValue().apply(ABSENT_FILE), actor,
                            "FILE_SHARING_002", ep.getKey());
                }
            }
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-9: 閲覧可・投稿不可（参加チーム一般メンバー）の投稿系フォルダID/ファイルID EP は 403 TOUR_031、DB 不変")
    void ac9_閲覧可投稿不可は403_TOUR_031() throws Exception {
        Map<String, Object> before = snapshot();
        for (Map.Entry<String, Function<Long, MockHttpServletRequestBuilder>> ep : folderPostEps().entrySet()) {
            assertRejected(ep.getValue().apply(folderT1), f.pMemberId, 403, "TOUR_031", ep.getKey());
        }
        for (Map.Entry<String, Function<Long, MockHttpServletRequestBuilder>> ep : filePostEps().entrySet()) {
            assertRejected(ep.getValue().apply(fileT1), f.pMemberId, 403, "TOUR_031", ep.getKey());
        }
        assertThat(snapshot()).isEqualTo(before);
    }

    @Test
    @DisplayName("AC-12: 閲覧可（参加チーム一般・主催ADMIN）はファイル詳細・フォルダ詳細・コメント一覧を 200 で取得できる。"
            + "Z-C1: SYSTEM_ADMIN は不在と同一の 404")
    void ac12_閲覧可は閲覧系EPで200() throws Exception {
        // 戦役 Z-C1: 旧テストは sysAdminId も 200 としていた（運営アカウントの素通し）。除去後は部外者と同じ 404。
        for (MockHttpServletRequestBuilder req : List.of(
                get("/api/v1/files/{id}", fileT1),
                get("/api/v1/files/folders/{id}", folderT1),
                get("/api/v1/files/{id}/comments", fileD1))) {
            MvcResult r = http(req, f.sysAdminId);
            assertThat(r.getResponse().getStatus()).as("actor=sysAdmin " + body(r)).isEqualTo(404);
        }
        for (Long actor : List.of(f.pMemberId, f.orgAdminId)) {
            for (MockHttpServletRequestBuilder req : List.of(
                    get("/api/v1/files/{id}", fileT1),
                    get("/api/v1/files/folders/{id}", folderT1),
                    get("/api/v1/files/{id}/comments", fileD1))) {
                MvcResult r = http(req, actor);
                assertThat(r.getResponse().getStatus()).as("actor=" + actor + " " + body(r)).isEqualTo(200);
            }
        }
    }

    @Test
    @DisplayName("AC-13: 未認証のファイル共有 EP（ファイル詳細・フォルダ詳細・ファイル削除）は実在・不在とも同一の 401")
    void ac13_未認証のファイル共有EPは同一の401() throws Exception {
        assertSameUnauthenticated(get("/api/v1/files/{id}", fileT1), get("/api/v1/files/{id}", ABSENT_FILE));
        assertSameUnauthenticated(get("/api/v1/files/folders/{id}", folderT1),
                get("/api/v1/files/folders/{id}", ABSENT_FOLDER));
        assertSameUnauthenticated(delete("/api/v1/files/{id}", fileT1), delete("/api/v1/files/{id}", ABSENT_FILE));
    }

    // ========================================================================
    // EP 定義（設計書 §3 ファイル共有表。子リソース ID EP は対象外）
    // ========================================================================

    private Map<String, Function<Long, MockHttpServletRequestBuilder>> folderViewEps() {
        Map<String, Function<Long, MockHttpServletRequestBuilder>> m = new LinkedHashMap<>();
        m.put("GET /files?folderId", id -> get("/api/v1/files").param("folderId", String.valueOf(id)));
        m.put("GET /files/folders/{id}", id -> get("/api/v1/files/folders/{id}", id));
        // 汎用フォルダ一覧の parent_id 指定は親フォルダ実体のスコープで認可する（大会フォルダも到達する）。
        m.put("GET /files/folders?parent_id", id -> get("/api/v1/files/folders")
                .param("scope_type", "TOURNAMENT").param("scope_id", "1").param("parent_id", String.valueOf(id)));
        m.put("GET /file-permissions FOLDER", id -> get("/api/v1/file-permissions")
                .param("targetType", "FOLDER").param("targetId", String.valueOf(id)));
        return m;
    }

    private Map<String, Function<Long, MockHttpServletRequestBuilder>> fileViewEps() {
        Map<String, Function<Long, MockHttpServletRequestBuilder>> m = new LinkedHashMap<>();
        m.put("GET /files/{id}", id -> get("/api/v1/files/{id}", id));
        m.put("GET /files/{id}/download-url", id -> get("/api/v1/files/{id}/download-url", id));
        m.put("GET /files/{id}/comments", id -> get("/api/v1/files/{id}/comments", id));
        m.put("POST /files/{id}/comments", id -> json(post("/api/v1/files/{id}/comments", id),
                Map.of("body", "CMP0726 越境コメント")));
        m.put("GET /files/{id}/tags", id -> get("/api/v1/files/{id}/tags", id));
        m.put("POST /files/{id}/tags", id -> json(post("/api/v1/files/{id}/tags", id), Map.of("tagName", "越境")));
        m.put("GET /files/{id}/versions", id -> get("/api/v1/files/{id}/versions", id));
        m.put("POST /files/{id}/stars", id -> post("/api/v1/files/{id}/stars", id));
        m.put("DELETE /files/{id}/stars", id -> delete("/api/v1/files/{id}/stars", id));
        m.put("GET /file-permissions FILE", id -> get("/api/v1/file-permissions")
                .param("targetType", "FILE").param("targetId", String.valueOf(id)));
        return m;
    }

    private Map<String, Function<Long, MockHttpServletRequestBuilder>> folderPostEps() {
        Map<String, Function<Long, MockHttpServletRequestBuilder>> m = new LinkedHashMap<>();
        m.put("POST /files", id -> {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("folderId", id);
            b.put("name", "cmp0726-越境.pdf");
            b.put("fileKey", "files/TOURNAMENT/0/cmp0726-" + UUID.randomUUID() + ".pdf");
            b.put("fileSize", 10L);
            b.put("contentType", "application/pdf");
            return json(post("/api/v1/files"), b);
        });
        m.put("POST /files/presign-upload", id -> {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("folderId", id);
            b.put("fileName", "cmp0726-越境.pdf");
            b.put("contentType", "application/pdf");
            b.put("fileSize", 10L);
            return json(post("/api/v1/files/presign-upload"), b);
        });
        m.put("DELETE /files/folders/{id}", id -> delete("/api/v1/files/folders/{id}", id));
        m.put("POST /file-permissions FOLDER", id -> json(post("/api/v1/file-permissions"), permissionBody("FOLDER", id)));
        return m;
    }

    private Map<String, Function<Long, MockHttpServletRequestBuilder>> filePostEps() {
        Map<String, Function<Long, MockHttpServletRequestBuilder>> m = new LinkedHashMap<>();
        m.put("PATCH /files/{id}", id -> json(patch("/api/v1/files/{id}", id), Map.of("name", "cmp0726-改竄.pdf")));
        m.put("DELETE /files/{id}", id -> delete("/api/v1/files/{id}", id));
        m.put("POST /files/{id}/versions", id -> {
            Map<String, Object> b = new LinkedHashMap<>();
            b.put("fileKey", "files/TOURNAMENT/0/cmp0726-v-" + UUID.randomUUID() + ".pdf");
            b.put("fileSize", 10L);
            b.put("contentType", "application/pdf");
            return json(post("/api/v1/files/{id}/versions", id), b);
        });
        m.put("GET /files/{id}/links", id -> get("/api/v1/files/{id}/links", id));
        m.put("POST /files/{id}/links", id -> json(post("/api/v1/files/{id}/links", id),
                Map.of("expiresAt", LocalDateTime.now().plusDays(1).withNano(0).toString())));
        m.put("POST /file-permissions FILE", id -> json(post("/api/v1/file-permissions"), permissionBody("FILE", id)));
        return m;
    }

    private Map<String, Object> permissionBody(String targetType, Long targetId) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("targetType", targetType);
        b.put("targetId", targetId);
        b.put("permissionType", "READ");
        b.put("permissionTargetType", "USER");
        b.put("permissionTargetId", f.outsiderId);
        return b;
    }

    private MockHttpServletRequestBuilder createTournamentFolder(Long tid, String name) throws Exception {
        return json(post("/api/v1/tournaments/{t}/folders", tid), folderBody("TOURNAMENT", name));
    }

    private MockHttpServletRequestBuilder createDivisionFolder(Long tid, Long did, String name) throws Exception {
        return json(post("/api/v1/tournaments/{t}/divisions/{d}/folders", tid, did),
                folderBody("TOURNAMENT_DIVISION", name));
    }

    private Map<String, Object> folderBody(String scopeType, String name) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("name", "CMP0726 " + name + " " + suffix + " " + UUID.randomUUID().toString().substring(0, 4));
        b.put("scopeType", scopeType);
        return b;
    }

    private MockHttpServletRequestBuilder json(MockHttpServletRequestBuilder req, Map<String, ?> body) {
        try {
            return req.contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    // ========================================================================
    // 判定
    // ========================================================================

    private void assertSameAsMissing(MockHttpServletRequestBuilder existing, MockHttpServletRequestBuilder missing,
                                     Long actor, String expectedCode) throws Exception {
        assertSameAsMissing(existing, missing, actor, expectedCode, "");
    }

    /**
     * 秘匿対象への応答が、不在 ID への応答と status・error.code・error.message・本文全体まで一致し、
     * 期待の絶対値（404 + expectedCode）であることを検査する（{@code FriendContentForwardExistenceOracleContractIT} の型）。
     */
    private void assertSameAsMissing(MockHttpServletRequestBuilder existing, MockHttpServletRequestBuilder missing,
                                     Long actor, String expectedCode, String ep) throws Exception {
        MvcResult m = http(missing, actor);
        MvcResult e = http(existing, actor);
        String label = ep + " actor=" + actor + " existing=" + body(e) + " missing=" + body(m);
        assertThat(m.getResponse().getStatus()).as("不在側の絶対値 " + label).isEqualTo(404);
        assertThat(json(m).path("error").path("code").asText()).as("不在側の絶対値 " + label).isEqualTo(expectedCode);
        assertThat(e.getResponse().getStatus()).as("status が不在と一致 " + label).isEqualTo(m.getResponse().getStatus());
        assertThat(json(e).path("error").path("code").asText()).as("error.code が不在と一致 " + label)
                .isEqualTo(expectedCode);
        assertThat(json(e).path("error").path("message").asText()).as("error.message が不在と一致 " + label)
                .isEqualTo(json(m).path("error").path("message").asText());
        assertThat(json(e)).as("本文全体が不在と一致 " + label).isEqualTo(json(m));
    }

    private void assertRejected(MockHttpServletRequestBuilder request, Long actor, int status, String code)
            throws Exception {
        assertRejected(request, actor, status, code, "");
    }

    private void assertRejected(MockHttpServletRequestBuilder request, Long actor, int status, String code, String ep)
            throws Exception {
        MvcResult r = http(request, actor);
        String label = ep + " actor=" + actor + " " + body(r);
        assertThat(r.getResponse().getStatus()).as(label).isEqualTo(status);
        assertThat(json(r).path("error").path("code").asText()).as(label).isEqualTo(code);
    }

    private void assertSameUnauthenticated(MockHttpServletRequestBuilder existing, MockHttpServletRequestBuilder missing)
            throws Exception {
        MvcResult m = http(missing, null);
        MvcResult e = http(existing, null);
        String label = "existing=" + body(e) + " missing=" + body(m);
        assertThat(m.getResponse().getStatus()).as(label).isEqualTo(401);
        assertThat(e.getResponse().getStatus()).as(label).isEqualTo(401);
        assertThat(json(e).path("error").path("code").asText()).as(label)
                .isEqualTo(json(m).path("error").path("code").asText());
    }

    /**
     * 副作用の観測点（フォルダ・ファイル・子行・権限・ストレージ ACL）。拒否の前後でこの写像が一致することを要求する。
     */
    private Map<String, Object> snapshot() {
        String scopes = scopeCondition();
        String folderIds = "SELECT id FROM shared_folders WHERE " + scopes;
        String fileIds = "SELECT id FROM shared_files WHERE folder_id IN (" + folderIds + ")";
        Map<String, Object> s = new LinkedHashMap<>();
        s.put("folders", count("SELECT COUNT(*) FROM shared_folders WHERE deleted_at IS NULL AND " + scopes));
        s.put("files", count("SELECT COUNT(*) FROM shared_files WHERE deleted_at IS NULL AND folder_id IN ("
                + folderIds + ")"));
        s.put("fileNames", jdbc.queryForList("SELECT name FROM shared_files WHERE folder_id IN (" + folderIds
                + ") ORDER BY id", String.class));
        for (String child : List.of("shared_file_stars", "shared_file_comments", "shared_file_tags",
                "shared_file_links", "shared_file_versions")) {
            s.put(child, count("SELECT COUNT(*) FROM " + child + " WHERE file_id IN (" + fileIds + ")"));
        }
        s.put("file_permissions", count("SELECT COUNT(*) FROM file_permissions WHERE (target_type = 'FILE' AND target_id IN ("
                + fileIds + ")) OR (target_type = 'FOLDER' AND target_id IN (" + folderIds + "))"));
        s.put("storage_acls", count("SELECT COUNT(*) FROM storage_acls WHERE owner_id IN (" + idList(f.userIds()) + ")"));
        return s;
    }

    private String scopeCondition() {
        return "((scope_type = 'TOURNAMENT' AND scope_ref_id IN (" + idList(f.tournamentIds()) + "))"
                + " OR (scope_type = 'TOURNAMENT_DIVISION' AND scope_ref_id IN (" + idList(f.divisionIds()) + ")))";
    }

    private int countFolders(String scopeType, Long scopeRefId) {
        return count("SELECT COUNT(*) FROM shared_folders WHERE scope_type = '" + scopeType
                + "' AND scope_ref_id = " + scopeRefId);
    }

    private int count(String sql) {
        Integer n = jdbc.queryForObject(sql, Integer.class);
        return n == null ? 0 : n;
    }

    private static String idList(List<Long> ids) {
        List<Long> safe = new ArrayList<>(ids);
        if (safe.isEmpty()) {
            safe.add(-1L);
        }
        return safe.stream().map(String::valueOf).collect(Collectors.joining(","));
    }

    // ========================================================================
    // CMP-261224-1829: ルート直下のフォルダ名の重複判定を作成先スコープの中に限る（試練）
    // ========================================================================

    /**
     * CMP-261224-1829 大会系（P5 {@code POST /tournaments/{t}/folders}・P6 {@code .../divisions/{d}/folders}・
     * P7 自動付帯 {@code provisionDefaultFolder}）の受け入れテスト（試練）。
     *
     * <p><b>red の根拠（origin/main）</b>: {@code SharedFolderService#createTournamentScopedFolder} の
     * {@code validateFolderNameUnique} は {@code existsByParentIdAndName(null, name)}（全スコープ横断）。
     * 別の大会・ディビジョンの同名ルートで 409 になり（AC-6）、大会の自動付帯「大会要項」「規約」がひとつでもあれば、
     * 全チーム・全組織・全個人でその名前のルートを作れない（AC-7）。</p>
     *
     * <p>名前は {@link #folderBody} と違って加工しない（同名判定を試すため）。比較に使う名前はテストの始めに一度だけ決める。
     * D1 は T1 配下、D2 は T2 配下。自動付帯は {@link SharedFolderService#provisionDefaultFolder} を実際に呼び、
     * 行ができたことを先に確かめる。チーム・組織・個人に作った行は ID を追跡し、所有行だけを {@code @AfterEach} で消す。</p>
     */
    @Nested
    @DisplayName("CMP-261224-1829 大会系のルート直下の同名判定はスコープ内に限る")
    class RootNameScope1829 {

        private String n(String label) {
            return "1829 " + label + " " + suffix;
        }

        // ── AC-6 大会・ディビジョン ─────────────────────────────────────

        @Test
        @DisplayName("AC-6 P5: T1 に「資料A」があっても、T2 の「資料A」は 201（red）")
        void ac6_別大会の同名ルートは201() throws Exception {
            String name = n("資料A");
            seedTournamentScoped(FileScopeType.TOURNAMENT, f.t1, null, name);

            MvcResult r = http(createRaw("/api/v1/tournaments/" + f.t2 + "/folders", "TOURNAMENT", name, null),
                    f.orgAdminId);

            assertCreated1829(r, name);
            assertThat(countRootNamed("TOURNAMENT", f.t2, name)).isEqualTo(1);
        }

        @Test
        @DisplayName("AC-6 P6: D2（T2 配下）に「資料B」があっても、D1（T1 配下）の「資料B」は 201（red）")
        void ac6_別ディビジョンの同名ルートは201() throws Exception {
            String name = n("資料B");
            seedTournamentScoped(FileScopeType.TOURNAMENT_DIVISION, f.d2, null, name);

            MvcResult r = http(createRaw("/api/v1/tournaments/" + f.t1 + "/divisions/" + f.d1 + "/folders",
                    "TOURNAMENT_DIVISION", name, null), f.orgAdminId);

            assertCreated1829(r, name);
            assertThat(countRootNamed("TOURNAMENT_DIVISION", f.d1, name)).isEqualTo(1);
        }

        @Test
        @DisplayName("AC-6 P5・P6・P7: T2 の自動付帯「大会要項」と同名を T2 に作ると 409、D1 の自動付帯「規約」と同名を D1 に作ると 409（green 固定）")
        void ac6_同じ大会の自動付帯と同名は409() throws Exception {
            provision(FileScopeType.TOURNAMENT, f.t2, "大会要項");
            provision(FileScopeType.TOURNAMENT_DIVISION, f.d1, "規約");

            assertDuplicate1829(http(createRaw("/api/v1/tournaments/" + f.t2 + "/folders", "TOURNAMENT",
                    "大会要項", null), f.orgAdminId));
            assertDuplicate1829(http(createRaw("/api/v1/tournaments/" + f.t1 + "/divisions/" + f.d1 + "/folders",
                    "TOURNAMENT_DIVISION", "規約", null), f.orgAdminId));
        }

        @Test
        @DisplayName("AC-6: 大会 ID とディビジョン ID が同じ数値で同名のルートでも、互いに妨げない（DB 直挿しで用意。red）")
        void ac6_数値の同じ大会とディビジョンの同名ルートは互いに妨げない() throws Exception {
            String tName = n("数値一致 大会側");
            String dName = n("数値一致 ディビジョン側");
            // T1 の ID と同じ数値の scope_ref_id を持つディビジョンスコープの行、D1 の ID と同じ数値の大会スコープの行。
            owned1829.add(seedTournamentScoped(FileScopeType.TOURNAMENT_DIVISION, f.t1, null, tName));
            owned1829.add(seedTournamentScoped(FileScopeType.TOURNAMENT, f.d1, null, dName));

            assertCreated1829(http(createRaw("/api/v1/tournaments/" + f.t1 + "/folders", "TOURNAMENT", tName, null),
                    f.orgAdminId), tName);
            assertCreated1829(http(createRaw("/api/v1/tournaments/" + f.t1 + "/divisions/" + f.d1 + "/folders",
                    "TOURNAMENT_DIVISION", dName, null), f.orgAdminId), dName);
        }

        // ── AC-7 自動付帯の巻き添え解消（red） ─────────────────────────

        @Test
        @DisplayName("AC-7: 大会の自動付帯「大会要項」・ディビジョンの「規約」があっても、チーム・主催組織・個人のルートに同名を作れる（201）")
        void ac7_自動付帯の名前でもチーム組織個人のルートを作れる() throws Exception {
            provision(FileScopeType.TOURNAMENT, f.t1, "大会要項");
            provision(FileScopeType.TOURNAMENT_DIVISION, f.d1, "規約");

            for (String name : List.of("大会要項", "規約")) {
                // 参加チームの代表がチームのルートに
                assertCreated1829(http(createRaw("/api/v1/teams/" + f.participantTeamId + "/folders", "TEAM",
                        name, null), f.pAdminId), name);
                // 主催組織 A の ADMIN が組織のルートに（Q4=A: 組織と主催大会は別の名前空間）
                assertCreated1829(http(createRaw("/api/v1/organizations/" + f.organizerOrgId + "/folders",
                        "ORGANIZATION", name, null), f.orgAdminId), name);
                // 部外者が個人のルートに
                assertCreated1829(http(createRaw("/api/v1/me/folders", "PERSONAL", name, null), f.outsiderId), name);
            }
        }

        // ── AC-8a 配下の重複判定は不変（green 固定） ───────────────────

        @Test
        @DisplayName("AC-8a P5・P6: 同じ親に同名の子は 409、同じ大会の別の親なら 201")
        void ac8a_大会の配下は同じ親の中だけで判定() throws Exception {
            String child = n("大会の子");
            Long otherParent = seedTournamentScoped(FileScopeType.TOURNAMENT, f.t1, null, n("大会の別の親"));
            seedTournamentScoped(FileScopeType.TOURNAMENT, f.t1, folderT1, child);
            Long otherDivParent = seedTournamentScoped(FileScopeType.TOURNAMENT_DIVISION, f.d1, null,
                    n("ディビジョンの別の親"));
            seedTournamentScoped(FileScopeType.TOURNAMENT_DIVISION, f.d1, folderD1, child);
            String t = "/api/v1/tournaments/" + f.t1 + "/folders";
            String d = "/api/v1/tournaments/" + f.t1 + "/divisions/" + f.d1 + "/folders";

            assertDuplicate1829(http(createRaw(t, "TOURNAMENT", child, folderT1), f.orgAdminId));
            assertCreated1829(http(createRaw(t, "TOURNAMENT", child, otherParent), f.orgAdminId), child);
            assertDuplicate1829(http(createRaw(d, "TOURNAMENT_DIVISION", child, folderD1), f.orgAdminId));
            assertCreated1829(http(createRaw(d, "TOURNAMENT_DIVISION", child, otherDivParent), f.orgAdminId), child);
        }

        // ── AC-9 論理削除済みは数えない（green 固定） ──────────────────

        @Test
        @DisplayName("AC-9 P5・P6: 同じ大会・ディビジョンに論理削除済みの同名ルートがあっても 201")
        void ac9_大会の論理削除済みの同名は数えない() throws Exception {
            // 大会とディビジョンで別の名前にする（同じ名前だと、今の全スコープ横断の判定で先に作った行に当たってしまう）。
            String tName = n("大会のゴミ箱");
            String dName = n("ディビジョンのゴミ箱");
            Long t = seedTournamentScoped(FileScopeType.TOURNAMENT, f.t1, null, tName);
            Long d = seedTournamentScoped(FileScopeType.TOURNAMENT_DIVISION, f.d1, null, dName);
            jdbc.update("UPDATE shared_folders SET deleted_at = NOW() WHERE id IN (?, ?)", t, d);

            assertCreated1829(http(createRaw("/api/v1/tournaments/" + f.t1 + "/folders", "TOURNAMENT", tName, null),
                    f.orgAdminId), tName);
            assertCreated1829(http(createRaw("/api/v1/tournaments/" + f.t1 + "/divisions/" + f.d1 + "/folders",
                    "TOURNAMENT_DIVISION", dName, null), f.orgAdminId), dName);
        }

        // ── AC-11 認可が名前判定より先（大会側・green 固定） ──────────

        @Test
        @DisplayName("AC-11 P5・P6: 閲覧権なしは同名・別名とも同じ 404 TOUR_029、閲覧可・投稿不可は同名・別名とも同じ 403 TOUR_031。名前の照会も保存もせず DB 不変")
        void ac11_大会の認可拒否は同名でも別名でも同じ() throws Exception {
            String same = n("大会の同名");
            String other = n("大会の別名");
            seedTournamentScoped(FileScopeType.TOURNAMENT, f.t1, null, same);
            seedTournamentScoped(FileScopeType.TOURNAMENT_DIVISION, f.d1, null, same);
            String t = "/api/v1/tournaments/" + f.t1 + "/folders";
            String d = "/api/v1/tournaments/" + f.t1 + "/divisions/" + f.d1 + "/folders";
            Map<String, Object> before = snapshot();
            long totalBefore = count("SELECT COUNT(*) FROM shared_folders");

            record Expect(Long actor, int status, String code) { }
            List<Expect> expects = new ArrayList<>();
            for (Long actor : f.nonViewers()) {
                expects.add(new Expect(actor, 404, "TOUR_029"));
            }
            expects.add(new Expect(f.pMemberId, 403, "TOUR_031"));

            for (Expect e : expects) {
                for (String[] ep : List.of(new String[] {t, "TOURNAMENT"}, new String[] {d, "TOURNAMENT_DIVISION"})) {
                    Captured1829 sameRes = captured1829(createRaw(ep[0], ep[1], same, null), e.actor());
                    Captured1829 otherRes = captured1829(createRaw(ep[0], ep[1], other, null), e.actor());
                    String label = ep[1] + " actor=" + e.actor();
                    for (Captured1829 c : List.of(sameRes, otherRes)) {
                        assertThat(c.result().getResponse().getStatus()).as(label + " " + body(c.result()))
                                .isEqualTo(e.status());
                        assertThat(json(c.result()).path("error").path("code").asText()).as(label)
                                .isEqualTo(e.code());
                        assertThat(nameLookups1829(c.sqls())).as(label + " 名前の照会").isEmpty();
                        assertThat(inserts1829(c.sqls())).as(label + " 保存").isEmpty();
                    }
                    assertThat(json(sameRes.result())).as(label + " 同名と別名で本文が同じ")
                            .isEqualTo(json(otherRes.result()));
                }
            }
            assertThat(snapshot()).isEqualTo(before);
            assertThat(count("SELECT COUNT(*) FROM shared_folders")).isEqualTo(totalBefore);
        }

        // ── ヘルパー（1829） ──────────────────────────────────────────

        private void provision(FileScopeType type, Long scopeRefId, String name) {
            sharedFolderService.provisionDefaultFolder(type, f.organizerOrgId, scopeRefId, f.orgAdminId, name);
            assertThat(countRootNamed(type.name(), scopeRefId, name)).as("自動付帯の行ができている").isEqualTo(1);
        }

        private Long seedTournamentScoped(FileScopeType type, Long scopeRefId, Long parentId, String name) {
            return folderRepository.save(SharedFolderEntity.builder()
                    .scopeType(type).organizationId(f.organizerOrgId).scopeRefId(scopeRefId).parentId(parentId)
                    .name(name).createdBy(f.orgAdminId).build()).getId();
        }

        private int countRootNamed(String scopeType, Long scopeRefId, String name) {
            Integer c = jdbc.queryForObject("SELECT COUNT(*) FROM shared_folders WHERE scope_type = ? AND scope_ref_id = ? "
                    + "AND parent_id IS NULL AND deleted_at IS NULL AND name = ?", Integer.class,
                    scopeType, scopeRefId, name);
            return c == null ? 0 : c;
        }

        private void assertCreated1829(MvcResult r, String name) throws Exception {
            assertThat(r.getResponse().getStatus()).as("201 を期待: " + name + " → " + body(r)).isEqualTo(201);
            JsonNode data = json(r).path("data");
            assertThat(data.path("name").asText()).isEqualTo(name);
            owned1829.add(data.path("id").asLong());
        }

        private void assertDuplicate1829(MvcResult r) throws Exception {
            assertThat(r.getResponse().getStatus()).as("409 を期待: " + body(r)).isEqualTo(409);
            assertThat(json(r).path("error").path("code").asText()).isEqualTo("FILE_SHARING_013");
            assertThat(json(r).path("error").path("message").asText()).isEqualTo("同名のフォルダが既に存在します");
        }
    }

    // ── 1829・2317 で共用するヘルパー（CMP-261226-2317 で RootNameScope1829 から外側へ移した。中身は不変） ──

    /** 名前を加工しない POST（{@link #folderBody} は接頭辞と UUID を足すので同名テストに使えない）。 */
    private MockHttpServletRequestBuilder createRaw(String url, String scopeType, String name, Long parentId) {
        Map<String, Object> b = new LinkedHashMap<>();
        b.put("name", name);
        b.put("scopeType", scopeType);
        if (parentId != null) {
            b.put("parentId", parentId);
        }
        return json(post(url), b);
    }

    private Captured1829 captured1829(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        // 認証トークンの発行は計測の外で済ませる。
        request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("MEMBER")));
        try (SqlIntentCounter.CurrentThreadCapture capture = SqlIntentCounter.captureCurrentThread()) {
            MvcResult r = mvc.perform(request).andReturn();
            return new Captured1829(r, capture.capturedSqls());
        }
    }

    private record Captured1829(MvcResult result, List<String> sqls) { }

    private static final Pattern NAME_EQ_1829 = Pattern.compile("\\bname\\s*=\\s*\\?");

    /** shared_folders を名前の等号で引く SELECT（名前判定）。エイリアス・全文には依存しない。 */
    private static List<String> nameLookups1829(List<String> sqls) {
        return sqls.stream()
                .filter(q -> {
                    String l = q.toLowerCase(Locale.ROOT).trim();
                    int w = l.indexOf(" where ");
                    return l.startsWith("select") && l.contains("from shared_folders") && w >= 0
                            && NAME_EQ_1829.matcher(l.substring(w)).find();
                })
                .toList();
    }

    private static List<String> inserts1829(List<String> sqls) {
        return sqls.stream()
                .filter(q -> q.toLowerCase(Locale.ROOT).trim().startsWith("insert into shared_folders"))
                .toList();
    }

    /** shared_folders を主キーの等号で引く SELECT（親の取得）。{@code parent_id = ?}・{@code scope_ref_id = ?} は数えない。 */
    private static final Pattern ID_EQ_2317 = Pattern.compile("(?:^|[^a-z0-9_])id\\s*=\\s*\\?");

    private static List<String> idLookups2317(List<String> sqls) {
        return sqls.stream()
                .filter(q -> {
                    String l = q.toLowerCase(Locale.ROOT).trim();
                    int w = l.indexOf(" where ");
                    return l.startsWith("select") && l.contains("from shared_folders") && w >= 0
                            && ID_EQ_2317.matcher(l.substring(w)).find();
                })
                .toList();
    }

    // ========================================================================
    // CMP-261226-2317: 大会・ディビジョンのフォルダ作成で親フォルダを検証する（試練）
    // ========================================================================

    /**
     * CMP-261226-2317 大会系（P5 {@code POST /tournaments/{t}/folders}・P6 {@code .../divisions/{d}/folders}）の
     * フォルダ作成で、{@code parentId} が作成先と同じスコープのフォルダであることを確かめる受け入れテスト（試練）。
     *
     * <p><b>red の根拠（origin/main）</b>: {@code SharedFolderService#createTournamentScopedFolder} は
     * {@code request.parentId} をそのまま Entity に入れる（チーム・組織・個人の作成にある {@code checkParentWithinScope} が無い）。
     * 他スコープ・論理削除済みの親は 201（接ぎ木）、同名の子があれば 409、不在の親 ID は自己参照 FK 違反で 404 以外になる。</p>
     *
     * <p>親（K1〜K13）は試験内で作り、ID を {@link #owned2317} で追跡して所有行だけを消す。非公開の野球部は
     * fixture の失格チーム X（ADMIN = xAdmin）の公開範囲を MEMBERS_AND_ABOVE に変えて使う。D1b（T1 の別ディビジョン）と
     * 主催組織 A の DEPUTY_ADMIN は直挿しし、所有 ID で後始末する。AC-17（親子のスコープの食い違いが無いこと）は
     * 各テストの処理の後・所有行の削除前に {@link #ac17_親子のスコープが食い違う生きた行が無い()} で確かめる（M-5）。</p>
     */
    @Nested
    @DisplayName("CMP-261226-2317 大会フォルダ作成の親の検証")
    class ParentScope2317 {

        private final List<Long> owned2317 = new ArrayList<>();
        private final List<Long> ownedDivisions2317 = new ArrayList<>();
        private final List<Long> ownedUsers2317 = new ArrayList<>();
        private final List<UUID> ownedSpaces2317 = new ArrayList<>();

        /** T1（非公開）を作成先とする P5 の URL・D1（非公開）を作成先とする P6 の URL。 */
        private String p5;
        private String p6;

        private Long d1b;
        private Long orgDeputyId;
        /** 非公開の野球部（fixture の失格チーム X）と、その部長。 */
        private Long baseballTeamId;
        private Long baseballAdminId;

        // K1 同じ大会（ディビジョン）のルート、K1c その子、K2 その孫
        private Long k1T;
        private Long k1Tc;
        private Long k2T;
        private Long k1D;
        private Long k1Dc;
        private Long k2D;
        /** K3 同じ大会の別ディビジョン（D1b）のルート。 */
        private Long k3;
        /** K5 同じ主催の別大会 T5、K6 他組織の大会 TF。 */
        private Long k5;
        private Long k6;
        /** K7 主催組織 A の組織フォルダ、K9 他組織の組織フォルダ。 */
        private Long k7;
        private Long k9;
        /** K8a 投稿者自身のチーム（参加チーム）、K8b 非公開の野球部のフォルダとその子。 */
        private Long k8a;
        private Long k8b;
        private Long k8bChild;
        private String k8bChildName;
        /** K10 個人フォルダ（所有者 ID → フォルダ ID）。 */
        private final Map<Long, Long> k10 = new LinkedHashMap<>();
        /** K11 同じ大会（ディビジョン）の論理削除済み。 */
        private Long k11T;
        private Long k11D;
        /** K13 数値一致: scope_ref_id＝T1 の TOURNAMENT_DIVISION 行、＝D1 の TOURNAMENT 行。 */
        private Long k13T;
        private Long k13D;
        /** K12 不在 ID。 */
        private final Long k12 = ABSENT_FOLDER;

        @BeforeEach
        void 親を用意する() {
            p5 = "/api/v1/tournaments/" + f.t1 + "/folders";
            p6 = "/api/v1/tournaments/" + f.t1 + "/divisions/" + f.d1 + "/folders";
            baseballTeamId = f.disqualifiedTeamId;
            baseballAdminId = f.xAdminId;
            f.tx(() -> {
                jdbc.update("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = ?", baseballTeamId);
                d1b = insertReturningId("INSERT INTO tournament_divisions (tournament_id, name, level, promotion_slots, "
                        + "relegation_slots, playoff_promotion_slots, sort_order, created_at, updated_at) VALUES ("
                        + f.t1 + ", '2317 D1b " + suffix + "', 2, 0, 0, 0, 1, NOW(), NOW())");
                ownedDivisions2317.add(d1b);
                orgDeputyId = users.save(UserEntity.builder().email("cmp2317-" + UUID.randomUUID() + "@example.com")
                        .lastName("試練").firstName("主催副管理者").displayName("主催副管理者").isSearchable(false)
                        .status(UserEntity.UserStatus.ACTIVE).locale("ja").timezone("Asia/Tokyo").build()).getId();
                ownedUsers2317.add(orgDeputyId);
                MembershipTestHelper.insertMembership(em, orgDeputyId, ScopeType.ORGANIZATION, f.organizerOrgId,
                        RoleKind.MEMBER);
                MembershipTestHelper.insertUserRole(em, orgDeputyId, "DEPUTY_ADMIN", null, f.organizerOrgId);

                k1T = scoped(FileScopeType.TOURNAMENT, f.t1, null, "K1 T1 ルート");
                k1Tc = scoped(FileScopeType.TOURNAMENT, f.t1, k1T, "K1 T1 子");
                k2T = scoped(FileScopeType.TOURNAMENT, f.t1, k1Tc, "K2 T1 孫");
                k1D = scoped(FileScopeType.TOURNAMENT_DIVISION, f.d1, null, "K1 D1 ルート");
                k1Dc = scoped(FileScopeType.TOURNAMENT_DIVISION, f.d1, k1D, "K1 D1 子");
                k2D = scoped(FileScopeType.TOURNAMENT_DIVISION, f.d1, k1Dc, "K2 D1 孫");
                k3 = scoped(FileScopeType.TOURNAMENT_DIVISION, d1b, null, "K3 D1b ルート");
                k5 = scoped(FileScopeType.TOURNAMENT, f.t5, null, "K5 T5 ルート");
                k6 = own(SharedFolderEntity.builder().scopeType(FileScopeType.TOURNAMENT).organizationId(f.foreignOrgId)
                        .scopeRefId(f.tf).name(n2317("K6 TF ルート")).createdBy(f.foreignAdminId).build());
                k7 = own(SharedFolderEntity.builder().scopeType(FileScopeType.ORGANIZATION)
                        .organizationId(f.organizerOrgId).name(n2317("K7 主催組織")).createdBy(f.orgAdminId).build());
                k9 = own(SharedFolderEntity.builder().scopeType(FileScopeType.ORGANIZATION)
                        .organizationId(f.foreignOrgId).name(n2317("K9 他組織")).createdBy(f.foreignAdminId).build());
                k8a = own(SharedFolderEntity.builder().scopeType(FileScopeType.TEAM).teamId(f.participantTeamId)
                        .name(n2317("K8a 参加チーム")).createdBy(f.pAdminId).build());
                k8b = own(SharedFolderEntity.builder().scopeType(FileScopeType.TEAM).teamId(baseballTeamId)
                        .name(n2317("K8b 野球部 合宿資料")).createdBy(baseballAdminId).build());
                k8bChildName = n2317("野球部の子");
                k8bChild = own(SharedFolderEntity.builder().scopeType(FileScopeType.TEAM).teamId(baseballTeamId)
                        .parentId(k8b).name(k8bChildName).createdBy(baseballAdminId).build());
                for (Long owner : List.of(f.orgAdminId, f.pAdminId, f.pDeputyId, f.outsiderId)) {
                    k10.put(owner, own(SharedFolderEntity.builder().scopeType(FileScopeType.PERSONAL).userId(owner)
                            .name(n2317("K10 個人 " + owner)).createdBy(owner).build()));
                }
                k11T = scoped(FileScopeType.TOURNAMENT, f.t1, null, "K11 T1 論理削除");
                k11D = scoped(FileScopeType.TOURNAMENT_DIVISION, f.d1, null, "K11 D1 論理削除");
                k13T = scoped(FileScopeType.TOURNAMENT_DIVISION, f.t1, null, "K13 数値一致 T1");
                k13D = scoped(FileScopeType.TOURNAMENT, f.d1, null, "K13 数値一致 D1");
                return null;
            });
            jdbc.update("UPDATE shared_folders SET deleted_at = NOW() WHERE id IN (?, ?)", k11T, k11D);
        }

        /** AC-17 を処理の後・所有行の削除前に確かめ、所有行を消す（M-5）。 */
        @AfterEach
        void ac17の後に所有行を片付ける() {
            try {
                ac17_親子のスコープが食い違う生きた行が無い();
            } finally {
                jdbc.update("DELETE FROM shared_folders WHERE parent_id IN (" + idList(owned2317) + ")"
                        + " AND created_by IN (" + idList(allUsers2317()) + ")");
                jdbc.update("DELETE FROM shared_folders WHERE id IN (" + idList(owned2317) + ")");
                for (Long d : ownedDivisions2317) {
                    jdbc.update("DELETE FROM shared_folders WHERE scope_type = 'TOURNAMENT_DIVISION' AND scope_ref_id = ?"
                            + " AND created_by IN (" + idList(allUsers2317()) + ")", d);
                    jdbc.update("DELETE FROM tournament_divisions WHERE id = ?", d);
                }
                for (UUID s : ownedSpaces2317) {
                    jdbc.update("DELETE FROM tournament_contact_space WHERE id = UNHEX(REPLACE(?, '-', ''))", s.toString());
                }
                for (Long u : ownedUsers2317) {
                    jdbc.update("DELETE FROM shared_folders WHERE created_by = ?", u);
                    jdbc.update("DELETE FROM storage_acls WHERE owner_id = ?", u);
                    jdbc.update("DELETE FROM audit_logs WHERE user_id = ?", u);
                    jdbc.update("DELETE FROM user_roles WHERE user_id = ?", u);
                    jdbc.update("DELETE FROM memberships WHERE user_id = ?", u);
                    jdbc.update("DELETE FROM users WHERE id = ?", u);
                }
            }
        }

        // ── AC-1 正当な親（green 固定） ───────────────────────────────

        @Test
        @DisplayName("AC-1 P5・P6: 主催ADMIN・参加チーム代表/副代表が同じ大会（ディビジョン）のルート・孫を親にすると 201。"
                + "parentId・scope_type・scope_ref_id・organization_id が一致し、1 行ずつ増える")
        void ac1_正当な親は201() throws Exception {
            for (Long actor : List.of(f.orgAdminId, f.pAdminId, f.pDeputyId)) {
                for (Target t : targets()) {
                    for (Long parent : List.of(t.k1(), t.k2())) {
                        String name = n2317("AC-1 正当 " + t.label() + " " + parent + " " + actor);
                        long total = count("SELECT COUNT(*) FROM shared_folders");
                        MvcResult r = http(createRaw(t.url(), t.scopeType(), name, parent), actor);
                        String label = t.label() + " parent=" + parent + " actor=" + actor + " " + body(r);
                        assertThat(r.getResponse().getStatus()).as(label).isEqualTo(201);
                        JsonNode data = json(r).path("data");
                        assertThat(data.path("parentId").asLong()).as(label).isEqualTo(parent);
                        Long id = data.path("id").asLong();
                        owned2317.add(id);
                        Map<String, Object> row = jdbc.queryForMap("SELECT parent_id, scope_type, scope_ref_id, "
                                + "organization_id, team_id, user_id FROM shared_folders WHERE id = ?", id);
                        assertThat(((Number) row.get("parent_id")).longValue()).as(label).isEqualTo(parent);
                        assertThat(row.get("scope_type")).as(label).isEqualTo(t.scopeType());
                        assertThat(((Number) row.get("scope_ref_id")).longValue()).as(label).isEqualTo(t.scopeRefId());
                        assertThat(((Number) row.get("organization_id")).longValue()).as(label)
                                .isEqualTo(f.organizerOrgId);
                        assertThat(row.get("team_id")).as(label).isNull();
                        assertThat(row.get("user_id")).as(label).isNull();
                        assertThat(count("SELECT COUNT(*) FROM shared_folders")).as(label).isEqualTo(total + 1);
                    }
                }
            }
        }

        // ── AC-2・AC-6・AC-7 他スコープの親（red） ─────────────────────

        @Test
        @DisplayName("AC-2・AC-6・AC-7 P5・P6: 主催ADMIN・参加チーム代表/副代表が他スコープの親（K3〜K10・K13）を指定すると、"
                + "不在の親（K12）と status・code・message・本文全体が同一の 404 FILE_SHARING_001。名前照会 0・INSERT 0・"
                + "親の SELECT 1 で、どの親でも SQL の本数が同じ。DB・野球部の一覧の応答は不変（red）")
        void ac2_ac6_ac7_他スコープの親は不在と同一で照会も保存もしない() throws Exception {
            Map<String, Object> before = snapshot();
            long totalBefore = count("SELECT COUNT(*) FROM shared_folders");
            List<Long> watched = new ArrayList<>(List.of(k3, k5, k6, k7, k8a, k8b, k9, k11T, k11D, k13T, k13D));
            watched.addAll(k10.values());
            Map<Long, Integer> childrenBefore = childCounts(watched);
            String baseballRootBefore = baseballApi("/api/v1/teams/" + baseballTeamId + "/folders");
            String baseballChildrenBefore = baseballApi("/api/v1/teams/" + baseballTeamId + "/folders/" + k8b + "/children");

            SoftAssertions soft = new SoftAssertions();
            for (Long actor : List.of(f.orgAdminId, f.pAdminId, f.pDeputyId)) {
                for (Target t : targets()) {
                    String name = n2317("AC-2 " + t.label() + " " + actor);
                    Captured1829 absent = absentParent(t, name, actor);
                    for (Map.Entry<String, Long> k : foreignParents(t, actor).entrySet()) {
                        Captured1829 c = captured1829(createRaw(t.url(), t.scopeType(), name, k.getValue()), actor);
                        String label = t.label() + " " + k.getKey() + " actor=" + actor + " existing=" + body(c.result())
                                + " absent=" + body(absent.result());
                        assertSameAsAbsentParent(soft, c, absent, label);
                    }
                }
            }
            // AC-6 DB 不変
            soft.assertThat(snapshot()).as("AC-6 大会スコープの写像").isEqualTo(before);
            soft.assertThat(count("SELECT COUNT(*) FROM shared_folders")).as("AC-6 総件数").isEqualTo(totalBefore);
            soft.assertThat(childCounts(watched)).as("AC-6 親 K3〜K11・K13 の子の件数").isEqualTo(childrenBefore);
            soft.assertThat(baseballApi("/api/v1/teams/" + baseballTeamId + "/folders"))
                    .as("AC-6 野球部のルート一覧の応答").isEqualTo(baseballRootBefore);
            soft.assertThat(baseballApi("/api/v1/teams/" + baseballTeamId + "/folders/" + k8b + "/children"))
                    .as("AC-6 野球部 K8b の子一覧の応答").isEqualTo(baseballChildrenBefore);

            // AC-7 補強: 正当な親のときは親の SELECT が 1 本（主催 ADMIN・P5・K1）。DB 不変の確認の後に行う。
            Captured1829 valid = captured1829(createRaw(p5, "TOURNAMENT", n2317("AC-7 正当"), k1T), f.orgAdminId);
            soft.assertThat(valid.result().getResponse().getStatus()).as("AC-7 正当な親 " + body(valid.result()))
                    .isEqualTo(201);
            if (valid.result().getResponse().getStatus() == 201) {
                owned2317.add(json(valid.result()).path("data").path("id").asLong());
            }
            soft.assertThat(idLookups2317(valid.sqls())).as("AC-7 正当な親のとき親の SELECT は 1 本 " + valid.sqls())
                    .hasSize(1);
            System.out.println("[2317 AC-7 基準] 主催ADMIN P5 正当な親の作成の SQL 総本数=" + valid.sqls().size());
            soft.assertAll();
        }

        // ── AC-3 論理削除済みの親（red） ──────────────────────────────

        @Test
        @DisplayName("AC-3 P5・P6: 同じ大会（ディビジョン）の論理削除済みの親（K11）は不在の親と同一の 404 FILE_SHARING_001（red）")
        void ac3_論理削除済みの親は不在と同一() throws Exception {
            Map<String, Object> before = snapshot();
            SoftAssertions soft = new SoftAssertions();
            for (Long actor : List.of(f.orgAdminId, f.pAdminId, f.pDeputyId)) {
                for (Target t : targets()) {
                    String name = n2317("AC-3 " + t.label() + " " + actor);
                    Captured1829 absent = absentParent(t, name, actor);
                    Captured1829 c = captured1829(createRaw(t.url(), t.scopeType(), name, t.k11()), actor);
                    assertSameAsAbsentParent(soft, c, absent, t.label() + " K11 actor=" + actor + " existing="
                            + body(c.result()) + " absent=" + body(absent.result()));
                }
            }
            soft.assertThat(snapshot()).as("DB 不変").isEqualTo(before);
            soft.assertAll();
        }

        // ── AC-4 子の名前のオラクル（red） ────────────────────────────

        @Test
        @DisplayName("AC-4 P5・P6: 野球部 K8b の下に同名の子が「ある」名前と「ない」名前で、同一の 404 FILE_SHARING_001（red）")
        void ac4_他スコープの親の子の名前は漏れない() throws Exception {
            Map<String, Object> before = snapshot();
            SoftAssertions soft = new SoftAssertions();
            for (Long actor : List.of(f.orgAdminId, f.pAdminId)) {
                for (Target t : targets()) {
                    Captured1829 taken = captured1829(createRaw(t.url(), t.scopeType(), k8bChildName, k8b), actor);
                    Captured1829 free = captured1829(createRaw(t.url(), t.scopeType(),
                            n2317("AC-4 子なし " + t.label() + " " + actor), k8b), actor);
                    String label = t.label() + " actor=" + actor + " 子あり=" + body(taken.result()) + " 子なし="
                            + body(free.result());
                    for (Captured1829 c : List.of(taken, free)) {
                        soft.assertThat(c.result().getResponse().getStatus()).as(label).isEqualTo(404);
                        soft.assertThat(json(c.result()).path("error").path("code").asText()).as(label)
                                .isEqualTo("FILE_SHARING_001");
                    }
                    soft.assertThat(json(taken.result())).as("本文全体が同一 " + label).isEqualTo(json(free.result()));
                }
            }
            soft.assertThat(snapshot()).as("DB 不変").isEqualTo(before);
            soft.assertAll();
        }

        // ── AC-5 不在の親 ID（red） ──────────────────────────────────

        @Test
        @DisplayName("AC-5 P5・P6: 不在の親 ID（K12）は 404 FILE_SHARING_001 で、500 にならない（red）")
        void ac5_不在の親IDは404で500にならない() throws Exception {
            Map<String, Object> before = snapshot();
            long totalBefore = count("SELECT COUNT(*) FROM shared_folders");
            SoftAssertions soft = new SoftAssertions();
            for (Long actor : List.of(f.orgAdminId, f.pAdminId, f.pDeputyId)) {
                for (Target t : targets()) {
                    MvcResult r = http(createRaw(t.url(), t.scopeType(), n2317("AC-5 " + t.label() + " " + actor), k12),
                            actor);
                    String label = t.label() + " actor=" + actor + " status=" + r.getResponse().getStatus() + " "
                            + body(r);
                    System.out.println("[2317 AC-5 実測] " + label);
                    soft.assertThat(r.getResponse().getStatus()).as(label).isEqualTo(404);
                    soft.assertThat(json(r).path("error").path("code").asText()).as(label).isEqualTo("FILE_SHARING_001");
                }
            }
            soft.assertThat(snapshot()).as("DB 不変").isEqualTo(before);
            soft.assertThat(count("SELECT COUNT(*) FROM shared_folders")).as("総件数").isEqualTo(totalBefore);
            soft.assertAll();
        }

        // ── AC-8 認可が親の検証より先（green 固定） ───────────────────

        @Test
        @DisplayName("AC-8 P5・P6: 投稿できない人（参加チーム一般・主催組織 DEPUTY_ADMIN・閲覧権なし・SYSTEM_ADMIN・公開大会の部外者）と"
                + "帰属不一致のパスは、親が K1・K8b・K11・K12 のどれでも同一の応答。親の SELECT・名前照会・INSERT 0、DB 不変")
        void ac8_認可が親の検証より先() throws Exception {
            // M-1: D2 には BULLETIN が無いので、公開時の P6 を確かめるため公開 BULLETIN を試験内で作る。
            UUID d2Bulletin = UUID.randomUUID();
            jdbc.update("INSERT INTO tournament_contact_space (id, scope_type, scope_id, space_kind, ref_id, is_public, "
                    + "created_at, updated_at, deleted_at) VALUES (UNHEX(REPLACE(?, '-', '')), 'TOURNAMENT_DIVISION', ?, "
                    + "'BULLETIN', 0, TRUE, NOW(), NOW(), NULL)", d2Bulletin.toString(), f.d2);
            ownedSpaces2317.add(d2Bulletin);
            Map<String, Object> before = snapshot();
            long totalBefore = count("SELECT COUNT(*) FROM shared_folders");

            String t2 = "/api/v1/tournaments/" + f.t2 + "/folders";
            String d2 = "/api/v1/tournaments/" + f.t2 + "/divisions/" + f.d2 + "/folders";
            String mismatch = "/api/v1/tournaments/" + f.t5 + "/divisions/" + f.d1 + "/folders";
            record Case(String label, Long actor, String url, String scopeType, List<Long> parents, int status,
                        String code) { }
            List<Long> tParents = List.of(k1T, k8b, k11T, k12);
            List<Long> dParents = List.of(k1D, k8b, k11D, k12);
            List<Case> cases = new ArrayList<>();
            cases.add(new Case("参加チーム一般 T1", f.pMemberId, p5, "TOURNAMENT", tParents, 403, "TOUR_031"));
            cases.add(new Case("参加チーム一般 D1", f.pMemberId, p6, "TOURNAMENT_DIVISION", dParents, 403, "TOUR_031"));
            cases.add(new Case("主催 DEPUTY_ADMIN 非公開 T1", orgDeputyId, p5, "TOURNAMENT", tParents, 404, "TOUR_029"));
            cases.add(new Case("主催 DEPUTY_ADMIN 非公開 D1", orgDeputyId, p6, "TOURNAMENT_DIVISION", dParents, 404,
                    "TOUR_029"));
            cases.add(new Case("主催 DEPUTY_ADMIN 公開 T2", orgDeputyId, t2, "TOURNAMENT", tParents, 403, "TOUR_031"));
            cases.add(new Case("主催 DEPUTY_ADMIN 公開 D2", orgDeputyId, d2, "TOURNAMENT_DIVISION", dParents, 403,
                    "TOUR_031"));
            cases.add(new Case("部外者 公開 T2", f.outsiderId, t2, "TOURNAMENT", tParents, 403, "TOUR_031"));
            cases.add(new Case("部外者 公開 D2", f.outsiderId, d2, "TOURNAMENT_DIVISION", dParents, 403, "TOUR_031"));
            List<Long> hidden = new ArrayList<>(f.nonViewers());
            hidden.add(f.sysAdminId);
            for (Long actor : hidden) {
                cases.add(new Case("閲覧権なし T1", actor, p5, "TOURNAMENT", tParents, 404, "TOUR_029"));
                cases.add(new Case("閲覧権なし D1", actor, p6, "TOURNAMENT_DIVISION", dParents, 404, "TOUR_029"));
            }
            cases.add(new Case("帰属不一致 T5/D1 主催ADMIN", f.orgAdminId, mismatch, "TOURNAMENT_DIVISION", dParents, 404,
                    "TOUR_029"));

            for (Case c : cases) {
                String name = n2317("AC-8 " + c.label() + " " + c.actor());
                JsonNode first = null;
                for (Long parent : c.parents()) {
                    Captured1829 r = captured1829(createRaw(c.url(), c.scopeType(), name, parent), c.actor());
                    String label = c.label() + " actor=" + c.actor() + " parent=" + parent + " " + body(r.result());
                    assertThat(r.result().getResponse().getStatus()).as(label).isEqualTo(c.status());
                    assertThat(json(r.result()).path("error").path("code").asText()).as(label).isEqualTo(c.code());
                    assertThat(idLookups2317(r.sqls())).as(label + " 親の SELECT").isEmpty();
                    assertThat(nameLookups1829(r.sqls())).as(label + " 名前の照会").isEmpty();
                    assertThat(inserts1829(r.sqls())).as(label + " 保存").isEmpty();
                    if (first == null) {
                        first = json(r.result());
                    } else {
                        assertThat(json(r.result())).as(label + " 親によらず本文が同一").isEqualTo(first);
                    }
                }
            }
            assertThat(snapshot()).isEqualTo(before);
            assertThat(count("SELECT COUNT(*) FROM shared_folders")).isEqualTo(totalBefore);
        }

        // ── AC-9 未認証（green 固定） ─────────────────────────────────

        @Test
        @DisplayName("AC-9 P5・P6: 未認証は親が K1・K8b・K11・K12 のどれでも同一の 401")
        void ac9_未認証は親によらず同一の401() throws Exception {
            for (Target t : targets()) {
                String name = n2317("AC-9 " + t.label());
                MvcResult absent = http(createRaw(t.url(), t.scopeType(), name, k12), null);
                for (Long parent : List.of(t.k1(), k8b, t.k11())) {
                    assertSameUnauthenticated(createRaw(t.url(), t.scopeType(), name, parent),
                            createRaw(t.url(), t.scopeType(), name, k12));
                    MvcResult r = http(createRaw(t.url(), t.scopeType(), name, parent), null);
                    assertThat(body(r)).as(t.label() + " parent=" + parent + " 本文が同一").isEqualTo(body(absent));
                }
            }
        }

        // ── AC-10 接ぎ木の実害なし（red） ─────────────────────────────

        @Test
        @DisplayName("AC-10: 野球部 K8b を親にした作成が拒まれた後、野球部の部長の子一覧・フォルダ詳細に大会フォルダが出ず、"
                + "部長が K8b をカスケード削除しても大会側の行は変わらない（red）")
        void ac10_接ぎ木の実害なし() throws Exception {
            SoftAssertions soft = new SoftAssertions();
            String name = n2317("AC-10 接ぎ木");
            MvcResult created = http(createRaw(p5, "TOURNAMENT", name, k8b), f.pAdminId);
            soft.assertThat(created.getResponse().getStatus()).as("接ぎ木の作成 " + body(created)).isEqualTo(404);
            soft.assertThat(json(created).path("error").path("code").asText()).isEqualTo("FILE_SHARING_001");

            MvcResult children = http(get("/api/v1/teams/{t}/folders/{f}/children", baseballTeamId, k8b), baseballAdminId);
            soft.assertThat(children.getResponse().getStatus()).as(body(children)).isEqualTo(200);
            soft.assertThat(body(children)).as("野球部の子一覧に大会フォルダが無い").doesNotContain(name);
            for (JsonNode c : json(children).path("data")) {
                soft.assertThat(c.path("scopeType").asText()).as("子一覧はチームのフォルダだけ " + c).isEqualTo("TEAM");
            }
            MvcResult detail = http(get("/api/v1/files/folders/{f}", k8b), baseballAdminId);
            soft.assertThat(detail.getResponse().getStatus()).as(body(detail)).isEqualTo(200);
            soft.assertThat(body(detail)).as("フォルダ詳細の subfolders に大会フォルダが無い").doesNotContain(name);

            // 削除対象（野球部の K8b とその子）と比較対象（大会スコープの生きた行）の ID を記録する。
            List<Long> deleteTargets = List.of(k8b, k8bChild);
            List<Long> tournamentLiveBefore = jdbc.queryForList("SELECT id FROM shared_folders WHERE deleted_at IS NULL AND "
                    + scopeCondition() + " ORDER BY id", Long.class);
            Map<String, Object> before = snapshot();
            MvcResult deleted = http(delete("/api/v1/files/folders/{f}", k8b), baseballAdminId);
            soft.assertThat(deleted.getResponse().getStatus()).as("野球部の部長のカスケード削除 " + body(deleted))
                    .isEqualTo(204);
            soft.assertThat(count("SELECT COUNT(*) FROM shared_folders WHERE deleted_at IS NOT NULL AND id IN ("
                    + idList(deleteTargets) + ")")).as("削除対象 " + deleteTargets + " は論理削除された").isEqualTo(2);
            soft.assertThat(jdbc.queryForList("SELECT id FROM shared_folders WHERE deleted_at IS NULL AND "
                    + scopeCondition() + " ORDER BY id", Long.class)).as("比較対象（大会スコープの生きた行）が不変")
                    .isEqualTo(tournamentLiveBefore);
            soft.assertThat(snapshot()).as("大会スコープの写像が不変").isEqualTo(before);
            soft.assertAll();
        }

        // ── AC-11 配下の重複（回帰・green 固定） ───────────────────────

        @Test
        @DisplayName("AC-11 P5・P6: 正当な親の下の同名は 409 FILE_SHARING_013 で途中終了し、INSERT 0・DB 不変"
                + "（同じ親の 409／別の親の 201 そのものは RootNameScope1829#ac8a で固定）")
        void ac11_配下の重複は409でDB不変() throws Exception {
            String child = n2317("AC-11 既存の子");
            scoped(FileScopeType.TOURNAMENT, f.t1, k1T, "AC-11 既存の子");
            scoped(FileScopeType.TOURNAMENT_DIVISION, f.d1, k1D, "AC-11 既存の子");
            Map<String, Object> before = snapshot();
            long totalBefore = count("SELECT COUNT(*) FROM shared_folders");
            for (Target t : targets()) {
                Captured1829 c = captured1829(createRaw(t.url(), t.scopeType(), child, t.k1()), f.orgAdminId);
                String label = t.label() + " " + body(c.result());
                assertThat(c.result().getResponse().getStatus()).as(label).isEqualTo(409);
                assertThat(json(c.result()).path("error").path("code").asText()).as(label).isEqualTo("FILE_SHARING_013");
                assertThat(inserts1829(c.sqls())).as(label + " 保存").isEmpty();
            }
            assertThat(snapshot()).isEqualTo(before);
            assertThat(count("SELECT COUNT(*) FROM shared_folders")).isEqualTo(totalBefore);
        }

        // ── AC-12 ルート作成（回帰・green 固定） ───────────────────────

        @Test
        @DisplayName("AC-12 P5・P6: parentId キーなし・JSON の null 明示とも 201 でルートにでき、親の SELECT は 0 本")
        void ac12_ルート作成は親を引かない() throws Exception {
            for (Target t : targets()) {
                String keyless = n2317("AC-12 キーなし " + t.label());
                String explicitNull = n2317("AC-12 null明示 " + t.label());
                Captured1829 a = captured1829(createRaw(t.url(), t.scopeType(), keyless, null), f.orgAdminId);
                String nullBody = "{\"name\":" + mapper.writeValueAsString(explicitNull) + ",\"scopeType\":\""
                        + t.scopeType() + "\",\"parentId\":null}";
                Captured1829 b = captured1829(post(t.url()).contentType(MediaType.APPLICATION_JSON).content(nullBody),
                        f.orgAdminId);
                for (Captured1829 c : List.of(a, b)) {
                    String label = t.label() + " " + body(c.result());
                    assertThat(c.result().getResponse().getStatus()).as(label).isEqualTo(201);
                    long id = json(c.result()).path("data").path("id").asLong();
                    owned2317.add(id);
                    assertThat(json(c.result()).path("data").path("parentId").isNull()
                            || json(c.result()).path("data").path("parentId").isMissingNode()).as(label).isTrue();
                    assertThat(jdbc.queryForObject("SELECT parent_id FROM shared_folders WHERE id = ?", Long.class, id))
                            .as(label).isNull();
                    assertThat(idLookups2317(c.sqls())).as(label + " 親の SELECT " + c.sqls()).isEmpty();
                }
                System.out.println("[2317 AC-12 基準] " + t.label() + " 主催ADMIN ルート作成の SQL 総本数: キーなし="
                        + a.sqls().size() + " null明示=" + b.sqls().size());
            }
        }

        // ── AC-13 移動（回帰・green 固定） ─────────────────────────────

        @Test
        @DisplayName("AC-13: 大会フォルダの PATCH 移動は、他スコープ・論理削除済み・不在の親なら不在と同一の 404 FILE_SHARING_001 で"
                + "元の parentId のまま、同じ大会（ディビジョン）内の移動は 200 で保存済み parentId が移動先と一致")
        void ac13_移動の親の検証は不変() throws Exception {
            for (Target t : targets()) {
                Long moving = scoped(FileScopeType.valueOf(t.scopeType()), t.scopeRefId(), t.k1(),
                        "AC-13 移動対象 " + t.label());
                String url = "/api/v1/teams/" + f.participantTeamId + "/folders/{id}";
                for (Long parent : List.of(k8b, k5, k3, t.k11(), t.foreignTournamentSide())) {
                    assertSameAsMissing(json(patch(url, moving), Map.of("parentId", parent)),
                            json(patch(url, moving), Map.of("parentId", k12)), f.orgAdminId, "FILE_SHARING_001",
                            t.label() + " 移動先=" + parent);
                    assertThat(jdbc.queryForObject("SELECT parent_id FROM shared_folders WHERE id = ?", Long.class,
                            moving)).as(t.label() + " 拒否後も元の parentId").isEqualTo(t.k1());
                }
                MvcResult ok = http(json(patch(url, moving), Map.of("parentId", t.k2())), f.orgAdminId);
                assertThat(ok.getResponse().getStatus()).as(t.label() + " " + body(ok)).isEqualTo(200);
                assertThat(jdbc.queryForObject("SELECT parent_id FROM shared_folders WHERE id = ?", Long.class, moving))
                        .as(t.label() + " 保存済み parentId が移動先と一致").isEqualTo(t.k2());
            }
        }

        // ── AC-17 不変条件 ───────────────────────────────────────────

        /**
         * AC-17: fixture・本 Nested が作った行（大会スコープ・所有 ID・fixture の利用者が作った行）のうち、生きている子で
         * 親とスコープが食い違うもの（軍議書 §5-6 の照会を所有範囲に限定し、親の行が無い孤児も数える）が 0 件。
         * 各テストの後・削除前に呼ぶ。
         */
        private void ac17_親子のスコープが食い違う生きた行が無い() {
            List<Map<String, Object>> rows = jdbc.queryForList("SELECT c.id, c.scope_type, c.scope_ref_id, p.id AS parent, "
                    + "p.scope_type AS p_scope_type, p.scope_ref_id AS p_scope_ref_id, p.team_id, p.organization_id, "
                    + "p.user_id, p.deleted_at FROM shared_folders c LEFT JOIN shared_folders p ON p.id = c.parent_id "
                    + "WHERE c.deleted_at IS NULL AND c.parent_id IS NOT NULL AND (p.id IS NULL OR p.scope_type <> c.scope_type OR NOT (p.scope_ref_id <=> c.scope_ref_id) "
                    + "OR NOT (p.team_id <=> c.team_id) OR NOT (p.user_id <=> c.user_id) OR p.deleted_at IS NOT NULL) "
                    + "AND (c.id IN (" + idList(owned2317) + ") OR c.created_by IN (" + idList(allUsers2317()) + ") "
                    + "OR c.id IN (SELECT id FROM (SELECT id FROM shared_folders WHERE " + scopeCondition() + ") z))");
            assertThat(rows).as("AC-17 親子のスコープが食い違う生きた行（所有範囲）").isEmpty();
        }

        // ── ヘルパー（2317） ──────────────────────────────────────────

        /** 作成先（P5 = T1、P6 = D1）ごとの、同じスコープの親（K1・K2・K11）と反対側の親（K4）。 */
        private record Target(String label, String url, String scopeType, Long scopeRefId, Long k1, Long k2, Long k11,
                              Long foreignTournamentSide, Long k13) { }

        private List<Target> targets() {
            return List.of(
                    new Target("P5 T1", p5, "TOURNAMENT", f.t1, k1T, k2T, k11T, k1D, k13T),
                    new Target("P6 D1", p6, "TOURNAMENT_DIVISION", f.d1, k1D, k2D, k11D, k1T, k13D));
        }

        /** 他スコープの親（K3〜K10・K13）。K10a は投稿者本人の個人フォルダ、K10b は他人（部外者）の個人フォルダ。 */
        private Map<String, Long> foreignParents(Target t, Long actor) {
            Map<String, Long> m = new LinkedHashMap<>();
            m.put("K3 同じ大会の別ディビジョン", k3);
            m.put("K4 大会⇔ディビジョンをまたぐ", t.foreignTournamentSide());
            m.put("K5 同じ主催の別大会", k5);
            m.put("K6 他組織の大会", k6);
            m.put("K7 主催組織", k7);
            m.put("K8a 投稿者自身のチーム", k8a);
            m.put("K8b 非公開の野球部", k8b);
            m.put("K9 他組織", k9);
            m.put("K10a 本人の個人", k10.get(actor));
            m.put("K10b 他人の個人", k10.get(f.outsiderId));
            m.put("K13 数値一致で種別違い", t.k13());
            return m;
        }

        /**
         * 不在の親（K12）への作成を計測する。人物・経路ごとの最初の 1 回は認証まわりの照会が多く本数が揺れるため、
         * 計測の前に同じ要求を 1 回だけ計測の外で送る（AC-7 の「SQL の本数が同じ」の比較元を揃える）。
         */
        private Captured1829 absentParent(Target t, String name, Long actor) throws Exception {
            http(createRaw(t.url(), t.scopeType(), name + " 予備", k12), actor);
            return captured1829(createRaw(t.url(), t.scopeType(), name, k12), actor);
        }

        /** AC-2・AC-3・AC-7: 不在の親と同一の 404 001、名前照会 0・INSERT 0・親の SELECT 1・SQL の本数が同じ。 */
        private void assertSameAsAbsentParent(SoftAssertions soft, Captured1829 existing, Captured1829 absent,
                                              String label) throws Exception {
            MvcResult e = existing.result();
            MvcResult m = absent.result();
            soft.assertThat(m.getResponse().getStatus()).as("不在側の絶対値 " + label).isEqualTo(404);
            soft.assertThat(json(m).path("error").path("code").asText()).as("不在側の絶対値 " + label)
                    .isEqualTo("FILE_SHARING_001");
            soft.assertThat(e.getResponse().getStatus()).as("status 404 " + label).isEqualTo(404);
            soft.assertThat(json(e).path("error").path("code").asText()).as("error.code " + label)
                    .isEqualTo("FILE_SHARING_001");
            soft.assertThat(json(e).path("error").path("message").asText()).as("error.message が不在と一致 " + label)
                    .isEqualTo(json(m).path("error").path("message").asText());
            soft.assertThat(json(e)).as("本文全体が不在と一致 " + label).isEqualTo(json(m));
            soft.assertThat(nameLookups1829(existing.sqls())).as("AC-7 名前の照会 0 " + label).isEmpty();
            soft.assertThat(inserts1829(existing.sqls())).as("AC-7 INSERT 0 " + label).isEmpty();
            soft.assertThat(idLookups2317(existing.sqls())).as("AC-7 親の SELECT 1 " + label).hasSize(1);
            soft.assertThat(existing.sqls()).as("AC-7 SQL の本数が不在の親と同じ " + label).hasSameSizeAs(absent.sqls());
        }

        private Map<Long, Integer> childCounts(List<Long> parents) {
            Map<Long, Integer> m = new LinkedHashMap<>();
            for (Long p : parents) {
                m.put(p, count("SELECT COUNT(*) FROM shared_folders WHERE parent_id = " + p));
            }
            return m;
        }

        private String baseballApi(String url) throws Exception {
            MvcResult r = http(get(url), baseballAdminId);
            assertThat(r.getResponse().getStatus()).as(url + " " + body(r)).isEqualTo(200);
            return body(r);
        }

        private List<Long> allUsers2317() {
            List<Long> all = new ArrayList<>(f.userIds());
            all.addAll(ownedUsers2317);
            return all;
        }

        private String n2317(String label) {
            return "2317 " + label + " " + suffix;
        }

        /** 大会系の行（主催組織 ID を持つ）を作り、所有 ID に加える。 */
        private Long scoped(FileScopeType type, Long scopeRefId, Long parentId, String label) {
            return own(SharedFolderEntity.builder().scopeType(type).organizationId(f.organizerOrgId)
                    .scopeRefId(scopeRefId).parentId(parentId).name(n2317(label)).createdBy(f.orgAdminId).build());
        }

        private Long own(SharedFolderEntity entity) {
            Long id = folderRepository.save(entity).getId();
            owned2317.add(id);
            return id;
        }
    }

    // ========================================================================
    // CMP-261217-0206 AC-44d: 大会・ディビジョンのフォルダの容量は主催 ORGANIZATION の契約だけに計上される
    // ========================================================================

    @Test
    @DisplayName("CMP-261217-0206 AC-44d: 参加チーム代表が大会／ディビジョンのフォルダにファイルを作ると、主催組織の契約だけに計上され、チーム・個人の契約は変わらない")
    void ac44d_大会フォルダの容量は主催組織の契約だけに計上() throws Exception {
        List<Long> plans = new ArrayList<>();
        List<Long> subs = new ArrayList<>();
        try {
            Long orgSub = quotaSubscription("ORGANIZATION", f.organizerOrgId, 0L, plans, subs);
            Long teamSub = quotaSubscription("TEAM", f.participantTeamId, 0L, plans, subs);
            Long personalSub = quotaSubscription("PERSONAL", f.pAdminId, 0L, plans, subs);

            String tKey = tournamentPending(f.pAdminId, StorageAclScope.tournament(f.t1), folderT1);
            MvcResult t = http(createFileRequest(folderT1, tKey, 70L), f.pAdminId);
            assertThat(t.getResponse().getStatus()).as(body(t)).isEqualTo(201);

            String dKey = tournamentPending(f.pAdminId, StorageAclScope.tournamentDivision(f.d1), folderD1);
            MvcResult d = http(createFileRequest(folderD1, dKey, 30L), f.pAdminId);
            assertThat(d.getResponse().getStatus()).as(body(d)).isEqualTo(201);

            assertThat(usedBytes(orgSub)).as("主催組織の契約").isEqualTo(100L);
            assertThat(usedBytes(teamSub)).as("参加チームの契約").isZero();
            assertThat(usedBytes(personalSub)).as("参加チーム代表の個人契約").isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM storage_subscriptions WHERE (scope_type = 'ORGANIZATION' "
                    + "AND scope_id = ?) OR (scope_type = 'TEAM' AND scope_id = ?) OR (scope_type = 'PERSONAL' AND scope_id = ?)",
                    Integer.class, f.organizerOrgId, f.participantTeamId, f.pAdminId))
                    .as("契約の自動作成が起きていない").isEqualTo(3);
        } finally {
            String subIds = idList(subs);
            jdbc.update("DELETE FROM storage_usage_logs WHERE subscription_id IN (" + subIds + ")");
            jdbc.update("DELETE FROM storage_subscriptions WHERE id IN (" + subIds + ")");
            jdbc.update("DELETE FROM storage_plans WHERE id IN (" + idList(plans) + ")");
        }
    }

    // ========================================================================
    // HTTP・seed
    // ========================================================================

    private Long quotaSubscription(String scopeType, Long scopeId, long used, List<Long> plans, List<Long> subs) {
        Long planId = insertReturningId("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, "
                + "price_monthly, price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('0206 AC-44d', '"
                + scopeType + "', 1000000, NULL, 0, NULL, FALSE, 99, NOW(), NOW())");
        plans.add(planId);
        Long id = insertReturningId("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, "
                + "file_count, created_at, updated_at) VALUES ('" + scopeType + "', " + scopeId + ", " + planId + ", "
                + used + ", 0, NOW(), NOW())");
        subs.add(id);
        return id;
    }

    private Long insertReturningId(String sql) {
        org.springframework.jdbc.support.KeyHolder holder = new org.springframework.jdbc.support.GeneratedKeyHolder();
        jdbc.update(c -> c.prepareStatement(sql, java.sql.Statement.RETURN_GENERATED_KEYS), holder);
        return holder.getKey().longValue();
    }

    private long usedBytes(Long subscriptionId) {
        Long used = jdbc.queryForObject("SELECT used_bytes FROM storage_subscriptions WHERE id = ?", Long.class,
                subscriptionId);
        return used == null ? 0L : used;
    }

    private String tournamentPending(Long ownerId, StorageAclScope scope, Long folderId) {
        String key = "files/TOURNAMENT/0206/" + UUID.randomUUID() + ".txt";
        new TransactionTemplate(txManager).executeWithoutResult(s -> storageAclService.registerPending(key, ownerId,
                scope, "text/plain", Duration.ofMinutes(15),
                new StorageAclContentReference("SHARED_FOLDER", folderId.toString())));
        return key;
    }

    private MockHttpServletRequestBuilder createFileRequest(Long folderId, String key, long size) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("folderId", folderId);
        body.put("name", "0206 大会資料 " + UUID.randomUUID() + ".txt");
        body.put("fileKey", key);
        body.put("fileSize", size);
        body.put("contentType", "text/plain");
        return post("/api/v1/files").contentType(MediaType.APPLICATION_JSON).content(mapper.writeValueAsString(body));
    }

    private MvcResult http(MockHttpServletRequestBuilder request, Long actor) throws Exception {
        if (actor != null) {
            request.header("Authorization", "Bearer " + tokens.issueAccessToken(actor, List.of("MEMBER")));
        }
        return mvc.perform(request).andReturn();
    }

    private JsonNode json(MvcResult result) throws Exception {
        String s = body(result);
        return s.isBlank() ? mapper.createObjectNode() : mapper.readTree(s);
    }

    private String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String folderName(String label) {
        return "CMP0726 seed " + label + " " + suffix;
    }

    private Long folder(FileScopeType scopeType, Long scopeRefId, String label) {
        return folderRepository.save(SharedFolderEntity.builder()
                .scopeType(scopeType).organizationId(f.organizerOrgId).scopeRefId(scopeRefId)
                .name(folderName(label)).createdBy(f.orgAdminId).build()).getId();
    }

    private Long file(Long folderId, String name) {
        String fileKey = "files/TOURNAMENT/0/cmp0726-" + UUID.randomUUID() + "-" + name;
        Long id = fileRepository.save(SharedFileEntity.builder()
                .folderId(folderId).name("cmp0726-" + name).fileKey(fileKey)
                .fileSize(1024L).contentType("application/pdf").createdBy(f.orgAdminId).build()).getId();
        versionRepository.save(SharedFileVersionEntity.builder()
                .fileId(id).versionNumber(1).fileKey(fileKey)
                .fileSize(1024L).contentType("application/pdf").uploadedBy(f.orgAdminId).build());
        return id;
    }
}
