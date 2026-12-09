package com.mannschaft.app.chart;

import com.mannschaft.app.chart.entity.ChartPhotoEntity;
import com.mannschaft.app.chart.entity.ChartRecordEntity;
import com.mannschaft.app.chart.repository.ChartPhotoRepository;
import com.mannschaft.app.chart.repository.ChartRecordRepository;
import com.mannschaft.app.chart.service.ChartPhotoService;
import com.mannschaft.app.chart.service.ChartAccessAuthorizer;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.StorageService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.multipart.MultipartFile;

import java.time.LocalDate;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

@ExtendWith(MockitoExtension.class)
@DisplayName("ChartPhotoService 単体テスト")
class ChartPhotoServiceTest {

    @Mock private ChartPhotoRepository photoRepository;
    @Mock private ChartRecordRepository recordRepository;
    @Mock private ChartMapper chartMapper;
    @Mock private ChartPhotoUrlProvider photoUrlProvider;
    @Mock private StorageService storageService;
    @Mock private ChartAccessAuthorizer chartAccessAuthorizer;

    @InjectMocks
    private ChartPhotoService service;

    private static final Long TEAM_ID = 1L;
    private static final Long CHART_ID = 10L;
    private static final Long PHOTO_ID = 20L;
    private static final Long USER_ID = 100L;

    @Nested
    @DisplayName("uploadPhoto")
    class UploadPhoto {
        @Test
        @DisplayName("異常系: カルテ不在でCHART_001例外")
        void アップロード_カルテ不在_例外() {
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.empty());
            MultipartFile file = mock(MultipartFile.class);

            assertThatThrownBy(() -> service.uploadPhoto(TEAM_ID, CHART_ID, USER_ID, file, "BEFORE", null, null))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CHART_001"));
        }

        @Test
        @DisplayName("異常系: 空ファイルでCHART_017例外")
        void アップロード_空ファイル_例外() {
            ChartRecordEntity record = ChartRecordEntity.builder()
                    .teamId(TEAM_ID).customerUserId(100L).visitDate(LocalDate.now()).build();
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(record));
            MultipartFile file = mock(MultipartFile.class);
            given(file.isEmpty()).willReturn(true);

            assertThatThrownBy(() -> service.uploadPhoto(TEAM_ID, CHART_ID, USER_ID, file, "BEFORE", null, null))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CHART_017"));
        }

        @Test
        @DisplayName("署名失敗時は写真を保存しない")
        void 署名失敗時は写真を保存しない() {
            ChartRecordEntity record = ChartRecordEntity.builder()
                    .teamId(TEAM_ID).customerUserId(USER_ID).visitDate(LocalDate.now()).build();
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(record));
            MultipartFile file = mock(MultipartFile.class);
            given(file.getContentType()).willReturn("image/jpeg");
            given(file.getSize()).willReturn(1024L);
            given(photoUrlProvider.generateSignedUrl(anyString())).willThrow(new IllegalStateException("署名失敗"));

            assertThatThrownBy(() -> service.uploadPhoto(TEAM_ID, CHART_ID, USER_ID, file, "BEFORE", null, null))
                    .isInstanceOf(IllegalStateException.class);
            verify(storageService, never()).upload(anyString(), org.mockito.ArgumentMatchers.nullable(byte[].class), anyString());
            verify(photoRepository, never()).save(any());
        }

        @Test
        @DisplayName("異常系: 写真枚数上限超過でCHART_009例外")
        void アップロード_枚数上限超過_例外() {
            ChartRecordEntity record = ChartRecordEntity.builder()
                    .teamId(TEAM_ID).customerUserId(100L).visitDate(LocalDate.now()).build();
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(record));
            MultipartFile file = mock(MultipartFile.class);
            given(file.isEmpty()).willReturn(false);
            given(file.getContentType()).willReturn("image/jpeg");
            given(file.getSize()).willReturn(1024L);
            given(photoRepository.countByChartRecordId(CHART_ID)).willReturn(20L);

            assertThatThrownBy(() -> service.uploadPhoto(TEAM_ID, CHART_ID, USER_ID, file, "BEFORE", null, null))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CHART_009"));
        }
    }

    @Nested
    @DisplayName("deletePhoto")
    class DeletePhoto {
        @Test
        @DisplayName("異常系: 写真不在でCHART_002例外")
        void 削除_不在_例外() {
            given(photoRepository.findById(PHOTO_ID)).willReturn(Optional.empty());
            assertThatThrownBy(() -> service.deletePhoto(TEAM_ID, PHOTO_ID, USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("CHART_002"));
        }

        @Test
        @DisplayName("正常系: 写真が削除される")
        void 削除_正常_削除() {
            ChartPhotoEntity photo = ChartPhotoEntity.builder()
                    .chartRecordId(CHART_ID).s3Key("key").build();
            given(photoRepository.findById(PHOTO_ID)).willReturn(Optional.of(photo));
            ChartRecordEntity record = ChartRecordEntity.builder()
                    .teamId(TEAM_ID).customerUserId(100L).visitDate(LocalDate.now()).build();
            given(recordRepository.findByIdAndTeamId(CHART_ID, TEAM_ID)).willReturn(Optional.of(record));

            service.deletePhoto(TEAM_ID, PHOTO_ID, USER_ID);
            verify(photoRepository).delete(photo);
        }
    }

    /** CMP-261205-2113: 管理経路の認可を拒否させる。 */
    private void denyManage() {
        org.mockito.BDDMockito.willThrow(new BusinessException(com.mannschaft.app.common.CommonErrorCode.COMMON_002))
                .given(chartAccessAuthorizer).requireManage(USER_ID, TEAM_ID);
    }

    private static void assertForbidden(org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        assertThatThrownBy(call)
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode())
                        .isEqualTo(com.mannschaft.app.common.CommonErrorCode.COMMON_002));
    }

    @Nested
    @DisplayName("管理経路の認可（CMP-261205-2113）")
    class ManageAuthorization {
        @Test
        @DisplayName("写真の追加・削除は管理権限が無ければ 403 で、カルテ・写真を引かない（署名付き URL を返さない）")
        void 追加削除_拒否() {
            denyManage();
            assertForbidden(() -> service.uploadPhoto(TEAM_ID, CHART_ID, USER_ID, mock(MultipartFile.class),
                    "BEFORE", null, true));
            assertForbidden(() -> service.deletePhoto(TEAM_ID, PHOTO_ID, USER_ID));
            org.mockito.Mockito.verifyNoInteractions(recordRepository, photoRepository, storageService, photoUrlProvider);
        }
    }
}
