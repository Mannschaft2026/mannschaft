package com.mannschaft.app.common.websocket;

/**
 * WebSocket の受信資格の失効キー（CMP-261124-0159 PR-WS・F00 §20.5.5）。
 *
 * <p>購読はそれが依存するキー（チーム・組織・チャンネル）を持ち、キーの世代番号が変わると送出ガードがメモを捨てて
 * 再判定し、再認可で解除する。キーは「どの変更で失効するか」の単位で、資格そのものではない。</p>
 */
public final class StompAccessKeys {

    private StompAccessKeys() {
    }

    /**
     * スコープ（チーム・組織）のキー。公開範囲の変更・在籍の終了・ロール変更で失効する。
     *
     * @param scopeType {@code TEAM} / {@code ORGANIZATION}（大文字小文字は問わない）
     * @param scopeId   スコープ ID
     * @return キー
     */
    public static String scope(String scopeType, Long scopeId) {
        return scopeType.toUpperCase(java.util.Locale.ROOT) + ":" + scopeId;
    }

    /** チームのキー。 */
    public static String team(Long teamId) {
        return scope("TEAM", teamId);
    }

    /**
     * 試合のキー。試合の帰属（対戦相手など閲覧資格を決める値）の変更で失効する。
     *
     * @param matchId 試合 ID
     * @return キー
     */
    public static String match(java.util.UUID matchId) {
        return "MATCH:" + matchId;
    }

    /**
     * チャンネルのキー。チャンネルメンバー行の削除（kick・退出）で失効する。
     *
     * @param channelId チャンネル ID
     * @return キー
     */
    public static String channel(Long channelId) {
        return "CHANNEL:" + channelId;
    }
}
