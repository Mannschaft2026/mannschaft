package com.mannschaft.app.payment.entity;

import com.mannschaft.app.common.entity.UuidV7Entity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 適格喪失の日次整合バッチのカーソル（キーごとに 1 行）。CMP-261203-1520 再検分 SF3・SF-C。
 *
 * <p>前回の最後に評価した契約 ID を残し、翌回はその次から評価する（上限・期限で打ち切っても全契約が順に巡る）。
 * 走査は 2 つあり、キーで行を分ける: {@link #KEY_UNRESERVED}（期末解約が未予約の契約の適格再判定。件数の上限で打ち切る）と
 * {@link #KEY_RESERVED}（予約中の契約の Stripe 突き合わせ。期限・Stripe 連続失敗で打ち切ったときだけ位置が残る）。
 * 末尾まで読み切ったら {@code lastId} を {@code null} に戻して先頭から始め直す。主キーは UuidV7、
 * キーごとに 1 行であることは固有キー {@code cursor_key}（UNIQUE）で保証する。</p>
 */
@Entity
@Table(name = "membership_eligibility_reconcile_cursors")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MembershipEligibilityReconcileCursorEntity extends UuidV7Entity {

    /** 未予約の契約の適格再判定のカーソル。 */
    public static final String KEY_UNRESERVED = "ELIGIBILITY_RECONCILE";

    /** 予約中の契約の Stripe 突き合わせのカーソル（打ち切ったときだけ位置が残る）。 */
    public static final String KEY_RESERVED = "ELIGIBILITY_RECONCILE_RESERVED";

    @Column(name = "cursor_key", nullable = false, length = 50, updatable = false)
    private String cursorKey;

    @Column(name = "last_id", columnDefinition = "BINARY(16)")
    private UUID lastId;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    /** 指定の位置を指すカーソル（新規）。{@code now} は呼び出し側が Clock から渡す。 */
    public static MembershipEligibilityReconcileCursorEntity at(String cursorKey, UUID lastId, LocalDateTime now) {
        MembershipEligibilityReconcileCursorEntity cursor = new MembershipEligibilityReconcileCursorEntity();
        cursor.cursorKey = cursorKey;
        cursor.advanceTo(lastId, now);
        return cursor;
    }

    /** カーソルを進める（{@code null} は先頭へ戻す）。 */
    public void advanceTo(UUID lastId, LocalDateTime now) {
        this.lastId = lastId;
        this.updatedAt = now;
    }
}
