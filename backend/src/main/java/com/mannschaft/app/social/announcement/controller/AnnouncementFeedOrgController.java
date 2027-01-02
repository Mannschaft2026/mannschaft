package com.mannschaft.app.social.announcement.controller;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.EnumInputParser;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.AlwaysReachable;
import com.mannschaft.app.common.featuregate.AlwaysReachableCategory;
import com.mannschaft.app.common.security.AuthorizedInService;
import com.mannschaft.app.dashboard.ViewerRole;
import com.mannschaft.app.dashboard.service.RoleResolver;
import com.mannschaft.app.social.announcement.AnnouncementFeedPageParams;
import com.mannschaft.app.social.announcement.AnnouncementErrorCode;
import com.mannschaft.app.social.announcement.AnnouncementFeedService;
import com.mannschaft.app.social.announcement.AnnouncementReadCommandService;
import com.mannschaft.app.social.announcement.AnnouncementReadService;
import com.mannschaft.app.social.announcement.AnnouncementScopeAccessGate;
import com.mannschaft.app.social.announcement.AnnouncementScopeType;
import com.mannschaft.app.social.announcement.AnnouncementSourcePublicationGuard;
import com.mannschaft.app.social.announcement.AnnouncementScopedFeedVisibilityGuard;
import com.mannschaft.app.social.announcement.AnnouncementSourceType;
import com.mannschaft.app.social.announcement.AnnouncementWithdrawnAuthorIds;
import com.mannschaft.app.social.announcement.AnnouncementWritePrecheck;
import com.mannschaft.app.social.announcement.OrgAnnouncementFeedQueryService;
import com.mannschaft.app.social.announcement.dto.AnnouncementFeedItemDto;
import com.mannschaft.app.social.announcement.dto.AnnouncementFeedMetaDto;
import com.mannschaft.app.social.announcement.dto.AnnouncementFeedResponseDto;
import com.mannschaft.app.social.announcement.dto.AnnouncementMarkAllReadResultDto;
import com.mannschaft.app.social.announcement.dto.AnnouncementReadBatchRequestDto;
import com.mannschaft.app.social.announcement.dto.AnnouncementReadBatchResultDto;
import com.mannschaft.app.social.announcement.dto.CreateAnnouncementRequestDto;
import com.mannschaft.app.social.announcement.dto.PinAnnouncementRequestDto;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.media.Schema;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URI;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 組織スコープ お知らせウィジェット REST コントローラ（F02.6）。
 *
 * <p>
 * 組織ダッシュボードのお知らせウィジェットに関する CRUD / 既読管理 / ピン留め操作を提供する。
 * チームスコープ ({@link AnnouncementFeedController}) と同形で {@code scopeType = ORGANIZATION}。
 * 全エンドポイントで認証を必須とする（{@code @PreAuthorize("isAuthenticated()")}）。
 * </p>
 *
 * <p>
 * エンドポイント一覧:
 * <ul>
 *   <li>{@code GET    /api/v1/organizations/{orgId}/announcements} — 一覧取得</li>
 *   <li>{@code POST   /api/v1/organizations/{orgId}/announcements} — お知らせ化</li>
 *   <li>{@code DELETE /api/v1/organizations/{orgId}/announcements/{id}} — お知らせ解除</li>
 *   <li>{@code PATCH  /api/v1/organizations/{orgId}/announcements/{id}/pin} — ピン留めトグル</li>
 *   <li>{@code POST   /api/v1/organizations/{orgId}/announcements/{id}/read} — 既読マーク</li>
 *   <li>{@code POST   /api/v1/organizations/{orgId}/announcements/read-all} — 全件既読（直属範囲）</li>
 *   <li>{@code POST   /api/v1/organizations/{orgId}/announcements/read-batch} — 表示中の項目を ID 指定で既読（宛先チームのメンバーを含む）</li>
 * </ul>
 * </p>
 */
