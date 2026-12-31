package com.mannschaft.app.forms;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.admin.entity.FeatureFlagEntity;
import com.mannschaft.app.admin.repository.FeatureFlagRepository;
import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.pdf.PdfGeneratorService;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.forms.FormSubmissionTestData.Res;
import com.mannschaft.app.forms.FormSubmissionTestData.Scope;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.support.test.FeatureFlagTestSupport;
import com.mannschaft.app.support.test.MembershipTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.CacheManager;
import org.springframework.http.HttpMethod;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.AopTestUtils;

import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static com.mannschaft.app.forms.FormSubmissionTestData.field;
import static com.mannschaft.app.forms.FormSubmissionTestData.storedText;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261226-1705: フォーム提出 PDF（生成 POST・ダウンロード URL GET）の認可契約（AC-1〜AC-13）。
 *
 * <p>認可は提出詳細 API（{@code GET .../form-submissions/{id}}）とそろえる。非在籍・非公開チームの上限超えは
 * 403 COMMON_002、在籍していても提出者本人でも ADMIN / DEPUTY_ADMIN でもなければ 404 FORM_002（テンプレート作成者を
 * 特別扱いしない）。拒否はすべて副作用なし（保存・ACL 登録・署名 URL 発行・監査ログのいずれも起こさない）。</p>
 *
 * <p>実 Security フィルタ・実 Controller・実 MySQL・実 ACL を通す。モックは外部境界だけ:
 * 保存先（{@link R2StorageService}。具象型で置換する理由は {@code FileSharingAuthzScopeContractIT} を参照）、
 * PDF の描画（{@link PdfGeneratorService}）、監査ログの書き込み（{@link AuditLogService} は spy で呼び出しだけ観測し、
 * 非同期の実書き込みは止める。準備データの削除と競合させないため）。</p>
 *
 * <p>DisplayName の「回帰ガード」は実装前から green で、変更後も守るべき試験。それ以外は実装前は失敗する。</p>
 */
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("フォーム提出 PDF の認可契約（CMP-261226-1705 AC-1〜AC-13）")
class FormPdfAccessContractIT extends AbstractFormSubmissionContractIT {

    private static final String CLOSURE_KEY = "FEATURE_EXTENDED_SCOPE_ENABLED";
    private static final String SIGNED_URL = "https://storage.test/signed-form-pdf";

    @MockitoBean private R2StorageService r2StorageService;
    @MockitoBean private PdfGeneratorService pdfGeneratorService;
    @MockitoSpyBean private AuditLogService auditLogService;

    @Autowired private FeatureFlagRepository featureFlagRepository;
    @Autowired private CacheManager cacheManager;
    @Autowired private ObjectMapper objectMapper;

    private Boolean flagBefore;

    /** PDF の2つの入口。 */
    enum Op { GENERATE, DOWNLOAD_URL }

    static Stream<Arguments> scopesAndOps() {
        return Arrays.stream(Scope.values())
                .flatMap(scope -> Arrays.stream(Op.values()).map(op -> Arguments.of(scope, op)));
    }

