package com.mannschaft.app.auth.event;

import com.mannschaft.app.common.event.BaseEvent;
import lombok.Getter;

/**
 * 利用者のプロフィール（表示名・アバター）が更新されたことを知らせるイベント。
 *
 * <p>発行元は {@code UserService#updateProfile} と、利用者のアイコンの確定・削除（{@code UserProfileUpdateNotifier} 経由）。
 * 値は載せない。受け手はコミット後に最新の値を読む。</p>
 */
@Getter
public class UserProfileUpdatedEvent extends BaseEvent {

    private final Long userId;

    public UserProfileUpdatedEvent(Long userId) {
        super();
        this.userId = userId;
    }
}
