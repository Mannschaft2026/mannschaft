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
import com.mannschaft.app.chart.service.ChartResponseBuilder;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.supportaccess.context.SupportAccessContext;
import com.mannschaft.app.supportaccess.context.SupportAccessContextHolder;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDate;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;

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
    @Mock private AccessControlService accessControlService;
    @Mock private ScopeContentAccessGate scopeContentAccessGate;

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

        @Test
        @DisplayName("別顧客は詳細を拒否され、署名されない")
        void 別顧客は詳細を拒否される() {
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(chart(200L, true)));

            assertThatThrownBy(() -> service.getChart(TEAM_ID, CHART_ID, USER_ID))
                    .isInstanceOf(BusinessException.class);
            verify(photoUrlProvider, never()).generateSignedUrl(any());
        }

        @Test
        @DisplayName("本人は共有写真のみ署名される")
        void 本人は共有写真のみ署名される() {
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(chart(USER_ID, true)));
            given(photoRepository.findByChartRecordIdOrderBySortOrder(CHART_ID))
                    .willReturn(List.of(photo("shared", true), photo("private", false)));

            service.getChart(TEAM_ID, CHART_ID, USER_ID);

            verify(photoUrlProvider).generateSignedUrl("shared");
            verify(photoUrlProvider, never()).generateSignedUrl("private");
        }

        @Test
        @DisplayName("管理権限者は共有状態に関係なく写真を閲覧できる")
        void 管理権限者は全写真を閲覧できる() {
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(chart(200L, false)));
            given(scopeContentAccessGate.isScopeAdmin(USER_ID, TEAM_ID, "TEAM"))
                    .willReturn(true);
            given(photoRepository.findByChartRecordIdOrderBySortOrder(CHART_ID))
                    .willReturn(List.of(photo("shared", true), photo("private", false)));
            service.getChart(TEAM_ID, CHART_ID, USER_ID);
            verify(photoUrlProvider).generateSignedUrl("shared");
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
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(chart(USER_ID, true)));
            assertThatThrownBy(() -> service.getChartForPdf(TEAM_ID, CHART_ID, USER_ID))
                    .isInstanceOf(BusinessException.class);
            assertThatThrownBy(() -> service.getPhotoBase64List(TEAM_ID, CHART_ID, USER_ID))
                    .isInstanceOf(BusinessException.class);
            verify(storageService, never()).download(any());
            verify(photoUrlProvider, never()).generateSignedUrl(any());
        }

        @Test
        @DisplayName("非共有の本人カルテは拒否され、署名されない")
        void 非共有の本人カルテは拒否される() {
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(chart(USER_ID, false)));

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
            ChartRecordEntity record = ChartRecordEntity.builder().teamId(TEAM_ID).build();
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(record));
            given(scopeContentAccessGate.isScopeAdmin(USER_ID, TEAM_ID, "TEAM"))
                    .willReturn(true);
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
}
