package com.mannschaft.app.template.service;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.template.TemplateErrorCode;
import com.mannschaft.app.template.dto.ModuleSummaryResponse;
import com.mannschaft.app.template.dto.TemplateResponse;
import com.mannschaft.app.template.entity.ModuleDefinitionEntity;
import com.mannschaft.app.template.entity.TeamTemplateEntity;
import com.mannschaft.app.template.entity.TemplateModuleEntity;
import com.mannschaft.app.template.repository.ModuleDefinitionRepository;
import com.mannschaft.app.template.repository.TeamTemplateRepository;
import com.mannschaft.app.template.repository.TemplateModuleRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * テンプレート管理サービス。テンプレートの参照機能を提供する。
 *
 * <p>閉鎖中の範囲外モジュールの除去は、キャッシュの外で {@link ModuleScopeView} が行う（陣 A4-7 T1）。本クラスのキャッシュ値は
 * 開閉に依らない全件を持つ。構成とモジュール定義は一括で読み、冷えたキャッシュでも SQL 数がテンプレート数・モジュール数に比例しない
 * （一覧は 3 本: テンプレート・構成・モジュール定義）。</p>
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class TemplateService {

    /**
     * テンプレート一覧のキャッシュ名（陣 A4-7 T1 で版を分けた）。
     *
     * <p>旧名 {@code "templates"} には {@code List<TemplateSummaryResponse>} を置いていた。値の形を
     * {@link TemplateCatalogEntry} へ変えたので、同じ名前のままだと、展開の直後に Redis に残る旧形式の値
     * （RedisConfig は具象型を保存するので読み込み自体は通る）が返り、{@link ModuleScopeView#templates} が
     * {@code ClassCastException} で 500 になる（既定の TTL 30 分のあいだ）。名前を分けて、旧形式の値を読まないようにする。
     * 旧名の値は誰も読まず、TTL で消える。値の形を再び変えるときは版を上げること。TTL は従来と同じ既定値（RedisConfig）。</p>
     */
    public static final String TEMPLATE_CATALOG_CACHE = "templateCatalog:v2";

    private final TeamTemplateRepository teamTemplateRepository;
    private final TemplateModuleRepository templateModuleRepository;
    private final ModuleDefinitionRepository moduleDefinitionRepository;

    /**
     * アクティブなテンプレート一覧を、構成モジュールの slug 付きで取得する。
     * 応答の {@code moduleCount} は {@link ModuleScopeView#templates} が表示版に従って数える。
     *
     * @return テンプレート一覧のキャッシュ値
     */
    @Cacheable(value = TEMPLATE_CATALOG_CACHE)
    public List<TemplateCatalogEntry> getTemplates() {
        List<TeamTemplateEntity> templates = teamTemplateRepository.findByIsActiveTrue();
        if (templates.isEmpty()) {
            return new ArrayList<>();
        }
        Map<Long, List<TemplateModuleEntity>> modulesByTemplate = templateModuleRepository
                .findByTemplateIdIn(templates.stream().map(TeamTemplateEntity::getId)
                        .collect(Collectors.toCollection(ArrayList::new))).stream()
                .collect(Collectors.groupingBy(TemplateModuleEntity::getTemplateId));
        Map<Long, ModuleDefinitionEntity> definitions = definitionsOf(
                modulesByTemplate.values().stream().flatMap(List::stream)
                        .collect(Collectors.toCollection(ArrayList::new)));
        return templates.stream()
                .map(template -> new TemplateCatalogEntry(
                        template.getId(),
                        template.getName(),
                        template.getSlug(),
                        template.getCategory(),
                        modulesByTemplate.getOrDefault(template.getId(), new ArrayList<>()).stream()
                                .map(tm -> definitions.get(tm.getModuleId()))
                                .filter(m -> m != null)
                                .map(ModuleDefinitionEntity::getSlug)
                                // issue #2544 B 群: キャッシュ値の内側。ImmutableCollections$ListN は復元できない。
                                .collect(Collectors.toCollection(ArrayList::new))))
                // issue #2544 B 群: Stream#toList() の実体は java.util.ImmutableCollections$ListN であり、
                // RedisConfig の activateDefaultTyping(EVERYTHING) が埋め込む具象型 ID から復元できない
                // （既定コンストラクタが無い）。復元失敗は fail-open で WARN に握り潰され、
                // 「毎回ミスするだけの効かないキャッシュ」に静かに戻る。可変の ArrayList に集めること。
                .collect(Collectors.toCollection(ArrayList::new));
    }

    /**
     * テンプレート詳細を取得する。
     *
     * @param id テンプレートID
     * @return テンプレート詳細レスポンス
     */
    @Cacheable(value = "templateDetail", key = "#id")
    public ApiResponse<TemplateResponse> getTemplate(Long id) {
        TeamTemplateEntity template = findTemplateOrThrow(id);
        List<ModuleSummaryResponse> modules = getModuleSummaries(id);
        return ApiResponse.of(toResponse(template, modules));
    }

    /**
     * テンプレートに紐付くモジュール一覧を取得する。
     *
     * @param id テンプレートID
     * @return モジュールサマリーリスト
     */
    @Cacheable(value = "templateModules", key = "#id")
    public List<ModuleSummaryResponse> getTemplateModules(Long id) {
        findTemplateOrThrow(id);
        return getModuleSummaries(id);
    }

    // ========================================
    // ヘルパー（private）
    // ========================================

    private TeamTemplateEntity findTemplateOrThrow(Long id) {
        return teamTemplateRepository.findById(id)
                .orElseThrow(() -> new BusinessException(TemplateErrorCode.TMPL_001));
    }

    /** 構成の行が指すモジュール定義を 1 回で読む（モジュールごとの {@code findById} をしない）。 */
    private Map<Long, ModuleDefinitionEntity> definitionsOf(List<TemplateModuleEntity> templateModules) {
        // issue #2544: キャッシュ値を組む経路の中なので、不変コレクション（toList・List.of・Map.of）を作らない（番人の判定は経路全体）。
        List<Long> moduleIds = templateModules.stream().map(TemplateModuleEntity::getModuleId).distinct()
                .collect(Collectors.toCollection(ArrayList::new));
        if (moduleIds.isEmpty()) {
            return new HashMap<>();
        }
        return moduleDefinitionRepository.findAllById(moduleIds).stream()
                .collect(Collectors.toMap(ModuleDefinitionEntity::getId, Function.identity()));
    }

    private List<ModuleSummaryResponse> getModuleSummaries(Long templateId) {
        List<TemplateModuleEntity> templateModules = templateModuleRepository.findByTemplateId(templateId);
        Map<Long, ModuleDefinitionEntity> definitions = definitionsOf(templateModules);
        return templateModules.stream()
                .map(tm -> definitions.get(tm.getModuleId()))
                .filter(m -> m != null)
                .map(m -> new ModuleSummaryResponse(
                        m.getId(), m.getName(), m.getSlug(), m.getModuleType().name()))
                // issue #2544 B 群: 本ヘルパーの戻り値は templateDetail / templateModules の
                // 両キャッシュに載る（前者は ApiResponse の内側）。ImmutableCollections$ListN では復元できない。
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private TemplateResponse toResponse(TeamTemplateEntity template, List<ModuleSummaryResponse> modules) {
        return new TemplateResponse(
                template.getId(),
                template.getName(),
                template.getSlug(),
                template.getDescription(),
                template.getIconUrl(),
                template.getCategory(),
                template.getIsActive(),
                modules,
                template.getCreatedAt());
    }
}
