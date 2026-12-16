package com.mannschaft.app.common.security;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;

/**
 * {@code @PreAuthorize} の SpEL からパス変数（scopeId）を参照して per-scope 認可を行うガード。
 *
 * <p>判定本体は {@link AccessControlService} に委譲し、ロジックを一元化する。
 * 既存 {@code AdminRoleChecker} / {@code QuickMemoAccessGuard} の定石に倣い、
 * {@code Authentication} の principal name からユーザー ID をパースする。</p>
 *
 * <p>使用例:
 * <pre>{@code @PreAuthorize("@accessGuard.isScopeAdmin(authentication, #teamId, 'TEAM')")}</pre>
 * </p>
 *
 * <p><strong>設計上の取り決め（設計書 §3.3.1）:</strong></p>
 * <ol>
 *   <li><strong>SYSTEM_ADMIN を特別扱いしない</strong> — 当該スコープのロールだけで判定する
 *       （運営権限はスコープの権限に載せない。戦役 Z-A PR3 で短絡を撤去）。</li>
 *   <li><strong>非公開チームの読み取りでは管理者判定に在籍を要する</strong>（CMP-261124-0159 PR-SA・F00 §20.2 規則 9）—
 *       {@link #isScopeAdmin} / {@link #isScopeStrictAdmin} / {@link #hasScopePermission} は、読み取りの要求
 *       （{@link com.mannschaft.app.common.ReadRequestContext#isReadRequest}）で TEAM の非公開チーム（{@code MEMBERS_AND_ABOVE}）なら
 *       {@link ScopeContentAccessGate#isBeyondTeamContentCap} を AND し、在籍（memberships）を失って {@code user_roles} のロール
 *       だけが残った元管理者を通さない。書き込み・公開側のチーム・組織では従来と同一。</li>
 *   <li><strong>null / 非認証 / パース失敗は false</strong> — DB を参照せず早期に false を返す。</li>
 *   <li><strong>scopeType は文字列リテラル</strong> — SpEL から {@code 'TEAM'} / {@code 'ORGANIZATION'} を渡す。</li>
 *   <li><strong>委譲先の再利用</strong> — 新規 SQL は追加しない。</li>
 *   <li><strong>boolean を返す（例外を投げない）</strong> — SpEL は boolean を期待するため
 *       {@code checkXxx}（void・例外送出）ではなく {@code isXxx}（boolean）系に委譲する。</li>
 * </ol>
 *
 * <p>設計書: docs/security/03_role_authority_model.md §3.3</p>
 */
@Component("accessGuard")
@RequiredArgsConstructor
public class AccessGuard {

    private final AccessControlService accessControlService;
    /** CMP-261124-0159: スコープの中身を読む共通の門（親チーム上限）。 */
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 当該スコープの ADMIN/DEPUTY_ADMIN なら true。
     *
     * @param authentication 現在の認証情報
     * @param scopeId        スコープ ID（チーム ID または組織 ID）
     * @param scopeType      スコープ種別（"TEAM" / "ORGANIZATION"）
     * @return 許可なら true
     */
    public boolean isScopeAdmin(Authentication authentication, Long scopeId, String scopeType) {
        Long userId = resolveUserId(authentication);
        if (userId == null) {
            return false;
        }
        return accessControlService.isAdminOrAbove(userId, scopeId, scopeType)
                && withinContentCapForRead(userId, scopeId, scopeType);
    }

    /**
     * 当該スコープの ADMIN（DEPUTY_ADMIN を除く）なら true。
     *
     * @param authentication 現在の認証情報
     * @param scopeId        スコープ ID
     * @param scopeType      スコープ種別
     * @return 許可なら true
     */
    public boolean isScopeStrictAdmin(Authentication authentication, Long scopeId, String scopeType) {
        Long userId = resolveUserId(authentication);
        if (userId == null) {
            return false;
        }
        return accessControlService.isAdmin(userId, scopeId, scopeType)
                && withinContentCapForRead(userId, scopeId, scopeType);
    }

