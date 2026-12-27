package com.mannschaft.app.admin.entity;

import com.mannschaft.app.admin.FeedbackStatus;
import com.mannschaft.app.common.BaseEntity;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;

import java.time.LocalDateTime;

/**
 * フィードバック投稿エンティティ（目安箱）。
 */
@Entity
@Table(name = "feedback_submissions")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class FeedbackSubmissionEntity extends BaseEntity {

    /**
     * 運営（プラットフォーム全体）宛ての宛先種別。scopeId を持たない。
     * 宛先種別で絞り込む側が文字列を直書きすると保存値とずれるため、必ずこの定数を使う。
     */
    public static final String GENERAL_SCOPE_TYPE = "GENERAL";

    @Column(nullable = false, length = 20)
    private String scopeType;

    private Long scopeId;

    @Column(nullable = false, length = 20)
    private String category;

    @Column(nullable = false, length = 200)
    private String title;

    @Column(nullable = false, columnDefinition = "TEXT")
    private String body;

    @Column(nullable = false)
    @Builder.Default
    private Boolean isAnonymous = false;

    @Column(nullable = false)
    private Long submittedBy;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private FeedbackStatus status = FeedbackStatus.OPEN;

    @Column(columnDefinition = "TEXT")
    private String adminResponse;

    private Long respondedBy;

    private LocalDateTime respondedAt;

    @Column(nullable = false)
    @Builder.Default
    private Boolean isPublicResponse = false;

    /** 運営宛て（GENERAL かつ scopeId なし）か。scopeId を伴う GENERAL は壊れた宛先なので含めない。 */
    public boolean isGeneral() {
        return GENERAL_SCOPE_TYPE.equals(scopeType) && scopeId == null;
    }

    /**
     * 公開された回答が付いているか。
     *
     * <p>status は見ない。回答後に CLOSED や IN_PROGRESS へ変えても公開した回答は残り、逆に状態変更 API は
     * 回答を伴わずに RESPONDED へ進められるため、status では「回答がある」ことを表せない。
     * 回答の実在（adminResponse と respondedAt。どちらも {@link #respond} だけが入れる）と公開フラグで判定する。</p>
     */
    public boolean hasPublicResponse() {
        return Boolean.TRUE.equals(isPublicResponse) && adminResponse != null && respondedAt != null;
    }

    /**
     * 管理者が回答する。
     *
     * @param adminResponse    回答文
     * @param respondedBy      回答者ID
     * @param isPublicResponse 公開回答かどうか
     */
    public void respond(String adminResponse, Long respondedBy, Boolean isPublicResponse) {
        this.adminResponse = adminResponse;
        this.respondedBy = respondedBy;
        this.respondedAt = LocalDateTime.now();
        this.isPublicResponse = isPublicResponse;
        this.status = FeedbackStatus.RESPONDED;
    }

    /**
     * ステータスを変更する。
     *
     * @param newStatus 新しいステータス
     */
    public void changeStatus(FeedbackStatus newStatus) {
        this.status = newStatus;
    }
}
