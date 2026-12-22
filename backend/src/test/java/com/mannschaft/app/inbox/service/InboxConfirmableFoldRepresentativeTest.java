package com.mannschaft.app.inbox.service;

import com.mannschaft.app.inbox.InboxPriority;
import com.mannschaft.app.inbox.InboxSourceType;
import com.mannschaft.app.inbox.InboxState;
import com.mannschaft.app.inbox.dto.InboxItemDto;
import com.mannschaft.app.inbox.dto.InboxItemRef;
import com.mannschaft.app.inbox.dto.InboxPageResponse;
import com.mannschaft.app.inbox.repository.InboxItemStateRepository;
import com.mannschaft.app.inbox.repository.InboxLabelLinkRepository;
import com.mannschaft.app.inbox.repository.NotificationLabelRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;

/**
 * CMP-261002-1602 AC1-9（試練 / red 先行）: 同じ確認通知はインボックスで 1 枚に畳まれ、
 * <b>代表の行のリンクは正しい</b>（actionUrl が空でない行を代表にする）。
 *
 * <p>現状の畳み込みは {@code ITEM_ORDER}（priority・新着）の最上位を代表にするため、actionUrl が空の
 * 行が代表に選ばれると、畳んだカードのリンクが空になる（押しても行き先が無い）。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("InboxAggregationService: 確認通知の名寄せの代表（CMP-261002-1602）")
class InboxConfirmableFoldRepresentativeTest {

    private static final Long USER_ID = 1L;
    private static final String REF = "CONFIRMABLE_NOTIFICATION:42";

    @Mock private InboxSourceAdapter notificationAdapter;
    @Mock private InboxSourceAdapter confirmableAdapter;
    @Mock private InboxPriorityNormalizer priorityNormalizer;
    @Mock private InboxItemStateRepository itemStateRepository;
    @Mock private InboxLabelLinkRepository labelLinkRepository;
    @Mock private NotificationLabelRepository labelRepository;
    @Mock private InboxLabelSuggestionRules suggestionRules;

    private InboxAggregationService service;

    @BeforeEach
    void setUp() {
        given(notificationAdapter.sourceType()).willReturn(InboxSourceType.NOTIFICATION);
        given(confirmableAdapter.sourceType()).willReturn(InboxSourceType.CONFIRMABLE);
        given(suggestionRules.suggest(any(), any())).willReturn(List.of());
        service = new InboxAggregationService(
                List.of(notificationAdapter, confirmableAdapter),
                priorityNormalizer, itemStateRepository, labelLinkRepository, labelRepository, suggestionRules,
                org.mockito.Mockito.mock(com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard.class));
    }

    private static InboxItemDto item(InboxSourceType type, Long sourceId, InboxPriority priority,
                                     LocalDateTime occurredAt, String actionUrl) {
        String selfKey = type.name() + ":" + sourceId;
        return new InboxItemDto(selfKey, type, sourceId, "確認してください", "本文", priority, null, actionUrl,
                occurredAt, InboxState.UNREAD, null, List.of(), REF, 1, List.of(new InboxItemRef(type, sourceId)));
    }

    @Test
    @DisplayName("AC1-9: 並び順で上位の行の actionUrl が空でも、代表のリンクは空でない行のもの（/confirmations/42）")
    void representativeHasNonBlankActionUrl() {
        LocalDateTime now = LocalDateTime.now();
        // 通知行のほうが priority が高く新しい（ITEM_ORDER 上位）が、actionUrl は空。
        given(notificationAdapter.fetch(anyLong(), anyInt())).willReturn(List.of(
                item(InboxSourceType.NOTIFICATION, 900L, InboxPriority.URGENT, now, null)));
        given(confirmableAdapter.fetch(anyLong(), anyInt())).willReturn(List.of(
                item(InboxSourceType.CONFIRMABLE, 700L, InboxPriority.NORMAL, now.minusMinutes(5), "/confirmations/42")));

        InboxPageResponse page = service.getInbox(USER_ID, null, null, null, null, 0, 20);

        assertThat(page.items()).as("同じ確認通知は 1 枚に畳まれる").singleElement().satisfies(card -> {
            assertThat(card.groupCount()).isEqualTo(2);
            assertThat(card.actionUrl()).as("代表のリンクは空でない").isEqualTo("/confirmations/42");
        });
    }

    @Test
    @DisplayName("AC1-9: 空文字の actionUrl も「空」とみなし、代表にしない")
    void blankActionUrlIsNotRepresentative() {
        LocalDateTime now = LocalDateTime.now();
        given(notificationAdapter.fetch(anyLong(), anyInt())).willReturn(List.of(
                item(InboxSourceType.NOTIFICATION, 901L, InboxPriority.URGENT, now, " ")));
        given(confirmableAdapter.fetch(anyLong(), anyInt())).willReturn(List.of(
                item(InboxSourceType.CONFIRMABLE, 701L, InboxPriority.NORMAL, now.minusMinutes(5), "/confirmations/42")));

        InboxPageResponse page = service.getInbox(USER_ID, null, null, null, null, 0, 20);

        assertThat(page.items()).singleElement()
                .extracting(InboxItemDto::actionUrl).isEqualTo("/confirmations/42");
    }

    @Test
    @DisplayName("殿の判断（非後退）: 種類で絞るとき、代表が別の種類でも、畳んだ中に該当の種類の行があればカードを出す")
    void sourceTypeFilterMatchesAnyGroupMember() {
        LocalDateTime now = LocalDateTime.now();
        // 両方とも actionUrl がある → 代表は ITEM_ORDER 上位の通知行（NOTIFICATION）になる。
        given(notificationAdapter.fetch(anyLong(), anyInt())).willReturn(List.of(
                item(InboxSourceType.NOTIFICATION, 902L, InboxPriority.URGENT, now, "/confirmations/42")));
        given(confirmableAdapter.fetch(anyLong(), anyInt())).willReturn(List.of(
                item(InboxSourceType.CONFIRMABLE, 702L, InboxPriority.NORMAL, now.minusMinutes(5), "/confirmations/42")));

        InboxPageResponse confirmableOnly =
                service.getInbox(USER_ID, null, null, List.of(InboxSourceType.CONFIRMABLE), null, 0, 20);
        assertThat(confirmableOnly.items()).as("確認必須で絞っても、確認通知の行を含むカードは出る")
                .singleElement().satisfies(card -> {
                    assertThat(card.sourceType()).as("代表は通知行").isEqualTo(InboxSourceType.NOTIFICATION);
                    assertThat(card.groupMembers()).contains(new InboxItemRef(InboxSourceType.CONFIRMABLE, 702L));
                });

        InboxPageResponse notificationOnly =
                service.getInbox(USER_ID, null, null, List.of(InboxSourceType.NOTIFICATION), null, 0, 20);
        assertThat(notificationOnly.items()).as("代表の種類で絞った場合も従来どおり出る").hasSize(1);

        InboxPageResponse mentionOnly =
                service.getInbox(USER_ID, null, null, List.of(InboxSourceType.MENTION), null, 0, 20);
        assertThat(mentionOnly.items()).as("どの行も該当しない種類では出ない").isEmpty();
    }
}
