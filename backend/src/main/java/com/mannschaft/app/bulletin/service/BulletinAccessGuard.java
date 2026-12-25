package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.role.service.RoleService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * 掲示板（F05.1）の認可ガード。
 *
 * <p>掲示板の各 Service が共通で使う「所属・ロール・権限」判定をここに集約する。
 * 設計書 F05.1 §2 権限表 / §5 ビジネスロジック / §6 セキュリティに従う。</p>
 *
 * <h2>スコープ対応方針</h2>
 * <p>掲示板の {@link ScopeType} は {@code ORGANIZATION / TEAM / PERSONAL / VILLAGE} の 4 種だが、
 * メンバーシップ・ロール基盤（{@link AccessControlService} / {@link RoleService}）が扱えるのは
 * {@code TEAM / ORGANIZATION} のみである。設計書 §2 の対象レベルも組織・チームに限定される。</p>
 * <ul>
 *   <li>{@code TEAM / ORGANIZATION}: {@link AccessControlService} 経由で所属・ロール・権限を実効認可する。
 *       スレッド削除・ロック・カテゴリ削除といった管理操作の認可を本ガードで一貫して適用する。</li>
 *   <li>{@code PERSONAL}: ユーザー個人スコープ（{@code scope_id = userId}）。ロール基盤の外だが
 *       「本人であること」は本ガードで判定できるため、
 *       {@link #checkPersonalOwner(Long, Long)} で本人性を実効検証する。</li>
 *   <li>{@code VILLAGE}: 村は独自のメンバーシップ基盤（{@code village_memberships}）を持ち、
 *       {@code PostingIdentityService.validatePostingIdentity} /
 *       {@code VillageBulletinAccessService} が村メンバー・可視性を検証する。
 *       本ガードのロール基盤では村メンバーを判定できないため、
 *       <b>呼び出し側が村分岐で村ドメインの検証へ委譲すること</b>を前提とする。</li>
 * </ul>
 *
 * <h2>fail-closed 方針（重要）</h2>
 * <p>{@link #checkScopeContentAccess(Long, ScopeType, Long)} / {@link #checkMembershipForWrite(Long, ScopeType, Long)} は<b>全スコープ種別を網羅し、
 * 本ガードで判定できない種別は素通しせず拒否する</b>。委譲は「呼び出し側で分岐済み」を
 * 前提にしてよいが、<b>分岐漏れは素通しではなく拒否として現れる</b>ようにする。</p>
 *
 * <p>あわせて、スコープ付きパス経路（{@code /api/v1/{scopeType}/{scopeId}/bulletin/...}）では
 * {@code BulletinScopeIdResolver} が入口で受理スコープ種別を許可リスト制限しており、
 * 判定手段を持たない種別はそもそも本ガードまで到達しない（二段構え）。</p>

 * <p>他のロール判定メソッド（{@link #isAdmin} / {@link #isAdminOrAbove} / {@link #isSupporter} /
 * {@link #requireManageContent} / {@link #requireCanCreateThread}）は従来どおり
 * TEAM / ORGANIZATION のみを実効判定する。これらはいずれも
 * {@link #checkScopeContentAccess(Long, ScopeType, Long)} / {@link #checkMembershipForWrite(Long, ScopeType, Long)} の後に呼ばれる設計であり、
 * PERSONAL では本人であることが先に保証されているため「本人＝自スコープの管理者」として
 * 素通りさせてよい（個人掲示板の所有者が自分の投稿を管理できる従来挙動を維持する）。</p>
 *
 * <p>認可違反は共通 403（{@link CommonErrorCode#COMMON_002}）を流用する（bulletin 専用認可エラーは作らない）。</p>
 *
 * <h2>親チーム上限（CMP-261124-0159・F00 §20）</h2>
 * <p>TEAM / ORGANIZATION の在籍確認は共通の門 {@link ScopeContentAccessGate} を通す。非公開チーム
 * （{@code MEMBERS_AND_ABOVE}）の中身は、そのチームの正式メンバー以上にだけ見せる。中身を返す読み取り（および応答に
 * 既存の投稿・カテゴリ等を含む更新）は {@link #checkScopeContentAccess}、中身を返さない書き込み（作成・削除・既読化）は
 * {@link #checkMembershipForWrite}。どちらも拒否は従来の非所属拒否と同一の 403（COMMON_002）。
 * {@code AccessControlService#checkMembership} / {@code #isMember} は直接呼ばない（番人 ScopeContentAccessGateCoverageTest）。</p>
 */
@Component
@RequiredArgsConstructor
public class BulletinAccessGuard {

    /** コンテンツ管理権限名（カテゴリ CRUD・ピン/ロック/アーカイブの DEPUTY_ADMIN 付与判定に使用）。 */
    public static final String MANAGE_CONTENT = "MANAGE_CONTENT";

    private final AccessControlService accessControlService;
    private final RoleService roleService;
    private final ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 当該スコープが {@link AccessControlService} のロール/メンバーシップ基盤で
     * 認可判定可能か（= TEAM / ORGANIZATION か）を返す。
     */
    private boolean isRoleManagedScope(ScopeType scopeType) {
        return scopeType == ScopeType.TEAM || scopeType == ScopeType.ORGANIZATION;
    }

    /**
     * 当該スコープへのアクセス資格を検証する。資格が無ければ 403（COMMON_002）。
     *
     * <p><b>全スコープ種別を網羅する（fail-closed）</b>。本メソッドは種別ごとに扱いを明示し、
     * 想定外の種別は拒否する。</p>
     *
     * <ul>
     *   <li>{@code TEAM / ORGANIZATION}: {@link AccessControlService} でメンバーシップを検証</li>
     *   <li>{@code PERSONAL}: 本人スコープ（{@code scope_id = userId}）ゆえ本人であることを検証。
     *       近隣の {@code BulletinAttachmentService} の PERSONAL 判定と同一の型</li>
     *   <li>{@code VILLAGE}: 村メンバー判定は本ガードのロール基盤の外にあり、村ドメインの
     *       {@code PostingIdentityService#validatePostingIdentity} /
     *       {@code VillageBulletinAccessService} が担う。<b>呼び出し側で村分岐を済ませること</b>を
     *       前提とし、本メソッドに村スコープが到達した場合は「村側の検証が漏れている」とみなして拒否する</li>
     *   <li>上記以外（大会連絡スコープ等）: 本ガードは判定手段を持たないため拒否する。
     *       各呼び出し側が {@code TournamentContactAccessService} 等へ分岐済みであること</li>
     * </ul>
     *
     * @throws BusinessException アクセス資格なし、または本ガードで判定できないスコープ種別
     *                           （{@link CommonErrorCode#COMMON_002}）
     */
    public void checkScopeContentAccess(Long userId, ScopeType scopeType, Long scopeId) {
        if (scopeType == null) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        switch (scopeType) {
            case TEAM, ORGANIZATION ->
                    scopeContentAccessGate.checkScopeContentAccess(userId, scopeId, scopeType.name());
            case PERSONAL -> checkPersonalOwner(userId, scopeId);
            // VILLAGE を含むそれ以外は本ガードでは判定できない。素通しせず拒否する（fail-closed）。
            default -> throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 中身を返さない書き込み（作成・削除・既読化）のためのアクセス資格の検証。判定は
     * {@link #checkScopeContentAccess} と同じスコープ網羅（fail-closed）で、TEAM / ORGANIZATION の在籍確認だけが
     * 共通の門の {@code checkMembershipForWrite}（従来の在籍確認と同一）になる。非公開チームにサポーター・ゲストが
     * 在籍しない不変条件に依拠する（F00 §20.3）。
     *
     * @throws BusinessException アクセス資格なし、または本ガードで判定できないスコープ種別
     *                           （{@link CommonErrorCode#COMMON_002}）
     */
    public void checkMembershipForWrite(Long userId, ScopeType scopeType, Long scopeId) {
        if (scopeType == null) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        switch (scopeType) {
            case TEAM, ORGANIZATION ->
                    scopeContentAccessGate.checkMembershipForWrite(userId, scopeId, scopeType.name());
            case PERSONAL -> checkPersonalOwner(userId, scopeId);
            default -> throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * PERSONAL スコープの本人チェック（{@code scope_id == userId}）。本人以外は 403。
     *
     * <p>個人掲示板はスコープ ID がそのまま所有者の user_id である。近隣の
     * {@code BulletinAttachmentService#checkPersonalOwner} と同一の判定に揃える。</p>
     *
     * @throws BusinessException 本人でない（{@link CommonErrorCode#COMMON_002}）
     */
    public void checkPersonalOwner(Long userId, Long scopeId) {
        if (userId == null || !userId.equals(scopeId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * ADMIN かどうかを返す（VILLAGE / PERSONAL では常に false）。
     */
    public boolean isAdmin(Long userId, ScopeType scopeType, Long scopeId) {
        return isRoleManagedScope(scopeType)
                && accessControlService.isAdmin(userId, scopeId, scopeType.name());
    }

    /**
     * ADMIN または DEPUTY_ADMIN かどうかを返す（VILLAGE / PERSONAL では常に false）。
     */
    public boolean isAdminOrAbove(Long userId, ScopeType scopeType, Long scopeId) {
        return isRoleManagedScope(scopeType)
                && accessControlService.isAdminOrAbove(userId, scopeId, scopeType.name());
    }

    /**
     * SUPPORTER かどうかを返す（VILLAGE / PERSONAL では常に false）。
     */
    public boolean isSupporter(Long userId, ScopeType scopeType, Long scopeId) {
        return isRoleManagedScope(scopeType)
                && accessControlService.isSupporter(userId, scopeId, scopeType.name());
    }

    /**
     * コンテンツ管理操作（カテゴリ CRUD・ピン/ロック/アーカイブ）を要求する。
     *
     * <p>設計書 §2: ADMIN は無条件許可、DEPUTY_ADMIN は {@code MANAGE_CONTENT} 権限保有時のみ許可。
     * {@code AccessControlService.checkAdminOrHasPermission} は ORGANIZATION 専用のため、
     * bulletin は TEAM / ORG 両対応となるよう本メソッドで判定する。</p>
     *
     * @throws BusinessException 権限なし（COMMON_002）
     */
    public void requireManageContent(Long userId, ScopeType scopeType, Long scopeId) {
        if (!isRoleManagedScope(scopeType)) {
            // VILLAGE / PERSONAL はロール基盤外。当該スコープ側に委ねる（ここではブロックしない）。
            return;
        }
        if (!canManageContent(userId, scopeType, scopeId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * {@link #requireManageContent} と同じ判定を真偽値で返す（行ごとの削除可否の組立て用）。
     * TEAM / ORGANIZATION 以外は false。
     */
    public boolean canManageContent(Long userId, ScopeType scopeType, Long scopeId) {
        if (!isRoleManagedScope(scopeType)) {
            return false;
        }
        // ADMIN は無条件許可。DEPUTY_ADMIN 等は MANAGE_CONTENT 権限を持つ場合のみ
        return accessControlService.isAdmin(userId, scopeId, scopeType.name())
                || roleService.hasPermission(userId, scopeId, scopeType.name(), MANAGE_CONTENT);
    }

    /**
     * ADMIN か、{@code MANAGE_CONTENT} を権限グループで明示的に付与された DEPUTY_ADMIN であることを要求する
     * （他人の添付の削除・CMP-261216-0925・マスター裁定 D4「スレッド削除とそろえる」）。
     *
     * <p>判定は {@link #requireManageContent}（スレッド・返信の削除）と同じ「ADMIN か、有効権限に MANAGE_CONTENT を持つ」。
     * {@code role_permissions.is_default} の既定権限だけでは DEPUTY_ADMIN を通さない（本番 seed では DEPUTY_ADMIN ×
     * MANAGE_CONTENT が既定で付くため、既定権限も数える {@link ScopeContentAccessGate#hasScopeAdminOrPermission} を使うと、
     * 権限グループを持たない副管理者まで他人の添付を消せてしまう）。共通の門 {@link ScopeContentAccessGate} を経由するため、
     * {@code @Transactional} な入口から呼んでも role ドメインの Repository へ越境しない（番人 D-3T）。
     * TEAM / ORGANIZATION 専用。</p>
     *
     * @throws BusinessException 権限なし（COMMON_002）
     */
    public void requireAdminOrContentDeputy(Long userId, ScopeType scopeType, Long scopeId) {
        if (!isAdminOrContentDeputy(userId, scopeType, scopeId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /** {@link #requireAdminOrContentDeputy} と同じ判定を真偽値で返す（添付の削除可否の組立て用）。 */
    public boolean isAdminOrContentDeputy(Long userId, ScopeType scopeType, Long scopeId) {
        return isRoleManagedScope(scopeType)
                && scopeContentAccessGate.hasScopeAdminOrEffectivePermission(
                        userId, scopeId, scopeType.name(), MANAGE_CONTENT);
    }

    /**
     * スレッド作成権限を要求する（設計書 §2 / §5）。
     *
     * <p>MEMBER 以上（SUPPORTER 不可）。さらにカテゴリの {@code post_min_role} を満たすこと。</p>
     *
     * @param userId       操作ユーザー
     * @param scopeType    スコープ種別
     * @param scopeId      スコープ ID
     * @param postMinRole  カテゴリに設定された投稿最低ロール（{@code ADMIN/DEPUTY_ADMIN/MEMBER/SUPPORTER}）
     * @throws BusinessException 権限なし（COMMON_002）
     */
    public void requireCanCreateThread(Long userId, ScopeType scopeType, Long scopeId, String postMinRole) {
        if (!isRoleManagedScope(scopeType)) {
            // VILLAGE は PostingIdentityService が村メンバー検証を担う。PERSONAL は本人スコープ。
            return;
        }
        // SUPPORTER はスレッド作成不可（返信のみ）
        if (accessControlService.isSupporter(userId, scopeId, scopeType.name())) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
        // カテゴリの post_min_role 充足を検証（例: post_min_role=ADMIN のカテゴリに MEMBER は投稿不可）
        String requiredRole = (postMinRole == null || postMinRole.isBlank()) ? "MEMBER" : postMinRole;
        if (!accessControlService.hasRoleOrAbove(userId, scopeId, scopeType.name(), requiredRole)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 本人または ADMIN/DEPUTY_ADMIN であることを検証する（スレッド/返信の更新・削除・重要度変更）。
     *
     * <p>VILLAGE / PERSONAL では本人判定のみ行う（ロール基盤外のため、本人以外は 403）。</p>
     *
     * @throws BusinessException 本人でも管理者でもない（COMMON_002）
     */
    public void checkOwnerOrAdmin(Long currentUserId, Long resourceOwnerId, ScopeType scopeType, Long scopeId) {
        if (currentUserId != null && currentUserId.equals(resourceOwnerId)) {
            return; // 本人は許可
        }
        if (!isAdminOrAbove(currentUserId, scopeType, scopeId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }
}
