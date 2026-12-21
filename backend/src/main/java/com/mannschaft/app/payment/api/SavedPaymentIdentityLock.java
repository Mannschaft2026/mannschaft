package com.mannschaft.app.payment.api;

import com.mannschaft.app.payment.service.PaymentMethodService.SavedPaymentIdentity;
import java.util.Optional;
import java.util.function.Function;

/** 呼出元の確定処理が終わるまで、保存済みの支払先を固定する読み取りポート。 */
public interface SavedPaymentIdentityLock {

    /** 独立した payment TX で支払先の参照を固定し、同期の確定処理が終わるまで保持する。 */
    <T> T withSavedPaymentIdentity(Long userId, Function<Optional<SavedPaymentIdentity>, T> operation);
}
