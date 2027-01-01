package com.mannschaft.app.supportaccess.context;

import com.mannschaft.app.common.ratelimit.RateLimitSubjectOverride;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * F10.9 サポート閲覧中のレートリミットの制限主体を運営者へ差し替える。
 *
 * <p>代理中は認証主体が本人（視点を借りられた側）になるため、呼び出し側が組む「u:{userId}」等のキーのまま
 * 数えると運営者の閲覧が本人の枠を消費し、本人の通常操作が 429 になる。代理中は主体を運営者
 * （{@code op:{operatorUserId}}）へ差し替え、運営者自身の枠で数える（zone は保つので上限値は変わらない）。
 * kernel（{@code common.ratelimit}）が supportaccess を直接参照しないよう、kernel の
 * {@link RateLimitSubjectOverride} を実装して差し込む。</p>
 */
@Component
public class SupportAccessRateLimitSubjectOverride implements RateLimitSubjectOverride {

    /** 代理閲覧中の制限主体キーの接頭辞（運営者 ID で数える）。 */
    static final String OPERATOR_KEY_PREFIX = "op:";

    @Override
    public Optional<String> overrideKey() {
        return SupportAccessContextHolder.get()
                .map(context -> OPERATOR_KEY_PREFIX + context.operatorUserId());
    }
}
