package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.dashboard.DashboardMapper;
import com.mannschaft.app.dashboard.ScopeType;
import com.mannschaft.app.dashboard.WidgetKey;
import com.mannschaft.app.dashboard.dto.UpdateWidgetSettingsRequest;
import com.mannschaft.app.dashboard.dto.WidgetSettingResponse;
import com.mannschaft.app.dashboard.entity.DashboardWidgetSettingEntity;
import com.mannschaft.app.dashboard.repository.DashboardWidgetSettingRepository;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import com.mannschaft.app.template.service.ModuleService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Answers;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 先行リリース（戦役 CMP-261201-2347 陣 A3-3）: 範囲外が閉じている間、範囲外ウィジェットを
 * 一覧・更新・リセットから外し、保存済みの設定値は消さない（開けると保存値のまま復活する）ことを確かめる。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("陣 A3-3: DashboardWidgetService の範囲外ウィジェット非表示")
class DashboardWidgetServiceExtendedScopeTest {

    private static final Long USER_ID = 1L;

    @Mock
    private DashboardWidgetSettingRepository widgetSettingRepository;
    @Mock(answer = Answers.CALLS_REAL_METHODS)
    private DashboardMapper dashboardMapper;
    @Mock
    private AccessControlService accessControlService;
    @Mock
    private ModuleService moduleService;
    @Mock
    private TeamService teamService;
    @Mock
    private OrganizationService organizationService;
    @Mock
    private ExtendedScopeGate extendedScopeGate;
    @InjectMocks
    private DashboardWidgetService service;

    private static Set<String> keys(List<WidgetSettingResponse> list) {
        return list.stream().map(WidgetSettingResponse::getWidgetKey).collect(Collectors.toSet());
    }

    private static Set<String> extendedKeysOf(ScopeType scopeType) {
        return WidgetKey.forScope(scopeType).stream().filter(WidgetKey::isExtendedScope)
                .map(WidgetKey::name).collect(Collectors.toSet());
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ScopeType.class)
    @DisplayName("閉鎖中: 一覧に範囲外ウィジェットが無い（管理者でも）。範囲内は全部ある")
    void 閉鎖中の一覧に範囲外が無い(ScopeType scopeType) {
        given(extendedScopeGate.isOpen()).willReturn(false);
        long scopeId = scopeType == ScopeType.PERSONAL ? 0L : 10L;
        given(widgetSettingRepository.findByUserIdAndScopeTypeAndScopeIdOrderBySortOrder(USER_ID, scopeType, scopeId))
                .willReturn(List.of());

        Set<String> result = keys(service.getWidgetSettings(USER_ID, scopeType, scopeId, true));

        assertThat(extendedKeysOf(scopeType)).isNotEmpty();
        assertThat(result).doesNotContainAnyElementsOf(extendedKeysOf(scopeType));
        Set<String> inScope = WidgetKey.forScope(scopeType).stream().filter(k -> !k.isExtendedScope())
                .map(WidgetKey::name).collect(Collectors.toSet());
        assertThat(result).containsExactlyInAnyOrderElementsOf(inScope);
    }

    @ParameterizedTest(name = "{0}")
    @EnumSource(ScopeType.class)
    @DisplayName("開: 範囲外ウィジェットも従来どおり一覧に出る（管理者）")
    void 開いていれば範囲外も出る(ScopeType scopeType) {
        given(extendedScopeGate.isOpen()).willReturn(true);
        long scopeId = scopeType == ScopeType.PERSONAL ? 0L : 10L;
        given(widgetSettingRepository.findByUserIdAndScopeTypeAndScopeIdOrderBySortOrder(USER_ID, scopeType, scopeId))
                .willReturn(List.of());
        if (scopeType != ScopeType.PERSONAL) {
            org.mockito.Mockito.lenient().when(moduleService.isModuleEnabledForTeam(anyString(), anyLong())).thenReturn(true);
        }

        Set<String> result = keys(service.getWidgetSettings(USER_ID, scopeType, scopeId, true));

        assertThat(result).containsAll(extendedKeysOf(scopeType));
    }

