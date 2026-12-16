package com.mannschaft.app.chart;

import com.mannschaft.app.chart.dto.ChartRecordResponse;
import com.mannschaft.app.chart.dto.CreateChartRecordRequest;
import com.mannschaft.app.chart.entity.ChartPhotoEntity;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.entity.ChartRecordTemplateEntity;
import com.mannschaft.app.chart.repository.ChartBodyMarkRepository;
import com.mannschaft.app.chart.repository.ChartCustomFieldRepository;
import com.mannschaft.app.chart.repository.ChartCustomValueRepository;
import com.mannschaft.app.chart.repository.ChartFormulaRepository;
import com.mannschaft.app.chart.repository.ChartPhotoRepository;
import com.mannschaft.app.chart.repository.ChartRecordRepository;
import com.mannschaft.app.chart.repository.ChartRecordTemplateRepository;
import com.mannschaft.app.chart.repository.ChartSectionSettingRepository;
import com.mannschaft.app.chart.service.ChartRecordService;
import com.mannschaft.app.chart.dto.CopyChartRequest;
import com.mannschaft.app.chart.dto.UpdateChartRecordRequest;
import com.mannschaft.app.chart.service.ChartAccessAuthorizer;
import com.mannschaft.app.chart.service.ChartResponseBuilder;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.supportaccess.context.SupportAccessContext;
import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import org.springframework.data.domain.PageRequest;

import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
@DisplayName("ChartRecordService 単体テスト")
class ChartRecordServiceTest {

    @Mock private ChartRecordRepository recordRepository;
    @Mock private ChartCustomValueRepository customValueRepository;
    @Mock private ChartCustomFieldRepository customFieldRepository;
    @Mock private ChartPhotoRepository photoRepository;
    @Mock private ChartFormulaRepository formulaRepository;
    @Mock private ChartBodyMarkRepository bodyMarkRepository;
    @Mock private ChartSectionSettingRepository sectionSettingRepository;
    @Mock private ChartRecordTemplateRepository recordTemplateRepository;
    @Mock private ChartMapper chartMapper;
    @Mock private ChartPhotoUrlProvider photoUrlProvider;
    @Mock private NameResolverService nameResolverService;
    @Mock private StorageService storageService;
    @Mock private ChartAccessAuthorizer chartAccessAuthorizer;

    @InjectMocks
    private ChartRecordService service;

