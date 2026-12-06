package com.mannschaft.app.signage.service;

import com.fasterxml.jackson.annotation.JsonUnwrapped;
import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.MembersOnlyTeamQuery;
import com.mannschaft.app.common.security.IpAllowList;
import com.mannschaft.app.common.token.IssuedToken;
import com.mannschaft.app.common.token.SecretTokenVault;
import com.mannschaft.app.signage.SignageErrorCode;
import com.mannschaft.app.signage.entity.SignageAccessTokenEntity;
import com.mannschaft.app.signage.entity.SignageScreenEntity;
import com.mannschaft.app.signage.repository.SignageAccessTokenRepository;
import com.mannschaft.app.signage.repository.SignageScreenRepository;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * デジタルサイネージ アクセストークン管理サービス。
 * トークンの発行・一覧・無効化・検証を担う。
 */
@Slf4j
@Service
@Transactional(readOnly = true)
@RequiredArgsConstructor
public class SignageAccessTokenService {

    private final SignageAccessTokenRepository tokenRepository;
    private final SignageScreenRepository screenRepository;
    private final AccessControlService accessControlService;
    private final SecretTokenVault vault;
    /** CMP-261124-0159: 画面の所属チームが非公開チーム（メンバー限定）かの判定（F00 §20.5.3 サイネージ行）。 */
    private final MembersOnlyTeamQuery membersOnlyTeamQuery;

    /** 画面のスコープ種別のうちチームを表す値。 */
    private static final String SCOPE_TEAM = "TEAM";

    // ========================================
    // DTO 定義
    // ========================================

    /**
     * トークン発行リクエスト DTO。
     */
    public record IssueSignageTokenRequest(
            @NotBlank
            @Size(min = 1, max = 100)
            @Schema(requiredMode = Schema.RequiredMode.REQUIRED)
            String name,
            /** 許可IPアドレスリスト（CIDR表記可。nullの場合は全許可） */
            List<String> allowedIps,
            /** トークン有効期限（nullの場合は無期限） */
            LocalDateTime expiredAt
    ) {}

    /**
     * トークン一覧・参照用レスポンス DTO。平文トークンは含まない（保存しているのはハッシュだけ）。
     */
    public record SignageAccessTokenResponse(
            Long id,
            Long screenId,
            String name,
            Boolean isActive,
            List<String> allowedIps,
            LocalDateTime expiredAt,
            LocalDateTime createdAt
    ) {}

    /**
     * トークン発行レスポンス DTO。平文トークンはこの応答でだけ一度返す（再表示はできない）。
     * 一覧と同じ項目を {@link JsonUnwrapped} で平らに合成する（日時などの宣言を重複させない）。
     */
    public record SignageAccessTokenIssuedResponse(
            String token,
            @JsonUnwrapped SignageAccessTokenResponse info
    ) {}

    // ========================================
    // 公開メソッド
    // ========================================

    /**
     * アクセストークンを発行する。
     * 金庫で乱数トークンを生成し、SHA-256 ハッシュだけを DBに永続化する。平文はこの応答でだけ返す。
     *
     * @param screenId  画面ID
     * @param createdBy 発行者ユーザーID
     * @param req       発行リクエスト
     * @return 発行したトークンレスポンス（平文入り。この応答でだけ返る）
     */
    @Transactional
    public SignageAccessTokenIssuedResponse issueToken(Long screenId, Long createdBy, IssueSignageTokenRequest req) {
        // 画面の存在確認
        SignageScreenEntity screen = screenRepository.findByIdAndDeletedAtIsNull(screenId)
                .orElseThrow(() -> new BusinessException(SignageErrorCode.SIGNAGE_001));

        // 認可: 当該画面スコープの ADMIN/DEPUTY_ADMIN のみトークン発行可能
        accessControlService.checkAdminOrAbove(createdBy, screen.getScopeId(), screen.getScopeType());

        // CMP-261124-0159: 非公開チームの画面にはトークンを発行しない（判定順: 既存の認可 → 公開範囲。F00 §20.5.3）。
        // トークンは未ログインの端末に画面の中身を開く capability のため、メンバー限定のチームでは配らない。
        if (isMembersOnlyTeamScreen(screen)) {
            throw new BusinessException(SignageErrorCode.SIGNAGE_009);
        }

        // 許可IPの書式検証（表示時に照合できない値を黙って保存しない。JSON 列を壊す値もここで弾く）
        validateAllowedIps(req.allowedIps());

        // 乱数トークン生成（平文は応答にだけ載せ、保存するのはハッシュのみ）
        IssuedToken issuedToken = vault.issueBase64Url();

        // 許可IPリストをJSON文字列に変換（簡易実装: JSON配列形式）
        String allowedIpsJson = buildAllowedIpsJson(req.allowedIps());

        SignageAccessTokenEntity entity = SignageAccessTokenEntity.builder()
                .screenId(screenId)
                .tokenHash(issuedToken.hash())
                .name(req.name())
                .createdBy(createdBy)
                .allowedIps(allowedIpsJson)
                .expiredAt(req.expiredAt())
                .build();

        SignageAccessTokenEntity saved = tokenRepository.save(entity);
        log.info("サイネージトークン発行: id={}, screenId={}, name={}", saved.getId(), screenId, req.name());
        return new SignageAccessTokenIssuedResponse(issuedToken.plaintext(), toResponse(saved));
    }

