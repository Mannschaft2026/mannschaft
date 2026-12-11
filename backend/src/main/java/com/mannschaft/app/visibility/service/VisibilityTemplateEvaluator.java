package com.mannschaft.app.visibility.service;

import com.mannschaft.app.common.MembershipScopeQueryService;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.social.repository.TeamFriendRepository;
import com.mannschaft.app.visibility.dto.VisibilityTemplateRuleView;
import com.mannschaft.app.visibility.repository.VisibilityTemplateRepository;
import com.mannschaft.app.visibility.repository.VisibilityTemplateRuleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * F01.7 カスタム公開範囲テンプレート評価サービス。
 *
 * <p>閲覧者がテンプレートの各ルールを満たすか OR 結合で判定する。
 * ルール一覧は {@code visibilityTemplate} キャッシュに TTL=5分でキャッシュされる。</p>
 *
 * <h3>プレースホルダ解決方針</h3>
 * <ul>
 *   <li>{@code @USER_PRIMARY_TEAM}: ユーザーの全チームメンバーシップから最小 team_id を primary とする（F01.2 完全実装前の暫定）</li>
 *   <li>{@code @USER_PRIMARY_REGION}: F01.2 region 実装が未完のため解決失敗 → false フォールバック（WARN ログ出力）</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class VisibilityTemplateEvaluator {

    private final VisibilityTemplateRepository visibilityTemplateRepository;
    private final VisibilityTemplateRuleRepository visibilityTemplateRuleRepository;
    private final UserRoleRepository userRoleRepository;
    private final MembershipScopeQueryService membershipScopeQueryService;
    private final TeamFriendRepository teamFriendRepository;

    /**
     * 自己プロキシ参照（issue #2544）。{@code @Cacheable} は Spring AOP プロキシ経由でのみ作用するため、
     * {@link #canView} / {@link #resolveMemberUserIds} から {@link #getTemplateRules} を {@code this.} で
     * 呼ぶとプロキシをバイパスし、{@code visibilityTemplate} キャッシュが一度も発火しない
     * （外部からの呼び出し元が無い＝実質「死んだ注釈」になっていた）。
     * 循環参照を避けるため {@code @Lazy} を付けたフィールド注入とする。
     */
    @Autowired
    @Lazy
    private VisibilityTemplateEvaluator self;

    /**
     * viewer がこのテンプレートを通じて対象を閲覧可能か判定する（OR結合・short-circuit）。
     *
     * <p>ルール評価は OR 結合のため、1つでも {@code true} になった時点で即座に {@code true} を返す。
     * テンプレートが存在しない場合は {@code false} にフォールバックする。</p>
     *
     * @param viewerUserId 閲覧者のユーザーID
     * @param templateId   評価対象テンプレートID
     * @param ownerUserId  テンプレート所有者のユーザーID（プレースホルダ解決に使用）
     * @return 閲覧可能な場合 true
     */
    @Transactional(readOnly = true)
    public boolean canView(Long viewerUserId, Long templateId, Long ownerUserId) {
        // テンプレート存在確認（存在しない場合は false フォールバック）
        boolean exists = visibilityTemplateRepository.existsById(templateId);
        if (!exists) {
            log.warn("canView: テンプレートが存在しない templateId={}", templateId);
            return false;
        }

        // ルール取得（キャッシュ経由。issue #2544: self 経由でないと @Cacheable が発火しない）
        List<VisibilityTemplateRuleView> rules = self.getTemplateRules(templateId);
        if (rules.isEmpty()) {
            return false;
        }

        // OR結合で評価（short-circuit）
        for (VisibilityTemplateRuleView rule : rules) {
            if (evaluateRule(rule, viewerUserId, ownerUserId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * テンプレートを適用した場合の対象ユーザーID全員を返す（プレビュー用）。
     *
     * <p>各ルールで解決されるユーザーID集合を OR 結合（和集合）で返す。
     * 計算コストが高いため、プレビュー用途に限定すること。</p>
     *
     * @param templateId  評価対象テンプレートID
     * @param ownerUserId テンプレート所有者のユーザーID
     * @return テンプレートに該当する全ユーザーID集合
     */
    @Transactional(readOnly = true)
    public Set<Long> resolveMemberUserIds(Long templateId, Long ownerUserId) {
        // issue #2544: self 経由でないと @Cacheable が発火しない。
        List<VisibilityTemplateRuleView> rules = self.getTemplateRules(templateId);
        Set<Long> memberUserIds = new HashSet<>();

        for (VisibilityTemplateRuleView rule : rules) {
            Set<Long> ruleUserIds = resolveRuleUserIds(rule, ownerUserId);
            memberUserIds.addAll(ruleUserIds);
        }

        return memberUserIds;
    }

    /**
     * テンプレートのルール一覧を取得する（キャッシュ付き、TTL=5分）。
     *
     * <p><b>issue #2544 D 群:</b> 旧実装は JPA エンティティ
     * {@code List<VisibilityTemplateRuleEntity>} をそのままキャッシュしていた。当該エンティティは
     * setter を持たず、{@code RedisConfig} の素の {@code ObjectMapper}（フィールド可視性
     * {@code PUBLIC_ONLY}）では復元時に private フィールドへ書き込めないため、キャッシュヒット時に
     * <b>全フィールド null の抜け殻</b>が返る（例外にならず fail-open ログにも残らない）。
     * さらに {@code @ManyToOne(LAZY)} の {@code template} を辿るため Hibernate プロキシが
     * シリアライズ経路へ混入する。そこで往復可能な record
     * {@link VisibilityTemplateRuleView} へ射影してキャッシュする。</p>
     *
     * <p>戻り値は可変の {@code ArrayList} に集める（{@code Stream#toList()} が返す
     * {@code ImmutableCollections$ListN} は既定コンストラクタが無く復元できない）。</p>
     *
     * <p><b>呼び出しは必ず自己プロキシ {@code self} 経由で行うこと。</b>
     * {@code this.getTemplateRules(...)} では Spring AOP を迂回しキャッシュが発火しない。</p>
     *
     * @param templateId テンプレートID
     * @return ルール一覧（表示順序昇順）
     */
    @Cacheable(value = "visibilityTemplate", key = "#templateId")
    public List<VisibilityTemplateRuleView> getTemplateRules(Long templateId) {
        return visibilityTemplateRuleRepository.findByTemplateIdOrderBySortOrderAsc(templateId)
                .stream()
                .map(e -> new VisibilityTemplateRuleView(
                        e.getId(),
                        e.getTemplate() != null ? e.getTemplate().getId() : null,
                        e.getRuleType(),
                        e.getRuleTargetId(),
                        e.getRuleTargetText()))
                .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
    }

    /**
     * テンプレートのキャッシュを削除する。
     * テンプレート更新・削除時に {@link VisibilityTemplateService} から呼び出すこと。
     *
     * @param templateId 削除するキャッシュのテンプレートID
     */
    @CacheEvict(value = "visibilityTemplate", key = "#templateId")
    public void evictTemplateCache(Long templateId) {
        log.debug("visibilityTemplate キャッシュ削除: templateId={}", templateId);
    }

    // ============================
    // private ルール評価メソッド
    // ============================

    /**
     * 1つのルールを評価する。
     *
     * @param rule         評価するルール
     * @param viewerUserId 閲覧者のユーザーID
     * @param ownerUserId  テンプレート所有者のユーザーID
     * @return ルールを満たす場合 true
     */
    private boolean evaluateRule(VisibilityTemplateRuleView rule, Long viewerUserId, Long ownerUserId) {
        return switch (rule.ruleType()) {
            case EXPLICIT_USER ->
                // 明示指定ユーザー: viewer.id == rule_target_id
                rule.ruleTargetId() != null
                        && rule.ruleTargetId().equals(viewerUserId);

            case EXPLICIT_TEAM ->
                // 明示指定チームのメンバー: viewer が該当チームに所属しているか
                rule.ruleTargetId() != null
                        && userRoleRepository.existsByUserIdAndTeamId(viewerUserId, rule.ruleTargetId());

            case EXPLICIT_SOCIAL_PROFILE -> {
                // social_profile の確認: 現時点では viewer.id == rule_target_id で暫定
                // （social_profile_id = user_id の想定。F01.2 完全実装後に再設計予定）
                yield rule.ruleTargetId() != null
                        && rule.ruleTargetId().equals(viewerUserId);
            }

            case TEAM_MEMBER_OF ->
                // 指定チームのメンバー: viewer が該当チームに所属しているか
                rule.ruleTargetId() != null
                        && userRoleRepository.existsByUserIdAndTeamId(viewerUserId, rule.ruleTargetId());

            case ORGANIZATION_MEMBER_OF ->
                // 指定組織のメンバー: viewer が該当組織に所属しているか
                rule.ruleTargetId() != null
                        && userRoleRepository.existsByUserIdAndOrganizationId(viewerUserId, rule.ruleTargetId());

            case TEAM_FRIEND_OF ->
                // フレンドチームのメンバー（プレースホルダ解決含む）
                evaluateTeamFriendOf(rule, viewerUserId, ownerUserId);

            case REGION_MATCH -> {
                // F01.2 region 実装が未完のためフォールバック（false）
                log.warn("REGION_MATCH ルール評価スキップ（F01.2 未実装）: templateId={}, ruleId={}",
                        rule.templateId(), rule.ruleId());
                yield false;
            }
        };
    }

    /**
     * TEAM_FRIEND_OF ルールを評価する。
     *
     * <p>{@code rule_target_text = '@USER_PRIMARY_TEAM'} の場合は、
     * オーナーの primary チーム（最小 team_id）を解決してから評価する。</p>
     *
     * @param rule         評価するルール
     * @param viewerUserId 閲覧者のユーザーID
     * @param ownerUserId  テンプレート所有者のユーザーID（プレースホルダ解決に使用）
     * @return フレンドチームのメンバーである場合 true
     */
    private boolean evaluateTeamFriendOf(VisibilityTemplateRuleView rule, Long viewerUserId, Long ownerUserId) {
        Long targetTeamId;

        if ("@USER_PRIMARY_TEAM".equals(rule.ruleTargetText())) {
            // オーナーの primary チームを解決（最小 team_id を primary とする暫定実装）
            // CMP-027: user_roles ∪ memberships の在籍チーム ID（素メンバー/応援者を取りこぼさない）
            // CMP-050: 本メソッドは ACTIVE な在籍のみを返す。凍結オーナーのテンプレは解決不能となり
            //          false/null（＝非公開）へ倒れるのが期待挙動である（フェイルセーフ）。
            targetTeamId = membershipScopeQueryService.findActiveTeamIds(ownerUserId)
                    .stream()
                    .min(Long::compareTo)
                    .orElse(null);
            if (targetTeamId == null) {
                log.warn("@USER_PRIMARY_TEAM 解決失敗: ownerUserId={}", ownerUserId);
                return false;
            }
        } else {
            targetTeamId = rule.ruleTargetId();
            if (targetTeamId == null) {
                return false;
            }
        }

        // viewer が属するチームを取得（CMP-027: user_roles ∪ memberships の在籍チーム ID）
        List<Long> viewerTeamIds = membershipScopeQueryService.findActiveTeamIds(viewerUserId);
        if (viewerTeamIds.isEmpty()) {
            return false;
        }

        // viewer のいずれかのチームが targetTeam のフレンドかどうかを確認
        // TeamFriendRepository は teamAId < teamBId で正規化されているため、min/max で検索
        final Long finalTargetTeamId = targetTeamId;
        return viewerTeamIds.stream().anyMatch(viewerTeamId -> {
            long minId = Math.min(viewerTeamId, finalTargetTeamId);
            long maxId = Math.max(viewerTeamId, finalTargetTeamId);
            return teamFriendRepository.findByTeamAIdAndTeamBId(minId, maxId).isPresent();
        });
    }

    /**
     * ルールに該当するユーザーID集合を解決する（resolveMemberUserIds 用）。
     *
     * @param rule        評価するルール
     * @param ownerUserId テンプレート所有者のユーザーID
     * @return ルールに該当するユーザーID集合
     */
    private Set<Long> resolveRuleUserIds(VisibilityTemplateRuleView rule, Long ownerUserId) {
        Set<Long> result = new HashSet<>();

        switch (rule.ruleType()) {
            case EXPLICIT_USER -> {
                if (rule.ruleTargetId() != null) {
                    result.add(rule.ruleTargetId());
                }
            }
            case EXPLICIT_SOCIAL_PROFILE -> {
                // 暫定: social_profile_id = user_id の想定
                if (rule.ruleTargetId() != null) {
                    result.add(rule.ruleTargetId());
                }
            }
            case EXPLICIT_TEAM, TEAM_MEMBER_OF -> {
                if (rule.ruleTargetId() != null) {
                    // CMP-261124-0159 PR-N（F00 §20.5.4）: 非公開チームの「メンバー」に正式メンバー未満を入れない
                    List<Long> userIds = userRoleRepository.findTeamContentAudienceUserIdsByScope("TEAM", rule.ruleTargetId());
                    result.addAll(userIds);
                }
            }
            case ORGANIZATION_MEMBER_OF -> {
                if (rule.ruleTargetId() != null) {
                    List<Long> userIds = userRoleRepository.findUserIdsByScope("ORGANIZATION", rule.ruleTargetId());
                    result.addAll(userIds);
                }
            }
            case TEAM_FRIEND_OF -> {
                // フレンドチームメンバーの全ユーザーを解決
                Long targetTeamId = resolveTargetTeamId(rule, ownerUserId);
                if (targetTeamId != null) {
                    // targetTeam のフレンドチームメンバーを取得（N+1 回避のため直接クエリ）
                    List<Long> memberIds = userRoleRepository.findTeamContentAudienceUserIdsByScope("TEAM", targetTeamId);
                    result.addAll(memberIds);
                }
            }
            case REGION_MATCH -> {
                // F01.2 未実装のためスキップ
                log.warn("REGION_MATCH ルール resolveMemberUserIds スキップ（F01.2 未実装）: templateId={}, ruleId={}",
                        rule.templateId(), rule.ruleId());
            }
        }

        return result;
    }

    /**
     * ルールの対象チームIDを解決する。
     * {@code @USER_PRIMARY_TEAM} プレースホルダの場合はオーナーの primary チームに変換する。
     *
     * @param rule        評価するルール
     * @param ownerUserId テンプレート所有者のユーザーID
     * @return 解決されたチームID（解決できない場合は null）
     */
    private Long resolveTargetTeamId(VisibilityTemplateRuleView rule, Long ownerUserId) {
        if ("@USER_PRIMARY_TEAM".equals(rule.ruleTargetText())) {
            // CMP-027: user_roles ∪ memberships の在籍チーム ID（素メンバー/応援者を取りこぼさない）
            // CMP-050: 本メソッドは ACTIVE な在籍のみを返す。凍結オーナーのテンプレは解決不能となり
            //          false/null（＝非公開）へ倒れるのが期待挙動である（フェイルセーフ）。
            Long primaryTeamId = membershipScopeQueryService.findActiveTeamIds(ownerUserId)
                    .stream()
                    .min(Long::compareTo)
                    .orElse(null);
            if (primaryTeamId == null) {
                log.warn("@USER_PRIMARY_TEAM 解決失敗: ownerUserId={}", ownerUserId);
            }
            return primaryTeamId;
        }
        return rule.ruleTargetId();
    }
}
