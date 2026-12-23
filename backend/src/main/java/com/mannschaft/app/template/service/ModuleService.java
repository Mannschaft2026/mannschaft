package com.mannschaft.app.template.service;

import com.mannschaft.app.billing.EntitlementQueryService;
import com.mannschaft.app.billing.EntitlementScopeKind;
import com.mannschaft.app.billing.FeatureKeys;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.organization.service.OrganizationRowLockPort;
import com.mannschaft.app.payment.service.TeamPlanService;
import com.mannschaft.app.team.service.TeamRowLockPort;
import com.mannschaft.app.template.ModuleExtendedScope;
import com.mannschaft.app.template.TemplateErrorCode;
import com.mannschaft.app.template.dto.LevelAvailabilityResponse;
import com.mannschaft.app.template.dto.ModuleResponse;
import com.mannschaft.app.template.dto.ModuleSummaryResponse;
import com.mannschaft.app.template.dto.OrgModuleCatalogItem;
import com.mannschaft.app.template.dto.OrgModuleCatalogResponse;
import com.mannschaft.app.template.dto.OrgModuleResponse;
import com.mannschaft.app.template.dto.TeamModuleCatalogItem;
import com.mannschaft.app.template.dto.TeamModuleCatalogResponse;
import com.mannschaft.app.template.dto.TeamModuleResponse;
import com.mannschaft.app.template.dto.ToggleModuleRequest;
import com.mannschaft.app.template.entity.ModuleDefinitionEntity;
import com.mannschaft.app.template.entity.ModuleLevelAvailabilityEntity;
import com.mannschaft.app.template.entity.OrganizationEnabledModuleEntity;
import com.mannschaft.app.template.entity.TeamEnabledModuleEntity;
import com.mannschaft.app.template.entity.TemplateModuleEntity;
import com.mannschaft.app.template.repository.ModuleDefinitionRepository;
import com.mannschaft.app.template.repository.ModuleLevelAvailabilityRepository;
import com.mannschaft.app.template.repository.ModuleRecommendationRepository;
import com.mannschaft.app.template.repository.OrganizationEnabledModuleRepository;
import com.mannschaft.app.template.repository.TeamEnabledModuleRepository;
import com.mannschaft.app.template.repository.TeamTemplateRepository;
import com.mannschaft.app.template.repository.TemplateModuleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * モジュール管理サービス。モジュールカタログ参照・チームモジュール有効化を提供する。
 *
 * <h2>先行リリースの閉鎖（陣 A4-7 T1）</h2>
 * <ul>
 *   <li>読み取りのキャッシュ値は開閉に依らない全件を持つ。閉鎖中の範囲外の除去は Controller がキャッシュの外で
 *       {@link ModuleScopeView} にかける（{@code @Cacheable} の中では開閉を読まない）。</li>
 *   <li>切替（チーム・組織）は、モジュールの実在の確認の後に {@link ModuleScopeView#requireToggleAllowed} で閉鎖を判定する
 *       （範囲外は有効化・無効化とも 403。裁可 Q4 (a)）。認可・在籍・ID の一致は Controller が先に確かめる。</li>
 *   <li>上限 10 の判定は、同じチーム（組織）の切替・テンプレート適用を親の行の PESSIMISTIC_WRITE で直列化してから数える
 *       （陣立て書 §2-2-5）。</li>
 * </ul>
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class ModuleService {

    private static final int FREE_PLAN_MODULE_LIMIT = 10;

    private final ModuleDefinitionRepository moduleDefinitionRepository;
    private final ModuleLevelAvailabilityRepository moduleLevelAvailabilityRepository;
    private final ModuleRecommendationRepository moduleRecommendationRepository;
    private final TeamEnabledModuleRepository teamEnabledModuleRepository;
    private final OrganizationEnabledModuleRepository organizationEnabledModuleRepository;
    private final TemplateModuleRepository templateModuleRepository;
    private final TeamTemplateRepository teamTemplateRepository;
    private final TeamPlanService teamPlanService;
    private final EntitlementQueryService entitlementQueryService;
    private final ModuleScopeView moduleScopeView;
    // 陣 A4-7 T1: 上限 10 の「数え → 保存」を同じスコープの切替・適用どうしで直列化するため、親の行をロックする。
    // 行はチーム・組織ドメインの持ち物なので、各ドメインの公開 port 経由で取る（Repository を直接使わない）。
    // ロックは本クラスの更新トランザクションの中で取る必要がある（数えと保存の両方を覆う）ため、トランザクションが
    // team／organization の Repository へ届く（越境の理由: 一意制約で守れない上限を、親の行のロックで守るため）。
    private final TeamRowLockPort teamRowLockPort;
    private final OrganizationRowLockPort organizationRowLockPort;

    /**
     * 選択式モジュールカタログを取得する（OPTIONAL + is_active のみ）。
     *
     * @return モジュール詳細リスト
     */
    @Cacheable(value = "moduleCatalog")
    public List<ModuleResponse> getModuleCatalog() {
        return moduleDefinitionRepository.findByModuleType(ModuleDefinitionEntity.ModuleType.OPTIONAL)
                .stream()
                .filter(ModuleDefinitionEntity::getIsActive)
                .map(this::toModuleResponse)
                // issue #2544 B 群: Stream#toList() の実体は java.util.ImmutableCollections$ListN であり、
                // RedisConfig の activateDefaultTyping(EVERYTHING) が埋め込む具象型 ID から復元できない
                // （既定コンストラクタが無い）。復元失敗は fail-open で WARN に握り潰され、
                // 「毎回ミスするだけの効かないキャッシュ」に静かに戻る。可変の ArrayList に集めること。
                .collect(Collectors.toCollection(ArrayList::new));
    }

    /**
     * SYSTEM_ADMIN 管理画面向けに全モジュールを取得する。
     *
     * <p>tenant 向けの {@link #getModuleCatalog()} が「OPTIONAL かつ is_active」に絞り込むのに対し、
     * こちらは <b>DEFAULT/OPTIONAL・is_active の true/false を問わず全件</b>を moduleNumber 昇順で返す。
     * これにより管理画面に DEFAULT モジュールも表示され、is_active=false へトグルした行も
     * 一覧に残り続けて再有効化できる（無効化しても画面から消えない）。</p>
     *
     * <p>キャッシュは付けない。管理画面は低トラフィックで、有料要否/有効状態トグル直後の
     * 反映を常に保証すべきため、常に最新を DB から読む。論理削除は
     * {@code @SQLRestriction("deleted_at IS NULL")} により自動除外される。</p>
     *
     * @return 全モジュール詳細リスト（moduleNumber 昇順）
     */
    public List<ModuleResponse> getAllModulesForAdmin() {
        return moduleDefinitionRepository.findAllByOrderByModuleNumberAsc()
                .stream()
                .map(this::toModuleResponse)
                .toList();
    }

    /**
     * チームの機能設定タブ向けカタログ＋有効状態を取得する。
     *
     * <p>利用可能な OPTIONAL かつ active なモジュール全件に対し、当該チームでの有効化状態・
     * トライアル期限・チームレベル利用可否を結合して返す。enabledCount は有効化済み件数、
     * planLimit は無料プラン上限、hasPaidPlan は有料プラン加入状況を含める。</p>
     *
     * @param teamId チームID
     * @return チームカタログ＋有効状態レスポンス（modules は moduleNumber 昇順）
     */
    public TeamModuleCatalogResponse getTeamModuleCatalog(Long teamId) {
        // 有効化行を一括取得し moduleId で引けるよう Map 化（N+1 回避）
        Map<Long, TeamEnabledModuleEntity> enabledByModuleId = teamEnabledModuleRepository.findByTeamId(teamId)
                .stream()
                .collect(Collectors.toMap(TeamEnabledModuleEntity::getModuleId, Function.identity(), (a, b) -> a));

        List<TeamModuleCatalogItem> items = activeOptionalModules().stream()
                .map(module -> {
                    TeamEnabledModuleEntity row = enabledByModuleId.get(module.getId());
                    boolean enabled = row != null && Boolean.TRUE.equals(row.getIsEnabled());
                    LocalDateTime trialExpiresAt = row != null ? row.getTrialExpiresAt() : null;
                    return TeamModuleCatalogItem.builder()
                            .moduleId(module.getId())
                            .name(module.getName())
                            .slug(module.getSlug())
                            .description(module.getDescription())
                            .moduleNumber(module.getModuleNumber())
                            .isEnabled(enabled)
                            .requiresPaidPlan(module.getRequiresPaidPlan())
                            .levelAvailable(isLevelAvailable(module.getId(),
                                    ModuleLevelAvailabilityEntity.Level.TEAM))
                            .trialExpiresAt(trialExpiresAt)
                            .build();
                })
                .toList();

        // 表示用「X/10 使用中」の使用数。上限強制カウントと同一定義に揃え、grandfather 行は数えない
        // （表示層でも grandfather を除外しないと FE の追加ボタンが閉じ AC-3 が表示層で崩れるため）。
        long enabledCount = enabledByModuleId.values().stream()
                .filter(row -> Boolean.TRUE.equals(row.getIsEnabled()))
                .filter(row -> !Boolean.TRUE.equals(row.getIsGrandfathered()))
                .count();

        return TeamModuleCatalogResponse.builder()
                .planLimit(FREE_PLAN_MODULE_LIMIT)
                .enabledCount(enabledCount)
                .hasPaidPlan(teamPlanService.hasPaidPlan(teamId))
                .modules(items)
                .build();
    }

    /**
     * 組織の機能設定タブ向けカタログ＋有効状態を取得する。
     *
     * <p>チーム版と対称。組織側には有料プラン判定が存在しないため hasPaidPlan は常に false、
     * トライアル期限も持たない。利用可否判定は ORGANIZATION レベルで行う。</p>
     *
     * @param orgId 組織ID
     * @return 組織カタログ＋有効状態レスポンス（modules は moduleNumber 昇順）
     */
    public OrgModuleCatalogResponse getOrganizationModuleCatalog(Long orgId) {
        Map<Long, OrganizationEnabledModuleEntity> enabledByModuleId =
                organizationEnabledModuleRepository.findByOrganizationId(orgId)
                        .stream()
                        .collect(Collectors.toMap(OrganizationEnabledModuleEntity::getModuleId,
                                Function.identity(), (a, b) -> a));

        List<OrgModuleCatalogItem> items = activeOptionalModules().stream()
                .map(module -> {
                    OrganizationEnabledModuleEntity row = enabledByModuleId.get(module.getId());
                    boolean enabled = row != null && Boolean.TRUE.equals(row.getIsEnabled());
                    return OrgModuleCatalogItem.builder()
                            .moduleId(module.getId())
                            .name(module.getName())
                            .slug(module.getSlug())
                            .description(module.getDescription())
                            .moduleNumber(module.getModuleNumber())
                            .isEnabled(enabled)
                            .requiresPaidPlan(module.getRequiresPaidPlan())
                            .levelAvailable(isLevelAvailable(module.getId(),
                                    ModuleLevelAvailabilityEntity.Level.ORGANIZATION))
                            .build();
                })
                .toList();

        // 表示用「X/10 使用中」の使用数。上限強制カウント（countBy...IsGrandfatheredFalse）と同一定義に
        // 揃え、grandfather 行は数えない（表示層でも除外しないと AC-3 が表示層で崩れるため）。
        long enabledCount = enabledByModuleId.values().stream()
                .filter(row -> Boolean.TRUE.equals(row.getIsEnabled()))
                .filter(row -> !Boolean.TRUE.equals(row.getIsGrandfathered()))
                .count();

        return OrgModuleCatalogResponse.builder()
                .planLimit(FREE_PLAN_MODULE_LIMIT)
                .enabledCount(enabledCount)
                // 組織側に有料プラン判定が存在しないため false 固定
                .hasPaidPlan(false)
                .modules(items)
                .build();
    }

    /**
     * OPTIONAL かつ active なモジュールを moduleNumber 昇順で返す（カタログ母集合）。
     */
    private List<ModuleDefinitionEntity> activeOptionalModules() {
        return moduleDefinitionRepository.findByModuleType(ModuleDefinitionEntity.ModuleType.OPTIONAL)
                .stream()
                .filter(ModuleDefinitionEntity::getIsActive)
                .sorted(Comparator.comparing(ModuleDefinitionEntity::getModuleNumber))
                .toList();
    }

    /**
     * 指定レベルでモジュールが利用可能か判定する。
     * module_level_availability にレコードが無い場合は「制約なし＝利用可」とみなす。
     */
    private boolean isLevelAvailable(Long moduleId, ModuleLevelAvailabilityEntity.Level level) {
        return moduleLevelAvailabilityRepository.findByModuleIdAndLevel(moduleId, level)
                .map(ModuleLevelAvailabilityEntity::getIsAvailable)
                .orElse(true);
    }

    /**
     * モジュール詳細を取得する。
     *
     * @param id モジュールID
     * @return モジュール詳細レスポンス
     */
    @Cacheable(value = "moduleDetail", key = "#id")
    public ApiResponse<ModuleResponse> getModule(Long id) {
        ModuleDefinitionEntity module = findModuleOrThrow(id);
        return ApiResponse.of(toModuleResponse(module));
    }

    /**
     * チームの有効モジュール一覧を取得する（DEFAULTモジュール含む）。
     *
     * <p>DEFAULT モジュールは team_enabled_modules に行を持たない（常時有効のため有効化フラグ不要な設計）。
     * サイドバー（{@code BaseSidebar.vue}）はこの応答から {@code moduleSlug} の有効集合を作るため、
     * DEFAULT を含めないと該当項目が全利用者から永久に消える（SYSTEM_ADMIN は別経路で素通りするため
     * この欠落が長期間発覚しなかった）。DEFAULT は {@code isEnabled=true} 固定・{@code enabledAt=null}
     * （有効化した瞬間が存在しないため）で合成し、OPTIONAL の有効化行と結合して返す。
     *
     * @param teamId チームID
     * @return チームモジュールレスポンスリスト
     */
    @Cacheable(value = "teamModules", key = "#teamId", unless = "#result == null || #result.isEmpty()")
    public List<TeamModuleResponse> getTeamModules(Long teamId) {
        List<TeamModuleResponse> result = new ArrayList<>();
        // OPTIONAL: 有効化行（team_enabled_modules）から従来どおり反映
        Set<Long> seenModuleIds = new HashSet<>();
        teamEnabledModuleRepository.findByTeamId(teamId).stream()
                .map(tem -> {
                    ModuleDefinitionEntity module = moduleDefinitionRepository.findById(tem.getModuleId())
                            .orElse(null);
                    if (module == null || !Boolean.TRUE.equals(module.getIsActive())) {
                        return null;
                    }
                    seenModuleIds.add(module.getId());
                    return new TeamModuleResponse(
                            module.getId(),
                            module.getName(),
                            module.getSlug(),
                            tem.getIsEnabled(),
                            tem.getEnabledAt(),
                            tem.getTrialExpiresAt());
                })
                .filter(r -> r != null)
                .forEach(result::add);

        // DEFAULT: 有効化行を持たないため moduleDefinitions から直接合成し、常に isEnabled=true とする。
        // 万一 DEFAULT にも有効化行が存在する環境があっても seenModuleIds で重複を防ぐ。
        moduleDefinitionRepository.findByModuleType(ModuleDefinitionEntity.ModuleType.DEFAULT).stream()
                .filter(ModuleDefinitionEntity::getIsActive)
                .filter(module -> !seenModuleIds.contains(module.getId()))
                .map(module -> new TeamModuleResponse(
                        module.getId(),
                        module.getName(),
                        module.getSlug(),
                        true,
                        null,
                        null))
                .forEach(result::add);

        // issue #2544 B 群: Stream#toList() の実体は java.util.ImmutableCollections$ListN であり、
        // RedisConfig の activateDefaultTyping(EVERYTHING) が埋め込む具象型 ID から復元できない
        // （既定コンストラクタが無い）。復元失敗は fail-open で WARN に握り潰され、
        // 「毎回ミスするだけの効かないキャッシュ」に静かに戻る。可変の ArrayList を返すこと（担保済み）。
        return result;
    }

    /**
     * チームのモジュール有効/無効を切り替える。
     * 無料上限10チェック、有料プランチェック、レベルチェックを実施する。
     *
     * @param teamId  チームID
     * @param request トグルリクエスト
     * @param userId  操作ユーザーID
     */
    @Transactional
    @CacheEvict(value = "teamModules", key = "#teamId")
    public void toggleTeamModule(Long teamId, ToggleModuleRequest request, Long userId) {
        // 同じチームの切替・テンプレート適用を直列化してから数える（陣 A4-7 T1・陣立て書 §2-2-5）
        teamRowLockPort.lockForModuleChange(teamId);
        ModuleDefinitionEntity module = findModuleOrThrow(request.getModuleId());
        // 閉鎖中の範囲外は有効化・無効化とも 403（裁可 Q4 (a)）。レベル・有料・上限より先に判定する
        moduleScopeView.requireToggleAllowed(module.getSlug());

        // レベルチェック（TEAMレベルで利用可能か）
        moduleLevelAvailabilityRepository.findByModuleIdAndLevel(
                module.getId(), ModuleLevelAvailabilityEntity.Level.TEAM)
                .ifPresent(availability -> {
                    if (!availability.getIsAvailable()) {
                        throw new BusinessException(TemplateErrorCode.TMPL_005);
                    }
                });

        if (request.isEnabled()) {
            // 有料プランチェック（F20.1: 有料判定を isEntitled に置換・TMPL_004 は不変で維持し FE 後方互換を保つ）。
            // 既存有料チームは後方互換ブリッジ（team_subscriptions ACTIVE → FULL 契約 → plan_features 全キー）で
            // premium entitlement を保持するため機能は失われない。
            if (module.getRequiresPaidPlan() && !entitlementQueryService.isEntitled(
                    EntitlementScopeKind.TEAM, teamId, FeatureKeys.TEMPLATE_PREMIUM_MODULES)) {
                throw new BusinessException(TemplateErrorCode.TMPL_004);
            }

            // 無料上限チェック。
            // グランドファザリング行（is_grandfathered=1）は既得機能として上限カウントから除外する
            // （既存テナントが既得機能で無料枠を消費し新規有効化できなくなる事故の根治）。
            long enabledCount = countLimitedTeamModules(teamId);
            if (enabledCount >= FREE_PLAN_MODULE_LIMIT) {
                throw new BusinessException(TemplateErrorCode.TMPL_003);
            }
        }

        TeamEnabledModuleEntity existing = teamEnabledModuleRepository
                .findByTeamIdAndModuleId(teamId, request.getModuleId())
                .orElse(null);

        if (existing != null) {
            LocalDateTime now = LocalDateTime.now();
            existing.applyToggle(
                    request.isEnabled(),
                    request.isEnabled() ? now : existing.getEnabledAt(),
                    !request.isEnabled() ? now : null,
                    userId);
            teamEnabledModuleRepository.save(existing);
        } else {
            LocalDateTime now = LocalDateTime.now();
            TeamEnabledModuleEntity newEntity = TeamEnabledModuleEntity.builder()
                    .teamId(teamId)
                    .moduleId(request.getModuleId())
                    .isEnabled(request.isEnabled())
                    .enabledAt(request.isEnabled() ? now : null)
                    .enabledBy(userId)
                    .trialUsed(false)
                    .trialExpiresAt(module.getTrialDays() != null && module.getTrialDays() > 0
                            ? now.plusDays(module.getTrialDays()) : null)
                    .build();
            teamEnabledModuleRepository.save(newEntity);
        }

        log.info("モジュール切替完了: teamId={}, moduleId={}, enabled={}", teamId, request.getModuleId(), request.isEnabled());
    }

    /**
     * テンプレートの推奨モジュールをチームに自動適用する。
     *
     * <p>追加する候補を先に確定してから、全体を検査して保存する（陣 A4-7 T1・陣立て書 §2-2-6）。</p>
     * <ol>
     *   <li>候補: テンプレートの構成のうち、有効な OPTIONAL で、チームに有効化行がまだ無いもの（DEFAULT・無効化済みは除く）。閉鎖中は範囲内だけ（範囲外・表に無い slug はスキップ）。
     *       チームレベルで利用できないもの（{@code module_level_availability}）はスキップする。</li>
     *   <li>有料の資格が無いのに有料の候補があれば {@code TMPL_004}、有効件数（grandfather を除く）に候補を足すと上限 10 を
     *       超えるなら {@code TMPL_003}。どちらも全体を拒否し、1 件も保存しない。</li>
     *   <li>保存中の DB 例外は全件 rollback（本メソッドのトランザクション）。</li>
     * </ol>
     * <p>件数の数えと保存の間に同じチームの切替・適用が割り込まないよう、最初にチーム行をロックする（§2-2-5）。</p>
     * <p>SQL の予算（挿入を除く。候補数・有料候補数に比例しない）: 本体は 8 本以下（チーム行のロック・テンプレート・
     * 有効化行・構成・定義・レベルの利用可否を各 1 回）。有料の候補があるときだけ、資格判定
     * {@code EntitlementQueryService#isEntitled} を<b>1 回</b>呼び、冷えたキャッシュで 5 本以下を足す
     * （F01.3 §6-1。試験 {@code ModuleApplyTemplateClosureIT}）。</p>
     *
     * @param teamId     チームID
     * @param templateId テンプレートID
     * @param userId     操作ユーザーID
     */
    @Transactional
    @CacheEvict(value = "teamModules", key = "#teamId")
    public void applyTemplate(Long teamId, Long templateId, Long userId) {
        teamRowLockPort.lockForModuleChange(teamId);
        teamTemplateRepository.findById(templateId)
                .orElseThrow(() -> new BusinessException(TemplateErrorCode.TMPL_001));

        // チームの有効化行は 1 回だけ読み、候補の確定（既存行の除外）と上限の数えの両方に使う（同じ取引・チーム行のロック下）。
        List<TeamEnabledModuleEntity> teamRows = teamEnabledModuleRepository.findByTeamId(teamId);
        List<ModuleDefinitionEntity> candidates = applicableCandidates(teamRows, templateId);

        boolean needsPremium = candidates.stream().anyMatch(m -> Boolean.TRUE.equals(m.getRequiresPaidPlan()));
        if (needsPremium && !entitlementQueryService.isEntitled(
                EntitlementScopeKind.TEAM, teamId, FeatureKeys.TEMPLATE_PREMIUM_MODULES)) {
            throw new BusinessException(TemplateErrorCode.TMPL_004);
        }
        if (countLimited(teamRows) + candidates.size() > FREE_PLAN_MODULE_LIMIT) {
            throw new BusinessException(TemplateErrorCode.TMPL_003);
        }

        LocalDateTime now = LocalDateTime.now();
        for (ModuleDefinitionEntity module : candidates) {
            TeamEnabledModuleEntity newEntity = TeamEnabledModuleEntity.builder()
                    .teamId(teamId)
                    .moduleId(module.getId())
                    .isEnabled(true)
                    .enabledAt(now)
                    .enabledBy(userId)
                    .trialUsed(false)
                    .trialExpiresAt(module.getTrialDays() != null && module.getTrialDays() > 0
                            ? now.plusDays(module.getTrialDays()) : null)
                    .build();
            teamEnabledModuleRepository.save(newEntity);
        }

        log.info("テンプレート適用完了: teamId={}, templateId={}, added={}", teamId, templateId, candidates.size());
    }

    /**
     * テンプレート適用で追加する候補（構成の順）。有効化行が既にあるもの・定義が無いもの・閉鎖中の範囲外・
     * チームレベルで利用できないものを除く。
     */
    private List<ModuleDefinitionEntity> applicableCandidates(List<TeamEnabledModuleEntity> teamRows, Long templateId) {
        Set<Long> existing = teamRows.stream()
                .map(TeamEnabledModuleEntity::getModuleId)
                .collect(Collectors.toSet());
        // 構成の登録順（id 昇順）。候補と挿入の順を一意にする。
        List<Long> moduleIds = templateModuleRepository.findByTemplateIdOrderByIdAsc(templateId).stream()
                .map(TemplateModuleEntity::getModuleId)
                .filter(id -> !existing.contains(id))
                .distinct()
                .toList();
        if (moduleIds.isEmpty()) {
            return List.of();
        }
        Map<Long, ModuleDefinitionEntity> definitions = moduleDefinitionRepository.findAllById(moduleIds).stream()
                .collect(Collectors.toMap(ModuleDefinitionEntity::getId, Function.identity()));
        boolean closed = moduleScopeView.isClosed();
        // チームレベルの利用可否は候補全体を 1 本で読む（チーム行の排他ロック中なので、候補ごとの問い合わせで待ちを延ばさない）。
        // 登録の無いモジュールは isLevelAvailable と同じく「利用可」。is_available が false の行だけを除く。
        Set<Long> levelUnavailable = moduleLevelAvailabilityRepository
                .findByModuleIdInAndLevel(moduleIds, ModuleLevelAvailabilityEntity.Level.TEAM).stream()
                .filter(row -> Boolean.FALSE.equals(row.getIsAvailable()))
                .map(ModuleLevelAvailabilityEntity::getModuleId)
                .collect(Collectors.toSet());
        return moduleIds.stream()
                .map(definitions::get)
                .filter(m -> m != null)
                // 利用を開始できるのは有効な OPTIONAL だけ（DEFAULT は全チーム常時有効で有効化行を持たない。F01.3 template_modules の備考。
                // 無効化済みの定義は有効化できない）。資格判定・上限判定・保存は、すべてこの候補で行う。
                .filter(m -> m.getModuleType() == ModuleDefinitionEntity.ModuleType.OPTIONAL)
                .filter(m -> Boolean.TRUE.equals(m.getIsActive()))
                .filter(m -> !closed || ModuleExtendedScope.isInScope(m.getSlug()))
                .filter(m -> !levelUnavailable.contains(m.getId()))
                .toList();
    }

    /** 上限の対象になるチームの有効件数（有効かつ grandfather でない行）。表示の X と同じ定義。 */
    private long countLimitedTeamModules(Long teamId) {
        return countLimited(teamEnabledModuleRepository.findByTeamId(teamId));
    }

    private static long countLimited(List<TeamEnabledModuleEntity> teamRows) {
        return teamRows.stream()
                .filter(row -> Boolean.TRUE.equals(row.getIsEnabled()))
                .filter(row -> !Boolean.TRUE.equals(row.getIsGrandfathered()))
                .count();
    }

    /**
     * 指定スコープでモジュールが有効かどうかを判定する。
     * DEFAULT モジュールは常に有効。OPTIONAL モジュールはチーム単位で有効化状態を確認する。
     *
     * @param moduleSlug モジュールスラッグ
     * @param teamId     チームID（OPTIONALモジュールの判定に使用）
     * @return 有効な場合 true
     */
    public boolean isModuleEnabledForTeam(String moduleSlug, Long teamId) {
        ModuleDefinitionEntity module = moduleDefinitionRepository.findBySlug(moduleSlug).orElse(null);
        if (module == null || !module.getIsActive()) {
            return false;
        }
        // デフォルト機能は常に有効
        if (module.getModuleType() == ModuleDefinitionEntity.ModuleType.DEFAULT) {
            return true;
        }
        // 選択式モジュールはチーム有効化状態を確認
        return teamEnabledModuleRepository.findByTeamIdAndModuleId(teamId, module.getId())
                .map(TeamEnabledModuleEntity::getIsEnabled)
                .orElse(false);
    }

    /**
     * 複数チームについて {@link #isModuleEnabledForTeam} を一括判定する（N+1 解消用）。
     *
     * <p>判定規則は {@link #isModuleEnabledForTeam} と同一（モジュール不在・非アクティブは全チーム false、
     * DEFAULT は全チーム true、OPTIONAL はチームの有効化行の {@code isEnabled}、行が無ければ false）。
     * モジュール定義 1 クエリ + 有効化行 1 クエリで、チーム数に依存しない。</p>
     *
     * @param moduleSlug モジュールスラッグ
     * @param teamIds    チーム ID 群（空なら空 Map を返す）
     * @return チーム ID → 有効か。入力の全チーム ID をキーに持つ
     */
    public Map<Long, Boolean> isModuleEnabledForTeams(String moduleSlug, java.util.Collection<Long> teamIds) {
        Map<Long, Boolean> result = new java.util.LinkedHashMap<>();
        if (teamIds.isEmpty()) {
            return result;
        }
        ModuleDefinitionEntity module = moduleDefinitionRepository.findBySlug(moduleSlug).orElse(null);
        if (module == null || !module.getIsActive()) {
            teamIds.forEach(id -> result.put(id, false));
            return result;
        }
        if (module.getModuleType() == ModuleDefinitionEntity.ModuleType.DEFAULT) {
            teamIds.forEach(id -> result.put(id, true));
            return result;
        }
        Map<Long, Boolean> enabledByTeam = teamEnabledModuleRepository
                .findByTeamIdInAndModuleId(teamIds, module.getId()).stream()
                .collect(Collectors.toMap(TeamEnabledModuleEntity::getTeamId,
                        TeamEnabledModuleEntity::getIsEnabled, (a, b) -> a));
        teamIds.forEach(id -> result.put(id, Boolean.TRUE.equals(enabledByTeam.get(id))));
        return result;
    }

    /**
     * モジュール無効理由を返す。有効な場合は null。
     *
     * @param moduleSlug モジュールスラッグ
     * @param teamId     チームID
     * @return 無効理由（null = 有効）
     */
    public String getModuleDisabledReason(String moduleSlug, Long teamId) {
        ModuleDefinitionEntity module = moduleDefinitionRepository.findBySlug(moduleSlug).orElse(null);
        if (module == null) {
            return "モジュールが存在しません";
        }
        if (!module.getIsActive()) {
            return "モジュールが無効化されています";
        }
        if (module.getModuleType() == ModuleDefinitionEntity.ModuleType.DEFAULT) {
            return null;
        }
        return teamEnabledModuleRepository.findByTeamIdAndModuleId(teamId, module.getId())
                .map(tem -> tem.getIsEnabled() ? null : "このチームでは未有効化です")
                .orElse("このチームでは未有効化です");
    }

    // ========================================
    // 組織スコープ（組織モジュール管理）
    // ========================================

    /**
     * 組織の有効モジュール一覧を返す（DEFAULTモジュール含む）。
     *
     * <p>DEFAULT モジュールは organization_enabled_modules に行を持たない（常時有効のため有効化
     * フラグ不要な設計）。サイドバー（{@code BaseSidebar.vue}）はこの応答から {@code moduleSlug} の
     * 有効集合を作るため、DEFAULT を含めないと該当項目が全利用者から永久に消える（SYSTEM_ADMIN は
     * 別経路で素通りするためこの欠落が長期間発覚しなかった）。DEFAULT は {@code isEnabled=true} 固定・
     * {@code enabledAt=null}（有効化した瞬間が存在しないため）で合成し、OPTIONAL の有効化行と結合して返す。
     *
     * @param orgId 組織ID
     * @return 組織モジュールレスポンスリスト
     */
    @Cacheable(value = "orgModules", key = "#orgId")
    public List<OrgModuleResponse> getOrganizationModules(Long orgId) {
        List<OrgModuleResponse> result = new ArrayList<>();
        Set<Long> seenModuleIds = new HashSet<>();
        // OPTIONAL: 有効化行（organization_enabled_modules）から従来どおり反映
        organizationEnabledModuleRepository.findByOrganizationId(orgId).stream()
                .map(oem -> {
                    ModuleDefinitionEntity module = moduleDefinitionRepository.findById(oem.getModuleId())
                            .orElse(null);
                    if (module == null || !Boolean.TRUE.equals(module.getIsActive())) {
                        return null;
                    }
                    seenModuleIds.add(module.getId());
                    return new OrgModuleResponse(
                            module.getId(),
                            module.getName(),
                            module.getSlug(),
                            oem.getIsEnabled(),
                            oem.getEnabledAt());
                })
                .filter(r -> r != null)
                .forEach(result::add);

        // DEFAULT: 有効化行を持たないため moduleDefinitions から直接合成し、常に isEnabled=true とする。
        // 万一 DEFAULT にも有効化行が存在する環境があっても seenModuleIds で重複を防ぐ。
        moduleDefinitionRepository.findByModuleType(ModuleDefinitionEntity.ModuleType.DEFAULT).stream()
                .filter(ModuleDefinitionEntity::getIsActive)
                .filter(module -> !seenModuleIds.contains(module.getId()))
                .map(module -> new OrgModuleResponse(
                        module.getId(),
                        module.getName(),
                        module.getSlug(),
                        true,
                        null))
                .forEach(result::add);

        // issue #2544 B 群: Stream#toList() の実体は java.util.ImmutableCollections$ListN であり、
        // RedisConfig の activateDefaultTyping(EVERYTHING) が埋め込む具象型 ID から復元できない
        // （既定コンストラクタが無い）。復元失敗は fail-open で WARN に握り潰され、
        // 「毎回ミスするだけの効かないキャッシュ」に静かに戻る。可変の ArrayList を返すこと（担保済み）。
        return result;
    }

    /**
     * 組織のモジュール有効/無効を切り替える。
     * DEFAULTモジュールは切替不可（TMPL_006）。
     * ORGANIZATIONスコープで is_available=0 のモジュールは切替不可（TMPL_005）。
     * 無料プラン上限: 有効OPTIONALモジュールが10個に達している場合は切替不可（TMPL_003）。
     *
     * @param orgId   組織ID
     * @param request トグルリクエスト
     * @param userId  操作ユーザーID
     */
    @Transactional
    @CacheEvict(value = "orgModules", key = "#orgId")
    public void toggleOrganizationModule(Long orgId, ToggleModuleRequest request, Long userId) {
        // 同じ組織の切替を直列化してから数える（陣 A4-7 T1・陣立て書 §2-2-5）
        organizationRowLockPort.lockForModuleChange(orgId);
        ModuleDefinitionEntity module = findModuleOrThrow(request.getModuleId());
        // 閉鎖中の範囲外は有効化・無効化とも 403（裁可 Q4 (a)）。DEFAULT・レベル・有料・上限より先に判定する
        moduleScopeView.requireToggleAllowed(module.getSlug());

        // DEFAULTモジュールは設定変更不可
        if (module.getModuleType() == ModuleDefinitionEntity.ModuleType.DEFAULT) {
            throw new BusinessException(TemplateErrorCode.TMPL_006);
        }

        // レベルチェック（ORGANIZATIONレベルで利用可能か）
        moduleLevelAvailabilityRepository.findByModuleIdAndLevel(
                module.getId(), ModuleLevelAvailabilityEntity.Level.ORGANIZATION)
                .ifPresent(availability -> {
                    if (!availability.getIsAvailable()) {
                        throw new BusinessException(TemplateErrorCode.TMPL_005);
                    }
                });

        if (request.isEnabled()) {
            // 有料プランチェック（チーム側 toggleTeamModule と対称・穴の根治）。
            // 有料モジュールは premium entitlement（scope=ORG）を保持していなければ有効化不可。
            // scope は組織なので EntitlementScopeKind.ORG + orgId を渡す（チーム側は TEAM + teamId）。
            if (module.getRequiresPaidPlan() && !entitlementQueryService.isEntitled(
                    EntitlementScopeKind.ORG, orgId, FeatureKeys.TEMPLATE_PREMIUM_MODULES)) {
                throw new BusinessException(TemplateErrorCode.TMPL_004);
            }

            // 無料上限チェック。
            // グランドファザリング行（is_grandfathered=1）は既得機能として上限カウントから除外する
            // （既存テナントが既得機能で無料枠を消費し新規有効化できなくなる事故の根治）。
            long enabledCount = organizationEnabledModuleRepository
                    .countByOrganizationIdAndIsEnabledTrueAndIsGrandfatheredFalse(orgId);
            if (enabledCount >= FREE_PLAN_MODULE_LIMIT) {
                throw new BusinessException(TemplateErrorCode.TMPL_003);
            }
        }

        OrganizationEnabledModuleEntity existing = organizationEnabledModuleRepository
                .findByOrganizationIdAndModuleId(orgId, request.getModuleId())
                .orElse(null);

        LocalDateTime now = LocalDateTime.now();
        if (existing != null) {
            existing.applyToggle(
                    request.isEnabled(),
                    request.isEnabled() ? now : existing.getEnabledAt(),
                    !request.isEnabled() ? now : null,
                    userId);
            organizationEnabledModuleRepository.save(existing);
        } else {
            OrganizationEnabledModuleEntity newEntity = OrganizationEnabledModuleEntity.builder()
                    .organizationId(orgId)
                    .moduleId(request.getModuleId())
                    .isEnabled(request.isEnabled())
                    .enabledAt(request.isEnabled() ? now : null)
                    .enabledBy(userId)
                    .build();
            organizationEnabledModuleRepository.save(newEntity);
        }

        log.info("組織モジュール切替完了: orgId={}, moduleId={}, enabled={}", orgId, request.getModuleId(), request.isEnabled());
    }

    /**
     * 指定組織でモジュールが有効かどうかを判定する（サイドバー表示制御用）。
     * DEFAULT型は常にtrue。OPTIONAL型はorganization_enabled_modulesを参照する。
     *
     * @param moduleSlug モジュールスラッグ
     * @param orgId      組織ID
     * @return 有効な場合 true
     */
    public boolean isModuleEnabledForOrg(String moduleSlug, Long orgId) {
        ModuleDefinitionEntity module = moduleDefinitionRepository.findBySlug(moduleSlug).orElse(null);
        if (module == null || !module.getIsActive()) {
            return false;
        }
        // DEFAULTモジュールは常に有効
        if (module.getModuleType() == ModuleDefinitionEntity.ModuleType.DEFAULT) {
            return true;
        }
        // 選択式モジュールは組織有効化状態を確認
        return organizationEnabledModuleRepository
                .findByOrganizationIdAndModuleId(orgId, module.getId())
                .map(OrganizationEnabledModuleEntity::getIsEnabled)
                .orElse(false);
    }

    // ========================================
    // ヘルパー（private）
    // ========================================

    private ModuleDefinitionEntity findModuleOrThrow(Long id) {
        return moduleDefinitionRepository.findById(id)
                .orElseThrow(() -> new BusinessException(TemplateErrorCode.TMPL_002));
    }

    private ModuleResponse toModuleResponse(ModuleDefinitionEntity module) {
        List<LevelAvailabilityResponse> levels = moduleLevelAvailabilityRepository
                .findByModuleId(module.getId()).stream()
                .map(la -> new LevelAvailabilityResponse(
                        la.getLevel().name(), la.getIsAvailable(), la.getNote()))
                // issue #2544 B 群: 本ヘルパーの戻り値は moduleCatalog / moduleDetail キャッシュの
                // 内側に入る。ImmutableCollections$ListN は復元できないため可変 ArrayList にする。
                .collect(Collectors.toCollection(ArrayList::new));

        List<ModuleSummaryResponse> recs = moduleRecommendationRepository
                .findByModuleId(module.getId()).stream()
                .map(rec -> moduleDefinitionRepository.findById(rec.getRecommendedModuleId()).orElse(null))
                .filter(m -> m != null)
                .map(m -> new ModuleSummaryResponse(
                        m.getId(), m.getName(), m.getSlug(), m.getModuleType().name()))
                // issue #2544 B 群: 同上（moduleCatalog は外側と要素内で二重に壊れていた）。
                .collect(Collectors.toCollection(ArrayList::new));

        return new ModuleResponse(
                module.getId(),
                module.getName(),
                module.getSlug(),
                module.getDescription(),
                module.getModuleType().name(),
                module.getModuleNumber(),
                module.getRequiresPaidPlan(),
                module.getTrialDays(),
                module.getIsActive(),
                levels,
                recs);
    }
}
