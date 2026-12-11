package com.mannschaft.app.inbox.service.adapter;

import com.mannschaft.app.inbox.InboxNotificationTypes;
import com.mannschaft.app.inbox.InboxPriority;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.dto.InboxItemDto;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.notification.service.NotificationInboxQueryService;
import com.mannschaft.app.notification.service.NotificationTeamContentCap;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * F04.11 {@link NotificationInboxAdapter} 単体テスト（Mockito）。
 *
 * <p>Phase3 ②（03_business_logic.md §5）の受け入れ条件: スヌーズ復帰 push
 * （{@code notification_type = INBOX_SNOOZE_REVIVAL}）はインボックス受信箱に
 * 再流入させない＝アダプタは「当該種別を除外する」クエリを使う（自己増殖回避）。</p>
 *
 * <p>Phase3 ③（§4.1）の取りこぼし根治: アダプタは created_at 降順のみの旧クエリではなく
 * <b>priority 第一順クエリ</b>（{@code findInboxByUserIdOrderByPriorityThenCreatedAtDesc}）を使い、
 * fetch 順をグローバル全順序に一致させる。これにより「古いが高 priority の通知」が window 外へ
 * 脱落する欠落を根絶する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("NotificationInboxAdapter 単体テスト")
class NotificationInboxAdapterTest {

    private static final Long USER_ID = 1L;

    private final NotificationRepository notificationRepository = mock(NotificationRepository.class);
    private final InboxPriorityNormalizer normalizer = new InboxPriorityNormalizer();

    /** CMP-261124-0159 PR-N: 読み出し時の親チーム上限（既定のモックは「外すチームなし」＝従来の取得）。 */
    private final NotificationTeamContentCap teamContentCap = mock(NotificationTeamContentCap.class);

    private final NotificationInboxAdapter adapter =
            new NotificationInboxAdapter(new NotificationInboxQueryService(notificationRepository, teamContentCap),
                    normalizer, new com.mannschaft.app.inbox.service.InboxDedupeKeyResolver());

    private NotificationEntity notification(Long id, String title) {
        return notification(id, title, NotificationPriority.NORMAL, LocalDateTime.now());
    }

    private NotificationEntity notification(Long id, String title, NotificationPriority priority,
                                            LocalDateTime createdAt) {
        return NotificationEntity.builder()
                .id(id)
                .userId(USER_ID)
                .notificationType("GENERIC")
                .priority(priority)
                .title(title)
                .body("body")
                .actionUrl("/x/" + id)
                .isRead(false)
                .createdAt(createdAt)
                .build();
    }

    @Test
    @DisplayName("fetch は priority 第一順クエリで INBOX_SNOOZE_REVIVAL 種別を除外する（自己増殖回避＋取りこぼし根治）")
    void fetch_usesPriorityFirstQueryExcludingSnoozeRevivalType() {
        List<NotificationEntity> notifications = List.of(notification(100L, "t"));
        given(notificationRepository.findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
                eq(USER_ID), eq(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL), any(Pageable.class)))
                .willReturn(notifications);

        List<InboxItemDto> result = adapter.fetch(USER_ID, 50);

