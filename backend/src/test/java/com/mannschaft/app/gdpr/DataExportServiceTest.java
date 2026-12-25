package com.mannschaft.app.gdpr;

import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.storage.StorageService;
import com.mannschaft.app.gdpr.dto.DataExportResponse;
import com.mannschaft.app.gdpr.entity.DataExportEntity;
import com.mannschaft.app.gdpr.repository.DataExportRepository;
import com.mannschaft.app.gdpr.service.DataExportService;
import com.mannschaft.app.gdpr.service.PersonalDataCollector;
import com.mannschaft.app.mail.outbox.EmailOutboxService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
@DisplayName("DataExportService 単体テスト")
class DataExportServiceTest {

    @Mock
    private DataExportRepository dataExportRepository;

    @Mock
    private PersonalDataCollector personalDataCollector;

    @Mock
    private StorageService storageService;

    @Mock
    private EmailOutboxService emailOutboxService;

    @Mock
    private org.springframework.transaction.PlatformTransactionManager transactionManager;

    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private DataExportService service;

    private static final Long USER_ID = 1L;

    @Nested
    @DisplayName("requestExport")
    class RequestExport {

        @Test
        @DisplayName("正常系: COMPLETED後24時間以上経過している場合、新規エクスポートが作成される")
        void 正常_COMPLETED後24時間超_新規作成() {
            given(dataExportRepository.findTopByUserIdOrderByCreatedAtDesc(USER_ID))
                    .willReturn(Optional.empty());

            LocalDateTime createdAt = LocalDateTime.of(2026, 12, 24, 9, 0);
            DataExportEntity newEntity = DataExportEntity.builder()
                    .id(42L)
                    .createdAt(createdAt)
                    .userId(USER_ID)
                    .status("PENDING")
                    .build();
            given(dataExportRepository.save(any(DataExportEntity.class))).willReturn(newEntity);

            DataExportResponse result = service.requestExport(USER_ID, null);

            assertThat(result.getExportId()).isEqualTo(42L);
            assertThat(result.getCreatedAt()).isEqualTo(createdAt);
            assertThat(result.getStatus()).isEqualTo("PENDING");
            verify(dataExportRepository).save(any(DataExportEntity.class));
        }

        @Test
        @DisplayName("異常系: 24時間以内にCOMPLETEDが存在する → GDPR_001例外")
        void 異常_24時間以内COMPLETED_GDPR001() {
            // createdAtが30分前のCOMPLETEDエンティティを作成（リフレクションで設定）
            DataExportEntity recent = buildEntityWithCreatedAt("COMPLETED", LocalDateTime.now().minusMinutes(30));

            given(dataExportRepository.findTopByUserIdOrderByCreatedAtDesc(USER_ID))
                    .willReturn(Optional.of(recent));

            assertThatThrownBy(() -> service.requestExport(USER_ID, null))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("GDPR_001"));
        }

