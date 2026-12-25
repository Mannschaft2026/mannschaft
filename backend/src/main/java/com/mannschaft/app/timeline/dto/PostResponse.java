package com.mannschaft.app.timeline.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.mannschaft.app.effortrecord.dto.EffortSharedRecord;
import com.mannschaft.app.timeline.TimelinePostSourceType;
import com.mannschaft.app.village.entity.enums.VillageEventNotificationType;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;

/**
 * タイムライン投稿レスポンスDTO（一覧用）。
 *
 * <p>個人集約タイムライン（{@code GET /api/v1/timeline/my}）では、投稿元スコープ名/slug・
 * 著者表示名/アバター・代理投稿主体（team/org 名・ロゴ）をバッチ enrich して付与する
 * （{@code scope.name}/{@code scope.slug}・{@code user}・{@code postedAs}）。
 * enrich しない経路（スコープ別 feed 等）ではこれらは {@code null} のまま返る（非劣化）。</p>
 */
@Builder(toBuilder = true)
@Getter
public class PostResponse {

    private final Long id;
    private final PostScopeDto scope;
    private final PostAuthorDto author;
    private final PostContentDto content;
    private final PostStatsDto stats;
    private final PostAuditDto audit;

    /** 呼び出し元ユーザーのみたよ済み状態。認可済み投稿のリアクションから一括集計する。 */
    @Schema(description = "閲覧者がみたよ済みか", requiredMode = Schema.RequiredMode.REQUIRED)
    private final boolean mitayo;

    /** 投稿のみたよ実件数（閲覧者以外のリアクションも含む）。 */
    @Schema(description = "みたよ実件数", requiredMode = Schema.RequiredMode.REQUIRED)
    private final int mitayoCount;

    /**
     * 閲覧者自身の投稿か（名無しさん第1弾 CMP-261222-2300。サーバーが生の投稿者 ID と閲覧者を比べて判定する）。
     * 名無しの行は {@code user.id}・{@code author.userId} を返さないため、FE は ID を比べずにこの値で本人判定する。
     */
    @JsonProperty("isMine")
    @Schema(description = "閲覧者自身の投稿か（サーバー判定）", requiredMode = Schema.RequiredMode.REQUIRED)
    private final boolean mine;

    /** 閲覧者が本文を編集できるか（{@code TimelinePostAccessGuard} の編集資格と同じ判定）。 */
    @Schema(description = "閲覧者が編集できるか（サーバー判定）", requiredMode = Schema.RequiredMode.REQUIRED)
    private final boolean canEdit;

    /** 閲覧者が削除できるか（本人、または在籍する ADMIN・MANAGE_POSTS 付き DEPUTY_ADMIN）。 */
    @Schema(description = "閲覧者が削除できるか（サーバー判定）", requiredMode = Schema.RequiredMode.REQUIRED)
    private final boolean canDelete;

    /**
     * 著者ユーザー（表示名・アバター）。個人集約タイムラインで enrich される。
     * 代理投稿（{@code postedAs} が非 null）でない場合に FE がヘッダー表示に使う。
     * enrich しない経路では {@code null}。
     */
    private final PostUserDto user;

    /**
     * 代理投稿主体（team/org として投稿した場合の名前・ロゴ）。
     * {@code postedAsType} が TEAM/ORGANIZATION のときのみ enrich され、USER の場合は {@code null}。
     * F17.2 Wave2 ①: システム投稿（{@code systemPostType} 非 null）では常に {@code null}（設計書 §3.9(a)）。
     */
    private final PostPostedAsDto postedAs;

    /**
     * F17.2 Wave2 ①: システム自動投稿の種別（村行事の還流・設計書 §3.9(a)）。
     *
     * <p>非 null の場合、この投稿は「村の行事案内」名義のシステム自動投稿であり、
     * 投稿主体（{@code postedAs}）・投稿者（{@code user}）は存在しない（いずれも {@code null}）。
     * FE は「{@code systemPostType} があれば村の行事案内名義、無ければ {@code postedAs}/{@code user} を読む」
     * と単純分岐する。通常投稿は {@code null}。</p>
     */
    @Schema(description = "システム自動投稿の種別（村行事の還流）。非nullなら村の行事案内名義のシステム投稿。通常投稿はnull。",
            nullable = true)
    private final VillageEventNotificationType systemPostType;

