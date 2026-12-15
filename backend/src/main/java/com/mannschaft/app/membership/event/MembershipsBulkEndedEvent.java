package com.mannschaft.app.membership.event;

import java.util.List;
import java.util.Objects;

/**
 * 複数の在籍を一括で終えたことを知らせるイベント（CMP-261124-0159・F01.2 03「非公開化フロー」手順 5・精査 M-4）。
 *
 * <p>非公開化で在籍サポーター全員を外すとき、人数分の {@code MembershipChangedEvent} を同期で発行すると
 * 1 トランザクションの中で人数に比例した後始末が走る。そこで終了の事実を 1 件のイベントにまとめて発行し、
 * 既存の後始末リスナーへはコミット後に非同期のアダプタ（{@code MembershipsBulkEndedEventAdapter}）が
 * 1,000 人単位で渡す。発行元のトランザクションがロールバックしたら届かない。</p>
 *
 * @param scopeType スコープ種別（{@code ScopeType#name()}。非公開化では {@code TEAM}）
 * @param scopeId   スコープ ID
 * @param ended     終えた在籍（user_id と在籍 ID）。空にしない
 * @param reason    一括で終えた理由
 * @param endedAt   在籍を終えた瞬間（{@code left_at} と同じ時刻。null 可）。遅れて届く後始末を終えた加入期間に限るために使う
 */
public record MembershipsBulkEndedEvent(
        String scopeType,
        Long scopeId,
        List<EndedMembership> ended,
        Reason reason,
        java.time.Instant endedAt
) {

    /** 終了時刻を載せない形（購読側は終了時刻で絞らない）。 */
    public MembershipsBulkEndedEvent(String scopeType, Long scopeId, List<EndedMembership> ended, Reason reason) {
        this(scopeType, scopeId, ended, reason, null);
    }

    public MembershipsBulkEndedEvent {
        Objects.requireNonNull(scopeType, "scopeType must not be null");
        Objects.requireNonNull(scopeId, "scopeId must not be null");
        Objects.requireNonNull(reason, "reason must not be null");
        ended = List.copyOf(Objects.requireNonNull(ended, "ended must not be null"));
        if (ended.isEmpty()) {
            throw new IllegalArgumentException("ended must not be empty");
        }
    }

    /** 終えた在籍 1 件（利用者 ID と在籍 ID）。 */
    public record EndedMembership(Long userId, Long membershipId) {

        public EndedMembership {
            Objects.requireNonNull(userId, "userId must not be null");
            Objects.requireNonNull(membershipId, "membershipId must not be null");
        }
    }

    /** 一括で終えた理由。 */
    public enum Reason {
        /** チームの公開範囲を「メンバー限定」に変えたため（F01.2 03「非公開化フロー」）。 */
        MEMBERS_ONLY_TRANSITION
    }
}
