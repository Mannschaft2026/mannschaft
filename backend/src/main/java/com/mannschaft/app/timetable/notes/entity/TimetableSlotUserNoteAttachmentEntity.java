package com.mannschaft.app.timetable.notes.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.experimental.SuperBuilder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.DynamicUpdate;
import org.hibernate.annotations.SQLRestriction;

import java.time.LocalDateTime;

/**
 * F03.15 メモ添付ファイル（R2 ストレージ、最大5件/ノート）。Phase 1 では Entity のみ。
 *
 * <p>{@code @DynamicUpdate} は CMP-261224-1301: ストレージパス移行と論理削除が重なる。全列を書き戻す UPDATE だと、
 * 移行前に読んだ {@code r2_object_key} を削除側が書き戻し、新キーの複製がどこからも参照されずに残る。
 * 変更した列だけを書くことで互いに上書きしない。</p>
 */
@Entity
@Table(name = "timetable_slot_user_note_attachments")
@SQLRestriction("deleted_at IS NULL")
@DynamicUpdate
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class TimetableSlotUserNoteAttachmentEntity {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private Long noteId;

    @Column(nullable = false)
    private Long userId;

    @Column(name = "r2_object_key", nullable = false, length = 500)
    private String r2ObjectKey;

    @Column(nullable = false, length = 255)
    private String originalFilename;

    @Column(nullable = false, length = 100)
    private String mimeType;

    @Column(nullable = false)
    private Long sizeBytes;

    @Column(nullable = false)
    private LocalDateTime createdAt;

    private LocalDateTime deletedAt;

    @PrePersist
    protected void onCreate() {
        this.createdAt = LocalDateTime.now();
    }

    /**
     * 論理削除を行う。
     */
    public void softDelete() {
        this.deletedAt = LocalDateTime.now();
    }
}
