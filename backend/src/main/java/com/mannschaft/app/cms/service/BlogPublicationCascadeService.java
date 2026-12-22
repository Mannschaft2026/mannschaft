package com.mannschaft.app.cms.service;

import com.mannschaft.app.cms.PublicationRequestStatus;
import com.mannschaft.app.cms.repository.BlogPostPublicationRequestMediaRepository;
import com.mannschaft.app.cms.repository.BlogPostPublicationRequestRepository;
import com.mannschaft.app.cms.repository.BlogPostRepository;
import com.mannschaft.app.cms.service.PublicationRequestTransitions.Action;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.nio.ByteBuffer;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;

/**
 * 掲載の連動（CMP-261207-0834。仕様 F06.1「掲載申請フロー」の連動、軍議 AC-56a〜56g・57・58a・63）。
 *
 * <p>掲載元の個人記事の論理削除（削除 6 経路）と作者の退会申請で、その記事の全掲載先の写しを論理削除し、写しが指す申請を
 * WITHDRAWN（遷移表の {@link Action#CASCADE_WITHDRAW}）、PENDING を CANCELLED（{@link Action#CASCADE_CANCEL}）にし、
 * 申請の固定画像の行を消す。写しから外れた旧版の APPROVED の申請行は変えない。システムの操作なので審査者・審査時刻は
 * 変えない（エンティティの {@code cancel()}・{@code withdrawByCascade()} と同じ意味）。</p>
 *
 * <p><b>呼び出し側のトランザクションに必ず参加する</b>（{@link Propagation#MANDATORY}）。削除・退会申請がロールバックされれば
 * 連動も巻き戻る（AC-57・58a）。</p>
 *
 * <p>状態の遷移は記事・写しの件数に比例しない一括の UPDATE で行う（AC-63）。遷移先は遷移表から引き、表と食い違う
 * 遷移を作らない。ロックの取得順は申請・審査と同じ「掲載元の記事行 → 申請行 → 写し行」（掲載元の記事行を最初に
 * {@code FOR UPDATE} で取り、承認・即掲載・申請と直列化する。AC-76②・86・87）。</p>
 *
 * <p>cms の Repository だけを触る（番人 D-3T）。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BlogPublicationCascadeService {

    private final BlogPostRepository postRepository;
    private final BlogPostPublicationRequestRepository requestRepository;
    private final BlogPostPublicationRequestMediaRepository requestMediaRepository;
    private final BlogPublicationMediaService mediaService;

    /** 業務ローカル時刻の壁時計（{@code ClockConfig#wallClock}）。 */
    @Qualifier("wallClock")
    private final Clock wallClock;

    /**
     * 掲載元の個人記事が論理削除された（AC-56a〜56f）。呼び出し側は論理削除を済ませてから（同じトランザクションで）呼ぶ。
     *
     * @param sourcePostIds 論理削除した個人記事の ID（チーム・組織の記事・写しが混ざっていても何もしない）
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void onSourcePostsDeleted(Collection<Long> sourcePostIds) {
        if (sourcePostIds == null || sourcePostIds.isEmpty()) {
            return;
        }
        List<Long> locked = postRepository.lockPostIds(sourcePostIds);
        cascade(locked, "掲載元の削除");
    }

    /**
     * 作者の退会申請（裁定 Q9=(a)。AC-58a）。作者の全個人記事の写しを取り下げ、PENDING を取り消す。
     * 退会を取り消しても戻さない（AC-58b）。何度呼んでも結果は同じ（AC-58d）。
     *
     * @param userId 退会を申請した利用者
     */
    @Transactional(propagation = Propagation.MANDATORY)
    public void onAuthorWithdrawalRequested(Long userId) {
        if (userId == null) {
            return;
        }
        List<Long> sources = postRepository.findPersonalPostIdsOfUser(userId);
        if (sources.isEmpty()) {
            return;
        }
        // 掲載元の記事行（ロック順の 1 番目）。主キーでロックし、並行の承認・即掲載・申請と直列化する
        cascade(postRepository.lockPostIds(sources), "作者の退会申請");
    }

    private void cascade(List<Long> sourcePostIds, String reason) {
        if (sourcePostIds.isEmpty()) {
            return;
        }
        Instant now = Instant.now(wallClock);
        // 申請行（ロック順の 2 番目）。並行の申請・承認がコミットした行も含め、ロック付きの読み取りで最新を押さえる
        requestRepository.lockBySourcePostIdIn(sourcePostIds);
        // 写し行（ロック順の 3 番目）。写しと、写しが指す申請（今の中身を出した申請）を最新のコミット済みの行から読む
        List<Long> copyIds = new ArrayList<>();
        List<UUID> pointedRequestIds = new ArrayList<>();
        for (Object[] row : postRepository.lockLiveCopiesBySourcePostIdIn(sourcePostIds)) {
            copyIds.add(((Number) row[0]).longValue());
            if (row[1] != null) {
                pointedRequestIds.add(toUuid(row[1]));
            }
        }
        // 写しが指す申請だけを取り下げる（写しから外れた旧版の APPROVED は変えない）
        PublicationRequestStatus withdrawn =
                PublicationRequestTransitions.next(PublicationRequestStatus.APPROVED, Action.CASCADE_WITHDRAW);
        int withdrawnRequests = pointedRequestIds.isEmpty() ? 0 : requestRepository.transitionByIdIn(
                pointedRequestIds, PublicationRequestStatus.APPROVED, withdrawn, now);
        PublicationRequestStatus cancelled =
                PublicationRequestTransitions.next(PublicationRequestStatus.PENDING, Action.CASCADE_CANCEL);
        int cancelledRequests = requestRepository.transitionBySourcePostIdIn(sourcePostIds,
                PublicationRequestStatus.PENDING, cancelled, now);
        int deletedCopies = copyIds.isEmpty() ? 0
                : postRepository.softDeleteCopies(copyIds, LocalDateTime.now(wallClock));
        // 取り下げた写しの複製画像の紐付けを外し、孤立掃除で回収させる（AC-77。写しの件数に比例しない 1 本の UPDATE）
        int unlinkedMedia = mediaService.unlinkCopies(copyIds);
        // 掲載元が無くなった（または作者が退会を申請した）申請は二度と承認されないので、固定はすべて解く
        int unpinned = requestMediaRepository.deleteBySourcePostIdIn(sourcePostIds);
        if (withdrawnRequests + cancelledRequests + deletedCopies + unpinned + unlinkedMedia > 0) {
            log.info("掲載の連動（{}）: sources={}, withdrawn={}, cancelled={}, copies={}, unpinned={}, unlinkedMedia={}",
                    reason, sourcePostIds.size(), withdrawnRequests, cancelledRequests, deletedCopies, unpinned,
                    unlinkedMedia);
        }
    }

    /** native で読んだ BINARY(16) の申請 ID を UUID に直す。 */
    private static UUID toUuid(Object value) {
        if (value instanceof UUID id) {
            return id;
        }
        ByteBuffer buffer = ByteBuffer.wrap((byte[]) value);
        return new UUID(buffer.getLong(), buffer.getLong());
    }
}
