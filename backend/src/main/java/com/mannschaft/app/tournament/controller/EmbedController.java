package com.mannschaft.app.tournament.controller;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import com.mannschaft.app.common.security.IntentionallyPublic;
import com.mannschaft.app.tournament.dto.publicview.PublicFixtureResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicRankingResponse;
import com.mannschaft.app.tournament.dto.publicview.PublicStandingResponse;
import com.mannschaft.app.tournament.service.PublicTournamentQueryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 埋め込みウィジェット用コントローラー。
 * 3 endpoints: standings, bracket, rankings
 *
 * <p>認可根治戦役 Wave2 トランシェ2C: {@code getEmbedStandings} は従来 tId/divId の可視性・束縛検証が
 * 完全欠落しており、非公開大会の順位表を匿名でも閲覧できる IDOR の穴だった。</p>
 *
 * <p>CMP-261216-1827: 公開大会 API と同じ入口 {@link PublicTournamentQueryService} を通す
 * （組織の公開条件 → 大会の公開条件 → 部門の束縛）。応答も公開専用 DTO（作成者 ID・version・
 * スコア修正理由・user ID・{@code "Team {id}"} の代わり名を出さない）。</p>
 *
 * <p><b>公開根拠（{@link IntentionallyPublic}）</b>: 外部サイトに iframe 等で埋め込む前提のため未ログイン到達が必須。
 * 3 経路とも {@code SecurityConfig} で {@code permitAll()} 済み（下記の matcher 式）。公開してよい範囲は
 * {@link com.mannschaft.app.tournament.controller.PublicTournamentController} と同じ（公開組織の PUBLIC・公開状態の大会のみ。
 * それ以外は 404）。旧実装は {@code TournamentService#verifyPublicAccess} の直接呼び出しで認可シグナルを満たしていたが、
 * 入口を {@link PublicTournamentQueryService} に一本化したため、根拠を本注釈で宣言する。</p>
 */
@IntentionallyPublic({
        "/api/v1/embed/organizations/*/tournaments/*/standings/*",
        "/api/v1/embed/organizations/*/tournaments/*/bracket",
        "/api/v1/embed/organizations/*/tournaments/*/rankings/*"
})
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1/embed/organizations/{orgId}/tournaments/{tId}")
@Tag(name = "埋め込みウィジェット", description = "F08.7 埋め込み用順位表・ブラケット・ランキング")
@RequiredArgsConstructor
public class EmbedController {

    private final PublicTournamentQueryService publicTournamentQueryService;

    @GetMapping("/standings/{divId}")
    @Operation(summary = "埋め込み用順位表")
    public ResponseEntity<ApiResponse<List<PublicStandingResponse>>> getEmbedStandings(
            @PathVariable Long orgId, @PathVariable Long tId, @PathVariable Long divId) {
        return ResponseEntity.ok(ApiResponse.of(publicTournamentQueryService.getStandings(orgId, tId, divId)));
    }

    @GetMapping("/bracket")
    @Operation(summary = "埋め込み用トーナメント表")
    public ResponseEntity<ApiResponse<List<PublicFixtureResponse>>> getEmbedBracket(
            @PathVariable Long orgId, @PathVariable Long tId) {
        return ResponseEntity.ok(ApiResponse.of(publicTournamentQueryService.getBracket(orgId, tId)));
    }

    @GetMapping("/rankings/{statKey}")
    @Operation(summary = "埋め込み用個人ランキング")
    public ResponseEntity<ApiResponse<List<PublicRankingResponse>>> getEmbedRankings(
            @PathVariable Long orgId, @PathVariable Long tId, @PathVariable String statKey) {
        // F08.7 項目①: 埋め込みは多くが未ログイン閲覧。閲覧者 ID を伝播し F19.1 本人可視性で名前解決する
        // （未ログインなら汎用ラベル、ログイン中メンバーなら相応の表示名）。
        Long viewerUserId = SecurityUtils.getCurrentUserIdOrNull();
        return ResponseEntity.ok(ApiResponse.of(publicTournamentQueryService
                .getRankings(orgId, tId, statKey, PageRequest.of(0, 50), viewerUserId).getContent()));
    }
}
