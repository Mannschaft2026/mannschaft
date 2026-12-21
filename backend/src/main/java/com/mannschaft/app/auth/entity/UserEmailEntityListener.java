package com.mannschaft.app.auth.entity;

import com.mannschaft.app.auth.service.UserEmailLookup;
import com.mannschaft.app.auth.service.UserEmailRotationState;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PostUpdate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/** メール変更時に暗号化列と照合列を同じ保存操作で更新する。 */
@Component
public class UserEmailEntityListener {
    private final ObjectProvider<UserEmailLookup> lookup;
    private final ObjectProvider<UserEmailRotationState> rotationState;

    public UserEmailEntityListener(ObjectProvider<UserEmailLookup> lookup,
            ObjectProvider<UserEmailRotationState> rotationState) {
        this.lookup = lookup;
        this.rotationState = rotationState;
    }

    @PrePersist
    public void onInsert(UserEntity user) {
        updateLookup(user);
    }

    @PreUpdate
    public void onUpdate(UserEntity user) {
        if (user.hasEmailChanged()) updateLookup(user);
    }

    private void updateLookup(UserEntity user) {
        var state = rotationState.getObject().lockForWriter();
        // JDBC に依存する照合 bean は、Hibernate のリスナー生成時ではなく保存時に解決する。
        var values = lookup.getObject().writeValues(user.getEmail(), state.slot(), state.hasPendingLookup());
        user.updateEmailLookups(values.a(), values.b());
    }

    @PostLoad
    @PostPersist
    @PostUpdate
    public void rememberEmail(UserEntity user) {
        user.rememberEmail();
    }
}
