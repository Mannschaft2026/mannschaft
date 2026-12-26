package com.mannschaft.app.auth.service;

import com.mannschaft.app.auth.event.UserProfileUpdatedEvent;
import com.mannschaft.app.common.DomainEventPublisher;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * プロフィールの更新が確定したことを {@link UserProfileUpdatedEvent} で知らせる。
 *
 * <p>利用者のアイコンを書き換える {@code ProfileMediaService} は、コンストラクタの署名が ArchUnit 凍結ストア
 * （D-3 / D-5）の照合キーに載っていて発行部品を注入できない。そのため呼び出し元が更新の確定後にここを呼ぶ。
 * 受け手は {@code @TransactionalEventListener(AFTER_COMMIT)} なので、発行のためのトランザクションを開く。</p>
 */
@Service
@RequiredArgsConstructor
public class UserProfileUpdateNotifier {

    private final DomainEventPublisher eventPublisher;

    /** 更新を確定させた後に呼ぶこと。 */
    @Transactional
    public void profileUpdated(Long userId) {
        eventPublisher.publish(new UserProfileUpdatedEvent(userId));
    }
}
