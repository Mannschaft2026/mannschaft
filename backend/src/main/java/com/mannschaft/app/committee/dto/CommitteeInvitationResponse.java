package com.mannschaft.app.committee.dto;

import com.mannschaft.app.committee.entity.CommitteeInvitationEntity;
import com.mannschaft.app.committee.entity.CommitteeInvitationResolution;
import com.mannschaft.app.committee.entity.CommitteeRole;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Builder;
import lombok.Getter;

import java.time.LocalDateTime;

/**
 * 委員会招集状レスポンス DTO（一覧・詳細用）。平文のトークンは含めない
 * （発行時の {@link CommitteeInvitationIssuedResponse} だけが平文を返す）。
 */
@Getter
@Builder
public class CommitteeInvitationResponse {

    private Long id;
    private Long committeeId;
    private Long inviteeUserId;
    /** 宛先の実名（姓 名）。宛先が委員会の親組織に在籍していなければ null（組織の外の人の実名を見せない）。 */
    @Schema(types = {"string", "null"}, description = "宛先の実名（姓 名）。親組織に在籍していない宛先では null")
    private String inviteeDisplayName;
    private CommitteeRole proposedRole;
    private LocalDateTime expiresAt;
    private LocalDateTime resolvedAt;
    private CommitteeInvitationResolution resolution;
    /** 招集状の状態: "PENDING" / "ACCEPTED" / "DECLINED" / "EXPIRED" / "CANCELLED" */
    @Schema(allowableValues = {"PENDING", "ACCEPTED", "DECLINED", "EXPIRED", "CANCELLED"})
    private String invitationStatus;
    private LocalDateTime createdAt;

    /**
     * CommitteeInvitationEntity から CommitteeInvitationResponse を生成する。
     *
     * @param inviteeDisplayName 宛先の実名（親組織に在籍していない宛先なら null）
     */
    public static CommitteeInvitationResponse of(CommitteeInvitationEntity entity, String inviteeDisplayName) {
        String status;
        if (entity.getResolvedAt() == null) {
            // 未解決の場合、有効期限を確認して状態を決定
            if (entity.getExpiresAt().isBefore(LocalDateTime.now())) {
                status = "EXPIRED";
            } else {
                status = "PENDING";
            }
        } else {
            status = entity.getResolution() != null
                    ? entity.getResolution().name()
                    : "PENDING";
        }

        return CommitteeInvitationResponse.builder()
                .id(entity.getId())
                .committeeId(entity.getCommitteeId())
                .inviteeUserId(entity.getInviteeUserId())
                .inviteeDisplayName(inviteeDisplayName)
                .proposedRole(entity.getProposedRole())
                .expiresAt(entity.getExpiresAt())
                .resolvedAt(entity.getResolvedAt())
                .resolution(entity.getResolution())
                .invitationStatus(status)
                .createdAt(entity.getCreatedAt())
                .build();
    }
}
