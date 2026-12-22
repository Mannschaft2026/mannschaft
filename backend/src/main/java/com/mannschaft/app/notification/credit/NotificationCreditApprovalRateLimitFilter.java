package com.mannschaft.app.notification.credit;

import com.mannschaft.app.common.ratelimit.AbstractRateLimitFilter;
import com.mannschaft.app.common.ratelimit.RateLimitRule;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Duration;
import java.util.regex.Pattern;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** 購入確認の開始・送信・照合を、取引IDに依存しない共通窓で制限する。 */
@Component
public class NotificationCreditApprovalRateLimitFilter extends AbstractRateLimitFilter {
    private static final Pattern PATH = Pattern.compile(
            "/api/v1/organizations/[^/]+/notification-credits/approvals/(prepare|passkey/begin|passkey/complete|email/send|email/verify)");
    private static final int RATE_PER_MINUTE = 10;

    public NotificationCreditApprovalRateLimitFilter(ObjectProvider<ValkeyRateLimiter> provider) {
        super(provider);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !"POST".equalsIgnoreCase(request.getMethod()) || !PATH.matcher(request.getServletPath()).matches();
    }

    @Override
    protected RateLimitRule resolveRule(HttpServletRequest request) {
        return new RateLimitRule("notification-credit-approval", RATE_PER_MINUTE, Duration.ofMinutes(1));
    }
}
