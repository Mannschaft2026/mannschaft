package com.mannschaft.app.payment.service;

import com.mannschaft.app.common.featuregate.ExtendedScopeGate;
import com.mannschaft.app.payment.dto.GateCheckResponse;
import com.mannschaft.app.payment.entity.ContentPaymentGateEntity;
import com.mannschaft.app.payment.entity.PaymentItemEntity;
import com.mannschaft.app.payment.repository.ContentPaymentGateRepository;
import com.mannschaft.app.payment.repository.MemberPaymentRepository;
import com.mannschaft.app.payment.repository.PaymentItemRepository;
import com.mannschaft.app.payment.spi.ContentGateTarget;
import com.mannschaft.app.payment.PaymentItemType;
import com.mannschaft.app.payment.constant.ContentGateType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Collection;
import java.util.Map;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * F08.9 P4: ペイウォール（受益者キー判定）サービス（設計書 F08.9 02 §6 / 03_security §4 / README §5）。
 *
 * <p>コンテンツ（{@code contentType}, {@code contentId}）に紐づく {@code content_payment_gates} の
 * payment_item すべてについて、<b>閲覧者本人（viewer）の支払い状態のみ</b>を
 * {@link MemberPaymentRepository#existsValidPaidPayment(Long, Long)} で評価する。
 * 「誰が払ったか」ではなく「閲覧者＝受益者に有効な支払いがあるか」で判定するため、
 * 他人の支払いで解錠されることはない（受益者キー判定・03_security §4）。</p>
 *
 * <h3>判定ロジック</h3>
 * <ul>
 *   <li><b>ゲートなし</b> → {@code accessible=true}（誰でも閲覧可・ペイウォール非対象）。</li>
 *   <li><b>全ゲート充足</b> → {@code accessible=true}。1つでも未充足 → {@code accessible=false}。</li>
 *   <li><b>titleHidden</b> → いずれかのゲートが {@code is_title_hidden=true} なら true（存在ごと秘匿・404相当）。</li>
 * </ul>
 *
 * <h3>fail-safe（03_security §4 — 漏洩より過剰遮断）</h3>
 * 判定不能（gate が参照する payment_item が消失・設定不整合）の場合は
 * <b>閲覧拒否側（{@code accessible=false}）に倒す</b>。例外は握りつぶさず、判定不能の理由をログに残す
 * （対処療法禁止・症状を隠さない）。
 *
 * <h3>titleHidden 時の存在秘匿</h3>
 * {@code titleHidden=true} のゲートを含むコンテンツでは、未払い者に対し
 * {@code requiredItems} の中身（名称・金額）も露出させない（空配列）。
 * is_title_hidden=true は「存在ごと秘匿」が原則のため、購入導線も出さない。
 *
 * <h3>本タスク（P4）のスコープ</h3>
 * 本サービスは「閲覧者自身の支払い状態」のみを判定する。
 * 可視性(visibility)との AND 連結（F00 {@code evaluateCustom} 経由）は後段 P4b の責務であり、
 * ここでは独自 visibility 述語を一切作らない（[[feedback_visibility_bypass_f00_audit]]）。
 *
 * <h3>決済無効（範囲外の閉鎖中）は無料扱い（戦役 CMP-261201-2347 陣 A3-2）</h3>
 * 先行リリースの決定事項 2「決済が無効な間、有料設定のコンテンツは無料扱いにする」。決済（{@code payment}）は範囲外で、
 * 閉鎖キーが閉じている間は購入できない。そのため閉鎖中は全入口が<b>ゲートが 1 件も無いときと同じ結果</b>
 * （accessible=true・titleHidden=false・requiredItems=[]）を返し、ゲート設定・支払い状況を読まない。
 * 判定は {@link ExtendedScopeGate#isClosed()}（閉鎖キーの判定を範囲内へ公開する唯一の入口）に委ねる。
 * 呼び出し側の契約違反（ID・scope の欠落、POST/ANNOUNCEMENT の旧 batch 入口）を HIDDEN に倒す守りは課金と無関係なので、
 * 閉鎖中も変えない。可視性（F00）・実在の判定は呼び出し側の責務のまま（無料扱いは課金軸だけを外す）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PaymentGateService {

    /** 実在コンテンツのscopeを束縛して課金判定するController向け入口。 */
    public GateCheckResponse checkAccess(String contentType, Long contentId, Long viewerUserId,
                                         ContentGateTarget target) {
        if (contentId == null || target == null) {
            return new GateCheckResponse(false, true, List.of());
        }
        return checkAccessBatch(contentType, List.of(contentId), viewerUserId,
                Map.of(contentId, target)).getOrDefault(contentId,
                        new GateCheckResponse(false, true, List.of()));
    }

    private final ContentPaymentGateRepository contentPaymentGateRepository;
    private final MemberPaymentRepository memberPaymentRepository;
    private final PaymentItemRepository paymentItemRepository;
    /** 範囲外（決済を含む）の閉鎖判定。閉鎖中は課金ゲートを無いものとして扱う（陣 A3-2）。 */
    private final ExtendedScopeGate extendedScopeGate;

    /** 閉鎖中（決済無効）の判定結果＝ゲートが無いコンテンツと同じ（誰でも閲覧可・購入導線なし）。 */
    private static GateCheckResponse free() {
        return new GateCheckResponse(true, false, List.of());
    }

    /**
     * 本文 preview の読取専用入口。明示 HIDDEN と判定障害を区別し、null/例外は呼び出し側へ伝播する。
     * 既存 checkAccess/checkAccessBatch の HIDDEN fallback 契約は変更しない。
     */
    public GateCheckResponse checkAccessForPreview(String contentType, Long contentId, Long viewerUserId,
                                                  ContentGateTarget target) {
        if (contentId == null || target == null || (!target.hasExactlyOneScope() && !target.isPersonal())) {
            return new GateCheckResponse(false, true, List.of());
        }
        if (extendedScopeGate.isClosed()) {
            return free();
        }
        List<ContentPaymentGateEntity> gates = java.util.Objects.requireNonNull(
                contentPaymentGateRepository.findByContentTypeAndContentIdIn(contentType, List.of(contentId)),
                "preview gate query returned null");
        Set<Long> itemIds = gates.stream().map(ContentPaymentGateEntity::getPaymentItemId)
                .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        Map<Long, PaymentItemEntity> items = paymentItemRepository.findAllById(itemIds).stream()
                .collect(Collectors.toMap(PaymentItemEntity::getId, Function.identity()));
        Set<Long> paid = viewerUserId == null || itemIds.isEmpty() ? Set.of()
                : new HashSet<>(java.util.Objects.requireNonNull(memberPaymentRepository.findValidPaidPaymentItemIds(
                        viewerUserId, itemIds.stream().toList()), "preview paid query returned null"));
        boolean allSatisfied = true;
        boolean titleHidden = false;
        List<GateCheckResponse.RequiredItem> required = new ArrayList<>();
        for (ContentPaymentGateEntity gate : gates) {
            if (!contentId.equals(gate.getContentId())) {
                throw new IllegalStateException("preview gate query returned a different content");
            }
            PaymentItemEntity item = items.get(gate.getPaymentItemId());
            boolean invalid = item == null || item.getDeletedAt() != null || item.getType() == PaymentItemType.DONATION;
            if (item != null) {
                invalid |= target.teamId() != null
                        ? !target.teamId().equals(item.getTeamId()) || item.getOrganizationId() != null
                        : target.organizationId() != null
                            ? !target.organizationId().equals(item.getOrganizationId()) || item.getTeamId() != null
                            : item.getTeamId() != null || item.getOrganizationId() != null;
            }
            if (invalid) return new GateCheckResponse(false, true, List.of());
            boolean satisfied = paid.contains(gate.getPaymentItemId());
            if (!satisfied) {
                allSatisfied = false;
                titleHidden |= Boolean.TRUE.equals(gate.getIsTitleHidden());
                required.add(new GateCheckResponse.RequiredItem(item.getId(), item.getName(), item.getAmount(), false));
            }
        }
        return new GateCheckResponse(allSatisfied, titleHidden, titleHidden ? List.of() : required);
    }

    /**
     * 指定コンテンツに対する閲覧者本人のペイウォール解錠可否を判定する（設計書 02 §6）。
     *
     * <p>受益者キー＝viewer 自身。viewer の支払い状態のみで判定し、他人の支払いでは解錠しない。</p>
     *
     * @param contentType  コンテンツ種別（POST/FILE/ANNOUNCEMENT/SCHEDULE 等）
     * @param contentId    コンテンツ ID
     * @param viewerUserId 閲覧者（＝受益者キー）のユーザー ID
     * @return ペイウォール判定結果（accessible / titleHidden / requiredItems）
     */
    public GateCheckResponse checkAccess(String contentType, Long contentId, Long viewerUserId) {
        if (extendedScopeGate.isClosed()) {
            return free();
        }
        List<ContentPaymentGateEntity> gates =
                contentPaymentGateRepository.findByContentTypeAndContentId(contentType, contentId);

        // ゲートなし = ペイウォール非対象 → 誰でも閲覧可
        if (gates.isEmpty()) {
            return new GateCheckResponse(true, false, List.of());
        }
        if (ContentGateType.POST.equals(contentType) || ContentGateType.ANNOUNCEMENT.equals(contentType)) {
            // 実在コンテンツのscopeを受け取らない旧入口では解錠させない。
            return new GateCheckResponse(false, true, List.of());
        }

        // タイトル秘匿はゲート設定の OR（1つでも秘匿なら存在ごと秘匿）
        boolean allSatisfied = true;
        boolean titleHidden = false;
        boolean invalidGate = false;
        List<GateCheckResponse.RequiredItem> requiredItems = new ArrayList<>();

        for (ContentPaymentGateEntity gate : gates) {
            Long itemId = gate.getPaymentItemId();

            // fail-safe: payment_item_id 欠落（設定不整合）→ 判定不能 → 閲覧拒否側へ倒す
            if (itemId == null) {
                log.warn("ペイウォール判定不能（payment_item_id 欠落）: contentType={}, contentId={}, gateId={} → accessible=false",
                        contentType, contentId, gate.getId());
                allSatisfied = false;
                titleHidden |= Boolean.TRUE.equals(gate.getIsTitleHidden());
                invalidGate = true;
                continue;
            }

            // fail-safe: gate が参照する payment_item が消失（ゲート設定不整合）→ 判定不能 → 閲覧拒否側へ倒す
            Optional<PaymentItemEntity> itemOpt = paymentItemRepository.findById(itemId);
            if (itemOpt.isEmpty()) {
                log.warn("ペイウォール判定不能（payment_item 消失）: contentType={}, contentId={}, paymentItemId={} → accessible=false",
                        contentType, contentId, itemId);
                allSatisfied = false;
                titleHidden |= Boolean.TRUE.equals(gate.getIsTitleHidden());
                invalidGate = true;
                continue;
            }
            PaymentItemEntity item = itemOpt.get();

            // 受益者キー判定: 閲覧者本人の有効な PAID レコードのみで解錠（他人の支払いで解錠しない）
            boolean satisfied = memberPaymentRepository.existsValidPaidPayment(viewerUserId, itemId);
            if (!satisfied) {
                allSatisfied = false;
                titleHidden |= Boolean.TRUE.equals(gate.getIsTitleHidden());
            }

            if (!satisfied) {
                requiredItems.add(new GateCheckResponse.RequiredItem(
                        itemId, item.getName(), item.getAmount(), false));
            }
        }

        // titleHidden=true は存在ごと秘匿 → requiredItems の中身（名称・金額）も露出させない
        List<GateCheckResponse.RequiredItem> exposedItems = titleHidden || invalidGate ? List.of() : requiredItems;

        return new GateCheckResponse(allSatisfied, titleHidden || invalidGate, exposedItems);
    }

    /** 可視性判定結果と課金判定を正規の3値へ合成する。 */
    public ContentAccessState resolveState(boolean visibilityAllowed, GateCheckResponse gate) {
        return ContentAccessDecision.resolve(visibilityAllowed, gate);
    }

    /**
     * 指定種別・ID集合を課金軸だけ一括判定する。判定ループ内でSQLを発行しない。
     * ゲートなしIDも明示的に accessible として返す。
     */
    public Map<Long, GateCheckResponse> checkAccessBatch(
            String contentType, Collection<Long> contentIds, Long viewerUserId) {
        if (contentIds == null || contentIds.isEmpty()) {
            return Map.of();
        }
        List<Long> ids = contentIds.stream().filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return Map.of();
        }
        if (ContentGateType.POST.equals(contentType) || ContentGateType.ANNOUNCEMENT.equals(contentType)) {
            return ids.stream().collect(Collectors.toMap(Function.identity(),
                    ignored -> new GateCheckResponse(false, true, List.of())));
        }
        if (extendedScopeGate.isClosed()) {
            return ids.stream().collect(Collectors.toMap(Function.identity(), ignored -> free()));
        }
        List<ContentPaymentGateEntity> gates =
                contentPaymentGateRepository.findByContentTypeAndContentIdIn(contentType, ids);
        Map<Long, List<ContentPaymentGateEntity>> byContent = gates.stream()
                .collect(Collectors.groupingBy(ContentPaymentGateEntity::getContentId));
        Set<Long> itemIds = gates.stream().map(ContentPaymentGateEntity::getPaymentItemId)
                .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        Map<Long, PaymentItemEntity> items = paymentItemRepository.findAllById(itemIds).stream()
                .collect(Collectors.toMap(PaymentItemEntity::getId, Function.identity()));
        Set<Long> paid = viewerUserId == null || itemIds.isEmpty()
                ? Set.of() : new HashSet<>(memberPaymentRepository
                        .findValidPaidPaymentItemIds(viewerUserId, itemIds.stream().toList()));
        Map<Long, GateCheckResponse> result = new HashMap<>();
        for (Long id : ids) {
            List<ContentPaymentGateEntity> contentGates = byContent.getOrDefault(id, List.of());
            if (contentGates.isEmpty()) {
                result.put(id, new GateCheckResponse(true, false, List.of()));
                continue;
            }
            boolean allSatisfied = true;
            boolean titleHidden = false;
            List<GateCheckResponse.RequiredItem> required = new ArrayList<>();
            for (ContentPaymentGateEntity gate : contentGates) {
                PaymentItemEntity item = gate.getPaymentItemId() == null ? null : items.get(gate.getPaymentItemId());
                boolean satisfied = item != null && paid.contains(gate.getPaymentItemId());
                if (!satisfied) {
                    allSatisfied = false;
                    titleHidden |= Boolean.TRUE.equals(gate.getIsTitleHidden());
                }
                if (item != null && !satisfied) {
                    required.add(new GateCheckResponse.RequiredItem(item.getId(), item.getName(), item.getAmount(), satisfied));
                }
            }
            result.put(id, new GateCheckResponse(allSatisfied, titleHidden,
                    titleHidden ? List.of() : required));
        }
        return result;
    }

    /** 実コンテンツscopeを束縛したbatch判定。target欠落や不正scopeはHIDDENにする。 */
    public Map<Long, GateCheckResponse> checkAccessBatch(
            String contentType, Collection<Long> contentIds, Long viewerUserId,
            Map<Long, ContentGateTarget> targetsById) {
        return checkAccessBatchBound(contentType, contentIds, viewerUserId, targetsById, false);
    }

    /**
     * 厳格な一括判定（組織告知の一括既読 read-batch 用。ALIC-1 §2.7）。
     *
     * <p>{@link #checkAccessForPreview} の一括版。判定は {@link #checkAccessBatch(String, Collection, Long, Map)} と同じだが、
     * 評価の障害（DB 例外・null 結果）を HIDDEN に変えず、そのまま呼び出し側へ伝播する。障害を HIDDEN に丸めると
     * 「見えないので黙って除外」と「評価できなかった」が区別できなくなるため。SQL は 3 本
     * （ゲート・課金項目・支払状況）で、ID 数に比例しない。</p>
     */
    public Map<Long, GateCheckResponse> checkAccessBatchForPreview(
            String contentType, Collection<Long> contentIds, Long viewerUserId,
            Map<Long, ContentGateTarget> targetsById) {
        return checkAccessBatchBound(contentType, contentIds, viewerUserId, targetsById, true);
    }

    private Map<Long, GateCheckResponse> checkAccessBatchBound(
            String contentType, Collection<Long> contentIds, Long viewerUserId,
            Map<Long, ContentGateTarget> targetsById, boolean strict) {
        List<Long> ids = contentIds == null ? List.of() : contentIds.stream()
                .filter(java.util.Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) return Map.of();
        if (extendedScopeGate.isClosed()) {
            // 閉鎖中はゲートを読まない。target の欠落・scope 不正（呼び出し側の契約違反）だけは従来どおり HIDDEN。
            Map<Long, GateCheckResponse> closed = new HashMap<>();
            for (Long id : ids) {
                ContentGateTarget target = targetsById == null ? null : targetsById.get(id);
                boolean invalid = target == null || (!target.hasExactlyOneScope() && !target.isPersonal());
                closed.put(id, invalid ? new GateCheckResponse(false, true, List.of()) : free());
            }
            return closed;
        }
        List<ContentPaymentGateEntity> gates;
        try {
            gates = contentPaymentGateRepository.findByContentTypeAndContentIdIn(contentType, ids);
            if (gates == null) throw new IllegalStateException("gate query returned null");
        } catch (RuntimeException e) {
            if (strict) throw e;
            return ids.stream().collect(Collectors.toMap(Function.identity(),
                    ignored -> new GateCheckResponse(false, true, List.of())));
        }
        Set<Long> itemIds = gates.stream().map(ContentPaymentGateEntity::getPaymentItemId)
                .filter(java.util.Objects::nonNull).collect(Collectors.toSet());
        Map<Long, PaymentItemEntity> items;
        try {
            items = paymentItemRepository.findAllById(itemIds).stream()
                    .collect(Collectors.toMap(PaymentItemEntity::getId, Function.identity()));
        } catch (RuntimeException e) {
            if (strict) throw e;
            return ids.stream().collect(Collectors.toMap(Function.identity(),
                    ignored -> new GateCheckResponse(false, true, List.of())));
        }
        Set<Long> paid;
        try {
            paid = viewerUserId == null || itemIds.isEmpty() ? Set.of()
                    : new HashSet<>(memberPaymentRepository.findValidPaidPaymentItemIds(
                            viewerUserId, itemIds.stream().toList()));
        } catch (RuntimeException e) {
            if (strict) throw e;
            return ids.stream().collect(Collectors.toMap(Function.identity(),
                    ignored -> new GateCheckResponse(false, true, List.of())));
        }
        Map<Long, List<ContentPaymentGateEntity>> byContent = gates.stream()
                .collect(Collectors.groupingBy(ContentPaymentGateEntity::getContentId));
        Map<Long, GateCheckResponse> bound = new HashMap<>();
        for (Long id : ids) {
            ContentGateTarget target = targetsById == null ? null : targetsById.get(id);
            boolean invalid = target == null || (!target.hasExactlyOneScope() && !target.isPersonal());
            boolean allSatisfied = true;
            boolean titleHidden = false;
            List<GateCheckResponse.RequiredItem> required = new ArrayList<>();
            for (ContentPaymentGateEntity gate : byContent.getOrDefault(id, List.of())) {
                PaymentItemEntity item = items.get(gate.getPaymentItemId());
                invalid |= item == null || item.getDeletedAt() != null || item.getType() == PaymentItemType.DONATION;
                boolean satisfied = item != null && paid.contains(gate.getPaymentItemId());
                if (!satisfied) {
                    allSatisfied = false;
                    titleHidden |= Boolean.TRUE.equals(gate.getIsTitleHidden());
                    if (item != null) {
                        required.add(new GateCheckResponse.RequiredItem(
                                item.getId(), item.getName(), item.getAmount(), false));
                    }
                }
                if (item != null) {
                    if (target != null && target.teamId() != null) {
                        invalid |= !target.teamId().equals(item.getTeamId()) || item.getOrganizationId() != null;
                    } else if (target != null && target.organizationId() != null) {
                        invalid |= !target.organizationId().equals(item.getOrganizationId()) || item.getTeamId() != null;
                    } else if (target != null) {
                        invalid |= item.getTeamId() != null || item.getOrganizationId() != null;
                    }
                }
            }
            if (invalid) {
                bound.put(id, new GateCheckResponse(false, true, List.of()));
            } else if (titleHidden) {
                bound.put(id, new GateCheckResponse(false, true, List.of()));
            } else {
                bound.put(id, new GateCheckResponse(allSatisfied, false, required));
            }
        }
        return bound;
    }

    /**
     * 指定種別でペイウォールゲートが 1 件以上設定されているコンテンツ ID の集合を返す（支払い状態は評価しない）。
     *
     * <p>グローバル検索（F04.6 ARTICLE）は本メソッドを直接使わず、
     * {@link ContentGateAccessService#findUnsatisfiedGatedContentIds} が本メソッドの集合を起点に閲覧者ごとの充足を
     * {@link #checkAccessBatch(String, Collection, Long, Map)} で一括判定し、満たさない ID だけを除外条件にする。</p>
     *
     * @param contentType コンテンツ種別（{@link ContentGateType}）
     * @return ゲート付きコンテンツ ID の集合（無ければ空）
     */
    public Set<Long> findGatedContentIds(String contentType) {
        if (contentType == null || extendedScopeGate.isClosed()) {
            return Set.of();
        }
        return Set.copyOf(contentPaymentGateRepository.findDistinctContentIdsByContentType(contentType));
    }

    /**
     * 指定スコープ（チームか組織のどちらか一方）に、未課金者からコンテンツを隠しうるゲートが 1 件でもあるかを返す
     * （支払い状態は評価しない。1 本の問い合わせ）。
     *
     * <p>隠しうるゲートとは {@code is_title_hidden=true} のゲートと、{@link #checkAccessBatch(String, Collection, Long, Map)}
     * が不整合として HIDDEN にする論理削除済み・寄付の課金項目を指すゲートである。これが無いスコープでは、
     * 一括判定はどのコンテンツも HIDDEN にしない（ゲートの課金項目は作成時にコンテンツと同じスコープに限られ
     * {@code PAYMENT_ITEM_SCOPE_MISMATCH}、課金項目は物理削除できない {@code fk_cpg_payment_item ON DELETE RESTRICT}）。
     * 公開一覧（cms {@code BlogPostPublicListReader}）が、隠す記事の無いスコープで記事の走査と一括判定を省くための早期判定に使う。</p>
     *
     * @param contentType    コンテンツ種別（{@link ContentGateType}）
     * @param teamId         チーム ID（組織を指定するときは null）
     * @param organizationId 組織 ID（チームを指定するときは null）
     * @return 隠しうるゲートが 1 件以上あれば true
     * @throws IllegalArgumentException チームと組織のどちらか一方だけを指定していない場合
     */
    public boolean hasHidingGateInScope(String contentType, Long teamId, Long organizationId) {
        if ((teamId == null) == (organizationId == null)) {
            throw new IllegalArgumentException("teamId と organizationId のどちらか一方だけを指定すること");
        }
        long count = teamId != null
                ? contentPaymentGateRepository.countHidingGatesOfTeam(contentType, teamId)
                : contentPaymentGateRepository.countHidingGatesOfOrganization(contentType, organizationId);
        return count > 0;
    }

    /**
     * 指定コンテンツにペイウォールゲートが 1 件以上設定されているかを返す。
     *
     * <p>{@link #checkAccess} が予期せぬ例外で判定不能に陥った際の <b>fail-closed 判定</b>
     * （ゲート有り＝本文をマスク／ゲート無し＝非課金コンテンツゆえ従来どおり本文を返す）に用いる。
     * 本文取得経路（cms/publicview）が「評価不能の真因がゲート不在かどうか」を切り分けるための
     * 軽量な存在確認であり、支払い状態は評価しない。</p>
     *
     * @param contentType コンテンツ種別
     * @param contentId   コンテンツ ID
     * @return ゲートが 1 件以上設定されていれば true
     */
    public boolean hasGate(String contentType, Long contentId) {
        if (extendedScopeGate.isClosed()) {
            return false;
        }
        return !contentPaymentGateRepository
                .findByContentTypeAndContentId(contentType, contentId).isEmpty();
    }
}
