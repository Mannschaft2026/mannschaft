package com.mannschaft.app.template;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.template.dto.ModuleResponse;
import com.mannschaft.app.template.dto.ModuleSummaryResponse;
import com.mannschaft.app.template.dto.TeamModuleCatalogItem;
import com.mannschaft.app.template.dto.TeamModuleCatalogResponse;
import com.mannschaft.app.template.dto.TeamModuleResponse;
import com.mannschaft.app.template.service.ModuleScopeView;
import com.mannschaft.app.template.service.TemplateCatalogEntry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.context.request.RequestContextHolder;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * {@link ModuleScopeView} の単体試験（陣 A4-7 T1）。キャッシュ済みの値を変えずに絞ること、件数と上限を変えないこと。
 */
@DisplayName("ModuleScopeView: キャッシュの外での範囲外の除去（A4-7 T1）")
class ModuleScopeViewTest {

    private final ModuleScopeView closed = ModuleScopeViewTestSupport.closed();
    private final ModuleScopeView open = ModuleScopeViewTestSupport.open();

    /**
     * 先行テストがスレッドに残した HTTP 要求を捨てる。単体構成の MockMvc は要求を残すことがあり、残っていると
     * {@code ExtendedScopeView} が先に評価した表示版（閉鎖中）を要求属性に保存して、開放中の検査にも使い回す。
     */
    @BeforeEach
    void 残った要求を捨てる() {
        RequestContextHolder.resetRequestAttributes();
    }

    private static TeamModuleCatalogItem item(long id, String slug) {
        return TeamModuleCatalogItem.builder().moduleId(id).slug(slug).name(slug).isEnabled(true).build();
    }

    @Test
    @DisplayName("閉鎖中のカタログは modules だけを絞り、enabledCount・planLimit・hasPaidPlan は変えない。元の値は変えない")
    void カタログは件数を変えない() {
        List<TeamModuleCatalogItem> items = new ArrayList<>(List.of(item(1, "gallery"), item(2, "shift"), item(3, "x")));
        TeamModuleCatalogResponse cached = TeamModuleCatalogResponse.builder()
                .planLimit(10).enabledCount(3).hasPaidPlan(true).modules(items).build();

        TeamModuleCatalogResponse result = closed.teamCatalog(cached);

        assertThat(result.getModules()).extracting(TeamModuleCatalogItem::getSlug).containsExactly("gallery");
        assertThat(result.getEnabledCount()).isEqualTo(3);
        assertThat(result.getPlanLimit()).isEqualTo(10);
        assertThat(result.getHasPaidPlan()).isTrue();
        assertThat(cached.getModules()).as("キャッシュの値は変えない").hasSize(3);
        assertThat(open.teamCatalog(cached)).isSameAs(cached);
    }

    @Test
    @DisplayName("閉鎖中の一覧は範囲外と表に無い slug を除く。開放中はそのまま")
    void 一覧の絞り込み() {
        List<TeamModuleResponse> cached = List.of(
                new TeamModuleResponse(1L, "g", "gallery", true, null, null),
                new TeamModuleResponse(2L, "f", "file_sharing", true, null, null),
                new TeamModuleResponse(3L, "u", null, true, null, null));
        assertThat(closed.teamModules(cached)).extracting(TeamModuleResponse::getModuleSlug).containsExactly("gallery");
        assertThat(open.teamModules(cached)).isSameAs(cached);
    }

    @Test
    @DisplayName("閉鎖中の単件は範囲外なら 403 FEATURE_GATE_001。範囲内は推奨から範囲外を除く")
    void 単件() {
        ModuleResponse shift = new ModuleResponse(2L, "s", "shift", null, "OPTIONAL", 35, false, 14, true,
                new ArrayList<>(), new ArrayList<>());
        assertThatThrownBy(() -> closed.module(shift)).isInstanceOf(BusinessException.class)
                .satisfies(e -> assertThat(((BusinessException) e).getErrorCode().getCode()).isEqualTo("FEATURE_GATE_001"));
        ModuleResponse gallery = new ModuleResponse(1L, "g", "gallery", null, "OPTIONAL", 34, false, 14, true,
                new ArrayList<>(), new ArrayList<>(List.of(new ModuleSummaryResponse(2L, "s", "shift", "OPTIONAL"),
                        new ModuleSummaryResponse(3L, "c", "contact", "OPTIONAL"))));
        assertThat(closed.module(gallery).getRecommendations()).extracting(ModuleSummaryResponse::getSlug)
                .containsExactly("contact");
        assertThat(gallery.getRecommendations()).as("キャッシュの値は変えない").hasSize(2);
        assertThat(open.module(shift)).isSameAs(shift);
    }

    @Test
    @DisplayName("テンプレート一覧の moduleCount は表示版に従って数える")
    void テンプレートの件数() {
        List<TemplateCatalogEntry> cached = List.of(new TemplateCatalogEntry(1L, "t", "t", "SPORTS",
                new ArrayList<>(List.of("schedule", "shift", "gallery"))));
        assertThat(closed.templates(cached).get(0).getModuleCount()).isEqualTo(2);
        assertThat(open.templates(cached).get(0).getModuleCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("切替の閉鎖判定: 閉鎖中の範囲外・表に無い slug は 403、範囲内は通す。開放中はすべて通す")
    void 切替の判定() {
        assertThatThrownBy(() -> closed.requireToggleAllowed("shift")).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> closed.requireToggleAllowed("no-such-slug")).isInstanceOf(BusinessException.class);
        closed.requireToggleAllowed("gallery");
        open.requireToggleAllowed("shift");
    }
}
