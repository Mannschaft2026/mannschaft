package com.mannschaft.app.shift.entity;

import com.mannschaft.app.common.BaseEntity;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.shift.ShiftErrorCode;
import com.mannschaft.app.shift.ShiftPeriodType;
import com.mannschaft.app.shift.ShiftScheduleStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.experimental.SuperBuilder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.SQLRestriction;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * シフトスケジュールエンティティ。チーム単位のシフト期間を管理する。
 */
@Entity
@Table(name = "shift_schedules")
@SQLRestriction("deleted_at IS NULL")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class ShiftScheduleEntity extends BaseEntity {

    /**
     * 非管理者に「存在を見せてよい」シフト表を選ぶ JPQL 述語（別名 {@code s} 前提）。
     *
     * <p>CMP-260826-2127。{@code ShiftScheduleVisibilityPolicy.Visibility#HIDDEN} の否定であり、
     * {@code MASKED}（COLLECTING / ADJUSTING）と {@code FULL}（PUBLISHED / 公開済み ARCHIVED）を含む。
     * {@code @Query} のアノテーション値に埋め込むためコンパイル時定数として entity 側に置く
     *（可視性判定の正本は {@code ShiftScheduleVisibilityPolicy}。条件式を各所へ書き写さないための唯一の複製）。</p>
     */
    public static final String NOT_HIDDEN_JPQL =
            "(s.status IN ('COLLECTING', 'ADJUSTING', 'PUBLISHED') "
                    + "OR (s.status = 'ARCHIVED' AND s.publishedAt IS NOT NULL))";

    /**
     * 非管理者に「割当まで見せてよい」シフト表を選ぶネイティブ SQL 述語（別名 {@code sc} 前提）。
     *
     * <p>CMP-260908-2117。{@code ShiftScheduleVisibilityPolicy.Visibility#FULL} と等価であり、
     * {@link #NOT_HIDDEN_JPQL} より<b>狭い</b>（COLLECTING / ADJUSTING は割当を伏せる MASKED なので含まない）。
     * 「自分のシフト」「今後の予定」は割当そのものを本人へ返す経路であるため、
     * MASKED を通してはならない。</p>
     *
     * <p>JPQL でなくネイティブ SQL なのは、割当の絞り込みが {@code JSON_CONTAINS} を要し
     * JPQL では表現できないためである（列名は物理名）。{@code deleted_at IS NULL} も
     * ここに含める — ネイティブクエリには {@code @SQLRestriction} が効かない。</p>
     */
    public static final String FULLY_VISIBLE_SQL =
            "(sc.deleted_at IS NULL AND (sc.status = 'PUBLISHED' "
                    + "OR (sc.status = 'ARCHIVED' AND sc.published_at IS NOT NULL)))";

    @Column(nullable = false)
    private Long teamId;

    @Column(nullable = false, length = 200)
    private String title;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private ShiftPeriodType periodType = ShiftPeriodType.WEEKLY;

    @Column(nullable = false)
    private LocalDate startDate;

    @Column(nullable = false)
    private LocalDate endDate;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private ShiftScheduleStatus status = ShiftScheduleStatus.DRAFT;

    private LocalDateTime requestDeadline;

    @Column(columnDefinition = "TEXT")
    private String note;

    private Long createdBy;

    /**
     * 最後に公開した日時。
     *
     * <p>不変条件（CMP-260903-0659）: {@code status = PUBLISHED} ならば非 NULL（片方向）。
     * DB の CHECK 制約 {@code chk_shift_schedules_published_at} と {@link #assertPublicationConsistency()} の
     * 二重で守る。設定してよい経路は {@link #publish(Long)} だけである。
     * 公開後に PUBLISHED 以外（ARCHIVED 等）へ移っても値は消さない — ARCHIVED の可視性判定が
     * 「公開を経たか」の手がかりとして参照するため（{@link #NOT_HIDDEN_JPQL} / {@link #FULLY_VISIBLE_SQL}）。</p>
     */
    private LocalDateTime publishedAt;

    private Long publishedBy;

    /** 公開のたびに進む世代。既存スケジュールは世代 0 として扱う。 */
    @Column(name = "publication_generation", nullable = false)
    @Builder.Default
    private long publicationGeneration = 0L;

    @Column(nullable = false)
    @Builder.Default
    private Boolean isReminderSent = false;

    @Column(name = "is_reminder_sent_48h", nullable = false)
    @Builder.Default
    private Boolean isReminderSent48h = false;

    @Column(nullable = false)
    @Builder.Default
    private Boolean isLowSubmissionAlerted = false;

    private LocalDateTime lastAutoTransitionAt;

    /**
     * 紐付プロジェクト ID（F08.7 シフト-予算-TODO 連携で使用）。
     * NULL: プロジェクト紐付なし（通常運用）。
     * 設計書 F08.7 (v1.2) §4.3 / §12.1 参照。
     * <p>1:1 関係。プロジェクト削除時は ON DELETE SET NULL で本カラムが NULL になる。</p>
     */
    @Column(name = "linked_project_id")
    private Long linkedProjectId;

    @Version
    @Column(nullable = false)
    @Builder.Default
    private Long version = 0L;

    private LocalDateTime deletedAt;

    /**
     * シフトスケジュールの更新可能フィールドを一括で書き換える（部分更新）。
     *
     * <p>本メソッドは managed entity をその場でミューテートする更新メソッドである。
     * {@code @Transactional} 内で managed な本エンティティに対して呼ぶことで JPA の
     * dirty checking により UPDATE が発行される。
     *
     * <p><strong>なぜ builder ({@code toBuilder().build()}) で作り直さないか:</strong>
     * {@link ShiftScheduleEntity} は {@code @SuperBuilder(toBuilder = true)}（{@code @SuperBuilder} ではない）であり、
     * 主キー {@code id} は基底クラス {@link com.mannschaft.app.common.BaseEntity} のフィールドである。
     * {@code @SuperBuilder} は superclass のフィールドを取り込まないため、{@code toBuilder()} で
     * 作り直すと継承フィールド {@code id} が引き継がれず {@code id = null} の新インスタンスになる。
     * これを {@code save} すると UPDATE ではなく INSERT が走り、行重複が発生する
     * （本メソッド導入の動機）。よって更新は必ず managed entity の直接ミューテートで行う。
     *
     * <p>各フィールドは「リクエスト値が非 null なら採用、null なら現値を維持」の部分更新セマンティクス。
     * 日付整合性の検証は呼び出し側（{@code ShiftScheduleService}）の責務とし、本メソッドは検証済みの値を受け取る。
     *
     * @param title           新タイトル（null なら現値維持）
     * @param periodType      新期間タイプ（null なら現値維持）
     * @param startDate       新開始日（null なら現値維持）
     * @param endDate         新終了日（null なら現値維持）
     * @param requestDeadline 新希望提出期限（null なら現値維持）
     * @param note            新メモ（null なら現値維持）
     */
    public void applyUpdate(String title, ShiftPeriodType periodType, LocalDate startDate,
                            LocalDate endDate, LocalDateTime requestDeadline, String note) {
        if (title != null) {
            this.title = title;
        }
        if (periodType != null) {
            this.periodType = periodType;
        }
        if (startDate != null) {
            this.startDate = startDate;
        }
        if (endDate != null) {
            this.endDate = endDate;
        }
        if (requestDeadline != null) {
            this.requestDeadline = requestDeadline;
        }
        if (note != null) {
            this.note = note;
        }
    }

    /**
     * 遷移表（{@link ShiftScheduleStatus#canTransitionTo}）に照らして、現在の状態から遷移してよいかを検査する
     * （CMP-260910-1812）。
     *
     * <p>全ての遷移メソッドの先頭で呼ぶ最後の砦。手動遷移 API は副作用（公開前検証・依頼の取り下げ・イベント）の
     * 前に同じ表で検査済みだが、バッチ等の別経路が表を迂回して status を書き換えられないようにする。</p>
     *
     * @param target 遷移先
     * @throws BusinessException 遷移表で許可されていない遷移（{@code SHIFT_012}・HTTP 409）
     */
    private void requireTransitionTo(ShiftScheduleStatus target) {
        if (status == null || !status.canTransitionTo(target)) {
            throw new BusinessException(ShiftErrorCode.INVALID_SCHEDULE_STATUS);
        }
    }

    /**
     * ステータスを希望収集中に遷移する（DRAFT から、または ADJUSTING からの差し戻し。CMP-260910-1812）。
     *
     * <p>差し戻しでも status 以外（提出期限・リマインド送信済みの印）は変えない。割当・提出済みの希望は別テーブルで、
     * ここでは触らない。期限を過ぎていればメンバーは提出できないので、管理者が期限を延ばす（既存の更新 API）。</p>
     */
    public void startCollecting() {
        requireTransitionTo(ShiftScheduleStatus.COLLECTING);
        this.status = ShiftScheduleStatus.COLLECTING;
    }

    /**
     * ステータスを調整中に遷移する（COLLECTING から、または PUBLISHED からの公開取消）。
     *
     * <p>公開取消でも {@code publishedAt} / {@code publishedBy} は消さない（最後に公開した記録として残す）。
     * 非管理者への可視性は status だけで MASKED に戻る（{@code ShiftScheduleVisibilityPolicy}）。</p>
     */
    public void startAdjusting() {
        requireTransitionTo(ShiftScheduleStatus.ADJUSTING);
        this.status = ShiftScheduleStatus.ADJUSTING;
    }

    /**
     * シフトを公開する。
     *
     * <p>PUBLISHED への遷移の唯一の経路（CMP-260903-0659）。status・公開日時・公開者を同時に設定し、
     * {@code status = PUBLISHED ⇒ publishedAt != null} を満たす。</p>
     *
     * @param userId 公開操作者のユーザーID
     */
    public void publish(Long userId) {
        requireTransitionTo(ShiftScheduleStatus.PUBLISHED);
        // ARCHIVED → PUBLISHED は遷移表の上では許可だが、公開日時・公開者を書き換える publish() の経路ではない。
        // アーカイブ解除は期限・公開履歴の検査を伴う unarchive() だけが行う（CMP-261203-1211 PR-2）。
        if (status == ShiftScheduleStatus.ARCHIVED) {
            throw new BusinessException(ShiftErrorCode.INVALID_SCHEDULE_STATUS);
        }
        this.status = ShiftScheduleStatus.PUBLISHED;
        this.publishedAt = LocalDateTime.now();
        this.publishedBy = userId;
    }

    /** 親行ロック下で確定した公開世代を反映する。 */
    public void setPublicationGeneration(long publicationGeneration) {
        this.publicationGeneration = publicationGeneration;
    }

    /**
     * シフトをアーカイブする。
     */
    public void archive() {
        requireTransitionTo(ShiftScheduleStatus.ARCHIVED);
        this.status = ShiftScheduleStatus.ARCHIVED;
    }

    /**
     * アーカイブを解除して PUBLISHED に戻す（CMP-261203-1211 PR-2）。
     *
     * <p>公開日時・公開者は最初の公開の記録として残し、書き換えない。戻した公開は新しい公開として扱い、公開世代を +1 する
     * （予算の再計上が旧世代の取消済み消化と区別できるようにするため。再公開と同じ）。</p>
     *
     * <p>期間終了からの期限（{@link com.mannschaft.app.shift.ShiftArchivePolicy}）・時給の検証は、親行ロックの下で
     * 呼び出し側（{@code ShiftScheduleService#unarchiveSchedule}）が済ませてから呼ぶ。ここでは状態と公開履歴だけを検査する。</p>
     *
     * @throws BusinessException ARCHIVED でない（{@code SHIFT_012}・409）、または一度も公開されていない（{@code SHIFT_051}・409）
     */
    public void unarchive() {
        if (status != ShiftScheduleStatus.ARCHIVED) {
            throw new BusinessException(ShiftErrorCode.INVALID_SCHEDULE_STATUS);
        }
        if (publishedAt == null) {
            throw new BusinessException(ShiftErrorCode.NEVER_PUBLISHED_SCHEDULE_CANNOT_UNARCHIVE);
        }
        requireTransitionTo(ShiftScheduleStatus.PUBLISHED);
        this.status = ShiftScheduleStatus.PUBLISHED;
        this.publicationGeneration = Math.incrementExact(this.publicationGeneration);
    }

    /**
     * 永続化の直前に公開日時の整合を検査する（CMP-260903-0659）。
     *
     * <p>{@link #publish(Long)} を経ずに PUBLISHED にされた行（builder での直接指定等）を、
     * DB の CHECK 制約違反（汎用の SQL 例外）になる前に、原因の分かる例外で止める。
     * 値を補って通すことはしない（不整合を隠さない）。</p>
     *
     * @throws IllegalStateException status が PUBLISHED なのに publishedAt が NULL のとき
     */
    @PrePersist
    @PreUpdate
    void assertPublicationConsistency() {
        if (status == ShiftScheduleStatus.PUBLISHED && publishedAt == null) {
            throw new IllegalStateException(
                    "PUBLISHED のシフトスケジュールは publishedAt が必須です（publish() を経由すること）: id=" + getId());
        }
    }

    /**
     * 論理削除を行う。
     */
    public void softDelete() {
        softDelete(LocalDateTime.now());
    }

    /** 子への連鎖と同じ削除日時を親にも設定する。 */
    public void softDelete(LocalDateTime deletedAt) {
        this.deletedAt = deletedAt;
    }

    /**
     * リマインダー送信済みに更新する。
     */
    public void markReminderSent() {
        this.isReminderSent = true;
    }

    /**
     * 48時間前リマインダー送信済みに更新する。
     */
    public void markReminderSent48h() {
        this.isReminderSent48h = true;
    }

    /**
     * 低提出率アラート送信済みに更新する。
     */
    public void markLowSubmissionAlerted() {
        this.isLowSubmissionAlerted = true;
    }
}
