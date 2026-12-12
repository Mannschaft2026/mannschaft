package com.mannschaft.app.common.websocket;

import java.util.Objects;
import java.util.Set;

/**
 * WebSocket の受信資格が変わりうる変更をしたことを知らせるイベント（CMP-261124-0159 PR-WS・F00 §20.5.5）。
 *
 * <p>在籍・ロール・公開範囲の変更はそれぞれのドメインイベントで拾う。本イベントはそれ以外の ACL の変更
 * （チャンネルメンバー行の削除など）を発行元のトランザクションの中で知らせるためのもの。受け手は
 * コミット前とコミット後の 2 回、キーの世代番号を上げ、コミット後に既存購読を再認可する。</p>
 *
 * @param keys 失効キー（{@link StompAccessKeys}）
 */
public record StompAccessInvalidatedEvent(Set<String> keys) {

    public StompAccessInvalidatedEvent {
        keys = Set.copyOf(Objects.requireNonNull(keys, "keys must not be null"));
    }
}
