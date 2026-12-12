package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.visibility.ScopeKey;
import com.mannschaft.app.dashboard.dto.ActionRequiredSummaryResponse;
import com.mannschaft.app.dashboard.dto.PersonalActionRequiredResponse;
import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;

/**
 * CMP-261002-1602 不具合2（試練 / red 先行）: 個人横断「要対応」（{@code GET /api/v1/dashboard/action-required}）に
 * {@code item_type=CONFIRMABLE} を足す受け入れテスト。
 *
 * <ul>
 *   <li>AC2-1/2-2: チーム・組織の確認通知の区分が、フラットリストへ {@code CONFIRMABLE} として載る。</li>
 *   <li>AC2-4（BE 部分）: アイテムは確認通知の ID（{@code item_id}）を持ち、FE が {@code /confirmations/{id}} へ移れる。</li>
 *   <li>AC2-8: 既存 3 種類は後退しない（同じスコープの既存アイテムと並んで出る）。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("PersonalActionRequiredService 確認通知（CMP-261002-1602 試練）")
class PersonalActionRequiredConfirmableTest {

    /** CMP-261124-0159: 共通の門（親チーム上限）。公開側のチームでは従来の所属判定と同じ。 */
    @org.mockito.Mock
    private com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;

    @Mock private AccessControlService accessControlService;
    @Mock private ScopeActionRequiredFacade scopeActionRequiredFacade;
    @Mock private TeamService teamService;
    @Mock private OrganizationService organizationService;

    @InjectMocks
    private PersonalActionRequiredService service;

    private static final Long USER_ID = 1L;
    private static final Long TEAM_ID = 10L;
    private static final Long ORG_ID = 20L;
    private static final OffsetDateTime DEADLINE = OffsetDateTime.of(2026, 12, 10, 18, 0, 0, 0, ZoneOffset.ofHours(9));
    private static final OffsetDateTime CREATED = OffsetDateTime.of(2026, 12, 1, 9, 0, 0, 0, ZoneOffset.ofHours(9));

    private static ActionRequiredSummaryResponse summary(long confirmableCount,
            List<ActionRequiredSummaryResponse.ConfirmableItem> confirmables,
            List<ActionRequiredSummaryResponse.SurveyItem> surveys) {
        return ActionRequiredSummaryResponse.builder()
                .circulation(ActionRequiredSummaryResponse.CirculationSection.builder()
                        .unconfirmedCount(0).items(List.of()).build())
                .survey(ActionRequiredSummaryResponse.SurveySection.builder()
                        .unansweredCount(surveys.size()).items(surveys).build())
                .attendance(ActionRequiredSummaryResponse.AttendanceSection.builder()
                        .unansweredCount(0).items(List.of()).build())
                .confirmable(ActionRequiredSummaryResponse.ConfirmableSection.builder()
                        .unconfirmedCount(confirmableCount).items(confirmables).build())
                .totalActionCount(confirmableCount + surveys.size())
                .build();
    }

    private static ActionRequiredSummaryResponse.ConfirmableItem confirmable(Long id, OffsetDateTime deadline) {
        return ActionRequiredSummaryResponse.ConfirmableItem.builder()
                .id(id).title("確認通知" + id).priority("NORMAL").deadlineAt(deadline).createdAt(CREATED).build();
    }

    @Test
    @DisplayName("AC2-1/2-2/2-4/2-8: チームと組織の確認通知が item_type=CONFIRMABLE で載り、既存のアンケートと並ぶ")
    void confirmableItemsAreFlattened() {
        given(accessControlService.findAffiliatedScopeIds(USER_ID, "TEAM")).willReturn(Set.of(TEAM_ID));
        given(accessControlService.findAffiliatedScopeIds(USER_ID, "ORGANIZATION")).willReturn(Set.of(ORG_ID));
        given(teamService.getSlugsByIds(Set.of(TEAM_ID))).willReturn(Map.of(TEAM_ID, "team-alpha"));
        given(teamService.getNamesByIds(Set.of(TEAM_ID))).willReturn(Map.of(TEAM_ID, "チームA"));
        given(organizationService.getSlugsByIds(Set.of(ORG_ID))).willReturn(Map.of(ORG_ID, "org-beta"));
        given(organizationService.getNamesByIds(Set.of(ORG_ID))).willReturn(Map.of(ORG_ID, "組織B"));
        given(scopeActionRequiredFacade.findCandidateScopes(USER_ID, Set.of(TEAM_ID), Set.of(ORG_ID)))
                .willReturn(Set.of(new ScopeKey("TEAM", TEAM_ID), new ScopeKey("ORGANIZATION", ORG_ID)));
        given(scopeActionRequiredFacade.getActionRequired(USER_ID, "TEAM", TEAM_ID)).willReturn(summary(
                1, List.of(confirmable(77L, DEADLINE)),
                List.of(ActionRequiredSummaryResponse.SurveyItem.builder().id(55L).title("未回答").build())));
        given(scopeActionRequiredFacade.getActionRequired(USER_ID, "ORGANIZATION", ORG_ID)).willReturn(summary(
                1, List.of(confirmable(88L, null)), List.of()));

        PersonalActionRequiredResponse response = service.getPersonalActionRequired(USER_ID);

        List<PersonalActionRequiredResponse.ActionItem> confirmables = response.items().stream()
                .filter(item -> "CONFIRMABLE".equals(item.itemType())).toList();
        assertThat(confirmables).as("確認通知が item_type=CONFIRMABLE で載ること").hasSize(2);
        assertThat(confirmables).filteredOn(item -> "TEAM".equals(item.scopeType())).singleElement()
                .satisfies(item -> {
                    assertThat(item.scopeId()).isEqualTo(TEAM_ID);
                    assertThat(item.scopeSlug()).isEqualTo("team-alpha");
                    assertThat(item.scopeName()).isEqualTo("チームA");
                    assertThat(item.itemId()).isEqualTo("77");
                    assertThat(item.title()).isEqualTo("確認通知77");
                    // 既存の ActionItem.deadline は基準ゾーン（Asia/Tokyo）の壁時計。瞬間で渡された締切をその壁時計へ写す。
                    assertThat(item.deadline()).isEqualTo(DEADLINE.atZoneSameInstant(
                            com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser.SERVER_ZONE).toLocalDateTime());
                    assertThat(item.circulatedAt()).isNull();
                    assertThat(item.startsAt()).isNull();
                });
        assertThat(confirmables).filteredOn(item -> "ORGANIZATION".equals(item.scopeType())).singleElement()
                .satisfies(item -> {
                    assertThat(item.itemId()).isEqualTo("88");
                    assertThat(item.deadline()).as("締切なしは null").isNull();
                });
        // AC2-8: 既存のアンケートも残る
        assertThat(response.items()).extracting(PersonalActionRequiredResponse.ActionItem::itemType)
                .contains("SURVEY");
        assertThat(response.totalCount()).isEqualTo(3);
    }
}
