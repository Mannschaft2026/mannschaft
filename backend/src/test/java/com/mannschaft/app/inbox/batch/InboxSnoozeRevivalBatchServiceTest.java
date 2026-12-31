package com.mannschaft.app.inbox.batch;

import com.mannschaft.app.inbox.InboxNotificationTypes;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.entity.InboxItemStateEntity;
import com.mannschaft.app.inbox.repository.InboxItemStateRepository;
import com.mannschaft.app.notification.NotificationScopeType;
import com.mannschaft.app.notification.service.NotificationHelper;
import com.mannschaft.app.notification.service.NotificationSnoozeService;
import org.junit.jupiter.api.DisplayName;
import com.mannschaft.app.common.i18n.UserLocaleCache;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.MessageSource;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;
import java.util.stream.LongStream;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * F04.11 Phase3 ② {@link InboxSnoozeRevivalBatchService} 単体テスト（Mockito）。
 *
 * <p>設計書 03_business_logic.md §5（スヌーズ自動復帰の push 再通知）の受け入れ条件:
 * <ul>
 *   <li>復帰期限到来かつ未通知かつ非アーカイブの行を、対象が無くなるまで横断取得する</li>
 *   <li>送る前に 1 行ずつ原子的に取り（{@code claimRevival}）、取れた行だけを 1 度だけ知らせる</li>
 *   <li>通知は元の行を送り直し、それ以外のソースは専用種別 {@code INBOX_SNOOZE_REVIVAL} で発行する（CMP-261231-2120）</li>
 *   <li>1 件の失敗で他を止めない</li>
 * </ul>
 * </p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("InboxSnoozeRevivalBatchService 単体テスト")
class InboxSnoozeRevivalBatchServiceTest {

    @Mock
    private InboxItemStateRepository itemStateRepository;

    @Mock
    private NotificationHelper notificationHelper;

    @Mock
    private NotificationSnoozeService notificationSnoozeService;

    /** Issue #2715 CMP-055 lot C-5/C-6: newly added i18n dependencies. */
    @Mock private UserLocaleCache userLocaleCache;
    @Mock private MessageSource messageSource;

    @InjectMocks
    private InboxSnoozeRevivalBatchService batchService;

    /**
     * Issue #2715 CMP-055 lot C-5/C-6: the bare MessageSource mock would return null for
     * title/body. Return the supplied default message so existing assertions keep working.
     */
    @org.junit.jupiter.api.BeforeEach
    void stubI18nMessageSource() {
        org.mockito.Mockito.lenient().when(messageSource.getMessage(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any(),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.any()))
                .thenAnswer(inv -> inv.getArgument(2));
    }

    private InboxItemStateEntity dueRow(Long userId, InboxSourceType type, Long sourceId) {
        InboxItemStateEntity e = new InboxItemStateEntity();
        e.setUserId(userId);
        e.setSourceType(type);
        e.setSourceId(sourceId);
        e.setSnoozedUntil(LocalDateTime.now().minusMinutes(1)); // 復帰期限到来済み
        e.setSnoozeNotifiedAt(null);                            // 未通知
        e.setArchivedAt(null);                                  // 非アーカイブ
        return e;
    }

    @SafeVarargs
    private void stubDue(List<InboxItemStateEntity>... pages) {
        given(itemStateRepository.findDueForRevival(any(LocalDateTime.class), any()))
                .willReturn(pages[0], Arrays.copyOfRange(pages, 1, pages.length));
    }

    private void verifyGenericNotify(Long userId, int count) {
        verify(notificationHelper, times(count)).notify(
                eq(userId), eq(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL), anyString(), anyString(), anyString(),
                isNull(), eq(NotificationScopeType.PERSONAL), isNull(), anyString(), isNull());
    }

    @Test
    @DisplayName("通知: 元の通知を窓口で送り直し、総称文の新しい通知は作らない")
    void notificationRow_isRedelivered() {
        InboxItemStateEntity row = dueRow(10L, InboxSourceType.NOTIFICATION, 123L);
        stubDue(List.of(row));
        given(itemStateRepository.claimRevival(eq(row.getId()), eq(10L), any())).willReturn(1);

        batchService.run();

        verify(notificationSnoozeService, times(1)).redeliverIfUnread(10L, 123L);
        verifyNoInteractions(notificationHelper);
    }

