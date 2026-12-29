package com.mannschaft.app.recruitment.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.recruitment.RecruitmentErrorCode;

import java.util.Objects;

/**
 * 認可済みの削除世代を、既存の公開・削除TX入口へ同期呼出しの間だけ渡す。
 *
 * <p>既存の2引数TX APIを維持するための引継ぎであり、認可・生存照会・ロックは行わない。
 * Facadeが取得したscopeをlisting・操作者・操作に束縛し、TX入口が一度だけ受け取る。
 * 引継ぎなし・対象違い・二度目の受取は不在と同じ応答で拒否する。共通ロックと実所属の照合は
 * 引き続きServiceのTX冒頭で必須とし、世代の再採取や0への補完はしない。</p>
 *
 * <p>非継承ThreadLocalなので別スレッドへ渡らない。成功・例外の両方でfinallyから解除する。
 * ネストした明示呼出しは以前の枠を復元するが、消費済みの認可を再利用できるようには戻さない。</p>
 */
final class RecruitmentListingAuthorizedMutation {

    private static final ThreadLocal<Authorization> CURRENT = new ThreadLocal<>();

    private RecruitmentListingAuthorizedMutation() { }

    static Binding bindPublish(Long listingId, Long userId, RecruitmentMutationScope mutation) {
        return bind(new Authorization(Operation.PUBLISH, listingId, userId, mutation));
    }

    static Binding bindArchive(Long listingId, Long userId, RecruitmentMutationScope mutation) {
        return bind(new Authorization(Operation.ARCHIVE, listingId, userId, mutation));
    }

    static RecruitmentMutationScope requirePublish(Long listingId, Long userId) {
        return require(Operation.PUBLISH, listingId, userId);
    }

    static RecruitmentMutationScope requireArchive(Long listingId, Long userId) {
        return require(Operation.ARCHIVE, listingId, userId);
    }

    private static RecruitmentMutationScope require(Operation operation, Long listingId, Long userId) {
        Authorization authorization = CURRENT.get();
        if (authorization == null || authorization.consumed || authorization.operation != operation
                || !Objects.equals(authorization.listingId, listingId)
                || !Objects.equals(authorization.userId, userId)) {
            throw new BusinessException(RecruitmentErrorCode.LISTING_NOT_FOUND);
        }
        authorization.consumed = true;
        return authorization.mutation;
    }

    private static Binding bind(Authorization authorization) {
        Authorization previous = CURRENT.get();
        CURRENT.set(authorization);
        return new Binding(authorization, previous);
    }

    /** try-with-resourcesで同期TX呼出しの外側に置く。別スレッドや逆順で閉じる使用は拒否する。 */
    static final class Binding implements AutoCloseable {
        private final Authorization authorization;
        private final Authorization previous;
        private final Thread owner = Thread.currentThread();
        private boolean closed;

        private Binding(Authorization authorization, Authorization previous) {
            this.authorization = authorization;
            this.previous = previous;
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            if (Thread.currentThread() != owner || CURRENT.get() != authorization) {
                throw new IllegalStateException("募集の認可済み世代は同一スレッドで逆順に解除する必要がある");
            }
            closed = true;
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    private enum Operation { PUBLISH, ARCHIVE }

    /** 消費状態は同一スレッド内の同期呼出しだけが触る。 */
    private static final class Authorization {
        private final Operation operation;
        private final Long listingId;
        private final Long userId;
        private final RecruitmentMutationScope mutation;
        private boolean consumed;

        private Authorization(Operation operation, Long listingId, Long userId, RecruitmentMutationScope mutation) {
            this.operation = operation;
            this.listingId = listingId;
            this.userId = userId;
            this.mutation = Objects.requireNonNull(mutation);
        }
    }
}
