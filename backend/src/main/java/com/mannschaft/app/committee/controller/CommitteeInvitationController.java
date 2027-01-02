package com.mannschaft.app.committee.controller;

import com.mannschaft.app.role.service.PlatformAccountAffiliationPolicy;
import com.mannschaft.app.committee.dto.CommitteeInvitationIssuedResponse;
import com.mannschaft.app.committee.dto.CommitteeInvitationResponse;
import com.mannschaft.app.committee.dto.CommitteeInviteRequest;
import com.mannschaft.app.committee.dto.CommitteeMemberResponse;
import com.mannschaft.app.committee.dto.InviteByTokenRequest;
import com.mannschaft.app.committee.entity.CommitteeInvitationEntity;
import com.mannschaft.app.committee.entity.CommitteeMemberEntity;
import com.mannschaft.app.committee.service.CommitteeAccessGuard;
import com.mannschaft.app.committee.service.CommitteeInvitationService;
import com.mannschaft.app.committee.service.CommitteeInvitationService.IssuedInvitation;
import com.mannschaft.app.committee.service.CommitteeInvitationService.SendInvitationsResult;
import com.mannschaft.app.committee.service.CommitteeInviteeNameResolver;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.featuregate.RequireFeature;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * F04.10 組織委員会招集コントローラー。
 * 招集状の送付・一覧・取り下げ・受諾・辞退のエンドポイントを提供する。
 */
@RequireFeature("FEATURE_EXTENDED_SCOPE_ENABLED")
@RestController
@RequestMapping("/api/v1")
@Tag(name = "組織委員会招集")
@RequiredArgsConstructor
public class CommitteeInvitationController {

    private final CommitteeInvitationService committeeInvitationService;
    /** 運営アカウントの所属禁止の判定を取引の外で済ませる（committee の取引を role へ越境させない。D-3T）。 */
    private final PlatformAccountAffiliationPolicy platformAccountAffiliationPolicy;
    /** 不可視・非委員の 404 を、tx の外で（保存より前に）通す門。CMP-261125-2349。 */
    private final CommitteeAccessGuard committeeAccessGuard;
    private final NameResolverService nameResolverService;
    /** 宛先の実名は、親組織に在籍中の宛先の分だけ、取引の外で一括解決する（D-3T・N+1 回避）。 */
    private final CommitteeInviteeNameResolver inviteeNameResolver;

    /**
     * 招集状送付レスポンス。送付した招集状リストとスキップ件数を返す。
     */
    @Getter
    public static class SendInvitationsResponse {
        private final List<CommitteeInvitationIssuedResponse> invitations;
        private final int skippedExistingMemberCount;
        private final int skippedExistingInvitationCount;

        public SendInvitationsResponse(List<CommitteeInvitationIssuedResponse> invitations,
                                        int skippedExistingMemberCount,
                                        int skippedExistingInvitationCount) {
            this.invitations = invitations;
            this.skippedExistingMemberCount = skippedExistingMemberCount;
            this.skippedExistingInvitationCount = skippedExistingInvitationCount;
        }
    }

