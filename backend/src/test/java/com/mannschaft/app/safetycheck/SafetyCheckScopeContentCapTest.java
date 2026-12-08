package com.mannschaft.app.safetycheck;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.role.repository.UserRoleRepository;
import com.mannschaft.app.safetycheck.dto.FollowupUpdateRequest;
import com.mannschaft.app.safetycheck.dto.RespondRequest;
import com.mannschaft.app.safetycheck.dto.UpdateTemplateRequest;
import com.mannschaft.app.safetycheck.entity.SafetyCheckEntity;
import com.mannschaft.app.safetycheck.entity.SafetyCheckTemplateEntity;
import com.mannschaft.app.safetycheck.entity.SafetyResponseEntity;
import com.mannschaft.app.safetycheck.entity.SafetyResponseFollowupEntity;
import com.mannschaft.app.safetycheck.repository.SafetyCheckRepository;
import com.mannschaft.app.safetycheck.repository.SafetyCheckTemplateRepository;
import com.mannschaft.app.safetycheck.repository.SafetyResponseFollowupRepository;
import com.mannschaft.app.safetycheck.repository.SafetyResponseRepository;
import com.mannschaft.app.safetycheck.service.SafetyCheckService;
import com.mannschaft.app.safetycheck.service.SafetyFollowupService;
import com.mannschaft.app.safetycheck.service.SafetyResponseService;
import com.mannschaft.app.safetycheck.service.SafetyTemplateService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * CMP-261124-0159 PR-W2: 安否確認の中身を返す経路が、非公開チーム（MEMBERS_AND_ABOVE）の親チーム上限
 * （在籍に加えて正式メンバー以上）を越える閲覧者に、部外者と同一の拒否を返すこと。
 * 門は実物（ScopeContentAccessGate）を使い、AccessControlService と MembersOnlyTeamQuery だけをモックにする。
 */
@DisplayName("安否確認の親チーム上限（CMP-261124-0159 PR-W2）")
class SafetyCheckScopeContentCapTest {

    private static final Long TEAM_ID = 10L;
    private static final Long CHECK_ID = 100L;
    private static final Long CAPPED_MEMBER = 2L;   // 在籍はあるが正式メンバーではない
    private static final Long FORMER_ADMIN = 3L;    // 在籍なし・user_roles に ADMIN だけ残る
    private static final Long REGULAR_MEMBER = 4L;
    private static final Long REGULAR_ADMIN = 5L;
    private static final Long OUTSIDER = 9L;

    private AccessControlService access;
    private SafetyCheckRepository checkRepository;
    private SafetyResponseRepository responseRepository;
    private SafetyResponseFollowupRepository followupRepository;
    private SafetyCheckTemplateRepository templateRepository;
    private SafetyCheckService checkService;
    private SafetyResponseService responseService;
    private SafetyFollowupService followupService;
    private SafetyTemplateService templateService;

    @BeforeEach
    void setUp() {
        access = mock(AccessControlService.class);
        MembersOnlyTeamQuery query = mock(MembersOnlyTeamQuery.class);
        given(query.findMembersOnlyTeamIds(anyCollection())).willReturn(Set.of(TEAM_ID));
        ScopeContentAccessGate gate = new ScopeContentAccessGate(access, query);
        checkRepository = mock(SafetyCheckRepository.class);
        responseRepository = mock(SafetyResponseRepository.class);
        followupRepository = mock(SafetyResponseFollowupRepository.class);
        templateRepository = mock(SafetyCheckTemplateRepository.class);
        SafetyCheckMapper mapper = mock(SafetyCheckMapper.class);

        checkService = new SafetyCheckService(checkRepository, responseRepository, templateRepository, mapper,
                mock(UserRoleRepository.class), mock(NameResolverService.class), access,
                mock(ApplicationEventPublisher.class));
        ReflectionTestUtils.setField(checkService, "scopeContentAccessGate", gate);
        responseService = new SafetyResponseService(checkRepository, responseRepository, followupRepository, mapper,
                access, gate);
        followupService = new SafetyFollowupService(followupRepository, responseRepository, checkRepository, mapper,
                access, gate);
        templateService = new SafetyTemplateService(templateRepository, mapper, access, gate);

        for (Long member : new Long[]{CAPPED_MEMBER, REGULAR_MEMBER, REGULAR_ADMIN}) {
            given(access.isMember(member, TEAM_ID, "TEAM")).willReturn(true);
        }
        for (Long regular : new Long[]{REGULAR_MEMBER, REGULAR_ADMIN}) {
            given(access.isRegularMemberOrAbove(regular, TEAM_ID, "TEAM")).willReturn(true);
        }
        for (Long admin : new Long[]{FORMER_ADMIN, REGULAR_ADMIN}) {
            given(access.isAdminOrAbove(admin, TEAM_ID, "TEAM")).willReturn(true);
        }
        SafetyCheckEntity check = SafetyCheckEntity.builder().scopeType(SafetyCheckScopeType.TEAM).scopeId(TEAM_ID)
                .title("地震").status(SafetyCheckStatus.ACTIVE).totalTargetCount(3).createdBy(REGULAR_ADMIN).build();
        given(checkRepository.findById(CHECK_ID)).willReturn(Optional.of(check));
    }

    private static void assertCode(Throwable t, com.mannschaft.app.common.ErrorCode expected) {
        assertThat(t).isInstanceOf(BusinessException.class);
        assertThat(((BusinessException) t).getErrorCode()).isEqualTo(expected);
    }

