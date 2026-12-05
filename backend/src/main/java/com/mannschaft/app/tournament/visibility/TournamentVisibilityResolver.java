package com.mannschaft.app.tournament.visibility;

import com.mannschaft.app.auth.service.AuditLogService;
import com.mannschaft.app.common.visibility.AbstractContentVisibilityResolver;
import com.mannschaft.app.common.visibility.ContentStatus;
import com.mannschaft.app.common.visibility.FollowBatchService;
import com.mannschaft.app.common.visibility.MembershipBatchQueryService;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.common.visibility.StandardVisibility;
import com.mannschaft.app.common.visibility.UserScopeRoleSnapshot;
import com.mannschaft.app.common.visibility.VisibilityMetrics;
import com.mannschaft.app.common.visibility.mapping.TournamentStatusMapper;
import com.mannschaft.app.common.visibility.mapping.TournamentVisibilityMapper;
import com.mannschaft.app.tournament.TournamentVisibility;
import com.mannschaft.app.tournament.repository.TournamentParticipantRepository;
import com.mannschaft.app.tournament.repository.TournamentRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * F00 Phase C — {@link ReferenceType#TOURNAMENT} 用 {@link AbstractContentVisibilityResolver} 実装。
 *
 * <p>設計書: {@code docs/features/F00_content_visibility_resolver.md} §4.6 / §5.1 / §7.5 / §11.6
 * / §15 D-13/D-14/D-16。
 *
 * <p>機能 enum {@link TournamentVisibility} は F08.7 順位UI Wave0 で 6 値
 * （{@code PUBLIC / SUPPORTERS_AND_ABOVE / MEMBERS_AND_ABOVE / ADMINS_AND_ABOVE /
 * SCOPE_AFFILIATED / PARTICIPANTS_ONLY}）に拡張された。{@link TournamentVisibilityMapper}
 * 経由で {@link StandardVisibility} に正規化し（PARTICIPANTS_ONLY は CUSTOM 軸へ写像し
 * {@link #evaluateCustom} で参加チーム関係者判定）、status 軸は {@link TournamentStatusMapper}
 * で {@link ContentStatus} に正規化する。
 *
 * <p>Tournament は組織配下のコンテンツであり、スコープは常に {@code "ORGANIZATION"} 固定。
 * チームスコープは持たない。
 *
 * <p>本クラスは抽象基底のテンプレートメソッドを差し替えるだけで完結し、
 * {@code canView} / {@code filterAccessible} / {@code decide} の各パイプラインや
 * SystemAdmin 高速パス（§15 D-13）／親 ORG 連鎖ガード（§11.6）／監査ログ（§11.4）／
 * メトリクス（§9.4）の責務は {@link AbstractContentVisibilityResolver} に委譲される。
 *
 * <p><strong>{@code @Transactional} 厳禁</strong>: ArchUnit ルール
 * {@code abstractContentVisibilityResolver_subclasses_must_not_be_transactional}
 * により本クラスへのトランザクション境界付与は禁止されている。
 */
@Component
public class TournamentVisibilityResolver
        extends AbstractContentVisibilityResolver<TournamentVisibility, TournamentVisibilityProjection> {

    private final TournamentRepository tournamentRepository;
    private final TournamentParticipantRepository participantRepository;

    public TournamentVisibilityResolver(
            MembershipBatchQueryService membershipBatchQueryService,
            VisibilityMetrics visibilityMetrics,
            com.mannschaft.app.visibility.service.VisibilityTemplateEvaluator templateEvaluator,
            @Autowired(required = false) FollowBatchService followBatchService,
            @Autowired(required = false) AuditLogService auditLogService,
            TournamentRepository tournamentRepository,
            TournamentParticipantRepository participantRepository) {
        super(membershipBatchQueryService, templateEvaluator, visibilityMetrics,
                followBatchService, auditLogService);
        this.tournamentRepository = tournamentRepository;
        this.participantRepository = participantRepository;
    }

    @Override
    public ReferenceType referenceType() {
        return ReferenceType.TOURNAMENT;
    }

    @Override
    protected List<TournamentVisibilityProjection> loadProjections(Collection<Long> ids) {
        return tournamentRepository.findVisibilityProjectionsByIdIn(ids);
    }

    @Override
    protected StandardVisibility toStandard(TournamentVisibility visibility) {
        return TournamentVisibilityMapper.toStandard(visibility);
    }

    @Override
    protected ContentStatus toContentStatus(TournamentVisibilityProjection row) {
        return TournamentStatusMapper.toStandard(row.status());
    }

    /**
     * {@link StandardVisibility#CUSTOM}（= 機能 enum {@link TournamentVisibility#PARTICIPANTS_ONLY}）の
     * 個別判定: 閲覧者が当該大会の参加チームのいずれかにアクティブメンバーとして所属しているか。
     *
     * <p>判定は {@link TournamentParticipantRepository#countActiveMemberOfAnyParticipantTeam}
     * を流用する（{@code tournament_participants × tournament_divisions × memberships} を 1 SQL で JOIN、
     * 連絡可能ステータス REGISTERED/ACTIVE の参加チームに限定）。クロスドメインは ID 参照 JOIN のみ（原則1）。</p>
     *
     * <p>観点5（意図確認・現状維持で正）: 当該 JOIN は {@code scope_type='TEAM'} のメンバーシップを
     * ロールで絞らないため、参加チームの <b>SUPPORTER も可視</b>になる。これは PARTICIPANTS_ONLY の意図
     * 「参加チーム関係者＝応援者を含む内輪」に合致するため、敢えてロール制限を入れない（_AND_ABOVE ラダーの
     * MEMBERS_AND_ABOVE が応援者を除外するのとは別軸の、大会専用 CUSTOM 軸である点に注意）。</p>
     *
     * <p>未認証（{@code viewerUserId == null}）は不可視（fail-closed）。SystemAdmin は基底側の
     * 高速パスで本メソッドに到達しないため考慮不要。</p>
     *
     * @param row          判定対象の Projection（{@code id()} が tournament_id）
     * @param viewerUserId 閲覧者 user_id（{@code null} 可）
     * @param snapshot     メンバーシップスナップショット（本判定では未使用）
     * @return 参加チーム関係者なら {@code true}
     */
    @Override
    protected boolean evaluateCustom(
            TournamentVisibilityProjection row, Long viewerUserId, UserScopeRoleSnapshot snapshot) {
        if (viewerUserId == null || row == null || row.id() == null) {
            return false;
        }
        return participantRepository
                .countActiveMemberOfAnyParticipantTeam(row.id(), viewerUserId) > 0;
    }

    /**
     * 一括判定（{@code filterAccessible}）用の CUSTOM 先読みコンテキストを作る。
     *
     * <p>基底は先読み（本メソッド）→ 行ごとの判定の順で、先読み時点では snapshot が渡らない。SystemAdmin は
     * 行ごとの判定で visibility 評価より前に短絡する（§15 D-13）ため、先読みを即時に打つと SystemAdmin でも
     * 不要な SQL が走る。そこで集合の取得は {@link #evaluateCustom} が最初に必要になった時点まで遅延し
     * （1 バッチにつき最大 1 回）、SystemAdmin・CUSTOM 行 0 件・未認証ではクエリを打たない。</p>
     */
    @Override
    protected Object prepareAdditionalAxisContext(List<TournamentVisibilityProjection> rows, Long viewerUserId) {
        if (viewerUserId == null || rows == null) {
            return null;
        }
        Set<Long> customIds = new HashSet<>();
        for (TournamentVisibilityProjection row : rows) {
            if (row != null && row.id() != null
                    && TournamentVisibilityMapper.toStandard(row.tournamentVisibility()) == StandardVisibility.CUSTOM) {
                customIds.add(row.id());
            }
        }
        if (customIds.isEmpty()) {
            return null;
        }
        return new ParticipantMembershipLookup(participantRepository, customIds, viewerUserId);
    }

    @Override
    protected boolean evaluateCustom(
            TournamentVisibilityProjection row, Long viewerUserId, UserScopeRoleSnapshot snapshot,
            Object additionalAxisContext) {
        if (viewerUserId == null || row == null || row.id() == null) {
            return false;
        }
        if (additionalAxisContext instanceof ParticipantMembershipLookup lookup) {
            return lookup.contains(row.id());
        }
        // コンテキスト無し（単発経路など）は単件判定へフォールバック（同一条件）
        return evaluateCustom(row, viewerUserId, snapshot);
    }

    /**
     * 閲覧者が参加チームのアクティブメンバーである大会 ID 集合の遅延ロード（呼び出しごとのローカル値）。
     * 戻り値の ID 型は JDBC 依存のため {@link Number#longValue()} で Long に正規化する（fail-closed で見えなくなるのを防ぐ）。
     */
    private static final class ParticipantMembershipLookup {
        private final TournamentParticipantRepository repository;
        private final Set<Long> customIds;
        private final Long viewerUserId;
        private Set<Long> memberTournamentIds;

        ParticipantMembershipLookup(TournamentParticipantRepository repository,
                                    Set<Long> customIds, Long viewerUserId) {
            this.repository = repository;
            this.customIds = customIds;
            this.viewerUserId = viewerUserId;
        }

        boolean contains(Long tournamentId) {
            if (memberTournamentIds == null) {
                Set<Long> loaded = new HashSet<>();
                for (Number n : repository.findTournamentIdsWithActiveMemberOfAnyParticipantTeam(
                        customIds, viewerUserId)) {
                    loaded.add(n.longValue());
                }
                memberTournamentIds = loaded;
            }
            return memberTournamentIds.contains(tournamentId);
        }
    }
}
