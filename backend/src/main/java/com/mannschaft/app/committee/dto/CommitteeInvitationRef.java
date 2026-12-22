package com.mannschaft.app.committee.dto;

/**
 * 招集状の最小参照（ロック前の宛先判定用）。
 *
 * <p>受諾はロック前に宛先本人かを判定するが、招集状の Entity を永続化コンテキストへ載せると、
 * ロック後の {@code findByIdForUpdate} が既存インスタンスを返して DB の最新値で上書きされない。
 * そのためロック前は Entity ではなくこの射影だけを読む（CMP-261125-2349）。</p>
 */
public record CommitteeInvitationRef(Long id, Long committeeId, Long inviteeUserId) {
}
