package com.mannschaft.app.common.visibility;

import java.util.Map;
import java.util.Set;

/**
 * ユーザーの複数スコープにわたるメンバーシップ・ロール情報のスナップショット値オブジェクト。
 *
 * <p>{@code MembershipBatchQueryService.snapshotForUser(...)} が返す不変のビューで、
 * 1 リクエスト内で複数 {@code ContentVisibilityResolver} が共有・参照する。</p>
 *
 * <p>設計書 {@code docs/features/F00_content_visibility_resolver.md} §10.2 / §11.6
 * のシグネチャに準拠する。</p>
 *
 * @param systemAdmin              SystemAdmin ロール保有
 * @param roleByScope             direct メンバーシップにおけるスコープ → ロール名のマップ
 * @param parentOrgByScope        TEAM スコープ → ACTIVE な親 ORGANIZATION ID の<strong>集合</strong>のマップ
 *                                （F01.2.1 §9.2 #2〜#6: 複数の親組織に対応。
 *                                ORGANIZATION スコープは自身のみの集合として entry を持つ）
 * @param orgMemberOf             親 ORG での所属を示す {@code ORGANIZATION} スコープ集合
 *                                （= 直接所属。{@code ORGANIZATION_WIDE}（上向き 1 段）判定に用いる）
 * @param suspendedOrgIds         非アクティブ（削除済 / SUSPENDED）と判定された
 *                                「{@code parentOrgByScope} に現れる ORG（親 ORG / 当該 ORG）」の ID 集合 §11.6
 * @param descendantMemberOfOrgIds viewer が「再帰的配下メンバー（直属（全子孫組織）∪ 配下 ACTIVE チーム）」
 *                                である ORG の ID 集合（フェーズ M2 / {@code ORGANIZATION_AND_DESCENDANTS}
 *                                下向き再帰判定に用いる）。{@code orgMemberOf}（直接所属）とは
 *                                <strong>別フィールド</strong>であり、組織メンバー定義（G3）には影響しない。
 * @param orgRoleByScope          親 ORG（{@code ORGANIZATION} スコープ）への<strong>直接所属ロール名</strong>の
 *                                マップ（CMP-017b で追加）。{@code orgMemberOf} が「所属しているか（真偽）」
 *                                しか持たず閾値評価ができなかったため、同じ一括取得結果からロール名を
 *                                取り出して保持する。{@code roleByScope}（direct スコープ）とは
 *                                <strong>別フィールド</strong>であり、既存判定には一切影響しない。
 *                                キーは常に {@code ScopeKey("ORGANIZATION", orgId)}。
 * @param descendantRoleByOrgId   {@code descendantMemberOfOrgIds} の各根 ORG における
 *                                viewer の<strong>実効ロール名</strong>（CMP-017b 三b で追加）。
 *                                所属集合が「配下に属するか（真偽）」しか持たず
 *                                {@code ORGANIZATION_AND_DESCENDANTS} 段で閲覧閾値
 *                                （{@code schedules.min_view_role}）を評価できなかったため、
 *                                <strong>同じ 1 クエリの結果</strong>からロール名を取り出して保持する。
 *                                同一根に複数の所属経路がある場合は最も強いロールを採る。
 *                                ロール名が解決できない所属は本マップに現れない（所属集合には残る）。
 * @param membersOnlyTeamIds      判定対象コンテンツの所属チーム（direct の TEAM スコープ）のうち、
 *                                非公開チーム（{@code teams.visibility = MEMBERS_AND_ABOVE}）の ID 集合
 *                                （閲覧者のロールが既に MEMBER 以上のチームは上限が発動し得ないため問い合わせず、含まれないことがある）
 *                                （CMP-261124-0159・F00 §20.2 規則 4/5）。{@link #isBeyondMembersOnlyTeamCap} が
 *                                親チーム上限の判定に使う。SystemAdmin のスナップショットでは常に空（上限を課さない。規則 6）。
 * @param roleOnlyTeamIds         direct の TEAM のうち、{@code user_roles} の権限ロールはあるが在籍（memberships）が無いチームの ID
 *                                （CMP-261124-0159 PR-SA。非公開チームでは上限の内側に数えない）
 */
