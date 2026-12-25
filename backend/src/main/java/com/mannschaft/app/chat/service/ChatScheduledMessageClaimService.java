package com.mannschaft.app.chat.service;

import com.mannschaft.app.chat.ChatMapper;
import com.mannschaft.app.chat.dto.MessageResponse;
import com.mannschaft.app.chat.entity.ChatMessageEntity;
import com.mannschaft.app.chat.repository.ChatMessageRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * 予約送信の「送信済み」を確定させる部品（名無しさん第1弾 CMP-261222-2300 N2・N8・AC16・AC22）。
 *
 * <p>予約日時が到来した未送信の予約メッセージに送信済みの印（{@code scheduled_sent_at}）を付けて返す。配信は
 * {@link ChatScheduledMessageBatchService} がこの確定の後に行う。配信が失敗しても送信済みの印は取り消さず、
 * 次回のバッチで二重に配らない（DB の確定を正とする）。チャットのリポジトリだけを使う
 * （送信者の在籍判定などの他ドメインの読み取りは、確定に入れない）。</p>
 *
 * <h3>確定は 1 件ずつ・条件付き UPDATE で行う（Codex 検分4回目 P1-1・P2-1）</h3>
 * <ul>
 *   <li><b>書き戻しの防止</b>: 送信済みの印はエンティティの保存では書かない列（{@code updatable = false}）にし、
 *       確定は {@link ChatMessageRepository#markScheduledSentIfDue} の条件付き UPDATE だけで行う。ピン留め・返信数・
 *       リアクション数・編集などが確定の前に読んだ古いエンティティを保存しても、確定済みの印は残る。</li>
 *   <li><b>循環待ちの防止</b>: 1 件ごとに UPDATE だけの短いトランザクションでコミットし、複数行のロックを同時に
 *       持たない。返信の削除（子の行ロック→親の更新）のように複数行をロックする処理があっても、確定はどの時点でも
 *       高々 1 行しかロックを持たず、他の行を待ちながらロックを持ち続けることがないので循環待ちにならない。
 *       1 件の確定が編集・削除のロックを待っても、先に確定した分のロックを抱えたまま待たない。</li>
 * </ul>
 *
 * <p>本クラスの {@link #claimDue} に {@code @Transactional} を付けないこと（付けると全件が 1 トランザクションに
 * まとまり、上の 2 点が崩れる）。</p>
 */
@Service
@RequiredArgsConstructor
public class ChatScheduledMessageClaimService {

    private final ChatMessageRepository messageRepository;
    private final ChatMapper chatMapper;

    /**
     * 予約日時が {@code now} 以前で未送信の予約メッセージを、1 件ずつ送信済みとして確定させる。
     *
     * <p>確定（更新件数 1）できたものだけを、確定のコミットの後に読み直して返す（確定を待っていた編集の後の本文で配る）。
     * 確定の直前に削除・確定されたものは更新件数 0 で返さない。確定の後・読み直しの前に削除されたものも返さない
     * （削除は確定済みの発言として通知されるので、受け手の画面に残らない）。</p>
     *
     * @param now 確定の日時（送信済みの印に使う）
     * @return 確定させたメッセージの応答（ID の昇順。送信者は生の ID のまま。コミットの後に名無し判定を済ませて配信する）
     */
    public List<MessageResponse> claimDue(LocalDateTime now) {
        List<Long> candidateIds = messageRepository.findPendingScheduledMessageIds(now);
        if (candidateIds.isEmpty()) {
            return List.of();
        }
        List<Long> claimed = new ArrayList<>();
        for (Long id : candidateIds) {
            // 1 件ずつ確定してコミットする（ループ内の照会だが、複数行のロックを同時に持たないための意図した 1 件ずつの
            // 更新。件数はバッチ 1 回の期限到来分に限られる）
            if (messageRepository.markScheduledSentIfDue(id, now) == 1) {
                claimed.add(id);
            }
        }
        if (claimed.isEmpty()) {
            return List.of();
        }
        return messageRepository.findAllById(claimed).stream()
                .sorted(Comparator.comparing(ChatMessageEntity::getId))
                .map(message -> chatMapper.toMessageResponseWithDetails(message, List.of(), List.of(), null))
                .toList();
    }
}
