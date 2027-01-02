package com.mannschaft.app.membership.service;

import com.mannschaft.app.common.ApiResponse;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.NameResolverService;
import com.mannschaft.app.common.SecurityUtils;
import com.mannschaft.app.membership.CardStatus;
import com.mannschaft.app.membership.CheckinType;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.ScopeContentAccessGate;
import com.mannschaft.app.membership.MembershipErrorCode;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.membership.dto.CardStatusResponse;
import com.mannschaft.app.membership.dto.CheckinHistoryResponse;
import com.mannschaft.app.membership.dto.MemberCardDetailResponse;
import com.mannschaft.app.membership.dto.MemberCardListMeta;
import com.mannschaft.app.membership.dto.MemberCardListResponse;
import com.mannschaft.app.membership.dto.MemberCardResponse;
import com.mannschaft.app.membership.dto.QrTokenResponse;
import com.mannschaft.app.membership.dto.RegenerateResponse;
import com.mannschaft.app.membership.dto.VerifyRequest;
import com.mannschaft.app.membership.dto.VerifyResponse;
import com.mannschaft.app.membership.dto.SelfCheckinRequest;
import com.mannschaft.app.membership.dto.SelfCheckinResponse;
import com.mannschaft.app.membership.entity.CheckinLocationEntity;
import com.mannschaft.app.membership.entity.MemberCardCheckinEntity;
import com.mannschaft.app.membership.entity.MemberCardEntity;
import com.mannschaft.app.membership.event.MemberCheckedInEvent;
import com.mannschaft.app.membership.repository.CheckinLocationRepository;
import com.mannschaft.app.membership.repository.MemberCardCheckinRepository;
import com.mannschaft.app.membership.repository.MemberCardRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 会員証サービス。会員証のCRUD・QR認証・チェックイン管理を担当する。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemberCardService {

    /** ポイント読取用の検証済み共通会員証。更新処理の権限は表さない。 */
    public record VerifiedPlatformCard(Long userId, Long memberCardId, long expiresAtEpoch) { }

    /** activeな本人の共通会員証を確保する。停止済みカードは復活させない。 */
    public ApiResponse<com.mannschaft.app.membership.dto.PlatformCardResponse> ensureMyPlatformCard(Long actorUserId) {
        return platformCardService.ensure(actorUserId);
    }

    /** 共通会員QRを検証し、チェックイン等の副作用を起こさず本人を解決する。 */
    @Transactional(readOnly = true)
    public VerifiedPlatformCard verifyPlatformQr(String qrToken) {
        if (qrToken == null || qrToken.length() > 512) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_021);
        }
        QrTokenService.MemberCardTokenPayload payload = qrTokenService.parseMemberCardToken(qrToken);
        if (payload == null || !isCanonicalCardCode(payload.cardCode())
                || !qrTokenService.hasValidMemberCardTimes(payload)) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_021);
        }
        MemberCardEntity card = memberCardRepository.findByCardCodeAndDeletedAtIsNull(payload.cardCode())
                .filter(found -> found.getDeletedAt() == null)
                .orElseThrow(() -> new BusinessException(MembershipErrorCode.MEMBERSHIP_007));
        if (!qrTokenService.verifyMemberCardSignature(payload, card.getQrSecret())) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_006);
        }
        if (card.getScopeType() != ScopeType.PLATFORM || card.getScopeId() != null) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_012);
        }
        if (card.getStatus() != CardStatus.ACTIVE) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_003);
        }
        return new VerifiedPlatformCard(card.getUserId(), card.getId(), payload.expiresAt());
    }

    private boolean isCanonicalCardCode(String code) {
        if (code == null || code.length() != 36) {
            return false;
        }
        try {
            return java.util.UUID.fromString(code).toString().equalsIgnoreCase(code);
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private static final int CHECKIN_COOLDOWN_MINUTES = 5;

    private final MemberCardRepository memberCardRepository;
    private final MemberCardCheckinRepository checkinRepository;
    private final CheckinLocationRepository locationRepository;
    private final QrTokenService qrTokenService;
    private final ApplicationEventPublisher eventPublisher;
    private final NameResolverService nameResolverService;
    private final AccessControlService accessControlService;
    private final ScopeContentAccessGate scopeContentAccessGate;
    private final PlatformCardService platformCardService;

    /**
     * 自分の会員証一覧を取得する。
     *
     * @param userId ユーザーID
     * @return 会員証一覧
     */
    @Transactional(readOnly = true)
    public ApiResponse<List<MemberCardResponse>> getMyCards(Long userId) {
        List<MemberCardEntity> cards = memberCardRepository
                .findByUserIdAndDeletedAtIsNullOrderByIssuedAtAsc(userId);

        List<MemberCardResponse> responses = cards.stream()
                .map(this::toMemberCardResponse)
                .toList();

        return ApiResponse.of(responses);
    }

    /**
     * 会員証詳細を取得する。
     *
     * @param cardId 会員証ID
     * @param userId リクエストユーザーID
     * @return 会員証詳細
     */
    @Transactional(readOnly = true)
    public ApiResponse<MemberCardDetailResponse> getCardDetail(Long cardId, Long userId) {
        MemberCardEntity card = findCardOrThrow(cardId);

        // 本人 or そのスコープの ADMIN/DEPUTY_ADMIN なら閲覧可。権限なしは不在と同じ 404 に畳む（存在秘匿）
        requireOwnerOrScopeAdminOrConceal(card, userId);

        MemberCardDetailResponse response = new MemberCardDetailResponse(
                card.getId(),
                card.getScopeType().name(),
                buildScopeInfo(card),
                card.getCardNumber(),
                card.getDisplayName(),
                card.getStatus().name(),
                card.getIssuedAt(),
                card.getLastCheckinAt(),
                card.getCheckinCount(),
                0 // 将来実装: 監査ログからQR再生成回数を集計（AuditLogRepositoryにカウントメソッド追加が必要）
        );

        return ApiResponse.of(response);
    }

    /**
     * QRコード表示用トークンを取得する。
     *
     * @param cardId 会員証ID
     * @param userId リクエストユーザーID
     * @return QRトークン
     */
    @Transactional(readOnly = true)
    public ApiResponse<QrTokenResponse> getQrToken(Long cardId, Long userId) {
        MemberCardEntity card = findCardOrThrow(cardId);

        // 所有者以外は不在と同じ MEMBERSHIP_001（存在秘匿）。状態・ロール判定は所有者確認の後
        if (!card.getUserId().equals(userId)) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_001);
        }

        if (card.getStatus() != CardStatus.ACTIVE) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_003);
        }

        String qrToken = qrTokenService.generateMemberCardQrToken(card.getCardCode(), card.getQrSecret());
        String scopeName = resolveScopeName(card);

        QrTokenResponse response = new QrTokenResponse(
                card.getId(),
                qrToken,
                qrTokenService.getExpirySeconds(),
                card.getCardNumber(),
                card.getDisplayName(),
                card.getScopeType().name(),
                scopeName
        );

        return ApiResponse.of(response);
    }

    /**
     * QRコードを再生成する。qr_secretをリセットし、旧QRを無効化する。
     *
     * @param cardId 会員証ID
     * @param userId リクエストユーザーID
     * @return 再生成結果
     */
    @Transactional
    public ApiResponse<RegenerateResponse> regenerateQr(Long cardId, Long userId) {
        MemberCardEntity card = findCardOrThrow(cardId);

        // 所有者以外は不在と同じ MEMBERSHIP_001（存在秘匿）。状態・ロール判定は所有者確認の後
        if (!card.getUserId().equals(userId)) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_001);
        }

        // SUPPORTERロール以上であることを検証（GUEST不可）。
        // PLATFORM（運営）会員証には実テナントが無くロール判定の対象外（所有者本人であることは上で確認済み）。
        if (card.getScopeType() != ScopeType.PLATFORM
                && !accessControlService.hasRoleOrAbove(userId, card.getScopeId(), card.getScopeType().name(), "SUPPORTER")) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_004);
        }

        if (card.getStatus() != CardStatus.ACTIVE) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_003);
        }

        String newSecret = qrTokenService.generateSecret();
        card.regenerateQrSecret(newSecret);
        memberCardRepository.save(card);

        log.info("会員証QR再生成: cardId={}, userId={}", cardId, userId);

        RegenerateResponse response = new RegenerateResponse(
                card.getId(),
                "QRコードを再生成しました。以前のQRコードは無効になりました。",
                LocalDateTime.now()
        );

        return ApiResponse.of(response);
    }

    /**
     * QRスキャン認証（スタッフスキャン型）。
     *
     * @param request  認証リクエスト
     * @param adminUserId スキャンしたADMINのユーザーID
     * @return 認証結果
     */
    @Transactional
    public ApiResponse<VerifyResponse> verify(VerifyRequest request, Long adminUserId) {
        // 1. トークンパース
        QrTokenService.MemberCardTokenPayload payload =
                qrTokenService.parseMemberCardToken(request.getQrToken());
        if (payload == null) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_021);
        }

        // 2. 有効期限チェック
        if (qrTokenService.isTokenExpired(payload)) {
            return ApiResponse.of(VerifyResponse.failure("EXPIRED",
                    "QRコードの有効期限が切れています。会員証画面を再表示してください。"));
        }

        // 3. カード検索
        MemberCardEntity card = memberCardRepository
                .findByCardCodeAndDeletedAtIsNull(payload.cardCode())
                .orElse(null);
        if (card == null) {
            return ApiResponse.of(VerifyResponse.failure("CARD_NOT_FOUND",
                    "QRコードに対応する会員証が見つかりません。"));
        }

        // 4. 署名検証
        if (!qrTokenService.verifyMemberCardSignature(payload, card.getQrSecret())) {
            return ApiResponse.of(VerifyResponse.failure("INVALID_SIGNATURE",
                    "QRコードの署名が不正です。再生成された可能性があります。"));
        }

        // 5. スキャンしたユーザーがスコープの ADMIN/DEPUTY_ADMIN であることを検証。
        //    運営の共通会員証（PLATFORM・scopeId=null）は SYSTEM_ADMIN だけが読み取れる（F02.1 認証処理フロー 5）
        accessControlService.checkAdminOrAboveIncludingPlatform(
                adminUserId, card.getScopeId(), card.getScopeType().name());

        // 6. ステータスチェック
        if (card.getStatus() == CardStatus.SUSPENDED) {
            return ApiResponse.of(VerifyResponse.failure("SUSPENDED",
                    "この会員証は一時停止中です。"));
        }
        if (card.getStatus() == CardStatus.REVOKED) {
            return ApiResponse.of(VerifyResponse.failure("REVOKED",
                    "この会員証は無効化されています。"));
        }

        // 7. 二重スキャン防止
        checkDuplicateCheckin(card.getId());

        // 8. チェックイン記録
        MemberCardCheckinEntity checkin = MemberCardCheckinEntity.builder()
                .memberCardId(card.getId())
                .checkinType(CheckinType.STAFF_SCAN)
                .checkedInBy(adminUserId)
                .checkedInAt(LocalDateTime.now())
                .location(request.getLocation())
                .note(request.getNote())
                .build();
        checkinRepository.save(checkin);

        // 9. denormalize更新
        memberCardRepository.incrementCheckinCount(card.getId());

        // 10. イベント発行
        eventPublisher.publishEvent(new MemberCheckedInEvent(
                card.getId(), card.getUserId(), checkin.getId(),
                CheckinType.STAFF_SCAN, card.getScopeId(), card.getScopeType().name()));

        String scopeName = resolveScopeName(card);

        VerifyResponse.MemberCardInfo cardInfo = new VerifyResponse.MemberCardInfo(
                card.getId(), card.getCardNumber(), card.getDisplayName(),
                card.getStatus().name(), card.getScopeType().name(), scopeName,
                card.getCheckinCount() + 1, LocalDateTime.now()
        );
        VerifyResponse.CheckinInfo checkinInfo = new VerifyResponse.CheckinInfo(
                checkin.getId(), checkin.getCheckedInAt(), checkin.getLocation()
        );

        log.info("QRスキャン認証成功: cardId={}, adminUserId={}", card.getId(), adminUserId);

        return ApiResponse.of(VerifyResponse.success(cardInfo, checkinInfo, card.getIssuedAt()));
    }

    /**
     * セルフチェックインを実行する。
     *
     * @param request リクエスト
     * @param userId  ログインユーザーID
     * @return チェックイン結果
     */
    @Transactional
    public ApiResponse<SelfCheckinResponse> selfCheckin(SelfCheckinRequest request, Long userId) {
        // 1. 拠点トークンパース
        QrTokenService.LocationTokenPayload payload =
                qrTokenService.parseLocationToken(request.getLocationQrToken());
        if (payload == null) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_021);
        }

        // 2. 拠点検索
        CheckinLocationEntity location = locationRepository
                .findByLocationCodeAndDeletedAtIsNull(payload.locationCode())
                .orElse(null);
        if (location == null) {
            return ApiResponse.of(SelfCheckinResponse.failure("INVALID_LOCATION",
                    "拠点QRコードが無効です。"));
        }

        // 3. 拠点署名検証
        if (!qrTokenService.verifyLocationSignature(payload, location.getLocationSecret())) {
            return ApiResponse.of(SelfCheckinResponse.failure("INVALID_LOCATION",
                    "拠点QRコードが無効です。"));
        }

        // 4. 拠点有効チェック
        if (!location.getIsActive()) {
            return ApiResponse.of(SelfCheckinResponse.failure("LOCATION_INACTIVE",
                    "この拠点は現在利用できません。"));
        }

        // 5. ユーザーの会員証を検索
        MemberCardEntity card = memberCardRepository
                .findByUserIdAndScopeTypeAndScopeIdAndDeletedAtIsNull(
                        userId, location.getScopeType(), location.getScopeId())
                .orElse(null);
        if (card == null) {
            return ApiResponse.of(SelfCheckinResponse.failure("NOT_MEMBER",
                    "この施設のメンバーではありません。"));
        }

        // 6. ステータスチェック
        if (card.getStatus() == CardStatus.SUSPENDED) {
            return ApiResponse.of(SelfCheckinResponse.failure("CARD_SUSPENDED",
                    "会員証が一時停止中です。"));
        }
        if (card.getStatus() == CardStatus.REVOKED) {
            return ApiResponse.of(SelfCheckinResponse.failure("CARD_REVOKED",
                    "会員証が無効化されています。"));
        }

        // 7. 二重チェックイン防止
        checkDuplicateCheckin(card.getId());

        // 8. チェックイン記録
        MemberCardCheckinEntity checkin = MemberCardCheckinEntity.builder()
                .memberCardId(card.getId())
                .checkinType(CheckinType.SELF)
                .checkinLocationId(location.getId())
                .checkedInAt(LocalDateTime.now())
                .location(location.getName())
                .build();
        checkinRepository.save(checkin);

        // 9. denormalize更新
        memberCardRepository.incrementCheckinCount(card.getId());

        // 10. イベント発行
        eventPublisher.publishEvent(new MemberCheckedInEvent(
                card.getId(), card.getUserId(), checkin.getId(),
                CheckinType.SELF, card.getScopeId(), card.getScopeType().name()));

        String scopeName = resolveScopeName(card);

        SelfCheckinResponse.CheckinInfo checkinInfo = new SelfCheckinResponse.CheckinInfo(
                checkin.getId(), checkin.getCheckedInAt(), location.getName()
        );
        SelfCheckinResponse.MemberCardInfo cardInfo = new SelfCheckinResponse.MemberCardInfo(
                card.getId(), card.getCardNumber(), card.getScopeType().name(), scopeName
        );

        String message = String.format("チェックインしました。%s %s", scopeName, location.getName());

        log.info("セルフチェックイン成功: cardId={}, locationId={}", card.getId(), location.getId());

        return ApiResponse.of(SelfCheckinResponse.success(checkinInfo, cardInfo, message));
    }

    /**
     * チーム/組織の会員証一覧を取得する。
     *
     * <p>会員証一覧は会員氏名（displayName）とカード番号を含む機微情報であり、
     * スコープの ADMIN/DEPUTY_ADMIN（会員管理権限を持つ管理者）のみ閲覧できる。
     * 任意の認証ユーザーが任意スコープの会員情報を {@code ?q=} で列挙することを防ぐため、
     * 取得処理の冒頭で操作者がスコープ管理者であることを必須とする（違反時は 403 COMMON_002）。
     * これにより他スコープ ID を指定した横断列挙も拒否される。</p>
     *
     * @param currentUserId 操作者ユーザーID（認可検証に使用）
     * @param scopeType     スコープ種別
     * @param scopeId       スコープID
     * @param status        ステータスフィルタ
     * @param q             検索クエリ
     * @return 会員証一覧とメタ情報
     */
    @Transactional(readOnly = true)
    public Map<String, Object> getScopeMemberCards(Long currentUserId, ScopeType scopeType, Long scopeId,
                                                    CardStatus status, String q) {
        // 認可: スコープの ADMIN/DEPUTY_ADMIN のみ。非管理者・非メンバー・他スコープ指定は 403。
        scopeContentAccessGate.checkScopeAdminOrAboveContentAccess(currentUserId, scopeId, scopeType.name());

        List<MemberCardEntity> cards;
        if (q != null && !q.isBlank()) {
            cards = memberCardRepository.findByScopeAndStatusWithSearch(scopeType, scopeId, status, q);
        } else {
            cards = memberCardRepository.findByScopeAndStatus(scopeType, scopeId, status);
        }

        List<MemberCardListResponse> responses = cards.stream()
                .map(card -> new MemberCardListResponse(
                        card.getId(), card.getUserId(), card.getCardNumber(),
                        card.getDisplayName(), card.getStatus().name(),
                        card.getIssuedAt(), card.getLastCheckinAt(), card.getCheckinCount()))
                .toList();

        // ステータス別件数
        Map<CardStatus, Long> statusCounts = new HashMap<>();
        statusCounts.put(CardStatus.ACTIVE, 0L);
        statusCounts.put(CardStatus.SUSPENDED, 0L);
        statusCounts.put(CardStatus.REVOKED, 0L);
        memberCardRepository.countByScopeGroupByStatus(scopeType, scopeId)
                .forEach(row -> statusCounts.put((CardStatus) row[0], (Long) row[1]));

        MemberCardListMeta meta = new MemberCardListMeta(
                statusCounts.get(CardStatus.ACTIVE),
                statusCounts.get(CardStatus.SUSPENDED),
                statusCounts.get(CardStatus.REVOKED)
        );

        Map<String, Object> result = new HashMap<>();
        result.put("data", responses);
        result.put("meta", meta);
        return result;
    }

    /**
     * 会員証を一時停止する。
     *
     * <p>認可根治戦役 Wave3-B9: 旧実装は認可ゼロ（任意の認証ユーザーが任意 cardId を
     * 一時停止できた）。本 EP は scope を宣言する query パラメータを持たない「ID 直指定」EP
     * のため、entity 由来 scope に非所属なら越境 cardId の存在を秘匿するため通常の 403 ではなく
     * 会員証の NOT_FOUND コード（404）を投げ、所属しているが ADMIN でない場合は 403
     * （incident ドメイン {@code requireMemberOrConceal} と同じ設計判断。会員証の停止/解除は管理操作）。</p>
     *
     * @param cardId 会員証ID
     * @return ステータス変更結果
     */
    @Transactional
    public ApiResponse<CardStatusResponse> suspend(Long cardId) {
        MemberCardEntity card = findCardOrThrow(cardId);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        requireScopeAccess(card, currentUserId);

        if (card.getStatus() == CardStatus.SUSPENDED) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_016);
        }
        if (card.getStatus() == CardStatus.REVOKED) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_009);
        }

        card.suspend();
        memberCardRepository.save(card);

        log.info("会員証一時停止: cardId={}", cardId);

        return ApiResponse.of(new CardStatusResponse(
                card.getId(), card.getStatus().name(), card.getSuspendedAt()));
    }

    /**
     * 会員証の一時停止を解除する。
     *
     * <p>認可根治戦役 Wave3-B9: 旧実装は認可ゼロだった。suspend と対称の
     * requireMemberOrConceal（404）+ checkAdminOrAbove（403）パターンを使う。</p>
     *
     * @param cardId 会員証ID
     * @return ステータス変更結果
     */
    @Transactional
    public ApiResponse<CardStatusResponse> reactivate(Long cardId) {
        MemberCardEntity card = findCardOrThrow(cardId);
        Long currentUserId = SecurityUtils.getCurrentUserId();
        requireScopeAccess(card, currentUserId);

        if (card.getStatus() == CardStatus.REVOKED) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_017);
        }
        if (card.getStatus() != CardStatus.SUSPENDED) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_018);
        }

        card.reactivate();
        memberCardRepository.save(card);

        log.info("会員証一時停止解除: cardId={}", cardId);

        return ApiResponse.of(new CardStatusResponse(
                card.getId(), card.getStatus().name(), card.getSuspendedAt()));
    }

    /**
     * チェックイン履歴を取得する。
     *
     * @param cardId 会員証ID
     * @param userId リクエストユーザーID
     * @param from   開始日時
     * @param to     終了日時
     * @return チェックイン履歴
     */
    @Transactional(readOnly = true)
    public ApiResponse<List<CheckinHistoryResponse>> getCheckinHistory(
            Long cardId, Long userId, LocalDateTime from, LocalDateTime to) {
        MemberCardEntity card = findCardOrThrow(cardId);

        // 本人 or そのスコープの ADMIN/DEPUTY_ADMIN なら閲覧可。権限なしは不在と同じ 404 に畳む（存在秘匿）
        requireOwnerOrScopeAdminOrConceal(card, userId);

        if (from == null) {
            from = LocalDateTime.now().minusDays(30);
        }
        if (to == null) {
            to = LocalDateTime.now();
        }

        List<MemberCardCheckinEntity> checkins = checkinRepository
                .findByMemberCardIdAndCheckedInAtBetweenOrderByCheckedInAtDesc(cardId, from, to);

        // スタッフIDをバッチ取得（N+1回避）
        List<Long> staffIds = checkins.stream()
                .map(MemberCardCheckinEntity::getCheckedInBy)
                .filter(id -> id != null)
                .distinct()
                .toList();
        Map<Long, String> staffNames = nameResolverService.resolveUserDisplayNames(staffIds);

        List<CheckinHistoryResponse> responses = checkins.stream()
                .map(c -> new CheckinHistoryResponse(
                        c.getId(),
                        c.getCheckinType().name(),
                        c.getCheckedInAt(),
                        c.getCheckedInBy() != null ? staffNames.get(c.getCheckedInBy()) : null,
                        c.getLocation(),
                        card.getCardNumber(),
                        card.getDisplayName()))
                .toList();

        return ApiResponse.of(responses);
    }

    /**
     * チーム全体のチェックイン履歴を取得する。
     *
     * <p>認可根治戦役 Wave3-B9: 旧実装は認可ゼロ（任意の認証ユーザーが任意スコープの
     * チェックイン履歴＝会員氏名を含む機微情報を取得できた）。本 EP はスコープが呼び出し元
     * から明示的に宣言される（path の scopeId/scopeType）ため、その scope で
     * checkAdminOrAbove する（getScopeMemberCards と同じ設計判断）。</p>
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @param from      開始日時
     * @param to        終了日時
     * @return チェックイン履歴
     */
    @Transactional(readOnly = true)
    public ApiResponse<List<CheckinHistoryResponse>> getScopeCheckins(
            ScopeType scopeType, Long scopeId, LocalDateTime from, LocalDateTime to) {
        scopeContentAccessGate.checkScopeAdminOrAboveContentAccess(SecurityUtils.getCurrentUserId(), scopeId, scopeType.name());

        if (from == null) {
            from = LocalDateTime.now().minusDays(30);
        }
        if (to == null) {
            to = LocalDateTime.now();
        }

        List<MemberCardCheckinEntity> checkins = checkinRepository
                .findByScopeAndPeriod(scopeType, scopeId, from, to);

        // スタッフIDをバッチ取得（N+1回避）
        List<Long> staffIds = checkins.stream()
                .map(MemberCardCheckinEntity::getCheckedInBy)
                .filter(id -> id != null)
                .distinct()
                .toList();
        Map<Long, String> staffNames = nameResolverService.resolveUserDisplayNames(staffIds);

        // カードIDからカード情報を取得するためのマップ
        Map<Long, MemberCardEntity> cardMap = new HashMap<>();

        List<CheckinHistoryResponse> responses = checkins.stream()
                .map(c -> {
                    MemberCardEntity card = cardMap.computeIfAbsent(c.getMemberCardId(),
                            id -> memberCardRepository.findById(id).orElse(null));
                    return new CheckinHistoryResponse(
                            c.getId(),
                            c.getCheckinType().name(),
                            c.getCheckedInAt(),
                            c.getCheckedInBy() != null ? staffNames.get(c.getCheckedInBy()) : null,
                            c.getLocation(),
                            card != null ? card.getCardNumber() : null,
                            card != null ? card.getDisplayName() : null);
                })
                .toList();

        return ApiResponse.of(responses);
    }

    // ========== private methods ==========

    private MemberCardEntity findCardOrThrow(Long cardId) {
        return memberCardRepository.findByIdAndDeletedAtIsNull(cardId)
                .orElseThrow(() -> new BusinessException(MembershipErrorCode.MEMBERSHIP_001));
    }

    /**
     * 認可根治戦役 Wave3-B9: suspend/reactivate のように scope を宣言する query パラメータを
     * 持たない「ID 直指定」EP で使う BOLA ガード。entity 由来 scope の非メンバーは越境 cardId の
     * 存在を秘匿するため、通常の {@code checkAdminOrAbove}（403）ではなく会員証の NOT_FOUND
     * コード（404）を投げる（incident ドメイン {@code requireMemberOrConceal} と同じ設計）。
     */
    /**
     * suspend/reactivate の認可。PLATFORM（運営）会員証には実テナント（チーム/組織）が無く、
     * ScopeType 由来のメンバー・ロール判定を行えない（ScopeType に PLATFORM が無い）ため、
     * 所有者本人のみ可とし、他人には存在を秘匿して NOT_FOUND を返す。
     * TEAM / ORGANIZATION は従来どおり（メンバー判定 404 + ADMIN 以上 403）。
     */
    private void requireScopeAccess(MemberCardEntity card, Long currentUserId) {
        if (card.getScopeType() == ScopeType.PLATFORM) {
            if (!card.getUserId().equals(currentUserId)) {
                throw new BusinessException(MembershipErrorCode.MEMBERSHIP_001);
            }
            return;
        }
        requireMemberOrConceal(card, currentUserId);
        accessControlService.checkAdminOrAbove(currentUserId, card.getScopeId(), card.getScopeType().name());
    }

    /**
     * 本人、またはその会員証のスコープの ADMIN/DEPUTY_ADMIN のみ通す。それ以外は会員証不在と同じ
     * MEMBERSHIP_001（404）を投げ、他人の会員証の存在を秘匿する。PLATFORM 会員証は本人のみ。
     * 共通部品 {@code checkOwnerOrAdmin}（403 COMMON_002）は存在を漏らすため使わない。
     */
    private void requireOwnerOrScopeAdminOrConceal(MemberCardEntity card, Long userId) {
        if (card.getUserId().equals(userId)) {
            return;
        }
        // 非公開チームでは、在籍を失ってロールだけ残った元管理者にもチーム上限を AND する（CMP-261124-0159）。
        boolean admin = card.getScopeType() != ScopeType.PLATFORM
                && accessControlService.isAdminOrAbove(userId, card.getScopeId(), card.getScopeType().name())
                && !scopeContentAccessGate.isBeyondTeamContentCap(userId, card.getScopeId(), card.getScopeType().name());
        if (!admin) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_001);
        }
    }

    private void requireMemberOrConceal(MemberCardEntity card, Long currentUserId) {
        if (!scopeContentAccessGate.canAccessScopeContent(currentUserId, card.getScopeId(), card.getScopeType().name())) {
            throw new BusinessException(MembershipErrorCode.MEMBERSHIP_001);
        }
    }

    private void checkDuplicateCheckin(Long cardId) {
        checkinRepository.findTopByMemberCardIdOrderByCheckedInAtDesc(cardId)
                .ifPresent(lastCheckin -> {
                    LocalDateTime cooldownThreshold = LocalDateTime.now()
                            .minusMinutes(CHECKIN_COOLDOWN_MINUTES);
                    if (lastCheckin.getCheckedInAt().isAfter(cooldownThreshold)) {
                        throw new BusinessException(MembershipErrorCode.MEMBERSHIP_010);
                    }
                });
    }

    private MemberCardResponse toMemberCardResponse(MemberCardEntity card) {
        return new MemberCardResponse(
                card.getId(),
                card.getScopeType().name(),
                buildScopeInfo(card),
                card.getCardNumber(),
                card.getDisplayName(),
                card.getStatus().name(),
                card.getIssuedAt(),
                card.getLastCheckinAt(),
                card.getCheckinCount()
        );
    }

    private MemberCardResponse.ScopeInfo buildScopeInfo(MemberCardEntity card) {
        if (card.getScopeType() == ScopeType.PLATFORM) {
            return null;
        }
        String scopeName = nameResolverService.resolveScopeName(card.getScopeType().name(), card.getScopeId());
        return new MemberCardResponse.ScopeInfo(card.getScopeId(), scopeName);
    }

    private String resolveScopeName(MemberCardEntity card) {
        if (card.getScopeType() == ScopeType.PLATFORM) {
            return "Mannschaft";
        }
        return nameResolverService.resolveScopeName(card.getScopeType().name(), card.getScopeId());
    }
}
