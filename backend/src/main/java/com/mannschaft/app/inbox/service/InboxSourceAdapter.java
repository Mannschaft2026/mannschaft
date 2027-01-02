package com.mannschaft.app.inbox.service;

import com.mannschaft.app.inbox.InboxSourceType;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * F04.11 統合通知インボックス：ソースアダプタ・インターフェース。
 *
 * <p>各通知ソース（5 種）を受信箱の共通の形に変換する。新ソース追加は「アダプタ 1 実装の追加」で済む（保守性）。
 * 読み取りのみ・書き込み越境なし（CLAUDE.md 原則5）。設計書: 03_business_logic.md §2・§4。</p>
 *
 * <p><b>2 段で読む（CMP-270101-0901）</b>: 状態・種類・優先度・ラベルの絞り込みは集約サービスが名寄せの後に行うので、
 * 新しい N 件だけを先に取ると、絞り込みに当たる古い項目が消える。1 段目（{@link #fetchRows}）は見える項目すべてを
 * 判定に要る列だけで返し、2 段目（{@link #fetchContents}）は表示する 1 ページ分だけ題名・本文・行き先を返す。</p>
 */
public interface InboxSourceAdapter {

    /**
     * このアダプタが担当するソース種別を返す。
     */
    InboxSourceType sourceType();

    /**
     * 1 段目: 本人にいま見える項目すべてを、判定に要る列だけで返す（題名・本文は読まない）。
     *
     * <p>{@code maxItems} は異常な件数からメモリを守る安全弁。{@code maxItems + 1} 件まで読み、超えていれば
     * {@link InboxSourceRows#truncated()} を立てる（黙って切り捨てない）。</p>
     *
     * @param userId   対象ユーザーID
     * @param maxItems このソースから返す最大件数（1 以上）
     * @return 判定用の行と、打ち切ったか
     */
    InboxSourceRows fetchRows(Long userId, int maxItems);

    /**
     * 2 段目: 指定した項目の題名・抜粋・行き先を返す。1 段目と同じ見える条件を掛け直し、1 段目の後に消えた項目は
     * 結果に含めない（例外にしない）。
     *
     * @param userId    対象ユーザーID
     * @param sourceIds 1 段目で返した各ソース PK（1 件以上・1 ページ分）
     * @return 各ソース PK → 中身
     */
    Map<Long, InboxItemContent> fetchContents(Long userId, List<Long> sourceIds);

    /**
     * 指定通知（{@code sourceId}）が当該ユーザーに可視か判定する（IDOR 防止・triage 書き込み前検証）。
     *
     * <p>一覧取得と同じ可視性ロジックを再利用し、本人宛てでない通知への triage/ラベル付与を弾く
     * （設計書 04_security_operations.md §1.2）。</p>
     *
     * @param userId   対象ユーザーID
     * @param sourceId 各ソース PK
     * @return 本人に可視なら true
     */
    boolean isVisibleTo(Long userId, Long sourceId);

    /**
     * 1 件の名寄せキー（{@code canonicalRef}）を返す（CMP-261231-2120）。取得の上限で索引に載らなかった項目をスヌーズするとき、
     * 畳まれる相手を引くために使う。本人に見えない・引けないソースは空。
     *
     * @param userId   対象ユーザーID
     * @param sourceId 各ソース PK
     * @return 名寄せキー
     */
    default Optional<String> canonicalRefOf(Long userId, Long sourceId) {
        return Optional.empty();
    }
}
