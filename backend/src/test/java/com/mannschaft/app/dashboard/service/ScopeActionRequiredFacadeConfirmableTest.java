package com.mannschaft.app.dashboard.service;

import com.mannschaft.app.circulation.entity.CirculationDocumentEntity;
import com.mannschaft.app.circulation.service.CirculationService;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.visibility.ScopeKey;
import com.mannschaft.app.dashboard.dto.ActionRequiredSummaryResponse;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.service.ConfirmableNotificationQueryService;
import com.mannschaft.app.schedule.entity.ScheduleEntity;
import com.mannschaft.app.schedule.service.ScheduleAttendanceService;
import com.mannschaft.app.survey.entity.SurveyEntity;
import com.mannschaft.app.survey.service.SurveyService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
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
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.verify;

/**
 * CMP-261002-1602 不具合2（試練 / red 先行）: {@link ScopeActionRequiredFacade} に確認通知（confirmable）の
 * 区分を足す受け入れテスト。
 *
 * <p>正本: 陣立て書 PR1「要対応」— ファサードに confirmable の区分（候補の絞り込み・並行処理・縮退・合計）を足し、
 * {@code ActionRequiredSummaryResponse.confirmable{unconfirmed_count, items}} を返す。件数はスコープごとに 3 件まで。</p>
 *
 * <ul>
 *   <li>AC2-1/2-2: チーム・組織の未確認の確認通知が要対応に出る（件数・アイテム・合計）。</li>
 *   <li>AC2-3: 確認通知しかないスコープも候補に入る（{@code findCandidateScopes}）。</li>
 *   <li>AC2-7: 確認通知の集計だけが失敗しても、ほかの 3 種類は出る（縮退）。</li>
 *   <li>AC2-8: 既存 3 種類は後退しない（他区分の失敗で確認通知も消えない）。</li>
 * </ul>
 *
 * <p>既存の {@link ScopeActionRequiredFacadeTest} は 3 区分の契約を持つ。本クラスは確認通知の区分だけを足す。</p>
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("ScopeActionRequiredFacade 確認通知区分（CMP-261002-1602 試練）")
class ScopeActionRequiredFacadeConfirmableTest {

    /** CMP-261124-0159: 共通の門（親チーム上限）。公開側のチームでは従来の所属判定と同じ。 */
    @org.mockito.Mock
    private com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;

    @Mock private CirculationService circulationService;
    @Mock private SurveyService surveyService;
    @Mock private ScheduleAttendanceService scheduleAttendanceService;
    @Mock private AccessControlService accessControlService;
    @Mock private ConfirmableNotificationQueryService confirmableNotificationQueryService;

    @InjectMocks
    private ScopeActionRequiredFacade facade;

    private static final Long USER_ID = 1L;
    private static final Long SCOPE_ID = 10L;

    private static final OffsetDateTime DEADLINE = OffsetDateTime.of(2026, 12, 10, 18, 0, 0, 0, ZoneOffset.ofHours(9));
    private static final OffsetDateTime CREATED = OffsetDateTime.of(2026, 12, 1, 9, 0, 0, 0, ZoneOffset.ofHours(9));

    private CirculationDocumentEntity circDoc(String scopeType) {
        return CirculationDocumentEntity.builder()
                .scopeType(scopeType).scopeId(SCOPE_ID).createdBy(2L).title("回覧").body("本文").build();
    }

    private SurveyEntity survey(String scopeType) {
        return SurveyEntity.builder().scopeType(scopeType).scopeId(SCOPE_ID).title("アンケート").build();
    }

    private ScheduleEntity schedule() {
        return ScheduleEntity.builder()
                .teamId(SCOPE_ID).title("定例")
                .startAt(LocalDateTime.now().plusDays(3))
                .eventType(com.mannschaft.app.schedule.EventType.MEETING)
                .visibility(com.mannschaft.app.schedule.ScheduleVisibility.MEMBERS_ONLY)
                .minViewRole(com.mannschaft.app.schedule.MinViewRole.MEMBER_PLUS)
                .status(com.mannschaft.app.schedule.ScheduleStatus.SCHEDULED)
                .build();
    }

    private static ConfirmableNotificationQueryService.UnconfirmedConfirmableItem confirmableItem(Long id) {
        return new ConfirmableNotificationQueryService.UnconfirmedConfirmableItem(
                id, "確認通知" + id, ConfirmableNotificationPriority.HIGH, DEADLINE, CREATED);
    }

    private void stubOtherThree(String scopeType, long circ, long survey, long attendance) {
        given(circulationService.getUnconfirmedForUserInScope(eq(scopeType), eq(SCOPE_ID), eq(USER_ID), anyInt()))
                .willReturn(new CirculationService.UnconfirmedCirculations(circ,
                        circ == 0 ? List.of() : List.of(circDoc(scopeType))));
        given(surveyService.getUnansweredForUserInScope(eq(scopeType), eq(SCOPE_ID), eq(USER_ID), anyInt()))
                .willReturn(new SurveyService.UnansweredSurveys(survey,
                        survey == 0 ? List.of() : List.of(survey(scopeType))));
        given(scheduleAttendanceService.getUnansweredForUserInScope(eq(scopeType), eq(SCOPE_ID), eq(USER_ID), anyInt()))
                .willReturn(new ScheduleAttendanceService.UnansweredAttendances(attendance,
                        attendance == 0 ? List.of() : List.of(schedule())));
    }

    @Nested
    @DisplayName("getActionRequired: 確認通知の区分")
    class GetActionRequired {

        @Test
        @DisplayName("AC2-1: チームの未確認の確認通知が confirmable 区分に載り、合計にも足される")
        void team_confirmableSectionAndTotal() {
            stubOtherThree("TEAM", 2, 1, 3);
            given(confirmableNotificationQueryService.getUnconfirmedForUserInScope(
                    eq("TEAM"), eq(SCOPE_ID), eq(USER_ID), anyInt()))
                    .willReturn(new ConfirmableNotificationQueryService.UnconfirmedConfirmables(
                            4, List.of(confirmableItem(77L))));

            ActionRequiredSummaryResponse result = facade.getActionRequired(USER_ID, "TEAM", SCOPE_ID);

            assertThat(result.confirmable()).as("confirmable 区分が応答に載ること").isNotNull();
            assertThat(result.confirmable().unconfirmedCount()).isEqualTo(4);
            assertThat(result.confirmable().items()).singleElement().satisfies(item -> {
                assertThat(item.id()).isEqualTo(77L);
                assertThat(item.title()).isEqualTo("確認通知77");
                assertThat(item.priority()).isEqualTo("HIGH");
                assertThat(item.deadlineAt()).isEqualTo(DEADLINE);
                assertThat(item.createdAt()).isEqualTo(CREATED);
            });
            assertThat(result.totalActionCount()).as("4 区分の合計（2+1+3+4）").isEqualTo(10);
            // AC2-8: 既存 3 区分はそのまま
            assertThat(result.circulation().unconfirmedCount()).isEqualTo(2);
            assertThat(result.survey().unansweredCount()).isEqualTo(1);
            assertThat(result.attendance().unansweredCount()).isEqualTo(3);
        }

        @Test
        @DisplayName("AC2-2: 組織の未確認の確認通知も同じく載る（スコープ種別をそのまま渡す）")
        void organization_confirmableSection() {
            stubOtherThree("ORGANIZATION", 0, 0, 0);
            given(confirmableNotificationQueryService.getUnconfirmedForUserInScope(
                    eq("ORGANIZATION"), eq(SCOPE_ID), eq(USER_ID), anyInt()))
                    .willReturn(new ConfirmableNotificationQueryService.UnconfirmedConfirmables(
                            1, List.of(confirmableItem(88L))));

            ActionRequiredSummaryResponse result = facade.getActionRequired(USER_ID, "ORGANIZATION", SCOPE_ID);

            assertThat(result.confirmable()).isNotNull();
            assertThat(result.confirmable().unconfirmedCount()).isEqualTo(1);
            assertThat(result.confirmable().items()).extracting(ActionRequiredSummaryResponse.ConfirmableItem::id)
                    .containsExactly(88L);
            assertThat(result.totalActionCount()).isEqualTo(1);
        }

        @Test
        @DisplayName("件数はスコープごとに 3 件まで（limit=3 で問い合わせる）")
        void limitIsThree() {
            stubOtherThree("TEAM", 0, 0, 0);
            given(confirmableNotificationQueryService.getUnconfirmedForUserInScope(
                    anyString(), anyLong(), anyLong(), anyInt()))
                    .willReturn(new ConfirmableNotificationQueryService.UnconfirmedConfirmables(0, List.of()));

            facade.getActionRequired(USER_ID, "TEAM", SCOPE_ID);

            verify(confirmableNotificationQueryService).getUnconfirmedForUserInScope("TEAM", SCOPE_ID, USER_ID, 3);
        }

        @Test
        @DisplayName("AC2-7: 確認通知の集計だけが失敗しても、ほかの 3 種類は出る（confirmable は 0 件・空で縮退）")
        void confirmableFailureDegradesOnlyItself() {
            stubOtherThree("TEAM", 2, 1, 3);
            given(confirmableNotificationQueryService.getUnconfirmedForUserInScope(
                    anyString(), anyLong(), anyLong(), anyInt()))
                    .willThrow(new RuntimeException("確認通知ドメイン一時障害"));

            ActionRequiredSummaryResponse result = facade.getActionRequired(USER_ID, "TEAM", SCOPE_ID);

            assertThat(result.confirmable()).as("縮退でも null ではなく 0 件の区分を返す").isNotNull();
            assertThat(result.confirmable().unconfirmedCount()).isZero();
            assertThat(result.confirmable().items()).isEmpty();
            assertThat(result.circulation().unconfirmedCount()).isEqualTo(2);
            assertThat(result.survey().unansweredCount()).isEqualTo(1);
            assertThat(result.attendance().unansweredCount()).isEqualTo(3);
            assertThat(result.totalActionCount()).isEqualTo(6);
        }

        @Test
        @DisplayName("AC2-8: 既存の区分が失敗しても、確認通知の区分は出る")
        void otherFailureKeepsConfirmable() {
            given(circulationService.getUnconfirmedForUserInScope(anyString(), anyLong(), anyLong(), anyInt()))
                    .willThrow(new RuntimeException("回覧ドメイン一時障害"));
            given(surveyService.getUnansweredForUserInScope(eq("TEAM"), eq(SCOPE_ID), eq(USER_ID), anyInt()))
                    .willReturn(new SurveyService.UnansweredSurveys(0, List.of()));
            given(scheduleAttendanceService.getUnansweredForUserInScope(eq("TEAM"), eq(SCOPE_ID), eq(USER_ID), anyInt()))
                    .willReturn(new ScheduleAttendanceService.UnansweredAttendances(0, List.of()));
            given(confirmableNotificationQueryService.getUnconfirmedForUserInScope(
                    eq("TEAM"), eq(SCOPE_ID), eq(USER_ID), anyInt()))
                    .willReturn(new ConfirmableNotificationQueryService.UnconfirmedConfirmables(
                            2, List.of(confirmableItem(1L), confirmableItem(2L))));

            ActionRequiredSummaryResponse result = facade.getActionRequired(USER_ID, "TEAM", SCOPE_ID);

            assertThat(result.circulation().unconfirmedCount()).isZero();
            assertThat(result.confirmable()).isNotNull();
            assertThat(result.confirmable().unconfirmedCount()).isEqualTo(2);
            assertThat(result.totalActionCount()).isEqualTo(2);
        }
    }

    @Nested
    @DisplayName("findCandidateScopes: 確認通知だけのスコープ")
    class CandidateScopes {

        @Test
        @DisplayName("AC2-3: 確認通知しかないチーム・組織も候補に入る")
        void confirmableOnlyScopesAreCandidates() {
            given(circulationService.findUnconfirmedScopeIds(anyString(), anyList(), eq(USER_ID))).willReturn(List.of());
            given(surveyService.findUnansweredScopeIds(anyString(), anyList(), eq(USER_ID))).willReturn(List.of());
            given(scheduleAttendanceService.findUnansweredScopeIds(anyString(), anyList(), eq(USER_ID)))
                    .willReturn(List.of());
            given(confirmableNotificationQueryService.findUnconfirmedScopeIds(eq("TEAM"), anyList(), eq(USER_ID)))
                    .willReturn(List.of(10L));
            given(confirmableNotificationQueryService.findUnconfirmedScopeIds(eq("ORGANIZATION"), anyList(), eq(USER_ID)))
                    .willReturn(List.of(20L));

            Set<ScopeKey> candidates = facade.findCandidateScopes(USER_ID, Set.of(10L, 11L), Set.of(20L, 21L));

            assertThat(candidates).containsExactlyInAnyOrder(
                    new ScopeKey("TEAM", 10L), new ScopeKey("ORGANIZATION", 20L));
        }

        @Test
        @DisplayName("AC2-7: 確認通知の候補取得が失敗したら、確認通知は元の全所属を候補にする（取りこぼさない縮退）")
        void confirmableCandidateFailureFallsBackToAll() {
            given(circulationService.findUnconfirmedScopeIds(anyString(), anyList(), eq(USER_ID))).willReturn(List.of());
            given(surveyService.findUnansweredScopeIds(anyString(), anyList(), eq(USER_ID))).willReturn(List.of());
            given(scheduleAttendanceService.findUnansweredScopeIds(anyString(), anyList(), eq(USER_ID)))
                    .willReturn(List.of());
            given(confirmableNotificationQueryService.findUnconfirmedScopeIds(anyString(), anyList(), eq(USER_ID)))
                    .willThrow(new RuntimeException("確認通知ドメイン一時障害"));

            Set<ScopeKey> candidates = facade.findCandidateScopes(USER_ID, Set.of(10L), Set.of(20L));

            assertThat(candidates).containsExactlyInAnyOrder(
                    new ScopeKey("TEAM", 10L), new ScopeKey("ORGANIZATION", 20L));
        }
    }
}
