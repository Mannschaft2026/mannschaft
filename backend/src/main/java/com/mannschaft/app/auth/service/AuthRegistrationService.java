package com.mannschaft.app.auth.service;

import com.mannschaft.app.admin.service.BetaRestrictionService;
import com.mannschaft.app.auth.AuthErrorCode;
import com.mannschaft.app.auth.dto.MessageResponse;
import com.mannschaft.app.auth.dto.RegisterRequest;
import com.mannschaft.app.auth.entity.EmailVerificationTokenEntity;
import com.mannschaft.app.auth.entity.UserEntity;
import com.mannschaft.app.auth.event.EmailVerificationResentEvent;
import com.mannschaft.app.auth.event.EmailVerifiedEvent;
import com.mannschaft.app.auth.event.UserRegisteredEvent;
import com.mannschaft.app.auth.repository.EmailVerificationTokenRepository;
import com.mannschaft.app.auth.repository.UserRepository;
import com.mannschaft.app.auth.util.PasswordPolicyValidator;
import com.mannschaft.app.auth.util.SecureTokenGenerator;
import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.DomainEventPublisher;
import com.mannschaft.app.common.EncryptionService;
import com.mannschaft.app.common.util.AgeGroupCalculator;
import com.mannschaft.app.postal.CountryResolver;
import com.mannschaft.app.postal.PostalCodePolicyRegistry;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.role.dto.RegistrationInviteInfo;
import com.mannschaft.app.role.service.InviteService;
import com.mannschaft.app.weather.event.UserPostalCodeUpdatedEvent;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.mannschaft.app.common.timezone.TimezoneContextHolder;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/**
 * ユーザー登録 / メール認証サービス。
 * 登録時のレートリミット・ベータ制限・パスワードポリシー検証・メール認証トークン生成と、
 * メール認証トークン検証 / 認証メール再送を担う。
 *
 * <p>セキュリティ重要: 全メソッドのロジック・トランザクション境界・イベント発行タイミング・
 * エラーコードは AuthService から移送した byte-identical な実装である。</p>
 */
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
@Slf4j
public class AuthRegistrationService {

    private final UserRepository userRepository;
    private final EmailVerificationTokenRepository emailVerificationTokenRepository;
    private final AuthTokenService authTokenService;
    private final PasswordEncoder passwordEncoder;
    private final DomainEventPublisher eventPublisher;
    private final StringRedisTemplate redisTemplate;
    private final EncryptionService encryptionService;
    private final BetaRestrictionService betaRestrictionService;
    private final InviteService inviteService;
    private final PendingInviteStore pendingInviteStore;
    private final SecretTokenVault secretTokenVault;
    private final CountryResolver countryResolver;
    private final PostalCodePolicyRegistry postalCodePolicyRegistry;
    /** 年齢判定の現在時刻（テストで固定できるよう注入。{@code ClockConfig#utcClock}）。 */
    private final Clock clock;

    // レートリミット設定
    private static final int REGISTER_MAX_ATTEMPTS = 10;
    private static final Duration REGISTER_WINDOW = Duration.ofHours(1);

    private static final String EMAIL_VERIFY_COOLDOWN_PREFIX = "mannschaft:auth:email_verify_cooldown:";

    // 公開網漏れ是正: verify-email/resend の IP 単位レートリミット。
    // 既存のメールアドレス単位 60 秒クールダウンは「同一メール宛の連投」しか防げず、
    // 攻撃者が異なるメールアドレスを次々指定するメール爆撃・送信コスト増を防げなかった。
    // register と同じ 10 回/時/IP に揃える。
    private static final int RESEND_VERIFICATION_MAX_ATTEMPTS = 10;
    private static final Duration RESEND_VERIFICATION_WINDOW = Duration.ofHours(1);

    /** 年齢判定（18歳未満か）の基準タイムゾーン。ParentalConsentReleaseBatchService.BATCH_ZONE と同じ JST。 */
    private static final ZoneId AGE_JUDGMENT_ZONE = UserZoneLocalDateTimeParser.SERVER_ZONE;

    // トークン有効期限
    private static final Duration EMAIL_VERIFICATION_EXPIRY = Duration.ofHours(24);

    // ========================================
    // 登録
    // ========================================

