package com.mannschaft.app.common.visibility;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.visibility.service.VisibilityTemplateEvaluator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;

import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * F00 共通可視性判定の Resolver 共通テンプレート（テンプレートメソッドパターン）。
 *
 * <p>設計書: {@code docs/features/F00_content_visibility_resolver.md} §4.6 完全一致。
 * §5.1 / §7.5 / §11.6 / §15 D-13/D-14/D-15/D-16 の規約を Resolver 個別実装に分散させず
 * 本基底クラスで強制する。</p>
 *
 * <p>サブクラスは以下の最小契約のみ実装すればよく、Resolver 本体は約 25〜30 行で完結する：</p>
 * <ul>
 *   <li>{@link #referenceType()}（{@link ContentVisibilityResolver} の必須）</li>
 *   <li>{@link #loadProjections(Collection)} — 機能 Repository から実存 Projection を 1 SQL で取得</li>
 *   <li>{@link #toStandard(Enum)} — 機能側 visibility enum → {@link StandardVisibility} 正規化</li>
 *   <li>{@link #toContentStatus(VisibilityProjection)} — 任意（既定: PUBLISHED）</li>
 *   <li>{@link #evaluateCustom(VisibilityProjection, Long, UserScopeRoleSnapshot)} — 任意（既定: false）</li>
 * </ul>
 *
 * <p><strong>本基底が強制する判定パイプライン</strong>:</p>
 * <ol>
 *   <li>実存確認込み射影取得（SQL 1）</li>
 *   <li>必要スコープ集合の集計（direct / orgWide）</li>
 *   <li>{@link MembershipBatchQueryService} で snapshot 構築（最大 SQL 5）</li>
 *   <li>{@link #visibleByStatus(VisibilityProjection, Long, UserScopeRoleSnapshot)} —
 *       §7.5 status × visibility 合成のうち status 軸ガード（DELETED / ARCHIVED / DRAFT / SCHEDULED）</li>
 *   <li>{@link #visibleByVisibility(VisibilityProjection, Long, UserScopeRoleSnapshot)} —
 *       §11.6 親 ORG 連鎖ガード →
 *       {@link StandardVisibility} 9 値 × {@link UserScopeRoleSnapshot} 評価</li>
 * </ol>
 *
 * <p><strong>SystemAdmin</strong>: 高速パス（§15 D-13）は撤去済み（戦役 Z-A PR4）。運営アカウントは
 * テナントのコンテンツに対し一般利用者と同じ判定を受ける（本文の確認は Z-B の代理閲覧で行う）。</p>
 *
 * <p><strong>監査ログ連携（§11.4 / マスター裁可 C-1）</strong>: {@link #decide(Long, Long)} 経由で
 * センシティブな {@link StandardVisibility}（PRIVATE / CUSTOM_TEMPLATE / ADMINS_ONLY）の
 * deny / allow を {@link ResolverAuditPolicy} 判定の上 {@link AuditLogService} へ非同期記録する。</p>
 *
 * <p><strong>メトリクス（§9.4）</strong>: {@link VisibilityMetrics#recordCustomDispatch} を CUSTOM
 * 経路で必ず呼ぶ。レイテンシ系は呼び出し元 {@link ContentVisibilityChecker} 側で計測される。</p>
 *
 * <p><strong>循環参照防止（§15 D-16）</strong>: 本基底は {@link ContentVisibilityResolver} 型の
 * フィールドを持たない。コンテナ型コンテンツ（コルクボード等）で他 type 判定が必要な Resolver は
 * {@link ContentVisibilityChecker} を inject し、{@link #checker()} 経由で参照する。</p>
 *
 * @param <V> 機能固有 visibility enum 型
 * @param <P> 機能側 Projection 型（{@link VisibilityProjection} を実装）
 */
@Slf4j
public abstract class AbstractContentVisibilityResolver<V extends Enum<V>, P extends VisibilityProjection>
        implements ContentVisibilityResolver<V> {

    /** §10.2 メンバーシップ・ロール情報のバルク照会サービス（必須）。 */
    protected final MembershipBatchQueryService membershipBatchQueryService;

    /** §5.1 CUSTOM_TEMPLATE 評価サービス（必須、未利用 Resolver でも null 不可）。 */
    protected final VisibilityTemplateEvaluator templateEvaluator;

    /** §9.4 メトリクス（必須、CUSTOM 細分種別の集計に利用）。 */
    protected final VisibilityMetrics visibilityMetrics;

    /**
     * §4.6 任意依存。FOLLOWERS_ONLY を扱う Resolver のみ Bean 配線が必要。
     * Spring 側で Bean 不在の場合は {@code null} 注入される。
     *
     * <p>型は IF のまま宣言すること。D-3T（{@code CrossDomainTransactionalTransitiveArchTest}）は認可境界を
     * 完全修飾名 3 件（{@code ScopeContentAccessGate}・{@code ExtendedScopeGate}・本 IF）で登録しており、
     * 呼出側の宣言型が IF であることで本フィールド経由の呼び出しを境界で止める（CMP-261008-1704）。</p>
     */
    protected final FollowBatchService followBatchService;

    /**
     * §11.4 マスター裁可 C-1。センシティブ visibility の allow/deny 監査ログ記録に用いる。
     * テスト構成で Bean 未配線の場合は {@code null}。
     */
    protected final AuditLogService auditLogService;

    /**
     * Resolver 共通テンプレートの依存を全部受け取るコンストラクタ。
     *
     * <p>サブクラスは {@code @RequiredArgsConstructor} と機能 Repository を併用し、
     * 本コンストラクタを {@code super(...)} 呼び出し（Lombok の場合は明示）で連鎖させる。</p>
     *
     * @param membershipBatchQueryService メンバーシップ照会サービス（必須）
     * @param templateEvaluator           CUSTOM_TEMPLATE 評価サービス（必須）
     * @param visibilityMetrics           Micrometer メトリクスヘルパ（必須）
     * @param followBatchService          フォロー判定 SPI（任意、{@code null} 可）
     * @param auditLogService             監査ログサービス（任意、{@code null} 可）
     */
    protected AbstractContentVisibilityResolver(
            MembershipBatchQueryService membershipBatchQueryService,
            VisibilityTemplateEvaluator templateEvaluator,
            VisibilityMetrics visibilityMetrics,
            @Autowired(required = false) FollowBatchService followBatchService,
            @Autowired(required = false) AuditLogService auditLogService) {
        this.membershipBatchQueryService = Objects.requireNonNull(
                membershipBatchQueryService, "membershipBatchQueryService must not be null");
        this.templateEvaluator = Objects.requireNonNull(
                templateEvaluator, "templateEvaluator must not be null");
        this.visibilityMetrics = Objects.requireNonNull(
                visibilityMetrics, "visibilityMetrics must not be null");
        this.followBatchService = followBatchService;
        this.auditLogService = auditLogService;
    }

    // ========================================================================
    // サブクラス契約
    // ========================================================================

    /**
     * 機能側 Repository から、実存する Projection を 1 SQL で取得する。
     *
     * <p>「IDOR 防止 §11.3」の DB lookup ベース原則のため、ここで返ってこない ID は
     * 「不存在 or 論理削除」として扱う（false / NOT_FOUND）。</p>
     *
     * @param ids 取得対象 ID 集合（空でない、{@code null} ではない）
     * @return 実存する Projection の List（空でも null 不可）
     */
    protected abstract List<P> loadProjections(Collection<Long> ids);

    /** 明示viewerが必要な機能だけが拡張する。既存resolverは従来の投影取得を維持する。 */
    protected List<P> loadProjections(Collection<Long> ids, Long viewerUserId) {
        return loadProjections(ids);
    }

    /**
     * 機能側 visibility enum 値を {@link StandardVisibility} に正規化する。
     *
     * <p>各機能の {@code mapping/*VisibilityMapper} を呼び出すラッパとして実装するのが定石。</p>
     *
     * @param visibility 機能側 enum 値（{@code null} 不可、null は呼び出し前にガードされる）
     * @return 対応する {@link StandardVisibility}
     */
    protected abstract StandardVisibility toStandard(V visibility);

    /**
     * 機能側 status enum 値を {@link ContentStatus} に正規化する（任意）。
     *
     * <p>既定実装は {@link ContentStatus#PUBLISHED}（status 軸を持たない機能用）。</p>
     *
     * @param row 判定対象の Projection
     * @return 対応する {@link ContentStatus}
     */
    protected ContentStatus toContentStatus(P row) {
        return ContentStatus.PUBLISHED;
    }

    /**
     * {@link StandardVisibility#CUSTOM} 値の機能個別判定（任意）。
     *
     * <p>既定実装は fail-closed の {@code false}。CUSTOM 経路を持つ機能（Survey / Committee 等）は
     * 必ずオーバーライドして「機能独自セマンティクス」を実装すること。</p>
     *
     * @param row          判定対象の Projection
     * @param viewerUserId 閲覧者 user_id（{@code null} 可、未認証）
     * @param snapshot     メンバーシップスナップショット
     * @return 閲覧可能なら {@code true}
     */
    protected boolean evaluateCustom(P row, Long viewerUserId, UserScopeRoleSnapshot snapshot) {
        return false;
    }

    /**
     * {@link StandardVisibility#CUSTOM} の細分種別文字列（任意）。
     *
     * <p>{@link VisibilityMetrics#recordCustomDispatch} のタグに用いる。
     * 既定は機能側 enum の名前（例: {@code AFTER_RESPONSE}）。
     * 細分種別を持たない機能は {@code "DEFAULT"} を返すなど任意に設計可能。</p>
     *
     * @param row 判定対象の Projection
     * @return CUSTOM 細分種別タグ
     */
    protected String customSubType(P row) {
        Object v = row.visibility();
        return v == null ? "UNKNOWN" : v.toString();
    }

    /**
     * 将来のコンテナ型 Resolver（コルクボード等）が他 type 判定を行う際に
     * {@link ContentVisibilityChecker} を取り出すフック（任意）。
     *
     * <p>§15 D-16 により、Resolver は他 Resolver を直接 inject せず本フックでアクセスする。
     * Phase 1 では使用されない。</p>
     *
     * @return 注入された {@link ContentVisibilityChecker}（既定 {@code null}）
     */
    protected ContentVisibilityChecker checker() {
        return null;
    }

    // ========================================================================
    // テンプレート（finalize して挙動を固定する）
    // ========================================================================

    /**
     * {@inheritDoc}
     *
     * <p>テンプレートメソッド: 内部で {@link #filterAccessible(Collection, Long)} を呼び、
     * 結果に対象 ID が含まれるかで判定する。status / visibility
     * ガードはすべて {@link #filterAccessible} 側で実装される。</p>
     */
    @Override
    public final boolean canView(Long contentId, Long viewerUserId) {
        if (contentId == null) {
            return false;
        }
        return filterAccessible(List.of(contentId), viewerUserId).contains(contentId);
    }

    /**
     * {@inheritDoc}
     *
     * <p>テンプレートメソッド: 設計書 §4.6 のパイプラインを忠実に実装する。
     * 例外は内部で握り潰さず、SQL 例外等はそのまま伝播させる（fail-closed の判定は
     * 各ガードメソッドで明示的に false を返すことで表現する）。</p>
     */
    @Override
    public final Set<Long> filterAccessible(Collection<Long> contentIds, Long viewerUserId) {
        return filterAccessibleInternal(contentIds, viewerUserId, snapshot -> (rows, viewer) -> prepareAdditionalAxisContext(rows, viewer, snapshot), null);
    }

    /**
     * {@link #assertCanViewDelegated} の一括版（CMP-261231-1620。ダッシュボードの告知の元コンテンツを、本文プレビューの委任経路と
     * 同じ判定で一括に評価する）。各コンテンツの所有スコープでの閲覧者の役割を委任役割に差し替えて評価する。差し替えの範囲・
     * status・親組織の非アクティブ判定・親チーム上限は単票の {@link #assertCanViewDelegated} と同じ（所有スコープごとに
     * 差し替えたスナップショットで行を判定する）。SQL は件数に比例しない（射影 1・スナップショット 1 組。委任役割が MEMBER 未満で
     * 本人が MEMBER 以上のチーム所有の行があるときだけ、そのチームの非公開判定を補う）。
     *
     * <p>呼び出しは組織告知の正規経路に限る（ArchUnit {@code AnnouncementDelegatedAccessGuardArchTest} の F02 が名前に
     * {@code Delegated} を含む入口の呼び出し元を縛る）。</p>
     *
     * @param delegatedRole 委任役割（"MEMBER" / "SUPPORTER"）
     */
    public final Set<Long> filterAccessibleDelegated(Collection<Long> contentIds, Long viewerUserId,
                                                     String delegatedRole) {
        return filterAccessibleInternal(contentIds, viewerUserId,
                snapshot -> (rows, viewer) -> prepareAdditionalAxisContext(rows, viewer, snapshot),
                requireDelegatedRole(delegatedRole));
    }

    /** {@link #filterAccessibleDelegated} の、追加軸（課金）の先読み結果を呼び出し側が渡す版。 */
    protected final Set<Long> filterAccessibleDelegatedWithAdditionalAxisLoader(
            Collection<Long> contentIds, Long viewerUserId, String delegatedRole,
            java.util.function.BiFunction<List<P>, Long, Object> additionalAxisLoader) {
        return filterAccessibleInternal(contentIds, viewerUserId, snapshot -> additionalAxisLoader,
                requireDelegatedRole(delegatedRole));
    }

    private static String requireDelegatedRole(String delegatedRole) {
        if (delegatedRole == null || delegatedRole.isBlank()) {
            throw new IllegalArgumentException("delegatedRole must not be blank");
        }
        return delegatedRole;
    }

    /**
     * 追加軸（課金）の先読み結果を呼び出し側が渡す一括判定（プレビューと同じ厳格な課金結果で一覧を判定する用途）。
     * 通常の {@link #filterAccessible} は変えない。
     */
    protected final Set<Long> filterAccessibleWithAdditionalAxisLoader(
            Collection<Long> contentIds, Long viewerUserId,
            java.util.function.BiFunction<List<P>, Long, Object> additionalAxisLoader) {
        return filterAccessibleInternal(contentIds, viewerUserId,
                snapshot -> additionalAxisLoader, null);
    }

    /**
     * @param delegatedRole 委任役割（null なら通常の判定）。非 null のときは行ごとに所有スコープの役割を差し替えたスナップショットで判定する
     */
    private Set<Long> filterAccessibleInternal(Collection<Long> contentIds, Long viewerUserId,
                                               java.util.function.Function<UserScopeRoleSnapshot, java.util.function.BiFunction<List<P>, Long, Object>> additionalAxisLoader,
                                               String delegatedRole) {
        if (contentIds == null || contentIds.isEmpty()) {
            return Set.of();
        }

        // 1) 実存確認込み射影取得（SQL 1）。null Projection は除外（fail-closed）。
        List<P> rows = loadProjections(contentIds, viewerUserId);
        if (rows == null || rows.isEmpty()) {
            return Set.of();
        }

        // 2) 必要スコープを集計（直接所属判定 / ORGANIZATION_WIDE 親解決 / 新段 下向き再帰）。
        Set<ScopeKey> directScopes = collectDirectScopes(rows);
        Set<ScopeKey> orgWideScopes = collectOrgWideScopes(rows);
        Set<ScopeKey> descendantScopes = collectDescendantScopes(rows);

        // 3) snapshot 構築（最大 SQL 5、SystemAdmin なら SQL 1）。
        //    新段スコープが無ければ従来 3 引数版に委譲し SQL・挙動を完全に保存する。
        UserScopeRoleSnapshot ownSnapshot = buildSnapshot(
                viewerUserId, directScopes, orgWideScopes, descendantScopes);

        // 3.5) 追加軸がスナップショット外の情報を要する場合の一括取得（バッチ全体で 1 回）。
        //      これをループ内で行うと件数比例の N+1 になり §9 の SQL 本数上限に反する。
        Object additionalAxisContext = additionalAxisLoader.apply(ownSnapshot).apply(rows, viewerUserId);

        // 3.6) FOLLOWERS_ONLY の閲覧可能作者を一括取得（バッチ全体で 1 回。CMP-261008-1704 §2.1-2）。
        FollowContext followContext = loadFollowContext(rows, viewerUserId);

        // 3.7) 委任役割の評価では、所有スコープごとに直接所属ロールを差し替えたスナップショットを作る（単票の decideInternal と同じ）。
        Map<ScopeKey, UserScopeRoleSnapshot> delegatedSnapshots = new HashMap<>();

        // 4) 各 row の判定（DB アクセスなし、純メモリ。委任役割の親チーム上限の補いだけは所有チームごとに最大 1 回）。
        Set<Long> result = new HashSet<>();
        for (P row : rows) {
            if (row == null || row.id() == null) {
                continue;
            }
            UserScopeRoleSnapshot snapshot = delegatedRole == null ? ownSnapshot
                    : delegatedSnapshots.computeIfAbsent(scopeOf(row), scope -> membershipBatchQueryService
                            .supplementMembersOnlyTeamCapForRoleOverride(ownSnapshot,
                                    withDelegatedRole(ownSnapshot, scope, delegatedRole), scope, delegatedRole));
            if (!visibleByStatus(row, viewerUserId, snapshot)) {
                continue;
            }
            // 4.2) 親チーム上限（CMP-261124-0159・F00 §20.2）。作者特例（4.5）より先に置き、非公開チームの中身は
            //      そのチームで MEMBER 未満の閲覧者には作者本人であっても見せない。
            if (exceedsMembersOnlyTeamCap(row, snapshot)) {
                continue;
            }
            // 4.5) DRAFT / SCHEDULED × 作成者本人 → visibility 評価スキップ（§7.5 OQ-A 根治）
            // status ガードで「作成者本人のみ通過」が保証されているため、
            // 作者本人ならここで可視と確定させ、ADMINS_ONLY 等による誤排除（OQ-A）を防ぐ。
            ContentStatus statusForSkip = toContentStatus(row);
            if ((statusForSkip == ContentStatus.DRAFT || statusForSkip == ContentStatus.SCHEDULED)
                    && viewerUserId != null
                    && Objects.equals(viewerUserId, row.authorUserId())) {
                result.add(row.id());
                continue;
            }
            if (!visibleByVisibility(row, viewerUserId, snapshot, additionalAxisContext, followContext)) {
                continue;
            }
            result.add(row.id());
        }
        return result;
    }

    /**
     * {@inheritDoc}
     *
     * <p>{@link ContentVisibilityResolver#decide} の既定実装をオーバーライドし、
     * 実存確認結果と解決した {@link StandardVisibility} を {@link VisibilityDecision#resolvedLevel}
     * に載せて返す。これにより {@link ResolverAuditPolicy} がセンシティブ判定を行える。</p>
     *
     * <p>実存しない場合は {@link DenyReason#NOT_FOUND}、status / visibility ガードで弾かれた
     * 場合は適切な {@link DenyReason} を分類して返す。allow / deny どちらでもセンシティブ条件
     * 該当時は {@link AuditLogService} に非同期記録する。</p>
     */
    @Override
    public final VisibilityDecision decide(Long contentId, Long viewerUserId) {
        return decideInternal(contentId, viewerUserId, snapshot -> (rows, viewer) -> prepareAdditionalAxisContext(rows, viewer, snapshot), null);
    }

    /**
     * 認可済み読取の追加軸を先読みする専用入口。status/所属/親組織/監査の本体は通常 decide と共有する。
     * 既存 decide は従来の loader を使い、呼び出し側が通常の障害時挙動を変更しない。
     */
    protected final VisibilityDecision decideWithAdditionalAxisLoader(
            Long contentId, Long viewerUserId,
            java.util.function.BiFunction<List<P>, Long, Object> additionalAxisLoader) {
        return decideInternal(contentId, viewerUserId,
                snapshot -> additionalAxisLoader, null);
    }

    /**
     * 所有スコープでの閲覧者の役割を<b>委任役割に差し替えて</b>評価する専用入口（組織告知の宛先チームのメンバーへの
     * 本文プレビュー委任。ALIC-1 §2.3）。status・親組織の非アクティブ判定（§11.6）・監査ログ・追加軸（課金）は
     * 通常の {@link #decide} と同じ本体を通る。差し替えるのは<b>コンテンツ所有スコープの直接所属ロールだけ</b>で、
     * 委任役割が SUPPORTER 以上なら SCOPE_AFFILIATED / SUPPORTERS_AND_ABOVE を満たし、MEMBER ならさらに MEMBERS_AND_ABOVE を満たす。
     * ADMINS_AND_ABOVE・PRIVATE・FOLLOWERS_ONLY・CUSTOM_TEMPLATE は満たさない。
     *
     * <p>呼び出しは組織告知の本文プレビューの正規経路（{@code social.announcement}）に限る。ArchUnit
     * （{@code AnnouncementDelegatedAccessGuardArchTest}）が名前に {@code Delegated} を含むこの種の入口の呼び出し元を縛る。
     * 通常の閲覧 API へ委任資格を流用してはならない。</p>
     *
     * @param delegatedRole 委任役割（"MEMBER" / "SUPPORTER"）
     */
    protected final VisibilityDecision decideDelegatedWithAdditionalAxisLoader(
            Long contentId, Long viewerUserId, String delegatedRole,
            java.util.function.BiFunction<List<P>, Long, Object> additionalAxisLoader) {
        if (delegatedRole == null || delegatedRole.isBlank()) {
            throw new IllegalArgumentException("delegatedRole must not be blank");
        }
        return decideInternal(contentId, viewerUserId,
                snapshot -> additionalAxisLoader, delegatedRole);
    }

    /**
     * 委任役割で評価し、不可視なら通常の {@code assertCanView} と同じ例外（VISIBILITY_001 / VISIBILITY_004）を投げる。
     * 追加軸は通常の {@link #prepareAdditionalAxisContext} を使う（課金を持たないコンテンツ向け。掲示板スレッド等）。
     */
    public final void assertCanViewDelegated(Long contentId, Long viewerUserId, String delegatedRole) {
        if (delegatedRole == null || delegatedRole.isBlank()) {
            throw new IllegalArgumentException("delegatedRole must not be blank");
        }
        VisibilityDecision decision = decideInternal(
                contentId, viewerUserId,
                snapshot -> (rows, viewer) -> prepareAdditionalAxisContext(rows, viewer, snapshot), delegatedRole);
        if (!decision.allowed()) {
            throw new com.mannschaft.app.common.BusinessException(
                    decision.denyReason() == DenyReason.NOT_FOUND
                            ? VisibilityErrorCode.VISIBILITY_004 : VisibilityErrorCode.VISIBILITY_001);
        }
    }

    private VisibilityDecision decideInternal(
            Long contentId, Long viewerUserId,
            java.util.function.Function<UserScopeRoleSnapshot, java.util.function.BiFunction<List<P>, Long, Object>> additionalAxisLoader,
            String delegatedRole) {
        if (contentId == null) {
            return VisibilityDecision.deny(referenceType(), null, DenyReason.NOT_FOUND,
                    "contentId is null");
        }

        // 1) 実存確認（SQL 1）
        List<P> rows = loadProjections(List.of(contentId), viewerUserId);
        if (rows == null || rows.isEmpty()) {
            return VisibilityDecision.deny(referenceType(), contentId, DenyReason.NOT_FOUND);
        }
        P row = rows.get(0);
        if (row == null || row.id() == null) {
            return VisibilityDecision.deny(referenceType(), contentId, DenyReason.NOT_FOUND);
        }

        // 2) snapshot 構築
        Set<ScopeKey> directScopes = collectDirectScopes(rows);
        Set<ScopeKey> orgWideScopes = collectOrgWideScopes(rows);
        Set<ScopeKey> descendantScopes = collectDescendantScopes(rows);
        UserScopeRoleSnapshot snapshot = buildSnapshot(
                viewerUserId, directScopes, orgWideScopes, descendantScopes);
        if (delegatedRole != null) {
            // CMP-261124-0159: 本人が MEMBER 以上のチームは非公開か問い合わせていないため、委任役割が MEMBER 未満なら
            // 差し替え後に当該チームの親チーム上限の判定材料を補う（F00 §20.2・§20.7）。
            UserScopeRoleSnapshot own = snapshot;
            snapshot = membershipBatchQueryService.supplementMembersOnlyTeamCapForRoleOverride(
                    own, withDelegatedRole(own, scopeOf(row), delegatedRole), scopeOf(row), delegatedRole);
        }

        // 3) status ガード
        if (!visibleByStatus(row, viewerUserId, snapshot)) {
            ContentStatus status = toContentStatus(row);
            DenyReason reason = switch (status) {
                case DELETED -> DenyReason.NOT_FOUND;
                case DRAFT, SCHEDULED, ARCHIVED -> DenyReason.NOT_OWNER;
                default -> DenyReason.UNSPECIFIED;
            };
            String detail = "status=" + status;
            VisibilityDecision decision = decisionWithLevel(false, contentId, reason, null, detail);
            recordAudit(decision, viewerUserId);
            return decision;
        }

        // 3.2) 親チーム上限（CMP-261124-0159・F00 §20.2）。実在するコンテンツなので NOT_FOUND には倒さず、
        //      既存の段判定の拒否と同じ分類（所属あり=INSUFFICIENT_ROLE / 非所属=NOT_A_MEMBER）で返す。
        if (exceedsMembersOnlyTeamCap(row, snapshot)) {
            ScopeKey capScope = scopeOf(row);
            DenyReason reason = capScope != null && snapshot.roleByScope().containsKey(capScope)
                    ? DenyReason.INSUFFICIENT_ROLE : DenyReason.NOT_A_MEMBER;
            VisibilityDecision decision = decisionWithLevel(false, contentId, reason, resolveLevelSafely(row),
                    "members_only_team_cap");
            recordAudit(decision, viewerUserId);
            return decision;
        }

        // 3.5) DRAFT / SCHEDULED × 作成者本人 → visibility 評価スキップ（§7.5）
        // status ガードで「作成者本人のみ通過」が保証されるが、
        // ADMINS_ONLY 等の制限的 visibility が visibility 軸で更に作者本人を排除してしまう（OQ-A）。
        // 作者本人の場合はここで可視と確定させ、visibility 評価を丸ごとスキップする。
        ContentStatus statusForSkip = toContentStatus(row);
        if ((statusForSkip == ContentStatus.DRAFT || statusForSkip == ContentStatus.SCHEDULED)
                && viewerUserId != null
                && Objects.equals(viewerUserId, row.authorUserId())) {
            VisibilityDecision decision = decisionWithLevel(true, contentId, null, null,
                    "status=" + statusForSkip + "+author_skip_visibility");
            recordAudit(decision, viewerUserId);
            return decision;
        }

        // 4) visibility 解決
        StandardVisibility level = resolveLevelSafely(row);
        if (level == null) {
            // visibility 値が不正 or null → fail-closed
            VisibilityDecision decision = decisionWithLevel(false, contentId,
                    DenyReason.UNSPECIFIED, null, "visibility resolution failed");
            recordAudit(decision, viewerUserId);
            return decision;
        }

        // CUSTOM 経路は分岐前にメトリクス記録（評価結果に関わらず利用ログとして残す）
        if (level == StandardVisibility.CUSTOM) {
            visibilityMetrics.recordCustomDispatch(referenceType(), customSubType(row));
        }

        // 5) visibility ガード
        //    単票経路でも filterAccessible と同一の追加軸コンテキストを用いる（判定の一貫性）。
        //    rows は 1 件なので一括取得のクエリ本数は従来（行ごと 1 本）と変わらない。
        boolean allowed = visibleByVisibility(
                row, viewerUserId, snapshot, additionalAxisLoader.apply(snapshot).apply(rows, viewerUserId),
                loadFollowContext(rows, viewerUserId));
        DenyReason denyReason = allowed ? null : classifyDenyReason(level, row, viewerUserId, snapshot);
        VisibilityDecision decision = decisionWithLevel(allowed, contentId, denyReason, level, null);
        recordAudit(decision, viewerUserId);
        return decision;
    }

    // ========================================================================
    // 内部実装
    // ========================================================================

    /** 所有スコープの直接所属ロールだけを委任役割に差し替えた snapshot を返す（他のスコープ・親組織の情報は変えない）。 */
    private static UserScopeRoleSnapshot withDelegatedRole(UserScopeRoleSnapshot snapshot, ScopeKey scope,
                                                            String delegatedRole) {
        if (scope == null) {
            return snapshot;
        }
        java.util.Map<ScopeKey, String> roles = new java.util.HashMap<>(snapshot.roleByScope());
        roles.put(scope, delegatedRole);
        // 委任役割は閲覧者本人のロールを置き換えるため、本人の「在籍の無いロール」（PR-SA）の印は当該スコープから外す
        java.util.Set<Long> roleOnly = new java.util.HashSet<>(snapshot.roleOnlyTeamIds());
        if ("TEAM".equals(scope.scopeType())) {
            roleOnly.remove(scope.scopeId());
        }
        return new UserScopeRoleSnapshot(snapshot.systemAdmin(), roles, snapshot.parentOrgByScope(),
                snapshot.orgMemberOf(), snapshot.suspendedOrgIds(), snapshot.descendantMemberOfOrgIds(),
                snapshot.orgRoleByScope(), snapshot.descendantRoleByOrgId(), snapshot.membersOnlyTeamIds(),
                java.util.Set.copyOf(roleOnly));
    }

    /**
     * 親チーム上限（CMP-261124-0159・F00 §20.2 規則 1〜8）を越えるか。
     *
     * <p>所属チームが非公開チーム（スナップショットの {@code membersOnlyTeamIds}）で、閲覧者のそのチームでのロールが
     * MEMBER 未満なら true。判定はチーム詳細の正準判定と同じ {@link UserScopeRoleSnapshot#hasRoleOrAbove}（規則 2）。
     * 個別 Resolver に分散させず本テンプレートで強制する（規則 4）。SystemAdmin は対象外（規則 6）。</p>
     */
    private boolean exceedsMembersOnlyTeamCap(P row, UserScopeRoleSnapshot snapshot) {
        return snapshot.isBeyondMembersOnlyTeamCap(scopeOf(row));
    }

    /**
     * §7.5 status × visibility 合成における status 軸ガード。
     *
     * <ul>
     *   <li>{@link ContentStatus#DELETED} → 誰も不可視（SystemAdmin も含む）</li>
     *   <li>{@link ContentStatus#ARCHIVED} → 著者本人（PERSONAL か所属中）またはスコープの DEPUTY_ADMIN 以上</li>
     *   <li>{@link ContentStatus#DRAFT} / {@link ContentStatus#SCHEDULED} → 作成者本人のみ</li>
     *   <li>{@link ContentStatus#PUBLISHED} → visibility 評価へ</li>
     * </ul>
     */
    private boolean visibleByStatus(P row, Long viewerUserId, UserScopeRoleSnapshot snapshot) {
        ContentStatus status = toContentStatus(row);
        if (status == null) {
            // fail-closed: status 取得失敗
            log.warn("toContentStatus returned null: referenceType={} id={}",
                    referenceType(), row.id());
            return false;
        }
        return switch (status) {
            case DELETED -> false;
            case ARCHIVED -> visibleArchived(row, viewerUserId, snapshot);
            case DRAFT, SCHEDULED -> viewerUserId != null && Objects.equals(viewerUserId, row.authorUserId());
            case PUBLISHED -> true;
        };
    }

    /**
     * ARCHIVED の閲覧者（マスター決定 2026-11-27、戦役 Z-A PR4）。
     * 「著者本人（PERSONAL か、そのスコープに今も所属）」または「スコープの DEPUTY_ADMIN 以上」だけ。
     * スコープを抜けた著者は自分の記事も見られない。SystemAdmin（運営）に特権は無い。
     */
    private boolean visibleArchived(P row, Long viewerUserId, UserScopeRoleSnapshot snapshot) {
        if (viewerUserId == null) {
            return false;
        }
        ScopeKey scope = scopeOf(row);
        boolean author = Objects.equals(viewerUserId, row.authorUserId());
        if (author && (scope == null || "PERSONAL".equals(scope.scopeType()) || snapshot.isMemberOf(scope))) {
            return true;
        }
        return scope != null && snapshot.hasRoleOrAbove(scope, "DEPUTY_ADMIN");
    }

    /**
     * §11.6 親 ORG 連鎖ガード付き visibility 評価。
     *
     * <p>SystemAdmin 高速パス（§15 D-13）は撤去済み（戦役 Z-A PR4）。運営アカウントも一般利用者と同じ判定を通る。</p>
     */
    private boolean visibleByVisibility(P row, Long viewerUserId, UserScopeRoleSnapshot snapshot) {
        return visibleByVisibility(row, viewerUserId, snapshot, null, FollowContext.EMPTY);
    }

    /** 追加軸コンテキスト付きの visibility 評価（バッチ経路から使う）。 */
    private boolean visibleByVisibility(
            P row, Long viewerUserId, UserScopeRoleSnapshot snapshot, Object additionalAxisContext,
            FollowContext followContext) {
        // CMP-261124-0159 F00 §20.2: 親チーム上限（作者特例・上位条件の貫通より先）。SystemAdmin にも特権は無い。
        if (exceedsMembersOnlyTeamCap(row, snapshot)) {
            return false;
        }

        // §7.5 DRAFT/SCHEDULED の作者本人は visibility 軸をスキップ
        // （status ガードを通過 = 作者本人のみ）
        ContentStatus status = toContentStatus(row);
        if ((status == ContentStatus.DRAFT || status == ContentStatus.SCHEDULED)
                && viewerUserId != null
                && Objects.equals(viewerUserId, row.authorUserId())) {
            return true;
        }

        // §11.6 親 ORG 非アクティブなら即不可視
        ScopeKey scope = scopeOf(row);
        if (scope != null && snapshot.isParentOrgInactive(scope)) {
            return false;
        }

        StandardVisibility level = resolveLevelSafely(row);
        if (level == null) {
            return false;
        }

        // 上位条件（scope 軸を貫通する「管理者相当」）。既定は false のため既存 Resolver の挙動は不変。
        // status 軸（visibleByStatus）・§11.6 親 ORG 連鎖ガードはいずれも本判定より手前で
        // 確定しているため、ここを OR で開いても DRAFT / ARCHIVED / 非アクティブ組織は貫通しない。
        if (privilegedViewerBypass(row, viewerUserId, snapshot, additionalAxisContext)) {
            return true;
        }

        return visibleByLevel(row, viewerUserId, snapshot, level, additionalAxisContext, followContext)
                && visibleByAdditionalAxis(row, viewerUserId, snapshot, level, additionalAxisContext);
    }

    /**
     * FOLLOWERS_ONLY の事前読込結果（1 バッチ・1 単票あたり {@link FollowBatchService#findReadableAuthorIds} 1 回）。
     *
     * @param readableAuthorIds 閲覧者が FOLLOWERS_ONLY を読める作者の user_id
     */
    private record FollowContext(Set<Long> readableAuthorIds) {
        static final FollowContext EMPTY = new FollowContext(Set.of());
    }

    /**
     * FOLLOWERS_ONLY の個人記事（scope == null・作者あり・作者が閲覧者でない）の作者を重複なく集め、SPI を 1 回だけ呼ぶ。
     * 閲覧者 null・対象 0 件・SPI Bean なしなら照会せず空集合（fail-closed）。照会の失敗は伝播させる。
     */
    private FollowContext loadFollowContext(List<P> rows, Long viewerUserId) {
        if (followBatchService == null || viewerUserId == null || rows == null) {
            return FollowContext.EMPTY;
        }
        Set<Long> authorIds = new HashSet<>();
        for (P row : rows) {
            if (row == null || row.authorUserId() == null || !isPersonal(row)
                    || Objects.equals(viewerUserId, row.authorUserId())) {
                continue;
            }
            if (resolveLevelSafely(row) == StandardVisibility.FOLLOWERS_ONLY) {
                authorIds.add(row.authorUserId());
            }
        }
        if (authorIds.isEmpty()) {
            return FollowContext.EMPTY;
        }
        Set<Long> readable = followBatchService.findReadableAuthorIds(viewerUserId, authorIds);
        return new FollowContext(readable == null ? Set.of() : new HashSet<>(readable));
    }

    /**
     * 解決済み {@link StandardVisibility} 1 値による scope 軸の評価（本体）。
     */
    private boolean visibleByLevel(
            P row, Long viewerUserId, UserScopeRoleSnapshot snapshot, StandardVisibility level,
            Object additionalAxisContext, FollowContext followContext) {
        ScopeKey scope = scopeOf(row);
        return switch (level) {
            case PUBLIC -> true;
            // 新ラダー（§5.1.5）。SCOPE_AFFILIATED = 直接所属（旧 MEMBERS_ONLY 相当の正準値）。
            case SCOPE_AFFILIATED -> scope != null && snapshot.isMemberOf(scope);
            case SUPPORTERS_AND_ABOVE -> scope != null
                    && snapshot.hasRoleOrAbove(scope, "SUPPORTER");
            // MEMBERS_AND_ABOVE = MEMBER 以上の閾値（SUPPORTER/GUEST 不可視）。
            case MEMBERS_AND_ABOVE -> scope != null
                    && snapshot.hasRoleOrAbove(scope, "MEMBER");
            // DEPUTY_ADMINS_AND_ABOVE = DEPUTY_ADMIN 以上の閾値（ADMIN + 副管理者）。
            // ADMINS_AND_ABOVE へ丸めると DEPUTY_ADMIN を誤って弾くため、独立の閾値として評価する。
            case DEPUTY_ADMINS_AND_ABOVE -> scope != null
                    && snapshot.hasRoleOrAbove(scope, "DEPUTY_ADMIN");
            // ADMINS_AND_ABOVE = ADMIN 以上の閾値（旧 ADMINS_ONLY 相当の正準値）。
            case ADMINS_AND_ABOVE -> scope != null
                    && snapshot.hasRoleOrAbove(scope, "ADMIN");
            case ORGANIZATION_WIDE -> scope != null && snapshot.isMemberOfParentOrg(scope);
            // フェーズ M2: ORGANIZATION_AND_DESCENDANTS（下向き再帰・所属軸・SUPPORTER 含む）。
            // §11.6 鏡像: 当該 ORG 自身が非アクティブなら fail-closed。
            // ORGANIZATION_WIDE（上向き 1 段）の鏡像であり、当該 ORG コンテンツを
            // 全子孫組織 + 配下 ACTIVE チームの再帰メンバーへ開く。
            case ORGANIZATION_AND_DESCENDANTS -> scope != null
                    && !snapshot.isOrgInactive(scope)
                    && snapshot.isDescendantMemberOf(scope);
            case PRIVATE -> viewerUserId != null
                    && Objects.equals(viewerUserId, row.authorUserId());
            case CUSTOM_TEMPLATE -> row.visibilityTemplateId() != null
                    && templateEvaluator.canView(viewerUserId, row.visibilityTemplateId(),
                            row.authorUserId());
            // CMP-261008-1704 §2.1-1: 個人記事（scope == null）のみ。作者本人は SPI を通さず PRIVATE と同じ扱い。
            case FOLLOWERS_ONLY -> isPersonal(row)
                    && viewerUserId != null
                    && row.authorUserId() != null
                    && (Objects.equals(viewerUserId, row.authorUserId())
                    || followContext.readableAuthorIds().contains(row.authorUserId()));
            case CUSTOM -> {
                // filterAccessible 経路では recordCustomDispatch がここで行われる。
                // decide 経路ではすでに記録済みのため二重記録を避けるための分岐は持たない
                // （Counter は単調増加で許容、ホットパスではないため）。
                visibilityMetrics.recordCustomDispatch(referenceType(), customSubType(row));
                yield evaluateCustom(row, viewerUserId, snapshot, additionalAxisContext);
            }
        };
    }

    /**
     * deny 時の {@link DenyReason} を可能な限り分類する。
     */
    private DenyReason classifyDenyReason(
            StandardVisibility level, P row, Long viewerUserId, UserScopeRoleSnapshot snapshot) {
        if (level == null) {
            return DenyReason.UNSPECIFIED;
        }
        ScopeKey scope = scopeOf(row);
        return switch (level) {
            case PRIVATE -> DenyReason.NOT_OWNER;
            case CUSTOM_TEMPLATE -> DenyReason.TEMPLATE_RULE_NO_MATCH;
            // SCOPE_AFFILIATED / ORGANIZATION_AND_DESCENDANTS は所属軸（拡大軸）として同列に分類。
            case ORGANIZATION_WIDE, SCOPE_AFFILIATED, ORGANIZATION_AND_DESCENDANTS ->
                    scope != null && snapshot.roleByScope().containsKey(scope)
                            ? DenyReason.INSUFFICIENT_ROLE : DenyReason.NOT_A_MEMBER;
            // MEMBERS_AND_ABOVE / DEPUTY_ADMINS_AND_ABOVE / ADMINS_AND_ABOVE は閾値軸として同列に分類。
            // 新段も「スコープに居るが役職が足りない（INSUFFICIENT_ROLE）」と
            // 「そもそも非所属（NOT_A_MEMBER）」の区別が他の閾値段と全く同じ意味を持つため同居させる。
            case SUPPORTERS_AND_ABOVE, MEMBERS_AND_ABOVE, DEPUTY_ADMINS_AND_ABOVE, ADMINS_AND_ABOVE ->
                    scope != null && snapshot.roleByScope().containsKey(scope)
                            ? DenyReason.INSUFFICIENT_ROLE : DenyReason.NOT_A_MEMBER;
            case FOLLOWERS_ONLY, CUSTOM, PUBLIC -> DenyReason.UNSPECIFIED;
        };
    }

    /**
     * decide 用の {@link VisibilityDecision} 生成（resolvedLevel を埋め込む）。
     *
     * <p>{@link VisibilityDecision} の static factory は resolvedLevel を null 固定で生成するため、
     * 本ヘルパで直接コンストラクタを呼び埋め込む。</p>
     */
    private VisibilityDecision decisionWithLevel(
            boolean allowed, Long contentId, DenyReason denyReason,
            StandardVisibility resolvedLevel, String detail) {
        if (allowed) {
            // インバリアント: allowed=true なら denyReason は null。
            return new VisibilityDecision(referenceType(), contentId, true, null,
                    resolvedLevel, detail);
        }
        DenyReason reason = denyReason != null ? denyReason : DenyReason.UNSPECIFIED;
        return new VisibilityDecision(referenceType(), contentId, false, reason,
                resolvedLevel, detail);
    }

    /**
     * §11.4 マスター裁可 C-1: センシティブ visibility の allow/deny 監査ログ記録。
     *
     * <p>{@link AuditLogService} 未配線時は何もしない（テスト構成での null 安全）。</p>
     */
    private void recordAudit(VisibilityDecision decision, Long viewerUserId) {
        if (auditLogService == null || decision == null) {
            return;
        }
        StandardVisibility level = decision.resolvedLevel();
        boolean shouldRecord = decision.allowed()
                ? ResolverAuditPolicy.shouldAuditAllow(level)
                : ResolverAuditPolicy.shouldAuditDeny(level);
        if (!shouldRecord) {
            return;
        }
        String eventType = decision.allowed()
                ? "VISIBILITY_GRANTED_SENSITIVE"
                : "VISIBILITY_DENIED";
        String metadata = String.format(
                "{\"source\":\"VISIBILITY\",\"referenceType\":\"%s\",\"contentId\":%s,"
                        + "\"resolvedLevel\":\"%s\",\"denyReason\":%s}",
                decision.referenceType().name(),
                decision.contentId() != null ? decision.contentId().toString() : "null",
                level.name(),
                decision.denyReason() != null ? "\"" + decision.denyReason().name() + "\"" : "null");
        try {
            auditLogService.record(
                    eventType,
                    viewerUserId,
                    null,   // targetUserId
                    null,   // teamId
                    null,   // organizationId
                    null,   // ipAddress
                    null,   // userAgent
                    null,   // sessionHash
                    metadata);
        } catch (RuntimeException e) {
            // 監査ログ失敗で本処理を止めない（AuditLogService 内部でも握り潰しているが二重防御）。
            log.warn("AuditLog 書き込み失敗: eventType={} referenceType={} contentId={}",
                    eventType, decision.referenceType(), decision.contentId(), e);
        }
    }

    /**
     * Projection から {@link ScopeKey} を生成する。scopeType / scopeId が null なら null を返す。
     */
    /** 個人コンテンツ（scopeType・scopeId とも null）か。片方だけ null の不整合はスコープ付き扱い（fail-closed）。 */
    private boolean isPersonal(P row) {
        return row.scopeType() == null && row.scopeId() == null;
    }

    private ScopeKey scopeOf(P row) {
        if (row.scopeType() == null || row.scopeId() == null) {
            return null;
        }
        return new ScopeKey(row.scopeType(), row.scopeId());
    }

    /**
     * Projection の visibility を {@link StandardVisibility} に解決する。
     * 値が null や型不一致の場合は null を返す（呼び出し側で fail-closed する）。
     *
     * <p>{@link #toStandard(Enum)} による enum 正規化のあと、scope 依存の補正が必要な機能のため
     * {@link #adjustLevel(VisibilityProjection, StandardVisibility)} フックを通す。
     * これにより SQL 集計（{@link #collectOrgWideScopes} / {@link #collectDescendantScopes}）と
     * 判定（{@link #visibleByVisibility} / {@link #decide}）が常に同一の実効レベルを参照する。</p>
     */
    @SuppressWarnings("unchecked")
    private StandardVisibility resolveLevelSafely(P row) {
        Object raw = row.visibility();
        if (raw == null) {
            return null;
        }
        try {
            return adjustLevel(row, toStandard((V) raw));
        } catch (ClassCastException e) {
            log.warn("toStandard 用の enum キャスト失敗: referenceType={} id={} actualType={}",
                    referenceType(), row.id(), raw.getClass().getName(), e);
            return null;
        }
    }

    /**
     * {@link #toStandard(Enum)} で正規化した {@link StandardVisibility} に、scope 依存の補正を施す
     * 任意フック（既定: 補正なし＝恒等）。
     *
     * <p>機能側 visibility enum は scope を持たないため {@link #toStandard(Enum)} だけでは
     * 「同じ enum 値でも scope によって意味が変わる」ケースを表現できない。フェーズ M2 の
     * {@link StandardVisibility#ORGANIZATION_AND_DESCENDANTS}（下向き再帰）がその典型で、
     * 「組織全体公開」という同じ意図でも、コンテンツが ORGANIZATION スコープのときだけ
     * 下向き再帰段へ昇格させたい。survey / schedule Resolver はこのフックで
     * 「ORG スコープ × 組織全体（{@link StandardVisibility#ORGANIZATION_WIDE}）→
     * {@link StandardVisibility#ORGANIZATION_AND_DESCENDANTS}」へ昇格する。</p>
     *
     * <p>既定実装は受け取った level をそのまま返す。新段未対応の Resolver は本フックを
     * オーバーライドしないため、挙動は完全に従来どおりである。</p>
     *
     * @param row   判定対象 Projection（scope 参照用）
     * @param level {@link #toStandard(Enum)} で正規化したレベル（{@code null} 可）
     * @return 補正後のレベル（{@code null} はそのまま伝播）
     */
    protected StandardVisibility adjustLevel(P row, StandardVisibility level) {
        return level;
    }

    /**
     * scope 軸（{@link StandardVisibility} 1 値）の評価に <strong>AND で合成される</strong>
     * 機能独自の追加軸フック（既定: 追加軸なし＝常に {@code true}）。
     *
     * <p>{@link #adjustLevel(VisibilityProjection, StandardVisibility)} は「同じ enum 値でも
     * scope で意味が変わる」ケースを 1 値へ畳み込むフックだが、
     * <strong>評価対象スコープが異なる第二の軸</strong>は 1 値では表現できない。典型が F03.1 の
     * {@code schedules.min_view_role} で、{@code visibility = 'ORGANIZATION'} のときだけ閾値を
     * <strong>親組織</strong>への直接所属ロールで評価する必要がある
     * （{@link UserScopeRoleSnapshot#hasParentOrgRoleOrAbove}）。ここで
     * {@link StandardVisibility#ORGANIZATION_WIDE} を閾値段へ畳み込んでしまうと、
     * {@link #collectOrgWideScopes} が親 ORG を解決対象から外し、判定と SQL 集計がずれる。</p>
     *
     * <p>本フックは {@link #filterAccessible(Collection, Long)} と {@link #decide(Long, Long)} の
     * <strong>両経路が通る唯一の合流点</strong>（{@code visibleByVisibility}）で呼ばれるため、
     * 個別 Service にゲートを散らさずに追加軸を効かせられる。SystemAdmin 高速パス・
     * DRAFT/SCHEDULED の作者本人スキップ・§11.6 親 ORG 連鎖ガードはいずれも本フックより
     * <strong>手前</strong>で確定するため、追加軸がそれらを覆すことはない。</p>
     *
     * <p>DB アクセスを行ってはならない（snapshot と row のみで純メモリ判定すること）。</p>
     *
     * @param row          判定対象 Projection
     * @param viewerUserId 閲覧者 user_id（{@code null} 可、未認証）
     * @param snapshot     メンバーシップスナップショット
     * @param level        scope 軸で解決済みのレベル（{@code null} ではない）
     * @return 追加軸を満たすなら {@code true}
     */
    protected boolean visibleByAdditionalAxis(
            P row, Long viewerUserId, UserScopeRoleSnapshot snapshot, StandardVisibility level) {
        return true;
    }

    /**
     * 追加軸がスナップショット外の情報（名簿テーブル等）を要する場合に、
     * <strong>バッチ 1 回につき 1 度だけ</strong>それを一括取得するためのフック。
     *
     * <p>設計書 §4.6 のパイプラインは「4) 各 row の判定（DB アクセスなし、純メモリ）」を要求しており、
     * {@link #visibleByAdditionalAxis} の中で行ごとに SQL を発行すると、
     * 件数に比例したクエリ（N+1）となり §9 のバッチ SQL 本数上限・性能目標に反する。
     * そこで {@link #collectDirectScopes} → {@link #buildSnapshot} と同じ作法で、
     * 判定ループに入る前に必要な集合を 1 本のクエリで引き、その結果を
     * コンテキストオブジェクトとして {@link #visibleByAdditionalAxis(VisibilityProjection, Long,
     * UserScopeRoleSnapshot, StandardVisibility, Object)} へ渡す。</p>
     *
     * <p>既定は {@code null}（追加取得なし）。スナップショットだけで判定できる追加軸
     * （ロール閾値など）は本フックを実装する必要がない。</p>
     *
     * <p>戻り値は<strong>呼び出しごとのローカル値</strong>として扱われ、Resolver の
     * インスタンスフィールドには保持されない（Resolver はシングルトンであり、
     * フィールド保持は並行リクエスト間の汚染になる）。</p>
     *
     * @param rows         本バッチで判定対象となる Projection 群
     * @param viewerUserId 閲覧者 user_id（{@code null} 可、未認証）
     * @return 追加軸判定に渡すコンテキスト（不要なら {@code null}）
     */
    protected Object prepareAdditionalAxisContext(List<P> rows, Long viewerUserId) {
        return null;
    }

    /**
     * snapshot 構築後に呼ばれる追加軸の先読みフック（バッチ全体で 1 回、行判定ループの前）。
     *
     * <p>行判定は DB アクセスなし（§4.6）のため、snapshot の内容（SystemAdmin か否か等）に応じて
     * 照会を省きたい Resolver はこちらをオーバーライドする。既定は
     * {@link #prepareAdditionalAxisContext(List, Long)} へ委譲する（既存 Resolver の挙動は不変）。</p>
     *
     * @param snapshot 構築済みのメンバーシップスナップショット
     */
    protected Object prepareAdditionalAxisContext(
            List<P> rows, Long viewerUserId, UserScopeRoleSnapshot snapshot) {
        return prepareAdditionalAxisContext(rows, viewerUserId);
    }

    /**
     * {@link #prepareAdditionalAxisContext} が返したコンテキスト付きの CUSTOM 評価。
     *
     * <p>既定実装はコンテキストを無視して 3 引数版
     * {@link #evaluateCustom(VisibilityProjection, Long, UserScopeRoleSnapshot)} へ委譲するため、
     * 行ごとの判定だけで足りる既存の実装は<strong>変更不要</strong>である。
     * CUSTOM 判定がスナップショット外の情報（名簿・母集団など）を要する場合に、
     * 行ごとの SQL（N+1）を避けるために本オーバーロードを実装する。</p>
     */
    protected boolean evaluateCustom(
            P row, Long viewerUserId, UserScopeRoleSnapshot snapshot, Object additionalAxisContext) {
        return evaluateCustom(row, viewerUserId, snapshot);
    }

    /**
     * {@link #prepareAdditionalAxisContext} が返したコンテキスト付きの追加軸評価。
     *
     * <p>既定実装はコンテキストを無視して 4 引数版
     * {@link #visibleByAdditionalAxis(VisibilityProjection, Long, UserScopeRoleSnapshot, StandardVisibility)}
     * へ委譲するため、スナップショットだけで判定する既存の実装は<strong>変更不要</strong>である。</p>
     */
    protected boolean visibleByAdditionalAxis(
            P row, Long viewerUserId, UserScopeRoleSnapshot snapshot, StandardVisibility level,
            Object additionalAxisContext) {
        return visibleByAdditionalAxis(row, viewerUserId, snapshot, level);
    }

    /**
     * scope 軸（{@link StandardVisibility} の閾値評価）と追加軸を<strong>まとめて貫通</strong>する
     * 「上位条件」フック（既定: 貫通なし＝常に {@code false}）。
     *
     * <p>{@link #visibleByAdditionalAxis} は AND 合成であるため<strong>締める方向にしか働けず</strong>、
     * 「特定の閲覧者は visibility 値に関わらず可視」という仕様（例: F05.4 アンケートの
     * 「当該スコープの管理者相当と結果閲覧者名簿の登録者は {@code results_visibility} を無視して閲覧可」）を
     * 表現できない。本フックはその<strong>開ける方向</strong>の唯一の合流点である。</p>
     *
     * <p><strong>貫通しない軸</strong>: status 軸（{@link #visibleByStatus}）と §11.6 親 ORG 連鎖ガードは
     * 本フックより手前で確定しているため、{@code DRAFT} / {@code ARCHIVED} / 親組織非アクティブは
     * 上位条件でも開かない（未公開コンテンツを漏らさないための境界）。</p>
     *
     * <p>DB アクセスを行ってはならない（snapshot・row・{@link #prepareAdditionalAxisContext} で
     * 先読み済みの context のみで純メモリ判定すること）。</p>
     */
    protected boolean privilegedViewerBypass(
            P row, Long viewerUserId, UserScopeRoleSnapshot snapshot, Object additionalAxisContext) {
        return false;
    }

    /** filterAccessible / decide の SQL 集計ヘルパ: 直接所属判定が必要なスコープ集合。 */
    private Set<ScopeKey> collectDirectScopes(List<P> rows) {
        Set<ScopeKey> scopes = new HashSet<>();
        for (P row : rows) {
            ScopeKey scope = scopeOf(row);
            if (scope != null) {
                scopes.add(scope);
            }
        }
        return scopes;
    }

    /**
     * filterAccessible / decide の SQL 集計ヘルパ: ORGANIZATION_WIDE 用の親解決対象スコープ集合。
     * 解決失敗 row はスキップ（fail-closed は visibleByVisibility 側で扱う）。
     */
    private Set<ScopeKey> collectOrgWideScopes(List<P> rows) {
        Set<ScopeKey> scopes = new HashSet<>();
        for (P row : rows) {
            StandardVisibility level = resolveLevelSafely(row);
            if (level != StandardVisibility.ORGANIZATION_WIDE) {
                continue;
            }
            ScopeKey scope = scopeOf(row);
            if (scope != null) {
                scopes.add(scope);
            }
        }
        return scopes;
    }

    /**
     * filterAccessible / decide の SQL 集計ヘルパ: {@code ORGANIZATION_AND_DESCENDANTS} の
     * 下向き再帰判定対象スコープ集合（フェーズ M2）。
     *
     * <p>{@link #collectOrgWideScopes} の鏡像。新段は ORGANIZATION スコープのコンテンツ専用のため、
     * ORG スコープのみを収集する（TEAM スコープの新段 row は対象外で fail-closed 側に倒す）。
     * 解決失敗 row はスキップ。</p>
     */
    private Set<ScopeKey> collectDescendantScopes(List<P> rows) {
        Set<ScopeKey> scopes = new HashSet<>();
        for (P row : rows) {
            StandardVisibility level = resolveLevelSafely(row);
            if (level != StandardVisibility.ORGANIZATION_AND_DESCENDANTS) {
                continue;
            }
            ScopeKey scope = scopeOf(row);
            if (scope != null && "ORGANIZATION".equals(scope.scopeType())) {
                scopes.add(scope);
            }
        }
        for (ScopeKey extra : additionalDescendantScopes(rows)) {
            if (extra != null && "ORGANIZATION".equals(extra.scopeType())) {
                scopes.add(extra);
            }
        }
        return scopes;
    }

    /**
     * {@link StandardVisibility#ORGANIZATION_AND_DESCENDANTS} 段<strong>以外</strong>の判定でも
     * 下向き再帰の所属（{@link UserScopeRoleSnapshot#isDescendantMemberOf}）を使いたい Resolver が、
     * その対象 ORG スコープを申告するフック（既定: 申告なし＝空集合）。
     *
     * <p>{@link #collectDescendantScopes} は「解決済みレベルが新段である行」しか集めない。
     * しかし {@link StandardVisibility#CUSTOM} へ流れる機能固有の値が「配下ツリーに所属しているか」を
     * 判定したい場合（survey の {@code AFTER_CLOSE} など）、レベルが新段ではないため
     * snapshot に下向き再帰の情報が載らず、Resolver 側で ORG ごとに個別 SQL を撃つほかなくなる。
     * それは行数比例ではないものの<strong>組織数に比例</strong>し、
     * 「追加軸はバッチ 1 回で先読みする」という {@link #prepareAdditionalAxisContext} の契約に反する。</p>
     *
     * <p>本フックで ORG スコープを申告すると、それらは既存の新段スコープと<strong>合流して同一の
     * バルククエリ 1 本</strong>（{@code MembershipBatchQueryService} が発行）で解決される。
     * 組織が何件混ざっても SQL は増えない。</p>
     *
     * <p>申告しても<strong>判定レベルは変わらない</strong>（{@link #resolveLevelSafely} は不変）。
     * 変わるのは snapshot に下向き再帰の所属情報が載るかどうかだけであり、
     * 既存 Resolver は本フックを実装しないため挙動は完全に従来どおりである。
     * ORGANIZATION 以外のスコープは無視される。</p>
     *
     * @param rows 本バッチで判定対象となる Projection 群
     * @return 下向き再帰の所属解決を要する ORG スコープ集合（不要なら空集合）
     */
    protected Set<ScopeKey> additionalDescendantScopes(List<P> rows) {
        return Set.of();
    }

    /**
     * snapshot を構築する。新段スコープが空（＝従来 Resolver / 新段未使用）なら
     * 従来の 3 引数 {@link MembershipBatchQueryService#snapshotForUser(Long, java.util.Set, java.util.Set)}
     * に委譲し、SQL・挙動・既存テストのモック契約を完全に保存する。
     * 新段スコープが非空のときのみ 4 引数版を呼び、下向き再帰 SQL を 1 回追加発行させる。
     */
    private UserScopeRoleSnapshot buildSnapshot(
            Long viewerUserId,
            Set<ScopeKey> directScopes,
            Set<ScopeKey> orgWideScopes,
            Set<ScopeKey> descendantScopes) {
        if (descendantScopes == null || descendantScopes.isEmpty()) {
            return membershipBatchQueryService
                    .snapshotForUser(viewerUserId, directScopes, orgWideScopes);
        }
        return membershipBatchQueryService
                .snapshotForUser(viewerUserId, directScopes, orgWideScopes, descendantScopes);
    }

    // 静的解析向けの未使用警告抑止（Stream API を使う代替実装の参考実装として保持）。
    @SuppressWarnings("unused")
    private Set<Long> filterAccessibleStream(List<P> rows, Long viewerUserId,
                                             UserScopeRoleSnapshot snapshot) {
        return rows.stream()
                .filter(Objects::nonNull)
                .filter(row -> visibleByStatus(row, viewerUserId, snapshot))
                .filter(row -> visibleByVisibility(row, viewerUserId, snapshot))
                .map(VisibilityProjection::id)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
    }
}
