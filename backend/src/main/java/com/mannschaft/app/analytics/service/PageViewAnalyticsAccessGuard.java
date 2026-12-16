package com.mannschaft.app.analytics.service;

import com.mannschaft.app.analytics.PageViewScopeType;
import com.mannschaft.app.analytics.TeamOrgAnalyticsErrorCode;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * アクセス解析集計取得（GET）の認可ガード（F10.8）。
 *
 * <p>{@code GET /api/v1/teams/{slug}/analytics} ・{@code GET /api/v1/organizations/{slug}/analytics} の
 * <b>Controller 入口</b>で、操作者が当該スコープで閲覧可能なロールであることを検証する。
 * 判定本体は既存基盤 {@link AccessControlService} に委譲し、独自の認可述語を発明しない
 * （既存戒め「認可は既存基盤に倣う」）。認可は共有メソッドに埋めず Controller 入口で閉じる
 * （既存戒め「共有メソッドにガードを付けるな」＝バッチ巻き添え回避）。手本は F03.8
 * {@code EventScopeAccessGuard} だが、応答コードの写像が異なる（下記）。</p>
 *
 * <h2>403 でなく 404 に統一する理由（設計書 §3.2 / §3.3・EventScopeAccessGuard との差異）</h2>
 * <p>{@code EventScopeAccessGuard} は非メンバーを 403（{@code COMMON_002}）で返すが、本ガードは
 * <b>非該当ユーザーも存在しないスコープも一律 404（{@code TEAMANALYTICS_001}）で秘匿</b>する。
 * 403 を返すと「実在する非該当スコープ」と「存在しないスコープ」を攻撃者が区別できてしまい、
 * 権限の有無を探索されるため、両者を 404 に統一して観測を潰す（IDOR 隠蔽）。
 * SYSTEM_ADMIN は全スコープ許可。未認証（{@code userId == null}）は本ガードに到達する前に
 * 認証フィルタ層で 401 になる想定だが、防御的に {@code null} も 404 に写像する。</p>
 *
 * <p><b>認可根治戦役 CMP-260917-1350 Phase 1 で是正（スコープ差分あり）</b>: 組織サイドバー
 * （{@code orgSidebar.analytics}）は ADMIN 限定表示だが、チームサイドバー（{@code teamSidebar.item.analytics}）
 * は MEMBER 閲覧可のままである。この FE の表示差に合わせ、<b>ORGANIZATION スコープのみ</b>
 * ADMIN/DEPUTY_ADMIN（または SYSTEM_ADMIN）に限定し（{@link AccessControlService#isAdminOrAbove}）、
 * <b>TEAM スコープは従来どおり {@link AccessControlService#isMember} による MEMBER 閲覧可のまま
 * 維持する</b>（{@code TeamAnalyticsControllerTest} は accessGuard を丸ごとモックしているため
 * この差分崩れを検知できない。2026-09-17 CI で ORGANIZATION と同じ扱いにしかけた事故の是正）。</p>
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class PageViewAnalyticsAccessGuard {

    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 集計取得の認可を検証する。非メンバー / 未認証は 404（{@code TEAMANALYTICS_001}）で秘匿する。
     *
     * <p>Controller は slug を {@code TeamService.resolveTeamId} /
     * {@code OrganizationService.resolveOrgId} で解決したうえで、解決済み {@code scopeId} を渡す
     * （存在しない slug は resolve 側が {@code TEAM_001} 等の 404 を投げるため、本ガードは
     * 「実在するスコープに対する非メンバーアクセス」を 404 に写像する役割）。</p>
     *
     * @param userId    操作者ユーザー ID（未認証なら {@code null}）
     * @param scopeType スコープ種別（{@code TEAM} / {@code ORGANIZATION}）
     * @param scopeId   URL パス由来の解決済みスコープ ID
     * @throws BusinessException 閲覧不可（ORGANIZATION は ADMIN 未満、TEAM は非メンバー） /
     *                            未認証（{@code TEAMANALYTICS_001} / 404）
     */
    public void requireScopeMember(Long userId, PageViewScopeType scopeType, Long scopeId) {
        if (userId != null && accessControlService.isSystemAdmin(userId)) {
            return;
        }
        if (userId == null || !isAllowed(userId, scopeType, scopeId)) {
            throw new BusinessException(TeamOrgAnalyticsErrorCode.TEAMANALYTICS_001);
        }
    }

    private boolean isAllowed(Long userId, PageViewScopeType scopeType, Long scopeId) {
        if (scopeType == PageViewScopeType.ORGANIZATION) {
            return accessControlService.isAdminOrAbove(userId, scopeId, scopeType.name());
        }
        // CMP-261124-0159: TEAM の在籍確認は共通の門で行い、非公開チームの中身はそのチームの正式メンバー以上に限る
        // （在籍サポーター・ロールだけ残った元管理者は非メンバーと同じ 404 TEAMANALYTICS_001。F00 §20.5.2 analytics 行）
        return scopeContentAccessGate.canAccessScopeContent(userId, scopeId, scopeType.name());
    }
}
