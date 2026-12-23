package com.mannschaft.app.member.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.member.MemberErrorCode;
import com.mannschaft.app.member.entity.TeamPageEntity;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.function.Function;
import java.util.function.Supplier;

/**
 * 認可済みの紹介ページ配下の書き込みを、member の単一 TX で実行する。
 *
 * <p>実効権限の確認は他ドメインを読むため、段取り役の Service が TX の外で済ませる。ここでは親ページを
 * ロックして読み直し、認可の後に組織の年度下書きへ変わっていた場合は、下書きを扱う資格のない操作者の
 * 書き込みを 404 で止める。</p>
 */
@Component
@RequiredArgsConstructor
public class MemberPageWriter {

    private final EntityManager entityManager;

    /**
     * 親ページをロックして書き込む。
     *
     * @param pageId       親ページ
     * @param draftAllowed 認可時に確定した「このページが組織の年度下書きでも扱える」資格
     * @param work         ロックして読み直したページを受け取る書き込み処理
     */
    @Transactional
    public <T> T write(Long pageId, boolean draftAllowed, Function<TeamPageEntity, T> work) {
        return work.apply(lock(pageId, draftAllowed));
    }

    /** コピー元・コピー先の2ページを ID 昇順でロックして書き込む（逆向きコピー同士のデッドロックを避ける）。 */
    @Transactional
    public <T> T writeCopy(Long sourcePageId, boolean sourceDraftAllowed,
                           Long targetPageId, boolean targetDraftAllowed, Supplier<T> work) {
        if (sourcePageId < targetPageId) {
            lock(sourcePageId, sourceDraftAllowed);
            lock(targetPageId, targetDraftAllowed);
        } else {
            lock(targetPageId, targetDraftAllowed);
            lock(sourcePageId, sourceDraftAllowed);
        }
        return work.get();
    }

    private TeamPageEntity lock(Long pageId, boolean draftAllowed) {
        TeamPageEntity page = entityManager.find(TeamPageEntity.class, pageId, LockModeType.PESSIMISTIC_WRITE);
        if (page == null || (!draftAllowed && page.isOrganizationYearlyDraft())) {
            throw new BusinessException(MemberErrorCode.PAGE_NOT_FOUND);
        }
        return page;
    }
}
