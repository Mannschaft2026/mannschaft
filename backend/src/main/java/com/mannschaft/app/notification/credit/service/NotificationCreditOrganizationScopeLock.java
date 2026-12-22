package com.mannschaft.app.notification.credit.service;

import java.util.Optional;

/** 通知クレジットの Stripe 操作が終わるまで組織の閉鎖を直列化する。 */
public interface NotificationCreditOrganizationScopeLock {
    Optional<String> lockActiveSlugById(Long organizationId);
}
