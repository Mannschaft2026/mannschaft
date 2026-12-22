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

    /** 失効処理中のキーについて {@link #current} が返す値の接頭辞（{@code PENDING:<処理中の数>}）。 */
    String PENDING_PREFIX = "PENDING:";

    /**
     * 失効処理中の印の有効時間。発行元のトランザクションがこの時間内にコミットもロールバックも確定させずにノードが落ちた
     * 場合でも、配信を永久に止めない（印ごとに数え、過ぎた印だけを数えない）。
     */
    long PENDING_TTL_MILLIS = 120_000L;

    /**
     * キーの現在の世代を、引数と同じ順で返す（relay 有効時は Valkey への問い合わせ 1 回）。失効処理中の印が 1 つでも
     * 有効なキーは {@link #PENDING_PREFIX} で始まる値を返す。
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

    /**
     * キーに、処理ごとの「失効処理中」の印を足し、<b>同時に世代も上げる</b>（コミット直前に呼ぶ）。同じキーへの処理が重なっても、
     * 印は処理ごとに数える。世代も上げるので、印が何らかの理由で失われても、印を足す前の世代の許可メモには二度と一致しない。
     * 印は呼び出し側が書き込みの前に作って保持する（書き込みの結果が分からない〔タイムアウト〕ときも、同じ印で後始末できるように）。
     *
     * @param keys  失効キー
     * @param token 印（呼び出し側が作る一意な値。{@link #endPending} で自分の印だけを外すために使う）
     * @throws RuntimeException 書き込めない・結果が分からない（Valkey 不通・タイムアウトなど）
     */
    void beginPending(Collection<String> keys, String token);

    /**
     * 自分の印だけを外し、世代を上げる（コミット・ロールバックの確定後に呼ぶ）。世代の更新と印の取り外しは原子的に行う。
     * 他の処理の印が残っていれば、そのキーは失効処理中のまま。
     *
     * @param keys  失効キー
     * @param token {@link #beginPending} が返した印
     * @throws RuntimeException 書き込めない（Valkey 不通など）
     */
    void endPending(Collection<String> keys, String token);

    /**
     * 書き込みの失敗が「<b>書き込みが実行されなかった</b>」と確定しているか（接続できなかった等）。確定していない失敗
     * （タイムアウトなど結果が分からないもの）は false を返し、呼び出し側は書けていたかもしれない印として後始末する。
     *
     * @param failure 書き込みの失敗
     * @return 実行されなかったと確定していれば true
     */
    default boolean isDefinitelyNotWritten(RuntimeException failure) {
        return false;
    }

    /**
     * 世代が「失効処理中」か。
     *
     * @param generation {@link #current} が返した世代
     * @return 失効処理中なら true
     */
    static boolean isPending(String generation) {
        return generation != null && generation.startsWith(PENDING_PREFIX);
    }
}
