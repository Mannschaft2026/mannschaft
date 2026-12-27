package com.mannschaft.app.forms.entity;

import com.mannschaft.app.common.BaseEntity;
import com.mannschaft.app.forms.SubmissionStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.experimental.SuperBuilder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import org.hibernate.annotations.SQLRestriction;

import java.time.LocalDateTime;
import java.util.UUID;

/**
 * フォーム提出エンティティ。ユーザーによるフォーム提出情報を管理する。
 */
@Entity
@Table(name = "form_submissions")
@SQLRestriction("deleted_at IS NULL")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class FormSubmissionEntity extends BaseEntity {

    @Column(nullable = false)
    private Long templateId;

    @Column(nullable = false, length = 20)
    private String scopeType;

    @Column(nullable = false)
    private Long scopeId;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private SubmissionStatus status = SubmissionStatus.DRAFT;

    private Long submittedBy;

    private Long workflowRequestId;

    /**
     * 大会提出枠（tournament_submission_requirement.id）への ID 参照（F08.7.1/06 §2.1・FK なし／原則1）。
     *
     * <p>UUID ドメイン（大会連結）と BIGINT ドメイン（workflow/forms 母体）が混線しないよう、
     * requirement への対応はこの BINARY(16) 列で持つ（{@code workflowRequestId} の BIGINT 連結とは別カラム）。
     * 大会の書類提出（F08.7.1/06）以外の提出では NULL。</p>
     */
    private UUID tournamentSubmissionRequirementId;

    @Column(length = 500)
    private String pdfFileKey;

    @Column(nullable = false)
    @Builder.Default
    private Integer submissionCountForUser = 1;

    @Version
    private Long version;

    private LocalDateTime deletedAt;

    /**
     * 提出を行う。
     */
    public void submit() {
        this.status = SubmissionStatus.SUBMITTED;
    }

    /**
     * 提出を承認する。
     */
    public void approve() {
        this.status = SubmissionStatus.APPROVED;
    }

    /**
     * 提出を却下する。
     */
    public void reject() {
        this.status = SubmissionStatus.REJECTED;
    }

    /**
     * 提出を差し戻す。
     */
    public void returnSubmission() {
        this.status = SubmissionStatus.RETURNED;
    }

    /**
     * 提出済みかどうかを判定する。
     *
     * @return SUBMITTED/APPROVED/REJECTED のいずれかの場合 true
     */
    public boolean isSubmitted() {
        return this.status == SubmissionStatus.SUBMITTED
                || this.status == SubmissionStatus.APPROVED
                || this.status == SubmissionStatus.REJECTED;
    }

    /**
     * 編集可能かどうかを判定する。
     *
     * @return DRAFT または RETURNED の場合 true
     */
    public boolean isEditable() {
        return this.status == SubmissionStatus.DRAFT
                || this.status == SubmissionStatus.RETURNED;
    }

    /**
     * 回答値だけを変えたときに、提出の更新日時も進める（下書きの続きを選ぶ並びに使う）。
     */
    public void touch() {
        markUpdated();
    }

    /**
     * PDFファイルキーを設定する。
     *
     * @param fileKey PDFファイルキー
     */
    public void setPdfFileKey(String fileKey) {
        this.pdfFileKey = fileKey;
    }

    /**
     * 論理削除を行う。
     */
    public void softDelete() {
        this.deletedAt = LocalDateTime.now();
    }
}