    /**
     * 画面に紐づくトークン一覧を取得する。
     *
     * @param screenId 画面ID
     * @param actor    操作者ユーザーID
     * @return トークンレスポンス一覧
     */
    public List<SignageAccessTokenResponse> listTokens(Long screenId, Long actor) {
        // 認可: 当該画面スコープの ADMIN/DEPUTY_ADMIN のみトークン一覧取得可能
        checkScreenAdmin(screenId, actor);

        return tokenRepository.findByScreenId(screenId)
                .stream()
                .map(this::toResponse)
                .toList();
    }

    /**
     * トークンを論理無効化する（isActive=false に更新）。
     *
     * @param id    トークンID
     * @param actor 操作者ユーザーID
     */
    @Transactional
    public void revokeToken(Long id, Long actor) {
        SignageAccessTokenEntity entity = findTokenOrThrow(id);

        // 認可: トークンが属する画面スコープの ADMIN/DEPUTY_ADMIN のみ無効化可能（BOLA遮断）
        checkScreenAdmin(entity.getScreenId(), actor);

        entity.deactivate();
        tokenRepository.save(entity);
        log.info("サイネージトークン無効化: id={}", id);
    }

    /**
     * トークン文字列（平文）を検証し、有効なトークンエンティティを返す。ハッシュで照合する。
     *
     * <p>受け付けるのは「存在し」「無効化されておらず（{@code isActive=true}）」
     * 「有効期限を過ぎていない」「許可IP（{@code allowedIps}）が指定されていれば送信元がその範囲内」
     * のトークンのみである。いずれの条件を満たさない場合も同一の SIGNAGE_002 を返し、
     * 失敗理由を呼び出し側に区別させない（IP 拒否だけ別応答にすると「トークンは実在する」ことを
     * 教える存在オラクルになる）。</p>
     *
     * @param token    トークン文字列
     * @param clientIp 送信元 IP。{@link com.mannschaft.app.common.security.TrustedProxyClientIpResolver}
     *                 で決めた値を渡すこと（X-Forwarded-For の左端を渡してはならない）
     * @return 有効なトークンエンティティ
     */
    public SignageAccessTokenEntity validateToken(String token, String clientIp) {
        // isActive=true のトークンを取得
        SignageAccessTokenEntity entity = tokenRepository.findByTokenHashAndIsActiveTrue(vault.hash(token))
                .orElseThrow(() -> new BusinessException(SignageErrorCode.SIGNAGE_002));

        // 有効期限が満了したトークンは受け付けない（発行時に指定された期限を entity から判定する）
        if (entity.isExpired(LocalDateTime.now())) {
            throw new BusinessException(SignageErrorCode.SIGNAGE_002);
        }

        // CMP-261124-0159: 利用時にも画面の所属チームの公開範囲を確かめる（多層防御・F00 §20.5.3）。
        // 非公開化・是正 migration の取りこぼしで有効のまま残ったトークンでも、無効トークンと同一の SIGNAGE_002 にし、
        // 画面情報・スロット・緊急メッセージを返さない（拒否理由から公開範囲の段を推測させない）。
        boolean cappedScreen = screenRepository.findScopeIncludingDeletedById(entity.getScreenId())
                .map(this::isMembersOnlyTeamScreen)
                .orElse(false);
        if (cappedScreen) {
            throw new BusinessException(SignageErrorCode.SIGNAGE_002);
        }

        // 許可IPが指定されたトークンは、送信元がその範囲内でなければ受け付けない（未指定は全許可）
        List<String> allowedIps = parseAllowedIps(entity.getAllowedIps());
        if (!allowedIps.isEmpty() && !IpAllowList.of(allowedIps).contains(clientIp)) {
            log.warn("サイネージトークン IP 制限で拒否: id={}, clientIp={}", entity.getId(), clientIp);
            throw new BusinessException(SignageErrorCode.SIGNAGE_002);
        }

        log.debug("サイネージトークン検証成功: id={}", entity.getId());
        return entity;
    }

