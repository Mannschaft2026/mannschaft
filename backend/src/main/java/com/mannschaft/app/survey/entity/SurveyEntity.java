package com.mannschaft.app.survey.entity;

import com.mannschaft.app.common.BaseEntity;
import com.mannschaft.app.survey.DistributionMode;
import com.mannschaft.app.survey.ResultsVisibility;
import com.mannschaft.app.survey.SurveyStatus;
import com.mannschaft.app.survey.UnrespondedVisibility;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Table;
import jakarta.persistence.Version;
import lombok.AccessLevel;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.hibernate.annotations.SQLRestriction;

import java.time.LocalDateTime;

/**
 * アンケートエンティティ。アンケート・投票の基本情報を管理する。
 */
@Entity
@Table(name = "surveys")
@SQLRestriction("deleted_at IS NULL")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class SurveyEntity extends BaseEntity {

    @Column(nullable = false, length = 20)
    private String scopeType;

    @Column(nullable = false)
    private Long scopeId;

    @Column(nullable = false, length = 200)
    private String title;

    @Column(columnDefinition = "TEXT")
    private String description;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private SurveyStatus status = SurveyStatus.DRAFT;

    @Column(nullable = false)
    @Builder.Default
    private Boolean isAnonymous = false;

    @Column(nullable = false)
    @Builder.Default
    private Boolean allowMultipleSubmissions = false;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private ResultsVisibility resultsVisibility = ResultsVisibility.AFTER_RESPONSE;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 20)
    @Builder.Default
    private DistributionMode distributionMode = DistributionMode.ALL;

    /**
     * 未回答者一覧の公開範囲。F05.4 §7.2。
     */
    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 30)
    @Builder.Default
    private UnrespondedVisibility unrespondedVisibility = UnrespondedVisibility.CREATOR_AND_ADMIN;

    @Column(nullable = false)
    @Builder.Default
    private Boolean autoPostToTimeline = false;

    /**
     * 配信母集団にサポーター（応援者）を含めるか。
     * (B) 組織→参加チーム配信 案C フェーズA 隊A で追加。
     * 既定 false（組織配信時はサポーター除外）。値を使った母集団絞り込みの配線は後続隊。
     */
    @Column(name = "include_supporters", nullable = false, columnDefinition = "TINYINT(1) DEFAULT 0")
    @Builder.Default
    private Boolean includeSupporters = false;

    /**
     * アンケート集計をチーム別内訳（by_team）でも収集・表示するか。
     * (B) 組織→参加チーム配信 案C フェーズB（アンケートのチーム別内訳）で追加。
     * 既定 false（従来挙動＝by_team は省略・全体集計のみ）。TRUE のときのみ
     * 組織アンケート結果が optionResultsByTeam を算出する。
     *
     * <p><b>御裁可B（匿名保護）</b>: 匿名アンケート（{@code isAnonymous = true}）との併用は禁止
     * （作成時バリデーションで弾く）。回答者の所属チームを内訳に出すと匿名性が崩れるため。</p>
     */
    @Column(name = "team_breakdown_enabled", nullable = false, columnDefinition = "TINYINT(1) DEFAULT 0")
    @Builder.Default
    private Boolean teamBreakdownEnabled = false;

    @Column(length = 50)
    private String seriesId;

    @Column(columnDefinition = "JSON")
    private String remindBeforeHours;

    @Column(nullable = false)
    @Builder.Default
    private Integer manualRemindCount = 0;

    /**
     * 最終督促送信時刻。F05.4 督促 API のクールダウン判定に利用する。
     * NULL = 一度も督促していない。
     */
    @Column(name = "last_reminded_at")
    private LocalDateTime lastRemindedAt;

    private LocalDateTime startsAt;

    private LocalDateTime expiresAt;

    @Column(nullable = false)
    @Builder.Default
    private Integer responseCount = 0;

    @Column(nullable = false)
    @Builder.Default
    private Integer targetCount = 0;

    private Long createdBy;

    private LocalDateTime publishedAt;

    private LocalDateTime closedAt;

    @Version
    @Column(nullable = false)
    @Builder.Default
    private Long version = 0L;

    private LocalDateTime deletedAt;

    /**
     * アンケートを公開する。
     */
    public void publish() {
        this.status = SurveyStatus.PUBLISHED;
        this.publishedAt = LocalDateTime.now();
    }

    /**
     * アンケートを締め切る。
     */
    public void close() {
        this.status = SurveyStatus.CLOSED;
        this.closedAt = LocalDateTime.now();
    }

    /**
     * アンケートをアーカイブする。
     */
    public void archive() {
        this.status = SurveyStatus.ARCHIVED;
    }

    /**
     * タイトルを変更する。
     *
     * @param title 新しいタイトル
     */
    public void changeTitle(String title) {
        this.title = title;
    }

    /**
     * 説明を変更する。
     *
     * @param description 新しい説明
     */
    public void changeDescription(String description) {
        this.description = description;
    }

    /**
     * アンケート設定を更新する。
     *
     * @param isAnonymous              匿名かどうか
     * @param allowMultipleSubmissions  複数回答許可
     * @param resultsVisibility        結果公開設定
     * @param autoPostToTimeline       タイムライン自動投稿
     * @param includeSupporters        配信母集団にサポーターを含めるか
     */
    public void updateSettings(Boolean isAnonymous, Boolean allowMultipleSubmissions,
                               ResultsVisibility resultsVisibility, Boolean autoPostToTimeline,
                               Boolean includeSupporters) {
        this.isAnonymous = isAnonymous;
        this.allowMultipleSubmissions = allowMultipleSubmissions;
        this.resultsVisibility = resultsVisibility;
        this.autoPostToTimeline = autoPostToTimeline;
        this.includeSupporters = includeSupporters;
    }

    /**
     * 未回答者一覧の公開範囲を更新する。
     *
     * @param visibility 新しい公開範囲
     */
    public void updateUnrespondedVisibility(UnrespondedVisibility visibility) {
        this.unrespondedVisibility = visibility;
    }

    /**
     * 期間を更新する。
     *
     * @param startsAt  開始日時
     * @param expiresAt 終了日時
     */
    public void updatePeriod(LocalDateTime startsAt, LocalDateTime expiresAt) {
        this.startsAt = startsAt;
        this.expiresAt = expiresAt;
    }

    /**
     * 回答数をインクリメントする。
     */
    public void incrementResponseCount() {
        this.responseCount++;
    }

    /**
     * 対象者数を設定する。
     *
     * @param count 対象者数
     */
    public void updateTargetCount(int count) {
        this.targetCount = count;
    }

    /**
     * 手動リマインド回数をインクリメントする。
     */
    public void incrementManualRemindCount() {
        this.manualRemindCount++;
    }

    /**
     * 手動督促の送信を記録する。F05.4 督促 API。
     * <p>{@code lastRemindedAt} を引数の時刻に更新し、
     * {@code manualRemindCount} を 1 加算する。クールダウン・上限判定は呼び出し側の責務。</p>
     *
     * @param sentAt 督促送信時刻
     */
    public void recordManualRemind(LocalDateTime sentAt) {
        this.lastRemindedAt = sentAt;
        this.manualRemindCount = (this.manualRemindCount != null ? this.manualRemindCount : 0) + 1;
    }

    /**
     * 公開可能かどうかを判定する。
     *
     * @return DRAFT ステータスの場合 true
     */
    public boolean isPublishable() {
        return this.status == SurveyStatus.DRAFT;
    }

    /**
     * 内容・設定を編集できるかどうかを判定する。
     *
     * @return DRAFT ステータスの場合 true
     */
    public boolean isEditable() {
        return this.status == SurveyStatus.DRAFT;
    }

    /**
     * 締め切り可能かどうかを判定する。
     *
     * @return PUBLISHED ステータスの場合 true
     */
    public boolean isClosable() {
        return this.status == SurveyStatus.PUBLISHED;
    }

    /**
     * 作成者本人以外から見た下書きか（CMP-261126-2258 / MC-261201-1917）。
     *
     * <p>下書き（DRAFT）かつ、閲覧者が作成者本人でない場合に true。閲覧者不明（{@code null}）は
     * fail-closed で true。<b>管理権限者に見せるかどうかはここでは判定しない</b>
     * （権限判定は {@code SurveyDraftVisibility}。管理権限者は他人の下書きも見られる）。</p>
     *
     * @param viewerUserId 閲覧者ユーザー ID（{@code null} 可）
     * @return 他人の下書きなら true
     */
    public boolean isDraftOfOthers(Long viewerUserId) {
        return this.status == SurveyStatus.DRAFT
                && (viewerUserId == null || !viewerUserId.equals(this.createdBy));
    }

    /**
     * 回答可能かどうかを判定する。
     *
     * @return PUBLISHED かつ期限内の場合 true
     */
    public boolean isAcceptingResponses() {
        if (this.status != SurveyStatus.PUBLISHED) {
            return false;
        }
        LocalDateTime now = currentTime();
        if (this.startsAt != null && now.isBefore(this.startsAt)) {
            return false;
        }
        return this.expiresAt == null || !now.isAfter(this.expiresAt);
    }

    /**
     * 回答の受付が終わったか（CLOSED / ARCHIVED、または公開中で期限を過ぎた）。
     * 境界は {@link #isAcceptingResponses()} と同じ {@code now > expiresAt} で、両方が true になることはない。
     */
    public boolean isPastClose() {
        return switch (this.status) {
            case CLOSED, ARCHIVED -> true;
            case PUBLISHED -> this.expiresAt != null && currentTime().isAfter(this.expiresAt);
            case DRAFT -> false;
        };
    }

    /** 受付中か・受付が終わったかを、必ず同じ時計で判定するための現在時刻。 */
    private static LocalDateTime currentTime() {
        return LocalDateTime.now();
    }

    /**
     * 論理削除を行う。
     */
    public void softDelete() {
        this.deletedAt = LocalDateTime.now();
    }
}
