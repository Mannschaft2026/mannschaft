package com.mannschaft.app.filesharing.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.filesharing.FileSharingErrorCode;
import com.mannschaft.app.filesharing.entity.SharedFileLinkEntity;

import java.util.Objects;

/**
 * 共有リンク削除の親子 ID を、既存の削除取引へ同期的に引き継ぐ。
 *
 * <p>親子照合のために linkId を再照会すると、管理操作の SQL 本数契約を壊す。
 * Controller がパスの (fileId, linkId) を一度だけ束縛し、既存の
 * {@code deleteLink(Long)} が取得した同じ行へ照合する。暗黙の未設定・別リンクへの
 * 使い回しはすべて不在リンクとして拒否する。非継承 ThreadLocal は同期呼出しの間だけ
 * 使用し、成功・例外とも try-with-resources で解除する（募集機能の既存先例と同型）。</p>
 */
public final class SharedFileLinkParentGuard {

    private static final ThreadLocal<Authorization> CURRENT = new ThreadLocal<>();

    private SharedFileLinkParentGuard() { }

    /** Controller の同期削除呼出しを親子 ID に束縛する。 */
    public static Binding bind(Long fileId, Long linkId) {
        return new Binding(new Authorization(fileId, linkId), CURRENT.get());
    }

    /** 既存の削除取引が取得したリンク行を、束縛済みの親子 ID と一度だけ照合する。 */
    public static void requireParent(Long linkId, SharedFileLinkEntity link) {
        Authorization authorization = CURRENT.get();
        if (authorization == null || authorization.consumed
                || !Objects.equals(authorization.linkId, linkId)
                || !Objects.equals(authorization.fileId, link.getFileId())) {
            throw new BusinessException(FileSharingErrorCode.LINK_NOT_FOUND);
        }
        authorization.consumed = true;
    }

    /** try-with-resources でのみ解除する束縛。ネスト時は前の枠を復元する。 */
    public static final class Binding implements AutoCloseable {
        private final Authorization authorization;
        private final Authorization previous;
        private final Thread owner = Thread.currentThread();
        private boolean closed;

        private Binding(Authorization authorization, Authorization previous) {
            this.authorization = authorization;
            this.previous = previous;
            CURRENT.set(authorization);
        }

        @Override
        public void close() {
            if (closed) {
                return;
            }
            if (Thread.currentThread() != owner || CURRENT.get() != authorization) {
                throw new IllegalStateException("共有リンクの親子束縛は同一スレッドで逆順に解除する必要がある");
            }
            closed = true;
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        }
    }

    private static final class Authorization {
        private final Long fileId;
        private final Long linkId;
        private boolean consumed;

        private Authorization(Long fileId, Long linkId) {
            this.fileId = Objects.requireNonNull(fileId);
            this.linkId = Objects.requireNonNull(linkId);
        }
    }
}
