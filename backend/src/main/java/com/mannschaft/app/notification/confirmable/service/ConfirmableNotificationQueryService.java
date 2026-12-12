package com.mannschaft.app.notification.confirmable.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.CommonErrorCode;
import com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard;
import com.mannschaft.app.common.storage.MediaUrlResolver;
import com.mannschaft.app.common.timezone.UserZoneLocalDateTimeParser;
import com.mannschaft.app.membership.ScopeType;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationRecipientPageResponse;
import com.mannschaft.app.notification.confirmable.dto.ConfirmableNotificationRecipientResponse;
import com.mannschaft.app.notification.confirmable.dto.MyConfirmableNotificationResponse;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationPriority;
import com.mannschaft.app.notification.confirmable.entity.ConfirmableNotificationRecipientEntity;
import com.mannschaft.app.notification.confirmable.entity.ConfirmedVia;
import com.mannschaft.app.notification.confirmable.entity.UnconfirmedVisibility;
import com.mannschaft.app.notification.confirmable.error.ConfirmableNotificationErrorCode;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRecipientRepository;
import com.mannschaft.app.notification.confirmable.repository.ConfirmableNotificationRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * F04.9 確認通知の参照・一覧取得を担当するサービス（読込専用）。
 *
 * <p>ファサード {@link ConfirmableNotificationService} から委譲される参照系処理を実装する。
 * 全メソッドが {@code @Transactional(readOnly=true)} で動作する。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ConfirmableNotificationQueryService {

    private final ConfirmableNotificationRepository notificationRepository;
    private final ConfirmableNotificationRecipientRepository recipientRepository;
    private final MediaUrlResolver mediaUrlResolver;
    /** 先行リリース（戦役 CMP-261201-2347 陣 A3-5b）: 閉鎖中は範囲外スコープ（委員会）の確認通知を保留中一覧から外す。 */
    private final ExtendedScopeTypeGuard extendedScopeTypeGuard;
    /**
     * CMP-261124-0159 PR-N（F00 §20.3.1・AC-0159-39）: 受信者本人の未確認一覧から、送り元が非公開チームで本人が
     * 正式メンバー以上でない確認通知を外す（共通の門の一括版 1 回）。
     */
    private final com.mannschaft.app.common.ScopeContentAccessGate scopeContentAccessGate;

    /**
     * 確認通知の詳細を取得する。
     *
     * @param notificationId 確認通知ID
     * @return 確認通知エンティティ
     */
    public ConfirmableNotificationEntity getDetail(Long notificationId) {
        return notificationRepository.findById(notificationId)
                .orElseThrow(() -> new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND));
    }

    /**
     * 確認通知の受信者一覧を取得する（ADMIN+ 用・全件）。
     *
     * <p>呼び出し側で ADMIN+ 権限チェック済みであること。
     * F04.9 Phase D の MEMBER 視点アクセスは
     * {@link #getRecipientsForMember(Long, Long)} を使用すること。</p>
     *
     * <p><b>CMP-260920-1040是正</b>: 従来は Entity を返し、Controller 側で
     * {@code ConfirmableNotificationMapper#toRecipientResponseList} を通していたが、そのマッピングが
     * LAZY な {@code recipient.getUser()} を関連経由で読むため、退会者（{@code UserEntity} の
     * {@code @SQLRestriction("deleted_at IS NULL")}）が1人でも含まれると
     * {@code EntityNotFoundException} になり一覧全体が 500 化していた（家老の検出・殿の確認）。
     * 本メソッドはネイティブ投影（{@link ConfirmableNotificationRecipientRepository#findRecipientRowsByNotificationId}）
     * から直接 DTO を組み立てることでこれを根治し、退会者は {@code withdrawn=true}
     * （表示名・アバターURLはNULL）の行として返す。</p>
     *
     * @param notificationId 確認通知ID
     * @return 受信者レスポンスリスト（除外者・確認済みも含む全件・退会者は withdrawn=true）
     */
    public List<ConfirmableNotificationRecipientResponse> getRecipients(Long notificationId) {
        // 通知の存在確認
        if (!notificationRepository.existsById(notificationId)) {
            throw new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND);
        }
        return recipientRepository.findRecipientRowsByNotificationId(notificationId).stream()
                .map(this::toRecipientResponse)
                .collect(Collectors.toList());
    }

    /**
     * CMP-260920-1040是正: ネイティブ投影の1行（id, user_id, display_name, avatar_url,
     * user_deleted_at, is_confirmed, confirmed_at, confirmed_via, excluded_at, created_at）を
     * {@link ConfirmableNotificationRecipientResponse} に変換する。退会者
     * （{@code user_deleted_at IS NOT NULL} または {@code LEFT JOIN} で該当行が無い）は
     * {@code withdrawn=true} とし、表示名・アバターURLは個人情報保護のため NULL のまま返す。
     * 在籍者のアバターはプロフィール画像の保存キーから署名付き表示URLに解決する。
     */
    private ConfirmableNotificationRecipientResponse toRecipientResponse(Object[] row) {
        return toRecipientResponse(row, false);
    }

    /**
     * @param maskConfirmationDetails true の場合 {@code confirmedAt}/{@code confirmedVia}/{@code excludedAt}
     *                                を NULL マスクする（{@code toRecipientPublicResponse} と同じ MEMBER 視点契約）。
     */
    private ConfirmableNotificationRecipientResponse toRecipientResponse(
            Object[] row, boolean maskConfirmationDetails) {
        Object userDeletedAt = row[4];
        boolean withdrawn = userDeletedAt != null || row[2] == null;
        return ConfirmableNotificationRecipientResponse.builder()
                .id(toLong(row[0]))
                .userId(toLong(row[1]))
                .displayName(withdrawn ? null : (String) row[2])
                .avatarUrl(withdrawn ? null : mediaUrlResolver.resolve((String) row[3]))
                .withdrawn(withdrawn)
                .isConfirmed(toBoolean(row[5]))
                .confirmedAt(maskConfirmationDetails ? null : toLocalDateTime(row[6]))
                .confirmedVia(maskConfirmationDetails || row[7] == null ? null
                        : ConfirmedVia.valueOf((String) row[7]))
                .excludedAt(maskConfirmationDetails ? null : toLocalDateTime(row[8]))
                .createdAt(toLocalDateTime(row[9]))
                .build();
    }

    /** JDBC ドライバによって Boolean/Byte/Integer と型が揺れる TINYINT(1) を安全に真偽値化する。 */
    private static Boolean toBoolean(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.intValue() != 0;
        }
        return Boolean.parseBoolean(value.toString());
    }

    /**
     * MySQL の JDBC ドライバが BIGINT を {@code java.math.BigInteger}/{@code Long} など揺れた型で
     * 返すことがあるため、{@code Number} 経由で安全に {@code Long} 化する。
     */
    private static Long toLong(Object value) {
        if (value == null) {
            return null;
        }
        return ((Number) value).longValue();
    }

    /**
     * CMP-260920-1040是正: ネイティブ投影の日時列は {@code java.sql.Timestamp} で返るため
     * {@code (LocalDateTime) row[i]} の直接キャストは {@link ClassCastException} になる
     * （前任のバグ。E2E-5/E2E-6/AC-59/AC-60 が 500 化していた）。
     * {@code hibernate.jdbc.time_zone: UTC} により Hibernate は UTC で読み書きするため、
     * native の Timestamp も UTC 起点であり、{@link java.sql.Timestamp#toLocalDateTime()}
     * はこの JVM の既定タイムゾーン（Asia/Tokyo）で壁時計化する。これは Entity 経由（Hibernate の
     * {@code UTC} タイムゾーン変換）で読んだ値と一致する。
     */
    private static LocalDateTime toLocalDateTime(Object value) {
        if (value == null) {
            return null;
        }
        if (value instanceof java.sql.Timestamp ts) {
            return ts.toLocalDateTime();
        }
        if (value instanceof LocalDateTime ldt) {
            return ldt;
        }
        throw new IllegalArgumentException(
                "Unsupported datetime projection type: " + value.getClass().getName());
    }

    /**
     * MEMBER 視点で確認通知の未確認者一覧を取得する（F04.9 Phase D）。
     *
     * <p>認可判定:
     * <ol>
     *   <li>通知が存在し、{@code unconfirmedVisibility = ALL_MEMBERS} であること</li>
     *   <li>呼び出しユーザーが当通知の受信者であること（除外者は不可）</li>
     * </ol>
     * いずれかを満たさない場合は {@link CommonErrorCode#COMMON_002}（403）を投げる。</p>
     *
     * <p>戻り値は <b>未確認かつ非除外</b> の受信者のみ。confirmedAt / confirmedVia / excludedAt は
     * NULL マスクして返す（{@code toRecipientResponse(row, true)} と同じ MEMBER 視点契約）。</p>
     *
     * <p><b>CMP-260920-1040是正</b>: 従来は {@code recipientRepository.findByConfirmableNotificationId}
     * で Entity を取得し、呼び出し元 Controller が {@code ConfirmableNotificationMapper#toRecipientPublicResponseList}
     * を通していたが、そのマッピングが LAZY な {@code recipient.getUser()} を関連経由で読むため、
     * 受信者（呼び出しユーザー自身の受信者判定を含む）に退会者が1人でも含まれると
     * {@code EntityNotFoundException} になり一覧全体が 500 化していた。
     * {@link #getRecipients(Long)} と同じネイティブ投影（{@link ConfirmableNotificationRecipientRepository#findRecipientRowsByNotificationId}）
     * から直接 DTO を組み立てることでこれを根治し、退会者は {@code withdrawn=true}
     * （表示名・アバターURLはNULL）の行として返す。</p>
     *
     * @param notificationId  確認通知ID
     * @param requesterUserId リクエスト元ユーザーID
     * @return 未確認・非除外の受信者レスポンスリスト（確認状態はマスク済み・退会者は withdrawn=true）
     */
    public List<ConfirmableNotificationRecipientResponse> getRecipientsForMember(
            Long notificationId, Long requesterUserId) {
        // 通知の存在確認
        ConfirmableNotificationEntity notification = notificationRepository.findById(notificationId)
                .orElseThrow(() -> new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND));

        // 公開範囲チェック: ALL_MEMBERS 以外は 403
        if (notification.getUnconfirmedVisibility() != UnconfirmedVisibility.ALL_MEMBERS) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        // ネイティブ投影で全行を取得（@SQLRestriction に左右されない。退会者も行として返る）
        List<Object[]> allRows = recipientRepository.findRecipientRowsByNotificationId(notificationId);

        // 呼び出しユーザーが受信者かつ非除外であることを確認（row: user_id=[1], excluded_at=[8]）
        boolean isRecipient = allRows.stream()
                .anyMatch(row -> requesterUserId.equals(row[1] == null ? null : ((Number) row[1]).longValue())
                        && row[8] == null);
        if (!isRecipient) {
            throw new BusinessException(CommonErrorCode.COMMON_002);
        }

        // 未確認かつ非除外の受信者のみ、確認状態をマスクして返す（row: is_confirmed=[5], excluded_at=[8]）
        return allRows.stream()
                .filter(row -> !Boolean.TRUE.equals(toBoolean(row[5])))
                .filter(row -> row[8] == null)
                .map(row -> toRecipientResponse(row, true))
                .collect(Collectors.toList());
    }

    /** 受信者一覧ページングの上限件数（AC-30）。 */
    public static final int MAX_RECIPIENT_PAGE_SIZE = 100;

    /**
     * CMP-260920-1040 受信者一覧をページングして取得する（軍議第8版確定稿 §9.5・AC-30・AC-59・AC-60）。
     *
     * <p>{@code size} は上限 {@value #MAX_RECIPIENT_PAGE_SIZE} に丸める。件数・{@code viewerRole} は
     * API が明示的に返す。</p>
     *
     * <p><b>CMP-260923-0954 W3b（認可を tx の外へ）</b>: 本メソッドは {@code AccessControlService} /
     * Gate に依存しない tx 本体である。スコープへの所属判定と ADMIN 判定は tx の外の
     * {@code ConfirmableNotificationRecipientPageFacade} が済ませ、結果（{@code requesterIsAdmin}）を引数で渡す。
     * 通知は本 tx の中で読み直す（認可の後に削除されていれば {@code NOT_FOUND}。不在IDと同一応答）。</p>
     *
     * @param notificationId   確認通知ID
     * @param requesterUserId  リクエスト元ユーザーID
     * @param requesterIsAdmin リクエスト元が通知のスコープの ADMIN 以上か（Facade が tx の外で判定済み）
     * @param page            ページ番号（0始まり）
     * @param size            ページサイズ
     * @param unconfirmedOnly 未確認者のみに絞り込むか
     * @return ページング済み受信者一覧の応答契約
     */
    public ConfirmableNotificationRecipientPageResponse getRecipientsPage(
            Long notificationId, Long requesterUserId, boolean requesterIsAdmin,
            int page, int size, boolean unconfirmedOnly) {
        ConfirmableNotificationEntity notification = getDetail(notificationId);

        // AC-30: size は上限 MAX_RECIPIENT_PAGE_SIZE に丸める（400 にはしない方式で固定）。
        int safeSize = size <= 0 ? MAX_RECIPIENT_PAGE_SIZE : Math.min(size, MAX_RECIPIENT_PAGE_SIZE);
        int safePage = Math.max(page, 0);
        Pageable pageable = PageRequest.of(safePage, safeSize);

        boolean isAdmin = requesterIsAdmin;
        boolean isCreator = notification.getCreatedBy() != null
                && notification.getCreatedBy().getId().equals(requesterUserId);

        ConfirmableNotificationRecipientPageResponse.ViewerRole viewerRole;
        if (isAdmin) {
            viewerRole = ConfirmableNotificationRecipientPageResponse.ViewerRole.ADMIN;
        } else if (isCreator) {
            viewerRole = ConfirmableNotificationRecipientPageResponse.ViewerRole.CREATOR;
        } else {
            viewerRole = ConfirmableNotificationRecipientPageResponse.ViewerRole.MEMBER;
        }

        // AC-59: 総件数・確認済み・未確認件数は「通知全体の値」（ページの中身によらず一定）。
        long totalElements = recipientRepository.countByConfirmableNotificationIdAndExcludedAtIsNull(notificationId);
        long confirmedCount = recipientRepository.countByConfirmableNotificationIdAndIsConfirmedTrue(notificationId);
        long unconfirmedCount = Math.max(0, totalElements - confirmedCount);

        List<ConfirmableNotificationRecipientResponse> items;
        if (viewerRole == ConfirmableNotificationRecipientPageResponse.ViewerRole.MEMBER) {
            // AC-60: MEMBER は unconfirmedVisibility=ALL_MEMBERS かつ自身が非除外の受信者のときだけ、
            // 未確認・非除外の一覧をページングで返す（範囲の外の人は漏れない）。
            if (notification.getUnconfirmedVisibility() != UnconfirmedVisibility.ALL_MEMBERS) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            boolean isRecipient = recipientRepository
                    .findByConfirmableNotificationIdAndUserId(notificationId, requesterUserId)
                    .filter(r -> !r.isExcluded())
                    .isPresent();
            if (!isRecipient) {
                throw new BusinessException(CommonErrorCode.COMMON_002);
            }
            // CMP-260920-1040是正: mapper 経由の Entity→DTO（user 関連の LAZY 読み）は退会者を含むと
            // EntityNotFoundException で 500 化するため、ネイティブ投影から直接 DTO を組み立てる。
            Page<Object[]> recipientRowPage = recipientRepository
                    .findUnconfirmedRecipientRowsPage(notificationId, pageable);
            items = recipientRowPage.getContent().stream()
                    .map(row -> toRecipientResponse(row, true))
                    .collect(Collectors.toList());
            // MEMBER 視点で見える範囲は「未確認・非除外」だけ（自分が見てよい範囲の外は漏らさない）。
            return ConfirmableNotificationRecipientPageResponse.builder()
                    .items(items)
                    .page(safePage)
                    .size(safeSize)
                    .totalElements(unconfirmedCount)
                    .confirmedCount(0L)
                    .unconfirmedCount(unconfirmedCount)
                    .viewerRole(viewerRole)
                    .build();
        }

        // CMP-260920-1040是正: ADMIN+/CREATOR 視点も同じ理由でネイティブ投影経由に揃える。
        Page<Object[]> recipientRowPage = unconfirmedOnly
                ? recipientRepository.findUnconfirmedRecipientRowsPage(notificationId, pageable)
                : recipientRepository.findRecipientRowsPage(notificationId, pageable);
        items = recipientRowPage.getContent().stream()
                .map(this::toRecipientResponse)
                .collect(Collectors.toList());

        return ConfirmableNotificationRecipientPageResponse.builder()
                .items(items)
                .page(safePage)
                .size(safeSize)
                .totalElements(totalElements)
                .confirmedCount(confirmedCount)
                .unconfirmedCount(unconfirmedCount)
                .viewerRole(viewerRole)
                .build();
    }

    /**
     * スコープ内の確認通知一覧を取得する（作成日時降順）。
     *
     * @param scopeType スコープ種別
     * @param scopeId   スコープID
     * @return 確認通知エンティティリスト
     */
    public List<ConfirmableNotificationEntity> listByScope(ScopeType scopeType, Long scopeId) {
        return notificationRepository.findByScopeTypeAndScopeIdOrderByCreatedAtDesc(scopeType, scopeId);
    }

    /**
     * ユーザーの未確認通知一覧を取得する（受信者視点）。
     *
     * @param userId ユーザーID
     * @return 未確認受信者エンティティリスト
     */
    public List<ConfirmableNotificationRecipientEntity> listPending(Long userId) {
        // 親の確認通知（親チーム上限の判定）と受信者 user（応答の表示名・アバター）を同じ SQL で取得する。LAZY による受信者ごとの
        // 追加の問い合わせを出さず、トランザクションの外の Mapper が遅延ロードに触れない（open-in-view 無効。CMP-261124-0159 PR-N）
        List<ConfirmableNotificationRecipientEntity> pending =
                recipientRepository.findPendingByUserIdWithNotificationAndUser(userId);
        if (extendedScopeTypeGuard.shouldExcludeOutOfScope()) {
            // 閉鎖中は範囲外スコープ（委員会）の確認通知を一覧から外す（拒否ではなく除外。陣 A3-5b）
            pending = pending.stream()
                    .filter(r -> !ExtendedScopeTypeGuard.isOutOfScopeType(r.getConfirmableNotification().getScopeType()))
                    .toList();
        }
        return excludeBeyondTeamContentCap(userId, pending);
    }

    /**
     * 送り元が非公開チームで、本人がそのチームの正式メンバー以上でない確認通知を外す（CMP-261124-0159 PR-N・F00 §20.3.1）。
     * 受信者行は今も在籍していることを示さないため、判定は門の一括版
     * {@link com.mannschaft.app.common.ScopeContentAccessGate#findTeamIdsBeyondContentCapWithoutExemption}（区分 (b)。
     * SYSTEM_ADMIN も免除しない。PR-SA）を 1 回だけ呼ぶ（件数・チーム数に比例しない）。公開側のチーム・TEAM 以外は従来どおり。
     */
    private List<ConfirmableNotificationRecipientEntity> excludeBeyondTeamContentCap(
            Long userId, List<ConfirmableNotificationRecipientEntity> pending) {
        List<Long> teamIds = pending.stream()
                .map(ConfirmableNotificationRecipientEntity::getConfirmableNotification)
                .filter(n -> n.getScopeType() == ScopeType.TEAM && n.getScopeId() != null)
                .map(ConfirmableNotificationEntity::getScopeId)
                .distinct()
                .toList();
        if (teamIds.isEmpty()) {
            return pending;
        }
        java.util.Set<Long> beyond = scopeContentAccessGate.findTeamIdsBeyondContentCapWithoutExemption(userId, teamIds);
        if (beyond == null || beyond.isEmpty()) {
            return pending;
        }
        return pending.stream()
                .filter(r -> r.getConfirmableNotification().getScopeType() != ScopeType.TEAM
                        || !beyond.contains(r.getConfirmableNotification().getScopeId()))
                .toList();
    }

    // -------------------------------------------------------------------------
    // CMP-261002-1602: 受信者本人の 1 件取得・要対応の未確認集計
    // -------------------------------------------------------------------------

    /**
     * 受信者本人が 1 件の確認通知を読む（{@code GET /api/v1/me/confirmable-notifications/{id}}）。
     *
     * <p><b>認可</b>: 受信者の行（{@code user_id} 一致・{@code excluded_at IS NULL}）があることを条件にする。
     * 受信者でない人・除外された人・他テナントの人・不在 ID は、すべて同じ 404
     * {@code CONFIRMABLE_NOTIFICATION_NOT_FOUND}（実在を漏らさない）。親の状態は問わず、CANCELLED / EXPIRED /
     * COMPLETED も 200 で返して {@code status} に載せる（FE は確認ボタンを出さない）。</p>
     *
     * <p>本メソッドは認可クラスに依存しない（W3b の tx 本体の規則）。受信者行そのものが本人宛ての ACL である。
     * スコープ表示名（{@code scopeName}）は他ドメインのリポジトリへ届くため、tx の外の
     * {@link MyConfirmableNotificationReader} が足す（本メソッドでは NULL）。</p>
     *
     * @param notificationId 確認通知ID（親）
     * @param userId         サーバ側で確定したログインユーザーID
     * @return 受信者向けの応答
     */
    public MyConfirmableNotificationResponse getForRecipient(Long notificationId, Long userId) {
        ConfirmableNotificationRecipientEntity recipient = recipientRepository
                .findByConfirmableNotificationIdAndUserId(notificationId, userId)
                .filter(r -> !r.isExcluded())
                .orElseThrow(() -> new BusinessException(ConfirmableNotificationErrorCode.NOT_FOUND));
        ConfirmableNotificationEntity notification = recipient.getConfirmableNotification();
        return MyConfirmableNotificationResponse.builder()
                .id(notification.getId())
                .title(notification.getTitle())
                .body(notification.getBody())
                .priority(notification.getPriority())
                .status(notification.getStatus())
                .scopeType(notification.getScopeType())
                .scopeId(notification.getScopeId())
                .deadlineAt(toOffset(notification.getDeadlineAt()))
                .actionUrl(notification.getActionUrl())
                .isConfirmed(Boolean.TRUE.equals(recipient.getIsConfirmed()))
                .confirmedAt(toOffset(recipient.getConfirmedAt()))
                .createdAt(toOffset(notification.getCreatedAt()))
                .build();
    }

    /**
     * CMP-261002-1602 AC1-11: 受信者本人（未除外）の行が届いた瞬間と、親のスコープを返す。
     *
     * <p>受信者本人向けの取得・確認の前に、tx を持たない {@code MyConfirmableNotificationReader} が
     * 「脱退より前に届いた通知か」を判定するために使う。受信者でない・除外・不在は空（呼び出し側が 404 に畳む）。
     * 受信者行の {@code created_at} はサーバの壁時計なので、その瞬間（{@link Instant}）で返す。</p>
     *
     * @param notificationId 確認通知ID（親）
     * @param userId         サーバ側で確定したログインユーザーID
     * @return 届いた瞬間と親のスコープ（受信者でなければ空）
     */
    public Optional<RecipientDelivery> findRecipientDelivery(Long notificationId, Long userId) {
        return recipientRepository.findByConfirmableNotificationIdAndUserId(notificationId, userId)
                .filter(r -> !r.isExcluded())
                .map(r -> new RecipientDelivery(
                        r.getConfirmableNotification().getScopeType(),
                        r.getConfirmableNotification().getScopeId(),
                        r.getCreatedAt() == null ? null
                                : r.getCreatedAt().atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toInstant()));
    }

    /**
     * 受信者行が届いた瞬間と親のスコープ（{@link #findRecipientDelivery} の結果）。
     *
     * @param scopeType   親のスコープ種別
     * @param scopeId     親のスコープID
     * @param deliveredAt 受信者行が届いた瞬間（不明なら null）
     */
    public record RecipientDelivery(ScopeType scopeType, Long scopeId, Instant deliveredAt) {
    }

    /**
     * 個人横断「要対応」の候補投影: 指定スコープ群のうち、本人に ACTIVE・未確認・未除外の確認通知がある
     * スコープ ID を返す（候補の絞り込み専用。最終取得の認可を代替しない）。
     *
     * @param scopeType スコープ種別（TEAM / ORGANIZATION）
     * @param scopeIds  候補スコープ ID
     * @param userId    本人
     * @return 該当スコープ ID
     */
    public List<Long> findUnconfirmedScopeIds(String scopeType, List<Long> scopeIds, Long userId) {
        ScopeType type = toActionRequiredScopeType(scopeType);
        if (type == null || scopeIds == null || scopeIds.isEmpty()) {
            return List.of();
        }
        return recipientRepository.findUnconfirmedScopeIds(type, scopeIds, userId);
    }

    /**
     * スコープ内で本人に宛てた ACTIVE・未確認・未除外の確認通知を、件数（COUNT）と直近 {@code limit} 件
     * （締切の近い順・締切なしは最後）の投影で返す。
     *
     * <p>呼び出し元（dashboard の {@code ScopeActionRequiredFacade}）は {@code CompletableFuture} の別スレッドから
     * 呼ぶため、エンティティを返さず COUNT とスカラー投影だけで組み立てる（遅延読み込みをしない）。
     * スコープへの所属はファサードの入口で検証済み。受信者行そのものが本人宛ての ACL であり、他人宛ては返らない。</p>
     */
    public UnconfirmedConfirmables getUnconfirmedForUserInScope(
            String scopeType, Long scopeId, Long userId, int limit) {
        ScopeType type = toActionRequiredScopeType(scopeType);
        if (type == null || scopeId == null) {
            return new UnconfirmedConfirmables(0, List.of());
        }
        long count = recipientRepository.countUnconfirmedForUserInScope(type, scopeId, userId);
        if (count == 0 || limit <= 0) {
            return new UnconfirmedConfirmables(count, List.of());
        }
        List<UnconfirmedConfirmableItem> items = recipientRepository
                .findUnconfirmedItemsForUserInScope(type, scopeId, userId, PageRequest.of(0, limit)).stream()
                .map(row -> new UnconfirmedConfirmableItem(
                        toLong(row[0]),
                        (String) row[1],
                        (ConfirmableNotificationPriority) row[2],
                        toOffset((LocalDateTime) row[3]),
                        toOffset((LocalDateTime) row[4])))
                .toList();
        return new UnconfirmedConfirmables(count, items);
    }

    /** 要対応の対象は今回チームと組織だけ（PLATFORM・COMMITTEE は別件で起票）。それ以外は null。 */
    private static ScopeType toActionRequiredScopeType(String scopeType) {
        if ("TEAM".equals(scopeType)) {
            return ScopeType.TEAM;
        }
        if ("ORGANIZATION".equals(scopeType)) {
            return ScopeType.ORGANIZATION;
        }
        return null;
    }

    /**
     * エンティティの壁時計（基準ゾーン {@link UserZoneLocalDateTimeParser#SERVER_ZONE}）を瞬間（オフセット付き）にする。
     */
    private static OffsetDateTime toOffset(LocalDateTime wallClock) {
        return wallClock == null ? null
                : wallClock.atZone(UserZoneLocalDateTimeParser.SERVER_ZONE).toOffsetDateTime();
    }

    /**
     * 未確認の確認通知の集計結果（件数 + 直近アイテム）。
     *
     * @param unconfirmedCount 未確認の総件数
     * @param items            直近アイテム（limit 件まで）
     */
    public record UnconfirmedConfirmables(long unconfirmedCount, List<UnconfirmedConfirmableItem> items) {
    }

    /**
     * 未確認の確認通知 1 件の投影。
     */
    public record UnconfirmedConfirmableItem(
            Long id,
            String title,
            ConfirmableNotificationPriority priority,
            OffsetDateTime deadlineAt,
            OffsetDateTime createdAt) {

        /**
         * 優先度の名前（NORMAL / HIGH / URGENT。無ければ NULL）。他ドメイン（dashboard）は確認通知の
         * エンティティ層の列挙型に触れず、この文字列を使う（D-1）。
         */
        public String priorityName() {
            return priority != null ? priority.name() : null;
        }
    }
}
