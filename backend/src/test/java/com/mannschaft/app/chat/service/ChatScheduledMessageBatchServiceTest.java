package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.repository.ChatChannelRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 予約配信の確定後の失敗の数え方（名無しさん第1弾 CMP-261222-2300 N8・AC16、Codex 検分 P2-6）。
 *
 * <p>送信済みの確定（コミット）の後は、チャンネル取得・組み立て・送出のどこで失敗しても例外で集計を失わず、
 * 配れなかった件数を配信失敗件数として返す。組み立てに失敗したら 1 件も配らない（本名を流さない）。</p>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("ChatScheduledMessageBatchService: 確定後の失敗は配信失敗件数として数える")
class ChatScheduledMessageBatchServiceTest {

    private static final LocalDateTime NOW = LocalDateTime.of(2026, 12, 25, 10, 0);

    @Mock private ChatScheduledMessageClaimService claimService;
    @Mock private ChatChannelRepository channelRepository;
    @Mock private ChatMessagePublisher publisher;
    @Mock private ChatMessagePresenter presenter;
    @InjectMocks private ChatScheduledMessageBatchService service;

    private static List<MessageResponse> messages(int n) {
        return java.util.stream.LongStream.rangeClosed(1, n)
                .mapToObj(id -> MessageResponse.builder().id(id).channelId(7L).build()).toList();
    }

    private static ChatScheduledMessageClaimService.ClaimResult claimed(List<MessageResponse> messages) {
        return new ChatScheduledMessageClaimService.ClaimResult(messages, messages.size(), 0, 0);
    }

    @Test
    @DisplayName("P2-1（検分5回目）: 確定の途中で一部の候補が失敗しても、確定できた分は配り、確定失敗を数える")
    void 確定途中の失敗でも確定分は配る() {
        List<MessageResponse> confirmed = messages(1);
        given(claimService.claimDue(NOW)).willReturn(new ChatScheduledMessageClaimService.ClaimResult(confirmed, 1, 1, 0));
        given(channelRepository.findAllById(anyList())).willReturn(List.of());
        given(presenter.forBroadcast(anyMap(), anyList())).willReturn(confirmed);
        given(publisher.publishCreated(eq(7L), eq(confirmed.get(0)))).willReturn(true);

        assertThat(service.dispatchDue(NOW)).isEqualTo(new ChatScheduledMessageBatchService.DispatchResult(1, 0, 1));
        verify(publisher).publishCreated(eq(7L), eq(confirmed.get(0)));
    }

    @Test
    @DisplayName("P2-1（検分5回目）: 確定後の読み直しに失敗した分は配信失敗に数える")
    void 読み直しの失敗は配信失敗() {
        given(claimService.claimDue(NOW)).willReturn(new ChatScheduledMessageClaimService.ClaimResult(List.of(), 2, 0, 2));

        assertThat(service.dispatchDue(NOW)).isEqualTo(new ChatScheduledMessageBatchService.DispatchResult(2, 2, 0));
        verify(publisher, never()).publishCreated(any(), any());
    }

    @Test
    @DisplayName("P2-1（検分5回目）: 確定失敗が 1 件でもあれば、集計の後に送出してバッチ管理に失敗として記録させる")
    void 確定失敗はバッチの失敗として送出する() {
        given(claimService.claimDue(any())).willReturn(new ChatScheduledMessageClaimService.ClaimResult(List.of(), 0, 1, 0));

        assertThatThrownBy(service::processScheduledMessages)
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("確定失敗=1件");
    }

    @Test
    @DisplayName("チャンネルの取得に失敗したら、確定した全件を配信失敗として数え、配らない")
    void チャンネル取得の失敗() {
        given(claimService.claimDue(NOW)).willReturn(claimed(messages(10)));
        given(channelRepository.findAllById(anyList())).willThrow(new IllegalStateException("DB 断"));

        assertThat(service.dispatchDue(NOW)).isEqualTo(new ChatScheduledMessageBatchService.DispatchResult(10, 10));
        verify(publisher, never()).publishCreated(any(), any());
    }

    @Test
    @DisplayName("配信用の組み立て（名無し判定）に失敗したら、確定した全件を配信失敗として数え、配らない")
    void 組み立ての失敗() {
        given(claimService.claimDue(NOW)).willReturn(claimed(messages(10)));
        given(channelRepository.findAllById(anyList())).willReturn(List.of());
        given(presenter.forBroadcast(anyMap(), anyList())).willThrow(new IllegalStateException("在籍の照会に失敗"));

        assertThat(service.dispatchDue(NOW)).isEqualTo(new ChatScheduledMessageBatchService.DispatchResult(10, 10));
        verify(publisher, never()).publishCreated(any(), any());
    }

    @Test
    @DisplayName("送出の失敗（false・例外）は 1 件ずつ数え、残りの件の配信は続ける")
    void 送出の失敗() {
        List<MessageResponse> confirmed = messages(3);
        given(claimService.claimDue(NOW)).willReturn(claimed(confirmed));
        given(channelRepository.findAllById(anyList())).willReturn(List.of());
        given(presenter.forBroadcast(anyMap(), anyList())).willReturn(confirmed);
        given(publisher.publishCreated(eq(7L), eq(confirmed.get(0)))).willReturn(false);
        given(publisher.publishCreated(eq(7L), eq(confirmed.get(1)))).willThrow(new IllegalStateException("送出失敗"));
        given(publisher.publishCreated(eq(7L), eq(confirmed.get(2)))).willReturn(true);

        assertThat(service.dispatchDue(NOW)).isEqualTo(new ChatScheduledMessageBatchService.DispatchResult(3, 2));
    }

    @Test
    @DisplayName("確定が 0 件なら何もしない")
    void 確定なし() {
        given(claimService.claimDue(NOW)).willReturn(claimed(List.of()));

        assertThat(service.dispatchDue(NOW)).isEqualTo(new ChatScheduledMessageBatchService.DispatchResult(0, 0));
        verify(channelRepository, never()).findAllById(anyList());
    }

    @Test
    @DisplayName("P2-1: 配信失敗が 1 件でもあれば、集計の後に送出してバッチ管理に失敗として記録させる（確定はコミット済み）")
    void 配信失敗はバッチの失敗として送出する() {
        List<MessageResponse> confirmed = messages(2);
        given(claimService.claimDue(any())).willReturn(claimed(confirmed));
        given(channelRepository.findAllById(anyList())).willReturn(List.of());
        given(presenter.forBroadcast(anyMap(), anyList())).willReturn(confirmed);
        given(publisher.publishCreated(eq(7L), eq(confirmed.get(0)))).willReturn(true);
        given(publisher.publishCreated(eq(7L), eq(confirmed.get(1)))).willReturn(false);

        assertThatThrownBy(service::processScheduledMessages)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("確定=2件").hasMessageContaining("配信失敗=1件");
        // 送出は集計の後: 失敗した件の後も残りを配り終えている
        verify(publisher).publishCreated(eq(7L), eq(confirmed.get(1)));
    }

    @Test
    @DisplayName("P2-1: 配信失敗が無ければ確定件数を返す（バッチ管理の処理件数になる）")
    void 正常時は確定件数を返す() {
        List<MessageResponse> confirmed = messages(3);
        given(claimService.claimDue(any())).willReturn(claimed(confirmed));
        given(channelRepository.findAllById(anyList())).willReturn(List.of());
        given(presenter.forBroadcast(anyMap(), anyList())).willReturn(confirmed);
        given(publisher.publishCreated(eq(7L), any())).willReturn(true);

        assertThat(service.processScheduledMessages()).isEqualTo(3);
    }
}
