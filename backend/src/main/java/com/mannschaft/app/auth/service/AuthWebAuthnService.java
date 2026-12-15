package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.AuthErrorCode;
import com.mannschaft.app.auth.ReauthPurpose;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.entity.WebAuthnCredentialEntity;
import com.mannschaft.app.auth.repository.WebAuthnCredentialRepository;
import com.mannschaft.app.auth.dto.MessageResponse;
import com.mannschaft.app.auth.dto.TokenResponse;
import com.mannschaft.app.auth.dto.UpdateWebAuthnCredentialRequest;
import com.mannschaft.app.auth.dto.WebAuthnCredentialResponse;
import com.mannschaft.app.auth.dto.WebAuthnLoginBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnLoginCompleteRequest;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteRequest;
import com.mannschaft.app.auth.dto.WebAuthnReauthenticateCompleteResponse;
import com.mannschaft.app.auth.dto.WebAuthnRegisterBeginResponse;
import com.mannschaft.app.auth.dto.WebAuthnRegisterCompleteRequest;
import com.mannschaft.app.auth.event.LoginFailedEvent;
import com.mannschaft.app.auth.event.WebAuthnCredentialRemovedEvent;
import com.mannschaft.app.auth.event.WebAuthnLoginEvent;
import com.mannschaft.app.auth.event.WebAuthnLoginFailedEvent;
import com.mannschaft.app.auth.event.WebAuthnRegisteredEvent;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.DomainEventPublisher;
import com.webauthn4j.WebAuthnManager;
import com.webauthn4j.converter.exception.DataConversionException;
import com.webauthn4j.data.AuthenticationData;
import com.webauthn4j.data.AuthenticationParameters;
import com.webauthn4j.data.AuthenticationRequest;
import com.webauthn4j.data.RegistrationData;
import com.webauthn4j.data.RegistrationParameters;
import com.webauthn4j.data.RegistrationRequest;
import com.webauthn4j.data.attestation.authenticator.AttestedCredentialData;
import com.webauthn4j.data.client.Origin;
import com.webauthn4j.data.client.challenge.DefaultChallenge;
import com.webauthn4j.server.ServerProperty;
import com.webauthn4j.verifier.exception.VerificationException;
import com.webauthn4j.verifier.exception.MaliciousCounterValueException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * WebAuthn（パスキー・FIDO2）認証サービス。
 * 資格情報の登録・ログイン・管理を担当する。
 * <p>
 * WebAuthn4Jライブラリを使用した attestation / assertion 検証を実装済み。
 * </p>
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class AuthWebAuthnService {

    private final WebAuthnCredentialRepository webAuthnCredentialRepository;
    private final UserRepository userRepository;
    private final AuthService authService;
    private final RoleClaimResolver roleClaimResolver;
    private final Clock clock;
    private final StringRedisTemplate redisTemplate;
    private final DomainEventPublisher eventPublisher;

    private static final SecureRandom SECURE_RANDOM = new SecureRandom();
    private static final String CHALLENGE_KEY_PREFIX = "mannschaft:auth:webauthn_challenge:";
    /**
     * F18 提示モード追加保護用の再認証チャレンジキープレフィックス（設計書 §9.6）。
     * 既存のログイン用 {@code webauthn_challenge:login:*} とは独立した名前空間にして
     * 誤って AT/RT を発行する completeLogin との混線を防ぐ。
     */
    private static final String REAUTH_CHALLENGE_KEY_PREFIX = "mannschaft:auth:webauthn_reauth_challenge:";
    /**
     * F18 提示モード追加保護用の「再認証済みフラグ」キープレフィックス（設計書 §9.6 / POINT_CARD_009）。
     * 値は固定文字列 "1"。TTL は 5 分。提示モード開始 API は本キーの存在を確認し、即削除する。
     */
    private static final String REAUTH_VERIFIED_KEY_PREFIX = "mannschaft:auth:webauthn_reauth_verified:";
    private static final int CHALLENGE_TTL_MINUTES = 5;
    private static final int REAUTH_VERIFIED_TTL_MINUTES = 5;
    private static final String RP_NAME = "Mannschaft";

    private final WebAuthnManager webAuthnManager = WebAuthnManager.createNonStrictWebAuthnManager();

    @Value("${mannschaft.webauthn.rp-id:mannschaft.app}")
    private String rpId;

    @Value("${mannschaft.webauthn.origin:https://mannschaft.app}")
    private String rpOrigin;

    /**
     * WebAuthn登録を開始する。チャレンジを生成してValkeyに保存する。
     *
     * @param userId ユーザーID
     * @return 登録開始レスポンス
     */
    @Transactional
    public ApiResponse<WebAuthnRegisterBeginResponse> beginRegister(Long userId) {
        UserEntity user = findUserOrThrow(userId);

        // チャレンジ生成
        String challenge = generateChallenge();

        // Valkey に保存（5分有効）
        String challengeKey = CHALLENGE_KEY_PREFIX + "register:" + userId;
        redisTemplate.opsForValue().set(challengeKey, challenge, CHALLENGE_TTL_MINUTES, TimeUnit.MINUTES);

        WebAuthnRegisterBeginResponse response = new WebAuthnRegisterBeginResponse(
                challenge, rpId, RP_NAME, userId, user.getLastName() + " " + user.getFirstName());

        return ApiResponse.of(response);
    }

    /**
     * WebAuthn登録を完了する。
     * <ol>
     *   <li>チャレンジ検証（Valkey取得+削除）</li>
     *   <li>credential_id重複チェック</li>
     *   <li>WebAuthnCredentialEntity保存</li>
     *   <li>WebAuthnRegisteredEvent発行</li>
     * </ol>
     * <p>
     * WebAuthn4Jによる attestation 検証を実施する。
     * </p>
     *
     * @param userId ユーザーID
     * @param req    登録完了リクエスト
     * @return メッセージレスポンス
     */
    @SuppressWarnings("deprecation")
    @Transactional
    public ApiResponse<MessageResponse> completeRegister(Long userId, WebAuthnRegisterCompleteRequest req) {
        // 1. チャレンジ検証
        String challengeKey = CHALLENGE_KEY_PREFIX + "register:" + userId;
        String storedChallenge = redisTemplate.opsForValue().get(challengeKey);
        if (storedChallenge == null) {
            throw new BusinessException(AuthErrorCode.AUTH_027);
        }
        redisTemplate.delete(challengeKey);

        // WebAuthn4J attestation 検証 + CBOR公開鍵抽出 + 保存
        try {
            byte[] attestationObject = Base64.getUrlDecoder().decode(req.getAttestationObject());
            byte[] clientDataJson = Base64.getUrlDecoder().decode(req.getClientDataJson());

            RegistrationRequest registrationRequest = new RegistrationRequest(attestationObject, clientDataJson);

            ServerProperty serverProperty = new ServerProperty(
                    new Origin(rpOrigin),
                    rpId,
                    new DefaultChallenge(Base64.getUrlDecoder().decode(storedChallenge)),
                    null
            );
            RegistrationParameters registrationParameters = new RegistrationParameters(
                    serverProperty, null, false, false);

            RegistrationData registrationData = webAuthnManager.parse(registrationRequest);
            webAuthnManager.validate(registrationData, registrationParameters);

            // RegistrationData から COSEKey を抽出して CBOR シリアライズ
            // FE から送られる getPublicKey() は DER(SubjectPublicKeyInfo)形式のため使用不可
            com.webauthn4j.data.attestation.authenticator.COSEKey parsedCoseKey =
                    registrationData.getAttestationObject()
                            .getAuthenticatorData()
                            .getAttestedCredentialData()
                            .getCOSEKey();
            com.webauthn4j.converter.util.ObjectConverter regObjectConverter =
                    new com.webauthn4j.converter.util.ObjectConverter();
            byte[] coseKeyBytes = regObjectConverter.getCborConverter().writeValueAsBytes(parsedCoseKey);
            String coseKeyB64url = Base64.getUrlEncoder().withoutPadding().encodeToString(coseKeyBytes);

            // 認証器が割り当てた credentialId を取得
            byte[] parsedCredIdBytes = registrationData.getAttestationObject()
                    .getAuthenticatorData()
                    .getAttestedCredentialData()
                    .getCredentialId();
            String parsedCredIdB64url = Base64.getUrlEncoder().withoutPadding().encodeToString(parsedCredIdBytes);

            // AAGUID を RegistrationData から抽出（null の場合はゼロ UUID）
            com.webauthn4j.data.attestation.authenticator.AAGUID parsedAaguid =
                    registrationData.getAttestationObject()
                            .getAuthenticatorData()
                            .getAttestedCredentialData()
                            .getAaguid();
            String aaguidStr = (parsedAaguid != null && parsedAaguid.getValue() != null)
                    ? parsedAaguid.getValue().toString()
                    : "00000000-0000-0000-0000-000000000000";

            // 2. credential_id重複チェック
            if (webAuthnCredentialRepository.findByCredentialId(parsedCredIdB64url).isPresent()) {
                throw new BusinessException(AuthErrorCode.AUTH_025);
            }

            // 3. WebAuthnCredentialEntity保存
            WebAuthnCredentialEntity credential = WebAuthnCredentialEntity.builder()
                    .userId(userId)
                    .credentialId(parsedCredIdB64url)
                    .publicKey(coseKeyB64url)
                    .signCount(0L)
                    .deviceName(req.getDeviceName())
                    .aaguid(aaguidStr)
                    .build();
            webAuthnCredentialRepository.save(credential);

        } catch (DataConversionException | VerificationException e) {
            log.warn("WebAuthn attestation検証失敗: userId={}", userId, e);
            throw new BusinessException(AuthErrorCode.AUTH_024, e);
        }

        // 4. イベント発行
        eventPublisher.publish(new WebAuthnRegisteredEvent(userId, req.getDeviceName()));

        return ApiResponse.of(MessageResponse.of("WebAuthn資格情報を登録しました"));
    }

    /**
     * WebAuthnログインを開始する。登録済みcredential一覧とチャレンジを返す。
     *
     * @param email ユーザーのメールアドレス
     * @return ログイン開始レスポンス
     */
    public ApiResponse<WebAuthnLoginBeginResponse> beginLogin(String email) {
        UserEntity user = userRepository.findByEmail(email)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.AUTH_015));

        // 1. ユーザーの登録済みcredential一覧取得
        List<WebAuthnCredentialEntity> credentials = webAuthnCredentialRepository.findByUserId(user.getId());
        if (credentials.isEmpty()) {
            throw new BusinessException(AuthErrorCode.AUTH_024);
        }

        List<String> allowCredentials = credentials.stream()
                .map(WebAuthnCredentialEntity::getCredentialId)
                .collect(Collectors.toList());

        // 2. チャレンジ生成 → Valkey保存（5分有効）
        String challenge = generateChallenge();
        String challengeKey = CHALLENGE_KEY_PREFIX + "login:" + user.getId();
        redisTemplate.opsForValue().set(challengeKey, challenge, CHALLENGE_TTL_MINUTES, TimeUnit.MINUTES);

        WebAuthnLoginBeginResponse response = new WebAuthnLoginBeginResponse(
                challenge, rpId, allowCredentials, 300000L);

        return ApiResponse.of(response);
    }

    /**
     * WebAuthnログインを完了する。
     * <ol>
     *   <li>チャレンジ検証</li>
     *   <li>credential_id検索</li>
     *   <li>sign_count検証（リプレイ攻撃防止）</li>
     *   <li>sign_count更新 + lastUsedAt更新</li>
     *   <li>Access Token + Refresh Token発行</li>
     *   <li>LoginSuccessEvent発行</li>
     * </ol>
     * <p>
     * WebAuthn4Jによる署名検証を実施する。
     * </p>
     *
     * @param req       ログイン完了リクエスト
     * @param ipAddress リクエスト元IPアドレス
     * @param userAgent ユーザーエージェント
     * @return トークンレスポンス
     */
    @SuppressWarnings("deprecation")
    @Transactional
    public ApiResponse<TokenResponse> completeLogin(
            WebAuthnLoginCompleteRequest req, String ipAddress, String userAgent) {

        // 2. credential_id検索
        WebAuthnCredentialEntity credential = webAuthnCredentialRepository
                .findByCredentialId(req.getCredentialId())
                .orElseThrow(() -> new BusinessException(AuthErrorCode.AUTH_024));

        Long userId = credential.getUserId();

        // 1. チャレンジ検証
        String challengeKey = CHALLENGE_KEY_PREFIX + "login:" + userId;
        String storedChallenge = redisTemplate.opsForValue().getAndDelete(challengeKey);
        if (storedChallenge == null) {
            throw new BusinessException(AuthErrorCode.AUTH_027);
        }

        // チャレンジを原子的に消費し、同じassertionの並行完了を1回に限定する。
        long verifiedSignCount;
        // WebAuthn4J 署名検証
        try {
            byte[] credentialIdBytes = Base64.getUrlDecoder().decode(req.getCredentialId());
            byte[] authenticatorData = Base64.getUrlDecoder().decode(req.getAuthenticatorData());
            byte[] clientDataJson = Base64.getUrlDecoder().decode(req.getClientDataJson());
            byte[] signature = Base64.getUrlDecoder().decode(req.getSignature());

            AuthenticationRequest authenticationRequest = new AuthenticationRequest(
                    credentialIdBytes, authenticatorData, clientDataJson, signature);

            ServerProperty serverProperty = new ServerProperty(
                    new Origin(rpOrigin),
                    rpId,
                    new DefaultChallenge(Base64.getUrlDecoder().decode(storedChallenge)),
                    null
            );

            // 保存済み公開鍵からAuthenticatorを構築
            com.webauthn4j.converter.util.ObjectConverter objectConverter =
                    new com.webauthn4j.converter.util.ObjectConverter();
            com.webauthn4j.data.attestation.authenticator.COSEKey coseKey =
                    objectConverter.getCborConverter().readValue(
                            Base64.getUrlDecoder().decode(credential.getPublicKey()),
                            com.webauthn4j.data.attestation.authenticator.COSEKey.class);
            // AAGUID を DB から復元（null の場合はゼロ UUID を使用）
            String storedAaguidStr = credential.getAaguid();
            com.webauthn4j.data.attestation.authenticator.AAGUID aaguid =
                    (storedAaguidStr != null)
                    ? new com.webauthn4j.data.attestation.authenticator.AAGUID(java.util.UUID.fromString(storedAaguidStr))
                    : com.webauthn4j.data.attestation.authenticator.AAGUID.ZERO;
            com.webauthn4j.authenticator.Authenticator authenticator =
                    new com.webauthn4j.authenticator.AuthenticatorImpl(
                            new AttestedCredentialData(aaguid, credentialIdBytes, coseKey),
                            null, credential.getSignCount());

            AuthenticationParameters authenticationParameters = new AuthenticationParameters(
                    serverProperty, authenticator, null, true, true);

            AuthenticationData authenticationData = webAuthnManager.parse(authenticationRequest);
            webAuthnManager.validate(authenticationData, authenticationParameters);
            verifiedSignCount = authenticationData.getAuthenticatorData().getSignCount();
        } catch (MaliciousCounterValueException e) {
            eventPublisher.publish(new WebAuthnLoginFailedEvent(userId, ipAddress, userAgent, req.getCredentialId()));
            throw new BusinessException(AuthErrorCode.AUTH_026, e);
        } catch (DataConversionException | VerificationException | IllegalArgumentException e) {
            log.warn("WebAuthn署名検証失敗: credentialId={}", req.getCredentialId(), e);
            eventPublisher.publish(new WebAuthnLoginFailedEvent(userId, ipAddress, userAgent, req.getCredentialId()));
            throw new BusinessException(AuthErrorCode.AUTH_024, e);
        }

        // カウンタを実装しない同期パスキーの0/0は許す。いずれかが正値なら非増加を拒否する。
        // クライアント申告のsignCountではなく、署名検証済みauthenticatorDataだけを信用する。
        if ((verifiedSignCount != 0 || credential.getSignCount() != 0)
                && verifiedSignCount <= credential.getSignCount()) {
            eventPublisher.publish(new WebAuthnLoginFailedEvent(userId, ipAddress, userAgent, req.getCredentialId()));
            throw new BusinessException(AuthErrorCode.AUTH_026);
        }

        // 署名検証済みの入口で利用状態を確認し、復帰後の状態からJWT rolesを解決する。
        UserEntity user = userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.AUTH_015));
        if (user.getStatus() == UserEntity.UserStatus.PENDING_VERIFICATION) {
            eventPublisher.publish(new LoginFailedEvent(
                    user.getEmail(), ipAddress, userAgent, "PENDING_VERIFICATION"));
            throw new BusinessException(AuthErrorCode.AUTH_002);
        }
        if (user.getStatus() == UserEntity.UserStatus.FROZEN) {
            eventPublisher.publish(new LoginFailedEvent(user.getEmail(), ipAddress, userAgent, "FROZEN"));
            throw new BusinessException(AuthErrorCode.AUTH_003);
        }
        // 既存パスワードログインと同じValkey障害時fail-open方針でロックを確認する。
        try {
            if (Boolean.TRUE.equals(redisTemplate.hasKey(AuthService.ACCOUNT_LOCK_KEY_PREFIX + userId))) {
                eventPublisher.publish(new LoginFailedEvent(user.getEmail(), ipAddress, userAgent, "ACCOUNT_LOCKED"));
                throw new BusinessException(AuthErrorCode.AUTH_003);
            }
        } catch (DataAccessException e) {
            log.warn("アカウントロックチェックをスキップ（Valkey接続失敗）: {}", e.getMessage());
        }
        if (user.getStatus() == UserEntity.UserStatus.ARCHIVED) {
            user.unarchive();
            // RoleClaimResolverのnative queryがACTIVE状態を読む前にDBへ反映する。
            userRepository.saveAndFlush(user);
        }

        credential.recordAuthentication(verifiedSignCount, clock.instant());
        TokenResponse tokenResponse = authService.completePasskeyLogin(
                user, ipAddress, userAgent, roleClaimResolver.resolveRoles(userId));

        // 共通のLoginSuccessEventはAuthServiceから1回だけ発行する。
        eventPublisher.publish(new WebAuthnLoginEvent(userId, ipAddress, userAgent, req.getCredentialId()));
        return ApiResponse.of(tokenResponse);
    }

    /**
     * ユーザーの登録済みWebAuthn資格情報一覧を取得する。
     *
     * @param userId ユーザーID
     * @return 資格情報レスポンスリスト
     */
    public ApiResponse<List<WebAuthnCredentialResponse>> getCredentials(Long userId) {
        List<WebAuthnCredentialResponse> credentials = webAuthnCredentialRepository.findByUserId(userId).stream()
                .map(this::toCredentialResponse)
                .collect(Collectors.toList());

        return ApiResponse.of(credentials);
    }

    /**
     * WebAuthn資格情報のデバイス名を更新する。
     *
     * @param userId       ユーザーID
     * @param credentialId 資格情報ID
     * @param req          更新リクエスト
     * @return 更新後の資格情報レスポンス
     */
    @Transactional
    public ApiResponse<WebAuthnCredentialResponse> updateCredentialName(
            Long userId, Long credentialId, UpdateWebAuthnCredentialRequest req) {

        WebAuthnCredentialEntity credential = webAuthnCredentialRepository.findById(credentialId)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.AUTH_024));

        // 所有者チェック
        if (!credential.getUserId().equals(userId)) {
            throw new BusinessException(AuthErrorCode.AUTH_024);
        }

        WebAuthnCredentialEntity updated = credential.toBuilder()
                .deviceName(req.getDeviceName())
                .build();
        webAuthnCredentialRepository.save(updated);

        return ApiResponse.of(toCredentialResponse(updated));
    }

    /**
     * WebAuthn資格情報を削除する。
     *
     * @param userId       ユーザーID
     * @param credentialId 資格情報ID
     */
    @Transactional
    public void deleteCredential(Long userId, Long credentialId) {
        WebAuthnCredentialEntity credential = webAuthnCredentialRepository.findById(credentialId)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.AUTH_024));

        // 所有者チェック
        if (!credential.getUserId().equals(userId)) {
            throw new BusinessException(AuthErrorCode.AUTH_024);
        }

        webAuthnCredentialRepository.delete(credential);

        // イベント発行
        eventPublisher.publish(new WebAuthnCredentialRemovedEvent(userId, credentialId));
    }

    // ─────────────────────────────────────────────
    // F18 提示モード追加保護: WebAuthn 再認証（設計書 §9.6 / POINT_CARD_009）
    // ─────────────────────────────────────────────

    /**
     * F18 提示モード追加保護のための WebAuthn 再認証を開始する。
     *
     * <p>既存の {@link #beginLogin(String)} と異なり、認証済みユーザー本人を対象にする。
     * チャレンジは {@code webauthn_reauth_challenge:{userId}} に 5 分 TTL で保存する。
     * AT/RT は発行せず、後段で {@link #completeReauthenticate} がフラグだけ書き込む。
     *
     * @param userId 現在のユーザー ID（{@code SecurityUtils.getCurrentUserId} で取得済み）
     * @return 再認証開始レスポンス
     */
    @Transactional
    public ApiResponse<WebAuthnReauthenticateBeginResponse> beginReauthenticate(
            Long userId, String sessionHash, ReauthPurpose purpose) {
        if (sessionHash == null || sessionHash.isBlank() || purpose != ReauthPurpose.POINTCARD_PRESENT) {
            throw new BusinessException(AuthErrorCode.AUTH_024);
        }
        return beginReauthentication(userId, purpose, reauthenticationChallengeKey(userId, sessionHash, purpose));
    }

    /**
     * 支払取引用の内部 API。呼び出し元は取引の本人・セッション・有効性を先に検証する。
     * 組織や金額の束縛と支払承認状態の管理は呼び出し元が担当する。
     */
    @Transactional
    public ApiResponse<WebAuthnReauthenticateBeginResponse> beginPaymentApproval(
            Long userId, String sessionHash, UUID transactionId) {
        validatePaymentApprovalScope(userId, sessionHash, transactionId);
        return beginReauthentication(userId, ReauthPurpose.PAYMENT_APPROVAL,
                paymentApprovalChallengeKey(userId, sessionHash, transactionId));
    }

    private ApiResponse<WebAuthnReauthenticateBeginResponse> beginReauthentication(
            Long userId, ReauthPurpose purpose, String challengeKey) {
        UserEntity user = findUserOrThrow(userId);

        // 登録済み credential が無いとそもそも再認証できない。明確に AUTH_024 で失敗させる。
        List<WebAuthnCredentialEntity> credentials = webAuthnCredentialRepository.findByUserId(user.getId());
        if (credentials.isEmpty()) {
            throw new BusinessException(AuthErrorCode.AUTH_024);
        }

        List<String> allowCredentials = credentials.stream()
                .map(WebAuthnCredentialEntity::getCredentialId)
                .collect(Collectors.toList());

        String challenge = generateChallenge();
        redisTemplate.opsForValue().set(challengeKey, purpose.name() + ":" + challenge,
                CHALLENGE_TTL_MINUTES, TimeUnit.MINUTES);

        WebAuthnReauthenticateBeginResponse response = new WebAuthnReauthenticateBeginResponse(
                challenge, rpId, allowCredentials, userId, 60_000L);
        return ApiResponse.of(response);
    }

    /**
     * F18 提示モード追加保護のための WebAuthn 再認証を完了する。
     *
     * <ol>
     *   <li>チャレンジ取得・削除（{@code webauthn_reauth_challenge:{userId}}）</li>
     *   <li>credential_id 検索 + 所有者確認（{@code userId} 不一致は IDOR 防止のため AUTH_024）</li>
     *   <li>WebAuthn4J による署名検証</li>
     *   <li>sign_count 増分検証 + 保存値更新</li>
     *   <li>「再認証済みフラグ」を 5 分 TTL で記録（{@code webauthn_reauth_verified:{userId}}）</li>
     * </ol>
     *
     * <p>本メソッドは絶対に AT/RT を発行しない。トークン rotation したい場合は
     * {@link #completeLogin} を使うこと。
     *
     * @param userId 現在のユーザー ID
     * @param req    再認証完了リクエスト
     * @return 期限 (verifiedUntil) のみを含むレスポンス
     */
    @Transactional
    public ApiResponse<WebAuthnReauthenticateCompleteResponse> completeReauthenticate(
            Long userId, String sessionHash, WebAuthnReauthenticateCompleteRequest req) {
        if (sessionHash == null || sessionHash.isBlank()) {
            throw new BusinessException(AuthErrorCode.AUTH_024);
        }
        verifyReauthentication(userId, ReauthPurpose.POINTCARD_PRESENT,
                reauthenticationChallengeKey(userId, sessionHash, ReauthPurpose.POINTCARD_PRESENT), req);
        markReauthenticated(userId, sessionHash, ReauthPurpose.POINTCARD_PRESENT);
        OffsetDateTime verifiedUntil = OffsetDateTime.now().plusMinutes(REAUTH_VERIFIED_TTL_MINUTES);
        return ApiResponse.of(new WebAuthnReauthenticateCompleteResponse(verifiedUntil));
    }

    /**
     * 支払取引用 assertion を検証する内部 API。成功時は正常終了し、失敗時は例外を返す。
     * F18 フラグ・支払承認・AT/RT は発行しない。呼び出し元が本トランザクションの確定後に
     * 支払承認を記録し、期限切れ・消費済み取引への遅延完了を拒否する。
     */
    @Transactional
    public void completePaymentApproval(Long userId, String sessionHash, UUID transactionId,
                                        WebAuthnReauthenticateCompleteRequest req) {
        validatePaymentApprovalScope(userId, sessionHash, transactionId);
        verifyReauthentication(userId, ReauthPurpose.PAYMENT_APPROVAL,
                paymentApprovalChallengeKey(userId, sessionHash, transactionId), req);
    }

    @SuppressWarnings("deprecation")
    private void verifyReauthentication(Long userId, ReauthPurpose expectedPurpose,
                                        String challengeKey, WebAuthnReauthenticateCompleteRequest req) {
        // 1. credential_id 検索 + 所有者確認。無関係な credential では challenge を消費させない。
        WebAuthnCredentialEntity credential = webAuthnCredentialRepository
                .findByCredentialId(req.getCredentialId())
                .orElseThrow(() -> new BusinessException(AuthErrorCode.AUTH_024));
        // 他人の credential を指定された場合の IDOR 防止
        if (!userId.equals(credential.getUserId())) {
            throw new BusinessException(AuthErrorCode.AUTH_024);
        }

        // 2. challenge を原子的に 1 回だけ消費し、用途を復元する。
        String stored = redisTemplate.opsForValue().getAndDelete(challengeKey);
        if (stored == null) {
            throw new BusinessException(AuthErrorCode.AUTH_027);
        }
        int separator = stored.indexOf(':');
        ReauthPurpose purpose;
        String storedChallenge;
        try {
            purpose = ReauthPurpose.valueOf(stored.substring(0, separator));
            storedChallenge = stored.substring(separator + 1);
            if (purpose != expectedPurpose || storedChallenge.isBlank()) {
                throw new BusinessException(AuthErrorCode.AUTH_027);
            }
        } catch (IndexOutOfBoundsException | IllegalArgumentException e) {
            throw new BusinessException(AuthErrorCode.AUTH_027, e);
        }

        // 3. WebAuthn4J 署名検証
        long verifiedSignCount;
        try {
            byte[] credentialIdBytes = Base64.getUrlDecoder().decode(req.getCredentialId());
            byte[] authenticatorData = Base64.getUrlDecoder().decode(req.getAuthenticatorData());
            byte[] clientDataJson = Base64.getUrlDecoder().decode(req.getClientDataJson());
            byte[] signature = Base64.getUrlDecoder().decode(req.getSignature());

            AuthenticationRequest authenticationRequest = new AuthenticationRequest(
                    credentialIdBytes, authenticatorData, clientDataJson, signature);

            ServerProperty serverProperty = new ServerProperty(
                    new Origin(rpOrigin),
                    rpId,
                    new DefaultChallenge(Base64.getUrlDecoder().decode(storedChallenge)),
                    null
            );

            com.webauthn4j.converter.util.ObjectConverter objectConverter =
                    new com.webauthn4j.converter.util.ObjectConverter();
            com.webauthn4j.data.attestation.authenticator.COSEKey coseKey =
                    objectConverter.getCborConverter().readValue(
                            Base64.getUrlDecoder().decode(credential.getPublicKey()),
                            com.webauthn4j.data.attestation.authenticator.COSEKey.class);
            com.webauthn4j.authenticator.Authenticator authenticator =
                    new com.webauthn4j.authenticator.AuthenticatorImpl(
                            new AttestedCredentialData(
                                    (credential.getAaguid() != null)
                                    ? new com.webauthn4j.data.attestation.authenticator.AAGUID(java.util.UUID.fromString(credential.getAaguid()))
                                    : com.webauthn4j.data.attestation.authenticator.AAGUID.ZERO,
                                    credentialIdBytes, coseKey),
                            null, credential.getSignCount());

            AuthenticationParameters authenticationParameters = new AuthenticationParameters(
                    serverProperty, authenticator, null, true, true);

            AuthenticationData authenticationData = webAuthnManager.parse(authenticationRequest);
            webAuthnManager.validate(authenticationData, authenticationParameters);
            verifiedSignCount = authenticationData.getAuthenticatorData().getSignCount();
        } catch (DataConversionException | VerificationException | IllegalArgumentException e) {
            log.warn("WebAuthn 再認証署名検証失敗: userId={}, credentialId={}",
                    userId, req.getCredentialId(), e);
            throw new BusinessException(AuthErrorCode.AUTH_024, e);
        }

        // 4. sign_count 増分検証
        if ((verifiedSignCount != 0 || credential.getSignCount() != 0)
                && verifiedSignCount <= credential.getSignCount()) {
            throw new BusinessException(AuthErrorCode.AUTH_026);
        }

        // sign_count 更新 + lastUsedAt 更新（ログイン時と同じパターン）
        WebAuthnCredentialEntity updated = credential.toBuilder()
                .signCount(verifiedSignCount)
                .build();
        updated.updateLastUsedAt();
        webAuthnCredentialRepository.save(updated);
    }

    private void validatePaymentApprovalScope(Long userId, String sessionHash, UUID transactionId) {
        if (userId == null || sessionHash == null || sessionHash.isBlank() || transactionId == null) {
            throw new BusinessException(AuthErrorCode.AUTH_024);
        }
    }

    private String paymentApprovalChallengeKey(Long userId, String sessionHash, UUID transactionId) {
        return reauthenticationChallengeKey(userId, sessionHash, ReauthPurpose.PAYMENT_APPROVAL)
                + ":" + transactionId;
    }

    /**
     * F18 提示モード追加保護のため、ユーザーが直近 5 分以内に WebAuthn 再認証済みかを返す。
     * {@link com.mannschaft.app.pointcard.service.PointCardGroupService#startPresentation}
     * から呼び出される。
     *
     * @param userId 現在のユーザー ID
     * @return フラグが Valkey に存在すれば true、なければ false
     */
    public boolean consumeReauthentication(Long userId, String sessionHash, ReauthPurpose purpose) {
        if (userId == null || sessionHash == null || sessionHash.isBlank() || purpose == null) return false;
        return redisTemplate.opsForValue().getAndDelete(reauthenticationKey(userId, sessionHash, purpose)) != null;
    }

    /** DB 検証のトランザクションが確定した後だけ、短命の再認証結果を発行する。 */
    private void markReauthenticated(Long userId, String sessionHash, ReauthPurpose purpose) {
        String key = reauthenticationKey(userId, sessionHash, purpose);
        Runnable write = () -> redisTemplate.opsForValue().set(
                key, "1", REAUTH_VERIFIED_TTL_MINUTES, TimeUnit.MINUTES);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    write.run();
                }
            });
        } else {
            write.run();
        }
    }

    private String reauthenticationKey(Long userId, String sessionHash, ReauthPurpose purpose) {
        return REAUTH_VERIFIED_KEY_PREFIX + purpose.name() + ":" + userId + ":" + sessionHash;
    }

    private String reauthenticationChallengeKey(Long userId, String sessionHash, ReauthPurpose purpose) {
        return REAUTH_CHALLENGE_KEY_PREFIX + purpose.name() + ":" + userId + ":" + sessionHash;
    }

    // === ヘルパーメソッド ===

    /**
     * WebAuthnチャレンジを生成する。
     */
    private String generateChallenge() {
        byte[] bytes = new byte[32];
        SECURE_RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * ユーザーを取得する。
     */
    private UserEntity findUserOrThrow(Long userId) {
        return userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.AUTH_015));
    }

    /**
     * WebAuthnCredentialEntity をレスポンスDTOに変換する。
     */
    private WebAuthnCredentialResponse toCredentialResponse(WebAuthnCredentialEntity entity) {
        return new WebAuthnCredentialResponse(
                entity.getId(),
                entity.getCredentialId(),
                entity.getDeviceName(),
                entity.getAaguid(),
                entity.getLastUsedAt(),
                entity.getCreatedAt());
    }
}