    @org.junit.jupiter.api.BeforeEach
    void 応答組立を接続する() {
        ChartResponseBuilder builder = new ChartResponseBuilder(sectionSettingRepository, customValueRepository,
                customFieldRepository, photoRepository, formulaRepository, bodyMarkRepository, chartMapper,
                photoUrlProvider, nameResolverService);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "responseBuilder", builder);
    }

    private static final Long TEAM_ID = 1L;
    private static final Long CHART_ID = 10L;
    private static final Long USER_ID = 100L;

    @Nested
    @DisplayName("getChart")
    class GetChart {
        @Test
        @DisplayName("異常系: カルテ不在でCHART_001例外")
        void 取得_不在_例外() {
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.empty());
            assertThatThrownBy(() -> service.getChart(TEAM_ID, CHART_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CHART_001"));
        }

        private ChartRecordEntity stubChartWithPhoto() {
            ChartRecordEntity entity = ChartRecordEntity.builder()
                    .teamId(TEAM_ID).customerUserId(USER_ID).visitDate(LocalDate.now()).isSharedToCustomer(true).build();
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(entity));
            given(sectionSettingRepository.findByTeamId(TEAM_ID)).willReturn(List.of());
            given(customValueRepository.findByChartRecordId(any())).willReturn(List.of());
            given(photoRepository.findByChartRecordIdOrderBySortOrder(any())).willReturn(List.of(
                    ChartPhotoEntity.builder().chartRecordId(CHART_ID).photoType("BEFORE")
                            .s3Key("photos/test.jpg").originalFilename("test.jpg")
                            .fileSizeBytes(1024).contentType("image/jpeg").isSharedToCustomer(true).build()));
            given(formulaRepository.findByChartRecordIdOrderBySortOrder(any())).willReturn(List.of());
            given(bodyMarkRepository.findByChartRecordId(any())).willReturn(List.of());
            return entity;
        }

        @Test
        @DisplayName("F10.9 代理中_署名URLなし_本文あり: 写真の署名URLは作らず null で渡し、本文（カルテ）は返す")
        void 代理中_署名URLなし_本文あり() {
            stubChartWithPhoto();
            ChartRecordResponse body = new ChartRecordResponse(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null);
            given(chartMapper.toChartRecordResponse(any(), any(), any(), any(), any(), any(), any(), any())).willReturn(body);
            SupportAccessContextHolder.set(new SupportAccessContext(
                    java.util.UUID.randomUUID(), 1L, USER_ID, java.time.Instant.now().plusSeconds(600)));
            try {
                ChartRecordResponse result = service.getChart(TEAM_ID, CHART_ID, USER_ID);
                assertThat(result).isSameAs(body);
            } finally {
                SupportAccessContextHolder.clear();
            }
            verify(chartMapper).toPhotoResponse(any(), org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.isNull());
            verify(photoUrlProvider, org.mockito.Mockito.never()).generateSignedUrl(any());
        }

        @Test
        @DisplayName("代理でないときは従来どおり署名URLを発行する")
        void 通常_署名URLあり() {
            stubChartWithPhoto();
            given(photoUrlProvider.generateSignedUrl("photos/test.jpg")).willReturn("https://signed.example/p");
            given(chartMapper.toChartRecordResponse(any(), any(), any(), any(), any(), any(), any(), any()))
                    .willReturn(new ChartRecordResponse(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null));
            service.getChart(TEAM_ID, CHART_ID, USER_ID);
            verify(chartMapper).toPhotoResponse(any(), org.mockito.ArgumentMatchers.eq("https://signed.example/p"), any());
        }
    }

    /**
     * CMP-260907-0001（写真は認可後にだけ署名する）× CMP-261205-2113（チームのカルテ経路は管理者だけ）。
     * 顧客本人の閲覧は GET /api/v1/charts/me/{id}（ChartMyFacade）へ移ったため、チームの経路では本人でも 403 で、署名しない。
     * 本人に共有済みの写真だけを署名する検証は ChartMyFacadeTest が持つ。
     */
    @Nested
    @DisplayName("写真の閲覧境界")
    class PhotoAccess {
        private ChartRecordEntity chart(Long customerId, boolean shared) {
            ChartRecordEntity record = ChartRecordEntity.builder().teamId(TEAM_ID)
                    .customerUserId(customerId).visitDate(LocalDate.now()).isSharedToCustomer(shared).build();
            org.springframework.test.util.ReflectionTestUtils.setField(record, "id", CHART_ID);
            return record;
        }

        private ChartPhotoEntity photo(String key, boolean shared) {
            return ChartPhotoEntity.builder().chartRecordId(CHART_ID).photoType("BEFORE")
                    .s3Key(key).isSharedToCustomer(shared).build();
        }

        private void denyManage() {
            willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .given(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);
        }

        @Test
        @DisplayName("管理権限のない別顧客は詳細を拒否され、署名されない")
        void 別顧客は詳細を拒否される() {
            denyManage();

            assertThatThrownBy(() -> service.getChart(TEAM_ID, CHART_ID, USER_ID))
                    .isInstanceOf(BusinessException.class);
            verify(photoUrlProvider, never()).generateSignedUrl(any());
        }

        @Test
        @DisplayName("管理権限のない本人もチームの経路では拒否され、共有写真であっても署名されない")
        void 本人もチーム経路では署名されない() {
            denyManage();

            assertThatThrownBy(() -> service.getChart(TEAM_ID, CHART_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            verify(photoUrlProvider, never()).generateSignedUrl(any());
            verify(photoUrlProvider, never()).getExpiresAt();
        }

        @Test
        @DisplayName("管理権限者は共有状態に関係なく写真を閲覧できる（期限は署名より先に取る）")
        void 管理権限者は全写真を閲覧できる() {
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(chart(200L, false)));
            given(photoRepository.findByChartRecordIdOrderBySortOrder(CHART_ID))
                    .willReturn(List.of(photo("shared", true), photo("private", false)));
            service.getChart(TEAM_ID, CHART_ID, USER_ID);
            InOrder order = inOrder(chartAccessAuthorizer, photoUrlProvider);
            order.verify(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);
            order.verify(photoUrlProvider).getExpiresAt();
            order.verify(photoUrlProvider).generateSignedUrl("shared");
            verify(photoUrlProvider).generateSignedUrl("private");
        }

        @Test
        @DisplayName("写真がなければ署名しない")
        void 写真がなければ署名しない() {
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(chart(USER_ID, true)));
            service.getChart(TEAM_ID, CHART_ID, USER_ID);
            verify(photoUrlProvider, never()).generateSignedUrl(any());
        }

        @Test
        @DisplayName("管理権限のない本人はPDFと写真バイトを取得できない")
        void 本人はPDFの写真バイトを取得できない() {
            denyManage();
            assertThatThrownBy(() -> service.getChartForPdf(TEAM_ID, CHART_ID, USER_ID))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.getPhotoBase64List(TEAM_ID, CHART_ID, USER_ID))
                    .isInstanceOf(BusinessException.class);
            verify(storageService, never()).download(any());
            verify(photoUrlProvider, never()).generateSignedUrl(any());
        }

        @Test
        @DisplayName("管理権限のない本人の非共有カルテは拒否され、署名されない")
        void 非共有の本人カルテは拒否される() {
            denyManage();

            assertThatThrownBy(() -> service.getChart(TEAM_ID, CHART_ID, USER_ID))
                    .isInstanceOf(BusinessException.class);
            verify(photoUrlProvider, never()).generateSignedUrl(any());
        }
    }

    @Nested
    @DisplayName("createChart")
    class CreateChart {
        @Test
        @DisplayName("正常系: テンプレート適用付きカルテが作成される")
        void 作成_テンプレート適用_保存() {
            CreateChartRecordRequest request = new CreateChartRecordRequest(
                    USER_ID, USER_ID, LocalDate.now(), null, null, null, null, null, null, 5L, null);
            ChartRecordTemplateEntity template = ChartRecordTemplateEntity.builder()
                    .teamId(TEAM_ID).templateName("テスト")
                    .chiefComplaint("テンプレ主訴").treatmentNote("テンプレ施術").build();
            given(recordTemplateRepository.findByIdAndTeamId(5L, TEAM_ID)).willReturn(Optional.of(template));
            ChartRecordEntity saved = ChartRecordEntity.builder()
                    .teamId(TEAM_ID).customerUserId(USER_ID).visitDate(LocalDate.now()).build();
            given(recordRepository.save(any())).willReturn(saved);
            given(sectionSettingRepository.findByTeamId(TEAM_ID)).willReturn(List.of());
            given(customValueRepository.findByChartRecordId(any())).willReturn(List.of());
            given(photoRepository.findByChartRecordIdOrderBySortOrder(any())).willReturn(List.of());
            given(formulaRepository.findByChartRecordIdOrderBySortOrder(any())).willReturn(List.of());
            given(bodyMarkRepository.findByChartRecordId(any())).willReturn(List.of());
            given(chartMapper.toChartRecordResponse(any(), any(), any(), any(), any(), any(), any(), any()))
                    .willReturn(new ChartRecordResponse(null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null));

            ChartRecordResponse result = service.createChart(TEAM_ID, USER_ID, request);
            assertThat(result).isNotNull();
        }
    }

    @Nested
    @DisplayName("deleteChart")
    class DeleteChart {
        @Test
        @DisplayName("正常系: カルテが論理削除される")
        void 削除_正常_論理削除() {
            ChartRecordEntity entity = ChartRecordEntity.builder()
                    .teamId(TEAM_ID).customerUserId(USER_ID).visitDate(LocalDate.now()).build();
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(entity));
            service.deleteChart(TEAM_ID, CHART_ID, USER_ID);
            verify(recordRepository).save(entity);
        }
    }

    @Nested
    @DisplayName("getPhotoBase64List")
    class GetPhotoBase64List {
        @org.junit.jupiter.api.BeforeEach
        void 管理者のカルテを用意する() {
            // 管理者（chartAccessAuthorizer の requireManage が通る）のカルテ
            ChartRecordEntity record = ChartRecordEntity.builder().teamId(TEAM_ID).build();
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(record));
        }
        @Test
        @DisplayName("正常系: 写真がBase64変換されたリストで返る")
        void 写真あり_Base64リスト返却() {
            ChartPhotoEntity photo = ChartPhotoEntity.builder()
                    .chartRecordId(CHART_ID).photoType("BEFORE")
                    .s3Key("photos/test.jpg").originalFilename("test.jpg")
                    .fileSizeBytes(1024).contentType("image/jpeg")
                    .note("施術前").build();
            given(photoRepository.findByChartRecordIdOrderBySortOrder(CHART_ID))
                    .willReturn(List.of(photo));
            given(storageService.download("photos/test.jpg"))
                    .willReturn(new byte[]{1, 2, 3});

            List<Map<String, String>> result = service.getPhotoBase64List(TEAM_ID, CHART_ID, USER_ID);

            assertThat(result).hasSize(1);
            assertThat(result.get(0).get("contentType")).isEqualTo("image/jpeg");
            assertThat(result.get(0).get("base64Data")).isEqualTo(Base64.getEncoder().encodeToString(new byte[]{1, 2, 3}));
            assertThat(result.get(0).get("originalFilename")).isEqualTo("test.jpg");
            assertThat(result.get(0).get("photoType")).isEqualTo("BEFORE");
            assertThat(result.get(0).get("note")).isEqualTo("施術前");
        }

        @Test
        @DisplayName("正常系: 写真なしで空リスト")
        void 写真なし_空リスト() {
            given(photoRepository.findByChartRecordIdOrderBySortOrder(CHART_ID))
                    .willReturn(List.of());

            List<Map<String, String>> result = service.getPhotoBase64List(TEAM_ID, CHART_ID, USER_ID);

            assertThat(result).isEmpty();
        }

        @Test
        @DisplayName("異常系: S3ダウンロード失敗時はスキップされる")
        void ダウンロード失敗_スキップ() {
            ChartPhotoEntity photo = ChartPhotoEntity.builder()
                    .chartRecordId(CHART_ID).photoType("AFTER")
                    .s3Key("photos/broken.jpg").originalFilename("broken.jpg")
                    .fileSizeBytes(500).contentType("image/jpeg").build();
            given(photoRepository.findByChartRecordIdOrderBySortOrder(CHART_ID))
                    .willReturn(List.of(photo));
            given(storageService.download("photos/broken.jpg"))
                    .willThrow(new RuntimeException("S3 error"));

            List<Map<String, String>> result = service.getPhotoBase64List(TEAM_ID, CHART_ID, USER_ID);

            assertThat(result).isEmpty();
        }
    }

    @Nested
    @DisplayName("updatePinStatus")
    class UpdatePinStatus {
        @Test
        @DisplayName("異常系: ピン留め上限超過でCHART_016例外")
        void ピン留め_上限超過_例外() {
            ChartRecordEntity entity = ChartRecordEntity.builder()
                    .teamId(TEAM_ID).customerUserId(USER_ID).visitDate(LocalDate.now()).build();
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(entity));
            given(recordRepository.countByTeamIdAndCustomerUserIdAndIsPinnedTrue(TEAM_ID, USER_ID)).willReturn(5L);

            assertThatThrownBy(() -> service.updatePinStatus(TEAM_ID, CHART_ID, USER_ID, true))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CHART_016"));
        }
    }

    /**
     * CMP-261205-2113 AC-3・AC-4・AC-13: 管理経路は path の teamId で先に認可し、拒否なら一切リポジトリを引かない
     * （管理者でない人に 403 と 404 の差でカルテの有無を漏らさない）。
     */
    @Nested
    @DisplayName("管理経路の認可（CMP-261205-2113）")
    class ManageAuthorization {

        private void denyManage() {
            willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .given(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);
        }

        private void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
            assertThatThrownBy(call)
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            verifyNoInteractions(recordRepository, photoRepository, customValueRepository, formulaRepository,
                    bodyMarkRepository, sectionSettingRepository, recordTemplateRepository, nameResolverService,
                    photoUrlProvider, storageService);
        }

        @Test
        @DisplayName("一覧: 管理権限が無ければ 403 で、カルテを引かない")
        void 一覧_拒否() {
            denyManage();
            assertForbidden(() -> service.listCharts(TEAM_ID, USER_ID, null, null, null, null, null, null,
                    PageRequest.of(0, 20)));
        }

        @Test
        @DisplayName("詳細: 存在しない ID でも管理権限が無ければ 404 ではなく 403（有無を漏らさない）")
        void 詳細_拒否_存在を漏らさない() {
            denyManage();
            assertForbidden(() -> service.getChart(TEAM_ID, CHART_ID, USER_ID));
        }

        @Test
        @DisplayName("PDF: 管理権限が無ければ 403 で、カルテを引かない")
        void PDF_拒否() {
            denyManage();
            assertForbidden(() -> service.getChartForPdf(TEAM_ID, CHART_ID, USER_ID));
        }

        @Test
        @DisplayName("顧客別一覧: 管理権限が無ければ 403 で、カルテを引かない")
        void 顧客別一覧_拒否() {
            denyManage();
            assertForbidden(() -> service.listCustomerCharts(TEAM_ID, 200L, USER_ID, PageRequest.of(0, 20)));
        }

        @Test
        @DisplayName("作成: 管理権限が無ければ 403 で、保存しない")
        void 作成_拒否() {
            denyManage();
            assertForbidden(() -> service.createChart(TEAM_ID, USER_ID, new CreateChartRecordRequest(
                    200L, USER_ID, LocalDate.now(), null, null, null, null, null, null, null, null)));
        }

        @Test
        @DisplayName("更新: 管理権限が無ければ 403 で、カルテを引かない")
        void 更新_拒否() {
            denyManage();
            assertForbidden(() -> service.updateChart(TEAM_ID, CHART_ID, USER_ID,
                    new UpdateChartRecordRequest(null, null, null, null, null, null, null, 0L, null)));
        }

        @Test
        @DisplayName("コピー: 管理権限が無ければ 403 で、コピー元の内容を返さない")
        void コピー_拒否() {
            denyManage();
            assertForbidden(() -> service.copyChart(TEAM_ID, CHART_ID, USER_ID, new CopyChartRequest(null, null)));
        }

        @Test
        @DisplayName("削除・共有・ピン: 管理権限が無ければ 403 で、カルテを引かない")
        void 削除共有ピン_拒否() {
            denyManage();
            assertForbidden(() -> service.deleteChart(TEAM_ID, CHART_ID, USER_ID));
            assertForbidden(() -> service.updateShareStatus(TEAM_ID, CHART_ID, USER_ID, true));
            assertForbidden(() -> service.updatePinStatus(TEAM_ID, CHART_ID, USER_ID, true));
        }

        @Test
        @DisplayName("詳細: 認可を通ってから path の teamId でカルテを引く（判定→取得の順）")
        void 詳細_認可してから取得() {
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.empty());
            assertThatThrownBy(() -> service.getChart(TEAM_ID, CHART_ID, USER_ID))
                    .isInstanceOf(BusinessException.class);
            InOrder order = inOrder(chartAccessAuthorizer, recordRepository);
            order.verify(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);
            order.verify(recordRepository).findByIdAndTeamId(CHART_ID, TEAM_ID);
        }
    }

    /**
     * CMP-261205-2114: カルテの顧客はチームに在籍する有効な正式メンバーに限る（作成・コピー）。
     * 判定の順序は、作成が「管理権限 → 顧客 → テンプレートの 404」、コピーが「管理権限 → 元カルテの 404 → 顧客」。
     * 顧客の検証に落ちたら 422 CHART_015 で、何も保存しない。
     */
    @Nested
    @DisplayName("顧客の在籍検証（CMP-261205-2114）")
    class CustomerMembership {

        private static final Long CUSTOMER_ID = 200L;

        private void rejectCustomer(Long customerUserId) {
            willThrow(new BusinessException(ChartErrorCode.CUSTOMER_NOT_IN_TEAM))
                    .given(chartAccessAuthorizer).requireCustomerInTeam(customerUserId, TEAM_ID);
        }

        private void assertCustomerNotInTeam(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
            assertThatThrownBy(call)
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ChartErrorCode.CUSTOMER_NOT_IN_TEAM));
            verify(recordRepository, never()).save(any());
            verifyNoInteractions(customValueRepository, formulaRepository);
        }

        @Test
        @DisplayName("作成: 管理権限 → 顧客の検証の順に判定し、顧客が在籍していなければ 422 で保存しない（テンプレートも引かない）")
        void 作成_顧客が在籍していない_422_保存しない() {
            rejectCustomer(CUSTOMER_ID);

            assertCustomerNotInTeam(() -> service.createChart(TEAM_ID, USER_ID, new CreateChartRecordRequest(
                    CUSTOMER_ID, USER_ID, LocalDate.now(), null, null, null, null, null, null, 5L, null)));

            InOrder order = inOrder(chartAccessAuthorizer);
            order.verify(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);
            order.verify(chartAccessAuthorizer).requireCustomerInTeam(CUSTOMER_ID, TEAM_ID);
            verifyNoInteractions(recordTemplateRepository);
        }

        @Test
        @DisplayName("作成: 管理権限が無ければ 403 が先で、顧客の検証まで進まない")
        void 作成_管理権限なし_顧客検証なし() {
            willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .given(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);

            assertThatThrownBy(() -> service.createChart(TEAM_ID, USER_ID, new CreateChartRecordRequest(
                    CUSTOMER_ID, USER_ID, LocalDate.now(), null, null, null, null, null, null, null, null)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            verify(chartAccessAuthorizer, never()).requireCustomerInTeam(any(), any());
        }

        @Test
        @DisplayName("作成: 顧客の検証を通ってからテンプレートを引く（存在しないテンプレートは顧客の検証の後に 404）")
        void 作成_顧客検証の後にテンプレート() {
            given(recordTemplateRepository.findByIdAndTeamId(5L, TEAM_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.createChart(TEAM_ID, USER_ID, new CreateChartRecordRequest(
                    CUSTOMER_ID, USER_ID, LocalDate.now(), null, null, null, null, null, null, 5L, null)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ChartErrorCode.RECORD_TEMPLATE_NOT_FOUND));

            InOrder order = inOrder(chartAccessAuthorizer, recordTemplateRepository);
            order.verify(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);
            order.verify(chartAccessAuthorizer).requireCustomerInTeam(CUSTOMER_ID, TEAM_ID);
            order.verify(recordTemplateRepository).findByIdAndTeamId(5L, TEAM_ID);
            verify(recordRepository, never()).save(any());
        }

        @Test
        @DisplayName("コピー: 管理権限 → 元カルテの取得 → 元カルテの顧客の検証の順。顧客が在籍していなければ 422 で保存しない")
        void コピー_元の顧客が在籍していない_422_保存しない() {
            ChartRecordEntity source = ChartRecordEntity.builder()
                    .teamId(TEAM_ID).customerUserId(CUSTOMER_ID).visitDate(LocalDate.now()).build();
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(source));
            rejectCustomer(CUSTOMER_ID);

            assertCustomerNotInTeam(() -> service.copyChart(TEAM_ID, CHART_ID, USER_ID, new CopyChartRequest(null, null)));

            InOrder order = inOrder(chartAccessAuthorizer, recordRepository);
            order.verify(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);
            order.verify(recordRepository).findByIdAndTeamId(CHART_ID, TEAM_ID);
            order.verify(chartAccessAuthorizer).requireCustomerInTeam(CUSTOMER_ID, TEAM_ID);
        }

        @Test
        @DisplayName("コピー: 元カルテの顧客が NULL（匿名化済み）でも検証にかけ、422 で保存しない")
        void コピー_元の顧客がnull_422() {
            ChartRecordEntity source = ChartRecordEntity.builder()
                    .teamId(TEAM_ID).customerUserId(null).visitDate(LocalDate.now()).build();
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(source));
            rejectCustomer(null);

            assertCustomerNotInTeam(() -> service.copyChart(TEAM_ID, CHART_ID, USER_ID, new CopyChartRequest(null, null)));
            verify(chartAccessAuthorizer).requireCustomerInTeam(null, TEAM_ID);
        }

        @Test
        @DisplayName("コピー: 元カルテが無ければ 404 が先で、顧客の検証まで進まない")
        void コピー_元カルテなし_404が先() {
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.copyChart(TEAM_ID, CHART_ID, USER_ID, new CopyChartRequest(null, null)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ChartErrorCode.CHART_NOT_FOUND));
            verify(chartAccessAuthorizer, never()).requireCustomerInTeam(any(), any());
        }
    }

    /**
     * CMP-261206-1753: カルテの担当者はチームの管理者として在籍する有効な利用者に限る（作成・更新・コピー）。
     * 判定の順序は、作成が「管理権限 → 顧客 → 担当者 → テンプレートの 404」、更新が「管理権限 → カルテの 404 →
     * 担当者（変えたときだけ）」、コピーが「管理権限 → 元カルテの 404 → 顧客 → 担当者」。
     * 担当者の検証に落ちたら 422 CHART_022 で、何も保存しない。null（担当者なし）は検証を素通りする（門側で判定）。
     */
    @Nested
    @DisplayName("担当者の在籍検証（CMP-261206-1753）")
    class StaffMembership {

        private static final Long CUSTOMER_ID = 200L;
        private static final Long STAFF_ID = 300L;
        private static final Long OTHER_STAFF_ID = 301L;

        private void rejectStaff(Long staffUserId) {
            willThrow(new BusinessException(ChartErrorCode.STAFF_NOT_IN_TEAM))
                    .given(chartAccessAuthorizer).requireStaffInTeam(staffUserId, TEAM_ID);
        }

        private void saveReturnsArgument() {
            given(recordRepository.save(any())).willAnswer(inv -> inv.getArgument(0));
        }

        private void assertStaffNotInTeam(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
            assertThatThrownBy(call)
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ChartErrorCode.STAFF_NOT_IN_TEAM));
            verify(recordRepository, never()).save(any());
            verifyNoInteractions(customValueRepository, formulaRepository);
        }

        private ChartRecordEntity existing(Long staffUserId) {
            ChartRecordEntity entity = ChartRecordEntity.builder()
                    .teamId(TEAM_ID).customerUserId(CUSTOMER_ID).staffUserId(staffUserId)
                    .visitDate(LocalDate.now()).build();
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(entity));
            return entity;
        }

        private UpdateChartRecordRequest updateWithStaff(Long staffUserId) {
            return new UpdateChartRecordRequest(staffUserId, LocalDate.now(), "更新後", null, null, null, null, 0L, null);
        }

        // ─── 作成 ───

        @Test
        @DisplayName("作成: 管理権限 → 顧客 → 担当者の順に判定し、担当者が不正なら 422 で保存しない（テンプレートも引かない）")
        void 作成_担当者が不正_422_保存しない() {
            rejectStaff(STAFF_ID);

            assertStaffNotInTeam(() -> service.createChart(TEAM_ID, USER_ID, new CreateChartRecordRequest(
                    CUSTOMER_ID, STAFF_ID, LocalDate.now(), null, null, null, null, null, null, 5L, null)));

            InOrder order = inOrder(chartAccessAuthorizer);
            order.verify(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);
            order.verify(chartAccessAuthorizer).requireCustomerInTeam(CUSTOMER_ID, TEAM_ID);
            order.verify(chartAccessAuthorizer).requireStaffInTeam(STAFF_ID, TEAM_ID);
            verifyNoInteractions(recordTemplateRepository);
        }

        @Test
        @DisplayName("作成: 担当者が正しければ、その担当者で保存する")
        void 作成_担当者が正しい_保存() {
            saveReturnsArgument();

            service.createChart(TEAM_ID, USER_ID, new CreateChartRecordRequest(
                    CUSTOMER_ID, STAFF_ID, LocalDate.now(), null, null, null, null, null, null, null, null));

            verify(chartAccessAuthorizer).requireStaffInTeam(STAFF_ID, TEAM_ID);
            verify(recordRepository).save(org.mockito.ArgumentMatchers.argThat(
                    (ChartRecordEntity e) -> STAFF_ID.equals(e.getStaffUserId())));
        }

        @Test
        @DisplayName("作成: 顧客と担当者が両方とも不正なら顧客の 422 CHART_015 が先で、担当者の検証まで進まない")
        void 作成_顧客と担当者が不正_顧客が先() {
            willThrow(new BusinessException(ChartErrorCode.CUSTOMER_NOT_IN_TEAM))
                    .given(chartAccessAuthorizer).requireCustomerInTeam(CUSTOMER_ID, TEAM_ID);

            assertThatThrownBy(() -> service.createChart(TEAM_ID, USER_ID, new CreateChartRecordRequest(
                    CUSTOMER_ID, STAFF_ID, LocalDate.now(), null, null, null, null, null, null, null, null)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ChartErrorCode.CUSTOMER_NOT_IN_TEAM));
            verify(chartAccessAuthorizer, never()).requireStaffInTeam(any(), any());
            verify(recordRepository, never()).save(any());
        }

        @Test
        @DisplayName("作成: 担当者の検証を通ってからテンプレートを引く（存在しないテンプレートは担当者の検証の後に 404）")
        void 作成_担当者検証の後にテンプレート() {
            given(recordTemplateRepository.findByIdAndTeamId(5L, TEAM_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.createChart(TEAM_ID, USER_ID, new CreateChartRecordRequest(
                    CUSTOMER_ID, STAFF_ID, LocalDate.now(), null, null, null, null, null, null, 5L, null)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ChartErrorCode.RECORD_TEMPLATE_NOT_FOUND));

            InOrder order = inOrder(chartAccessAuthorizer, recordTemplateRepository);
            order.verify(chartAccessAuthorizer).requireStaffInTeam(STAFF_ID, TEAM_ID);
            order.verify(recordTemplateRepository).findByIdAndTeamId(5L, TEAM_ID);
        }

        @Test
        @DisplayName("作成: 管理権限が無ければ 403 が先で、担当者の検証まで進まない")
        void 作成_管理権限なし_担当者検証なし() {
            willThrow(new BusinessException(CommonErrorCode.COMMON_002))
                    .given(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);

            assertThatThrownBy(() -> service.createChart(TEAM_ID, USER_ID, new CreateChartRecordRequest(
                    CUSTOMER_ID, STAFF_ID, LocalDate.now(), null, null, null, null, null, null, null, null)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(CommonErrorCode.COMMON_002));
            verify(chartAccessAuthorizer, never()).requireStaffInTeam(any(), any());
        }

        // ─── 更新 ───

        @Test
        @DisplayName("更新: 担当者を変えたときは 管理権限 → カルテの取得 → 担当者 の順に判定し、不正なら 422 で担当者を変えない")
        void 更新_担当者を不正な人に変える_422() {
            ChartRecordEntity entity = existing(STAFF_ID);
            rejectStaff(OTHER_STAFF_ID);

            assertStaffNotInTeam(() -> service.updateChart(TEAM_ID, CHART_ID, USER_ID, updateWithStaff(OTHER_STAFF_ID)));

            InOrder order = inOrder(chartAccessAuthorizer, recordRepository);
            order.verify(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);
            order.verify(recordRepository).findByIdAndTeamId(CHART_ID, TEAM_ID);
            order.verify(chartAccessAuthorizer).requireStaffInTeam(OTHER_STAFF_ID, TEAM_ID);
            assertThat(entity.getStaffUserId()).isEqualTo(STAFF_ID);
            assertThat(entity.getChiefComplaint()).isNull();
        }

        @Test
        @DisplayName("更新: 担当者を正しい人に変えれば、検証して保存する")
        void 更新_担当者を正しい人に変える_保存() {
            ChartRecordEntity entity = existing(STAFF_ID);
            saveReturnsArgument();

            service.updateChart(TEAM_ID, CHART_ID, USER_ID, updateWithStaff(OTHER_STAFF_ID));

            verify(chartAccessAuthorizer).requireStaffInTeam(OTHER_STAFF_ID, TEAM_ID);
            assertThat(entity.getStaffUserId()).isEqualTo(OTHER_STAFF_ID);
        }

        @Test
        @DisplayName("更新: 担当者なしから担当者を付けるときも検証する")
        void 更新_nullから担当者を付ける_検証() {
            existing(null);
            rejectStaff(STAFF_ID);

            assertStaffNotInTeam(() -> service.updateChart(TEAM_ID, CHART_ID, USER_ID, updateWithStaff(STAFF_ID)));
            verify(chartAccessAuthorizer).requireStaffInTeam(STAFF_ID, TEAM_ID);
        }

        @Test
        @DisplayName("更新: 担当者を変えずに送っても毎回検証し、今は担当者になれない人なら 422 で行を変えない（CMP-261207-0105）")
        void 更新_担当者を変えない_不正なら422() {
            ChartRecordEntity entity = existing(STAFF_ID);
            rejectStaff(STAFF_ID);

            assertStaffNotInTeam(() -> service.updateChart(TEAM_ID, CHART_ID, USER_ID, updateWithStaff(STAFF_ID)));

            verify(chartAccessAuthorizer).requireStaffInTeam(STAFF_ID, TEAM_ID);
            verify(recordRepository, never()).save(any());
            assertThat(entity.getStaffUserId()).isEqualTo(STAFF_ID);
            assertThat(entity.getChiefComplaint()).isNull();
        }

        @Test
        @DisplayName("更新: 担当者を変えずに送り、今も担当者になれる人なら検証して保存する（CMP-261207-0105）")
        void 更新_担当者を変えない_正しければ保存() {
            ChartRecordEntity entity = existing(STAFF_ID);
            saveReturnsArgument();

            service.updateChart(TEAM_ID, CHART_ID, USER_ID, updateWithStaff(STAFF_ID));

            verify(chartAccessAuthorizer).requireStaffInTeam(STAFF_ID, TEAM_ID);
            assertThat(entity.getStaffUserId()).isEqualTo(STAFF_ID);
            assertThat(entity.getChiefComplaint()).isEqualTo("更新後");
        }

        @Test
        @DisplayName("更新: 担当者を null（担当者なし）にするときは null のまま検証へ渡し（照会せずに通る）、担当者を外す")
        void 更新_担当者をnullにする_通す() {
            ChartRecordEntity entity = existing(STAFF_ID);
            saveReturnsArgument();

            service.updateChart(TEAM_ID, CHART_ID, USER_ID, updateWithStaff(null));

            verify(chartAccessAuthorizer).requireStaffInTeam(null, TEAM_ID);
            assertThat(entity.getStaffUserId()).isNull();
        }

        @Test
        @DisplayName("更新: カルテが無ければ 404 が先で、担当者の検証まで進まない")
        void 更新_カルテなし_404が先() {
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.empty());

            assertThatThrownBy(() -> service.updateChart(TEAM_ID, CHART_ID, USER_ID, updateWithStaff(OTHER_STAFF_ID)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ChartErrorCode.CHART_NOT_FOUND));
            verify(chartAccessAuthorizer, never()).requireStaffInTeam(any(), any());
        }

        // ─── コピー ───

        @Test
        @DisplayName("コピー: 管理権限 → 元カルテ → 顧客 → 担当者の順。担当者が不正なら 422 で保存しない")
        void コピー_担当者が不正_422_保存しない() {
            existing(null);
            rejectStaff(STAFF_ID);

            assertStaffNotInTeam(() -> service.copyChart(TEAM_ID, CHART_ID, USER_ID, new CopyChartRequest(null, STAFF_ID)));

            InOrder order = inOrder(chartAccessAuthorizer, recordRepository);
            order.verify(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);
            order.verify(recordRepository).findByIdAndTeamId(CHART_ID, TEAM_ID);
            order.verify(chartAccessAuthorizer).requireCustomerInTeam(CUSTOMER_ID, TEAM_ID);
            order.verify(chartAccessAuthorizer).requireStaffInTeam(STAFF_ID, TEAM_ID);
        }

        @Test
        @DisplayName("コピー: 元カルテの顧客が不正なら 422 CHART_015 が先で、担当者の検証まで進まない")
        void コピー_顧客が不正_担当者検証なし() {
            existing(null);
            willThrow(new BusinessException(ChartErrorCode.CUSTOMER_NOT_IN_TEAM))
                    .given(chartAccessAuthorizer).requireCustomerInTeam(CUSTOMER_ID, TEAM_ID);

            assertThatThrownBy(() -> service.copyChart(TEAM_ID, CHART_ID, USER_ID, new CopyChartRequest(null, STAFF_ID)))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                            .isEqualTo(ChartErrorCode.CUSTOMER_NOT_IN_TEAM));
            verify(chartAccessAuthorizer, never()).requireStaffInTeam(any(), any());
        }

        @Test
        @DisplayName("コピー: 担当者が正しければ、その担当者でコピーを保存する（元カルテの担当者は継承しない）")
        void コピー_担当者が正しい_保存() {
            existing(OTHER_STAFF_ID);
            saveReturnsArgument();

            service.copyChart(TEAM_ID, CHART_ID, USER_ID, new CopyChartRequest(null, STAFF_ID));

            verify(chartAccessAuthorizer).requireStaffInTeam(STAFF_ID, TEAM_ID);
            verify(recordRepository).save(org.mockito.ArgumentMatchers.argThat(
                    (ChartRecordEntity e) -> STAFF_ID.equals(e.getStaffUserId())));
        }
    }
}
