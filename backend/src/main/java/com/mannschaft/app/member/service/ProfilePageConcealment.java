package com.mannschaft.app.member.service;

import com.mannschaft.app.common.BusinessException;
import com.mannschaft.app.member.MemberErrorCode;
import java.util.function.Supplier;

/**
 * 紹介IDから辿ったページ判定の失敗を、紹介の不在と同じ応答に揃える。
 *
 * <p>紹介IDだけを受け取る操作は、紹介を引いた後にその掲載ページで認可する。ここでページの
 * {@code PAGE_NOT_FOUND} をそのまま返すと、不在IDの {@code PROFILE_NOT_FOUND} と区別でき、
 * 閲覧できない利用者に紹介の存在が分かる（CMP-261226-0221）。紹介ID起点のページ取得・認可は
 * 必ずこのクラスを通す。ページIDを受け取る操作には使わない。</p>
 */
final class ProfilePageConcealment {

    private ProfilePageConcealment() {
    }

    static <T> T conceal(Supplier<T> pageCheck) {
        try {
            return pageCheck.get();
        } catch (BusinessException e) {
            if (e.getErrorCode() == MemberErrorCode.PAGE_NOT_FOUND) {
                throw new BusinessException(MemberErrorCode.PROFILE_NOT_FOUND);
            }
            throw e;
        }
    }
}
