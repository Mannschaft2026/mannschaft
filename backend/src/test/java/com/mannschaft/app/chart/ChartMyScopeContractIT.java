package com.mannschaft.app.chart;

import com.mannschaft.app.chart.entity.ChartPhotoEntity;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.repository.ChartPhotoRepository;
import com.mannschaft.app.chart.repository.ChartRecordRepository;
import com.mannschaft.app.common.storage.R2StorageService;
import com.mannschaft.app.support.test.AbstractMySqlIntegrationTest;
import org.hamcrest.Description;
import org.hamcrest.TypeSafeMatcher;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * マイカルテ一覧（{@code ChartMyController#listMyCharts}）の自己スコープ契約テスト（実 MySQL + 実 Spring MVC）。
 *
 * <p>一覧の対象は認証主体が顧客であり、かつ顧客へ共有済みのカルテだけである。
 * {@code teamId} は絞り込み条件にすぎず、別のチーム ID を指定しても他人のカルテや
 * 共有されていないカルテは一覧に現れないこと、同じ URL で認証主体だけを差し替えると
 * それぞれ自分のカルテだけが返ることを固定する。</p>
 *
 * <p>金型: {@link ChartScopeContractIT}（{@code @AutoConfigureMockMvc(addFilters=false)} + 手動 SecurityContext）。
 * フィクスチャはすべて JPA リポジトリ経由で作る。</p>
 */
@AutoConfigureMockMvc(addFilters = false)
@Transactional
@EnabledIf("com.mannschaft.app.support.test.AbstractMySqlIntegrationTest#isDockerAvailable")
@DisplayName("マイカルテ 自己スコープ契約テスト（ChartMyController#listMyCharts・ChartMyController#getMyChart）")
class ChartMyScopeContractIT extends AbstractMySqlIntegrationTest {

    private static final Long ME = 18_350_001L;
    private static final Long OTHER = 18_350_002L;
    private static final Long NO_CHART_USER = 18_350_003L;
    private static final Long STAFF = 18_350_009L;
    private static final Long TEAM_A = 18_351_001L;
    private static final Long TEAM_B = 18_351_002L;
    private static final Long TEAM_UNRELATED = 18_351_999L;
    private static final String SIGNED_URL_PREFIX = "https://r2.example.com/signed/";

    @Autowired private MockMvc mockMvc;
    @Autowired private ChartRecordRepository chartRecordRepository;
    @Autowired private ChartPhotoRepository chartPhotoRepository;

    /**
     * 外部ストレージ（presign）をモックする。
     *
     * <p>マイカルテ詳細は写真ごとに {@code DefaultChartPhotoUrlProvider} → {@code StorageService#generateDownloadUrl}
     * で署名する。test プロファイルでは {@code mannschaft.storage.access-key} / {@code secret-key} が空で、
     * {@code R2Config} は AWS SDK の既定資格情報チェーンに落ちる。CI には資格情報が無いので presign が
     * {@code SdkClientException: Unable to load credentials ...} → STORAGE_004（500）で失敗する
     * （開発機に {@code AWS_ACCESS_KEY_ID} があると通ってしまい、この欠落が隠れる）。</p>
     *
     * <p>金型: {@code CirculationExportScopeContractIT} などと同じく具象 {@link R2StorageService} を
     * bean 名 {@code r2StorageService} で置換し、{@code addFilters=false} の既存共有 context と同じ構成にそろえる。</p>
     */
    @MockitoBean private R2StorageService r2StorageService;

    private Long mineSharedA;
    private Long mineUnsharedA;
    private Long mineSharedB;
    private Long othersSharedA;
    private Long othersSharedB;
    private Long othersUnsharedA;
    private Long othersSharedUnrelated;
    @SuppressWarnings("unused")
    private Long othersUnsharedUnrelated;
    private Long mineSharedDeleted;
    private Long sharedPhotoOfMineSharedA;
    private Long unsharedPhotoOfMineSharedA;

    @BeforeEach
    void setUp() {
        given(r2StorageService.generateDownloadUrl(anyString(), any(Duration.class)))
                .willAnswer(inv -> SIGNED_URL_PREFIX + inv.getArgument(0, String.class));
        mineSharedA = persistChart(ME, TEAM_A, true);
        mineUnsharedA = persistChart(ME, TEAM_A, false);
        mineSharedB = persistChart(ME, TEAM_B, true);
        othersSharedA = persistChart(OTHER, TEAM_A, true);
        othersSharedB = persistChart(OTHER, TEAM_B, true);
        othersUnsharedA = persistChart(OTHER, TEAM_A, false);
        // 本人に縁のないチームにも、他人の共有済み・未共有カルテが実在する。
        othersSharedUnrelated = persistChart(OTHER, TEAM_UNRELATED, true);
        othersUnsharedUnrelated = persistChart(OTHER, TEAM_UNRELATED, false);
        // CMP-261205-2113: 本人の共有済みカルテに、共有済みと未共有の写真を 1 枚ずつ付ける。
        sharedPhotoOfMineSharedA = persistPhoto(mineSharedA, true, 0);
        unsharedPhotoOfMineSharedA = persistPhoto(mineSharedA, false, 1);
        // 削除済み（論理削除）の本人宛て共有済みカルテ。
        mineSharedDeleted = persistChart(ME, TEAM_A, true);
        ChartRecordEntity deleted = chartRecordRepository.findById(mineSharedDeleted).orElseThrow();
        deleted.softDelete();
        chartRecordRepository.saveAndFlush(deleted);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    @DisplayName("チーム指定なしの一覧は、自分宛てで共有済みのカルテだけを返す")
    void list_returnsOnlyOwnSharedCharts() throws Exception {
        setAuth(ME);
        mockMvc.perform(get("/api/v1/charts/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id",
                        containsInAnyOrder(mineSharedA.intValue(), mineSharedB.intValue())));
    }

    @Test
    @DisplayName("チーム指定の一覧は、そのチームの自分宛て共有済みカルテだけを返す")
    void list_withTeamId_returnsOnlyOwnSharedChartsOfThatTeam() throws Exception {
        setAuth(ME);
        mockMvc.perform(get("/api/v1/charts/me").param("teamId", TEAM_A.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id", containsInAnyOrder(mineSharedA.intValue())));
        mockMvc.perform(get("/api/v1/charts/me").param("teamId", TEAM_B.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id", containsInAnyOrder(mineSharedB.intValue())));
    }

    @Test
    @DisplayName("自分に縁のないチームの ID を指定しても、他人のカルテは一覧に現れない")
    void list_withUnrelatedTeamId_returnsNothing() throws Exception {
        // 対象データが実在することの確認: 所有者本人には共有済みの 1 件だけ取得できる。
        setAuth(OTHER);
        mockMvc.perform(get("/api/v1/charts/me").param("teamId", TEAM_UNRELATED.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id", containsInAnyOrder(othersSharedUnrelated.intValue())));

        // 同じ URL で認証主体を本人に差し替えると、そのチームの他人のカルテは返らない。
        setAuth(ME);
        mockMvc.perform(get("/api/v1/charts/me").param("teamId", TEAM_UNRELATED.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    @Test
    @DisplayName("同じ URL で認証主体だけ差し替えると、それぞれ自分のカルテだけが返る")
    void list_sameRequestUnderDifferentPrincipal_returnsEachOwnCharts() throws Exception {
        setAuth(OTHER);
        mockMvc.perform(get("/api/v1/charts/me").param("teamId", TEAM_A.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id", containsInAnyOrder(othersSharedA.intValue())));
        mockMvc.perform(get("/api/v1/charts/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id",
                        containsInAnyOrder(othersSharedA.intValue(), othersSharedB.intValue(),
                                othersSharedUnrelated.intValue())));

        setAuth(ME);
        mockMvc.perform(get("/api/v1/charts/me").param("teamId", TEAM_A.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[*].id", containsInAnyOrder(mineSharedA.intValue())));
    }

    @Test
    @DisplayName("カルテを持たない利用者の一覧は、チーム指定の有無にかかわらず空")
    void list_userWithoutCharts_returnsEmpty() throws Exception {
        setAuth(NO_CHART_USER);
        mockMvc.perform(get("/api/v1/charts/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
        mockMvc.perform(get("/api/v1/charts/me").param("teamId", TEAM_A.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").isEmpty());
    }

    /**
     * CMP-261205-2113 AC-9〜AC-12: マイカルテ詳細 {@code ChartMyController#getMyChart}（GET /api/v1/charts/me/{id}）の
     * 自己スコープ契約。本人かつ共有済みのときだけ 200 で、写真は共有済みだけを返す。それ以外はすべて 404 CHART_001。
     * 本人はどのチームにも在籍していない（フィクスチャは memberships を作らない）ので、在籍を問わないことも同時に固定する。
     */
    @Nested
    @DisplayName("マイカルテ詳細 自己スコープ契約（ChartMyController#getMyChart）")
    class GetMyChart {

        @Test
        @DisplayName("AC-9・AC-11: 本人かつ共有済みは 200。チームに在籍していなくても見られ、写真は共有済みの 1 枚だけで署名付き URL が付く")
        void sharedOwnChart_returns200WithSharedPhotosOnly() throws Exception {
            setAuth(ME);
            mockMvc.perform(get("/api/v1/charts/me/{id}", mineSharedA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.id").value(mineSharedA.intValue()))
                    .andExpect(jsonPath("$.data.teamId").value(TEAM_A.intValue()))
                    .andExpect(jsonPath("$.data.customerUserId").value(ME.intValue()))
                    .andExpect(jsonPath("$.data.chiefComplaint").value("マイカルテ契約テスト"))
                    .andExpect(jsonPath("$.data.photos", hasSize(1)))
                    .andExpect(jsonPath("$.data.photos[0].id").value(sharedPhotoOfMineSharedA.intValue()))
                    .andExpect(jsonPath("$.data.photos[0].signedUrl", not(emptyOrNullString())))
                    // 署名したのは共有済みの写真のキーで、未共有の写真のキーは署名にすら渡さない
                    .andExpect(jsonPath("$.data.photos[0].signedUrl")
                            .value(SIGNED_URL_PREFIX + photoKey(mineSharedA, 0)))
                    // 有効期限は起きた瞬間なので Instant（UTC の ISO 8601、末尾 Z）。時刻方針どおり LocalDateTime にしない
                    .andExpect(jsonPath("$.data.photos[0].signedUrlExpiresAt",
                            matchesPattern("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?Z")))
                    .andExpect(jsonPath("$.data.photos[0].signedUrlExpiresAt",
                            new ExpiresWithinTtlMatcher(Instant.now())));
            verify(r2StorageService, never()).generateDownloadUrl(
                    eq(photoKey(mineSharedA, 1)), any(Duration.class));
        }

        @Test
        @DisplayName("M-3: 顧客向けの返却項目に、薬剤レシピ・身体チャート・カスタム項目・ピン・version・担当者 ID・セクション設定を含めない")
        void sharedOwnChart_omitsStaffOnlyFields() throws Exception {
            setAuth(ME);
            mockMvc.perform(get("/api/v1/charts/me/{id}", mineSharedA))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.data.formulas").doesNotExist())
                    .andExpect(jsonPath("$.data.bodyMarks").doesNotExist())
                    .andExpect(jsonPath("$.data.customFields").doesNotExist())
                    .andExpect(jsonPath("$.data.customFieldValues").doesNotExist())
                    .andExpect(jsonPath("$.data.isPinned").doesNotExist())
                    .andExpect(jsonPath("$.data.version").doesNotExist())
                    .andExpect(jsonPath("$.data.staffUserId").doesNotExist())
                    .andExpect(jsonPath("$.data.sectionsEnabled").doesNotExist())
                    .andExpect(jsonPath("$.data.photos[0].isSharedToCustomer").doesNotExist())
                    .andExpect(jsonPath("$.data.photos[0].originalFilename").doesNotExist());
        }

        @Test
        @DisplayName("AC-10: 本人でも未共有のカルテは 404 CHART_001")
        void unsharedOwnChart_returns404() throws Exception {
            setAuth(ME);
            expectNotFound(mineUnsharedA);
        }

        @Test
        @DisplayName("AC-10: 他人のカルテは共有済みでも 404 CHART_001（同じ URL で所有者本人なら 200）")
        void othersSharedChart_returns404() throws Exception {
            setAuth(OTHER);
            mockMvc.perform(get("/api/v1/charts/me/{id}", othersSharedA))
                    .andExpect(status().isOk());
            setAuth(ME);
            expectNotFound(othersSharedA);
            expectNotFound(othersSharedUnrelated);
            expectNotFound(othersUnsharedA);
        }

        @Test
        @DisplayName("AC-10: 存在しない ID・削除済みのカルテは 404 CHART_001")
        void missingOrDeletedChart_returns404() throws Exception {
            setAuth(ME);
            expectNotFound(999_999_999L);
            expectNotFound(mineSharedDeleted);
        }

        private void expectNotFound(Long chartId) throws Exception {
            mockMvc.perform(get("/api/v1/charts/me/{id}", chartId))
                    .andExpect(status().isNotFound())
                    .andExpect(jsonPath("$.error.code").value("CHART_001"))
                    .andExpect(jsonPath("$.data").doesNotExist());
        }
    }

    @Test
    @DisplayName("AC-12: マイカルテ一覧の写真件数は共有済みの写真だけを数える（未共有の写真の存在を漏らさない）")
    void list_photoCountCountsSharedPhotosOnly() throws Exception {
        setAuth(ME);
        mockMvc.perform(get("/api/v1/charts/me").param("teamId", TEAM_A.toString()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(mineSharedA.intValue()))
                .andExpect(jsonPath("$.data[0].photoCount").value(1));
        // 確認: 写真は実際に 2 枚ある（未共有を含む）。
        org.assertj.core.api.Assertions.assertThat(chartPhotoRepository.countByChartRecordId(mineSharedA)).isEqualTo(2L);
        org.assertj.core.api.Assertions.assertThat(unsharedPhotoOfMineSharedA).isNotNull();
    }

    private Long persistPhoto(Long chartId, boolean shared, int sortOrder) {
        return chartPhotoRepository.save(ChartPhotoEntity.builder()
                .chartRecordId(chartId)
                .photoType("BEFORE")
                .s3Key(photoKey(chartId, sortOrder))
                .originalFilename("my-chart-" + sortOrder + ".jpg")
                .fileSizeBytes(1000)
                .contentType("image/jpeg")
                .sortOrder(sortOrder)
                .isSharedToCustomer(shared)
                .build()).getId();
    }

    private static String photoKey(Long chartId, int sortOrder) {
        return "charts/test/my-chart-" + chartId + "-" + sortOrder + ".jpg";
    }

    private Long persistChart(Long customerUserId, Long teamId, boolean shared) {
        return chartRecordRepository.save(ChartRecordEntity.builder()
                .teamId(teamId)
                .customerUserId(customerUserId)
                .staffUserId(STAFF)
                .visitDate(LocalDate.now())
                .chiefComplaint("マイカルテ契約テスト")
                .isSharedToCustomer(shared)
                .build()).getId();
    }

    private void setAuth(Long userId) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(userId.toString(), null, List.of()));
    }

    /**
     * 署名 URL の有効期限が「要求した瞬間から 15 分前後先」の瞬間を指すことを確かめる。
     * 壁時計の取り違え（JST を UTC と読む等）は 9 時間ずれとして表に出るため、ここで捕まる。
     */
    private static final class ExpiresWithinTtlMatcher extends TypeSafeMatcher<String> {

        private final Instant requestedAt;

        private ExpiresWithinTtlMatcher(Instant requestedAt) {
            this.requestedAt = requestedAt;
        }

        @Override
        protected boolean matchesSafely(String value) {
            Duration ahead = Duration.between(requestedAt, Instant.parse(value));
            return !ahead.minusMinutes(14).isNegative() && ahead.compareTo(Duration.ofMinutes(16)) <= 0;
        }

        @Override
        public void describeTo(Description description) {
            description.appendText("要求時刻 " + requestedAt + " から 14〜16 分後の瞬間");
        }
    }
}