    @Test
    @DisplayName("開けると保存値のまま復活: 閉鎖中に隠れていた保存行（非表示・並び順）がそのまま返る")
    void 開けると保存値のまま復活する() {
        DashboardWidgetSettingEntity saved = DashboardWidgetSettingEntity.builder()
                .userId(USER_ID).scopeType(ScopeType.PERSONAL).scopeId(0L)
                .widgetKey(WidgetKey.MY_CORKBOARD.name()).isVisible(false).sortOrder(3).build();
        given(widgetSettingRepository.findByUserIdAndScopeTypeAndScopeIdOrderBySortOrder(USER_ID, ScopeType.PERSONAL, 0L))
                .willReturn(List.of(saved));

        given(extendedScopeGate.isOpen()).willReturn(false);
        assertThat(keys(service.getWidgetSettings(USER_ID, ScopeType.PERSONAL, 0L, false)))
                .doesNotContain(WidgetKey.MY_CORKBOARD.name());

        given(extendedScopeGate.isOpen()).willReturn(true);
        WidgetSettingResponse revived = service.getWidgetSettings(USER_ID, ScopeType.PERSONAL, 0L, false).stream()
                .filter(r -> r.getWidgetKey().equals(WidgetKey.MY_CORKBOARD.name())).findFirst().orElseThrow();
        assertThat(revived.isVisible()).isFalse();
        assertThat(revived.getSortOrder()).isEqualTo(3);
    }

    @Test
    @DisplayName("閉鎖中の更新: 範囲外キーは保存しない（既存行も変えない）。範囲内キーは従来どおり保存する")
    void 閉鎖中の更新は範囲外キーに触れない() {
        given(extendedScopeGate.isOpen()).willReturn(false);
        UpdateWidgetSettingsRequest request = new UpdateWidgetSettingsRequest("PERSONAL", null, List.of(
                new UpdateWidgetSettingsRequest.WidgetSettingItem(WidgetKey.PERSONAL_DINOSAUR_RANCH.name(), true, 0),
                new UpdateWidgetSettingsRequest.WidgetSettingItem(WidgetKey.NOTICES.name(), false, 1)));
        given(widgetSettingRepository.findByUserIdAndScopeTypeAndScopeIdAndWidgetKey(
                USER_ID, ScopeType.PERSONAL, 0L, WidgetKey.NOTICES.name())).willReturn(Optional.empty());
        given(widgetSettingRepository.findByUserIdAndScopeTypeAndScopeIdOrderBySortOrder(USER_ID, ScopeType.PERSONAL, 0L))
                .willReturn(List.of());

        List<WidgetSettingResponse> result = service.updateWidgetSettings(USER_ID, request);

        verify(widgetSettingRepository, never()).findByUserIdAndScopeTypeAndScopeIdAndWidgetKey(
                USER_ID, ScopeType.PERSONAL, 0L, WidgetKey.PERSONAL_DINOSAUR_RANCH.name());
        ArgumentCaptor<DashboardWidgetSettingEntity> saved = ArgumentCaptor.forClass(DashboardWidgetSettingEntity.class);
        verify(widgetSettingRepository).save(saved.capture());
        assertThat(saved.getValue().getWidgetKey()).isEqualTo(WidgetKey.NOTICES.name());
        assertThat(keys(result)).doesNotContain(WidgetKey.PERSONAL_DINOSAUR_RANCH.name());
    }

    @Test
    @DisplayName("閉鎖中のリセット: 範囲外キーの保存行を残し、範囲内だけ消す")
    @SuppressWarnings("unchecked")
    void 閉鎖中のリセットは範囲外の保存行を残す() {
        given(extendedScopeGate.isOpen()).willReturn(false);

        service.resetWidgetSettings(USER_ID, ScopeType.TEAM, 10L);

        verify(widgetSettingRepository, never()).deleteByUserIdAndScopeTypeAndScopeId(any(), any(), any());
        ArgumentCaptor<Collection<String>> kept = ArgumentCaptor.forClass(Collection.class);
        verify(widgetSettingRepository).deleteByUserIdAndScopeTypeAndScopeIdExceptWidgetKeys(
                eq(USER_ID), eq(ScopeType.TEAM), eq(10L), kept.capture());
        assertThat(kept.getValue()).containsExactlyInAnyOrderElementsOf(extendedKeysOf(ScopeType.TEAM));
    }

    @Test
    @DisplayName("開いているときのリセット: 従来どおり全部消す")
    void 開いているときのリセットは全部消す() {
        given(extendedScopeGate.isOpen()).willReturn(true);

        service.resetWidgetSettings(USER_ID, ScopeType.PERSONAL, 0L);

        verify(widgetSettingRepository).deleteByUserIdAndScopeTypeAndScopeId(USER_ID, ScopeType.PERSONAL, 0L);
        verify(widgetSettingRepository, never()).deleteByUserIdAndScopeTypeAndScopeIdExceptWidgetKeys(
                any(), any(), any(), any());
    }
}
