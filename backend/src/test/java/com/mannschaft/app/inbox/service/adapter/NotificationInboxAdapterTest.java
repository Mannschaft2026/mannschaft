package com.mannschaft.app.inbox.service.adapter;

import com.mannschaft.app.inbox.InboxNotificationTypes;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.dto.InboxItemDto;
import com.mannschaft.app.inbox.service.InboxItemRow;
import com.mannschaft.app.inbox.service.InboxPriorityNormalizer;
import com.mannschaft.app.inbox.service.InboxRowFixtures;
import com.mannschaft.app.inbox.service.InboxSourceRows;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationLinks;
import com.mannschaft.app.notification.dto.NotificationInboxRowView;
import com.mannschaft.app.notification.repository.NotificationInboxRowRepository;
import com.mannschaft.app.notification.NotificationPriority;
import com.mannschaft.app.notification.entity.NotificationEntity;
import com.mannschaft.app.notification.repository.NotificationRepository;
import com.mannschaft.app.notification.service.NotificationInboxQueryService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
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
 * <p>取得の SQL（除外する種別・親チーム上限・題名と本文を読まないこと）は実 DB の {@code InboxFullReadIT}・
 * {@code NotificationTeamContentCapIT} が固定する。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("NotificationInboxAdapter 単体テスト")
class NotificationInboxAdapterTest {

    private static final Long USER_ID = 1L;

    private final NotificationRepository notificationRepository = mock(NotificationRepository.class);
    private final NotificationInboxRowRepository rowRepository = mock(NotificationInboxRowRepository.class);
    private final InboxPriorityNormalizer normalizer = new InboxPriorityNormalizer();

    private final NotificationInboxAdapter adapter =
            new NotificationInboxAdapter(new NotificationInboxQueryService(notificationRepository, rowRepository),
                    normalizer, new com.mannschaft.app.inbox.service.InboxDedupeKeyResolver());

    /** 受信箱に見える通知を、1 段目（判定用の行）・2 段目（中身）の両方で返すようにする。 */
    private void givenNotifications(List<NotificationEntity> notifications) {
        given(rowRepository.findRows(eq(USER_ID), eq(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL), anyInt()))
                .willReturn(notifications.stream().map(NotificationInboxAdapterTest::row).toList());
        org.mockito.Mockito.lenient().when(notificationRepository.findVisibleByUserIdAndIdIn(eq(USER_ID), any()))
                .thenReturn(notifications);
    }

    private static NotificationInboxRowView row(NotificationEntity n) {
        String actionUrl = ConfirmableNotificationLinks.inboxActionUrl(n);
        return new NotificationInboxRowView(n.getId(), n.getPriority().name(), n.isAlreadyRead(), null, null,
                n.getSourceType(), n.getSourceId(), actionUrl != null && !actionUrl.isBlank(),
                n.getCreatedAt().toInstant(ZoneOffset.UTC));
    }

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
    @DisplayName("INBOX_SNOOZE_REVIVAL 種別を除外して読む（自己増殖回避）")
    void fetch_excludesSnoozeRevivalType() {
        List<NotificationEntity> notifications = List.of(notification(100L, "t"));
        givenNotifications(notifications);

        List<InboxItemDto> result = InboxRowFixtures.read(adapter, USER_ID, 50);

        ArgumentCaptor<String> typeCaptor = ArgumentCaptor.forClass(String.class);
        verify(rowRepository).findRows(eq(USER_ID), typeCaptor.capture(), anyInt());
        assertThat(typeCaptor.getValue()).isEqualTo(InboxNotificationTypes.INBOX_SNOOZE_REVIVAL);

        assertThat(result).hasSize(1);
        assertThat(result.get(0).sourceType()).isEqualTo(InboxSourceType.NOTIFICATION);
        assertThat(result.get(0).sourceId()).isEqualTo(100L);
    }

    @Test
    @DisplayName("上限より 1 件多く読み、上限を超えていれば上限までの行と truncated を返す")
    void fetch_detectsTruncation() {
        givenNotifications(List.of(notification(1L, "a"), notification(2L, "b"), notification(3L, "c")));

        InboxSourceRows over = adapter.fetchRows(USER_ID, 2);
        InboxSourceRows exact = adapter.fetchRows(USER_ID, 3);

        verify(rowRepository).findRows(USER_ID, InboxNotificationTypes.INBOX_SNOOZE_REVIVAL, 3);
        assertThat(over.truncated()).isTrue();
        assertThat(over.rows()).extracting(InboxItemRow::sourceId).containsExactly(1L, 2L);
        assertThat(exact.truncated()).isFalse();
        assertThat(exact.rows()).hasSize(3);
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
        givenNotifications(List.of(confirmableNotificationRow(900L, 77L, null)));

        List<InboxItemDto> result = InboxRowFixtures.read(adapter, USER_ID, 50);

        assertThat(result).singleElement().satisfies(dto -> {
            assertThat(dto.actionUrl()).as("空の actionUrl を確認画面で補う").isEqualTo("/confirmations/77");
            assertThat(dto.canonicalRef()).as("受信者行と同じキーで畳む").isEqualTo("CONFIRMABLE_NOTIFICATION:77");
        });
    }