    /**
     * 当該スコープのメンバー（MEMBER 以上）なら true。
     *
     * @param authentication 現在の認証情報
     * @param scopeId        スコープ ID
     * @param scopeType      スコープ種別
     * @return 許可なら true
     */
    public boolean isScopeMember(Authentication authentication, Long scopeId, String scopeType) {
        Long userId = resolveUserId(authentication);
        if (userId == null) {
            return false;
        }
        return accessControlService.isMember(userId, scopeId, scopeType);
    }

    /**
     * 当該スコープの中身を読める（共通の門 {@link ScopeContentAccessGate#canAccessScopeContent}）なら true（CMP-261124-0159）。
     *
     * <p>{@link #isScopeMember} の読み取り版。非公開チーム（{@code MEMBERS_AND_ABOVE}）では正式メンバー以上だけが真
     * （在籍サポーター等は部外者と同じく {@code @PreAuthorize} で拒否され、応答も部外者と同一の 403 COMMON_002 になる）。
     * 組織・公開側のチームでは所属判定と同じ。</p>
     *
     * <p>本クラスの取り決め 1 のとおり SYSTEM_ADMIN を特別扱いしない。共通の門も SYSTEM_ADMIN を特別扱いしない
     * （F00 §20.3）。本メソッドへ置き換えた経路（試合一覧・入口の解決・チーム統計）は、従来も下流の所属確認で非所属の
     * SYSTEM_ADMIN を拒否していたため、ここで通すと新たなバイパスになる（docs/security/03_role_authority_model.md の
     * テナント業務情報の分離）。</p>
     *
     * @param authentication 現在の認証情報
     * @param scopeId        スコープ ID
     * @param scopeType      スコープ種別
     * @return 許可なら true
     */
    public boolean canAccessScopeContent(Authentication authentication, Long scopeId, String scopeType) {
        Long userId = resolveUserId(authentication);
        if (userId == null) {
            return false;
        }
        return scopeContentAccessGate.canAccessScopeContent(userId, scopeId, scopeType);
    }

    /**
     * {@link #isScopeAdmin} に親チーム上限を AND した判定（CMP-261124-0159 PR-W9。管理者専用の読み取り経路用）。
     *
     * <p>{@link #isScopeAdmin} はロール（user_roles）だけで判定するため、在籍を失って ADMIN / DEPUTY_ADMIN のロールだけが
     * 残った者でも非公開チームの中身が読めてしまう。ここでは非公開チーム（{@code MEMBERS_AND_ABOVE}）で正式メンバー以上でない者を
     * 拒否する。公開側のチーム・組織では {@link #isScopeAdmin} と同一。</p>
     *
     * <p>本クラスの取り決め 1 のとおり SYSTEM_ADMIN を特別扱いしない（main #5590 で入った SYSTEM_ADMIN の先行短絡は
     * 戦役 Z-A PR3 で撤去。SYSTEM_ADMIN はチーム・組織に入らない運用管理専用のため、非所属の SYSTEM_ADMIN は部外者と同一の応答）。</p>
     *
     * @param authentication 現在の認証情報
     * @param scopeId        スコープ ID
     * @param scopeType      スコープ種別
     * @return 許可なら true
     */
    public boolean isScopeAdminWithinContentCap(Authentication authentication, Long scopeId, String scopeType) {
        Long userId = resolveUserId(authentication);
        if (userId == null) {
            return false;
        }
        return accessControlService.isAdminOrAbove(userId, scopeId, scopeType)
                && !scopeContentAccessGate.isBeyondTeamContentCap(userId, scopeId, scopeType);
    }