    /**
     * 投稿の添付ファイル（画像・動画・リンクプレビュー）。
     *
     * <p>issue #2424 根治: 一覧（feed）でも投稿画像を表示できるよう、詳細（{@link PostDetailResponse}）
     * と同じ添付配列を feed でも返す。画像添付の {@code image.url}/{@code image.thumbnailUrl} は
     * {@code MediaUrlResolver} で解決した署名付き表示 URL。添付が無い投稿では空配列を返す
     * （{@code null} ではなく空配列とし FE の {@code attachments?.length} 分岐を安定させる）。
     * enrich しない経路（旧実装）では組み立てず、Service の添付付与を通した経路でのみ設定される。</p>
     */
    private final List<AttachmentResponse> attachments;

    /**
     * F06.4.1: 投稿の由来。対応表 {@code timeline_effort_sources} に行がある投稿（個人の頑張り記録のチーム共有）だけ
     * {@code PERSONAL_EFFORT_SHARE}、通常の投稿は {@code null}。本文の文字列では判定しない（API 契約 §4.2）。
     */
    @Schema(description = "投稿の由来。努力由来（頑張り記録のチーム共有）の投稿だけ PERSONAL_EFFORT_SHARE、通常の投稿は null",
            nullable = true)
    private final TimelinePostSourceType sourceType;

    /**
     * F06.4.1: 努力由来の投稿に載せる、閲覧者が F00 を通った共有（チーム詳細 API と同じ SharedRecord。allowlist の項目だけ）。
     * {@code sourceType} が非 null のとき必ず非 null。通常の投稿は {@code null}。timeline の read TX の外で
     * {@code TimelineEffortReadGuard} が一括で載せる（API 契約 §4.2）。
     */
    @Schema(description = "努力由来の投稿の共有内容（SharedRecord）。通常の投稿は null", nullable = true)
    private final EffortSharedRecord effortShare;

    /**
     * 投稿スコープ。
     *
     * <p>{@code name}/{@code slug} は個人集約タイムラインで投稿元（TEAM/ORGANIZATION/VILLAGE）を
     * 表示・遷移させるために enrich される。それ以外の経路では {@code null}。</p>
     */
    public record PostScopeDto(String scopeType, Long scopeId, UUID scopeVillageId, String name, String slug) {
        /** 後方互換: name/slug を持たない従来の 2 引数コンストラクタ（enrich 前の既定経路用）。 */
        public PostScopeDto(String scopeType, Long scopeId) {
            this(scopeType, scopeId, null, null, null);
        }

        /** 後方互換: TEAM/ORGANIZATION の投稿元表示を持つ従来の 4 引数コンストラクタ。 */
        public PostScopeDto(String scopeType, Long scopeId, String name, String slug) {
            this(scopeType, scopeId, null, name, slug);
        }
    }

    public record PostAuthorDto(Long userId, Long socialProfileId, String postedAsType, Long postedAsId) {}

    public record PostContentDto(String content, Long parentId, Long repostOfId, String status,
                                 LocalDateTime scheduledAt, Boolean isPinned) {}

    public record PostStatsDto(Integer repostCount, Integer reactionCount, Integer replyCount,
                               Short attachmentCount, Short editCount) {}

    public record PostAuditDto(LocalDateTime createdAt, LocalDateTime updatedAt) {}

    /**
     * 著者ユーザーの表示情報。FE の {@code TimelineUser} と 1:1 対応する。
     *
     * <p>名無しさん第1弾（CMP-261222-2300）: TEAM/ORGANIZATION の投稿で投稿者がそのスコープに在籍しない行は
     * {@code anonymous=true} で、{@code id}・{@code displayName}・{@code avatarUrl} はすべて null（文言は FE が持つ）。
     * 在籍の行と第1弾の外（PERSONAL・PUBLIC 等）は {@code anonymous=false} で今と同じ値。</p>
     */
    public record PostUserDto(
            @Schema(types = {"integer", "null"}) Long id,
            @Schema(types = {"string", "null"}) String displayName,
            @Schema(types = {"string", "null"}) String avatarUrl,
            @Schema(description = "名無しさん（スコープに在籍しない投稿者）か", requiredMode = Schema.RequiredMode.REQUIRED)
            boolean anonymous) {

        /** 名無しの著者。 */
        public static final PostUserDto ANONYMOUS = new PostUserDto(null, null, null, true);

        /** 在籍している（または第1弾の外の）著者。 */
        public PostUserDto(Long id, String displayName, String avatarUrl) {
            this(id, displayName, avatarUrl, false);
        }
    }

    /** 代理投稿主体（team/org）の表示情報。FE の {@code PostedAs} と 1:1 対応する。 */
    public record PostPostedAsDto(String type, Long id, String name, String displayName,
                                  String logoUrl, String handle, String avatarUrl) {}
}
