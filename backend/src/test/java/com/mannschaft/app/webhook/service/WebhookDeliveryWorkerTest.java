package com.mannschaft.app.webhook.service;

import com.mannschaft.app.webhook.WebhookDeliveryFormat;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Queue;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith({MockitoExtension.class, OutputCaptureExtension.class})
@DisplayName("送信 Webhook の worker と起動")
class WebhookDeliveryWorkerTest {

    private static final Instant NOW = Instant.parse("2026-12-26T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final WebhookSendResult OK = new WebhookSendResult(200, null);

    @Mock
    private WebhookDeliveryStore store;
    @Mock
    private WebhookSubjectResolver subjectResolver;
    @Mock
    private WebhookSender sender;
    @Mock
    private WebhookDeliveryGate gate;

    private WebhookDeliveryWorker worker;

    @BeforeEach
    void setUp() {
        worker = new WebhookDeliveryWorker(store, subjectResolver, sender, gate, CLOCK);
    }

    @Test
    @DisplayName("送信中にサーバーの停止で中断されたら、結果を書かずに終わる（宛先の失敗にしない）")
    void 中断は失敗にしない() {
        ClaimedWebhookDelivery delivery = delivery(1);
        when(gate.isOpen()).thenReturn(true);
        when(store.claimNext(CLOCK)).thenReturn(Optional.of(delivery));
        when(subjectResolver.isStillDeliverable(delivery)).thenReturn(true);
        when(sender.send(delivery)).thenAnswer(call -> {
            Thread.currentThread().interrupt();
            return WebhookSendResult.noResponse(WebhookDeliveryFailure.CONNECTION);
        });

        worker.drain(() -> { });

        assertThat(Thread.interrupted()).as("中断の印を残したまま終わる").isTrue();
        verify(store).claimNext(CLOCK);
        verify(store, never()).recordResult(any(), any(), any());
    }

    @Test
    @DisplayName("1件の処理が例外で終わっても次の行を送り、ログに URL と鍵を出さない")
    void 例外でも次を送る(CapturedOutput output) {
        ClaimedWebhookDelivery broken = delivery(1);
        ClaimedWebhookDelivery next = delivery(2);
        when(gate.isOpen()).thenReturn(true);
        when(store.claimNext(CLOCK)).thenReturn(Optional.of(broken), Optional.of(next), Optional.empty());
        when(subjectResolver.isStillDeliverable(broken)).thenThrow(new IllegalStateException("DB に繋がらない"));
        when(subjectResolver.isStillDeliverable(next)).thenReturn(true);
        when(sender.send(next)).thenReturn(OK);
        when(store.recordResult(next, OK, NOW)).thenReturn(true);

        worker.drain(() -> { });

        verify(sender, never()).send(broken);
        verify(store).recordResult(next, OK, NOW);
        assertThat(output.getAll()).contains("logId=1").doesNotContain("url-secret", "signing-secret");
    }

    @Test
    @DisplayName("1件取れるたびに次の worker を起こし、待ちが無ければ止まる。記録直後の起こしは設定で止められる")
    void 起動の連鎖() {
        when(gate.isOpen()).thenReturn(true);
        when(store.claimNext(CLOCK)).thenReturn(Optional.of(delivery(1)), Optional.empty());
        Queue<Runnable> pool = new ArrayDeque<>();
        List<Integer> sizes = new ArrayList<>();

        new WebhookDeliveryDispatcher(pool::add, worker, false).wakeUp();
        assertThat(pool).as("止めているときは起こさない").isEmpty();

        new WebhookDeliveryDispatcher(pool::add, worker, true).wakeUp();
        while (!pool.isEmpty()) {
            sizes.add(pool.size());
            pool.remove().run();
        }
        assertThat(sizes).as("1件取れたので次を1つ起こし、次は空なので起こさない").containsExactly(1, 1);
    }

    private static ClaimedWebhookDelivery delivery(long logId) {
        return new ClaimedWebhookDelivery(logId, UUID.randomUUID(), "event", "team.member.joined", "{}", 9L, "TEAM",
                1L, "https://203.0.113.10/url-secret", "signing-secret", 5000,
                WebhookDeliveryFormat.GENERIC);
    }
}
