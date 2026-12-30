package com.mannschaft.app.tournament.controller;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ErrorResponse;
import com.mannschaft.app.common.GlobalExceptionHandler;
import com.mannschaft.app.publicview.error.PublicViewErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

/**
 * 公開大会 API と埋め込み API に限って、組織の位置（{@code {orgId}}）が解決できないときの応答を
 * 非公開組織と同じ {@code PUBLIC_001}（404）に揃える（CMP-261216-1827 AC-6・AC-8）。
 *
 * <p><b>なぜ要るか</b>: 組織の位置は既存の共通規約（{@link com.mannschaft.app.config.ScopeSlugIdConverter}）で
 * slug も受ける。共通の振る舞いでは、存在しない slug・数値でない値は {@code COMMON_005}（404）になり、
 * 実在する非公開組織の slug は本経路の判定で {@code PUBLIC_001}（404）になる。エラーコードの違いから
 * 非公開組織の実在が分かってしまうため、本経路だけ両者を {@code PUBLIC_001} に揃える
 * （公開組織 API {@code /api/v1/public/organizations/{slug}} が存在しない slug にも非公開の slug にも
 * {@code PUBLIC_001} を返すのと同じ）。</p>
 *
 * <p><b>範囲</b>: {@link PublicTournamentController} と {@link EmbedController} だけ（{@code assignableTypes}）。
 * 変換器そのものと他の経路の振る舞いは変えない。組織以外の引数（大会 ID・部門 ID 等）の型変換失敗は
 * 共通のハンドラにそのまま任せる（数値でない ID は 400 {@code COMMON_001}）。応答本文は共通のハンドラが
 * {@link BusinessException} から作るものと同じ。</p>
 *
 * <p>{@code @RestControllerAdvice} にしないのは、戻り値が {@link ResponseEntity} で {@code @ResponseBody} が要らないためと、
 * 先行リリースの棚卸し（{@code extract_inventory.py}）が注釈名の文字列で {@code @RestController} を数えるため。</p>
 */
@ControllerAdvice(assignableTypes = {PublicTournamentController.class, EmbedController.class})
@Order(Ordered.HIGHEST_PRECEDENCE)
public class PublicTournamentOrgIdAdvice {

    /** 組織の位置のパス変数名（両 Controller の {@code @RequestMapping} と一致させる）。 */
    static final String ORG_ID_PATH_VARIABLE = "orgId";

    /**
     * 共通のハンドラ。{@code @WebMvcTest} のスライスでも起動できるよう遅延取得にする
     * （{@link com.mannschaft.app.common.featuregate.ExtendedScopeTypeBodyAdvice} と同じ流儀）。
     */
    private final ObjectProvider<GlobalExceptionHandler> globalExceptionHandler;

    public PublicTournamentOrgIdAdvice(ObjectProvider<GlobalExceptionHandler> globalExceptionHandler) {
        this.globalExceptionHandler = globalExceptionHandler;
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<ErrorResponse> handleTypeMismatch(MethodArgumentTypeMismatchException ex,
                                                            HttpServletRequest request) {
        GlobalExceptionHandler delegate = globalExceptionHandler.getObject();
        if (ORG_ID_PATH_VARIABLE.equals(ex.getName())) {
            return delegate.handleBusinessException(new BusinessException(PublicViewErrorCode.PUBLIC_001), request);
        }
        return delegate.handleTypeMismatch(ex);
    }
}
