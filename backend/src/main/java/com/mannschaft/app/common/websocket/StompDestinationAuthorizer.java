package com.mannschaft.app.common.websocket;

import java.util.Collection;
import java.util.HashSet;
import java.util.Set;

/**
 * チームに帰属しうる STOMP 宛先の「受信してよいか」の判定（CMP-261124-0159 PR-WS・F00 §20.5.5）。
 *
 * <p>各ドメインが自分の宛先について 1 つ実装する（チャット・コルクボード・試合速報・臨時休業確認）。同じ判定を
 * SUBSCRIBE の購読認可・送出直前の判定（{@code TeamContentOutboundGuardInterceptor}）・既存購読の再認可
 * （非公開化・除名・退会・ロール変更・ACL 変更の直後）の 3 か所で使い、経路ごとに認可がずれないようにする。</p>
 *
 * <p><b>SYSTEM_ADMIN の免除をしない</b>（F00 §20.2 の (b)。HTTP 要求の外の WebSocket は書き込みと読み取りを
 * 判別できないため、免除が効く側に入れない）。未ログイン（{@code userId == null}）は匿名として判定する。</p>
 */
public interface StompDestinationAuthorizer {

    /**
     * この判定器が受け持つ宛先か（宛先の形だけで決め、DB を引かない）。
     *
     * @param destination STOMP 宛先
     * @return 受け持つなら {@code true}
     */
    boolean handles(String destination);

    /**
     * 宛先の受信資格が依存する失効キー（{@link StompAccessKeys}）。購読の成立時に 1 回だけ求め、購読の寿命の間は使い回す。
     * 対象が存在しなければ空集合（その購読は {@link #permits} が常に偽になる）。
     *
     * @param destination STOMP 宛先（{@link #handles} が真のもの）
     * @return 失効キー
     */
    Set<String> invalidationKeys(String destination);

    /**
     * 利用者が今この宛先を受信してよいか（SUBSCRIBE の購読認可と同じ述語・免除なし）。
     *
     * @param userId      利用者 ID（未ログインは {@code null}）
     * @param destination STOMP 宛先（{@link #handles} が真のもの）
     * @return 受信してよければ {@code true}
     */
    boolean permits(Long userId, String destination);

    /**
     * 複数の利用者のうち、今この宛先を受信してよい利用者を返す（既存購読の再認可用の一括版。結果は {@link #permits} と一致）。
     *
     * <p>既定の実装は利用者ごとに {@link #permits} を呼ぶ。件数はこのノードでその宛先を購読している利用者の数で、
     * チーム単位の失効のたびに 1 回だけ走る。購読者が多くなりうる宛先（チャット・チームのコルクボード）は一括版で上書きする。</p>
     *
     * @param destination STOMP 宛先
     * @param userIds     利用者 ID（未ログインの {@code null} を含みうる）
     * @return 受信してよい利用者 ID（{@code null} を含みうる）
     */
    /**
     * 受信資格を失った（または外した直後の）購読者へも届けてよい<b>終了通知</b>か（CMP-261124-0159 PR-WS）。
     *
     * <p>本文の認可は緩めない。チャットの {@code /events} の削除・アーカイブ通知と、本人宛ての {@code MEMBER_KICKED} のように、
     * 購読していた画面を閉じる合図だけを、その購読（または本人）に限って通す。既定は通さない。</p>
     *
     * @param userId      購読者（未ログインは null）
     * @param destination STOMP 宛先
     * @param payload     フレームの本文
     * @return 終了通知として届けてよければ {@code true}
     */
    default boolean permitsTerminalNotice(Long userId, String destination, byte[] payload) {
        return false;
    }

    default Set<Long> filterPermitted(String destination, Collection<Long> userIds) {
        Set<Long> permitted = new HashSet<>();
        for (Long userId : new HashSet<>(userIds)) {
            if (permits(userId, destination)) {
                permitted.add(userId);
            }
        }
        return permitted;
    }
}
