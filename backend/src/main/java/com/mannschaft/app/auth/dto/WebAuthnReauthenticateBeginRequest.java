package com.mannschaft.app.auth.dto;

import com.mannschaft.app.auth.ReauthPurpose;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** WebAuthn 再認証開始時に challenge へ束縛する用途。 */
@Getter
@RequiredArgsConstructor
public class WebAuthnReauthenticateBeginRequest {
    @NotNull
    private final ReauthPurpose purpose;
}
