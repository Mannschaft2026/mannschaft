package com.mannschaft.app.supporter.repository;

/**
 * 申請の {@code (id, userId)} だけのスカラー投影（CMP-261010-1128 §2.3。申請の実体を永続化コンテキストへ載せない）。
 */
public interface SupporterApplicantView {

    /** 申請 ID。 */
    Long getId();

    /** 申請者のユーザー ID。 */
    Long getUserId();
}