@Slf4j
@RestController
@RequestMapping("/api/v1/organizations/{orgId}/announcements")
@Tag(name = "組織お知らせウィジェット", description = "F02.6 組織スコープ お知らせウィジェット API")
@RequiredArgsConstructor
@PreAuthorize("isAuthenticated()")
public class AnnouncementFeedOrgController {

    private final AnnouncementFeedService announcementFeedService;
    private final AnnouncementReadCommandService announcementReadCommandService;
    private final AnnouncementScopedFeedVisibilityGuard visibilityGuard;
    private final OrgAnnouncementFeedQueryService orgAnnouncementFeedQueryService;
    private final RoleResolver roleResolver;
    private final AnnouncementScopeAccessGate scopeAccessGate;
    private final AccessControlService accessControlService;
    private final AnnouncementSourcePublicationGuard publicationGuard;
    private final AnnouncementWritePrecheck writePrecheck;
    /** 退会者の作者 ID を応答から外す照会（取引の外で呼ぶ。CMP-261218-1643）。 */
    private final AnnouncementWithdrawnAuthorIds withdrawnAuthorIds;

    // ═════════════════════════════════════════════════════════════
    // GET /api/v1/organizations/{orgId}/announcements — 一覧取得
    // ═════════════════════════════════════════════════════════════

    /**
     * 組織のお知らせフィード一覧をカーソルページングで取得する。
     *
     * @param orgId  組織 ID
     * @param cursor カーソル（省略時は先頭から）
     * @param limit  取得件数（省略時 10、最大 50）
     * @return お知らせフィード一覧レスポンス（200 OK）
     */
    @GetMapping
    @Operation(
            summary = "組織お知らせ一覧取得",
            description = "組織ダッシュボードのお知らせウィジェット用フィードをカーソルページングで返す。"
                    + "ピン留め優先 → 優先度（URGENT → IMPORTANT → NORMAL）→ 新着順で並ぶ。")
    public ResponseEntity<AnnouncementFeedResponseDto> getAnnouncementFeed(
            @PathVariable Long orgId,
            // cursor・limit は文字列で受け、スコープの門の後で解釈する（CMP-261206-1822）。Long/int のままだと型変換が門より前に走り、
            // 見えない slug への不正値が 400、不在 slug が 404 となって存在を漏らす。API 仕様上の型は integer のまま公開する。
            @Parameter(schema = @Schema(implementation = Long.class))
            @RequestParam(required = false) String cursor,
            @Parameter(schema = @Schema(implementation = Integer.class, defaultValue = "10"))
            @RequestParam(defaultValue = "10") String limit) {

        Long userId = SecurityUtils.getCurrentUserId();
        // スコープの門（CMP-261206-1822）: 不在・PROVISIONED・論理削除・アーカイブ・公開範囲外のスコープは、
        // 不在 slug と同じ 404 COMMON_005 にする（存在オラクルを塞ぐ）。役割解決・Service より前に評価する。
        // 門は @Transactional を持たないので、クラス単位 readOnly の Service の中ではなく、ここ（tx の外）で呼ぶ（D-3T）。
        scopeAccessGate.assertVisible(AnnouncementScopeType.ORGANIZATION, orgId, userId);
        // cursor・limit の解釈・検査（不正なら 400 COMMON_001）は門の後。見えない組織に不正値を付けても 404 のまま
        Long cursorValue = AnnouncementFeedPageParams.parseCursor(cursor);
        int limitValue = AnnouncementFeedPageParams.parseLimit(limit);
        // 固定 "MEMBER" ではなく、当該組織に対する閲覧者の実ロールを解決して渡す（可視性漏洩根治）。
        // 告知の可視性に使う役割はキャッシュ（60 秒）を使わない（降格・離脱の直後に会員限定の項目が見え続けない。ALIC-1 §2.6）。
        ViewerRole viewerRole = roleResolver.resolveViewerRoleForPreview(userId, "ORGANIZATION", orgId);
        // 一覧は「その閲覧者がプレビューで読める告知」だけを返す（宛先指定の告知を宛先外に見せない。CMP-261011-0035）。
        // 資格判定は @Transactional でない取りまとめ役（OrgAnnouncementFeedQueryService）が tx の外で行う。
        AnnouncementFeedService.AnnouncementFeedResult result = orgAnnouncementFeedQueryService.getFeed(
                orgId, userId, viewerRole.name(), cursorValue, limitValue);

        // 宛先の記録（グループ名・チーム数）は、グループを閲覧してよい者にだけ返す（F01.2.1 §3.1・§10.1）
        boolean includeTargetAudience = canViewTargetAudience(userId, orgId);
        // 返却ページの作者をまとめて1回だけ照会する（取引の外）
        Set<Long> existing = withdrawnAuthorIds.existingAmong(
                result.data().stream().map(item -> item.feed().getAuthorId()).toList());
        List<AnnouncementFeedItemDto> items = result.data().stream()
                .map(item -> AnnouncementFeedItemDto.from(item, includeTargetAudience, existing))
                .toList();

        AnnouncementFeedResponseDto response = AnnouncementFeedResponseDto.builder()
                .data(items)
                .meta(AnnouncementFeedMetaDto.builder()
                        .nextCursor(result.nextCursor())
                        .hasNext(result.hasNext())
                        .unreadCount(result.unreadCount())
                        .build())
                .build();

        return ResponseEntity.ok(response);
    }

