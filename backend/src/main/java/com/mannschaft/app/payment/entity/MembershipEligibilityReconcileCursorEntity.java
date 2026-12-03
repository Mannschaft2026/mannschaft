package com.mannschaft.app.payment.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * 適格喪失の日次整合バッチのカーソル（シングルトン・{@code id=1}）。CMP-261203-1520 再検分 SF3。
 *
 * <p>前回の最後に評価した契約 ID を残し、翌回はその次から評価する（1 回あたりの上限で打ち切っても全契約が順に巡る）。
 * 末尾まで読み切ったら {@code lastId} を {@code null} に戻して先頭から始め直す。シングルトン表のため
 * 主キーは固定値（UuidV7 を使わない・ドメイン設計原則 6 の例外）。</p>
 */
@Entity
@Table(name = "membership_eligibility_reconcile_cursors")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class MembershipEligibilityReconcileCursorEntity {

    /** シングルトンの固定 ID。 */
    public static final int SINGLETON_ID = 1;

    @Id
    @Column(name = "id", nullable = false)
    private Integer id = SINGLETON_ID;

    @Column(name = "last_id", columnDefinition = "BINARY(16)")
    private UUID lastId;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt = LocalDateTime.now();

    /** 指定の位置を指すカーソル（新規）。 */
    public static MembershipEligibilityReconcileCursorEntity at(UUID lastId) {
        MembershipEligibilityReconcileCursorEntity cursor = new MembershipEligibilityReconcileCursorEntity();
        cursor.advanceTo(lastId);
        return cursor;
    }

    /** カーソルを進める（{@code null} は先頭へ戻す）。 */
    public void advanceTo(UUID lastId) {
        this.lastId = lastId;
        this.updatedAt = LocalDateTime.now();
    }
}
