package com.mannschaft.app.support.test;

import com.mannschaft.app.recruitment.dto.RecruitmentListingResponse;
import com.mannschaft.app.recruitment.service.RecruitmentListingAuthorizedMutation;
import com.mannschaft.app.recruitment.service.RecruitmentListingService;
import com.mannschaft.app.recruitment.service.RecruitmentMutationScope;

/** 認可が主眼でないService/通知試験も、本番と同じ必須ticket経路で既存TX入口を呼ぶ。 */
public final class RecruitmentListingMutationTestSupport {
    private RecruitmentListingMutationTestSupport() { }

    public static RecruitmentListingResponse publish(
            RecruitmentListingService service, Long listingId, Long userId, RecruitmentMutationScope mutation) {
        try (var authorization = RecruitmentListingAuthorizedMutation.bindPublish(listingId, userId, mutation)) {
            return service.publish(listingId, userId);
        }
    }

    public static void archive(
            RecruitmentListingService service, Long listingId, Long userId, RecruitmentMutationScope mutation) {
        try (var authorization = RecruitmentListingAuthorizedMutation.bindArchive(listingId, userId, mutation)) {
            service.archive(listingId, userId);
        }
    }
}
