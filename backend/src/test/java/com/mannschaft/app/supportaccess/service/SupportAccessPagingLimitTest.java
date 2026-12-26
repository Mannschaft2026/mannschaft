package com.mannschaft.app.supportaccess.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.supportaccess.repository.SupportAccessAuditOutboxRepository;
import com.mannschaft.app.supportaccess.repository.SupportAccessGrantRepository;
import com.mannschaft.app.supportaccess.repository.SupportAccessLogRepository;
import com.mannschaft.app.supportaccess.repository.SupportAccessNotificationOutboxRepository;
import com.mannschaft.app.supportaccess.port.SupportAccessUserDirectory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.domain.Pageable;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * F10.9 サポート閲覧のページ要求の上限（CMP-261204-1815 の PageRequests 流儀）。
 *
 * <p>以前は {@code PageRequests.of(0, limit, limit)} と「要求値そのもの」を上限にしており、上限の検証が働いていなかった。
 * 閲覧記録は API の limit 上限＋先読み1件、outbox のリースは再試行バッチの件数を上限として丸め、1 未満は 400 にする。</p>
 */
class SupportAccessPagingLimitTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-06T00:00:00Z"), ZoneOffset.UTC);

    private final SupportAccessLogRepository logRepository = mock(SupportAccessLogRepository.class);
    private final SupportAccessPersonalDataService personalData = new SupportAccessPersonalDataService(
            logRepository, mock(SupportAccessGrantRepository.class), mock(SupportAccessUserDirectory.class));

    @Test
    @DisplayName("閲覧記録の上限は API の limit 上限（100）＋先読み1件")
    void 閲覧記録の上限はAPI上限と先読み1件() {
        assertThat(SupportAccessPersonalDataService.MAX_LOG_PAGE_LIMIT).isEqualTo(100);
        assertThat(SupportAccessPersonalDataService.MAX_LOG_FETCH).isEqualTo(101);
    }

    @Test
    @DisplayName("運営側の閲覧記録: 上限を超える limit は 101 件に丸める")
    void 運営側の閲覧記録は上限で丸める() {
        UUID grantId = UUID.randomUUID();
        personalData.listLogsForGrant(grantId, null, 100_000);

        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(logRepository).findByGrantIdAndOccurredAtBeforeOrderByOccurredAtDesc(eq(grantId), any(), page.capture());
        assertThat(page.getValue().getPageNumber()).isZero();
        assertThat(page.getValue().getPageSize()).isEqualTo(SupportAccessPersonalDataService.MAX_LOG_FETCH);
    }

    @Test
    @DisplayName("本人側の閲覧記録: 上限を超える limit は 101 件に丸め、上限内はそのまま")
    void 本人側の閲覧記録は上限で丸める() {
        personalData.listLogsForTarget(1L, null, null, 5_000);
        personalData.listLogsForTarget(1L, null, null, 51);

        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(logRepository, times(2))
                .findByTargetUserIdAndOccurredAtBeforeOrderByOccurredAtDesc(anyLong(), any(), page.capture());
        assertThat(page.getAllValues()).extracting(Pageable::getPageSize)
                .containsExactly(SupportAccessPersonalDataService.MAX_LOG_FETCH, 51);
    }

    @Test
    @DisplayName("閲覧記録: limit が 1 未満なら 400（COMMON_001）でリポジトリを呼ばない")
    void 閲覧記録のlimitが1未満なら400() {
        assertThatThrownBy(() -> personalData.listLogsForGrant(UUID.randomUUID(), null, 0))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_001));
        assertThatThrownBy(() -> personalData.listLogsForTarget(1L, null, null, -1))
                .isInstanceOf(BusinessException.class)
                .satisfies(ex -> assertThat(((BusinessException) ex).getErrorCode()).isEqualTo(CommonErrorCode.COMMON_001));
        verifyNoInteractions(logRepository);
    }

    @Test
    @DisplayName("監査 outbox のリース: 上限（200）を超える limit は 200 件に丸める")
    void 監査outboxのリースは上限で丸める() {
        SupportAccessAuditOutboxRepository repository = mock(SupportAccessAuditOutboxRepository.class);
        new SupportAccessAuditOutboxStore(repository, CLOCK).leaseDue(10_000);

        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(repository).findDueForUpdate(any(), page.capture());
        assertThat(page.getValue().getPageSize()).isEqualTo(SupportAccessAuditOutboxStore.MAX_LEASE_BATCH).isEqualTo(200);
        assertThat(SupportAccessAuditRecorder.RELAY_BATCH_LIMIT).isEqualTo(SupportAccessAuditOutboxStore.MAX_LEASE_BATCH);
    }

    @Test
    @DisplayName("通知 outbox のリース: 上限（200）を超える limit は 200 件に丸める")
    void 通知outboxのリースは上限で丸める() {
        SupportAccessNotificationOutboxRepository repository = mock(SupportAccessNotificationOutboxRepository.class);
        new SupportAccessNotificationOutboxStore(repository, mock(ApplicationEventPublisher.class), CLOCK).leaseDue(10_000);

        ArgumentCaptor<Pageable> page = ArgumentCaptor.forClass(Pageable.class);
        verify(repository).findDueForUpdate(any(), page.capture());
        assertThat(page.getValue().getPageSize()).isEqualTo(SupportAccessNotificationOutboxStore.RELAY_BATCH_LIMIT).isEqualTo(200);
    }
}