    @Test
    @DisplayName("CMP-261002-1602 AC1-1: actionUrl が空文字でも /confirmations/{親id} を補う")
    void fetch_confirmableNotificationRow_blankActionUrlIsFilled() {
        givenNotifications(List.of(confirmableNotificationRow(901L, 78L, "")));

        assertThat(InboxRowFixtures.read(adapter, USER_ID, 50)).singleElement()
                .extracting(InboxItemDto::actionUrl).isEqualTo("/confirmations/78");
    }

    @Test
    @DisplayName("CMP-261002-1602 AC1-7: CONFIRMABLE_NOTIFICATION でも actionUrl があればそのまま（上書きしない）")
    void fetch_confirmableNotificationRow_keepsExistingActionUrl() {
        givenNotifications(List.of(confirmableNotificationRow(902L, 79L, "/teams/1/schedules/9")));

        assertThat(InboxRowFixtures.read(adapter, USER_ID, 50)).singleElement()
                .extracting(InboxItemDto::actionUrl).isEqualTo("/teams/1/schedules/9");
    }

    @Test
    @DisplayName("CMP-261002-1602 非後退: CONFIRMABLE_NOTIFICATION 以外の通知は actionUrl が空でも補わない")
    void fetch_otherSourceTypeActionUrlUntouched() {
        NotificationEntity other = NotificationEntity.builder()
                .id(903L).userId(USER_ID).notificationType("GENERIC").priority(NotificationPriority.NORMAL)
                .title("t").body("b").sourceType("SURVEY").sourceId(5L).actionUrl(null)
                .isRead(false).createdAt(LocalDateTime.now()).build();
        givenNotifications(List.of(other));

        assertThat(InboxRowFixtures.read(adapter, USER_ID, 50)).singleElement()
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
        givenNotifications(List.of(alert));

        assertThat(InboxRowFixtures.read(adapter, USER_ID, 50)).singleElement()
                .extracting(InboxItemDto::actionUrl).isNull();
    }

    @Test
    @DisplayName("CMP-261002-1602: 受信者向けの 5 種類は確認画面を補い、送信者アラート・不明な種別・null は補わない")
    void resolveActionUrl_onlyRecipientTypesAreFilled() {
        for (String type : List.of("CONFIRMABLE_NOTIFICATION", "RECRUITMENT_PENALTY_APPLIED",
                "CONFIRMABLE_NOTIFICATION_REMINDER", "CONFIRMABLE_NOTIFICATION_REMINDER_1",
                "CONFIRMABLE_NOTIFICATION_REMINDER_2")) {
            assertThat(ConfirmableNotificationLinks.inboxActionUrl(null, "CONFIRMABLE_NOTIFICATION", 5L, type))
                    .as(type).isEqualTo("/confirmations/5");
        }
        for (String type : Arrays.asList("CONFIRMABLE_NOTIFICATION_SENDER_ALERT", "GENERIC", null)) {
            assertThat(ConfirmableNotificationLinks.inboxActionUrl(null, "CONFIRMABLE_NOTIFICATION", 5L, type))
                    .as(String.valueOf(type)).isNull();
        }
    }

    // ─────────────────────────────────────────────────────────────────
    // CMP-261124-0159 PR-N（F00 §20.3.1・AC-0159-39）: 読み出し時の親チーム上限は取得の SQL 自体が掛ける
    // （NotificationRepository#TEAM_CONTENT_CAP。実 DB で NotificationTeamContentCapIT が固定）
    // ─────────────────────────────────────────────────────────────────

    @Test
    @DisplayName("CMP-261124-0159 PR-N: isVisibleTo は本人に見える通知の取得（親チーム上限つき）が空なら false（不在と同じ）")
    void isVisibleTo_falseWhenHidden() {
        given(notificationRepository.findByIdAndUserId(300L, USER_ID)).willReturn(java.util.Optional.empty());

        assertThat(adapter.isVisibleTo(USER_ID, 300L)).isFalse();
    }
}
