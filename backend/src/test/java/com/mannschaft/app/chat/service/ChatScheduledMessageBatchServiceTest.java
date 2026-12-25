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

    @Test
    @DisplayName("チャンネルの取得に失敗したら、確定した全件を配信失敗として数え、配らない")
    void チャンネル取得の失敗() {
        given(claimService.claimDue(NOW)).willReturn(messages(10));
        given(channelRepository.findAllById(anyList())).willThrow(new IllegalStateException("DB 断"));

        assertThat(service.dispatchDue(NOW)).isEqualTo(new ChatScheduledMessageBatchService.DispatchResult(10, 10));
        verify(publisher, never()).publishCreated(any(), any());
    }

    @Test
    @DisplayName("配信用の組み立て（名無し判定）に失敗したら、確定した全件を配信失敗として数え、配らない")
    void 組み立ての失敗() {
        given(claimService.claimDue(NOW)).willReturn(messages(10));
        given(channelRepository.findAllById(anyList())).willReturn(List.of());
        given(presenter.forBroadcast(anyMap(), anyList())).willThrow(new IllegalStateException("在籍の照会に失敗"));

        assertThat(service.dispatchDue(NOW)).isEqualTo(new ChatScheduledMessageBatchService.DispatchResult(10, 10));
        verify(publisher, never()).publishCreated(any(), any());
    }

    @Test
    @DisplayName("送出の失敗（false・例外）は 1 件ずつ数え、残りの件の配信は続ける")
    void 送出の失敗() {
        List<MessageResponse> confirmed = messages(3);
        given(claimService.claimDue(NOW)).willReturn(confirmed);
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
        given(claimService.claimDue(NOW)).willReturn(List.of());

        assertThat(service.dispatchDue(NOW)).isEqualTo(new ChatScheduledMessageBatchService.DispatchResult(0, 0));
        verify(channelRepository, never()).findAllById(anyList());
    }
}
