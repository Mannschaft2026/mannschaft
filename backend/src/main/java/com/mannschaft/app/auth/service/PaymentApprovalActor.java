package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.PaymentApprovalErrorCode;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.common.security.VerifiedAccessToken;
import com.mannschaft.app.common.util.SessionHashUtil;
import jakarta.servlet.http.HttpServletRequest;
import java.util.Objects;

/** 署名済みアクセス本人と現在の認証主体が一致する場合だけ支払い承認を許可する。 */
public record PaymentApprovalActor(Long userId, String sessionHash) {
    public static PaymentApprovalActor require(HttpServletRequest request) {
        if (!(request.getAttribute(VerifiedAccessToken.REQUEST_ATTRIBUTE) instanceof VerifiedAccessToken verified)
                || verified.userId() == null || verified.jti() == null || verified.jti().isBlank()) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        Long currentUser = SecurityUtils.getCurrentUserIdOrNull();
        String currentHash = SecurityUtils.getCurrentSessionHash();
        if (!Objects.equals(currentUser, verified.userId()) || currentHash == null
                || !currentHash.equals(SessionHashUtil.hash(verified.jti()))) {
            throw new BusinessException(PaymentApprovalErrorCode.REQUIRED);
        }
        return new PaymentApprovalActor(currentUser, currentHash);
    }
}
