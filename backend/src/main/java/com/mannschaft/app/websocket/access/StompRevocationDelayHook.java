package com.mannschaft.app.websocket.access;

import java.util.Set;

/**
 * 既存購読の再認可の直前に呼ぶ<b>試験専用</b>の差し込み口（CMP-261124-0159 PR-WS・AC-0159-37(5)・AC-0159-95）。
 *
 * <p>再認可・解除が遅れる、または失効通知が届かない状況を試験で作るためだけにある。本番のソースに実装を置かない
 * （実装はテストのソースにだけあり、{@code test} プロファイルでだけ登録される。番人 {@code WebSocketTeamDestinationCoverageTest}）。
 * 実装が無ければ何もしない。</p>
 */
public interface StompRevocationDelayHook {

    /**
     * 再認可の直前に呼ぶ。
     *
     * @param keys 失効キー
     * @return 再認可を続けるなら {@code true}（{@code false} は失効通知の欠落を模す）
     */
    boolean beforeRevocation(Set<String> keys);
}
