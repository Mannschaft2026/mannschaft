package com.mannschaft.app.supporter.filter;

import com.mannschaft.app.common.ratelimit.AbstractRateLimitFilter;
import com.mannschaft.app.common.ratelimit.RateLimitRule;
import com.mannschaft.app.common.ratelimit.ValkeyRateLimiter;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.regex.Pattern;

/**
 * サポーター申請の入口と申請のユーザー別レートリミットフィルタ（CMP-261010-1128 §2.1-11・御裁可 E1。docs/security/06 §4.3）。
 *
 * <p>入口 API {@code GET /api/v1/{teams|organizations}/{slug}/supporter-entry}（HEAD を含む）と申請 {@code POST /api/v1/{teams|organizations}/{slug}/follow}
 * を、チーム・組織を合わせた<b>同じ枠</b>で、認証済み利用者単位に 1 時間 30 回までに制限する。入口は資格が無ければ不在と同じ 404 を
 * 返すため、限定公開のスコープ名の総当たりの速度をこの枠で抑える。存在・不在・資格・応答の成否で消費は変わらない（応答の違いで
 * 推測させない）。HEAD は Spring MVC が
 * {@code @GetMapping} の Controller に通し、状態コードが GET と同じになるため、GET と同じ枠を消費する。取消（{@code DELETE …/follow}）・状態取得（{@code GET …/follow/status}）は対象外（取消カードの判定で枠を減らさない）。</p>
 *
 * <p>未認証は対象外（消費せず、IP の枠にも振り替えない。認証フィルタが 401 にする）。キーは基底の {@code "u:{userId}"} 形式。
 * 上限を超えると 429 と {@code Retry-After}（Controller は実行されない）。カウント・標準ヘッダー・429 応答・Valkey 障害時の素通し
 * （fail-open）は {@link AbstractRateLimitFilter} が担う。流儀は {@code TeamOrgApplicationRateLimitFilter} に揃える。</p>
 */
@Component
public class SupporterEntryRateLimitFilter extends AbstractRateLimitFilter {

    /** 対象: 入口 GET・HEAD（1 階層だけを捕捉する）。 */
    private static final Pattern ENTRY_PATH =
            Pattern.compile("^/api/v1/(?:teams|organizations)/[^/]+/supporter-entry/?$");

    /** 対象: 申請 POST（1 階層だけを捕捉する。{@code /follow/status} は含まない）。 */
    private static final Pattern FOLLOW_PATH =
            Pattern.compile("^/api/v1/(?:teams|organizations)/[^/]+/follow/?$");

    /** 1 時間あたりの上限（御裁可 E1）。 */
    static final int LIMIT_PER_HOUR = 30;

    private static final Duration WINDOW = Duration.ofHours(1);

    /** 入口 GET と申請 POST・チームと組織の共通枠。 */
    private static final String ZONE = "supporter:entry-and-follow";

    public SupporterEntryRateLimitFilter(ObjectProvider<ValkeyRateLimiter> rateLimiterProvider) {
        super(rateLimiterProvider);
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !isTarget(request) || !isAuthenticated();
    }

    @Override
    protected RateLimitRule resolveRule(HttpServletRequest request) {
        if (!isTarget(request)) {
            return null;
        }
        return new RateLimitRule(ZONE, LIMIT_PER_HOUR, WINDOW);
    }

    private boolean isTarget(HttpServletRequest request) {
        String path = request.getServletPath();
        String method = request.getMethod();
        boolean readMethod = "GET".equalsIgnoreCase(method) || "HEAD".equalsIgnoreCase(method);
        return (readMethod && ENTRY_PATH.matcher(path).matches())
                || ("POST".equalsIgnoreCase(method) && FOLLOW_PATH.matcher(path).matches());
    }
}
