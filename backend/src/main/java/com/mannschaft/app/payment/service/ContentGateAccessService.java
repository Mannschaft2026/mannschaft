package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.AccessControlService;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.visibility.ContentVisibilityChecker;
import com.mannschaft.app.common.visibility.ReferenceType;
import com.mannschaft.app.payment.PaymentErrorCode;
import com.mannschaft.app.payment.constant.ContentGateType;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** コンテンツの実存・可視性・課金を一つの認可境界で合成する。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ContentGateAccessService {
    /** 判定対象の種別 → F00 の ReferenceType の明示表（表外の種別は 404。CMP-261125-2120 範囲B）。 */
    private static final Map<String, ReferenceType> REFERENCE_TYPES = Map.of(
            ContentGateType.POST, ReferenceType.BLOG_POST,
            ContentGateType.ANNOUNCEMENT, ReferenceType.ANNOUNCEMENT_FEED);

    private final ContentGateResolverRegistry resolverRegistry;
    /** スコープ（チーム／組織）の実在・ACTIVE・可視の門（CMP-261125-2120 範囲B）。 */
    private final ContentGateScopeGate scopeGate;
    private final ContentVisibilityChecker visibilityChecker;
    private final AccessControlService accessControlService;
    private final PaymentGateService paymentGateService;
    private final PaymentBeneficiaryEligibilityGate beneficiaryEligibilityGate;

    /**
     * 課金ゲート判定 API の判定順（存在秘匿。拒否・例外はすべて不在 ID と同じ {@link PaymentErrorCode#CONTENT_NOT_FOUND}）:
     * <ol>
     *   <li>種別を {@link #REFERENCE_TYPES}（明示表）で引く。表外は 404。</li>
     *   <li>Resolver で実在と所有スコープを解決する（チームと組織のどちらか一方だけ）。別ドメインのエラーコードも 404 に畳む。</li>
     *   <li>スコープの門 {@link ContentGateScopeGate}: スコープが ACTIVE で閲覧者に可視であること（CMP-261125-2120 範囲B）。
     *       SYSTEM_ADMIN・スコープ ADMIN のバイパスより前に評価する（管理者でも消えたスコープの存在は返さない）。</li>
     *   <li>F00 でコンテンツ自体の可視性。</li>
     *   <li>管理者バイパス → 課金判定 → titleHidden の秘匿 → payable の付与。</li>
     * </ol>
     */
    public GateCheckResponse check(String contentType, Long contentId, Long viewerUserId) {
        ReferenceType referenceType = contentType == null ? null : REFERENCE_TYPES.get(contentType);
        if (referenceType == null || contentId == null) {
            throw new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND);
        }
        final ContentGateTarget target;
        try {
            target = resolverRegistry.resolveForAccess(contentType, contentId)
                    .filter(ContentGateTarget::hasExactlyOneScope)
                    .orElse(null);
            if (target != null) {
                scopeGate.assertVisible(target, viewerUserId);
            }
        } catch (BusinessException e) {
            // 別コードの BusinessException（例: TEAM_001）を含め、コードの違いで存在が漏れないよう 404 に畳む（fail-closed）。
            // 拒否は想定内の結果なのでログは debug に留める
            log.debug("課金ゲート判定の解決・スコープの門で拒否したため 404 にします: contentType={}, contentId={}, viewerUserId={}, code={}",
                    contentType, contentId, viewerUserId, e.getErrorCode().getCode());
            throw new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND, e);
        } catch (RuntimeException e) {
            // 基盤障害も 404 に畳む（存在秘匿・fail-closed）が、障害を見落とさないよう原因例外付きの error で残す
            log.error("課金ゲート判定の解決・スコープの門で障害が発生したため 404 にします: contentType={}, contentId={}, viewerUserId={}",
                    contentType, contentId, viewerUserId, e);
            throw new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND, e);
        }
        if (target == null) {
            throw new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND);
        }
        final boolean visible;
        try {
            visible = visibilityChecker.canView(referenceType, contentId, viewerUserId);
        } catch (RuntimeException e) {
            throw new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND, e);
        }
        if (!visible) {
            throw new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND);
        }
        if (isStrictAdmin(viewerUserId, target)) {
            return new GateCheckResponse(true, false, java.util.List.of());
        }
        final GateCheckResponse response;
        try {
            response = paymentGateService.checkAccess(contentType, contentId, viewerUserId, target);
        } catch (RuntimeException e) {
            throw new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND, e);
        }
        if (response == null) {
            throw new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND);
        }
        if (response.isTitleHidden()) {
            throw new BusinessException(PaymentErrorCode.CONTENT_NOT_FOUND);
        }
        return withPayable(response, viewerUserId, target);
    }

    /**
     * 複数のゲート判定（例: お知らせ自体の ANNOUNCEMENT ゲートと元ブログの POST ゲート）から、閲覧者に見せるロック表示を合成する
     * （お知らせ本文プレビューの LOCKED 応答の {@code paywall}。CMP-261205-0005）。
     *
     * <p>ロックしている（accessible=false の）判定の<b>未充足</b>項目だけを、paymentItemId で重複除去した和集合にし、
     * {@link #check} と同じ {@link #withPayable} で {@code payable} を詰める（受益者判定は 1 回だけ）。
     * null・accessible=true の判定は無視する。</p>
     *
     * <p>呼び出し側は実在・可視・titleHidden=false を確定させてから呼ぶこと（本メソッドは存在秘匿の判定をしない）。
     * titleHidden=true の判定が渡されたら名称・金額を漏らさないよう {@link IllegalStateException} にする（呼び出し側の契約違反）。
     * 受益者判定の例外は payable=false に倒し、例外を投げない（{@link #withPayable}）。</p>
     *
     * @param viewerUserId 閲覧者（受益者キー）
     * @param target       受益者判定に使うスコープ（お知らせ・元コンテンツの所有スコープ。両者は一致が確定済み）
     * @param lockingGates ロック判定（要素の null は許容）
     * @return accessible=false・titleHidden=false のロック表示。未充足項目が無ければ requiredItems は空
     */
    public GateCheckResponse describeLock(Long viewerUserId, ContentGateTarget target,
                                          List<GateCheckResponse> lockingGates) {
        Map<Long, GateCheckResponse.RequiredItem> union = new LinkedHashMap<>();
        if (lockingGates != null) {
            for (GateCheckResponse gate : lockingGates) {
                if (gate == null || gate.isAccessible()) continue;
                if (gate.isTitleHidden()) {
                    throw new IllegalStateException("titleHidden のゲートはロック表示に合成できません");
                }
                if (gate.getRequiredItems() == null) continue;
                for (GateCheckResponse.RequiredItem item : gate.getRequiredItems()) {
                    if (item != null && !item.isSatisfied()) union.putIfAbsent(item.getPaymentItemId(), item);
                }
            }
        }
        return withPayable(new GateCheckResponse(false, false, List.copyOf(union.values())), viewerUserId, target);
    }

    /**
     * ロック応答の各要求項目に {@code payable}（閲覧者本人が受益者として購入できるか）を詰める（CMP-261203-1523）。
     *
     * <p>受益者は<b>閲覧者本人のみ</b>。ペイウォールは閲覧者本人の支払いで解錠されるため、保護者リンク経由
     * （{@link PaymentBeneficiaryEligibilityGate#canViewAsBeneficiaryOrGuardian}）では判定しない
     * （非所属の保護者が子の分を買っても自分の閲覧は解錠されない＝誤購入を防ぐ）。
     * 判定は購入経路と同じ {@link PaymentBeneficiaryEligibilityGate#isBeneficiaryEligible} を、コンテンツの
     * スコープ（ゲートの支払い項目は同スコープに限られる）で 1 回だけ呼ぶ。</p>
     *
     * <p>本メソッドに来るのは実在・可視・titleHidden=false が確定した後だけなので、payable は存在オラクルにならない。
     * 判定の例外は payable=false に倒し、ロック表示（200）を保つ（404/500 にしない。購入は加入側の認可が別途守る）。
     * 障害時は所属メンバーにも購入ボタンの代わりに案内文が出るが、fail-closed を優先して許容する（03_security §4）。
     * 障害を見落とさないよう、ログはスタックトレース付きの error で残す。</p>
     */
    private GateCheckResponse withPayable(GateCheckResponse response, Long viewerUserId, ContentGateTarget target) {
        List<GateCheckResponse.RequiredItem> items = response.getRequiredItems();
        if (response.isAccessible() || items == null || items.isEmpty()) {
            return response;
        }
        boolean payable;
        try {
            payable = beneficiaryEligibilityGate.isBeneficiaryEligible(
                    viewerUserId, target.teamId(), target.organizationId());
        } catch (RuntimeException e) {
            log.error("ペイウォールの購入可否判定に失敗したため payable=false で返します: viewerUserId={}, teamId={}, organizationId={}",
                    viewerUserId, target.teamId(), target.organizationId(), e);
            payable = false;
        }
        final boolean decided = payable;
        return new GateCheckResponse(false, false,
                items.stream().map(item -> item.withPayable(decided)).toList());
    }

    /**
     * 指定種別で課金ゲートが付いたコンテンツのうち、閲覧者が<b>支払い条件を満たさない</b>ものの ID 集合を一括で返す
     * （グローバル検索 F04.6 ARTICLE の除外条件。CMP-261116-0722）。
     *
     * <p>判定は記事を開くときと同じ正準判定 {@link PaymentGateService#checkAccessBatch(String, java.util.Collection, Long, Map)}
     * （実コンテンツの scope を束縛した版）に委ね、新しい規則は作らない。すなわち:</p>
     * <ul>
     *   <li>ゲートの支払い項目は<b>すべて</b>満たす必要がある（AND）。</li>
     *   <li>満たすとは、閲覧者本人が受益者（{@code member_payments.user_id}）の {@code PAID} 記録が、未削除の支払い項目に対して
     *       {@code valid_until IS NULL OR valid_until >= CURRENT_DATE - grace_period_days}（DB 側の日付で判定）で存在すること。
     *       払い手（{@code payer_user_id}）が誰かは問わず、他人が受益者の支払いでは満たさない。{@code valid_from} は見ない。</li>
     *   <li>支払い項目の消失・論理削除・DONATION 型、記事と別スコープの項目、記事の実在／scope が確認できないものは、
     *       誰が何を支払っても満たさない（fail-closed）。判定中の障害も満たさない側に倒れる。</li>
     *   <li>{@code is_title_hidden=TRUE} の未充足は満たさない。{@code is_title_hidden=FALSE} の未充足（鍵付きタイトル表示）も、
     *       本メソッドでは「満たさない」として返す（本文由来の snippet を返す検索ではタイトルだけの表示をしない）。</li>
     * </ul>
     * <p>{@link #check} と異なり SYSTEM_ADMIN / スコープ ADMIN のバイパスは<b>行わない</b>（検索は権限で母集団を広げない）。
     * クエリは ID 数に比例せず、ゲート ID・記事の scope・ゲート・支払い項目・支払い状況の定数本。</p>
     *
     * @param viewerUserId 閲覧者（受益者キー。null なら何も満たさない）
     * @param contentType  コンテンツ種別（{@link ContentGateType}）
     * @return 閲覧者が条件を満たさないゲート付きコンテンツ ID（無ければ空）
     */
    public Set<Long> findUnsatisfiedGatedContentIds(Long viewerUserId, String contentType) {
        Set<Long> gated = paymentGateService.findGatedContentIds(contentType);
        if (gated.isEmpty()) {
            return Set.of();
        }
        Map<Long, ContentGateTarget> targets = resolverRegistry.resolveForAccessBatch(contentType, gated);
        Map<Long, GateCheckResponse> decisions =
                paymentGateService.checkAccessBatch(contentType, gated, viewerUserId, targets);
        Set<Long> unsatisfied = new LinkedHashSet<>();
        for (Long id : gated) {
            GateCheckResponse decision = decisions.get(id);
            if (decision == null || !decision.isAccessible() || decision.isTitleHidden()) {
                unsatisfied.add(id);
            }
        }
        return Set.copyOf(unsatisfied);
    }

    /**
     * 閲覧者がペイウォールを素通しする管理者か（{@link #check} の管理者バイパスと同じ範囲）を返す。
     * 範囲は SYSTEM_ADMIN と、コンテンツの所有スコープ（{@code target} のチームまたは組織）の ADMIN だけで、DEPUTY_ADMIN は含めない。
     *
     * <p>お知らせの本文プレビュー（{@code BlogPostPreviewService}）が元ブログの FULL / LOCKED を決めるときに使い、
     * gate-check と食い違って管理者にロック表示と購入ボタンを出さないようにする（CMP-261205-0005）。</p>
     *
     * @param userId 閲覧者（null なら素通ししない）
     * @param target コンテンツの所有スコープ（チームと組織のどちらか一方だけを持つこと）
     */
    public boolean bypassesPaywall(Long userId, ContentGateTarget target) {
        return isStrictAdmin(userId, target);
    }

    private boolean isStrictAdmin(Long userId, ContentGateTarget target) {
        if (userId == null) {
            return false;
        }
        if (accessControlService.isSystemAdmin(userId)) {
            return true;
        }
        Long scopeId = target.teamId() != null ? target.teamId() : target.organizationId();
        String scopeType = target.teamId() != null ? "TEAM" : "ORGANIZATION";
        return "ADMIN".equals(accessControlService.getRoleName(userId, scopeId, scopeType));
    }
}
