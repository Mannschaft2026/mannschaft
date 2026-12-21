package com.mannschaft.app.auth.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mannschaft.app.common.security.VerifiedAccessToken;
import com.mannschaft.app.common.BusinessException;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class PaymentApprovalActorTest {
    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test void 署名済み本人と現在の認証が一致する場合だけ本人とトークンを取得する() throws Exception {
        var request = new MockHttpServletRequest();
        request.setAttribute(VerifiedAccessToken.REQUEST_ATTRIBUTE, new VerifiedAccessToken(42L, "token-jti", 9999999999L));
        var auth = new UsernamePasswordAuthenticationToken("42", null, java.util.List.of());
        auth.setDetails(Map.of("jti", "token-jti"));
        SecurityContextHolder.getContext().setAuthentication(auth);
        var actor = PaymentApprovalActor.require(request);
        assertThat(actor.userId()).isEqualTo(42L);
        assertThat(actor.sessionHash())
                .isEqualTo(com.mannschaft.app.common.util.SessionHashUtil.hash("token-jti"));
    }

    @Test void 変身や別トークンや署名済み情報欠落を拒否する() throws Exception {
        var request = new MockHttpServletRequest();
        request.setAttribute(VerifiedAccessToken.REQUEST_ATTRIBUTE, new VerifiedAccessToken(42L, "token-jti", 9999999999L));
        var auth = new UsernamePasswordAuthenticationToken("43", null, java.util.List.of());
        auth.setDetails(Map.of("jti", "token-jti"));
        SecurityContextHolder.getContext().setAuthentication(auth);
        assertThatThrownBy(() -> PaymentApprovalActor.require(request)).isInstanceOf(BusinessException.class);
        auth = new UsernamePasswordAuthenticationToken("42", null, java.util.List.of());
        auth.setDetails(Map.of("jti", "other"));
        SecurityContextHolder.getContext().setAuthentication(auth);
        assertThatThrownBy(() -> PaymentApprovalActor.require(request)).isInstanceOf(BusinessException.class);
        auth.setDetails(null);
        assertThatThrownBy(() -> PaymentApprovalActor.require(request)).isInstanceOf(BusinessException.class);
        request.removeAttribute(VerifiedAccessToken.REQUEST_ATTRIBUTE);
        assertThatThrownBy(() -> PaymentApprovalActor.require(request)).isInstanceOf(BusinessException.class);
    }

}
