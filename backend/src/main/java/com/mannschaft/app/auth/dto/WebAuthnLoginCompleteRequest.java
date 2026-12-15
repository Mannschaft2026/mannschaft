package com.mannschaft.app.auth.dto;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import lombok.Getter;

/**
 * WebAuthnログイン完了リクエストDTO。
 */
@Getter
public class WebAuthnLoginCompleteRequest {

    @NotBlank
    private final String credentialId;

    @NotBlank
    private final String authenticatorData;

    @NotBlank
    private final String clientDataJson;

    @NotBlank
    private final String signature;

    private final long signCount;

    /** メール未指定で開始した場合にだけ返す、開始APIのチャレンジ。 */
    @Pattern(regexp = "[A-Za-z0-9_-]{43}")
    private final String loginChallenge;

    /** 認証器が返した登録時のユーザーハンドル（8バイトのbase64url表現）。 */
    @Pattern(regexp = "[A-Za-z0-9_-]{11}")
    private final String userHandle;

    @JsonCreator
    public WebAuthnLoginCompleteRequest(
            @JsonProperty("credentialId") String credentialId,
            @JsonProperty("authenticatorData") String authenticatorData,
            @JsonProperty("clientDataJson") String clientDataJson,
            @JsonProperty("signature") String signature,
            @JsonProperty("signCount") long signCount,
            @JsonProperty("loginChallenge") String loginChallenge,
            @JsonProperty("userHandle") String userHandle) {
        this.credentialId = credentialId;
        this.authenticatorData = authenticatorData;
        this.clientDataJson = clientDataJson;
        this.signature = signature;
        this.signCount = signCount;
        this.loginChallenge = loginChallenge;
        this.userHandle = userHandle;
    }

    public WebAuthnLoginCompleteRequest(
            String credentialId, String authenticatorData, String clientDataJson, String signature, long signCount) {
        this(credentialId, authenticatorData, clientDataJson, signature, signCount, null, null);
    }
}
