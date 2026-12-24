package com.mannschaft.app.gdpr.api;

import com.mannschaft.app.gdpr.service.AccountPurgeCompletionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 所有側で消去が確定した後に、GDPRへ完了を報告する窓口。 */
@Component
@RequiredArgsConstructor
public final class GdprPurgeCompletionApi {

    private final AccountPurgeCompletionService completionService;

    /** 完了状況の更新を GDPR 所有の独立トランザクションへ委譲する。 */
    public void markDomainSuccess(Long userId, String domainName) {
        completionService.markDomainSuccess(userId, domainName);
    }
}