    /**
     * ユーザー登録を行う。
     * レートリミット確認 → 招待の読み取り → ベータ制限 → email重複チェック → パスワードポリシー検証 → ユーザー作成 →
     * メール認証トークン生成 → 招待の保留作成 → イベント発行。
     *
     * <p>招待付きの登録でも、ここでは参加させない（CMP-261107-1833）。登録直後は PENDING_VERIFICATION で参加できず、
     * 未成年は保護者同意も要るため、招待のハッシュと招待先だけを持つ保留（registration_pending_invites）を
     * users と同じトランザクションで作り、ログイン後に本人が承認したときに参加する（{@code PendingInviteService}）。
     * 宛先付き（承諾型）の招待は宛先本人のための招待なので、新規登録には使えない（AUTH_083。ベータ設定・有効性に関係なく拒否）。
     * 存在しない招待は保留を作らず登録だけ通す（ベータ有効時は従来どおり AUTH_042/043 で拒否）。</p>
     *
     * @param req       登録リクエスト
     * @param ipAddress リクエスト元IPアドレス
     * @return 登録完了メッセージ
     */
    @Transactional
    public ApiResponse<MessageResponse> register(RegisterRequest req, String ipAddress) {
        // 1. レートリミットチェック
        String rateLimitKey = "mannschaft:auth:register_attempt:" + ipAddress;
        authTokenService.checkRateLimit(rateLimitKey, REGISTER_MAX_ATTEMPTS, REGISTER_WINDOW);

        // 1.2. 招待の読み取り（CMP-261107-1833）。宛先付き招待は新規登録に使えない（ベータ設定・有効性に関係なく拒否）。
        boolean hasInviteToken = req.getInviteToken() != null && !req.getInviteToken().isBlank();
        Optional<RegistrationInviteInfo> invite = hasInviteToken
                ? inviteService.findRegistrationInvite(req.getInviteToken())
                : Optional.empty();
        if (invite.isPresent() && invite.get().targeted()) {
            throw new BusinessException(AuthErrorCode.AUTH_083);
        }

        // 1.5. ベータ制限チェック
        if (betaRestrictionService.isEnabled()) {
            if (req.getInviteToken() == null || req.getInviteToken().isBlank()) {
                throw new BusinessException(AuthErrorCode.AUTH_042);
            }
            if (!betaRestrictionService.isBetaTokenValid(req.getInviteToken())) {
                throw new BusinessException(AuthErrorCode.AUTH_043);
            }
        }

        // 2. email重複チェック（論理削除済みユーザーも含めて確認）
        if (userRepository.existsByEmail(req.getEmail())) {
            throw new BusinessException(AuthErrorCode.AUTH_004);
        }
        Optional<UserEntity> deletedUserOpt = userRepository.findByEmailIncludingDeleted(req.getEmail());
        if (deletedUserOpt.isPresent() && deletedUserOpt.get().getDeletedAt() != null) {
            throw new BusinessException(AuthErrorCode.AUTH_041);
        }

        // 3. パスワードポリシー検証
        PasswordPolicyValidator.validate(req.getPassword());

        // 3.5. birth_date バリデーション（F01.9）
        if (req.getBirthDate() == null || req.getBirthDate().isBlank()) {
            throw new BusinessException(AuthErrorCode.AUTH_050);
        }
        LocalDate birthDate;
        try {
            birthDate = LocalDate.parse(req.getBirthDate());
        } catch (DateTimeParseException e) {
            throw new BusinessException(AuthErrorCode.AUTH_051);
        }
        LocalDate today = LocalDate.now(TimezoneContextHolder.get());
        if (birthDate.isAfter(today)) {
            throw new BusinessException(AuthErrorCode.AUTH_052);
        }
        if (birthDate.isBefore(today.minusYears(100))) {
            throw new BusinessException(AuthErrorCode.AUTH_053);
        }

        // 3.6. 郵便番号検証（F02.10 §391・国別レジストリ駆動）
        // RegisterRequest に countryCode は無いため locale（既定 "ja"）から実効国を解決する。
        // 対応国では郵便番号必須・フォーマット検証あり。未対応国は検証スキップ。
        String effectiveLocale = req.getLocale() != null ? req.getLocale() : "ja";
        countryResolver.resolve(null, effectiveLocale)
                .filter(postalCodePolicyRegistry::isSupported)
                .ifPresent(country -> {
                    String postal = req.getPostalCode();
                    if (postal == null || postal.isBlank()) {
                        throw new BusinessException(AuthErrorCode.AUTH_071);
                    }
                    if (!postalCodePolicyRegistry.isValidFormat(country, postal)) {
                        throw new BusinessException(AuthErrorCode.AUTH_072);
                    }
                });

        // 4. ユーザー作成
        UserEntity user = UserEntity.builder()
                .email(req.getEmail())
                .passwordHash(passwordEncoder.encode(req.getPassword()))
                .lastName(req.getLastName())
                .firstName(req.getFirstName())
                .lastNameHash(encryptionService.hmac(req.getLastName()))
                .firstNameHash(encryptionService.hmac(req.getFirstName()))
                .displayName(req.getNickname())
                .postalCode(req.getPostalCode())
                .locale(req.getLocale() != null ? req.getLocale() : "ja")
                .timezone(req.getTimezone() != null ? req.getTimezone() : "Asia/Tokyo")
                .status(UserEntity.UserStatus.PENDING_VERIFICATION)
                .isSearchable(true)
                .birthDate(req.getBirthDate())
                // birth_date は AES-256-GCM（ランダム IV）暗号化列のため SQL で範囲比較できない。
                // 生年のみ平文・索引付きの birth_year に複写し、年齢に基づくバッチ・セグメント抽出が
                // SQL 側で粗く絞り込めるようにする（登録時に必ずセットする唯一の書き込み口）。
                .birthYear(birthDate.getYear())
                .build();
        // 4.1. プライバシーポリシー同意を記録する（F_privacy_policy。GDPR Art.7 準拠）
        // privacyPolicyAccepted=false は @Valid で弾かれているため、ここに到達した場合は必ず true。
        user.recordPrivacyPolicyConsent(LocalDateTime.now(), req.getPrivacyPolicyVersion());
        try {
            userRepository.save(user);
        } catch (DataIntegrityViolationException e) {
            // 存在チェック(2.)と INSERT の間に同一メールの登録が割り込んだ場合の競合。
            // users.uq_users_email に限って AUTH_004 へ写像し、他の制約違反は握りつぶさず再送出する。
            if (isEmailUniqueViolation(e)) {
                throw new BusinessException(AuthErrorCode.AUTH_004);
            }
            throw e;
        }

        // 5. メール認証トークン生成（SHA-256ハッシュをDB保存、平文はイベントで送信）
        String rawToken = SecureTokenGenerator.generate();
        String tokenHash = authTokenService.hashToken(rawToken);
        EmailVerificationTokenEntity verificationToken = EmailVerificationTokenEntity.builder()
                .userId(user.getId())
                .tokenHash(tokenHash)
                .expiresAt(LocalDateTime.now().plus(EMAIL_VERIFICATION_EXPIRY))
                .build();
        emailVerificationTokenRepository.save(verificationToken);

        // 5.5. 招待があれば保留を作る（参加はログイン後に本人が承認したとき。CMP-261107-1833）。
        //      失効済みでも作る（ログイン後に失効を案内し、参加申し込み・再招待要請へ導く）。平文は保存しない。
        if (invite.isPresent()) {
            RegistrationInviteInfo info = invite.get();
            boolean team = info.teamId() != null;
            pendingInviteStore.createPending(user.getId(), secretTokenVault.hash(req.getInviteToken()),
                    team ? "TEAM" : "ORGANIZATION", team ? info.teamId() : info.organizationId());
        }

        // 6. イベント発行（メール送信は非同期リスナーが処理）
        eventPublisher.publish(new UserRegisteredEvent(
                user.getId(), user.getEmail(), user.getLastName() + " " + user.getFirstName(), rawToken));

        // F02.10: 登録直後に郵便番号が設定されていれば地点導出を非同期でトリガーする
        // @Transactional 内で発行 → コミット後に WeatherLocationEventListener が非同期実行される
        eventPublisher.publish(new UserPostalCodeUpdatedEvent(user.getId()));

        // 7. レスポンス
        return ApiResponse.of(new MessageResponse("確認メールを送信しました"));
    }

