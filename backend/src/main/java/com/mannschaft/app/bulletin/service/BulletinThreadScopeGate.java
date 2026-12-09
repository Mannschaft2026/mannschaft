package com.mannschaft.app.bulletin.service;

import com.mannschaft.app.bulletin.BulletinErrorCode;
import com.mannschaft.app.bulletin.ScopeType;
import com.mannschaft.app.bulletin.entity.BulletinThreadEntity;
import com.mannschaft.app.bulletin.repository.BulletinThreadRepository;
import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.common.featuregate.ExtendedScopeTypeGuard;
import com.mannschaft.app.village.service.VillageBulletinAccessService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * スレッド ID（または返信・添付・リアクションの対象 ID）から逆引きしたスレッドが範囲外のスコープ（村・大会・ディビジョン）
 * のとき、閉鎖中は 403 {@code FEATURE_GATE_001} にする、掲示板側の独立した部品（陣 A3-5。判定は
 * {@link ExtendedScopeTypeGuard}）。
 *
 * <h2>順序（範囲外 ID の実在を漏らさない）</h2>
 * <p>閉鎖の 403 は<b>本来そのスレッドが見える人にだけ</b>返す。見えない人には従来どおりの応答（不在 404・閲覧不可の 403）を
 * 返すため、閉鎖コードより先に既存の閲覧判定を通す。</p>
 * <ul>
 *   <li>大会・ディビジョン: 呼び出し側 {@link BulletinTournamentScopeAccessGuard} が連絡スペースの閲覧判定（存在秘匿つき）を
 *       済ませた後に本部品を呼ぶ。</li>
 *   <li>村: 本部品が {@link VillageBulletinAccessService#checkVillageBulletinViewAccess}（既存の村掲示板の閲覧判定）を
 *       先に呼び、見えない人はその例外がそのまま出る。</li>
 * </ul>
 *
 * <h2>tx 境界（ArchUnit D-3T）</h2>
 * <p>村の閲覧判定は他ドメインの Repository へ到達するため、{@link BulletinTournamentScopeAccessGuard} と同じく
 * <b>{@code @Transactional} なクラスから呼んではならない</b>（Controller と tx を持たない
 * {@link BulletinReadFacade} からだけ呼ぶ）。</p>
 */
@Component
@RequiredArgsConstructor
public class BulletinThreadScopeGate {

    private final ExtendedScopeTypeGuard scopeTypeGuard;
    private final VillageBulletinAccessService villageBulletinAccessService;
    private final BulletinThreadRepository threadRepository;

    /**
     * 閉鎖中に範囲外スコープのスレッドなら、見える人にだけ 403 {@code FEATURE_GATE_001} を投げる。
     * 範囲内のスレッド・開放中は何もしない。
     */
    public void requireOpenForViewer(BulletinThreadEntity thread, Long userId) {
        requireOpenForViewer(thread, userId, null);
    }

    /**
     * 書き込み経路版。{@code ownerId}（スレッド・返信・添付の作成者）と呼出者が同じなら、村の閲覧判定を通さずに
     * 403 {@code FEATURE_GATE_001} を投げる。村を抜けて見えなくなった元の所属者でも、自分の書いたものを書き換えられる
     * 経路が閉鎖中に素通しにならないよう、本人も塞ぐ。
     */
    public void requireOpenForViewer(BulletinThreadEntity thread, Long userId, Long ownerId) {
        if (thread == null || !ExtendedScopeTypeGuard.isOutOfScopeType(thread.getScopeType())
                || !scopeTypeGuard.shouldExcludeOutOfScope()) {
            return;
        }
        boolean owner = ownerId != null && ownerId.equals(userId);
        if (thread.getScopeType() == ScopeType.VILLAGE && !owner) {
            // 見えない人（閲覧判定が例外）には閉鎖コードを返さず素通しにし、呼び出し側の従来の応答（不在 404・権限なし 403）に任せる
            try {
                villageBulletinAccessService.checkVillageBulletinViewAccess(thread.getScopeVillageId(), userId);
            } catch (com.mannschaft.app.common.BusinessException e) {
                return;
            }
        }
        scopeTypeGuard.requireInScope(thread.getScopeType());
    }

    /** スレッド ID 指定版（{@link BulletinReadFacade} 用）。不在は従来どおり 404 {@code BULLETIN_002}。 */
    public void requireOpenForViewer(Long threadId, Long userId) {
        BulletinThreadEntity thread = threadRepository.findById(threadId)
                .orElseThrow(() -> new BusinessException(BulletinErrorCode.THREAD_NOT_FOUND));
        requireOpenForViewer(thread, userId);
    }
}
