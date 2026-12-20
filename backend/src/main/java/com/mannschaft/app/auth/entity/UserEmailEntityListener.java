package com.mannschaft.app.auth.entity;

import com.mannschaft.app.auth.service.UserEmailLookup;
import com.mannschaft.app.auth.service.UserEmailRotationState;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PostUpdate;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.ObjectProvider;

/** メール変更時に暗号化列と照合列を同じ保存操作で更新する。 */
@Component
public class UserEmailEntityListener {
    private final UserEmailLookup lookup;
    private final ObjectProvider<UserEmailRotationState> rotationState;

    public UserEmailEntityListener(UserEmailLookup lookup, ObjectProvider<UserEmailRotationState> rotationState) {
        this.lookup = lookup;
        this.rotationState = rotationState;
    }

    @PrePersist
    @PreUpdate
    public void updateLookup(UserEntity user) {
        if (user.needsEmailLookup()) {
            rotationState.getObject().lockForSingleWriter();
            user.updateEmailLookup(lookup.key(user.getEmail()));
        }
    }
    @PostLoad
    @PostPersist
    @PostUpdate
    public void rememberEmail(UserEntity user) {
        user.rememberEmail();
    }
}