    @Test
    @DisplayName("通知以外（TODO）: 従来どおり専用種別 INBOX_SNOOZE_REVIVAL の通知を 1 回発行する")
    void otherSource_usesGenericNotification() {
        InboxItemStateEntity row = dueRow(2L, InboxSourceType.TODO_DUE, 200L);
        stubDue(List.of(row));
        given(itemStateRepository.claimRevival(any(), any(), any())).willReturn(1);

        batchService.run();

        verifyGenericNotify(2L, 1);
        verifyNoInteractions(notificationSnoozeService);
    }

    @Test
    @DisplayName("取れなかった行（取得のあとに再スヌーズ・別の実行が先に取った）は知らせない")
    void unclaimedRow_isNotSent() {
        stubDue(List.of(dueRow(10L, InboxSourceType.NOTIFICATION, 123L)));
        given(itemStateRepository.claimRevival(any(), any(), any())).willReturn(0);

        batchService.run();

        verifyNoInteractions(notificationSnoozeService, notificationHelper);
    }

    @Test
    @DisplayName("送る前に取る: 送信が例外でも再試行せず（取得済み）、残りの行を続ける")
    void failure_continuesOthers() {
        InboxItemStateEntity r1 = dueRow(1L, InboxSourceType.NOTIFICATION, 100L);
        InboxItemStateEntity r2 = dueRow(2L, InboxSourceType.NOTIFICATION, 200L);
        stubDue(List.of(r1, r2));
        given(itemStateRepository.claimRevival(any(), any(), any())).willReturn(1);
        given(notificationSnoozeService.redeliverIfUnread(1L, 100L)).willThrow(new RuntimeException("push failed"));

        batchService.run();

        InOrder order = inOrder(itemStateRepository, notificationSnoozeService);
        order.verify(itemStateRepository).claimRevival(eq(r1.getId()), eq(1L), any());
        order.verify(notificationSnoozeService).redeliverIfUnread(1L, 100L);
        order.verify(notificationSnoozeService).redeliverIfUnread(2L, 200L);
        verify(itemStateRepository, times(1)).findDueForRevival(any(), any());
    }

    @Test
    @DisplayName("1 件の確保が例外でも、残りの行を知らせる")
    void claimFailure_continuesOthers() {
        stubDue(List.of(dueRow(1L, InboxSourceType.NOTIFICATION, 100L), dueRow(2L, InboxSourceType.NOTIFICATION, 200L)));
        given(itemStateRepository.claimRevival(any(), eq(1L), any())).willThrow(new RuntimeException("db"));
        given(itemStateRepository.claimRevival(any(), eq(2L), any())).willReturn(1);

        batchService.run();

        verify(notificationSnoozeService, never()).redeliverIfUnread(eq(1L), any());
        verify(notificationSnoozeService).redeliverIfUnread(2L, 200L);
    }

    @Test
    @DisplayName("件数の上限で打ち切らず、対象が無くなるまで読む")
    void readsUntilNoRowsRemain() {
        stubDue(fullPage(), List.of(dueRow(2L, InboxSourceType.NOTIFICATION, 200L)));
        given(itemStateRepository.claimRevival(any(), any(), any())).willReturn(1);

        batchService.run();

        verify(itemStateRepository, times(2)).findDueForRevival(any(), any());
        verify(notificationSnoozeService, times(501)).redeliverIfUnread(any(), any());
    }

    @Test
    @DisplayName("1 件も取れない回があれば止める（書き込みに失敗し続ける行で無限に回らない）")
    void stopsWhenNothingCanBeClaimed() {
        stubDue(fullPage());
        given(itemStateRepository.claimRevival(any(), any(), any())).willThrow(new RuntimeException("db"));

        batchService.run();

        verify(itemStateRepository, times(1)).findDueForRevival(any(), any());
        verifyNoInteractions(notificationSnoozeService, notificationHelper);
    }

    @Test
    @DisplayName("対象なし: 何も送らない")
    void noDueRows_doesNothing() {
        stubDue(List.of());

        batchService.run();

        verify(itemStateRepository, never()).claimRevival(any(), any(), any());
        verifyNoInteractions(notificationSnoozeService, notificationHelper);
    }

    private List<InboxItemStateEntity> fullPage() {
        return LongStream.range(0, 500).mapToObj(i -> dueRow(1L, InboxSourceType.NOTIFICATION, i)).toList();
    }
}