    // ═════════════════════════════════════════════════════════════
    // POST /api/v1/organizations/{orgId}/announcements — お知らせ化
    // ═════════════════════════════════════════════════════════════

    /**
     * コンテンツを組織のお知らせウィジェットに登録する。
     *
     * @param orgId   組織 ID
     * @param request お知らせ化リクエスト（sourceType + sourceId）
     * @return 作成されたお知らせフィードアイテム（201 Created）
     */
    @PostMapping
    @Operation(
            summary = "コンテンツをお知らせ化（組織）",
            description = "指定した source_type + source_id のコンテンツを組織のお知らせウィジェットに登録する。"
                    + "著者本人、または ADMIN か MANAGE_CONTENT を持つ DEPUTY_ADMIN のみ可。それ以外・元コンテンツの不在・非公開・他スコープ・"
                    + "個人ブログ／ソーシャルプロフィール投稿は区別せずすべて 404 ANNOUNCE_006 を返す（存在を悟らせない）。"
                    + "重複登録は作成資格がある者にだけ 409 ANNOUNCE_003 を返す。")
    public ResponseEntity<ApiResponse<AnnouncementFeedItemDto>> createAnnouncement(
            @PathVariable Long orgId,
            @Valid @RequestBody CreateAnnouncementRequestDto request) {

        Long userId = SecurityUtils.getCurrentUserId();
        AnnouncementSourceType sourceType = EnumInputParser.parse(AnnouncementSourceType.class, request.getSourceType(), "sourceType");

        // 元コンテンツが公開状態でなければ不在と同じ ANNOUNCE_006（下書き等のタイトルを漏らさない。N9）。
        // スコープ・個人ブログ判定（Service 内の Resolver）より前に行い、存在オラクルを作らない。
        // 以降のスコープ不一致・個人ブログ・作成資格なしも同じ ANNOUNCE_006 で返る（CMP-261202-1137）。
        var scope = writePrecheck.captureScope(
                AnnouncementScopeType.ORGANIZATION, orgId, AnnouncementErrorCode.ANNOUNCE_006);
        publicationGuard.assertPublished(sourceType, request.getSourceId());

        // 拒否判定 → 取引の外で作者（要求者）の退会照会 → 書き込み取引。照会が失敗したら何も書かない
        writePrecheck.assertCreatable(AnnouncementScopeType.ORGANIZATION, orgId, sourceType, request.getSourceId(), userId);
        Set<Long> existing = withdrawnAuthorIds.existingAmong(List.of(userId));

        var entity = writePrecheck.writeInLiveScope(scope, () -> announcementFeedService.createAnnouncement(
                AnnouncementScopeType.ORGANIZATION, orgId, sourceType, request.getSourceId(), userId));

        var item = new AnnouncementFeedService.AnnouncementFeedItem(entity, false);
        AnnouncementFeedItemDto dto = AnnouncementFeedItemDto.from(item, existing);

        return ResponseEntity
                .created(URI.create("/api/v1/organizations/" + orgId + "/announcements/" + entity.getId()))
                .body(ApiResponse.of(dto));
    }

