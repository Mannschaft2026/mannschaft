package com.mannschaft.app.auth.entity;

import com.mannschaft.app.auth.service.UserEmailLookup;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.PostLoad;
import jakarta.persistence.PostPersist;
import jakarta.persistence.PostUpdate;
import org.springframework.stereotype.Component;

/** メール変更時に暗号化列と照合列を同じ保存操作で更新する。 */
@Component
public class UserEmailEntityListener {
    private final UserEmailLookup lookup;

    public UserEmailEntityListener(UserEmailLookup lookup) {
        this.lookup = lookup;
    }

    @PrePersist
    @PreUpdate
    public void updateLookup(UserEntity user) {
        if (user.needsEmailLookup()) {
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