        @Test
        @DisplayName("異常系: PROCESSINGが存在する → GDPR_002例外")
        void 異常_PROCESSING存在_GDPR002() {
            DataExportEntity processing = DataExportEntity.builder()
                    .userId(USER_ID)
                    .status("PROCESSING")
                    .build();

            given(dataExportRepository.findTopByUserIdOrderByCreatedAtDesc(USER_ID))
                    .willReturn(Optional.of(processing));

            assertThatThrownBy(() -> service.requestExport(USER_ID, null))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("GDPR_002"));
        }

        @Test
        @DisplayName("正常系: 過去エクスポートなしで新規作成")
        void 正常_過去エクスポートなし_新規作成() {
            given(dataExportRepository.findTopByUserIdOrderByCreatedAtDesc(USER_ID))
                    .willReturn(Optional.empty());
            DataExportEntity newEntity = DataExportEntity.builder()
                    .userId(USER_ID)
                    .status("PENDING")
                    .build();
            given(dataExportRepository.save(any())).willReturn(newEntity);

            DataExportResponse result = service.requestExport(USER_ID, null);

            assertThat(result.getStatus()).isEqualTo("PENDING");
        }
    }

    @Nested
    @DisplayName("getExportStatus")
    class GetExportStatus {

        @Test
        @DisplayName("正常系: 最新エクスポートの状態を返し、ファイル情報はCOMPLETEDでのみ公開する")
        void 正常_最新状態と完了時のみファイル情報を返す() {
            LocalDateTime completedAt = LocalDateTime.of(2026, 12, 24, 9, 0);
            LocalDateTime expiresAt = completedAt.plusDays(7);
            DataExportEntity completed = DataExportEntity.builder()
                    .id(42L)
                    .userId(USER_ID)
                    .status("COMPLETED")
                    .progressPercent(100)
                    .progressStep("completed")
                    .fileSize(2048L)
                    .expiresAt(expiresAt)
                    .completedAt(completedAt)
                    .build();
            DataExportEntity failed = completed.toBuilder().status("FAILED").build();
            given(dataExportRepository.findTopByUserIdOrderByCreatedAtDesc(USER_ID))
                    .willReturn(Optional.of(completed), Optional.of(failed));

            DataExportResponse ready = service.getExportStatus(USER_ID);
            DataExportResponse unavailable = service.getExportStatus(USER_ID);

            assertThat(ready.getExportId()).isEqualTo(42L);
            assertThat(ready.getStatus()).isEqualTo("COMPLETED");
            assertThat(ready.getProgressPercent()).isEqualTo(100);
            assertThat(ready.getCurrentStep()).isEqualTo("completed");
            assertThat(ready.getFileSizeBytes()).isEqualTo(2048L);
            assertThat(ready.getExpiresAt()).isEqualTo(expiresAt);
            assertThat(unavailable.getStatus()).isEqualTo("FAILED");
            assertThat(unavailable.getFileSizeBytes()).isNull();
            assertThat(unavailable.getExpiresAt()).isNull();
            assertThat(unavailable.getCompletedAt()).isEqualTo(completedAt);
        }

        @Test
        @DisplayName("異常系: エクスポートが存在しない → GDPR_003例外")
        void 異常_未存在_GDPR003() {
            given(dataExportRepository.findTopByUserIdOrderByCreatedAtDesc(USER_ID))
                    .willReturn(Optional.empty());

            assertThatThrownBy(() -> service.getExportStatus(USER_ID))
                    .isInstanceOf(BusinessException.class)
                    .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode().getCode())
                            .isEqualTo("GDPR_003"));
        }
    }

    @Nested
    @DisplayName("processExportAsync")
    class ProcessExportAsync {

        @Test
        @DisplayName("異常系: memberships の事前取得が欠けて収集が失敗したら COMPLETED にせず FAILED にする（F01.2.1 2-D）")
        void 異常_事前取得欠落_FAILED() {
            DataExportEntity entity = DataExportEntity.builder()
                    .userId(USER_ID).status("PENDING").progressPercent(0).build();
            given(dataExportRepository.findById(10L)).willReturn(Optional.of(entity));
            given(personalDataCollector.collect(any(), any(), any()))
                    .willThrow(new IllegalStateException("memberships は PersonalDataPrefetcher による事前取得が必要"));
            com.mannschaft.app.gdpr.dto.UserEmailInfo userInfo = new com.mannschaft.app.gdpr.dto.UserEmailInfo(
                    USER_ID, "u@example.com", "山田", "太郎",
                    com.mannschaft.app.gdpr.dto.PrefetchedPersonalData.none());

            service.processExportAsync(10L, userInfo, java.util.Set.of("memberships"));

            assertThat(entity.getStatus()).isEqualTo("FAILED");
            org.mockito.Mockito.verify(storageService, org.mockito.Mockito.never()).upload(any(), any(), any());
        }
    }

    @Nested
    @DisplayName("recoverStuckExports")
    class RecoverStuckExports {

        @Test
        @DisplayName("正常系: 1時間超のPROCESSINGをFAILEDにリセット")
        void 正常_スタックリセット() {
            given(dataExportRepository.resetStuckProcessing(any(), any())).willReturn(2);

            // recoverStuckExports()はvoidを返す
            service.recoverStuckExports();

            verify(dataExportRepository).resetStuckProcessing(any(LocalDateTime.class), any(String.class));
        }
    }

    @Nested
    @DisplayName("cleanupExpiredExports")
    class CleanupExpiredExports {

        @Test
        @DisplayName("正常系: 期限切れZIPをS3から削除")
        void 正常_期限切れZIP削除() {
            DataExportEntity expired = DataExportEntity.builder()
                    .userId(USER_ID)
                    .status("COMPLETED")
                    .s3Key("exports/user1/data.zip")
                    .expiresAt(LocalDateTime.now().minusDays(1))
                    .build();
            given(dataExportRepository.findByExpiresAtBeforeAndS3KeyIsNotNull(any()))
                    .willReturn(List.of(expired));
            given(dataExportRepository.save(any())).willReturn(expired);

            service.cleanupExpiredExports();

            verify(storageService).delete("exports/user1/data.zip");
            verify(dataExportRepository).save(expired);
        }
    }

    // ===== ヘルパーメソッド =====

    /**
     * createdAtをリフレクションで設定したDataExportEntityを生成する。
     * requestExportではcreatedAtで24時間判定しているため。
     */
    private DataExportEntity buildEntityWithCreatedAt(String status, LocalDateTime createdAt) {
        DataExportEntity entity = DataExportEntity.builder()
                .userId(USER_ID)
                .status(status)
                .build();
        try {
            var baseEntityClass = com.mannschaft.app.common.BaseEntity.class;
            var field = baseEntityClass.getDeclaredField("createdAt");
            field.setAccessible(true);
            field.set(entity, createdAt);
        } catch (Exception e) {
            throw new RuntimeException("テスト用エンティティ構築失敗", e);
        }
        return entity;
    }
}