public record UserScopeRoleSnapshot(
        boolean systemAdmin,
        Map<ScopeKey, String> roleByScope,
        Map<ScopeKey, Set<Long>> parentOrgByScope,
        Set<ScopeKey> orgMemberOf,
        Set<Long> suspendedOrgIds,
        Set<Long> descendantMemberOfOrgIds,
        Map<ScopeKey, String> orgRoleByScope,
        Map<Long, String> descendantRoleByOrgId,
        Set<Long> membersOnlyTeamIds,
        Set<Long> roleOnlyTeamIds) {

    /**
     * 防御的コピーは行わない（呼び出し元が不変 Map/Set を渡す前提）。
     * null は空コレクションへ正規化する。
     */
    public UserScopeRoleSnapshot {
        membersOnlyTeamIds = membersOnlyTeamIds != null ? membersOnlyTeamIds : Set.of();
        roleOnlyTeamIds = roleOnlyTeamIds != null ? roleOnlyTeamIds : Set.of();
        roleByScope = roleByScope != null ? roleByScope : Map.of();
        parentOrgByScope = parentOrgByScope != null ? parentOrgByScope : Map.of();
        orgMemberOf = orgMemberOf != null ? orgMemberOf : Set.of();
        suspendedOrgIds = suspendedOrgIds != null ? suspendedOrgIds : Set.of();
        descendantMemberOfOrgIds = descendantMemberOfOrgIds != null ? descendantMemberOfOrgIds : Set.of();
        orgRoleByScope = orgRoleByScope != null ? orgRoleByScope : Map.of();
        descendantRoleByOrgId = descendantRoleByOrgId != null ? descendantRoleByOrgId : Map.of();
    }

    /**
     * CMP-261124-0159 PR-SA 以前の 9 引数呼び出しとの後方互換コンストラクタ。
     * {@code roleOnlyTeamIds} を空集合（在籍の無いロールなし）で補完してカノニカルコンストラクタへ委譲する。
     */
    public UserScopeRoleSnapshot(
            boolean systemAdmin,
            Map<ScopeKey, String> roleByScope,
            Map<ScopeKey, Set<Long>> parentOrgByScope,
            Set<ScopeKey> orgMemberOf,
            Set<Long> suspendedOrgIds,
            Set<Long> descendantMemberOfOrgIds,
            Map<ScopeKey, String> orgRoleByScope,
            Map<Long, String> descendantRoleByOrgId,
            Set<Long> membersOnlyTeamIds) {
        this(systemAdmin, roleByScope, parentOrgByScope, orgMemberOf, suspendedOrgIds,
                descendantMemberOfOrgIds, orgRoleByScope, descendantRoleByOrgId, membersOnlyTeamIds, Set.of());
    }

    /**
     * CMP-261124-0159 以前の 8 引数呼び出しとの後方互換コンストラクタ。
     * {@code membersOnlyTeamIds} を空集合（親チーム上限なし）で補完してカノニカルコンストラクタへ委譲する。
     */
    public UserScopeRoleSnapshot(
            boolean systemAdmin,
            Map<ScopeKey, String> roleByScope,
            Map<ScopeKey, Set<Long>> parentOrgByScope,
            Set<ScopeKey> orgMemberOf,
            Set<Long> suspendedOrgIds,
            Set<Long> descendantMemberOfOrgIds,
            Map<ScopeKey, String> orgRoleByScope,
            Map<Long, String> descendantRoleByOrgId) {
        this(systemAdmin, roleByScope, parentOrgByScope, orgMemberOf, suspendedOrgIds,
                descendantMemberOfOrgIds, orgRoleByScope, descendantRoleByOrgId, Set.of());
    }

    /**
     * CMP-017b 三b 以前の 7 引数呼び出しとの後方互換コンストラクタ。
     * {@code descendantRoleByOrgId} を空マップで補完してカノニカルコンストラクタへ委譲する。
     */
    public UserScopeRoleSnapshot(
            boolean systemAdmin,
            Map<ScopeKey, String> roleByScope,
            Map<ScopeKey, Set<Long>> parentOrgByScope,
            Set<ScopeKey> orgMemberOf,
            Set<Long> suspendedOrgIds,
            Set<Long> descendantMemberOfOrgIds,
            Map<ScopeKey, String> orgRoleByScope) {
        this(systemAdmin, roleByScope, parentOrgByScope, orgMemberOf, suspendedOrgIds,
                descendantMemberOfOrgIds, orgRoleByScope, Map.of());
    }

    /**
     * CMP-017b 以前の 6 引数呼び出しとの後方互換コンストラクタ。
     * {@code orgRoleByScope} を空マップで補完してカノニカルコンストラクタへ委譲する。
     */
    public UserScopeRoleSnapshot(
            boolean systemAdmin,
            Map<ScopeKey, String> roleByScope,
            Map<ScopeKey, Set<Long>> parentOrgByScope,
            Set<ScopeKey> orgMemberOf,
            Set<Long> suspendedOrgIds,
            Set<Long> descendantMemberOfOrgIds) {
        this(systemAdmin, roleByScope, parentOrgByScope, orgMemberOf, suspendedOrgIds,
                descendantMemberOfOrgIds, Map.of(), Map.of());
    }

    /**
     * フェーズ M2 以前の 5 引数呼び出しとの後方互換コンストラクタ。
     * {@code descendantMemberOfOrgIds} を空集合で補完してカノニカルコンストラクタへ委譲する。
     *
     * <p>{@code ORGANIZATION_AND_DESCENDANTS} を扱わない既存 Resolver テスト・呼び出し元は
     * 本コンストラクタ経由で従来どおり 5 引数で生成でき、挙動も従来と完全一致する。</p>
     */
    public UserScopeRoleSnapshot(
            boolean systemAdmin,
            Map<ScopeKey, String> roleByScope,
            Map<ScopeKey, Set<Long>> parentOrgByScope,
            Set<ScopeKey> orgMemberOf,
            Set<Long> suspendedOrgIds) {
        this(systemAdmin, roleByScope, parentOrgByScope, orgMemberOf, suspendedOrgIds,
                Set.of(), Map.of(), Map.of());
    }

    /**
     * 匿名ユーザー（未ログイン or userId=null）用の空スナップショット。
     */
    public static UserScopeRoleSnapshot empty() {
        return new UserScopeRoleSnapshot(
                false, Map.of(), Map.of(), Set.of(), Set.of(), Set.of(), Map.of(), Map.of());
    }

    /**
     * SystemAdmin ユーザー用の高速パススナップショット。
     * 後続のメンバーシップ確認 SQL を発行せずに済むため、
     * {@link MembershipBatchQueryService} は SysAdmin 判定後即座に本値を返す。
     *
     * <p>record コンポーネント accessor と衝突するため、static factory は
     * {@code forSystemAdmin} という名称を採用している。</p>
     */
    public static UserScopeRoleSnapshot forSystemAdmin() {
        return new UserScopeRoleSnapshot(
                true, Map.of(), Map.of(), Set.of(), Set.of(), Set.of(), Map.of(), Map.of());
    }

    public boolean isSystemAdmin() {
        return systemAdmin;
    }

    /**
     * 非公開チームの集合を差し替えた複製を返す（{@link MembershipBatchQueryService} が組み立てに使う）。
     */
    public UserScopeRoleSnapshot withMembersOnlyTeamIds(Set<Long> teamIds) {
        return new UserScopeRoleSnapshot(systemAdmin, roleByScope, parentOrgByScope, orgMemberOf, suspendedOrgIds,
                descendantMemberOfOrgIds, orgRoleByScope, descendantRoleByOrgId,
                teamIds != null ? Set.copyOf(teamIds) : Set.of(), roleOnlyTeamIds);
    }

    /**
     * 親チーム上限（CMP-261124-0159・F00 §20.2）を越えるかを返す。
     *
     * <p>コンテンツの所属スコープが非公開チーム（{@link #membersOnlyTeamIds} に含まれる TEAM）で、
     * 閲覧者のそのチームでのロールが MEMBER 未満（SUPPORTER・GUEST・非所属・未ログイン）なら true。
     * 判定はチーム詳細の正準判定（{@code TeamVisibilityMapper} の {@code MEMBERS_AND_ABOVE} を
     * {@link #hasRoleOrAbove(ScopeKey, String)} で評価する）と同じ規則で、二つ目の判定器を作らない（規則 2）。
     * 公開側のチーム・TEAM 以外のスコープでは常に false（規則 3）。SystemAdmin は false（規則 6）。
     * 親組織の ADMIN であっても、そのチームでのロールが無ければ true（規則 7）。</p>
     *
     * <p>在籍（memberships）を伴わない権限ロール（{@link #roleOnlyTeamIds}。在籍を失って {@code user_roles} の
     * ADMIN / DEPUTY_ADMIN だけが残った元管理者）は、非公開チームでは上限の内側に数えない（true）。共通の門の
     * {@code isRegularMemberOrAbove}（在籍したうえでの ADMIN / DEPUTY_ADMIN）と同じ規則（CMP-261124-0159 PR-SA）。</p>
     */
    public boolean isBeyondMembersOnlyTeamCap(ScopeKey scope) {
        if (systemAdmin || scope == null || scope.scopeId() == null) {
            return false;
        }
        if (!"TEAM".equals(scope.scopeType()) || !membersOnlyTeamIds.contains(scope.scopeId())) {
            return false;
        }
        return !hasRoleOrAbove(scope, "MEMBER") || roleOnlyTeamIds.contains(scope.scopeId());
    }

    /**
     * スコープへの直接メンバーシップ（または SystemAdmin）を持つかを返す。
     *
     * <p>JOBBER 等の並行ロール（{@link RolePriority} マップ未登録）は、
     * {@code user_roles} 行が存在しても通常のメンバーとは区別する。
     * F13.1 §2.9 の仕様により、並行ロール保有者は MEMBERS_ONLY コンテンツを閲覧できない。</p>
     */
    public boolean isMemberOf(ScopeKey scope) {
        if (scope == null) {
            return false;
        }
        if (systemAdmin) {
            return true;
        }
        String role = roleByScope.get(scope);
        // JOBBER 等の並行ロール（RolePriority マップ未登録）は不可視
        return role != null && RolePriority.isRegistered(role);
    }

    /**
     * スコープにおいて要求ロール以上の権限を持つかを返す。
     * SystemAdmin は常に true。
     */
    public boolean hasRoleOrAbove(ScopeKey scope, String required) {
        if (systemAdmin) {
            return true;
        }
        if (scope == null) {
            return false;
        }
        String role = roleByScope.get(scope);
        return role != null && RolePriority.isAtLeast(role, required);
    }

    /**
     * 当該スコープの「親 ORG」へのメンバーシップを持つかを返す。
     * ORGANIZATION_WIDE 公開判定の中核ロジック。SystemAdmin は常に true。
     */
    public boolean isMemberOfParentOrg(ScopeKey scope) {
        if (systemAdmin) {
            return true;
        }
        if (scope == null) {
            return false;
        }
        // 複数の親組織: 停止中でない親のうちいずれかのメンバーなら真（OR）。停止中の親を経由する権利は数えない。
        for (Long parentOrg : activeParentOrgs(scope)) {
            if (orgMemberOf.contains(new ScopeKey("ORGANIZATION", parentOrg))) {
                return true;
            }
        }
        return false;
    }

    /**
     * 当該スコープの「親 ORG」において、要求ロール以上の<strong>直接所属ロール</strong>を
     * 持つかを返す（CMP-017b）。SystemAdmin は常に true。
     *
     * <p>{@link #isMemberOfParentOrg(ScopeKey)} が「親 ORG に所属しているか」しか答えられないのに対し、
     * 本メソッドは親 ORG での役職の高さを閾値で評価する。設計書
     * {@code docs/features/F03.1_schedule_shared.md}「{@code min_view_role} の評価スコープ（親子関係）」が
     * 定める「{@code visibility='ORGANIZATION'} のときは親組織への直接所属ロールで評価する」を
     * 実現するための土台である。</p>
     *
     * <p>参照するのは {@link #orgRoleByScope}（親 ORG の直接所属ロール）であり、
     * {@link #roleByScope}（コンテンツ所有スコープの直接所属ロール）ではない。
     * 「親グループのロールは子グループへ継承しない」という設計書の規定に従い、両者は混ぜない。</p>
     *
     * @param scope    コンテンツ所有スコープ（TEAM を想定。ORGANIZATION スコープは自身が親として登録される）
     * @param required 必要ロール名
     * @return 親 ORG で {@code required} 以上のロールを持つなら {@code true}
     */
    public boolean hasParentOrgRoleOrAbove(ScopeKey scope, String required) {
        if (systemAdmin) {
            return true;
        }
        if (scope == null) {
            return false;
        }
        // 複数の親組織: 停止中でない親のうちいずれかで必要ロール以上なら真（OR）。
        for (Long parentOrg : activeParentOrgs(scope)) {
            String role = orgRoleByScope.get(new ScopeKey("ORGANIZATION", parentOrg));
            if (role != null && RolePriority.isAtLeast(role, required)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 親 ORG が削除済 / SUSPENDED 状態かを返す。
     * 複数の親組織を持つ場合は<strong>すべての親</strong>が非アクティブのときだけ true
     * （一部の親が停止中でも、アクティブな親を経由する経路が残るため。停止中の親を経由する権利は
     * {@link #isMemberOfParentOrg} / {@link #hasParentOrgRoleOrAbove} 側で数えない）。
     * 親 ORG が判定不能（マッピング無し）の場合は false。
     * 設計書 §11.6 連鎖ルール: 非アクティブ親 ORG 配下の TEAM コンテンツは
     * SystemAdmin 以外不可視（fail-closed）。
     */
    public boolean isParentOrgInactive(ScopeKey scope) {
        if (scope == null) {
            return false;
        }
        Set<Long> parents = parentOrgByScope.get(scope);
        return parents != null && !parents.isEmpty() && suspendedOrgIds.containsAll(parents);
    }

    /** スコープの親組織のうち、停止中（非アクティブ）でないものを返す（F01.2.1 §9.2 #6）。 */
    private Set<Long> activeParentOrgs(ScopeKey scope) {
        Set<Long> parents = parentOrgByScope.get(scope);
        if (parents == null || parents.isEmpty()) {
            return Set.of();
        }
        Set<Long> active = new java.util.HashSet<>(parents);
        active.removeAll(suspendedOrgIds);
        return active;
    }

    /**
     * 当該 ORG スコープのコンテンツが「再帰的配下メンバー」として可視かを返す
     * （フェーズ M2 / {@link StandardVisibility#ORGANIZATION_AND_DESCENDANTS} の中核ロジック）。
     *
     * <p>{@link #isMemberOfParentOrg(ScopeKey)}（上向き 1 段）の<strong>下向き再帰の鏡像</strong>。
     * scope が ORGANIZATION スコープであり、かつ viewer がその ORG を根とした再帰的配下ツリー
     * （全子孫組織の直属 ∪ それら組織の ACTIVE 参加チームメンバー）に属するなら true。</p>
     *
     * <p><strong>所属軸であり SUPPORTER を含む</strong>（G7）。SystemAdmin は常に true。
     * 直接所属（{@link #orgMemberOf}）とは別フィールド {@link #descendantMemberOfOrgIds} を参照するため、
     * {@link #isMemberOf(ScopeKey)} / {@link #isMemberOfParentOrg(ScopeKey)} の挙動には影響しない。</p>
     */
    public boolean isDescendantMemberOf(ScopeKey scope) {
        if (systemAdmin) {
            return true;
        }
        if (scope == null || !"ORGANIZATION".equals(scope.scopeType())) {
            return false;
        }
        return descendantMemberOfOrgIds.contains(scope.scopeId());
    }

    /**
     * 当該 ORG スコープの「再帰的配下ツリーにおける実効ロール」が要求ロール以上かを返す
     * （CMP-017b 三b）。SystemAdmin は常に true。
     *
     * <p>{@link #isDescendantMemberOf(ScopeKey)} が「配下に属するか（真偽）」しか答えられないため、
     * {@link StandardVisibility#ORGANIZATION_AND_DESCENDANTS} 段では閲覧閾値
     * （{@code schedules.min_view_role}）を評価する材料が無く、配下チームの SUPPORTER に
     * 組織の {@code MEMBER_PLUS} 予定が見えていた。本メソッドは
     * {@link #hasRoleOrAbove(ScopeKey, String)}（所有スコープ直接所属）・
     * {@link #hasParentOrgRoleOrAbove(ScopeKey, String)}（上向き 1 段）に対応する
     * <strong>下向き再帰版</strong>である。</p>
     *
     * <p>参照するのは {@link #descendantRoleByOrgId} のみで、
     * {@link #roleByScope} / {@link #orgRoleByScope} は見ない（軸を混ぜない）。
     * 配下所属が無い、あるいはロール名が解決できない場合は {@code false}（fail-closed）。</p>
     *
     * @param scope    コンテンツ所有スコープ（{@code ORGANIZATION} のみ有効）
     * @param required 必要ロール名
     * @return 当該 ORG の配下ツリーで {@code required} 以上のロールを持つなら {@code true}
     */
    public boolean hasDescendantRoleOrAbove(ScopeKey scope, String required) {
        if (systemAdmin) {
            return true;
        }
        if (scope == null || !"ORGANIZATION".equals(scope.scopeType())) {
            return false;
        }
        String role = descendantRoleByOrgId.get(scope.scopeId());
        return role != null && RolePriority.isAtLeast(role, required);
    }

    /**
     * 当該 ORG スコープの ORG <strong>自身</strong>が削除済 / SUSPENDED 状態かを返す
     * （§11.6 連鎖ルールの「下向き再帰版」鏡像）。
     *
     * <p>{@link #isParentOrgInactive(ScopeKey)} は TEAM コンテンツの「親 ORG」を見るが、
     * {@link StandardVisibility#ORGANIZATION_AND_DESCENDANTS} は ORG スコープのコンテンツが対象であり、
     * 評価すべき非アクティブ判定は「当該 ORG 自身」である。{@code parentOrgByScope} は
     * ORGANIZATION スコープに対して自身の ORG ID を entry として持つ（{@code ScopeAncestorResolver}）ため、
     * 当該 ORG 自身が非アクティブ集合 {@code suspendedOrgIds} に含まれるかで判定する。</p>
     *
     * <p>scope が ORGANIZATION でない、または判定不能（マッピング無し）の場合は false。</p>
     */
    public boolean isOrgInactive(ScopeKey scope) {
        if (scope == null || !"ORGANIZATION".equals(scope.scopeType())) {
            return false;
        }
        return suspendedOrgIds.contains(scope.scopeId());
    }
}