    // ═════════════════════════════════════════════════════════════
    // DELETE /api/v1/organizations/{orgId}/announcements/{id} — お知らせ解除
    // ═════════════════════════════════════════════════════════════

    /**
     * 組織のお知らせウィジェットからコンテンツを解除（物理削除）する。
     *
     * @param orgId          組織 ID（パス整合性確認用）
     * @param announcementId お知らせフィード ID
     * @return 204 No Content
     */
    @DeleteMapping("/{id}")
    @Operation(
            summary = "お知らせ解除（組織）",
            description = "お知らせウィジェットからコンテンツを解除する（元コンテンツは残る）。"
                    + "著者本人、または ADMIN か MANAGE_CONTENT を持つ DEPUTY_ADMIN のみ可。")
    public ResponseEntity<Void> deleteAnnouncement(
            @PathVariable Long orgId,
            @PathVariable("id") Long announcementId) {

        Long userId = SecurityUtils.getCurrentUserId();
        // 不在・越境・不可視は同一の 404（存在オラクル封じ）。Service の @Transactional の外で判定する
        var scope = writePrecheck.captureScope(
                AnnouncementScopeType.ORGANIZATION, orgId, AnnouncementErrorCode.ANNOUNCE_001);
        visibilityGuard.requireVisible(AnnouncementScopeType.ORGANIZATION, orgId, announcementId, userId);
        writePrecheck.assertDeletable(announcementId, userId);
        writePrecheck.writeInLiveScope(scope, () -> {
            announcementFeedService.deleteAnnouncement(announcementId, userId);
            return null;
        });
        return ResponseEntity.noContent().build();
    }

    // ═════════════════════════════════════════════════════════════
    // PATCH /api/v1/organizations/{orgId}/announcements/{id}/pin — ピン留めトグル
    // ═════════════════════════════════════════════════════════════

    /**
     * お知らせのピン留め状態をトグルする（ON ↔ OFF）。
     *
     * <p>
     * ADMIN か MANAGE_CONTENT を持つ DEPUTY_ADMIN のみ操作可能。ピン留め ON 時は上限 5 件を超えると 409。
     * </p>
     *
     * @param orgId          組織 ID（パス整合性確認用）
     * @param announcementId お知らせフィード ID
     * @param request        ピン留めリクエスト（Service はトグルのため pinned 値は参照のみ）
     * @return 更新後のお知らせフィードアイテム（200 OK）
     */
    @PatchMapping("/{id}/pin")
    @Operation(
            summary = "ピン留めトグル（組織）",
            description = "お知らせのピン留め ON/OFF を切り替える。"
                    + "ADMIN か MANAGE_CONTENT を持つ DEPUTY_ADMIN のみ可。ピン留め上限（5件）を超える場合は 409。")
    public ResponseEntity<ApiResponse<AnnouncementFeedItemDto>> togglePin(
            @PathVariable Long orgId,
            @PathVariable("id") Long announcementId,
            @RequestBody(required = false) PinAnnouncementRequestDto request) {

        Long userId = SecurityUtils.getCurrentUserId();
        // 不在・越境・不可視は同一の 404（存在オラクル封じ）。Service の @Transactional の外で判定する
        var scope = writePrecheck.captureScope(
                AnnouncementScopeType.ORGANIZATION, orgId, AnnouncementErrorCode.ANNOUNCE_001);
        visibilityGuard.requireVisible(AnnouncementScopeType.ORGANIZATION, orgId, announcementId, userId);
        // 拒否判定 → 取引の外で作者の退会照会 → 書き込み取引。照会が失敗したら何も書かない
        Long authorId = writePrecheck.assertPinnable(announcementId, userId);
        Set<Long> existing = withdrawnAuthorIds.existingAmong(Collections.singletonList(authorId));
        var entity = writePrecheck.writeInLiveScope(
                scope, () -> announcementFeedService.togglePin(announcementId, userId));

        var item = new AnnouncementFeedService.AnnouncementFeedItem(entity, false);
        AnnouncementFeedItemDto dto = AnnouncementFeedItemDto.from(item, existing);

        return ResponseEntity.ok(ApiResponse.of(dto));
    }

