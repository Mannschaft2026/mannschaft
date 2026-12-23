package com.mannschaft.app.template.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeView;
import com.mannschaft.app.common.featuregate.ExtendedScopeView.Mode;
import com.mannschaft.app.common.featuregate.FeatureGateErrorCode;
import com.mannschaft.app.template.ModuleExtendedScope;
import com.mannschaft.app.template.dto.ModuleResponse;
import com.mannschaft.app.template.dto.ModuleSummaryResponse;
import com.mannschaft.app.template.dto.OrgModuleCatalogResponse;
import com.mannschaft.app.template.dto.OrgModuleResponse;
import com.mannschaft.app.template.dto.TeamModuleCatalogResponse;
import com.mannschaft.app.template.dto.TeamModuleResponse;
import com.mannschaft.app.template.dto.TemplateResponse;
import com.mannschaft.app.template.dto.TemplateSummaryResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Function;

/**
 * モジュール・テンプレートの読み取り結果から、閉鎖中は範囲外のモジュールを除く（陣 A4-7 T1。陣立て書 §2-2）。
 *
 * <p>Controller がキャッシュ済みの結果（{@code @Cacheable} の戻り値）を受け取ってから、{@link ExtendedScopeView#current()} で
 * 確定した表示版に従って絞る。<b>キャッシュの中では開閉を読まない</b>ので、7 つのキャッシュを温めたまま開閉しても直後から追従する。
 * test プロファイルのキャッシュはシリアライズを通らず同じインスタンスを返すため、受け取ったオブジェクトは変えずに新しく組み立てる。</p>
 *
 * <ul>
 *   <li>一覧（{@code /modules}・{@code /modules/catalog} の {@code modules}・{@code /api/v1/modules}・テンプレートの 3 本・旧 GET）:
 *       閉鎖中は範囲外と表に無い slug を除く。推奨（{@code recommendations}）も同じ。開放中はそのまま返す。</li>
 *   <li>カタログの {@code enabledCount}・{@code planLimit} は変えない（裁可 Q5。非表示の分も数え、上限を消費する）。</li>
 *   <li>テンプレート一覧の {@code moduleCount} は、絞った後の件数。</li>
 *   <li>単件の {@code GET /api/v1/modules/{id}} が範囲外なら 403 {@code FEATURE_GATE_001}（裁可）。</li>
 *   <li>切替の閉鎖判定（{@link #requireToggleAllowed}）: 範囲外は有効化・無効化とも 403 {@code FEATURE_GATE_001}（裁可 Q4 (a)）。</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
public class ModuleScopeView {

    private final ExtendedScopeView extendedScopeView;

    /** チームの有効モジュール一覧（DEFAULT の合成を含む）。 */
    public List<TeamModuleResponse> teamModules(List<TeamModuleResponse> modules) {
        return filter(modules, TeamModuleResponse::getModuleSlug);
    }

    /** 組織の有効モジュール一覧（DEFAULT の合成を含む）。 */
    public List<OrgModuleResponse> organizationModules(List<OrgModuleResponse> modules) {
        return filter(modules, OrgModuleResponse::getModuleSlug);
    }

    /** チームのカタログ。絞るのは {@code modules} だけで、件数と上限は変えない。 */
    public TeamModuleCatalogResponse teamCatalog(TeamModuleCatalogResponse catalog) {
        if (isOpen()) {
            return catalog;
        }
        return TeamModuleCatalogResponse.builder()
                .planLimit(catalog.getPlanLimit())
                .enabledCount(catalog.getEnabledCount())
                .hasPaidPlan(catalog.getHasPaidPlan())
                .modules(filter(catalog.getModules(), item -> item.getSlug()))
                .build();
    }

    /** 組織のカタログ。絞るのは {@code modules} だけで、件数と上限は変えない。 */
    public OrgModuleCatalogResponse organizationCatalog(OrgModuleCatalogResponse catalog) {
        if (isOpen()) {
            return catalog;
        }
        return OrgModuleCatalogResponse.builder()
                .planLimit(catalog.getPlanLimit())
                .enabledCount(catalog.getEnabledCount())
                .hasPaidPlan(catalog.getHasPaidPlan())
                .modules(filter(catalog.getModules(), item -> item.getSlug()))
                .build();
    }

    /** 選択式モジュールのカタログ（{@code GET /api/v1/modules}）。推奨からも範囲外を除く。 */
    public List<ModuleResponse> moduleCatalog(List<ModuleResponse> modules) {
        if (isOpen()) {
            return modules;
        }
        return modules.stream()
                .filter(m -> visible(m.getSlug()))
                .map(this::withVisibleRecommendations)
                .toList();
    }

    /** モジュールの単件（{@code GET /api/v1/modules/{id}}）。閉鎖中の範囲外は 403。推奨からも範囲外を除く。 */
    public ModuleResponse module(ModuleResponse module) {
        if (isOpen()) {
            return module;
        }
        if (!visible(module.getSlug())) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        }
        return withVisibleRecommendations(module);
    }

    /** テンプレート一覧。{@code moduleCount} は絞った後の件数。 */
    public List<TemplateSummaryResponse> templates(List<TemplateCatalogEntry> entries) {
        Mode mode = extendedScopeView.current();
        return entries.stream()
                .map(e -> new TemplateSummaryResponse(e.getId(), e.getName(), e.getSlug(), e.getCategory(),
                        (int) e.getModuleSlugs().stream().filter(s -> ModuleExtendedScope.isVisible(s, mode)).count()))
                .toList();
    }

    /** テンプレート詳細。{@code modules} から範囲外を除く。 */
    public TemplateResponse template(TemplateResponse template) {
        if (isOpen()) {
            return template;
        }
        return new TemplateResponse(template.getId(), template.getName(), template.getSlug(), template.getDescription(),
                template.getIconUrl(), template.getCategory(), template.getIsActive(),
                templateModules(template.getModules()), template.getCreatedAt());
    }

    /** テンプレートのモジュール一覧（モジュールのサマリー）。 */
    public List<ModuleSummaryResponse> templateModules(List<ModuleSummaryResponse> modules) {
        return filter(modules, ModuleSummaryResponse::getSlug);
    }

    /**
     * 切替の閉鎖判定。閉鎖中に範囲外（表に無い slug を含む）を切り替えようとしたら、有効化・無効化とも 403
     * {@code FEATURE_GATE_001}（裁可 Q4 (a)）。認可・在籍・ID の一致・モジュールの実在の確認の後に呼ぶ（陣立て書 §2-2 の評価の順序）。
     *
     * @param slug 切り替えるモジュールの slug
     */
    public void requireToggleAllowed(String slug) {
        if (!isOpen() && !visible(slug)) {
            throw new BusinessException(FeatureGateErrorCode.FEATURE_GATE_001);
        }
    }

    /** いまの表示版で範囲外を除くか（閉鎖中か）。 */
    public boolean isClosed() {
        return !isOpen();
    }

    private ModuleResponse withVisibleRecommendations(ModuleResponse m) {
        return new ModuleResponse(m.getId(), m.getName(), m.getSlug(), m.getDescription(), m.getModuleType(),
                m.getModuleNumber(), m.getRequiresPaidPlan(), m.getTrialDays(), m.getIsActive(), m.getLevelAvailability(),
                templateModules(m.getRecommendations()));
    }

    private <T> List<T> filter(List<T> items, Function<T, String> slugOf) {
        if (isOpen() || items == null) {
            return items;
        }
        return items.stream().filter(item -> visible(slugOf.apply(item))).toList();
    }

    private boolean isOpen() {
        return extendedScopeView.current().isOpen();
    }

    private static boolean visible(String slug) {
        return ModuleExtendedScope.isInScope(slug);
    }
}
