package com.mannschaft.app.school.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.school.dto.AttendancePermissionsResponse;
import com.mannschaft.app.school.entity.ClassHomeroomEntity;
import com.mannschaft.app.school.repository.ClassHomeroomRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
@DisplayName("SchoolAttendanceAccessPolicy 単体テスト（純粋な判定ロジック）")
class SchoolAttendanceAccessPolicyTest {

    private static final ZoneId JST = ZoneId.of("Asia/Tokyo");
    private static final LocalDate TODAY = LocalDate.of(2026, 10, 3);
    private static final Long TEAM = 10L;
    private static final Long MAIN = 1L;
    private static final Long ASSISTANT = 2L;
    private static final Long OTHER = 3L;

    @Mock
    private AccessControlService accessControlService;

    @Mock private ScopeContentAccessGate scopeContentAccessGate;
    @Mock
    private ClassHomeroomRepository classHomeroomRepository;

    private SchoolAttendanceAccessPolicy policy;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(TODAY.atTime(0, 30).atZone(JST).toInstant(), JST);
        policy = new SchoolAttendanceAccessPolicy(
                accessControlService, scopeContentAccessGate, classHomeroomRepository, new ObjectMapper(), clock);
        when(classHomeroomRepository.findActiveByTeamId(anyLong(), any())).thenReturn(List.of());
        // 既定では全員がチームの有効なメンバー。退会者は個別テストで false にする。
        when(scopeContentAccessGate.canAccessScopeContent(anyLong(), anyLong(), eq("TEAM"))).thenReturn(true);
    }

    @Test
    @DisplayName("保護者専用経路は認証中の保護者から児童への ACTIVE なケアリンクを要求する")
    void requiresActiveGuardianCareLink() {
        doThrow(new BusinessException(CommonErrorCode.COMMON_002))
                .when(accessControlService).checkCareLink(MAIN, OTHER);

        assertThatThrownBy(() -> policy.checkGuardianCareLink(MAIN, OTHER))
                .isInstanceOf(BusinessException.class);
        verify(accessControlService).checkCareLink(MAIN, OTHER);
    }

    private static ClassHomeroomEntity row(Long main, String assistants) {
        return ClassHomeroomEntity.builder()
                .teamId(TEAM)
                .homeroomTeacherUserId(main)
                .assistantTeacherUserIds(assistants)
                .academicYear(2026)
                .effectiveFrom(TODAY.minusDays(30))
                .createdBy(99L)
                .build();
    }

    private void activeRows(ClassHomeroomEntity... rows) {
        when(classHomeroomRepository.findActiveByTeamId(TEAM, TODAY)).thenReturn(List.of(rows));
    }

    @Test
    @DisplayName("業務ゾーン(Asia/Tokyo)の今日で現役行を引く（UTC では前日になる時刻でも JST の日付）")
    void 今日は業務ゾーンの日付() {
        activeRows(row(MAIN, null));

        assertThat(policy.isActiveHomeroomTeacher(MAIN, TEAM)).isTrue();
    }

    @Test
    @DisplayName("担任・副担任は V/R/P、無関係者は全て false")
    void 担任と副担任は許可() {
        activeRows(row(MAIN, "[" + ASSISTANT + "]"));

        for (Long u : new Long[]{MAIN, ASSISTANT}) {
            assertThat(policy.canView(u, TEAM)).isTrue();
            assertThat(policy.canRecordDaily(u, TEAM)).isTrue();
            assertThat(policy.canRecordPeriod(u, TEAM)).isTrue();
        }
        assertThat(policy.canView(OTHER, TEAM)).isFalse();
        assertThat(policy.canRecordDaily(OTHER, TEAM)).isFalse();
        assertThat(policy.canRecordPeriod(OTHER, TEAM)).isFalse();
    }

    @Test
    @DisplayName("現役行が複数なら全行の担任・副担任の和集合")
    void 複数行は和集合() {
        activeRows(row(MAIN, null), row(OTHER, "[" + ASSISTANT + "]"));

        assertThat(policy.canRecordDaily(MAIN, TEAM)).isTrue();
        assertThat(policy.canRecordDaily(OTHER, TEAM)).isTrue();
        assertThat(policy.canRecordDaily(ASSISTANT, TEAM)).isTrue();
    }

    @Test
    @DisplayName("assistant JSON が不正なら副担任資格のみ無効で、主担任は有効・例外なし")
    void 不正JSONは副担任のみ無効() {
        for (String bad : new String[]{"[]", "{\"x\":1}", "\"abc\"", "[null]", "[\"abc\"]", "[1.5]",
                "[99999999999999999999]", "null", "{broken", "[" + ASSISTANT + ", \"x\"]"}) {
            activeRows(row(MAIN, bad));

            assertThat(policy.canRecordDaily(MAIN, TEAM)).as(bad).isTrue();
            assertThat(policy.canRecordDaily(ASSISTANT, TEAM)).as(bad).isFalse();
        }
    }

    @Test
    @DisplayName("ADMIN/DEPUTY_ADMIN は V/R/P。VIEW_ATTENDANCE 委任者は V のみ")
    void 管理者と委任者() {
        when(accessControlService.isAdminOrAbove(OTHER, TEAM, "TEAM")).thenReturn(true);
        assertThat(policy.canView(OTHER, TEAM)).isTrue();
        assertThat(policy.canRecordDaily(OTHER, TEAM)).isTrue();
        assertThat(policy.canRecordPeriod(OTHER, TEAM)).isTrue();

        when(accessControlService.hasPermission(ASSISTANT, TEAM, "TEAM", "VIEW_ATTENDANCE")).thenReturn(true);
        assertThat(policy.canView(ASSISTANT, TEAM)).isTrue();
        assertThat(policy.canRecordDaily(ASSISTANT, TEAM)).isFalse();
        assertThat(policy.canRecordPeriod(ASSISTANT, TEAM)).isFalse();
    }

    @Test
    @DisplayName("チームを離れた担任・副担任は、名簿の行が残っていても V/R/P の資格を持たない")
    void 退会した担任は資格なし() {
        activeRows(row(MAIN, "[" + ASSISTANT + "]"));
        when(scopeContentAccessGate.canAccessScopeContent(MAIN, TEAM, "TEAM")).thenReturn(false);
        when(scopeContentAccessGate.canAccessScopeContent(ASSISTANT, TEAM, "TEAM")).thenReturn(false);

        for (Long u : new Long[]{MAIN, ASSISTANT}) {
            assertThat(policy.isActiveHomeroomTeacher(u, TEAM)).isFalse();
            assertThat(policy.canView(u, TEAM)).isFalse();
            assertThat(policy.canRecordDaily(u, TEAM)).isFalse();
            assertThat(policy.canRecordPeriod(u, TEAM)).isFalse();
        }
    }

    @Test
    @DisplayName("requireEnrolledStudents: 全員在籍なら通り、1 人でも非在籍なら STUDENT_NOT_ENROLLED")
    void 在籍検証() {
        when(accessControlService.listActiveMemberIds(TEAM, "TEAM")).thenReturn(List.of(MAIN, ASSISTANT));

        policy.requireEnrolledStudents(TEAM, List.of(MAIN, ASSISTANT));
        assertThatThrownBy(() -> policy.requireEnrolledStudents(TEAM, List.of(MAIN, OTHER)))
                .isInstanceOfSatisfying(BusinessException.class, ex ->
                        assertThat(ex.getErrorCode()).isEqualTo(
                                com.mannschaft.app.school.error.SchoolErrorCode.STUDENT_NOT_ENROLLED));
    }

    @Test
    @DisplayName("userId / teamId が null なら false（例外にしない）")
    void nullは拒否() {
        assertThat(policy.canView(null, TEAM)).isFalse();
        assertThat(policy.canRecordDaily(MAIN, null)).isFalse();
    }

    @Test
    @DisplayName("check 系は権限なしで 403 COMMON_002 の BusinessException")
    void check系は例外() {
        assertThatThrownBy(() -> policy.checkCanView(OTHER, TEAM)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> policy.checkCanRecordDaily(OTHER, TEAM)).isInstanceOf(BusinessException.class);
        assertThatThrownBy(() -> policy.checkCanRecordPeriod(OTHER, TEAM)).isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("resolvePermissions は権限なしでも例外にせず全 false")
    void 判定結果は全false() {
        AttendancePermissionsResponse r = policy.resolvePermissions(OTHER, TEAM);

        assertThat(r.teamId()).isEqualTo(TEAM);
        assertThat(r.canView()).isFalse();
        assertThat(r.canRecordDaily()).isFalse();
        assertThat(r.canRecordPeriod()).isFalse();
    }

    @Test
    @DisplayName("check 系は資格があれば例外を投げずに通る（管理者・担任・V 委任者は V のみ）")
    void check系は資格があれば通る() {
        when(accessControlService.isAdminOrAbove(OTHER, TEAM, "TEAM")).thenReturn(true);
        policy.checkCanView(OTHER, TEAM);
        policy.checkCanRecordDaily(OTHER, TEAM);
        policy.checkCanRecordPeriod(OTHER, TEAM);

        activeRows(row(MAIN, null));
        policy.checkCanView(MAIN, TEAM);
        policy.checkCanRecordDaily(MAIN, TEAM);
        policy.checkCanRecordPeriod(MAIN, TEAM);

        when(accessControlService.hasPermission(ASSISTANT, TEAM, "TEAM", "VIEW_ATTENDANCE")).thenReturn(true);
        policy.checkCanView(ASSISTANT, TEAM);
        assertThatThrownBy(() -> policy.checkCanRecordDaily(ASSISTANT, TEAM)).isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("本人・保護者判定は例外を投げない問い合わせ（hasActiveCareLink）で行い、checkCareLink を呼ばない")
    void 本人と保護者は例外なしで判定() {
        when(accessControlService.hasActiveCareLink(OTHER, MAIN)).thenReturn(true);

        assertThat(policy.isSelfOrGuardian(MAIN, MAIN)).isTrue();
        assertThat(policy.isSelfOrGuardian(MAIN, OTHER)).isTrue();
        assertThat(policy.isSelfOrGuardian(MAIN, ASSISTANT)).isFalse();
        assertThat(policy.isSelfOrGuardian(MAIN, null)).isFalse();
        org.mockito.Mockito.verify(accessControlService, org.mockito.Mockito.never()).checkCareLink(any(), any());
    }

    @Test
    @DisplayName("生徒単位の閲覧範囲: 本人・保護者は null（全クラス）、教職員は V のクラスだけ、V が無ければ 403")
    void 閲覧範囲の解決() {
        when(accessControlService.hasActiveCareLink(OTHER, MAIN)).thenReturn(true);
        when(accessControlService.findActiveMembershipJoinedAtByScope(MAIN, "TEAM"))
                .thenReturn(java.util.Map.of(TEAM, java.time.LocalDateTime.now(), 20L, java.time.LocalDateTime.now()));
        when(accessControlService.isAdminOrAbove(ASSISTANT, TEAM, "TEAM")).thenReturn(true);

        assertThat(policy.resolveViewableTeamIds(MAIN, MAIN)).isNull();
        assertThat(policy.resolveViewableTeamIds(MAIN, OTHER)).isNull();
        assertThat(policy.resolveViewableTeamIds(MAIN, ASSISTANT)).containsExactly(TEAM);
        assertThatThrownBy(() -> policy.resolveViewableTeamIds(MAIN, 4L)).isInstanceOf(BusinessException.class);
    }

    @Test
    @DisplayName("isEnrolledStudent: 在籍メンバーだけが真")
    void 在籍判定() {
        when(accessControlService.listActiveMemberIds(TEAM, "TEAM")).thenReturn(List.of(MAIN));

        assertThat(policy.isEnrolledStudent(TEAM, MAIN)).isTrue();
        assertThat(policy.isEnrolledStudent(TEAM, OTHER)).isFalse();
        assertThat(policy.isEnrolledStudent(null, MAIN)).isFalse();
    }

    @Test
    @DisplayName("AC-22: 組織規程の書込はスコープ付き ADMIN/DEPUTY_ADMIN のみ（SYSTEM_ADMIN 単独は不可・兼任者は可）")
    void 組織規程の書込資格() {
        Long org = 5L;
        Long systemAdminOnly = 900L;
        Long systemAdminAndOrgDeputy = 901L;
        // isAdminOrAbove はスコープ付き user_roles だけを見る（SYSTEM_ADMIN 単独は偽、兼任者は組織の副管理者で真）。
        when(accessControlService.isAdminOrAbove(systemAdminOnly, org, "ORGANIZATION")).thenReturn(false);
        when(accessControlService.isAdminOrAbove(systemAdminAndOrgDeputy, org, "ORGANIZATION")).thenReturn(true);

        assertThat(policy.canWriteRequirementRule(systemAdminOnly, org, null)).isFalse();
        assertThat(policy.canWriteRequirementRule(systemAdminAndOrgDeputy, org, null)).isTrue();
        assertThat(policy.canWriteRequirementRule(null, org, null)).isFalse();
    }

    @Test
    @DisplayName("AC-13: チーム規程の書込は日次登録権（R）。スコープが解決できない規程は不可")
    void チーム規程の書込資格() {
        activeRows(row(MAIN, null));

        assertThat(policy.canWriteRequirementRule(MAIN, null, TEAM)).isTrue();
        assertThat(policy.canWriteRequirementRule(OTHER, null, TEAM)).isFalse();
        assertThat(policy.canWriteRequirementRule(MAIN, null, null)).isFalse();
    }

    @Test
    @DisplayName("CMP-261124-0159: 非公開チームの親チーム上限を越える者は、ロール・委任権限・担任名簿があっても V/R/P とも不可（403 COMMON_002）")
    void 親チーム上限を越える者はロールがあっても不可() {
        Long roleOnlyAdmin = 800L;
        when(scopeContentAccessGate.isBeyondTeamContentCap(roleOnlyAdmin, TEAM, "TEAM")).thenReturn(true);
        when(accessControlService.isAdminOrAbove(roleOnlyAdmin, TEAM, "TEAM")).thenReturn(true);
        when(accessControlService.hasPermission(roleOnlyAdmin, TEAM, "TEAM", "VIEW_ATTENDANCE")).thenReturn(true);

        assertThat(policy.canView(roleOnlyAdmin, TEAM)).isFalse();
        assertThat(policy.canRecordDaily(roleOnlyAdmin, TEAM)).isFalse();
        assertThat(policy.canRecordPeriod(roleOnlyAdmin, TEAM)).isFalse();
        assertThat(policy.resolvePermissions(roleOnlyAdmin, TEAM))
                .isEqualTo(new com.mannschaft.app.school.dto.AttendancePermissionsResponse(TEAM, false, false, false));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> policy.checkCanView(roleOnlyAdmin, TEAM))
                .isInstanceOf(com.mannschaft.app.common.BusinessException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> policy.checkCanRecordDaily(roleOnlyAdmin, TEAM))
                .isInstanceOf(com.mannschaft.app.common.BusinessException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> policy.checkCanRecordPeriod(roleOnlyAdmin, TEAM))
                .isInstanceOf(com.mannschaft.app.common.BusinessException.class);
    }

    @Test
    @DisplayName("CMP-261124-0159: 上限を越えない ADMIN は従来どおり V/R/P とも可（公開チーム・非公開チームの正式メンバー）")
    void 上限を越えない管理者は従来どおり() {
        Long admin = 801L;
        when(scopeContentAccessGate.isBeyondTeamContentCap(admin, TEAM, "TEAM")).thenReturn(false);
        when(accessControlService.isAdminOrAbove(admin, TEAM, "TEAM")).thenReturn(true);

        assertThat(policy.canView(admin, TEAM)).isTrue();
        assertThat(policy.canRecordDaily(admin, TEAM)).isTrue();
        assertThat(policy.canRecordPeriod(admin, TEAM)).isTrue();
        policy.checkCanView(admin, TEAM);
        policy.checkCanRecordDaily(admin, TEAM);
        policy.checkCanRecordPeriod(admin, TEAM);
    }

    @Test
    @DisplayName("CMP-261124-0159: 担任名簿に載る者は、門の canAccessScopeContent（在籍＋上限）を満たさなければ担任として扱わない")
    void 上限を満たさない担任は担任として扱わない() {
        activeRows(row(MAIN, null));
        when(scopeContentAccessGate.canAccessScopeContent(MAIN, TEAM, "TEAM")).thenReturn(false);

        assertThat(policy.isActiveHomeroomTeacher(MAIN, TEAM)).isFalse();
        assertThat(policy.canView(MAIN, TEAM)).isFalse();
    }

    @Test
    @DisplayName("CMP-261124-0159: 生徒単位の閲覧範囲は上限を越えるチームをループ前に一括で除く（チーム数に比例して判定しない）")
    void 閲覧範囲は上限を越えるチームを一括で除く() {
        Long viewer = 802L;
        Long student = 803L;
        when(accessControlService.findActiveMembershipJoinedAtByScope(student, "TEAM"))
                .thenReturn(java.util.Map.of(10L, java.time.LocalDateTime.now(), 11L, java.time.LocalDateTime.now()));
        when(scopeContentAccessGate.findTeamIdsBeyondContentCap(org.mockito.ArgumentMatchers.eq(viewer),
                org.mockito.ArgumentMatchers.anyCollection())).thenReturn(java.util.Set.of(11L));
        when(accessControlService.isAdminOrAbove(viewer, 10L, "TEAM")).thenReturn(true);
        when(accessControlService.isAdminOrAbove(viewer, 11L, "TEAM")).thenReturn(true);

        assertThat(policy.resolveViewableTeamIds(student, viewer)).containsExactly(10L);
        org.mockito.Mockito.verify(scopeContentAccessGate, org.mockito.Mockito.times(1))
                .findTeamIdsBeyondContentCap(org.mockito.ArgumentMatchers.eq(viewer),
                        org.mockito.ArgumentMatchers.anyCollection());
    }
}