    /**
     * チームの全画面のアクセストークン（期限なしを含む）を一括で無効化する（CMP-261124-0159・F00 §20.5.3）。
     *
     * <p>非公開化フロー（F01.2 03・PR-T の {@code TeamVisibilityTransitionFacade}）が呼ぶ。問い合わせは UPDATE 1 本で、
     * 画面数・トークン数に比例しない。既に無効なトークンは数えない。</p>
     *
     * @param teamId チーム ID
     * @return 無効化したトークンの件数
     */
    @Transactional
    public int deactivateTokensForTeam(Long teamId) {
        if (teamId == null) {
            return 0;
        }
        int count = tokenRepository.deactivateActiveTokensByTeam(teamId);
        log.info("サイネージトークン一括無効化（非公開化）: teamId={}, count={}", teamId, count);
        return count;
    }

    // ========================================
    // 内部メソッド
    // ========================================

    /**
     * 指定画面のスコープに対し、操作者が ADMIN/DEPUTY_ADMIN であることを検証する。
     * 画面が存在しなければ SIGNAGE_001、権限が無ければ COMMON_002（403）をスローする。
     *
     * @param screenId 画面ID
     * @param actor    操作者ユーザーID
     */
    private boolean isMembersOnlyTeamScreen(SignageScreenEntity screen) {
        return isMembersOnlyTeamScope(screen.getScopeType(), screen.getScopeId());
    }

    private boolean isMembersOnlyTeamScreen(SignageScreenRepository.ScreenScopeView screen) {
        return isMembersOnlyTeamScope(screen.getScopeType(), screen.getScopeId());
    }

    private boolean isMembersOnlyTeamScope(String scopeType, Long scopeId) {
        return SCOPE_TEAM.equals(scopeType)
                && membersOnlyTeamQuery.findMembersOnlyTeamIds(List.of(scopeId)).contains(scopeId);
    }

    private void checkScreenAdmin(Long screenId, Long actor) {
        SignageScreenEntity screen = screenRepository.findByIdAndDeletedAtIsNull(screenId)
                .orElseThrow(() -> new BusinessException(SignageErrorCode.SIGNAGE_001));
        accessControlService.checkAdminOrAbove(actor, screen.getScopeId(), screen.getScopeType());
    }

    /**
     * IDでトークンを取得する。見つからない場合は SIGNAGE_005 例外をスローする。
     */
    private SignageAccessTokenEntity findTokenOrThrow(Long id) {
        return tokenRepository.findById(id)
                .orElseThrow(() -> new BusinessException(SignageErrorCode.SIGNAGE_005));
    }

    /**
     * 許可IPリストの各項目が単一IPまたはCIDR（IPv4/IPv6）であることを検証する。
     * 不正な値を含む場合は SIGNAGE_010 をスローする。
     */
    private void validateAllowedIps(List<String> allowedIps) {
        if (allowedIps == null) {
            return;
        }
        for (String entry : allowedIps) {
            if (!IpAllowList.isValidEntry(entry)) {
                throw new BusinessException(SignageErrorCode.SIGNAGE_010);
            }
        }
    }

    /**
     * 許可IPリストをJSON配列文字列に変換する。
     * nullまたは空リストの場合はnullを返す（全許可）。
     */
    private String buildAllowedIpsJson(List<String> allowedIps) {
        if (allowedIps == null || allowedIps.isEmpty()) {
            return null;
        }
        // 簡易JSON配列生成（Jackson非依存）
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < allowedIps.size(); i++) {
            if (i > 0) sb.append(",");
            // 値は validateAllowedIps で IP / CIDR の文字種に限定済み（引用符・バックスラッシュを含まない）
            sb.append("\"").append(allowedIps.get(i).trim()).append("\"");
        }
        sb.append("]");
        return sb.toString();
    }

    /**
     * エンティティをレスポンス DTO に変換する。
     * expiredAt は永続化された Entity の値をそのまま返す（NULL は無期限）。
     */
    private SignageAccessTokenResponse toResponse(SignageAccessTokenEntity e) {
        // allowedIps JSON文字列をリストに変換（簡易実装）
        List<String> ips = parseAllowedIps(e.getAllowedIps());
        return new SignageAccessTokenResponse(
                e.getId(),
                e.getScreenId(),
                e.getName(),
                e.getIsActive(),
                ips,
                e.getExpiredAt(),
                e.getCreatedAt()
        );
    }

    /**
     * JSON配列文字列を String リストに変換する（簡易実装）。
     */
    private List<String> parseAllowedIps(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        // 簡易パース: ["ip1","ip2"] → ["ip1", "ip2"]
        String trimmed = json.trim();
        if (trimmed.equals("[]")) {
            return List.of();
        }
        // ブラケットを除去してカンマ分割
        String inner = trimmed.substring(1, trimmed.length() - 1);
        return java.util.Arrays.stream(inner.split(","))
                .map(s -> s.trim().replaceAll("^\"|\"$", ""))
                .filter(s -> !s.isEmpty())
                .toList();
    }
}
