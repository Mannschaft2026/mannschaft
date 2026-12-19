package com.mannschaft.app.payment.api;

import com.mannschaft.app.payment.service.PaymentMethodService.SavedPaymentIdentity;
import java.util.Optional;

/** 呼出元の確定処理が終わるまで、保存済みの支払先を固定する読み取りポート。 */
public interface SavedPaymentIdentityLock {

    /** 呼出元の書込トランザクションで顧客行をロックし、支払先の参照だけを読む。 */
    Optional<SavedPaymentIdentity> lockSavedPaymentIdentity(Long userId);
}
