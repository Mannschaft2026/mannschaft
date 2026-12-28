package com.mannschaft.app.todo.entity;

import com.mannschaft.app.todo.TodoCancelReason;
import com.mannschaft.app.todo.TodoPriority;
import com.mannschaft.app.todo.TodoScopeType;
import com.mannschaft.app.todo.TodoStatus;
import com.mannschaft.app.todo.TodoStatusBucket;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Objects;

/**
 * TODOタスクエンティティ。チェックボックス付きのタスクリストで、期限・優先度・担当者を管理する。
 */
@Entity
@Table(name = "todos")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class TodoEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private TodoScopeType scopeType;

    @Column(nullable = false)
    private Long scopeId;

    private Long projectId;

    private Long milestoneId;

    /** 所属マイルストーンがロック中の場合 TRUE。ステータス変更 API の事前チェックに使用（F02.7） */
    @Column(name = "milestone_locked", nullable = false)
    @Builder.Default
    private Boolean milestoneLocked = false;

    /** 同一マイルストーン内での表示順。ドラッグ＆ドロップ並び替え用（F02.7） */
    @Column(nullable = false)
    @Builder.Default
    private Integer position = 0;

    private Long parentId;

    @Column(nullable = false)
    @Builder.Default
    private Integer depth = 0;

    @Column(nullable = false, length = 300)
    private String title;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    private TodoStatus status;

    /**
     * システムによる取消の由来（{@code cancel_reason}・CMP-261203-1211）。{@link #cancelBySystem} で CANCELLED にしたときだけ
     * 値が入り、本人の操作による取消・由来不明・未取消は NULL。CANCELLED 以外へ移ると NULL に戻る。
     */
    @Enumerated(EnumType.STRING)
    @Column(name = "cancel_reason", length = 32)
    private TodoCancelReason cancelReason;

    /**
     * カスタムステータスラベル ID（F02.3.1）。
     * NULL の場合はフロント側でバケットから SYSTEM 既定ラベルにフォールバック表示する。
     */
    @Column(name = "status_label_id")
    private Long statusLabelId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 10)
    private TodoPriority priority;

    private LocalDate dueDate;

    private LocalTime dueTime;

    @Column(name = "start_date")
    private LocalDate startDate;

    @Column(name = "linked_schedule_id")
    private Long linkedScheduleId;

    /** シフト枠との連携ID。シフト公開時の Todo 自動作成で設定（F03.5 Phase 4-β）。 */
    @Column(name = "linked_shift_slot_id")
    private Long linkedShiftSlotId;

    @Column(name = "progress_rate", nullable = false, precision = 5, scale = 2)
    @Builder.Default
    private BigDecimal progressRate = BigDecimal.ZERO;

    @Column(name = "progress_manual", nullable = false)
    @Builder.Default
    private Boolean progressManual = false;

    private LocalDateTime completedAt;

    private Long completedBy;

    @Column(nullable = false)
    private Long createdBy;

    @Column(nullable = false)
    private Integer sortOrder;

    @Column(nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(nullable = false)
    private LocalDateTime updatedAt;

    private LocalDateTime deletedAt;

    @PrePersist
    protected void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        this.createdAt = now;
        this.updatedAt = now;
        if (this.status == null) {
            this.status = TodoStatus.OPEN;
        }
        if (this.priority == null) {
            this.priority = TodoPriority.MEDIUM;
        }
        if (this.sortOrder == null) {
            this.sortOrder = 0;
        }
    }

    @PreUpdate
    protected void onUpdate() {
        this.updatedAt = LocalDateTime.now();
    }

    /**
     * TODOを完了にする。
     *
     * @param userId 完了操作したユーザーID
     */
    public void complete(Long userId) {
        this.status = TodoStatus.COMPLETED;
        this.cancelReason = null;
        this.completedAt = LocalDateTime.now();
        this.completedBy = userId;
    }

    /**
     * TODOを未完了に戻す。
     */
    public void uncomplete() {
        this.completedAt = null;
        this.completedBy = null;
    }

    /**
     * ステータスだけを変更し、ステータスラベルは引き継がない（NULL にする）。
     *
     * <p>システムによる取消・再開のように、現ラベルを残す余地が無い遷移で使う。現ラベルが新しいステータスと
     * 合うなら残したい操作（本人の status 変更）は {@link #changeStatus(TodoStatus, TodoStatusBucket, Long)} を使う。</p>
     *
     * @param newStatus 新しいステータス
     * @param userId    操作ユーザーID
     */
    public void changeStatus(TodoStatus newStatus, Long userId) {
        changeStatus(newStatus, null, userId);
    }

    /**
     * ステータスを変更する（本人などの操作による変更）。
     *
     * <p>F02.3.1 §5.1: ラベルとステータスの整合はここだけで守る。現ラベルのバケットが新しいステータスと同じなら
     * ラベルを保持し、食い違うなら外す（NULL ＝ 応答では SYSTEM 既定ラベルになる）。CANCELLED に対応するバケットは
     * 無いので、CANCELLED へ移すと必ず外れる。</p>
     *
     * <p>CMP-261203-1211: システムによる取消の理由（{@code cancelReason}）は、ここを通るとどの遷移でも NULL にする。
     * CANCELLED へ移す場合も「本人の取消」なので理由は持たない。システムの都合で取り消すときは
     * {@link #cancelBySystem} を使う。</p>
     *
     * @param newStatus          新しいステータス
     * @param currentLabelBucket 現ラベルのバケット（ラベル無し・ラベルが見つからないときは NULL）
     * @param userId             操作ユーザーID
     */
    public void changeStatus(TodoStatus newStatus, TodoStatusBucket currentLabelBucket, Long userId) {
        if (currentLabelBucket == null || currentLabelBucket.toTodoStatus() != newStatus) {
            this.statusLabelId = null;
        }
        if (newStatus == TodoStatus.COMPLETED) {
            complete(userId);
        } else {
            if (this.status == TodoStatus.COMPLETED) {
                uncomplete();
            }
            this.status = newStatus;
            this.cancelReason = null;
        }
    }

    /**
     * システムの都合で取り消す（CMP-261203-1211）。CANCELLED にし、取消の由来を記録する。
     *
     * <p>理由の無いシステム取消を作らないため、{@code reason} は必須（NULL は {@link NullPointerException}）。
     * 完了済みから移る場合の完了情報とラベルの扱いは {@link #changeStatus(TodoStatus, Long)} と同じ。</p>
     *
     * @param reason システムによる取消の由来
     */
    public void cancelBySystem(TodoCancelReason reason) {
        Objects.requireNonNull(reason, "システムによる取消には理由が必要");
        changeStatus(TodoStatus.CANCELLED, null);
        this.cancelReason = reason;
    }

    /**
     * シフト表のアーカイブ解除で、アーカイブが取り消したシフト ToDo を OPEN に戻す（CMP-261203-1211 PR-2）。
     *
     * <p>戻せるのは、理由 {@link TodoCancelReason#SHIFT_ARCHIVED} で取り消された CANCELLED だけ。それ以外
     * （本人の取消＝理由 NULL・割当解除の取消 {@code SHIFT_UNASSIGNED}・未取消・完了済み）は不変条件の破れなので
     * {@link IllegalStateException} で拒否する（呼び出し側は対象を絞ってから呼ぶ）。{@link #changeStatus(TodoStatus, Long)} を通すので、
     * 取消の理由は NULL に戻る。</p>
     *
     * @throws IllegalStateException CANCELLED かつ理由 SHIFT_ARCHIVED でないとき
     */
    public void reopenAfterShiftUnarchived() {
        if (this.status != TodoStatus.CANCELLED || this.cancelReason != TodoCancelReason.SHIFT_ARCHIVED) {
            throw new IllegalStateException(
                    "アーカイブで取り消された ToDo だけを OPEN に戻せる: id=" + getId()
                            + ", status=" + this.status + ", cancelReason=" + this.cancelReason);
        }
        changeStatus(TodoStatus.OPEN, null);
    }

    /**
     * 割当を外されて取り消した ToDo を、同じ枠に戻された人のために開き直す（CMP-261203-1214）。
     *
     * <p>不変条件: 開き直せるのは<b>システムが {@link TodoCancelReason#SHIFT_UNASSIGNED} で取り消した</b>ものだけ。
     * 本人が取り消したもの（理由 NULL）・アーカイブで取り消したもの（{@link TodoCancelReason#SHIFT_ARCHIVED}）・
     * 取消でないものを開き直そうとすると {@link IllegalStateException}（呼び出し側が先に対象を絞る）。
     * OPEN へ戻り、取消の理由は NULL に戻る。</p>
     */
    public void reopenAfterReassigned() {
        if (this.status != TodoStatus.CANCELLED || this.cancelReason != TodoCancelReason.SHIFT_UNASSIGNED) {
            throw new IllegalStateException("開き直せるのは SHIFT_UNASSIGNED で取り消した ToDo だけ: id=" + getId()
                    + ", status=" + this.status + ", cancelReason=" + this.cancelReason);
        }
        changeStatus(TodoStatus.OPEN, null);
    }

    /**
     * ステータスとカスタムステータスラベルを同時に変更する（F02.3.1）。
     *
     * @param newStatus 新しいステータス
     * @param labelId   新しいステータスラベル ID（NULL 可。NULL の場合はラベルクリア扱い）
     * @param userId    操作ユーザーID
     */
    public void changeStatusWithLabel(TodoStatus newStatus, Long labelId, Long userId) {
        changeStatus(newStatus, userId);
        this.statusLabelId = labelId;
    }

    /**
     * プロジェクト間移動時にマイルストーンをリセットする。
     *
     * @param newProjectId 新しいプロジェクトID（NULLで切り離し）
     */
    public void moveToProject(Long newProjectId) {
        this.projectId = newProjectId;
        this.milestoneId = null;
    }

    /**
     * 期限日を変更する。
     *
     * @param dueDate 新しい期限日（nullで期限なしに変更）
     */
    public void updateDueDate(LocalDate dueDate) {
        this.dueDate = dueDate;
    }

    /**
     * シフト側の都合で取り消されたシフト ToDo か（{@code linked_shift_slot_id} あり かつ {@code CANCELLED}）。
     * CMP-261202-1548 ALZ-1: 本人による状態変更・復元を拒否する判定に使う。
     *
     * @return 取り消し済みのシフト ToDo なら true
     */
    public boolean isCancelledShiftTodo() {
        return this.linkedShiftSlotId != null && this.status == TodoStatus.CANCELLED;
    }

    /**
     * 論理削除を行う。
     */
    public void softDelete() {
        this.deletedAt = LocalDateTime.now();
    }

    /**
     * 論理削除を取り消して復元する（deleted_at をクリアする）。
     */
    public void restore() {
        this.deletedAt = null;
    }

    /**
     * 開始日を変更する。
     *
     * @param startDate 新しい開始日（nullで開始日なしに変更）
     */
    public void updateStartDate(LocalDate startDate) {
        this.startDate = startDate;
    }

    /**
     * スケジュール連携IDを設定する（双方向リンク用）。
     *
     * @param linkedScheduleId 連携スケジュールID（nullで連携解除）
     */
    public void setLinkedScheduleId(Long linkedScheduleId) {
        this.linkedScheduleId = linkedScheduleId;
    }

    /**
     * 進捗率を手動設定する。
     *
     * @param progressRate   進捗率（0.00〜100.00）
     * @param progressManual 手動設定フラグ
     */
    public void setProgressRate(java.math.BigDecimal progressRate, boolean progressManual) {
        this.progressRate = progressRate;
        this.progressManual = progressManual;
    }

    /**
     * マイルストーンロックを適用（F02.7）。
     */
    public void lockByMilestone() {
        this.milestoneLocked = true;
    }

    /**
     * マイルストーンロックを解除（F02.7）。
     */
    public void unlockByMilestone() {
        this.milestoneLocked = false;
    }

    /**
     * 表示順を設定（F02.7）。
     *
     * @param pos マイルストーン内での位置（0始まり）
     */
    public void setPosition(Integer pos) {
        this.position = pos;
    }
}
