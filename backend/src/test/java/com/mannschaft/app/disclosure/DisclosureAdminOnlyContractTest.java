package com.mannschaft.app.disclosure;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.storage.acl.StorageAclContentReference;
import com.mannschaft.app.common.storage.acl.StorageAclScope;
import com.mannschaft.app.common.storage.acl.StorageAclService;
import com.mannschaft.app.disclosure.controller.AbstractDisclosureIntegrationTest;
import com.mannschaft.app.disclosure.entity.DisclosureExportEntity;
import com.mannschaft.app.disclosure.entity.DisclosureFormDraftEntity;
import com.mannschaft.app.disclosure.entity.DisclosureFormTemplateEntity;
import com.mannschaft.app.filesharing.FileScopeType;
import com.mannschaft.app.filesharing.FileVisibilityRole;
import com.mannschaft.app.filesharing.entity.SharedFileEntity;
import com.mannschaft.app.filesharing.entity.SharedFolderEntity;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.support.test.MembershipTestHelper;
import com.mannschaft.app.support.test.TeamOrgFixtureHelper;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;

/**
 * CMP-261226-1810: 重要事項説明書（F09.14）の読み取りと出力ファイルの開示範囲の契約テスト。
 *
 * <p>守るバグ: ①下書き・出力履歴・様式の一覧と詳細が、在籍しているだけの人（サポーターを含む）に読めた。
 * ②書き込み系は対象の検索・入力の検証が権限の確認より先で、権限の無い人が番号の有無を見分けられた。
 * ③出力ファイルが共有フォルダに最低可視ロールなしで置かれ、会員・サポーターに見えた。
 * ④MANAGE_FILES を持つ会員が、見られないファイルの可視ロールを引き下げて読めた。</p>
 *
 * <p>横断検索での見え方は、FULLTEXT がコミット済みの行しか拾わないため
 * {@code GlobalSearchDisclosureExportVisibilityIT} で確かめる。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@DisplayName("CMP-261226-1810 重要事項説明書の開示範囲の契約テスト")
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
class DisclosureAdminOnlyContractTest extends AbstractDisclosureIntegrationTest {

    /** 操作者の区分。 */
    private enum Viewer {
        ADMIN, DEPUTY_ADMIN,
        MEMBER,
        /** MANAGE_FILES を権限グループで受けている会員 */
        MANAGE_FILES_MEMBER,
        SUPPORTER, GUEST, OUTSIDER, OTHER_ORG_ADMIN,
        /** 在籍を失い、ADMIN のロールだけが残った人 */
        ROLE_ONLY_ADMIN,
        SYSTEM_ADMIN
    }

    private static final Set<Viewer> ADMINS = EnumSet.of(Viewer.ADMIN, Viewer.DEPUTY_ADMIN);
    /** 書き込み系で拒否される人（ロールだけ残った管理者は従来どおり通るので含めない）。 */
    private static final Set<Viewer> CANNOT_WRITE = EnumSet.complementOf(
            EnumSet.of(Viewer.ADMIN, Viewer.DEPUTY_ADMIN, Viewer.ROLE_ONLY_ADMIN));

    /** 番号を取る操作。 */
    private enum Target { DRAFT, EXPORT, TEMPLATE }

    private static final String FORBIDDEN = "403 COMMON_002";
    private static final String NO_FILE_PERMISSION = "400 FILE_SHARING_015";
    private static final String FILE_NOT_FOUND = "404 FILE_SHARING_002";
    /** 不在の番号への応答（{@link #errorOf} の形）。別組織の番号にも、コード・文言まで同じものを返す。 */
    private static final String NOT_FOUND = "404 DISCLOSURE_001 対象の重要事項説明書リソースが見つかりません";
    private static final long ABSENT_ID = 999_999_999L;
    private static final long USER_BASE = 923_181_000L;

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private StorageAclService storageAclService;
    @PersistenceContext private EntityManager em;

    private final Map<Viewer, Long> users = new EnumMap<>(Viewer.class);
    /** 自組織・別組織それぞれの番号。 */
    private final Map<Target, Long> own = new EnumMap<>(Target.class);
    private final Map<Target, Long> foreign = new EnumMap<>(Target.class);
    private Long orgId;
    private Long systemTemplateId;
    private String customTemplateCode;
    private String base;

    @BeforeEach
    void seed() {
        orgId = insertOrg();
        Long otherOrgId = insertOrg();
        base = "/api/v1/organizations/" + orgId;
        for (Viewer viewer : Viewer.values()) {
            Long id = USER_BASE + viewer.ordinal();
            MembershipTestHelper.insertActiveUser(em, id);
            users.put(viewer, id);
        }
        for (Viewer viewer : EnumSet.of(Viewer.ADMIN, Viewer.DEPUTY_ADMIN, Viewer.MEMBER, Viewer.MANAGE_FILES_MEMBER)) {
            MembershipTestHelper.insertMembership(em, users.get(viewer), ScopeType.ORGANIZATION, orgId, RoleKind.MEMBER);
        }
        MembershipTestHelper.insertMembership(em, users.get(Viewer.SUPPORTER), ScopeType.ORGANIZATION, orgId,
                RoleKind.SUPPORTER);
        MembershipTestHelper.insertMembership(em, users.get(Viewer.OTHER_ORG_ADMIN), ScopeType.ORGANIZATION, otherOrgId,
                RoleKind.MEMBER);
        MembershipTestHelper.insertUserRole(em, users.get(Viewer.ADMIN), "ADMIN", null, orgId);
        MembershipTestHelper.insertUserRole(em, users.get(Viewer.DEPUTY_ADMIN), "DEPUTY_ADMIN", null, orgId);
        MembershipTestHelper.insertUserRole(em, users.get(Viewer.GUEST), "GUEST", null, orgId);
        MembershipTestHelper.insertUserRole(em, users.get(Viewer.ROLE_ONLY_ADMIN), "ADMIN", null, orgId);
        MembershipTestHelper.insertUserRole(em, users.get(Viewer.OTHER_ORG_ADMIN), "ADMIN", null, otherOrgId);
        MembershipTestHelper.insertUserRole(em, users.get(Viewer.SYSTEM_ADMIN), "SYSTEM_ADMIN", null, null);
        MembershipTestHelper.assignPermissionGroup(em, users.get(Viewer.MANAGE_FILES_MEMBER), null, orgId, "MEMBER",
                "MANAGE_FILES");

        systemTemplateId = template("SYS", null).getId();
        customTemplateCode = seedTargets(own, orgId);
        seedTargets(foreign, otherOrgId);
        insertStorageSubscription();
        em.flush();
        em.clear();
    }

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    // ───────────────────────── D1 読み取り ─────────────────────────

    @Test
    @DisplayName("読み取り6つ: 在籍する管理者・副管理者だけが読め、他は 403 COMMON_002")
    void 読み取りは管理者と副管理者だけ() throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (String path : readPaths()) {
            for (Viewer viewer : Viewer.values()) {
                softly.assertThat(outcome(call(HttpMethod.GET, path, null, viewer))).as("%s %s", viewer, path)
                        .isEqualTo(ADMINS.contains(viewer) ? "200" : FORBIDDEN);
            }
        }
        softly.assertAll();
    }

    @Test
    @DisplayName("詳細の読み取り: 権限の無い人には実在・別組織・不在の番号で同じ 403、在籍ある管理者には別組織・不在とも同じ 404（コード・文言まで一致）")
    void 読み取りは番号の有無を見せない() throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Target target : Target.values()) {
            for (Viewer viewer : Viewer.values()) {
                for (Long id : List.of(own.get(target), foreign.get(target), ABSENT_ID)) {
                    boolean mine = id.equals(own.get(target));
                    MvcResult result = call(HttpMethod.GET, detailPath(target, id), null, viewer);
                    if (ADMINS.contains(viewer)) {
                        softly.assertThat(mine ? outcome(result) : errorOf(result)).as("%s %s %s", viewer, target, id)
                                .isEqualTo(mine ? "200" : NOT_FOUND);
                    } else {
                        softly.assertThat(outcome(result)).as("%s %s %s", viewer, target, id).isEqualTo(FORBIDDEN);
                    }
                }
            }
        }
        softly.assertAll();
    }

    // ───────────────────────── D1b 書き込み・出力 ─────────────────────────

    /** 番号を取る操作（正しい入力）。 */
    private enum Operation {
        UPDATE_DRAFT(Target.DRAFT), REFRESH_DRAFT(Target.DRAFT), DELETE_DRAFT(Target.DRAFT), EXPORT_DRAFT(Target.DRAFT),
        DOWNLOAD(Target.EXPORT), EXTEND_EXPIRY(Target.EXPORT), START_CIRCULATION(Target.EXPORT),
        UPDATE_TEMPLATE(Target.TEMPLATE), DELETE_TEMPLATE(Target.TEMPLATE),
        /** 様式の番号を本文で渡す */
        CREATE_DRAFT(Target.TEMPLATE);

        private final Target target;

        Operation(Target target) {
            this.target = target;
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    @DisplayName("書き込み・出力: 権限の無い人には実在・別組織・不在の番号で同じ 403 COMMON_002")
    void 書き込みは番号の有無を見せない(Operation operation) throws Exception {
        SoftAssertions softly = new SoftAssertions();
        for (Viewer viewer : CANNOT_WRITE) {
            for (Long id : List.of(own.get(operation.target), foreign.get(operation.target), ABSENT_ID)) {
                softly.assertThat(outcome(operate(operation, id, viewer))).as("%s %s", viewer, id).isEqualTo(FORBIDDEN);
            }
        }
        softly.assertAll();
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    @DisplayName("書き込み・出力: 在籍ある管理者・副管理者が別組織・不在の番号を指すと同じ 404（コード・文言まで一致）")
    void 書き込みで別組織の番号は不在と同じ404(Operation operation) throws Exception {
        for (Viewer viewer : ADMINS) {
            for (Long id : List.of(foreign.get(operation.target), ABSENT_ID)) {
                assertThat(errorOf(operate(operation, id, viewer))).as("%s %s", viewer, id).isEqualTo(NOT_FOUND);
            }
        }
    }

    @ParameterizedTest
    @EnumSource(Operation.class)
    @DisplayName("在籍を失い ADMIN ロールだけ残った人: 読み取り6つは 403 だが、書き込み・ダウンロード・出力は従来どおり通る（既存裁定）")
    void ロールだけの管理者は書き込みだけ通る(Operation operation) throws Exception {
        for (String path : readPaths()) {
            assertThat(outcome(call(HttpMethod.GET, path, null, Viewer.ROLE_ONLY_ADMIN))).as(path).isEqualTo(FORBIDDEN);
        }
        assertThat(outcome(operate(operation, own.get(operation.target), Viewer.ROLE_ONLY_ADMIN))).startsWith("20");
    }

    @Test
    @DisplayName("入力が不正でも、権限の無い人には入力エラーでなく 403 COMMON_002（管理者には入力エラー）")
    void 入力の検証より権限が先() throws Exception {
        Map<String, Request> invalid = new LinkedHashMap<>();
        invalid.put("出力形式", new Request(HttpMethod.POST,
                base + "/disclosure-drafts/" + own.get(Target.DRAFT) + "/export?format=bogus", null));
        invalid.put("過去の期限", new Request(HttpMethod.PATCH,
                base + "/disclosure-exports/" + own.get(Target.EXPORT) + "/extend-expiry",
                Map.of("newExpiresAt", LocalDateTime.now().minusDays(1).toString())));
        invalid.put("回覧モード", new Request(HttpMethod.POST,
                base + "/disclosure-exports/" + own.get(Target.EXPORT) + "/circulation",
                Map.of("recipientUserIds", List.of(users.get(Viewer.MEMBER)), "circulationMode", "BOGUS")));
        invalid.put("版の無い下書き更新", new Request(HttpMethod.PUT,
                base + "/disclosure-drafts/" + own.get(Target.DRAFT), Map.of("title", "改題")));
        invalid.put("システム様式の更新", new Request(HttpMethod.PUT,
                base + "/disclosure-templates/" + systemTemplateId, templateBody(customTemplateCode)));
        invalid.put("システム様式の削除", new Request(HttpMethod.DELETE,
                base + "/disclosure-templates/" + systemTemplateId, null));
        SoftAssertions softly = new SoftAssertions();
        for (Map.Entry<String, Request> e : invalid.entrySet()) {
            Request r = e.getValue();
            for (Viewer viewer : CANNOT_WRITE) {
                softly.assertThat(outcome(call(r.method(), r.path(), r.body(), viewer))).as("%s %s", e.getKey(), viewer)
                        .isEqualTo(FORBIDDEN);
            }
            softly.assertThat(outcome(call(r.method(), r.path(), r.body(), Viewer.ADMIN))).as("%s 管理者", e.getKey())
                    .contains(" DISCLOSURE_");
        }
        softly.assertAll();
    }

    @Test
    @DisplayName("拒否された書き込みでは下書き・出力履歴・様式が変わらない")
    void 拒否された書き込みは何も変えない() throws Exception {
        List<Object> before = disclosureState();
        for (Operation operation : Operation.values()) {
            for (Viewer viewer : CANNOT_WRITE) {
                operate(operation, own.get(operation.target), viewer);
            }
        }
        em.flush();
        assertThat(disclosureState()).isEqualTo(before);
    }

    // ───────────────────────── D2 出力ファイル ─────────────────────────

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @DisplayName("出力したファイルは共有フォルダの詳細・一覧・ファイル詳細・版の一覧で、会員・サポーターに見えず管理者に見える")
    void 出力ファイルは会員に見えない(boolean memberMadeFolderFirst) throws Exception {
        Long memberFolder = memberMadeFolderFirst ? folder("disclosure-exports", users.get(Viewer.MEMBER), null) : null;
        ExportedFile exported = export(Viewer.ADMIN);
        if (memberMadeFolderFirst) {
            assertThat(exported.folderId()).as("前提: 会員が先に作ったフォルダに入る").isEqualTo(memberFolder);
        }
        assertThat(em.find(SharedFolderEntity.class, exported.folderId()).getMinVisibleRole())
                .as("フォルダには最低可視ロールを付けない").isNull();

        SoftAssertions softly = new SoftAssertions();
        for (Viewer viewer : List.of(Viewer.MEMBER, Viewer.MANAGE_FILES_MEMBER, Viewer.SUPPORTER)) {
            JsonNode detail = data(call(HttpMethod.GET, folderPath(exported.folderId()), null, viewer));
            softly.assertThat(detail.toString()).as("%s フォルダの詳細", viewer).doesNotContain(exported.name());
            softly.assertThat(detail.path("fileCount").asInt()).as("%s 件数", viewer).isZero();
            softly.assertThat(listedTotal(exported.folderId(), viewer)).as("%s ファイル一覧の総件数", viewer).isZero();
            for (String path : List.of("", "/versions", "/versions/1", "/download-url")) {
                softly.assertThat(outcome(call(HttpMethod.GET, filePath(exported.fileId()) + path, null, viewer)))
                        .as("%s ファイル%s", viewer, path).isEqualTo(FORBIDDEN);
            }
        }
        softly.assertThat(data(call(HttpMethod.GET, folderPath(exported.folderId()), null, Viewer.ADMIN)).toString())
                .as("管理者 フォルダの詳細").contains(exported.name());
        softly.assertThat(listedTotal(exported.folderId(), Viewer.ADMIN)).as("管理者 ファイル一覧の総件数").isEqualTo(1);
        softly.assertThat(data(call(HttpMethod.GET, filePath(exported.fileId()), null, Viewer.ADMIN)).path("name").asText())
                .as("管理者 ファイル詳細").isEqualTo(exported.name());
        softly.assertThat(data(call(HttpMethod.GET, filePath(exported.fileId()) + "/versions", null, Viewer.ADMIN)).size())
                .as("管理者 版の一覧").isEqualTo(1);
        softly.assertAll();
    }

    // ───────────────────────── D4 既存ファイルの書き込み ─────────────────────────

    /** 既存ファイルへの書き込み。 */
    private enum FileWrite { LOWER_ROLE, RENAME, MOVE, ADD_VERSION, DELETE }

    @ParameterizedTest
    @EnumSource(FileWrite.class)
    @DisplayName("出力ファイルの書き込み: MANAGE_FILES を持つ会員は 403 COMMON_002、持たない会員は従来の 400、部外者は従来の 404 で、DB は変わらない")
    void 出力ファイルを会員は書き換えられない(FileWrite write) throws Exception {
        ExportedFile exported = export(Viewer.ADMIN);
        Long target = folder("移動先", users.get(Viewer.ADMIN), null);
        List<Object> before = fileState(exported.fileId());

        SoftAssertions softly = new SoftAssertions();
        softly.assertThat(outcome(write(write, exported.fileId(), exported.folderId(), target, Viewer.MANAGE_FILES_MEMBER)))
                .as("MANAGE_FILES を持つ会員").isEqualTo(FORBIDDEN);
        for (Viewer viewer : List.of(Viewer.MEMBER, Viewer.SUPPORTER)) {
            softly.assertThat(outcome(write(write, exported.fileId(), exported.folderId(), target, viewer)))
                    .as("%s", viewer).isEqualTo(NO_FILE_PERMISSION);
        }
        for (Viewer viewer : List.of(Viewer.OUTSIDER, Viewer.OTHER_ORG_ADMIN, Viewer.SYSTEM_ADMIN)) {
            softly.assertThat(outcome(write(write, exported.fileId(), exported.folderId(), target, viewer)))
                    .as("%s", viewer).isEqualTo(FILE_NOT_FOUND);
        }
        em.flush();
        softly.assertThat(fileState(exported.fileId())).as("DB").isEqualTo(before);
        softly.assertAll();
    }

    @ParameterizedTest
    @EnumSource(FileWrite.class)
    @DisplayName("管理者以上に絞られたファイルの書き込み: 管理者・副管理者は従来どおりできる")
    void 絞られたファイルを管理者は書き換えられる(FileWrite write) throws Exception {
        for (Viewer viewer : ADMINS) {
            Long source = folder("管理者用" + viewer, users.get(Viewer.ADMIN), null);
            Long target = folder("移動先" + viewer, users.get(Viewer.ADMIN), null);
            Long fileId = file(source, FileVisibilityRole.ADMINS_AND_ABOVE);
            assertThat(outcome(write(write, fileId, source, target, viewer))).as("%s", viewer)
                    .isEqualTo(successOf(write));
        }
    }

    @ParameterizedTest
    @EnumSource(FileWrite.class)
    @DisplayName("可視ロールの無い普通のファイルは、MANAGE_FILES を持つ会員が従来どおり扱える")
    void 普通のファイルは会員が扱える(FileWrite write) throws Exception {
        Long source = folder("普通", users.get(Viewer.ADMIN), null);
        Long target = folder("移動先", users.get(Viewer.ADMIN), null);
        Long fileId = file(source, null);
        assertThat(outcome(write(write, fileId, source, target, Viewer.MANAGE_FILES_MEMBER))).isEqualTo(successOf(write));
    }

    @ParameterizedTest
    @EnumSource(FileWrite.class)
    @DisplayName("ファイルに可視ロールが無くフォルダが管理者限定なら、フォルダの値を継いで会員を断る")
    void フォルダの可視ロールを継ぐ(FileWrite write) throws Exception {
        Long source = folder("管理者限定", users.get(Viewer.ADMIN), FileVisibilityRole.ADMINS_AND_ABOVE);
        Long target = folder("移動先", users.get(Viewer.ADMIN), null);
        Long fileId = file(source, null);
        List<Object> before = fileState(fileId);
        assertThat(outcome(write(write, fileId, source, target, Viewer.MANAGE_FILES_MEMBER))).isEqualTo(FORBIDDEN);
        em.flush();
        assertThat(fileState(fileId)).isEqualTo(before);
    }

    // ───────────────────────── 操作の部品 ─────────────────────────

    private record Request(HttpMethod method, String path, Object body) {
    }

    private record ExportedFile(Long fileId, Long folderId, String name) {
    }

    private List<String> readPaths() {
        return List.of(base + "/disclosure-drafts", detailPath(Target.DRAFT, own.get(Target.DRAFT)),
                base + "/disclosure-exports", detailPath(Target.EXPORT, own.get(Target.EXPORT)),
                "/api/v1/disclosure-templates?organizationId=" + orgId,
                detailPath(Target.TEMPLATE, own.get(Target.TEMPLATE)), detailPath(Target.TEMPLATE, systemTemplateId));
    }

    private String detailPath(Target target, Long id) {
        return switch (target) {
            case DRAFT -> base + "/disclosure-drafts/" + id;
            case EXPORT -> base + "/disclosure-exports/" + id;
            case TEMPLATE -> "/api/v1/disclosure-templates/" + id + "?organizationId=" + orgId;
        };
    }

    private MvcResult operate(Operation operation, Long id, Viewer viewer) throws Exception {
        String draft = base + "/disclosure-drafts/" + id;
        String export = base + "/disclosure-exports/" + id;
        String template = base + "/disclosure-templates/" + id;
        return switch (operation) {
            case UPDATE_DRAFT -> call(HttpMethod.PUT, draft, Map.of("title", "改題", "version", 0), viewer);
            case REFRESH_DRAFT -> call(HttpMethod.POST, draft + "/refresh-auto-fill", null, viewer);
            case DELETE_DRAFT -> call(HttpMethod.DELETE, draft, null, viewer);
            case EXPORT_DRAFT -> call(HttpMethod.POST, draft + "/export?format=pdf", null, viewer);
            case DOWNLOAD -> call(HttpMethod.GET, export + "/download", null, viewer);
            case EXTEND_EXPIRY -> call(HttpMethod.PATCH, export + "/extend-expiry",
                    Map.of("newExpiresAt", LocalDateTime.now().plusDays(180).toString()), viewer);
            case START_CIRCULATION -> call(HttpMethod.POST, export + "/circulation", Map.of(
                    "recipientUserIds", List.of(users.get(Viewer.MEMBER)), "circulationMode", "SIMULTANEOUS"), viewer);
            case UPDATE_TEMPLATE -> call(HttpMethod.PUT, template, templateBody(customTemplateCode), viewer);
            case DELETE_TEMPLATE -> call(HttpMethod.DELETE, template, null, viewer);
            case CREATE_DRAFT -> call(HttpMethod.POST, base + "/disclosure-drafts",
                    Map.of("templateId", id, "title", "新規"), viewer);
        };
    }

    private MvcResult write(FileWrite write, Long fileId, Long folderId, Long targetFolderId, Viewer viewer)
            throws Exception {
        String path = filePath(fileId);
        return switch (write) {
            case LOWER_ROLE -> call(HttpMethod.PATCH, path, Map.of("minVisibleRole", "SUPPORTERS_AND_ABOVE"), viewer);
            case RENAME -> call(HttpMethod.PATCH, path, Map.of("name", "改名.pdf"), viewer);
            case MOVE -> call(HttpMethod.PATCH, path, Map.of("folderId", targetFolderId), viewer);
            case ADD_VERSION -> {
                String key = "files/1810/" + UUID.randomUUID() + ".pdf";
                storageAclService.registerPending(key, users.get(viewer), StorageAclScope.organization(orgId),
                        "application/pdf", Duration.ofMinutes(15),
                        new StorageAclContentReference("SHARED_FOLDER", folderId.toString()));
                yield call(HttpMethod.POST, path + "/versions",
                        Map.of("fileKey", key, "fileSize", 40, "contentType", "application/pdf"), viewer);
            }
            case DELETE -> call(HttpMethod.DELETE, path, null, viewer);
        };
    }

    private static String successOf(FileWrite write) {
        return switch (write) {
            case LOWER_ROLE, RENAME, MOVE -> "200";
            case ADD_VERSION -> "201";
            case DELETE -> "204";
        };
    }

    private MvcResult call(HttpMethod method, String path, Object body, Viewer viewer) throws Exception {
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                users.get(viewer).toString(), null, List.of()));
        MockHttpServletRequestBuilder request = request(method, path);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(objectMapper.writeValueAsString(body));
        }
        return mockMvc.perform(request).andReturn();
    }

    /** 成功は状態番号だけ、失敗は「状態番号 エラーコード」。 */
    private String outcome(MvcResult result) throws Exception {
        int status = result.getResponse().getStatus();
        if (status < 400) {
            return String.valueOf(status);
        }
        return status + " " + objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("error").path("code").asText();
    }

    /**
     * ファイル一覧の総件数（最低可視ロールで絞った後の数）。出力ファイルは保存先 ACL の登録が無く、一覧の本体からは
     * 管理者にも除かれるので、本体の件数では会員との差が出ない。
     */
    private long listedTotal(Long folderId, Viewer viewer) throws Exception {
        MvcResult result = call(HttpMethod.GET, "/api/v1/files?folderId=" + folderId, null, viewer);
        assertThat(result.getResponse().getStatus()).isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("meta").path("total").asLong(-1);
    }

    /** 「状態番号 エラーコード 文言」。 */
    private String errorOf(MvcResult result) throws Exception {
        JsonNode error = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("error");
        return result.getResponse().getStatus() + " " + error.path("code").asText() + " " + error.path("message").asText();
    }

    private JsonNode data(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).as("%s", result.getRequest().getRequestURI()).isEqualTo(200);
        return objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private ExportedFile export(Viewer viewer) throws Exception {
        MvcResult created = call(HttpMethod.POST, base + "/disclosure-drafts",
                Map.of("templateId", systemTemplateId, "title", "出力元"), viewer);
        assertThat(created.getResponse().getStatus()).isEqualTo(201);
        long draftId = objectMapper.readTree(created.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("id").asLong();
        MvcResult exported = call(HttpMethod.POST, base + "/disclosure-drafts/" + draftId + "/export?format=pdf",
                null, viewer);
        assertThat(exported.getResponse().getStatus()).isEqualTo(201);
        long fileId = objectMapper.readTree(exported.getResponse().getContentAsString(StandardCharsets.UTF_8))
                .path("data").path("sharedFileId").asLong();
        em.flush();
        em.clear();
        SharedFileEntity file = em.find(SharedFileEntity.class, fileId);
        return new ExportedFile(fileId, file.getFolderId(), file.getName());
    }

    private static String filePath(Long fileId) {
        return "/api/v1/files/" + fileId;
    }

    private static String folderPath(Long folderId) {
        return "/api/v1/files/folders/" + folderId;
    }

    private List<Object> fileState(Long fileId) {
        List<Object> state = new ArrayList<>(rows("SELECT CONCAT_WS('|', folder_id, name, file_key, "
                + "current_version, COALESCE(min_visible_role, '-'), COALESCE(deleted_at, '-')) "
                + "FROM shared_files WHERE id = " + fileId));
        state.addAll(rows("SELECT COUNT(*) FROM shared_file_versions WHERE file_id = " + fileId));
        return state;
    }

    private List<Object> disclosureState() {
        List<Object> state = new ArrayList<>(rows("SELECT CONCAT_WS('|', id, title, status, version, "
                + "COALESCE(deleted_at, '-')) FROM disclosure_form_drafts WHERE scope_id = " + orgId + " ORDER BY id"));
        state.addAll(rows("SELECT CONCAT_WS('|', id, expires_at, COALESCE(circulation_document_id, '-'), "
                + "COALESCE(deleted_at, '-')) FROM disclosure_exports WHERE scope_id = " + orgId + " ORDER BY id"));
        state.addAll(rows("SELECT CONCAT_WS('|', id, name, version, version_lock, COALESCE(deleted_at, '-')) "
                + "FROM disclosure_form_templates WHERE scope_id = " + orgId + " ORDER BY id"));
        return state;
    }

    @SuppressWarnings("unchecked")
    private List<Object> rows(String sql) {
        return em.createNativeQuery(sql).getResultList();
    }

    // ───────────────────────── フィクスチャ（@Transactional でロールバック） ─────────────────────────

    private Long insertOrg() {
        String slug = "c1810-" + UUID.randomUUID().toString().substring(0, 12);
        return TeamOrgFixtureHelper.insertOrganization(em, "重説試練" + slug, slug);
    }

    /** 版の追加・削除の使用量の計上に要る契約。 */
    private void insertStorageSubscription() {
        em.createNativeQuery("INSERT INTO storage_plans (name, scope_level, included_bytes, max_bytes, price_monthly, "
                + "price_per_extra_gb, is_default, sort_order, created_at, updated_at) VALUES ('1810 試練', "
                + "'ORGANIZATION', 1000000, NULL, 0, NULL, FALSE, 99, NOW(), NOW())").executeUpdate();
        em.createNativeQuery("INSERT INTO storage_subscriptions (scope_type, scope_id, plan_id, used_bytes, file_count, "
                + "created_at, updated_at) SELECT 'ORGANIZATION', :org, MAX(id), 4000, 100, NOW(), NOW() "
                + "FROM storage_plans WHERE name = '1810 試練'").setParameter("org", orgId).executeUpdate();
    }

    /** 下書き・出力履歴・組織の様式を 1 件ずつ作り、様式のコードを返す。 */
    private String seedTargets(Map<Target, Long> ids, Long scopeId) {
        DisclosureFormTemplateEntity custom = template("CUSTOM", scopeId);
        ids.put(Target.TEMPLATE, custom.getId());
        DisclosureFormDraftEntity draft = DisclosureFormDraftEntity.builder().scopeType("ORGANIZATION").scopeId(scopeId)
                .templateId(systemTemplateId).templateVersionSnapshot("1.0").title("下書き").formData("{}")
                .status(DraftStatus.DRAFT).createdBy(users.get(Viewer.ADMIN)).updatedBy(users.get(Viewer.ADMIN)).build();
        em.persist(draft);
        ids.put(Target.DRAFT, draft.getId());
        SharedFolderEntity folder = SharedFolderEntity.builder().scopeType(FileScopeType.ORGANIZATION)
                .organizationId(scopeId).name("既存の出力").build();
        em.persist(folder);
        DisclosureExportEntity export = DisclosureExportEntity.builder().scopeType("ORGANIZATION").scopeId(scopeId)
                .draftId(draft.getId()).templateId(systemTemplateId).templateCodeSnapshot("SYS")
                .templateVersionSnapshot("1.0").outputFormat(DisclosureOutputFormat.PDF)
                .sharedFileId(file(folder.getId(), FileVisibilityRole.ADMINS_AND_ABOVE))
                .requesterUserId(users.get(Viewer.ADMIN)).dataSnapshot("{}")
                .expiresAt(LocalDateTime.now().plusDays(90)).build();
        em.persist(export);
        ids.put(Target.EXPORT, export.getId());
        return custom.getCode();
    }

    private DisclosureFormTemplateEntity template(String kind, Long scopeId) {
        DisclosureFormTemplateEntity template = DisclosureFormTemplateEntity.builder()
                .code("C1810_" + kind + "_" + UUID.randomUUID().toString().substring(0, 8).toUpperCase(Locale.ROOT))
                .name("様式" + kind)
                .version("1.0").isStandard(scopeId == null).isSystemTemplate(scopeId == null)
                .scopeType(scopeId == null ? null : "ORGANIZATION").scopeId(scopeId)
                .formSchema("{\"sections\":[{\"id\":\"basic\",\"title\":\"基本\",\"fields\":["
                        + "{\"id\":\"property_name\",\"label\":\"物件名\",\"type\":\"TEXT\"}]}]}")
                .effectiveFrom(LocalDate.of(2024, 4, 1)).isActive(true).build();
        em.persist(template);
        return template;
    }

    private Map<String, Object> templateBody(String code) {
        return Map.of("code", code, "name", "更新後", "version", "2.0", "formSchema", Map.of("sections", List.of()),
                "effectiveFrom", "2024-04-01", "isActive", true, "versionLock", 0);
    }

    private Long folder(String name, Long createdBy, FileVisibilityRole minVisibleRole) {
        SharedFolderEntity folder = SharedFolderEntity.builder().scopeType(FileScopeType.ORGANIZATION)
                .organizationId(orgId).name(name).createdBy(createdBy).minVisibleRole(minVisibleRole).build();
        em.persist(folder);
        em.flush();
        return folder.getId();
    }

    private Long file(Long folderId, FileVisibilityRole minVisibleRole) {
        SharedFileEntity file = SharedFileEntity.builder().folderId(folderId).name("資料.pdf")
                .fileKey("files/1810/" + UUID.randomUUID() + ".pdf").fileSize(40L).contentType("application/pdf")
                .createdBy(users.get(Viewer.ADMIN)).minVisibleRole(minVisibleRole).build();
        em.persist(file);
        em.flush();
        return file.getId();
    }
}