        // 除外種別を渡した priority 第一順クエリが呼ばれている
        ArgumentCaptor<String> typeCaptor = ArgumentCaptor.forClass(String.class);
        verify(notificationRepository).findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
                eq(USER_ID), typeCaptor.capture(), any(Pageable.class));
        assertThat(typeCaptor.getValue()).isEqualTo(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).sourceType()).isEqualTo(InboxSourceType.NOTIFICATION);
        assertThat(result.get(0).sourceId()).isEqualTo(100L);
    }

    @Test
    @DisplayName("取りこぼし根治: 古いが URGENT の通知がクエリ結果先頭にあれば、新しい NORMAL 多数より先に出る")
    void fetch_oldUrgentSurfacesBeforeNewerNormal() {
        // DB の priority 第一順クエリは「古いが URGENT」を先頭に、その後に「新しい NORMAL」を返す
        // （findInboxByUserIdOrderByPriorityThenCreatedAtDesc の ORDER BY 契約）。
        // アダプタはこの順序を保ったまま DTO 化することを検証する（順序の破壊・並べ替えをしない）。
        LocalDateTime old = LocalDateTime.of(2025, 1, 1, 0, 0);
        LocalDateTime recent = LocalDateTime.of(2026, 6, 1, 0, 0);
        List<NotificationEntity> notifications = List.of(
                notification(500L, "古いが緊急", NotificationPriority.URGENT, old),
                notification(600L, "新しいが通常", NotificationPriority.NORMAL, recent),
                notification(601L, "新しいが通常2", NotificationPriority.NORMAL, recent.minusMinutes(1)));
        given(notificationRepository.findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
                eq(USER_ID), eq(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL), any(Pageable.class)))
                .willReturn(notifications);

        List<InboxItemDto> result = adapter.fetch(USER_ID, 50);

        // priority 写像が InboxPriorityNormalizer.mapNotification と一致し URGENT が解決される。
        assertThat(result.get(0).priority()).isEqualTo(InboxPriority.URGENT);
        assertThat(result.get(0).sourceId()).isEqualTo(500L);
        // 取得順を温存（並べ替えはアダプタでなく集約 ITEM_ORDER の責務。アダプタは DB 順を保つ）。
        assertThat(result).extracting(InboxItemDto::sourceId)
                .containsExactly(500L, 600L, 601L);
    }

    @Test
    @DisplayName("fetch は window 件を超えて取得しない（PageRequest size <= window）")
    void fetch_boundsByWindow() {
        List<NotificationEntity> notifications = List.of(notification(100L, "t"));
        given(notificationRepository.findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
                eq(USER_ID), eq(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL), any(Pageable.class)))
                .willReturn(notifications);

        adapter.fetch(USER_ID, 25);

        ArgumentCaptor<Pageable> pageableCaptor = ArgumentCaptor.forClass(Pageable.class);
        verify(notificationRepository).findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
                eq(USER_ID), eq(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL), pageableCaptor.capture());
        assertThat(pageableCaptor.getValue().getPageSize()).isLessThanOrEqualTo(25);
    }

    // ─────────────────────────────────────────────────────────────────
    // CMP-261002-1602（試練 / red 先行）: 確認通知の配信で作られる通知行
    // ─────────────────────────────────────────────────────────────────

    private NotificationEntity confirmableNotificationRow(Long id, Long parentId, String actionUrl) {
        return NotificationEntity.builder()
                .id(id)
                .userId(USER_ID)
                .notificationType("CONFIRMABLE_NOTIFICATION")
                .priority(NotificationPriority.NORMAL)
                .title("確認してください")
                .body("本文")
                .sourceType("CONFIRMABLE_NOTIFICATION")
                .sourceId(parentId)
                .actionUrl(actionUrl)
                .isRead(false)
                .createdAt(LocalDateTime.now())
                .build();
    }

    @Test
    @DisplayName("CMP-261002-1602 AC1-1/1-9: CONFIRMABLE_NOTIFICATION の通知行で actionUrl が空なら /confirmations/{親id} を補い、名寄せキーは CONFIRMABLE_NOTIFICATION:{親id}")
    void fetch_confirmableNotificationRow_fillsReceiverPathAndParentKey() {
        given(notificationRepository.findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
                eq(USER_ID), eq(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL), any(Pageable.class)))
                .willReturn(List.of(confirmableNotificationRow(900L, 77L, null)));

        List<InboxItemDto> result = adapter.fetch(USER_ID, 50);

        assertThat(result).singleElement().satisfies(dto -> {
            assertThat(dto.actionUrl()).as("空の actionUrl を確認画面で補う").isEqualTo("/confirmations/77");
            assertThat(dto.canonicalRef()).as("受信者行と同じキーで畳む").isEqualTo("CONFIRMABLE_NOTIFICATION:77");
        });
    }

    @Test
    @DisplayName("CMP-261002-1602 AC1-1: actionUrl が空文字でも /confirmations/{親id} を補う")
    void fetch_confirmableNotificationRow_blankActionUrlIsFilled() {
        given(notificationRepository.findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
                eq(USER_ID), eq(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL), any(Pageable.class)))
                .willReturn(List.of(confirmableNotificationRow(901L, 78L, "")));

        assertThat(adapter.fetch(USER_ID, 50)).singleElement()
                .extracting(InboxItemDto::actionUrl).isEqualTo("/confirmations/78");
    }

    @Test
    @DisplayName("CMP-261002-1602 AC1-7: CONFIRMABLE_NOTIFICATION でも actionUrl があればそのまま（上書きしない）")
    void fetch_confirmableNotificationRow_keepsExistingActionUrl() {
        given(notificationRepository.findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
                eq(USER_ID), eq(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL), any(Pageable.class)))
                .willReturn(List.of(confirmableNotificationRow(902L, 79L, "/teams/1/schedules/9")));

        assertThat(adapter.fetch(USER_ID, 50)).singleElement()
                .extracting(InboxItemDto::actionUrl).isEqualTo("/teams/1/schedules/9");
    }

    @Test
    @DisplayName("CMP-261002-1602 非後退: CONFIRMABLE_NOTIFICATION 以外の通知は actionUrl が空でも補わない")
    void fetch_otherSourceTypeActionUrlUntouched() {
        NotificationEntity other = NotificationEntity.builder()
                .id(903L).userId(USER_ID).notificationType("GENERIC").priority(NotificationPriority.NORMAL)
                .title("t").body("b").sourceType("SURVEY").sourceId(5L).actionUrl(null)
                .isRead(false).createdAt(LocalDateTime.now()).build();
        given(notificationRepository.findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
                eq(USER_ID), eq(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL), any(Pageable.class)))
                .willReturn(List.of(other));

        assertThat(adapter.fetch(USER_ID, 50)).singleElement()
                .satisfies(dto -> {
                    assertThat(dto.actionUrl()).isNull();
                    assertThat(dto.canonicalRef()).isEqualTo("SURVEY:5");
                });
    }

    @Test
    @DisplayName("CMP-261002-1602: 送信者向けの未確認アラートは actionUrl が空でも確認画面を補わない（送信者は受信者ではない）")
    void fetch_senderAlertIsNotFilledWithReceiverPath() {
        NotificationEntity alert = NotificationEntity.builder()
                .id(904L).userId(USER_ID).notificationType("CONFIRMABLE_NOTIFICATION_SENDER_ALERT")
                .priority(NotificationPriority.HIGH).title("t").body("b")
                .sourceType("CONFIRMABLE_NOTIFICATION").sourceId(80L).actionUrl(null)
                .isRead(false).createdAt(LocalDateTime.now()).build();
        given(notificationRepository.findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
                eq(USER_ID), eq(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL), any(Pageable.class)))
                .willReturn(List.of(alert));

        assertThat(adapter.fetch(USER_ID, 50)).singleElement()
                .extracting(InboxItemDto::actionUrl).isNull();
    }

    @Test
    @DisplayName("CMP-261002-1602: 受信者向けの 5 種類は確認画面を補い、送信者アラート・不明な種別・null は補わない")
    void resolveActionUrl_onlyRecipientTypesAreFilled() {
        for (String type : List.of("CONFIRMABLE_NOTIFICATION", "RECRUITMENT_PENALTY_APPLIED",
                "CONFIRMABLE_NOTIFICATION_REMINDER", "CONFIRMABLE_NOTIFICATION_REMINDER_1",
                "CONFIRMABLE_NOTIFICATION_REMINDER_2")) {
            assertThat(NotificationInboxAdapter.resolveActionUrl(null, "CONFIRMABLE_NOTIFICATION", 5L, type))
                    .as(type).isEqualTo("/confirmations/5");
        }
        for (String type : Arrays.asList("CONFIRMABLE_NOTIFICATION_SENDER_ALERT", "GENERIC", null)) {
            assertThat(NotificationInboxAdapter.resolveActionUrl(null, "CONFIRMABLE_NOTIFICATION", 5L, type))
                    .as(String.valueOf(type)).isNull();
        }
    }

    @Test
    @DisplayName("window <= 0 は DB を引かず空を返す（無制限 fetch 根絶の境界）")
    void fetch_zeroWindowReturnsEmpty() {
        assertThat(adapter.fetch(USER_ID, 0)).isEmpty();
        org.mockito.Mockito.verifyNoInteractions(notificationRepository);
    }

    // ─────────────────────────────────────────────────────────────────
    // CMP-261124-0159 PR-N（F00 §20.3.1・AC-0159-39）: 読み出し時の親チーム上限
    // ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("CMP-261124-0159 PR-N: 親チーム上限を越えるチームがあれば、そのチームの通知を除くクエリで同じ並び・同じ件数上限で読む")
    void fetch_excludesTeamsBeyondContentCap() {
        given(teamContentCap.findHiddenTeamIds(USER_ID)).willReturn(java.util.Set.of(7L));
        given(notificationRepository.findInboxByUserIdExcludingTeamsOrderByPriorityThenCreatedAtDesc(
                eq(USER_ID), eq(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL), eq(java.util.Set.of(7L)), any(Pageable.class)))
                .willReturn(List.of(notification(100L, "t")));

        assertThat(adapter.fetch(USER_ID, 25)).extracting(InboxItemDto::sourceId).containsExactly(100L);
        verify(notificationRepository, org.mockito.Mockito.never()).findInboxByUserIdOrderByPriorityThenCreatedAtDesc(
                any(), any(), any(Pageable.class));
    }

    @Test
    @DisplayName("CMP-261124-0159 PR-N: 親チーム上限で外した通知は isVisibleTo が false（不在と同じ）")
    void isVisibleTo_falseWhenHidden() {
        NotificationEntity row = NotificationEntity.builder().id(300L).userId(USER_ID).notificationType("GENERIC")
                .title("t").sourceType("SYSTEM").scopeType(com.mannschaft.app.notification.NotificationScopeType.TEAM)
                .scopeId(7L).createdAt(LocalDateTime.now()).build();
        given(notificationRepository.findByIdAndUserId(300L, USER_ID)).willReturn(java.util.Optional.of(row));
        given(teamContentCap.isHidden(USER_ID, com.mannschaft.app.notification.NotificationScopeType.TEAM, 7L))
                .willReturn(true);

        assertThat(adapter.isVisibleTo(USER_ID, 300L)).isFalse();
    }
}