    /** 例外の原因連鎖に users.uq_users_email（メール一意制約）が含まれるか。 */
    private static boolean isEmailUniqueViolation(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            String msg = t.getMessage();
            if (msg != null && msg.contains("uq_users_email")) {
                return true;
            }
        }
        return false;
    }

    // ========================================
    // メール確認
    // ========================================

    /**
     * メール認証トークンを検証し、ユーザーを有効化する。
     *
     * @param token 平文トークン
     * @return 認証完了メッセージ
     */
    @Transactional
    public ApiResponse<MessageResponse> verifyEmail(String token) {
        // 1. トークンをSHA-256ハッシュ化してDB検索
        String tokenHash = authTokenService.hashToken(token);
        EmailVerificationTokenEntity verificationToken = emailVerificationTokenRepository
                .findByTokenHash(tokenHash)
                .orElseThrow(() -> new BusinessException(AuthErrorCode.AUTH_005));

        // 2. 期限切れ / 使用済みチェック
        if (verificationToken.getUsedAt() != null) {
            throw new BusinessException(AuthErrorCode.AUTH_005);
        }
        if (verificationToken.getExpiresAt().isBefore(LocalDateTime.now())) {
            throw new BusinessException(AuthErrorCode.AUTH_005);
        }

        // 3. トークンを使用済みにする
        verificationToken.markUsed();

        // 4. ユーザーを有効化（F01.9: メール認証完了時に18歳未満か判定）
        UserEntity user = userRepository.findById(verificationToken.getUserId())
                .orElseThrow(() -> new BusinessException(AuthErrorCode.AUTH_005));
        if (user.getBirthDate() != null) {
            LocalDate parsedBirthDate = LocalDate.parse(user.getBirthDate());
            // メール認証は未認証リクエストで、TimezoneContextHolder は UTC になる。年齢の「今日」は
            // サービス基準の JST で決める（保護者同意の自動解放バッチと同じ基準。CMP-261122-2356）
            if (AgeGroupCalculator.isMinorAt(parsedBirthDate, Instant.now(clock), AGE_JUDGMENT_ZONE)) {
                // 18歳未満: 保護者同意待ちステータスに遷移
                user.pendingParentalConsent();
            } else {
                user.activate();
            }
        } else {
            // birth_date 未設定（移行期の旧アカウント）は ACTIVE へ
            user.activate();
        }

        // 5. イベント発行
        eventPublisher.publish(new EmailVerifiedEvent(user.getId(), user.getEmail()));

        return ApiResponse.of(new MessageResponse("メール認証が完了しました"));
    }

    /**
     * メール認証メールを再送信する。
     * クールダウン期間中は再送不可。ユーザー不在でも同一レスポンスを返す（情報漏洩防止）。
     *
     * <p>公開網漏れ是正: メールアドレス単位クールダウンに加え、IP 単位のレートリミット
     * （{@value #RESEND_VERIFICATION_MAX_ATTEMPTS} 回 / {@value #RESEND_VERIFICATION_WINDOW}）を
     * register と同じ作法で通す（異なるメールアドレスへの連続送信＝メール爆撃対策）。</p>
     *
     * @param email     メールアドレス
     * @param ipAddress リクエスト元 IP アドレス
     * @return 再送完了メッセージ
     */
    @Transactional
    public ApiResponse<MessageResponse> resendVerificationEmail(String email, String ipAddress) {
        // 0. IP 単位レートリミットチェック（公開 EP の濫用防止）
        String rateLimitKey = "mannschaft:auth:verify_email_resend_attempt:" + ipAddress;
        authTokenService.checkRateLimit(rateLimitKey, RESEND_VERIFICATION_MAX_ATTEMPTS, RESEND_VERIFICATION_WINDOW);

        // 1. Valkeyクールダウンチェック（60秒・メールアドレス単位）
        String cooldownKey = EMAIL_VERIFY_COOLDOWN_PREFIX + email;
        if (Boolean.TRUE.equals(redisTemplate.hasKey(cooldownKey))) {
            throw new BusinessException(AuthErrorCode.AUTH_006);
        }

        // クールダウンを設定（ユーザー有無に関わらず）
        redisTemplate.opsForValue().set(cooldownKey, "1", 60, TimeUnit.SECONDS);

        // 2. ユーザー検索（PENDING_VERIFICATION状態のみ）
        Optional<UserEntity> userOpt = userRepository.findByEmail(email);
        if (userOpt.isEmpty() || userOpt.get().getStatus() != UserEntity.UserStatus.PENDING_VERIFICATION) {
            // 情報漏洩防止: ユーザー不在でも同一レスポンス
            return ApiResponse.of(new MessageResponse("確認メールを送信しました"));
        }

        UserEntity user = userOpt.get();

        // 3. 新トークン生成
        String rawToken = SecureTokenGenerator.generate();
        String tokenHash = authTokenService.hashToken(rawToken);
        EmailVerificationTokenEntity verificationToken = EmailVerificationTokenEntity.builder()
                .userId(user.getId())
                .tokenHash(tokenHash)
                .expiresAt(LocalDateTime.now().plus(EMAIL_VERIFICATION_EXPIRY))
                .build();
        emailVerificationTokenRepository.save(verificationToken);

        // 4. イベント発行
        eventPublisher.publish(new EmailVerificationResentEvent(
                user.getId(), user.getEmail(), rawToken));

        return ApiResponse.of(new MessageResponse("確認メールを送信しました"));
    }
}
