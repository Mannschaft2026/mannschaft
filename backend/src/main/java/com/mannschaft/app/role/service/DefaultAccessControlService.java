package com.mannschaft.app.role.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.membership.domain.RoleKind;
import com.mannschaft.app.membership.domain.ScopeType;
import com.mannschaft.app.membership.repository.MembershipRepository;
import com.mannschaft.app.organization.service.OrganizationMembershipService;
import com.mannschaft.app.role.api.CareLinkQuery;
import com.mannschaft.app.role.api.LastAdminWithdrawalErrorProvider;
import com.mannschaft.app.role.authorization.RolePriority;
import com.mannschaft.app.role.authorization.RoleScopeRoleQuery;
import com.mannschaft.app.role.entity.RoleEntity;
import com.mannschaft.app.role.entity.UserRoleEntity;
import com.mannschaft.app.role.repository.RoleRepository;
import com.mannschaft.app.role.repository.UserRoleRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 認可の共通契約をrole内部で実装する。
 * メンバーシップ検証・ロール判定・権限チェックを一元的に提供する。
 * 既存の越境トランザクションは本移設では維持し、L4の境界返済で扱う。
 */
@Service("accessControlService")
@Transactional(readOnly = true)
public class DefaultAccessControlService implements AccessControlService {

    /**
     * 候補ページのTEAM在籍資格を2照会で返す。本人activeはUserServiceの公開状態とANDする。
     * 既存helperの意味を変えず、この投影ではarchive済み在籍も除外する。
     */
    public Map<TeamUserKey, TeamMembershipState> getTeamMembershipStates(java.util.Collection<TeamUserKey> keys) {
        if (keys == null || keys.isEmpty()) {
            return Map.of();
        }
        List<TeamUserKey> requested = keys.stream().filter(java.util.Objects::nonNull)
                .filter(key -> key.teamId() != null && key.userId() != null).distinct().toList();
        if (requested.isEmpty()) {
            return Map.of();
        }
        List<Long> teamIds = requested.stream().map(TeamUserKey::teamId).distinct().toList();
        List<Long> userIds = requested.stream().map(TeamUserKey::userId).distinct().toList();
        Map<TeamUserKey, TeamMembershipState> states = new LinkedHashMap<>();
        requested.forEach(key -> states.put(key, new TeamMembershipState(false, false)));
        List<MembershipRepository.TeamMembershipStateRow> rows = membershipRepository
                .findTeamMembershipStateRows(teamIds, userIds);
        Set<TeamUserKey> admins = userRoleRepository.findExplicitTeamAdminKeys(teamIds, userIds).stream()
                .map(row -> new TeamUserKey(row.getTeamId(), row.getUserId()))
                .collect(java.util.stream.Collectors.toSet());
        for (MembershipRepository.TeamMembershipStateRow row : rows) {
            TeamUserKey key = new TeamUserKey(row.getTeamId(), row.getUserId());
            if (states.containsKey(key) && Boolean.TRUE.equals(row.getActive())) {
                states.put(key, new TeamMembershipState(true,
                        row.getRoleKind() == RoleKind.MEMBER || admins.contains(key)));
            }
        }
        return Map.copyOf(states);
    }

    private final UserRoleRepository userRoleRepository;
    private final RoleRepository roleRepository;
    private final RoleService roleService;
    private final CareLinkQuery careLinkQuery;
    private final LastAdminWithdrawalErrorProvider lastAdminWithdrawalErrorProvider;
    private final RoleScopeRoleQuery roleScopeRoleQuery;
    private final MembershipRepository membershipRepository;
    private final MembershipScopeQueryService membershipScopeQueryService;

    /**
     * 欠陥Z 根治: 組織発コンテンツの応答・要対応集計の認可で「配下チーム所属」を含めるための越境窓口。
     *
     * <p>配下チームのみ所属するユーザーは組織に直接 {@code user_roles}/{@code memberships} を持たないため、
     * 直接所属のみを見る {@link #isMember} では弾かれる（実機 403 = COMMON_002 の真因）。
     * organization ドメインの {@code team_org_memberships}/{@code organizations} 再帰展開を直接参照せず、
     * Service メソッド呼び出し経由（CLAUDE.md ドメイン境界の原則・M2 #1644 と同じ越境窓口方式）で解決する。</p>
     */
    private final OrganizationMembershipService organizationMembershipService;

    /** SPIは必ず一実装とし、欠落や重複を起動時に検出する。 */
    public DefaultAccessControlService(UserRoleRepository userRoleRepository,
                                       RoleRepository roleRepository,
                                       RoleService roleService,
                                       MembershipRepository membershipRepository,
                                       MembershipScopeQueryService membershipScopeQueryService,
                                       OrganizationMembershipService organizationMembershipService,
                                       RoleScopeRoleQuery roleScopeRoleQuery,
                                       List<CareLinkQuery> careLinkQueries,
                                       List<LastAdminWithdrawalErrorProvider> lastAdminWithdrawalErrorProviders) {
        if (careLinkQueries.size() != 1) {
            throw new IllegalArgumentException("CareLinkQuery の実装は1つ必要です: " + careLinkQueries.size());
        }
        if (lastAdminWithdrawalErrorProviders.size() != 1) {
            throw new IllegalArgumentException("LastAdminWithdrawalErrorProvider の実装は1つ必要です: "
                    + lastAdminWithdrawalErrorProviders.size());
        }
        this.userRoleRepository = userRoleRepository;
        this.roleRepository = roleRepository;
        this.roleService = roleService;
        this.membershipRepository = membershipRepository;
        this.membershipScopeQueryService = membershipScopeQueryService;
        this.organizationMembershipService = organizationMembershipService;
        this.roleScopeRoleQuery = roleScopeRoleQuery;
        this.careLinkQuery = careLinkQueries.getFirst();
        this.lastAdminWithdrawalErrorProvider = lastAdminWithdrawalErrorProviders.getFirst();
    }

    private static final Set<String> ADMIN_ROLES = Set.of("ADMIN", "DEPUTY_ADMIN");

    /** ORG 再帰展開のサイクル防止上限（{@code OrgFanoutRecipientSource.MAX_ORG_DESCENDANT_DEPTH} と同値）。 */
    private static final int ORG_DESCENDANT_MAX_DEPTH = 32;

    // ========================================
    // メンバーシップ検証
    // ========================================

