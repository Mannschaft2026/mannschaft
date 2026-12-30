package com.mannschaft.app.tournament.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.PagedResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.paging.PageRequests;
import com.mannschaft.app.common.security.IntentionallyPublic;
import com.mannschaft.app.tournament.dto.publicview.PublicDivisionResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicFixtureResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicMatchdayResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicMatrixResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicParticipantResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicRankingResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicStandingResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicTournamentResponse;
import com.mannschaft.app.tournament.service.PublicTournamentQueryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 公開API（SSR・未認証アクセス用）コントローラー。
 * 9 endpoints: list, detail, divisions, participants, matchdays, standings, rankings, bracket, matrix
 *
 * <p><b>公開根拠（{@link IntentionallyPublic} クラス付与・凍結ストア該当 1 EP）</b>:
 * 本 Controller の全 Mapping エンドポイントは {@code SecurityConfig} で
 * {@code permitAll()} 済み。</p>
 *
 * <p><b>根拠</b>:
 * SecurityConfig — requestMatchers(GET, "/api/v1/public/organizations/&#42;/tournaments"
 * 他 divisions / participants / matchdays / standings / matrix / rankings / bracket).permitAll()
 * </p>
 *
 * <p><b>公開してよいと判断した理由</b>:
 * F08.7 公開大会参照。入口 {@link PublicTournamentQueryService} が、<b>組織が公開組織ページと同じ条件で公開</b>
 * （PUBLIC・ACTIVE・未アーカイブ・未削除。満たさなければ公開組織 API と同じ PUBLIC_001）かつ
 * <b>大会が visibility=PUBLIC・公開状態</b>（満たさなければ不在と同じ 404）のときだけ通す。
 * 「PUBLIC＝誰でも閲覧」という仕様上の約束を満たすために未ログイン到達が必須（permitAll
 * を怠ると deny-by-default が 401 で弾き公約違反になる）。
 * </p>
 *
 * <p><b>応答</b>（CMP-261216-1827）: ログイン後画面と共有の DTO ではなく公開専用 DTO
 * （{@code tournament.dto.publicview}）。作成者 ID・version・スコア修正理由・user ID・チームの内部 ID・
 * {@code "Team {id}"} の代わり名を出さない。主催組織に加盟中の非公開チームは名前だけ出し slug を出さない。
 * アーカイブ済み・削除済み・非加盟のチームは名前も null。</p>
 *
 * <p>認可根治戦役 Wave5 監査済。レスポンス項目が将来増えた場合は公開の妥当性が崩れうるため、
 * 当該 DTO の変更時は本注釈の妥当性を再評価すること。</p>
 */
@IntentionallyPublic({
        "/api/v1/public/organizations/*/tournaments",
        "/api/v1/public/organizations/*/tournaments/*",
        "/api/v1/public/organizations/*/tournaments/*/divisions",
        "/api/v1/public/organizations/*/tournaments/*/divisions/*/participants",
        "/api/v1/public/organizations/*/tournaments/*/divisions/*/matchdays",
        "/api/v1/public/organizations/*/tournaments/*/divisions/*/standings",
        "/api/v1/public/organizations/*/tournaments/*/divisions/*/matrix",
        "/api/v1/public/organizations/*/tournaments/*/rankings/*",
        "/api/v1/public/organizations/*/tournaments/*/bracket"
})
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/public/organizations/{orgId}/tournaments")
@Tag(name = "公開大会API", description = "F08.7 公開大会参照（認証不要）")
@RequiredArgsConstructor
public class PublicTournamentController {

    /** 一覧の既定件数。 */
    private static final int DEFAULT_LIST_SIZE = 20;
    /** ランキングの既定件数。 */
    private static final int DEFAULT_RANKING_SIZE = 50;
    /** 1 ページの上限（既存の公開 API と同じ）。 */
    private static final int MAX_PAGE_SIZE = 100;

    private final PublicTournamentQueryService publicTournamentQueryService;

    @GetMapping
    @Operation(summary = "公開大会一覧",
            description = "公開組織の PUBLIC・公開状態（OPEN / IN_PROGRESS / COMPLETED）の大会。"
                    + " 組織が公開でなければ 404（PUBLIC_001）。page<0 は 0、size<=0 は既定 20、101 以上は 100 に丸める。")
    public ResponseEntity<PagedResponse<PublicTournamentResponse>> listPublicTournaments(
            @PathVariable Long orgId,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size) {
        Pageable pageable = buildPageable(page, size, DEFAULT_LIST_SIZE);
        return ResponseEntity.ok(toPaged(publicTournamentQueryService.listPublicTournaments(orgId, pageable),
                pageable));
    }

    @GetMapping("/{tId}")
    @Operation(summary = "公開大会詳細")
    public ResponseEntity<ApiResponse<PublicTournamentResponse>> getPublicTournament(
            @PathVariable Long orgId, @PathVariable Long tId) {
        return ResponseEntity.ok(ApiResponse.of(publicTournamentQueryService.getPublicTournament(orgId, tId)));
    }