    /**
     * 招集状を送付する。
     * POST /committees/{committeeId}/invitations
     */
    @PostMapping("/committees/{committeeId}/invitations")
    @Operation(summary = "委員会招集状送付（平文トークンは発行応答の1回だけ）")
    public ResponseEntity<ApiResponse<SendInvitationsResponse>> sendInvitations(
            @PathVariable Long committeeId,
            @Valid @RequestBody CommitteeInviteRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        committeeAccessGuard.requireWritable(committeeId, currentUserId);
        // 宛先の判定（取引の外）。拒否は認可の後の従来の位置で取引が投げる。
        List<Long> invitees = request.getInviteeUserIds() == null ? List.of() : request.getInviteeUserIds();
        SendInvitationsResult result = PlatformAccountAffiliationPolicy.callJudged(
                platformAccountAffiliationPolicy.judge(invitees),
                () -> committeeInvitationService.sendInvitations(committeeId, request, currentUserId));

        Map<Long, String> inviteeNames = resolveInviteeNames(committeeId, result.sentInvitations().stream()
                .map(IssuedInvitation::invitation)
                .toList());
        List<CommitteeInvitationIssuedResponse> invitations = result.sentInvitations().stream()
                .map(issued -> new CommitteeInvitationIssuedResponse(
                        issued.inviteToken(), toResponse(issued.invitation(), inviteeNames)))
                .collect(Collectors.toList());

        SendInvitationsResponse response = new SendInvitationsResponse(
                invitations,
                result.skippedExistingMemberCount(),
                result.skippedExistingInvitationCount()
        );

        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.of(response));
    }

    /**
     * 招集中一覧を取得する。
     * GET /committees/{committeeId}/invitations
     */
    @GetMapping("/committees/{committeeId}/invitations")
    @Operation(summary = "委員会招集中一覧取得")
    public ApiResponse<List<CommitteeInvitationResponse>> listPendingInvitations(
            @PathVariable Long committeeId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        committeeAccessGuard.requireVisible(committeeId, currentUserId);
        List<CommitteeInvitationEntity> invitations =
                committeeInvitationService.listPendingInvitations(committeeId, currentUserId);

        Map<Long, String> inviteeNames = resolveInviteeNames(committeeId, invitations);
        List<CommitteeInvitationResponse> response = invitations.stream()
                .map(invitation -> toResponse(invitation, inviteeNames))
                .collect(Collectors.toList());

        return ApiResponse.of(response);
    }

    /**
     * 招集状を取り下げる。
     * DELETE /committee-invitations/{invitationId}
     */
    @DeleteMapping("/committee-invitations/{invitationId}")
    @Operation(summary = "委員会招集状取り下げ")
    public ResponseEntity<Void> cancelInvitation(@PathVariable Long invitationId) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        committeeAccessGuard.requireInvitationCanceller(invitationId, currentUserId);
        committeeInvitationService.cancelInvitation(invitationId, currentUserId);

        return ResponseEntity.noContent().build();
    }

    /**
     * 招集状をトークンで受諾する。
     * POST /committee-invitations/accept-by-token
     */
    @PostMapping("/committee-invitations/accept-by-token")
    @Operation(summary = "委員会招集受諾（トークン）")
    public ApiResponse<CommitteeMemberResponse> acceptInvitation(
            @Valid @RequestBody InviteByTokenRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        CommitteeMemberEntity member = PlatformAccountAffiliationPolicy.callJudged(
                platformAccountAffiliationPolicy.judge(List.of(currentUserId)),
                () -> committeeInvitationService.acceptInvitation(request.getInviteToken(), currentUserId));

        String displayName = nameResolverService.resolveUserFullName(member.getUserId());
        String avatarUrl = nameResolverService.resolveUserAvatarUrls(List.of(member.getUserId()))
                .get(member.getUserId());
        return ApiResponse.of(CommitteeMemberResponse.of(member, displayName, avatarUrl));
    }

    /**
     * 招集状をトークンで辞退する。
     * POST /committee-invitations/decline-by-token
     */
    @PostMapping("/committee-invitations/decline-by-token")
    @Operation(summary = "委員会招集辞退（トークン）")
    public ApiResponse<Void> declineInvitation(@Valid @RequestBody InviteByTokenRequest request) {
        Long currentUserId = SecurityUtils.getCurrentUserId();
        committeeInvitationService.declineInvitation(request.getInviteToken(), currentUserId);

        return ApiResponse.of(null);
    }

    private Map<Long, String> resolveInviteeNames(Long committeeId, List<CommitteeInvitationEntity> invitations) {
        return inviteeNameResolver.resolve(committeeId, invitations.stream()
                .map(CommitteeInvitationEntity::getInviteeUserId)
                .toList());
    }

    private static CommitteeInvitationResponse toResponse(
            CommitteeInvitationEntity invitation, Map<Long, String> inviteeNames) {
        return CommitteeInvitationResponse.of(invitation, inviteeNames.get(invitation.getInviteeUserId()));
    }
}
