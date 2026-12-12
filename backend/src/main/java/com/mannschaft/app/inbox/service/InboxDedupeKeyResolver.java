package com.mannschaft.app.inbox.service;

import com.mannschaft.app.common.visibility.NotificationSourceTypeMapper;
import com.mannschaft.app.common.visibility.ReferenceType;
import org.springframework.stereotype.Component;

import java.util.Optional;

/**
 * F04.11 統合通知インボックス：名寄せ（重複統合）キー解決器（Phase 3 ①）。
 *
 * <p>各ソース通知が指す<b>終端実体</b>（例: 同じブログ記事 BLOG_POST:123）を正規化キーへ写像する。
 * NOTIFICATION の {@code sourceType}、ANNOUNCEMENT の終端 {@code sourceType}、MENTION の {@code targetType}
 * を {@link NotificationSourceTypeMapper#resolve(String)} で {@link ReferenceType} に解決し、
 * {@code "{ReferenceType}:{terminalId}"} を canonicalRef とする。集約サービスはこの canonicalRef で
 * グルーピングし、2 件以上のみ 1 代表へ畳む（設計書: 03_business_logic.md §8）。</p>
 *
 * <p><b>誤突合の安全弁（最高リスク領域）</b>: 誤って別実体を畳むと ADHD ユーザーが「片方だけ既読/
 * アーカイブ」で深刻に混乱する。本解決器は次を厳守する:
 * <ul>
 *   <li>正規化に<b>成功した場合のみ</b> canonicalRef を返す（{@link #resolveCanonicalKey} が present）。</li>
 *   <li>{@code sourceType} が {@link ReferenceType} に未マッピング、または終端 ID が null の場合は
 *       正規化不能とみなし {@link Optional#empty()} を返す。呼び出し側はこの場合
 *       <b>自分自身キー</b>（{@code "{InboxSourceType}:{sourceId}"}）へフォールバックし、決して他項目と畳まない。</li>
 *   <li>同一 ReferenceType でも終端 ID が異なれば別キー（異実体は畳まれない）。</li>
 * </ul>
 * これにより「正規化成功かつ同一 EntityRef」のときに限り畳み込みが起きる。</p>
 */
@Component
public class InboxDedupeKeyResolver {

    /**
     * 確認通知（F04.9）の終端種別（CMP-261002-1602）。
     *
     * <p>確認通知を配信すると、受信者行（CONFIRMABLE ソース）と通知テーブルの行（{@code source_type=}この値・
     * {@code source_id=親id}）の 2 行が同じ人に届く。両者を同じ確認通知としてインボックスで 1 枚に畳むため、
     * <b>インボックス限定の特別扱い</b>として {@code "CONFIRMABLE_NOTIFICATION:{親id}"} に正規化する。
     * {@link NotificationSourceTypeMapper}（可視性解決の正本）には足さない（確認通知は {@link ReferenceType}
     * の可視性解決の対象ではなく、受信者行が ACL であるため）。</p>
     */
    public static final String CONFIRMABLE_NOTIFICATION = "CONFIRMABLE_NOTIFICATION";

    /**
     * 確認通知（親 id）の正規化キー {@code "CONFIRMABLE_NOTIFICATION:{親id}"} を返す（CMP-261002-1602）。
     *
     * @param parentId 確認通知（親）の ID（非 null）
     * @return 正規化キー
     */
    public static String confirmableNotificationKey(Long parentId) {
        return CONFIRMABLE_NOTIFICATION + ":" + parentId;
    }

    /**
     * 終端 {@code (sourceType, terminalId)} を正規化キー {@code "{ReferenceType}:{terminalId}"} に解決する。
     *
     * <p>正規化に成功するのは {@code sourceType} が {@link ReferenceType} にマッピング済み、かつ
     * {@code terminalId} が非 null の場合のみ。いずれかを満たさなければ {@link Optional#empty()}。</p>
     *
     * @param terminalSourceType 終端実体の種別文字列（notifications.sourceType / mentions.targetType /
     *                           announcement_feeds.sourceType など。null 可）
     * @param terminalId         終端実体の ID（null 可）
     * @return 正規化キー。正規化不能なら空
     */
    public Optional<String> resolveCanonicalKey(String terminalSourceType, Long terminalId) {
        if (terminalId == null) {
            return Optional.empty();
        }
        if (CONFIRMABLE_NOTIFICATION.equals(terminalSourceType)) {
            // インボックス限定の特別扱い（CMP-261002-1602）。親 id が同じ確認通知だけが同じキーになる。
            return Optional.of(confirmableNotificationKey(terminalId));
        }
        return NotificationSourceTypeMapper.resolve(terminalSourceType)
                .map(refType -> refType.name() + ":" + terminalId);
    }

    /**
     * 正規化キーを返す。正規化不能な場合は呼び出し側が用意した<b>自分自身キー</b>へフォールバックする。
     *
     * @param terminalSourceType 終端実体の種別文字列（null 可）
     * @param terminalId         終端実体の ID（null 可）
     * @param selfKey            正規化不能時のフォールバック（{@code "{InboxSourceType}:{sourceId}"}＝
     *                           当該項目に固有・他項目と決して衝突しない）
     * @return 正規化キーまたは自分自身キー
     */
    public String canonicalRefOrSelf(String terminalSourceType, Long terminalId, String selfKey) {
        return resolveCanonicalKey(terminalSourceType, terminalId).orElse(selfKey);
    }
}