    @Test
    @DisplayName("詳細: 上限を越える在籍者・部外者は 404（存在秘匿）、正式メンバーは通る")
    void 詳細は上限を越える閲覧者に404() {
        for (Long viewer : new Long[]{CAPPED_MEMBER, FORMER_ADMIN, OUTSIDER}) {
            assertThatThrownBy(() -> checkService.getSafetyCheck(CHECK_ID, viewer))
                    .satisfies(t -> assertCode(t, SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND));
        }
        checkService.getSafetyCheck(CHECK_ID, REGULAR_MEMBER);
    }

    @Test
    @DisplayName("一覧・履歴: 上限を越える在籍者は部外者と同じ ACCESS_DENIED で、問い合わせに進まない")
    void 一覧と履歴は上限を越える閲覧者を拒否する() {
        for (Long viewer : new Long[]{CAPPED_MEMBER, FORMER_ADMIN, OUTSIDER}) {
            assertThatThrownBy(() -> checkService.listSafetyChecks("TEAM", TEAM_ID, null, 0, 20, viewer))
                    .satisfies(t -> assertCode(t, SafetyCheckErrorCode.ACCESS_DENIED));
            assertThatThrownBy(() -> checkService.getHistory("TEAM", TEAM_ID, 0, 20, viewer))
                    .satisfies(t -> assertCode(t, SafetyCheckErrorCode.ACCESS_DENIED));
        }
        verify(checkRepository, never()).findByScopeTypeAndScopeIdOrderByCreatedAtDesc(any(), any(), any());
        verify(checkRepository, never()).findClosedByScopeOrderByClosedAtDesc(any(), any(), any());
    }

    @Test
    @DisplayName("結果集計・未回答者: 在籍を失って ADMIN ロールだけ残る人は、非公開チームでは 403（COMMON_002）")
    void 在籍なしロール残存の管理者は結果を読めない() {
        assertThatThrownBy(() -> checkService.getResults(CHECK_ID, FORMER_ADMIN))
                .satisfies(t -> assertCode(t, CommonErrorCode.COMMON_002));
        assertThatThrownBy(() -> checkService.getUnrespondedUsers(CHECK_ID, FORMER_ADMIN))
                .satisfies(t -> assertCode(t, CommonErrorCode.COMMON_002));
        verify(responseRepository, never()).findBySafetyCheckIdOrderByRespondedAtAsc(any());
        // 正式メンバーの ADMIN は従来どおり
        checkService.getResults(CHECK_ID, REGULAR_ADMIN);
    }

    @Test
    @DisplayName("回答: 上限を越える在籍者・部外者は 404 で、回答を保存しない")
    void 回答は上限を越える閲覧者に404() {
        RespondRequest req = new RespondRequest("SAFE", null, null, null, null, null);
        for (Long viewer : new Long[]{CAPPED_MEMBER, OUTSIDER}) {
            assertThatThrownBy(() -> responseService.respond(CHECK_ID, req, viewer))
                    .satisfies(t -> assertCode(t, SafetyCheckErrorCode.SAFETY_CHECK_NOT_FOUND));
        }
        verify(responseRepository, never()).save(any());
    }

    @Test
    @DisplayName("フォローアップ更新: 上限を越える在籍者・部外者は 404（FOLLOWUP_NOT_FOUND）で、更新しない")
    void フォローアップ更新は上限を越える閲覧者に404() {
        SafetyResponseFollowupEntity followup = SafetyResponseFollowupEntity.builder().safetyResponseId(7L)
                .followupStatus(FollowupStatus.PENDING).build();
        given(followupRepository.findById(50L)).willReturn(Optional.of(followup));
        given(responseRepository.findById(7L)).willReturn(Optional.of(
                SafetyResponseEntity.builder().safetyCheckId(CHECK_ID).userId(1L).status(SafetyResponseStatus.NEED_SUPPORT)
                        .build()));
        FollowupUpdateRequest req = new FollowupUpdateRequest(null, null, null);
        for (Long viewer : new Long[]{CAPPED_MEMBER, FORMER_ADMIN, OUTSIDER}) {
            assertThatThrownBy(() -> followupService.updateFollowup(50L, req, viewer))
                    .satisfies(t -> assertCode(t, SafetyCheckErrorCode.FOLLOWUP_NOT_FOUND));
        }
        verify(followupRepository, never()).save(any());
    }

    @Test
    @DisplayName("テンプレート詳細・一覧・更新: 上限を越える在籍者・部外者は拒否（404 / ACCESS_DENIED）")
    void テンプレートは上限を越える閲覧者を拒否する() {
        SafetyCheckTemplateEntity template = SafetyCheckTemplateEntity.builder().scopeType(SafetyCheckScopeType.TEAM)
                .scopeId(TEAM_ID).templateName("t").title("t").build();
        given(templateRepository.findById(60L)).willReturn(Optional.of(template));
        UpdateTemplateRequest req = new UpdateTemplateRequest(null, null, null, null, null);
        for (Long viewer : new Long[]{CAPPED_MEMBER, OUTSIDER}) {
            assertThatThrownBy(() -> templateService.getScopedTemplate(60L, viewer))
                    .satisfies(t -> assertCode(t, SafetyCheckErrorCode.TEMPLATE_NOT_FOUND));
            assertThatThrownBy(() -> templateService.updateScopedTemplate(60L, req, viewer))
                    .satisfies(t -> assertCode(t, SafetyCheckErrorCode.TEMPLATE_NOT_FOUND));
            assertThatThrownBy(() -> templateService.listScopedTemplates("TEAM", TEAM_ID, viewer))
                    .satisfies(t -> assertCode(t, SafetyCheckErrorCode.ACCESS_DENIED));
        }
        verify(templateRepository, never()).save(any());
        assertThat(templateService.getScopedTemplate(60L, REGULAR_MEMBER)).isNull(); // mapper は未スタブのため null（拒否されないこと）
    }
}