    @GetMapping("/{tId}/divisions")
    @Operation(summary = "公開部門一覧", description = "部門の id・名前・階層・表示順（階層→表示順）。")
    public ResponseEntity<ApiResponse<List<PublicDivisionResponse>>> listPublicDivisions(
            @PathVariable Long orgId, @PathVariable Long tId) {
        return ResponseEntity.ok(ApiResponse.of(publicTournamentQueryService.listDivisions(orgId, tId)));
    }

    @GetMapping("/{tId}/divisions/{divId}/participants")
    @Operation(summary = "公開参加チーム一覧",
            description = "表示名（未解決は null）・参加状態・公開チームだけ slug。user ID・連絡先は含まない。")
    public ResponseEntity<ApiResponse<List<PublicParticipantResponse>>> listPublicParticipants(
            @PathVariable Long orgId, @PathVariable Long tId, @PathVariable Long divId) {
        return ResponseEntity.ok(ApiResponse.of(publicTournamentQueryService.listParticipants(orgId, tId, divId)));
    }

    @GetMapping("/{tId}/divisions/{divId}/matchdays")
    @Operation(summary = "公開節一覧（節ごとの結果）",
            description = "節と各試合の対戦チーム表示名・日時・スコア・状態。スコア修正理由・個人成績は含まない。")
    public ResponseEntity<ApiResponse<List<PublicMatchdayResponse>>> listPublicMatchdays(
            @PathVariable Long orgId, @PathVariable Long tId, @PathVariable Long divId) {
        return ResponseEntity.ok(ApiResponse.of(publicTournamentQueryService.listMatchdays(orgId, tId, divId)));
    }

    @GetMapping("/{tId}/divisions/{divId}/standings")
    @Operation(summary = "公開順位表")
    public ResponseEntity<ApiResponse<List<PublicStandingResponse>>> getPublicStandings(
            @PathVariable Long orgId, @PathVariable Long tId, @PathVariable Long divId) {
        return ResponseEntity.ok(ApiResponse.of(publicTournamentQueryService.getStandings(orgId, tId, divId)));
    }

    @GetMapping("/{tId}/rankings/{statKey}")
    @Operation(summary = "公開個人ランキング",
            description = "page<0 は 0、size<=0 は既定 50、101 以上は 100 に丸める。選手の user ID は含まない。")
    public ResponseEntity<PagedResponse<PublicRankingResponse>> getPublicRankings(
            @PathVariable Long orgId, @PathVariable Long tId, @PathVariable String statKey,
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "50") int size) {
        Pageable pageable = buildPageable(page, size, DEFAULT_RANKING_SIZE);
        // F08.7 項目①: 公開SSR経路。閲覧者 ID を伝播し F19.1 本人可視性で名前解決する
        // （未ログインなら汎用ラベル、ログイン中メンバーなら相応の表示名）。大会・組織の公開範囲は閲覧者で変えない。
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        return ResponseEntity.ok(toPaged(
                publicTournamentQueryService.getRankings(orgId, tId, statKey, pageable, viewerUserId), pageable));
    }

    @GetMapping("/{tId}/bracket")
    @Operation(summary = "公開トーナメント表", description = "各枠にチーム表示名。BYE・未確定の枠は null。")
    public ResponseEntity<ApiResponse<List<PublicFixtureResponse>>> getPublicBracket(
            @PathVariable Long orgId, @PathVariable Long tId) {
        return ResponseEntity.ok(ApiResponse.of(publicTournamentQueryService.getBracket(orgId, tId)));
    }

    @GetMapping("/{tId}/divisions/{divId}/matrix")
    @Operation(summary = "公開対戦マトリクス")
    public ResponseEntity<ApiResponse<PublicMatrixResponse>> getPublicMatrix(
            @PathVariable Long orgId, @PathVariable Long tId, @PathVariable Long divId) {
        return ResponseEntity.ok(ApiResponse.of(publicTournamentQueryService.getMatrix(orgId, tId, divId)));
    }

    /**
     * ページ指定を丸める（既存の公開 API {@code PublicTimelinePostController} と同じ規則。CMP-261216-1827 AC-9）。
     * page は 0 以上、size は 1〜{@value #MAX_PAGE_SIZE}（0 以下は既定値）。丸めた後の値で共通部品
     * {@link PageRequests} に組み立てさせる（巨大な page の桁あふれはそちらが 400 にする）。
     */
    private static Pageable buildPageable(int page, int size, int defaultSize) {
        int safePage = Math.max(page, 0);
        int safeSize = (size <= 0) ? defaultSize : Math.min(size, MAX_PAGE_SIZE);
        return PageRequests.of(safePage, safeSize, MAX_PAGE_SIZE);
    }

    /** meta には丸め後の page・size を入れる。 */
    private static <T> PagedResponse<T> toPaged(Page<T> result, Pageable pageable) {
        return PagedResponse.of(result.getContent(), new PagedResponse.PageMeta(result.getTotalElements(),
                pageable.getPageNumber(), pageable.getPageSize(), result.getTotalPages()));
    }
}
