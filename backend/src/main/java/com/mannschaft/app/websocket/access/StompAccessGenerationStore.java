package com.mannschaft.app.websocket.access;

import java.util.Collection;
import java.util.List;

/**
 * 失効キー（{@link com.mannschaft.app.common.websocket.StompAccessKeys}）ごとの世代番号（CMP-261124-0159 PR-WS・F00 §20.5.5）。
 *
 * <p>送出ガードはメモを作るときの世代と送出時の世代を照合し、一致しなければ DB で再判定する。世代は数値の加算ではなく
 * 毎回新しい乱数値に置き換える（ストアが値を失って数え直しても、古いメモと偶然一致しない）。</p>
 *
 * <p>relay 無効（単一ノード）はノード内の表、relay 有効（複数ノード）は Valkey に置き、全ノードで同じ世代を見る。
 * 取得に失敗したら例外を投げる（送出ガードは送らない側に倒す。fail-closed）。</p>
 */
public interface StompAccessGenerationStore {

    /** 一度も上げていないキーの世代。 */
    String INITIAL = "0";

    /**
     * キーの現在の世代を、引数と同じ順で返す（relay 有効時は Valkey への問い合わせ 1 回）。
     *
     * @param keys 失効キー
     * @return 世代（一度も上げていないキーは {@link #INITIAL}）
     * @throws RuntimeException 世代を取得できない（Valkey 不通など）
     */
    List<String> current(List<String> keys);

    /**
     * キーの世代を上げる（新しい値に置き換える。relay 有効時は Valkey への書き込み 1 回）。
     *
     * @param keys 失効キー
     * @throws RuntimeException 書き込めない（Valkey 不通など）
     */
    void bump(Collection<String> keys);

    /** 失効処理中の世代の接頭辞（{@code PENDING:<作成時刻ミリ秒>:<乱数>}）。 */
    String PENDING_PREFIX = "PENDING:";

    /**
     * 失効処理中の世代の有効時間。発行元のトランザクションがこの時間内にコミットもロールバックも確定させずにノードが落ちた
     * 場合でも、配信を永久に止めない（過ぎたら通常の世代と同じく DB で再判定する）。
     */
    long PENDING_TTL_MILLIS = 120_000L;

    /**
     * キーを「失効処理中」にする（コミット前に呼ぶ。コミットかロールバックが確定したら {@link #bump} で通常の世代へ戻す）。
     * 失効処理中のキーに依存する購読へは、許可メモがあっても送らない（fail-closed。CMP-261124-0159 PR-WS）。
     *
     * @param keys 失効キー
     * @throws RuntimeException 書き込めない（Valkey 不通など）
     */
    default void markPending(Collection<String> keys) {
        bumpTo(keys, PENDING_PREFIX + System.currentTimeMillis() + ":" + java.util.UUID.randomUUID());
    }

    /**
     * キーの世代を指定した値にする（{@link #markPending} の実装用）。
     *
     * @param keys       失効キー
     * @param generation 世代
     */
    void bumpTo(Collection<String> keys, String generation);

    /**
     * 世代が「失効処理中」で、まだ有効時間内か。
     *
     * @param generation 世代
     * @param nowMillis  現在時刻（ミリ秒）
     * @return 失効処理中なら true
     */
    static boolean isActivePending(String generation, long nowMillis) {
        if (generation == null || !generation.startsWith(PENDING_PREFIX)) {
            return false;
        }
        int end = generation.indexOf(':', PENDING_PREFIX.length());
        if (end < 0) {
            return true;
        }
        try {
            long createdAt = Long.parseLong(generation.substring(PENDING_PREFIX.length(), end));
            return nowMillis - createdAt < PENDING_TTL_MILLIS;
        } catch (NumberFormatException e) {
            return true;
        }
    }
}