    /**
     * ユーザーがスコープのメンバーであることを検証する。非メンバーは403。
     */
    public void checkMembership(Long userId, Long scopeId, String scopeType) {
        if (!isMember(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * ユーザーがスコープのメンバーかどうかを返す。
     *
     * <p>F00.5 Phase 3: memberships テーブルを参照する（旧 user_roles 参照から切替）。
     * ADMIN/DEPUTY_ADMIN 等の権限ロール判定は引き続き user_roles 参照（isAdminOrAbove 等）。</p>
     */
    public boolean isMember(Long userId, Long scopeId, String scopeType) {
        ScopeType scope = ScopeType.valueOf(scopeType);
        return membershipRepository.existsActiveByUserAndScope(userId, scope, scopeId);
    }

    /**
     * スコープに<b>在籍中</b>のメンバーの userId を返す（CMP-260912-1525）。
     *
     * <p>{@link #isMember} の集合版であり、判定源は同じ {@code memberships}（{@code left_at IS NULL}）。
     * 1 人ずつ {@link #isMember} を呼ぶと人数ぶんクエリが出るため、まとめて 1 クエリで引く。</p>
     *
     * <h2>なぜ要るのか</h2>
     * <p>一覧系の API を「1 件ずつ取る経路」から「まとめて取る経路」へ変えると、
     * <b>1 件ずつなら効いていた対象側の所属チェックが落ちやすい</b>。
     * たとえば時給の一括取得を {@code teamId} だけで引くと、
     * 時給を設定されたあとに脱退した元メンバーの金銭情報まで返ってしまう
     * （単数取得は {@code checkMembership(targetUserId, ...)} で対象の現在の所属を見ていた）。
     * 呼び出し元のロール検査（誰が呼べるか）と対象の絞り込み（誰のデータを返すか）は別の軸であり、
     * 後者をこのメソッドで担保する。</p>
     *
     * @param scopeId   スコープ ID
     * @param scopeType スコープ種別（{@code "TEAM"} 等）
     * @return 在籍中メンバーの userId（重複なし。0 名なら空リスト）
     */
    public List<Long> listActiveMemberIds(Long scopeId, String scopeType) {
        ScopeType scope = ScopeType.valueOf(scopeType);
        return membershipRepository.findActiveDistinctUserIdsByScope(scope, scopeId);
    }

    /**
     * ユーザーがスコープの<b>正式メンバー以上</b>（ADMIN / DEPUTY_ADMIN / MEMBER）かどうかを返す（CMP-261012-0313）。
     *
     * <p>{@link #isMember} は在籍（{@code memberships}）の有無だけを見るため SUPPORTER も通す。
     * 本メソッドは在籍が {@code role_kind = MEMBER} であること、または在籍したうえで当該スコープの
     * ADMIN / DEPUTY_ADMIN であることを要求し、SUPPORTER・GUEST（在籍なし）・非メンバーを除く。
     * SYSTEM_ADMIN を特別扱いしない（在籍していなければ false）。</p>
     *
     * <p>既存の {@link #isMember} / {@link #checkMembership} の意味は変えない（SUPPORTER を通している他機能へ
     * 影響させないため、正式メンバー限定が要る入口だけがこちらを呼ぶ）。</p>
     */
    public boolean isRegularMemberOrAbove(Long userId, Long scopeId, String scopeType) {
        ScopeType scope = ScopeType.valueOf(scopeType);
        if (membershipRepository.existsActiveByUserAndScopeAndRoleKind(userId, scope, scopeId, RoleKind.MEMBER)) {
            return true;
        }
        return isMember(userId, scopeId, scopeType) && isAdminOrAbove(userId, scopeId, scopeType);
    }

    /**
     * {@link #isRegularMemberOrAbove} の例外版。違反時は 403（COMMON_002）。
     */
    public void checkRegularMemberOrAbove(Long userId, Long scopeId, String scopeType) {
        if (!isRegularMemberOrAbove(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * スコープに<b>正式メンバーとして在籍中</b>（{@code role_kind = MEMBER}・{@code left_at IS NULL}）の
     * userId を 1 クエリで返す（CMP-261012-0313）。
     *
     * <p>{@link #listActiveMemberIds} の SUPPORTER を除く版。ADMIN / DEPUTY_ADMIN は在籍が MEMBER 種別のため含まれる。
     * GUEST（user_roles のみ・在籍なし）と脱退者は含まれない。</p>
     *
     * @param scopeId   スコープ ID
     * @param scopeType スコープ種別（{@code "TEAM"} 等）
     * @return 正式メンバーの userId（重複なし。0 名なら空リスト）
     */
    public List<Long> listActiveRegularMemberIds(Long scopeId, String scopeType) {
        ScopeType scope = ScopeType.valueOf(scopeType);
        return membershipRepository.findActiveDistinctUserIdsByScopeAndRoleKind(scope, scopeId, RoleKind.MEMBER);
    }

    /**
     * ユーザーがスコープのメンバー、または（ORGANIZATION スコープのとき）その配下ツリーの
     * <b>応答母集団メンバー</b>かどうかを返す（欠陥Z 根治）。
     *
     * <p>組織発コンテンツ（出欠/アンケート）の応答・要対応集計では、配下チームのみに所属する
     * メンバーも組織コンテンツに回答できる必要がある（マスター御裁可①）。しかし配下チーム所属者は
     * 組織に直接 {@code memberships} を持たないため {@link #isMember} では false になり、実機で 403 になる。
     * 本メソッドは:</p>
     * <ul>
     *   <li>{@code ORGANIZATION} スコープ: {@code isMember(...) ||
     *       organizationMembershipService.isActiveMemberInOrgDistributionUniverse(scopeId, userId)}。
     *       後者は<b>純 SUPPORTER を除外</b>する（マスター御裁可②: 純 SUPPORTER は回答不可）。</li>
     *   <li>{@code TEAM} 等その他: 従来どおり {@link #isMember}（配下概念を持ち込まない・挙動不変）。</li>
     * </ul>
     *
     * <p>{@link #isMember}（直接所属のみ）の既存定義は変更しない。本メソッドは応答・要対応の
     * 認可入口専用に新設し、可視性層（F00）は別途 M2 #1644 で配下開放済みである。</p>
     *
     * @param userId    操作ユーザー
     * @param scopeId   スコープ ID（チーム ID または組織 ID）
     * @param scopeType スコープ種別（"TEAM" または "ORGANIZATION"）
     * @return メンバー、または ORGANIZATION 配下の応答母集団メンバー（純 SUPPORTER 除く）なら true
     */
    public boolean isMemberOrDescendant(Long userId, Long scopeId, String scopeType) {
        // 既存 3 引数版は純 SUPPORTER 除外（includeSupporters=false）に委譲して挙動温存（#1647 非回帰）。
        return isMemberOrDescendant(userId, scopeId, scopeType, false);
    }

    /**
     * {@link #isMemberOrDescendant(Long, Long, String)} の {@code includeSupporters} トグル版
     * （配信＝受信権 統一・関所(3)回答）。
     *
     * <p>組織発コンテンツ（出欠/アンケート）は、コンテンツの {@code includeSupporters} トグルに従って
     * 配信母集団が決まる（ON=配下 SUPPORTER 含む / OFF=配下 MEMBER のみ）。応答（回答）の認可母集団も
     * これと一致させるため、本オーバーロードは ORGANIZATION スコープで
     * {@link OrganizationMembershipService#isInOrgDistributionAudience(Long, Long, boolean)}
     * を呼び、トグルに応じて純 SUPPORTER の救済有無を切り替える。</p>
     *
     * <ul>
     *   <li>{@code includeSupporters=false}: 純 SUPPORTER を除外（既存 3 引数版と同一・#1647 非回帰）。</li>
     *   <li>{@code includeSupporters=true}: 配下 SUPPORTER も応答母集団に含む（トグル ON のコンテンツ）。</li>
     * </ul>
     *
     * <p>TEAM 等その他スコープは従来どおり {@link #isMember}（配下概念を持ち込まない・挙動不変）。</p>
     *
     * @param userId            操作ユーザー
     * @param scopeId           スコープ ID（チーム ID または組織 ID）
     * @param scopeType         スコープ種別（"TEAM" または "ORGANIZATION"）
     * @param includeSupporters コンテンツの配信トグル（true=配下 SUPPORTER 含む / false=純 SUPPORTER 除外）
     * @return メンバー、または ORGANIZATION 配下のトグル準拠配信母集団メンバーなら true
     */
    public boolean isMemberOrDescendant(Long userId, Long scopeId, String scopeType, boolean includeSupporters) {
        if (isMember(userId, scopeId, scopeType)) {
            return true;
        }
        if ("ORGANIZATION".equals(scopeType)) {
            return organizationMembershipService.isInOrgDistributionAudience(scopeId, userId, includeSupporters);
        }
        return false;
    }

    /**
     * ユーザーがスコープのメンバー、または ORGANIZATION 配下ツリーの応答母集団メンバーであることを
     * 検証する。いずれでもない場合は 403（COMMON_002）。
     *
     * <p>{@link #checkMembership} の配下対応版（欠陥Z 根治）。組織発コンテンツの応答・要対応集計の
     * 入口でのみ使用する。例外コードは既存 {@link #checkMembership} と同一（COMMON_002）。</p>
     *
     * @see #isMemberOrDescendant(Long, Long, String)
     */
    public void checkMembershipOrDescendant(Long userId, Long scopeId, String scopeType) {
        checkMembershipOrDescendant(userId, scopeId, scopeType, false);
    }

    /**
     * {@link #checkMembershipOrDescendant(Long, Long, String)} の {@code includeSupporters} トグル版。
     * いずれの母集団にも属さない場合は 403（COMMON_002）。
     *
     * <p>集約入口（action-required 等）では、トグル ON で配信された出欠/アンケに回答可能な配下 SUPPORTER も
     * 入口で弾かれないよう {@code includeSupporters=true} で広めに通す（per-content の絞りは各未回答クエリの
     * materialize 済み行で自然に効く）。単一コンテンツの回答経路は当該コンテンツのトグル値を渡す。</p>
     *
     * @see #isMemberOrDescendant(Long, Long, String, boolean)
     */
    public void checkMembershipOrDescendant(Long userId, Long scopeId, String scopeType,
                                            boolean includeSupporters) {
        if (!isMemberOrDescendant(userId, scopeId, scopeType, includeSupporters)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    // ========================================
    // ロール判定
    // ========================================

    /**
     * ユーザーのスコープ内ロール名を取得する。メンバーでない場合はnull。
     *
     * <p>F00.5 §8.3 根治: 所属ロール（MEMBER / SUPPORTER）は user_roles から削除済み
     * （{@code V60.010__delete_member_supporter_from_user_roles.sql}）のため、memberships を
     * 統合した {@link #resolveEffectiveRoleName} に委譲する。これにより memberships 専属の
     * MEMBER / SUPPORTER も正しいロール名で返るようになり、過小権限バグが解消される。</p>
     */
    public String getRoleName(Long userId, Long scopeId, String scopeType) {
        return resolveEffectiveRoleName(userId, scopeId, scopeType);
    }

    /**
     * ユーザーのスコープ内「有効ロール名」を解決する（F00.5 §8.3 統合ロール解決）。
     *
     * <p>F00.5 で所属（memberships）と権限ロール（user_roles）が分離されたことに伴い、
     * 1 スコープに対するユーザーのロールは次の 2 系統に分散している（SYSTEM_ADMIN はスコープのロールに含めない）:</p>
     * <ul>
     *   <li><b>権限ロール</b>: {@code user_roles} 由来（ADMIN / DEPUTY_ADMIN / GUEST など）</li>
     *   <li><b>所属ロール</b>: {@code memberships.role_kind} 由来（MEMBER / SUPPORTER）</li>
     * </ul>
     *
     * <p>本メソッドは両系統のロール名を集め、{@code roles} テーブルの priority が最小
     * （= 最強）のロール名を返す。どちらにも該当が無ければ {@code null} を返す。</p>
     *
     * <p>例:</p>
     * <ul>
     *   <li>memberships のみ MEMBER → {@code "MEMBER"}</li>
     *   <li>memberships のみ SUPPORTER → {@code "SUPPORTER"}</li>
     *   <li>user_roles ADMIN ＋ memberships MEMBER → {@code "ADMIN"}（priority 最強を採用）</li>
     *   <li>user_roles GUEST のみ → {@code "GUEST"}</li>
     * </ul>
     *
     * <p>本メソッドは両 Repository を<b>読むのみ・書かない</b>（F00.5 §13 境界原則）。</p>
     *
     * @param userId    操作ユーザー
     * @param scopeId   スコープ ID（チーム ID または組織 ID）
     * @param scopeType スコープ種別（"TEAM" または "ORGANIZATION"）
     * @return 有効ロール名。該当が無ければ {@code null}
     */
    public String resolveEffectiveRoleName(Long userId, Long scopeId, String scopeType) {
        return resolveEffectiveRole(userId, scopeId, scopeType)
                .map(EffectiveRole::name)
                .orElse(null);
    }

    /**
     * 有効ロール（名前＋priority）を解決する内部ヘルパー。
     *
     * <p>user_roles 由来の権限ロールと memberships.role_kind 由来の所属ロールを集め、
     * priority が最小（最強）のものを返す。{@link #resolveEffectiveRoleName} および
     * {@link #hasRoleOrAbove} が共有する。priority を直接保持して返すため、
     * 呼び出し側で追加の {@code roleRepository.findByName} を発行する必要がない
     * （= 既存テストのスタブ前提を壊さない）。</p>
     */
    private Optional<EffectiveRole> resolveEffectiveRole(Long userId, Long scopeId, String scopeType) {
        // PLATFORM（運営）スコープは誰にとっても無権限。運営権限はロール階層に載せず、
        // checkSystemAdmin で判定する（戦役 Z-A PR3: SYSTEM_ADMIN の最強ロール昇格を撤去）。
        // 実テナントが無く ScopeType enum にも値が無いため、そのまま下へ流すと
        // ScopeType.valueOf("PLATFORM") が IllegalArgumentException を投げて 500 になる。
        // 認可の失敗は 403 でなければならないため、空（＝無権限）を返して打ち切る。F08.12 §2.1。
        if (PLATFORM_SCOPE_TYPE.equals(scopeType)) {
            return Optional.empty();
        }

        // 非アクティブ利用者だけをここで遮断する。user_roles は移行期間にも既存の認可情報源であり、
        // membership 行が未作成というだけで既存 ADMIN/DEPUTY_ADMIN を無権限化してはならない。
        if (!userRoleRepository.isActiveUser(userId)) {
            return Optional.empty();
        }

        EffectiveRole best = null;

        // 1) 権限ロール（user_roles 由来: ADMIN / DEPUTY_ADMIN / GUEST 等）
        Optional<RoleEntity> userRole = findUserRole(userId, scopeId, scopeType)
                .flatMap(ur -> roleRepository.findById(ur.getRoleId()));
        if (userRole.isPresent()) {
            best = new EffectiveRole(userRole.get().getName(), userRole.get().getPriority());
        }

        // 2) 所属ロール（memberships.role_kind 由来: MEMBER / SUPPORTER）
        ScopeType scope = ScopeType.valueOf(scopeType);
        List<RoleKind> activeRoleKinds = membershipRepository.findActiveRoleKinds(userId, scope, scopeId);
        for (RoleKind roleKind : activeRoleKinds) {
            if (roleKind == null) {
                continue;
            }
            String candidateName = roleKind.name(); // "MEMBER" / "SUPPORTER"（roles.name と一致）
            int candidatePriority = roleRepository.findByName(candidateName)
                    .map(RoleEntity::getPriority)
                    .orElse(Integer.MAX_VALUE);
            if (best == null || candidatePriority < best.priority()) {
                best = new EffectiveRole(candidateName, candidatePriority);
            }
        }

        return Optional.ofNullable(best);
    }

    /** 有効ロールの名前と priority を束ねる内部値オブジェクト。 */
    private record EffectiveRole(String name, int priority) {
    }

    /**
     * 「単一スコープ × 複数ユーザー」向けの有効ロール名一括解決（F03.16 §4.5.0 段1）。
     *
     * <p>{@link #resolveEffectiveRoleName} と<b>完全に同一の規則</b>
     * （権限ロール（{@code user_roles}）と所属ロール（{@code memberships.role_kind}）の
     * 両系統を集め、{@link RolePriority} が最強
     * （priority 最小）のロール名を採る）で、候補者数に依らず<b>SQL 2 本</b>で解決する。
     * {@link #resolveEffectiveRoleName} を候補者ごとに呼ぶと候補者数に比例して SQL が増える
     * ため、一括版が必要な呼び出し元（{@code schedule} ドメインのメンション可視性フィルタ等）
     * 向けに本メソッドを設ける。</p>
     *
     * <p>本メソッドは共通の認可契約を通じて公開し、{@code role}/{@code membership}
     * ドメインの Repository・射影型を呼び出し側へ一切漏らさない
     * （ArchUnit D-1/D-5 準拠の公開窓口。{@code schedule} ドメインの
     * {@code ScheduleCommentViewerFilter} が本メソッド経由でロール解決する）。</p>
     *
     * @param userIds   候補ユーザー ID 集合
     * @param scopeId   スコープ ID（チーム ID または組織 ID）
     * @param scopeType スコープ種別（"TEAM" または "ORGANIZATION"）
     * @return Map(userId → 有効ロール名)。両系統いずれにも該当が無いユーザーは含まれない。
     *         種別が {@code TEAM} / {@code ORGANIZATION} の完全一致でなければ空
     */
    public Map<Long, String> resolveEffectiveRoleNames(
            java.util.Collection<Long> userIds, Long scopeId, String scopeType) {
        Map<Long, String> roleByUser = new LinkedHashMap<>();
        if (userIds == null || userIds.isEmpty() || scopeId == null || scopeType == null) {
            return roleByUser;
        }
        boolean team = "TEAM".equals(scopeType);
        if (!team && !"ORGANIZATION".equals(scopeType)) {
            return roleByUser;
        }

        // SQL 1: 権限ロール（ADMIN / DEPUTY_ADMIN / GUEST 等）。
        List<RoleScopeRoleQuery.ScopeUserRole> permissionRoles = team
                ? roleScopeRoleQuery.findScopeRolesByTeamIdAndUserIdIn(scopeId, userIds)
                : roleScopeRoleQuery.findScopeRolesByOrganizationIdAndUserIdIn(scopeId, userIds);
        for (RoleScopeRoleQuery.ScopeUserRole row : permissionRoles) {
            mergeStrongestRole(roleByUser, row.userId(), row.roleName());
        }

        // SQL 2: 所属ロール（MEMBER / SUPPORTER）。
        ScopeType scope = team ? ScopeType.TEAM : ScopeType.ORGANIZATION;
        List<MembershipRepository.MembershipUserRoleKindProjection> membershipRoles =
                membershipRepository.findActiveRoleKindsByScopeAndUsers(scope, scopeId, userIds);
        for (MembershipRepository.MembershipUserRoleKindProjection row : membershipRoles) {
            if (row.getRoleKind() != null) {
                mergeStrongestRole(roleByUser, row.getUserId(), row.getRoleKind().name());
            }
        }
        return roleByUser;
    }

    /**
     * F03.16 是正3【P2】: {@link #resolveEffectiveRoleNames} の ORGANIZATION 版に、配下チーム経由の
     * 所属ロールを合成した版。
     *
     * <p>{@link #resolveEffectiveRoleNames} は {@code memberships.scope_type = 'ORGANIZATION' AND
     * scope_id = :organizationId} の<b>直接所属のみ</b>を見るため、配下チームのみに所属するメンバーは
     * ロールが解決できず {@code null} になる（{@code MinViewRoleThreshold.satisfies} が既定閾値
     * {@code MEMBER_PLUS} で一律 fail-closed になる欠陥）。本メソッドは既存の2 SQLに加えて
     * {@link UserRoleRepository#findMembershipRoleKindsForOrganizationDescendants} を追加で1回呼び、
     * 配下チーム所属のロール（MEMBER/SUPPORTER）を合成する。候補者数に依らず定数（SQL 3本）のまま。</p>
     *
     * @param userIds        候補ユーザー ID 集合
     * @param organizationId 組織 ID（母集団の根）
     * @return ユーザー ID → 実効ロール名（直接所属 ∪ 配下チーム所属の最強ロール）
     */
    public Map<Long, String> resolveEffectiveRoleNamesIncludingOrgDescendants(
            java.util.Collection<Long> userIds, Long organizationId) {
        Map<Long, String> roleByUser = resolveEffectiveRoleNames(userIds, organizationId, "ORGANIZATION");
        if (userIds == null || userIds.isEmpty() || organizationId == null) {
            return roleByUser;
        }
        List<UserRoleRepository.OrgDescendantMembershipRoleRow> descendantRoles =
                userRoleRepository.findMembershipRoleKindsForOrganizationDescendants(
                        organizationId, userIds, ORG_DESCENDANT_MAX_DEPTH);
        for (UserRoleRepository.OrgDescendantMembershipRoleRow row : descendantRoles) {
            if (row.getRoleKind() != null) {
                mergeStrongestRole(roleByUser, row.getUserId(), row.getRoleKind());
            }
        }
        return roleByUser;
    }

    /** priority が最小（＝最強）のロール名を採用する（{@link #resolveEffectiveRoleNames} 専用）。 */
    private void mergeStrongestRole(Map<Long, String> roleByUser, Long userId, String roleName) {
        if (userId == null || roleName == null) {
            return;
        }
        String current = roleByUser.get(userId);
        if (current == null
                || RolePriority.priority(roleName)
                        < RolePriority.priority(current)) {
            roleByUser.put(userId, roleName);
        }
    }

    /**
     * ユーザーが指定スコープの SUPPORTER かどうかを返す。
     *
     * <p>F00.5 Phase 5: memberships.role_kind = SUPPORTER で判定する（旧 user_roles 参照から切替）。
     * Phase 4 で user_roles から SUPPORTER 行が削除されているため、旧経路では常に false を返す問題があった。</p>
     *
     * @param userId    操作ユーザー
     * @param scopeId   スコープ ID（チーム ID または組織 ID）
     * @param scopeType スコープ種別（"TEAM" または "ORGANIZATION"）
     * @return SUPPORTER の場合 true
     */
    public boolean isSupporter(Long userId, Long scopeId, String scopeType) {
        ScopeType scope = ScopeType.valueOf(scopeType);
        return membershipRepository.existsActiveByUserAndScopeAndRoleKind(userId, scope, scopeId, RoleKind.SUPPORTER);
    }

    /**
     * ユーザーが当該スコープのADMINまたはDEPUTY_ADMINかどうかを返す。
     *
     * <p>CMP-260920-1043: {@link #getRoleName}（{@link #resolveEffectiveRoleName}）はスコープ付きの
     * 割当と所属ロールだけを解決し、プラットフォームロールの SYSTEM_ADMIN は返さない（戦役 Z-A PR3 で最強ロール昇格を撤去）。
     * 以前は SYSTEM_ADMINを最優先で返していたため、スコープ認可へ流用するとSYSTEM_ADMINと当該スコープの
     * ADMINを兼任する利用者まで403になるため、ここではスコープ付き{@code user_roles}だけを判定する。
     * SYSTEM_ADMIN単独をテナント管理者として扱わない既存契約は維持する。</p>
     */
    public boolean isAdminOrAbove(Long userId, Long scopeId, String scopeType) {
        if (!userRoleRepository.isActiveUser(userId)) {
            return false;
        }
        return findUserRole(userId, scopeId, scopeType)
                .flatMap(userRole -> roleRepository.findById(userRole.getRoleId()))
                .map(role -> ADMIN_ROLES.contains(role.getName()))
                .orElse(false);
    }

    /**
     * ユーザーが指定スコープの ADMIN かどうかを返す。
     *
     * <p>{@link #getRoleName} は SYSTEM_ADMIN を返さない（戦役 Z-A PR3 で撤去。以前は最強ロールとして返していたため、SYSTEM_ADMIN と
     * スコープ ADMIN を併有する利用者を厳密一致で判定すると ADMIN 資格を取りこぼした）。
     * ADMIN 判定ではプラットフォームロールを混ぜず、指定スコープの割当を直接確認する。</p>
     */
    public boolean isAdmin(Long userId, Long scopeId, String scopeType) {
        if (!userRoleRepository.isActiveUser(userId)) {
            return false;
        }
        return findUserRole(userId, scopeId, scopeType)
                .flatMap(userRole -> roleRepository.findById(userRole.getRoleId()))
                .map(RoleEntity::getName)
                .filter("ADMIN"::equals)
                .isPresent();
    }

    /**
     * ユーザーが指定ロール以上（priority値がロール以下）かどうかを返す。
     * ロール優先度（{@code roles} テーブル）: SYSTEM_ADMIN(1) &gt; ADMIN(2) &gt; DEPUTY_ADMIN(3)
     * &gt; MEMBER(4) &gt; SUPPORTER(5) &gt; GUEST(6)。
     *
     * <p>F00.5 §8.3 根治: 有効ロールを {@link #resolveEffectiveRoleName} で解決するよう書き換えた。
     * これにより、user_roles から削除済みの MEMBER / SUPPORTER（memberships 専属）でも
     * {@code hasRoleOrAbove("MEMBER")} / {@code hasRoleOrAbove("SUPPORTER")} が正しく判定される。
     * ADMIN / DEPUTY_ADMIN の挙動は不変（priority 最強の user_roles ロールが採用されるため）。</p>
     */
    public boolean hasRoleOrAbove(Long userId, Long scopeId, String scopeType, String requiredRoleName) {
        return resolveEffectiveRole(userId, scopeId, scopeType)
                .map(effective -> {
                    RoleEntity requiredRole = roleRepository.findByName(requiredRoleName).orElse(null);
                    return requiredRole != null && effective.priority() <= requiredRole.getPriority();
                })
                .orElse(false);
    }

    /**
     * ADMIN/DEPUTY_ADMINであることを要求する。違反時は403。
     */
    public void checkAdminOrAbove(Long userId, Long scopeId, String scopeType) {
        if (!isAdminOrAbove(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /** F09.14 の wallet/委任 mutation 用。scope ADMIN 本人だけを許可し、SYSTEM_ADMIN は監査 read-only とする。 */
    public void checkScopeAdminOnly(Long userId, Long scopeId, String scopeType) {
        if (!canActAsScopeAdminOnly(userId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * {@link #checkScopeAdminOnly} が通る条件（スコープ ADMIN 本人で、かつ SYSTEM_ADMIN でない）を真偽で返す。
     * ADMIN 専用権限（MANAGE_ORG_AFFILIATION 等）を権限グループへ含めて付与・剥奪できるかを、
     * {@code /me/permissions} の {@code canGrantAdminOnlyPermissions} として FE へ返すために使う。
     * 判定の正本はここ 1 箇所で、{@link #checkScopeAdminOnly} もこれを使う（BE の拒否と FE の表示が食い違わない）。
     */
    public boolean canActAsScopeAdminOnly(Long userId, Long scopeId, String scopeType) {
        return !isSystemAdmin(userId) && isAdmin(userId, scopeId, scopeType);
    }

    /**
     * ADMIN 以上 or 指定 Permission を持つ DEPUTY_ADMIN かを判定する（F18 Phase 4 第二陣 2B）。
     *
     * <p>挙動:</p>
     * <ul>
     *   <li>ADMIN は無条件で許可</li>
     *   <li>DEPUTY_ADMIN は次のいずれかを満たす場合のみ許可:
     *     <ul>
     *       <li>{@code role_permissions} に {@code is_default=1} で permission が登録されている</li>
     *       <li>{@code permission_groups} 経由で permission が個別付与されている</li>
     *     </ul>
     *   </li>
     *   <li>それ以外（MEMBER / SUPPORTER / 非メンバー / 天井登録のみの DEPUTY_ADMIN）は 403 COMMON_002</li>
     * </ul>
     *
     * <p>本メソッドは {@code ORGANIZATION} スコープ専用。{@code TEAM} スコープでの使用は現状未対応のため、
     * 渡された場合は {@link IllegalArgumentException} を投げる。</p>
     *
     * @param userId         操作者ユーザー ID
     * @param scopeId        組織 ID
     * @param scopeType      "ORGANIZATION" 固定
     * @param permissionName 必要な Permission 名（例: {@code "POINT_CARD_STAMP_ISSUE"}）
     * @throws BusinessException        権限なしの場合（COMMON_002）
     * @throws IllegalArgumentException scopeType が ORGANIZATION 以外の場合
     */
    public void checkAdminOrHasPermission(Long userId, Long scopeId, String scopeType, String permissionName) {
        if (!"ORGANIZATION".equals(scopeType)) {
            throw new IllegalArgumentException(
                    "checkAdminOrHasPermission は ORGANIZATION スコープ専用です: " + scopeType);
        }
        // 判断基準は hasAdminOrPermissionInScope に一本化（ADMIN 無条件許可 / DEPUTY_ADMIN は Permission 保有時のみ）。
        if (hasAdminOrPermissionInScope(userId, scopeId, scopeType, permissionName)) {
            return;
        }
        // 3. それ以外は拒否
        throw new BusinessException(CommonErrorCode.COMMON_002);
    }

    /**
     * ADMIN、または指定 Permission を持つ DEPUTY_ADMIN かを判定する（TEAM / ORGANIZATION 両対応・CMP-041）。
     *
     * <p>{@link #checkAdminOrHasPermission} は {@code ORGANIZATION} 以外を
     * {@link IllegalArgumentException} で撥ねるため、TEAM・ORGANIZATION の両方に立つ機能
     * （アンケート等、設計書の「ADMIN+」）では使えない。本メソッドは同じ意味論のまま
     * scopeType でリポジトリのクエリを振り分ける。既存メソッドは一切変更していない。</p>
     *
     * <p>挙動:</p>
     * <ul>
     *   <li>ADMIN は無条件で許可（{@link #isAdmin}）</li>
     *   <li>DEPUTY_ADMIN は次のいずれかを満たす場合のみ許可:
     *     <ul>
     *       <li>{@code role_permissions} に {@code is_default=1} で permission が登録されている</li>
     *       <li>{@code permission_groups} 経由で permission が個別付与されている</li>
     *     </ul>
     *   </li>
     *   <li>それ以外（MEMBER / SUPPORTER / 非メンバー / 天井登録のみの DEPUTY_ADMIN）は false</li>
     * </ul>
     *
     * <p><b>SYSTEM_ADMIN の扱い</b>: 既存の {@link #isAdminOrAbove} は
     * {@code ADMIN_ROLES = Set.of("ADMIN", "DEPUTY_ADMIN")}（:52）との照合であり SYSTEM_ADMIN を
     * 含まない。本メソッドも同様に SYSTEM_ADMIN を特別扱いしない（必要な経路は
     * {@link #isSystemAdmin} / {@link #checkSystemAdmin} を別途併用する既存作法に従う）。</p>
     *
     * @param userId         操作者ユーザー ID
     * @param scopeId        チーム ID または組織 ID
     * @param scopeType      {@code "TEAM"} または {@code "ORGANIZATION"}
     * @param permissionName 必要な Permission 名（例: {@code "MANAGE_SURVEYS"}）
     * @return 許可なら true
     * @throws IllegalArgumentException scopeType が TEAM / ORGANIZATION 以外の場合
     */
    public boolean hasAdminOrPermissionInScope(
            Long userId, Long scopeId, String scopeType, String permissionName) {
        boolean team = "TEAM".equals(scopeType);
        if (!team && !"ORGANIZATION".equals(scopeType)) {
            throw new IllegalArgumentException(
                    "hasAdminOrPermissionInScope は TEAM / ORGANIZATION のみ対応します: " + scopeType);
        }
        // 1. ADMIN なら無条件許可
        if (isAdmin(userId, scopeId, scopeType)) {
            return true;
        }
        // 2. DEPUTY_ADMIN かつ Permission 保有なら許可
        return team
                ? userRoleRepository.existsDeputyAdminWithPermissionInTeam(userId, scopeId, permissionName)
                : userRoleRepository.existsDeputyAdminWithPermissionInOrganization(userId, scopeId, permissionName);
    }

    @Override
    public boolean hasAdminOrDelegatedPermissionInScope(
            Long userId, Long scopeId, String scopeType, String permissionName) {
        boolean team = "TEAM".equals(scopeType);
        if (!team && !"ORGANIZATION".equals(scopeType)) {
            throw new IllegalArgumentException(
                    "hasAdminOrDelegatedPermissionInScope は TEAM / ORGANIZATION のみ対応します: " + scopeType);
        }
        if (isAdmin(userId, scopeId, scopeType)) {
            return true;
        }
        return (team
                ? userRoleRepository.countDeputyAdminWithDelegatedPermissionInTeam(userId, scopeId, permissionName)
                : userRoleRepository.countDeputyAdminWithDelegatedPermissionInOrganization(
                        userId, scopeId, permissionName)) > 0;
    }

    @Override
    public void checkAdminOrHasDelegatedPermissionInScope(
            Long userId, Long scopeId, String scopeType, String permissionName) {
        if (!hasAdminOrDelegatedPermissionInScope(userId, scopeId, scopeType, permissionName)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 当該スコープに、{@code excludedUserId} 以外の「ADMIN、または指定 Permission を持つ DEPUTY_ADMIN」が
     * 1 人以上いるかを判定する（来場者予約の自己承認の制限。2026-12-09 マスター裁定・CMP-261209-0947）。
     *
     * <p>判定の意味論は {@link #hasAdminOrPermissionInScope} の DEPUTY_ADMIN 経路（{@code rp.is_default = 1}・
     * 権限グループはそのスコープのもので論理削除されていないもの）に揃え、加えて次の者を数えない:
     * 退会（{@code users.deleted_at}）・非 ACTIVE の利用者、そのスコープを脱退（{@code memberships.left_at}）した者、
     * SYSTEM_ADMIN（{@code user_roles} にスコープ列が無いため構造的に入らない）、他スコープ・親子スコープの権限者。</p>
     *
     * @throws IllegalArgumentException scopeType が TEAM / ORGANIZATION 以外の場合
     */
    @Override
    public boolean hasOtherAdminOrPermissionHolderInScope(
            Long excludedUserId, Long scopeId, String scopeType, String permissionName) {
        if ("TEAM".equals(scopeType)) {
            return userRoleRepository.countOtherAdminOrPermissionHoldersInTeam(
                    excludedUserId, scopeId, permissionName) > 0;
        }
        if ("ORGANIZATION".equals(scopeType)) {
            return userRoleRepository.countOtherAdminOrPermissionHoldersInOrganization(
                    excludedUserId, scopeId, permissionName) > 0;
        }
        throw new IllegalArgumentException(
                "hasOtherAdminOrPermissionHolderInScope は TEAM / ORGANIZATION のみ対応します: " + scopeType);
    }

    /**
     * {@link #hasAdminOrPermissionInScope} の例外版。違反時は 403（COMMON_002）。
     *
     * @throws BusinessException        権限なしの場合（COMMON_002）
     * @throws IllegalArgumentException scopeType が TEAM / ORGANIZATION 以外の場合
     */
    public void checkAdminOrHasPermissionInScope(
            Long userId, Long scopeId, String scopeType, String permissionName) {
        if (!hasAdminOrPermissionInScope(userId, scopeId, scopeType, permissionName)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * {@inheritDoc}
     *
     * <p>{@link #hasAdminOrPermissionInScope}（{@link #isAdmin} → DEPUTY_ADMIN の権限）と {@link #isAdminOrAbove} が読む
     * 「有効な利用者か」「スコープのロール」を 1 本の照会で読み、DEPUTY_ADMIN のときだけ権限の照会
     * （{@code existsDeputyAdminWithPermissionIn*}。hasAdminOrPermissionInScope と同じ）を足す。user_roles はスコープごとに
     * 1 行（{@code uq_user_roles_user_scope}）なので、ロールが DEPUTY_ADMIN でなければ権限の照会は必ず偽で、省いても判定は同じ。
     * 無効な利用者（退会・非 ACTIVE）は {@link #isAdmin}・{@link #isAdminOrAbove}・権限の照会のいずれも偽なので {@code NONE}。</p>
     */
    @Override
    public ScopeManagerRole resolveScopeManagerRole(
            Long userId, Long scopeId, String scopeType, String permissionName) {
        boolean team = "TEAM".equals(scopeType);
        if (!team && !"ORGANIZATION".equals(scopeType)) {
            throw new IllegalArgumentException(
                    "resolveScopeManagerRole は TEAM / ORGANIZATION のみ対応します: " + scopeType);
        }
        Optional<String> roleName = team
                ? userRoleRepository.findActiveUserRoleNameInTeam(userId, scopeId)
                : userRoleRepository.findActiveUserRoleNameInOrganization(userId, scopeId);
        if (roleName.isEmpty()) {
            return ScopeManagerRole.NONE;
        }
        return switch (roleName.get()) {
            case "ADMIN" -> ScopeManagerRole.ADMIN;
            case "DEPUTY_ADMIN" -> (team
                    ? userRoleRepository.existsDeputyAdminWithPermissionInTeam(userId, scopeId, permissionName)
                    : userRoleRepository.existsDeputyAdminWithPermissionInOrganization(userId, scopeId, permissionName))
                    ? ScopeManagerRole.PERMITTED_DEPUTY : ScopeManagerRole.UNPERMITTED_DEPUTY;
            default -> ScopeManagerRole.NONE;
        };
    }

    /** {@inheritDoc} */
    @Override
    public Set<String> findActiveMembershipRoleKinds(Long userId, Long scopeId, String scopeType) {
        if (userId == null || scopeId == null) {
            return Set.of();
        }
        ScopeType scope = ScopeType.valueOf(scopeType);
        return userRoleRepository.findActiveMembershipRoleKinds(userId, scope.name(), scopeId).stream()
                .filter(java.util.Objects::nonNull)
                .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    // ========================================
    // SYSTEM_ADMIN 判定
    // ========================================

    /**
     * ユーザーが SYSTEM_ADMIN かどうかを返す。
     */
    public boolean isSystemAdmin(Long userId) {
        return userRoleRepository.existsSystemAdminByUserId(userId) > 0;
    }

    @Override
    @Transactional(readOnly = true)
    public List<Long> listTeamAdminAndPermittedDeputyIds(Long teamId, String permissionName) {
        if (teamId == null) {
            return List.of();
        }
        return roleService.getAdminAndPermittedDeputyUserIdsByTeamId(teamId, permissionName);
    }

    @Override
    public boolean isActiveUser(Long userId) {
        return userRoleRepository.isActiveUser(userId);
    }

    /**
     * SYSTEM_ADMIN であることを要求する。違反時は403。
     */
    public void checkSystemAdmin(Long userId) {
        if (!isSystemAdmin(userId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * スコープ種別に応じて ADMIN 以上を要求する。PLATFORM（運営）スコープの場合は
     * SYSTEM_ADMIN を要求する（F08.12 §2.1）。
     *
     * <p>運営領収書の管理 API は {@code /api/v1/system-admin/**} 配下に置かれるため、
     * 通常はフィルタチェーン（{@code SecurityConfig} のパス認可）で先に 403 になる。
     * 本メソッドは<b>Service 層が別経路（バッチ・イベントリスナー）から呼ばれた場合の
     * 二重防御</b>であり、フィルタが無い経路でも 500 ではなく 403 に落ちることを保証する。</p>
     *
     * @param userId    操作ユーザー
     * @param scopeId   スコープ ID（PLATFORM は 0）
     * @param scopeType スコープ種別（{@code "PLATFORM"} / {@code "TEAM"} / {@code "ORGANIZATION"}）
     */
    public void checkAdminOrAboveIncludingPlatform(Long userId, Long scopeId, String scopeType) {
        if (PLATFORM_SCOPE_TYPE.equals(scopeType)) {
            checkSystemAdmin(userId);
            return;
        }
        checkAdminOrAbove(userId, scopeId, scopeType);
    }

    /**
     * 対象ユーザーがプラットフォームレベルの唯一の SYSTEM_ADMIN である場合、退会をブロックする。
     *
     * <p>本メソッドは auth ドメインの {@code UserService} がクロスドメイン参照なしに
     * ロール判定を行えるよう、共通の認可契約から公開する。
     * {@code UserRoleRepository} はrole内部に留め、gdpr固有のエラーはSPIから取得する。
     * 既存の呼び出し側TXからの越境は本移設では維持し、L4で扱う。</p>
     *
     * @param userId 退会対象ユーザーID
     * @throws BusinessException {@code GDPR_006}: 唯一の SYSTEM_ADMIN は退会不可
     */
    public void checkNotLastSystemAdmin(Long userId) {
        long systemAdminCount = userRoleRepository.countSystemAdmins();
        if (systemAdminCount <= 1 && userRoleRepository.isSystemAdmin(userId) > 0) {
            throw new BusinessException(lastAdminWithdrawalErrorProvider.lastAdminWithdrawalError());
        }
    }

    // ========================================
    // 権限チェック
    // ========================================

    /**
     * ユーザーが特定の権限を持っていることを要求する。違反時は403。
     */
    public void checkPermission(Long userId, Long scopeId, String scopeType, String permissionName) {
        if (!hasPermission(userId, scopeId, scopeType, permissionName)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * ユーザーが指定スコープで特定の権限を持っているかどうかを返す（boolean 版）。
     *
     * <p>{@link #checkPermission} の例外を投げない版。{@code @PreAuthorize} の SpEL から
     * 参照する {@code AccessGuard} 等、boolean を必要とする呼出元のために提供する。
     * 判定本体は {@code roleService.hasPermission} に委譲する（ロジックの二重化を避ける）。</p>
     *
     * @param userId         操作ユーザー
     * @param scopeId        スコープ ID
     * @param scopeType      スコープ種別（"TEAM" / "ORGANIZATION"）
     * @param permissionName 必要な Permission 名
     * @return 権限を保有していれば true
     */
    public boolean hasPermission(Long userId, Long scopeId, String scopeType, String permissionName) {
        return roleService.hasPermission(userId, scopeId, scopeType, permissionName);
    }

    // ========================================
    // 複合チェック（本人 or ADMIN）
    // ========================================

    /**
     * 本人またはADMIN/DEPUTY_ADMINであることを検証する。
     * コメント削除など「本人 or 管理者のみ」のパターンで使用。
     */
    public void checkOwnerOrAdmin(Long currentUserId, Long resourceOwnerId,
                                   Long scopeId, String scopeType) {
        if (currentUserId.equals(resourceOwnerId)) {
            return; // 本人はOK
        }
        if (!isAdminOrAbove(currentUserId, scopeId, scopeType)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    // ========================================
    // ケアリンク検証
    // ========================================

    /**
     * 見守り者（保護者）がケア対象者への ACTIVE なケアリンクを持つか確認する。
     * リンクが存在しない場合は 403 をスローする。
     *
     * @param watcherUserId       見守り者（保護者）のユーザーID
     * @param careRecipientUserId ケア対象者（生徒）のユーザーID
     */
    public void checkCareLink(Long watcherUserId, Long careRecipientUserId) {
        if (!hasActiveCareLink(watcherUserId, careRecipientUserId)) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }
    }

    /**
     * 見守り者（保護者）がケア対象者への ACTIVE なケアリンクを持つかを返す（例外を投げない問い合わせ版）。
     *
     * <p>{@link #checkCareLink} は未連携で {@link BusinessException} を投げるため、参加中のトランザクションを
     * rollback-only にする。「保護者でなければ別の資格で判定を続ける」呼び出し側は、例外を捕まえずに
     * 本メソッドで判定すること。</p>
     */
    public boolean hasActiveCareLink(Long watcherUserId, Long careRecipientUserId) {
        if (watcherUserId == null || careRecipientUserId == null) {
            return false;
        }
        return careLinkQuery.hasActiveCareLink(watcherUserId, careRecipientUserId);
    }

    /**
     * 指定スコープ種別でユーザーが現在 ACTIVE 所属している scopeId → joinedAt のマップを返す。
     * 所属一覧 API（MeController）が membership 由来の所属を列挙するための Service 窓口。
     * 他ドメインから membership.entity を直接参照させないための境界（D-1 クロスドメイン entity 依存の遮断）。
     */
    public Map<Long, LocalDateTime> findActiveMembershipJoinedAtByScope(Long userId, String scopeType) {
        ScopeType scope = ScopeType.valueOf(scopeType);
        return membershipScopeQueryService.findCurrentMembershipJoinedAtByScope(userId, scope);
    }

    /** 指定スコープの ACTIVE な distinct ユーザー数を返す（membership 基準）。 */
    public int countActiveDistinctMembers(String scopeType, Long scopeId) {
        return (int) membershipRepository.countActiveDistinctUsersByScope(ScopeType.valueOf(scopeType), scopeId);
    }

    /** 複数スコープの ACTIVE distinct メンバー数を一括取得する。 */
    public Map<Long, Integer> countActiveDistinctMembersByScopes(
            String scopeType, java.util.Collection<Long> scopeIds) {
        Map<Long, Integer> result = new LinkedHashMap<>();
        if (scopeIds == null || scopeIds.isEmpty()) {
            return result;
        }
        for (MembershipRepository.ScopeMemberCountProjection row
                : membershipRepository.countActiveDistinctUsersByScopes(
                        ScopeType.valueOf(scopeType), scopeIds)) {
            result.put(row.getScopeId(), Math.toIntExact(row.getMemberCount()));
        }
        return result;
    }

    /**
     * ユーザーが所属する指定スコープ種別の scopeId 群を「{@code user_roles} ∪ {@code memberships}」の
     * 和集合で列挙する（{@link com.mannschaft.app.role.controller.MeController} の所属列挙ロジックを
     * 共通窓口として集約したもの）。
     *
     * <p>F00.5 で MEMBER / SUPPORTER 所属が {@code user_roles} から {@code memberships} へ移管されたため、
     * 所属の列挙は両系統の和集合を取る必要がある（{@code memberships} 専属の所属が欠落する退行を防ぐ）。
     * 本メソッドは所属一覧 API（MeController）と同じ 2 系統を 1 箇所で UNION し、ストレージ使用量参照
     * （{@code GET /api/v1/me/storage/usage}）など「本人の所属スコープを列挙する」用途で再利用する。</p>
     *
     * <p>列挙順は安定させる（{@code user_roles} 由来を先、{@code memberships} 由来を後に追加した
     * {@link LinkedHashSet} の順）。本メソッドは両 Repository を<b>読むのみ・書かない</b>。</p>
     *
     * @param userId    操作ユーザー
     * @param scopeType スコープ種別（{@code "TEAM"} または {@code "ORGANIZATION"}）
     * @return 所属する scopeId の集合（重複なし・挿入順保持）。所属が無ければ空集合
     * @throws IllegalArgumentException scopeType が TEAM / ORGANIZATION 以外の場合
     */
    public Set<Long> findAffiliatedScopeIds(Long userId, String scopeType) {
        Set<Long> scopeIds = new java.util.LinkedHashSet<>();
        if ("TEAM".equals(scopeType)) {
            for (UserRoleEntity ur : userRoleRepository.findByUserIdAndTeamIdIsNotNull(userId)) {
                scopeIds.add(ur.getTeamId());
            }
        } else if ("ORGANIZATION".equals(scopeType)) {
            for (UserRoleEntity ur : userRoleRepository.findByUserIdAndOrganizationIdIsNotNull(userId)) {
                scopeIds.add(ur.getOrganizationId());
            }
        } else {
            throw new IllegalArgumentException(
                    "findAffiliatedScopeIds は TEAM / ORGANIZATION スコープ専用です: " + scopeType);
        }
        // memberships 由来の所属を和集合に追加する（既存の Service 窓口を再利用）。
        scopeIds.addAll(findActiveMembershipJoinedAtByScope(userId, scopeType).keySet());
        return scopeIds;
    }

    /**
     * ユーザーが ADMIN または DEPUTY_ADMIN として管理している指定スコープ種別の scopeId 群を列挙する
     * （ダッシュボード司令塔第二弾: 承認待ち横断集約の認可フィルタ）。
     *
     * <p>ADMIN/DEPUTY_ADMIN は {@code user_roles} テーブル由来のみで、{@code memberships.role_kind} は
     * MEMBER/SUPPORTER のみを保持する（§8.3 系統分離）。そのため本メソッドは {@code user_roles} を
     * スコープ種別ごとに 1 回だけクエリし（{@link #findAffiliatedScopeIds} と同じ
     * {@code findByUserIdAndTeamIdIsNotNull}/{@code findByUserIdAndOrganizationIdIsNotNull} を再利用）、
     * ADMIN/DEPUTY_ADMIN の roleId（呼び出し 1 回・スコープ数に依存しない定数回）でメモリ上フィルタする。
     * スコープ数 N に対し DB 往復は定数回で済み、N+1 を発生させない（司令塔第二弾 AC-B1-5）。</p>
     *
     * <p>本メソッドが返す scopeId は「ユーザーが当該スコープの ADMIN/DEPUTY_ADMIN である」ことのみを
     * 保証する一次フィルタである。個別ドメインの参照時は各 Facade/Service が
     * {@link #checkAdminOrAbove} 等で再検証する二重防御構成を前提とする。</p>
     *
     * @param userId    操作ユーザー
     * @param scopeType スコープ種別（{@code "TEAM"} または {@code "ORGANIZATION"}）
     * @return ADMIN/DEPUTY_ADMIN として所属する scopeId の集合（重複なし）。該当なしなら空集合
     * @throws IllegalArgumentException scopeType が TEAM / ORGANIZATION 以外の場合
     */
    public Set<Long> findAdminOrAboveScopeIds(Long userId, String scopeType) {
        Set<Long> adminRoleIds = new java.util.HashSet<>();
        roleRepository.findByName("ADMIN").ifPresent(r -> adminRoleIds.add(r.getId()));
        roleRepository.findByName("DEPUTY_ADMIN").ifPresent(r -> adminRoleIds.add(r.getId()));
        if (adminRoleIds.isEmpty()) {
            // roles マスタに ADMIN/DEPUTY_ADMIN が存在しない異常系（通常到達しない）。
            return Set.of();
        }

        Set<Long> scopeIds = new java.util.LinkedHashSet<>();
        if ("TEAM".equals(scopeType)) {
            for (UserRoleEntity ur : userRoleRepository.findByUserIdAndTeamIdIsNotNull(userId)) {
                if (adminRoleIds.contains(ur.getRoleId())) {
                    scopeIds.add(ur.getTeamId());
                }
            }
        } else if ("ORGANIZATION".equals(scopeType)) {
            for (UserRoleEntity ur : userRoleRepository.findByUserIdAndOrganizationIdIsNotNull(userId)) {
                if (adminRoleIds.contains(ur.getRoleId())) {
                    scopeIds.add(ur.getOrganizationId());
                }
            }
        } else {
            throw new IllegalArgumentException(
                    "findAdminOrAboveScopeIds は TEAM / ORGANIZATION スコープ専用です: " + scopeType);
        }
        return scopeIds;
    }

    // ========================================
    // ヘルパー（private）
    // ========================================

    /**
     * 指定スコープの権限ロールの割当を返す。種別は {@code TEAM} / {@code ORGANIZATION} の完全一致だけを扱い、
     * それ以外の種別と {@code scopeId} が null のときは「役割なし」とする（CMP-261230-0814。
     * {@code docs/security/03_role_authority_model.md} §3.3.4）。
     */
    private Optional<UserRoleEntity> findUserRole(Long userId, Long scopeId, String scopeType) {
        if (scopeId == null) {
            return Optional.empty();
        }
        if ("TEAM".equals(scopeType)) {
            return userRoleRepository.findByUserIdAndTeamId(userId, scopeId);
        }
        if ("ORGANIZATION".equals(scopeType)) {
            return userRoleRepository.findByUserIdAndOrganizationId(userId, scopeId);
        }
        return Optional.empty();
    }
}