    // ═════════════════════════════════════════════════════════════
    // POST /api/v1/organizations/{orgId}/announcements/{id}/read — 既読マーク（冪等）
    // ═════════════════════════════════════════════════════════════

    /**
     * お知らせを既読にする（冪等）。
     *
     * <p>
     * 既に既読の場合はノーオペレーション（200 OK を返す）。
     * </p>
     *
     * <p>
     * <b>認可は可視性ベース（「見える＝既読にできる」・設計書 F02.6 §6.2.1）</b>。
     * {@code orgId} は Service まで通し、(1) {@code announcementId} が当該組織に帰属すること、
     * (2) そのお知らせが<b>当該組織の一覧でその閲覧者に見えること</b>の検証に用いる。
     * 在籍（メンバーシップ）では判定しない — 一覧は非メンバーにも {@code PUBLIC} を返すため、
     * 在籍で絞ると「見えているのに既読にできない」不整合が生じる。逆に在籍だけを見ると
     * 応援者が一覧に出ない内輪限定を既読化できてしまう。配下チームのみ所属者は
     * 組織スコープでは {@code PUBLIC} 可視となり、一覧・既読の集合が一致する。
     * </p>
     *
     * @param orgId          組織 ID（スコープ帰属検証・可視性検証に使用。捨ててはならない）
     * @param announcementId お知らせフィード ID
     * @return 200 OK（既読結果）
     */
    @PostMapping("/{id}/read")
    @Operation(
            summary = "既読マーク（組織）",
            description = "指定したお知らせを既読にする。冪等。既に既読の場合はノーオペレーション。")
    public ResponseEntity<ApiResponse<Map<String, Object>>> markAsRead(
            @PathVariable Long orgId,
            @PathVariable("id") Long announcementId) {

        Long userId = SecurityUtils.getCurrentUserId();
        announcementReadCommandService.markAsRead(AnnouncementScopeType.ORGANIZATION, orgId, announcementId, userId);

        return ResponseEntity.ok(ApiResponse.of(Map.of(
                "id", announcementId,
                "isRead", true)));
    }

    // ═════════════════════════════════════════════════════════════
    // POST /api/v1/organizations/{orgId}/announcements/read-all — 全件既読
    // ═════════════════════════════════════════════════════════════

    /**
     * 組織スコープの全未読お知らせを一括既読にする。
     *
     * <p><b>応答（#2530 ①）</b>: {@code markedCount} は<b>実際に既読化した件数</b>である
     * （以前はハードコードの {@code 0} を返していた）。1 リクエストの防御上限
     * （{@code 500 × 20 = 10,000 件}）で打ち切った場合は {@code hasMoreUnread=true} を返す。
     * チームスコープ版（{@code AnnouncementFeedController}）と同一契約。</p>
     *
     * @param orgId 組織 ID
     * @return 200 OK（既読マーク件数と残余の有無）
     */
    @PostMapping("/read-all")
    @Operation(
            summary = "全件既読（組織）",
            description = "組織スコープの全未読お知らせを一括既読にする。"
                    + "1 リクエストの上限（500 件 × 20 チャンク）で打ち切った場合は hasMoreUnread=true を返す。")
    public ResponseEntity<ApiResponse<AnnouncementMarkAllReadResultDto>> markAllAsRead(
            @PathVariable Long orgId) {

        Long userId = SecurityUtils.getCurrentUserId();
        AnnouncementReadService.MarkAllReadOutcome outcome =
                announcementReadCommandService.markAllAsRead(AnnouncementScopeType.ORGANIZATION, orgId, userId);

        return ResponseEntity.ok(ApiResponse.of(AnnouncementMarkAllReadResultDto.builder()
                .markedCount(outcome.markedCount())
                .hasMoreUnread(outcome.hasMoreUnread())
                .build()));
    }