    @BeforeEach
    void openFeatureAndStubBoundaries() {
        flagBefore = featureFlagRepository.findByFlagKey(CLOSURE_KEY)
                .map(FeatureFlagEntity::getIsEnabled).orElse(null);
        FeatureFlagTestSupport.enable(featureFlagRepository, cacheManager, CLOSURE_KEY);
        given(pdfGeneratorService.generateFromTemplate(anyString(), any(Map.class)))
                .willReturn(new byte[] {'%', 'P', 'D', 'F'});
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class))).willReturn(SIGNED_URL);
        doNothing().when(audit()).record(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @AfterEach
    void cleanUpAclAndFlag() {
        if (data.scopeId != null) {
            data.inTx(() -> em.createNativeQuery("DELETE FROM storage_acls WHERE file_key LIKE :p")
                    .setParameter("p", "forms/%/" + data.scopeId + "/submissions/%").executeUpdate());
        }
        data.inTx(() -> {
            if (flagBefore == null) {
                em.createNativeQuery("DELETE FROM feature_flags WHERE flag_key = :k")
                        .setParameter("k", CLOSURE_KEY).executeUpdate();
            } else {
                em.createNativeQuery("UPDATE feature_flags SET is_enabled = :v WHERE flag_key = :k")
                        .setParameter("v", flagBefore).setParameter("k", CLOSURE_KEY).executeUpdate();
            }
            return null;
        });
        FeatureFlagTestSupport.clearFlagCaches(cacheManager);
    }

    /**
     * 監査ログの spy 本体。{@link AuditLogService#record} は {@code @Async} なので、注入される Bean は spy を包む
     * プロキシであり、そのままでは stub・verify できない。拒否経路では保存（{@code upload}）より後の監査は呼ばれない作りなので、
     * {@code upload} が呼ばれないことと併せて「監査ログなし」を観測する（呼び出しの有無は単体テストでも固定する）。
     */
    private AuditLogService audit() {
        return AopTestUtils.getUltimateTargetObject(auditLogService);
    }

    // ── 呼び出し ────────────────────────────────────────

    private String pdfPath(String scopeType, Long scopeId, Long submissionId) {
        return data.submissionsPath(scopeType, scopeId) + "/" + submissionId + "/pdf";
    }

    private Res call(Op op, Long userId, String scopeType, Long scopeId, Long submissionId) {
        String path = pdfPath(scopeType, scopeId, submissionId);
        return op == Op.GENERATE
                ? data.call(HttpMethod.POST, userId, path, null)
                : data.call(HttpMethod.GET, userId, path + "/download-url", null);
    }

    private Res call(Op op, Long userId, Scope scope, Long submissionId) {
        return call(op, userId, scope.path, data.scopeId, submissionId);
    }

    private Res detail(Long userId, Scope scope, Long submissionId) {
        return data.call(HttpMethod.GET, userId, data.submissionsPath(scope.path, data.scopeId) + "/" + submissionId, null);
    }

    // ── 準備 ────────────────────────────────────────────

    /** 公開中のテンプレート。作成者は既定で {@code admin}。 */
    private Long template(Scope scope, Long creator) {
        return data.template(scope, t -> t.createdBy(creator), field("name", FormFieldType.TEXT, false));
    }

    /** {@code owner} の提出済み提出。 */
    private Long submitted(Scope scope, Long templateId) {
        return data.submission(scope, templateId, SubmissionStatus.SUBMITTED, storedText("name", "秘密の回答"));
    }

    /**
     * 入口に応じた状態の提出を用意する。ダウンロード URL は PDF 生成済み（本人が生成）にしておく
     * （未生成の 409 で認可の誤りが隠れないように）。
     */
    private Long prepared(Op op, Scope scope, Long templateId) {
        Long id = submitted(scope, templateId);
        if (op == Op.DOWNLOAD_URL) {
            generateAsOwner(scope, id);
        }
        return id;
    }

    private void generateAsOwner(Scope scope, Long submissionId) {
        Res res = call(Op.GENERATE, data.owner, scope, submissionId);
        assertThat(res.status()).as("前提: 本人による PDF 生成 %s", res.body()).isEqualTo(200);
    }

    /** 指定の利用者を対象スコープから退会させる。 */
    private void leave(Scope scope, Long userId) {
        data.inTx(() -> em.createNativeQuery("UPDATE memberships SET left_at = NOW() "
                        + "WHERE user_id = :u AND scope_type = :t AND scope_id = :s")
                .setParameter("u", userId).setParameter("t", scope.type.name()).setParameter("s", data.scopeId)
                .executeUpdate());
    }

    /** ADMIN / DEPUTY_ADMIN のロールを外して一般メンバーに降格する（在籍は残る）。 */
    private void demoteToMember(Long userId) {
        data.inTx(() -> em.createNativeQuery("DELETE FROM user_roles WHERE user_id = :u")
                .setParameter("u", userId).executeUpdate());
    }

    private String pdfFileKey(Long submissionId) {
        return data.inTx(() -> {
            em.clear();
            Object key = em.createNativeQuery("SELECT pdf_file_key FROM form_submissions WHERE id = :id")
                    .setParameter("id", submissionId).getSingleResult();
            return key == null ? null : key.toString();
        });
    }

    private int aclCount(Long submissionId) {
        return data.inTx(() -> ((Number) em.createNativeQuery(
                        "SELECT COUNT(*) FROM storage_acls WHERE file_key LIKE :p")
                .setParameter("p", "forms/%/submissions/" + submissionId + "/%").getSingleResult()).intValue());
    }

    /** 拒否の検査の直前に、準備で起きた外部境界の呼び出しを忘れ、DB の状態を写す。 */
    private String snapshot(Long submissionId) {
        clearInvocations(r2StorageService, pdfGeneratorService, audit());
        return "pdfFileKey=" + pdfFileKey(submissionId) + " acl=" + aclCount(submissionId);
    }

    /** AC-13: 拒否時は保存・ACL 登録・署名 URL 発行・監査ログのいずれも起こらない。 */
    private void assertNoSideEffects(Long submissionId, String before) {
        verify(r2StorageService, never()).upload(anyString(), any(byte[].class), anyString());
        verify(r2StorageService, never()).generateDownloadUrl(anyString(), any(Duration.class));
        verify(r2StorageService, never()).generateDownloadUrl(anyString(), any(Duration.class), any());
        verify(pdfGeneratorService, never()).generateFromTemplate(anyString(), any(Map.class));
        verify(audit(), never()).record(any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertThat("pdfFileKey=" + pdfFileKey(submissionId) + " acl=" + aclCount(submissionId))
                .as("拒否の前後で PDF のキーと ACL が変わらない").isEqualTo(before);
    }

    private void assertRejected(Op op, Long userId, Scope scope, Long submissionId, String expected) {
        String before = snapshot(submissionId);
        Res res = call(op, userId, scope, submissionId);
        assertThat(res.error()).as("%s user=%d: %s", op, userId, res.body()).isEqualTo(expected);
        assertThat(res.body()).doesNotContain("秘密の回答").doesNotContain(SIGNED_URL);
        assertNoSideEffects(submissionId, before);
    }

    private void assertAllowed(Op op, Long userId, Scope scope, Long submissionId) {
        clearInvocations(r2StorageService, audit());
        Res res = call(op, userId, scope, submissionId);
        assertThat(res.status()).as("%s user=%d: %s", op, userId, res.body()).isEqualTo(200);
        if (op == Op.GENERATE) {
            String key = res.data().path("pdfFileKey").asText();
            assertThat(key).startsWith("forms/" + scope.path + "/" + data.scopeId + "/submissions/" + submissionId + "/");
            assertThat(pdfFileKey(submissionId)).as("生成した PDF のキーが提出に保存される").isEqualTo(key);
            verify(r2StorageService).upload(anyString(), any(byte[].class), anyString());
        } else {
            assertThat(res.data().path("downloadUrl").asText()).isEqualTo(SIGNED_URL);
            assertThat(res.data().path("expiresIn").asLong()).isEqualTo(300L);
        }
    }

    // ── AC-1・AC-2（成功経路） ─────────────────────────────

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndOps")
    @DisplayName("AC-1（回帰ガード）: 在籍の提出者本人は PDF 生成も DL URL 取得も200")
    void AC1_提出者本人は200(Scope scope, Op op) {
        Long id = prepared(op, scope, template(scope, data.admin));

        assertAllowed(op, data.owner, scope, id);
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndOps")
    @DisplayName("AC-2（回帰ガード）: ADMIN・DEPUTY_ADMIN は他人の提出でも PDF 生成も DL URL 取得も200")
    void AC2_管理者は他人の提出でも200(Scope scope, Op op) {
        Long templateId = template(scope, data.member);
        for (Long viewer : List.of(data.admin, data.deputy)) {
            Long id = prepared(op, scope, templateId);

            assertAllowed(op, viewer, scope, id);
        }
    }

    // ── AC-3（テンプレート作成者を特別扱いしない） ─────────────────

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndOps")
    @DisplayName("AC-3・AC-13: テンプレート作成者でも提出者でも管理者でもない在籍 MEMBER は404 FORM_002で、副作用なし")
    void AC3_作成者の一般メンバーは404(Scope scope, Op op) {
        Long id = prepared(op, scope, template(scope, data.member));

        assertRejected(op, data.member, scope, id, "404 FORM_002");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndOps")
    @DisplayName("AC-3・AC-13: ADMIN から MEMBER に降格したテンプレート作成者は404 FORM_002で、副作用なし")
    void AC3_降格した作成者は404(Scope scope, Op op) {
        Long id = prepared(op, scope, template(scope, data.admin));
        demoteToMember(data.admin);

        assertRejected(op, data.admin, scope, id, "404 FORM_002");
    }

    // ── AC-4 ────────────────────────────────────────────

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndOps")
    @DisplayName("AC-4・AC-13: 在籍の他人 MEMBER は404 FORM_002で、副作用なし")
    void AC4_他人の一般メンバーは404(Scope scope, Op op) {
        Long id = prepared(op, scope, template(scope, data.admin));

        assertRejected(op, data.member, scope, id, "404 FORM_002");
    }

    // ── AC-5（非在籍者） ───────────────────────────────────

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndOps")
    @DisplayName("AC-5・AC-13: 在籍しない人は403 COMMON_002で、副作用なし")
    void AC5_非在籍者は403(Scope scope, Op op) {
        Long id = prepared(op, scope, template(scope, data.admin));

        assertRejected(op, data.outsider, scope, id, "403 COMMON_002");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndOps")
    @DisplayName("AC-5・AC-13: 退会したテンプレート作成者は403 COMMON_002で、副作用なし")
    void AC5_退会した作成者は403(Scope scope, Op op) {
        Long id = prepared(op, scope, template(scope, data.member));
        leave(scope, data.member);

        assertRejected(op, data.member, scope, id, "403 COMMON_002");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndOps")
    @DisplayName("AC-5・AC-13: 退会した提出者本人は自分の提出でも403 COMMON_002で、副作用なし")
    void AC5_退会した提出者は403(Scope scope, Op op) {
        Long id = prepared(op, scope, template(scope, data.admin));
        leave(scope, data.owner);

        assertRejected(op, data.owner, scope, id, "403 COMMON_002");
    }

    // ── AC-6（別スコープの URL） ─────────────────────────────

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndOps")
    @DisplayName("AC-6・AC-13（回帰ガード）: 別スコープ・同じ番号の種別違いの URL は、URL 側スコープの ADMIN でも404 FORM_002で、副作用なし")
    void AC6_別スコープのURLは管理者でも404(Scope scope, Op op) {
        Long id = prepared(op, scope, template(scope, data.admin));
        Long otherId = scope == Scope.TEAM ? data.otherTeamId : data.otherOrgId;
        data.inTx(() -> {
            MembershipTestHelper.insertMembership(em, data.admin, scope.type, otherId, RoleKind.MEMBER);
            MembershipTestHelper.insertUserRole(em, data.admin, "ADMIN",
                    scope == Scope.TEAM ? otherId : null, scope == Scope.ORGANIZATION ? otherId : null);
            return null;
        });

        // 同じ種別の別スコープ（admin はそこの ADMIN）
        String before = snapshot(id);
        assertThat(call(op, data.admin, scope.path, otherId, id).error()).isEqualTo("404 FORM_002");
        assertNoSideEffects(id, before);
        // 番号が同じで種別違い（admin は同じ番号の別種別でも ADMIN）
        before = snapshot(id);
        assertThat(call(op, data.admin, scope.other().path, data.scopeId, id).error()).isEqualTo("404 FORM_002");
        assertNoSideEffects(id, before);
    }

    // ── AC-7（SYSTEM_ADMIN を素通しにしない） ─────────────────────

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndOps")
    @DisplayName("AC-7・AC-13: 在籍しない SYSTEM_ADMIN は403 COMMON_002で、副作用なし")
    void AC7_非在籍のSYSTEM_ADMINは403(Scope scope, Op op) {
        Long id = prepared(op, scope, template(scope, data.admin));

        assertRejected(op, data.systemAdminOutsider, scope, id, "403 COMMON_002");
    }

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndOps")
    @DisplayName("AC-7・AC-13: 一般メンバーとして在籍する SYSTEM_ADMIN は他人の提出に404 FORM_002で、副作用なし")
    void AC7_在籍のSYSTEM_ADMINは404(Scope scope, Op op) {
        Long id = prepared(op, scope, template(scope, data.admin));

        assertRejected(op, data.systemAdminMember, scope, id, "404 FORM_002");
    }

    // ── AC-8（非公開チームの親チーム上限） ─────────────────────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(Op.class)
    @DisplayName("AC-8・AC-13: 非公開チームで正式メンバー未満（サポーター）の提出者本人は403 COMMON_002で、副作用なし")
    void AC8_非公開チームの上限超えの提出者は403(Op op) {
        Scope scope = Scope.TEAM;
        Long id = prepared(op, scope, template(scope, data.admin));
        data.inTx(() -> {
            em.createNativeQuery("UPDATE teams SET visibility = 'MEMBERS_AND_ABOVE' WHERE id = :id")
                    .setParameter("id", data.scopeId).executeUpdate();
            // 是正前データ相当: 非公開チームに在籍するサポーター（正式メンバー未満）
            em.createNativeQuery("UPDATE memberships SET role_kind = 'SUPPORTER' "
                            + "WHERE user_id = :u AND scope_type = 'TEAM' AND scope_id = :s AND left_at IS NULL")
                    .setParameter("u", data.owner).setParameter("s", data.scopeId).executeUpdate();
            return null;
        });

        assertRejected(op, data.owner, scope, id, "403 COMMON_002");
    }

    // ── AC-9（下書き） ───────────────────────────────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-9・AC-13: 他人の下書きの PDF 生成は、作成者・一般メンバーに404 FORM_002（409 で状態を漏らさない）で、副作用なし")
    void AC9_他人の下書きは404(Scope scope) {
        Long id = data.submission(scope, template(scope, data.member), SubmissionStatus.DRAFT, storedText("name", "秘密の回答"));

        for (Long viewer : List.of(data.member, data.systemAdminMember)) {
            assertRejected(Op.GENERATE, viewer, scope, id, "404 FORM_002");
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-9・AC-13（回帰ガード）: 本人（と管理者）の下書きの PDF 生成は409 FORM_015で、副作用なし")
    void AC9_本人の下書きは409(Scope scope) {
        Long id = data.submission(scope, template(scope, data.admin), SubmissionStatus.DRAFT, storedText("name", "秘密の回答"));

        for (Long viewer : List.of(data.owner, data.admin)) {
            assertRejected(Op.GENERATE, viewer, scope, id, "409 FORM_015");
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-9・AC-13: 在籍しない人が他人の下書きの PDF 生成を求めると403 COMMON_002（409 で状態を漏らさない）で、副作用なし")
    void AC9_非在籍者の下書きは403(Scope scope) {
        Long id = data.submission(scope, template(scope, data.admin), SubmissionStatus.DRAFT, storedText("name", "秘密の回答"));

        assertRejected(Op.GENERATE, data.outsider, scope, id, "403 COMMON_002");
    }

    // ── AC-10（404 の応答本文が詳細 API と同一） ─────────────────────

    @ParameterizedTest(name = "{0} {1}")
    @MethodSource("scopesAndOps")
    @DisplayName("AC-10: PDF の404の応答（status・error.code・error.message）は提出詳細 API の404と同一")
    void AC10_404の応答は詳細APIと同一(Scope scope, Op op) throws Exception {
        Long id = prepared(op, scope, template(scope, data.member));
        Res detail = detail(data.member, scope, id);
        assertThat(detail.error()).as("前提: 詳細 API の404 %s", detail.body()).isEqualTo("404 FORM_002");

        Res pdf = call(op, data.member, scope, id);

        assertThat(errorOf(pdf)).isEqualTo(errorOf(detail));
    }

    private String errorOf(Res res) throws Exception {
        JsonNode error = objectMapper.readTree(res.body()).path("error");
        return res.status() + " " + error.path("code").asText() + " " + error.path("message").asText();
    }

    // ── AC-11（PDF 未生成） ──────────────────────────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-11・AC-13: PDF 未生成の DL URL は、見られる人（本人・ADMIN・DEPUTY_ADMIN）に409 FORM_013、見られない在籍者（作成者・他人）に404 FORM_002、非在籍者に403 COMMON_002")
    void AC11_未生成のDL_URLは見られる人に409(Scope scope) {
        Long id = submitted(scope, template(scope, data.member));

        for (Long viewer : List.of(data.owner, data.admin, data.deputy)) {
            assertRejected(Op.DOWNLOAD_URL, viewer, scope, id, "409 FORM_013");
        }
        for (Long viewer : List.of(data.member, data.systemAdminMember)) {
            assertRejected(Op.DOWNLOAD_URL, viewer, scope, id, "404 FORM_002");
        }
        assertRejected(Op.DOWNLOAD_URL, data.outsider, scope, id, "403 COMMON_002");
    }

    // ── AC-12（テンプレート論理削除後） ─────────────────────────────

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-12: テンプレートを論理削除した後も、本人・ADMIN・DEPUTY_ADMIN は生成済み PDF の DL URL を200で取得できる")
    void AC12_テンプレート論理削除後もDL_URLは200(Scope scope) {
        Long templateId = template(scope, data.admin);
        Long id = prepared(Op.DOWNLOAD_URL, scope, templateId);
        data.updateTemplate(templateId, "deleted_at = NOW(6)");

        for (Long viewer : List.of(data.owner, data.admin, data.deputy)) {
            assertAllowed(Op.DOWNLOAD_URL, viewer, scope, id);
        }
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(Scope.class)
    @DisplayName("AC-12・AC-13: テンプレートを論理削除した後も、見られない在籍者は404 FORM_002（作成者でも）で、副作用なし")
    void AC12_テンプレート論理削除後も見られない人は404(Scope scope) {
        Long templateId = template(scope, data.member);
        Long id = prepared(Op.DOWNLOAD_URL, scope, templateId);
        data.updateTemplate(templateId, "deleted_at = NOW(6)");

        assertRejected(Op.DOWNLOAD_URL, data.member, scope, id, "404 FORM_002");
    }
}