    /**
     * 当該スコープで指定 permission を保有するなら true
     *（DEPUTY_ADMIN の細粒度権限用）。
     *
     * @param authentication 現在の認証情報
     * @param scopeId        スコープ ID
     * @param scopeType      スコープ種別
     * @param permission     必要な Permission 名
     * @return 許可なら true
     */
    public boolean hasScopePermission(Authentication authentication, Long scopeId,
                                      String scopeType, String permission) {
        Long userId = resolveUserId(authentication);
        if (userId == null) {
            return false;
        }
        return accessControlService.hasPermission(userId, scopeId, scopeType, permission)
                && withinContentCapForRead(userId, scopeId, scopeType);
    }

    /**
     * 認証主体のアカウントが有効（未削除かつ ACTIVE）なら true（CMP-261124-0159 PR-Z4）。
     *
     * <p>管理者の判定が {@code user_roles} の行の有無だけを見る経路（Service の構築子の署名が凍結されていて判定を差し替えられないもの）で、
     * 利用停止・論理削除の後も有効な JWT と管理者ロールが残っている人を通さないために、{@code @PreAuthorize} で AND する。
     * 判定は {@link AccessControlService#isActiveUser}（{@code isAdminOrAbove} と同じ有効性の条件）。</p>
     *
     * @param authentication 現在の認証情報
     * @return 有効なアカウントなら true（未認証は false）
     */
    public boolean isActiveAccount(Authentication authentication) {
        Long userId = resolveUserId(authentication);
        return userId != null && accessControlService.isActiveUser(userId);
    }

    /**
     * チームの親チーム上限の内側なら true（CMP-261124-0159 PR-Z4。管理者・所属の判定は呼び出し先の既存の認可に任せる入口用）。
     *
     * <p>公開側のチームでは常に true（既存の認可の応答コードを変えない）。非公開チーム（{@code MEMBERS_AND_ABOVE}）では、正式メンバー以上
     * （在籍が MEMBER、または在籍したうえで ADMIN / DEPUTY_ADMIN）だけが true で、在籍を失ってロールだけが残った元管理者・サポーター・
     * ゲスト・部外者は {@code @PreAuthorize} で部外者と同一の 403 になる。運用管理者（SYSTEM_ADMIN）も免除しない
     * （docs/security/03 §3.6・#4965。在籍の無い運用管理者は業務データを読まない）。構築子の署名が凍結されている Service の読み取りに、
     * コントローラから上限を AND するために使う。</p>
     *
     * @param authentication 現在の認証情報
     * @param teamId         チーム ID
     * @return 上限の内側なら true（未認証は false）
     */
    public boolean withinTeamContentCapForRead(Authentication authentication, Long teamId) {
        Long userId = resolveUserId(authentication);
        if (userId == null) {
            return false;
        }
        // 免除なし（区分 (b)）。docs/security/03 §3.6（2026-11-15 マスター裁定・#4965）: 運用管理者はテナントの業務データを読まない
        return !scopeContentAccessGate.isBeyondTeamContentCap(userId, teamId, "TEAM");
    }

    /**
     * 読み取りの要求なら親チーム上限の内側か（CMP-261124-0159 PR-SA）。書き込みの要求では常に true（従来と同一）。
     * 上限の照会はロール判定が真のときだけ撃つ（拒否経路・書き込みの照会本数を増やさない）。
     */
    private boolean withinContentCapForRead(Long userId, Long scopeId, String scopeType) {
        return !com.mannschaft.app.common.ReadRequestContext.isReadRequest()
                || !scopeContentAccessGate.isBeyondTeamContentCapUnlessSystemAdmin(userId, scopeId, scopeType);
    }

    /**
     * Authentication からユーザー ID を解決する。
     * null / 非認証 / 数値パース失敗の場合は {@code null} を返す（呼出側で false 扱い）。
     *
     * @param authentication 認証情報
     * @return ユーザー ID。解決不能なら {@code null}
     */
    private Long resolveUserId(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return null;
        }
        try {
            return Long.parseLong(authentication.getName());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