    // ═════════════════════════════════════════════════════════════
    // POST /api/v1/organizations/{orgId}/announcements/read-batch — 表示中の ID を既読
    // ═════════════════════════════════════════════════════════════

    /**
     * 表示中の組織お知らせを ID 指定で既読にする（ALIC-1 §2.4）。
     *
     * <p>チームダッシュボードに出ている組織告知（宛先チームの現役メンバーに届く分）は、組織一覧・組織 read-all の
     * 直属範囲には入らないので、画面に取得済みの未読項目の ID を最大 50 件まで送って既読にする。
     * 1 件ずつ宛先資格（Qd / Qa）と課金で判定し、通ったものだけを 1 tx で書く。通らない ID（存在しない・パスの組織と違う・
     * 宛先外・見えない・期限切れ・元削除済み・課金 HIDDEN）は黙って飛ばし、<b>件数だけ</b>返す。
     * 評価の障害は 500 で 1 行も書かない。認可は判定部品 {@code AnnouncementReadCommandService} が行う。</p>
     *
     * @param orgId   組織 ID（パスの組織に属する告知だけを対象にする）
     * @param request 既読にする ID（1〜50 件）
     * @return 200 OK（既読になった件数だけ）
     */
    @PostMapping("/read-batch")
    @AuthorizedInService
    @AlwaysReachable(category = AlwaysReachableCategory.CORE,
            reason = "既存のお知らせ既読の中核入口。宛先資格（組織の役割・宛先チームの役割）と課金の認可は AnnouncementReadCommandService で行う")
    @Operation(
            summary = "表示中の組織お知らせを一括既読",
            description = "画面に取得済みの組織お知らせの ID（最大50件）を既読にする。宛先チームの現役メンバーも対象。"
                    + "通らない ID は黙って飛ばし、既読になった件数だけ返す。")
    public ResponseEntity<ApiResponse<AnnouncementReadBatchResultDto>> markBatchAsRead(
            @PathVariable Long orgId,
            @Valid @RequestBody AnnouncementReadBatchRequestDto request) {

        Long userId = SecurityUtils.getCurrentUserId();
        int markedCount = announcementReadCommandService.markBatch(orgId, request.feedIds(), userId);
        return ResponseEntity.ok(ApiResponse.of(new AnnouncementReadBatchResultDto(markedCount)));
    }

    /**
     * 閲覧者が、お知らせの宛先の記録（チームグループ名・チーム数）を見てよいか。
     *
     * <p>チームグループの閲覧 API（{@code GET /organizations/{slug}/team-groups}）と同じ判定:
     * 組織の MEMBER 以上または SYSTEM_ADMIN（F01.2.1 §3.1・§10.1）。組織お知らせ一覧は非メンバーにも
     * PUBLIC 告知を返すが、グループ構成までは渡さない。
     * Service の {@code @Transactional} 内に置くと他ドメイン Repository へ到達する（D-3T）ため、入口の Controller で判定する。</p>
     */
    private boolean canViewTargetAudience(Long userId, Long orgId) {
        if (userId == null) {
            return false;
        }
        return accessControlService.isSystemAdmin(userId)
                || accessControlService.hasRoleOrAbove(userId, orgId, "ORGANIZATION", "MEMBER");
    }
}
