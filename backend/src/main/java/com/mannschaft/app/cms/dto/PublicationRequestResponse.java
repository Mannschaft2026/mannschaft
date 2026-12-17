package com.mannschaft.app.cms.dto;

import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.cms.Visibility;
import lombok.Builder;
import lombok.Getter;

import java.time.Instant;
import java.util.UUID;

/**
 * 掲載申請の応答（CMP-261207-0834）。
 *
 * <p>能力フラグ {@code canCancel} は、閲覧者が申請者本人で申請が審査待ち（PENDING）のときだけ true。
 * {@code copyPostId} は写し（掲載版の記事）の ID で、承認・即掲載の応答だけに入る。</p>
 */
@Getter
@Builder
public class PublicationRequestResponse {

    private final UUID id;
    private final Long sourcePostId;
    private final Long teamId;
    private final Long organizationId;
    private final PublicationRequestStatus status;
    private final Visibility requestedVisibility;
    private final Visibility approvedVisibility;
    private final Instant scheduledAt;
    private final boolean autoApproved;
    private final Instant reviewedAt;
    private final String rejectionReason;
    private final Integer version;
    private final Instant createdAt;
    private final Long copyPostId;
    private final boolean canCancel;
}
