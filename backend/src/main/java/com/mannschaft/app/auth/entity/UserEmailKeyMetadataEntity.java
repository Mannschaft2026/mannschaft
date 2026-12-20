package com.mannschaft.app.auth.entity;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

/** メール照合鍵の状態表。更新・遷移は専用のロック境界で行う。 */
@Entity
@Table(name = "user_email_key_metadata")
public class UserEmailKeyMetadataEntity {
    @Id
    @Column(name = "singleton_key")
    private Byte singletonKey;
    @Column(name = "lookup_key_check", nullable = false, length = 64)
    private String lookupKeyCheck;
    @Column(name = "active_slot", nullable = false, length = 1)
    private String activeSlot;
    @Column(name = "active_key_id", nullable = false, length = 100)
    private String activeKeyId;
    @Column(name = "migration_state", nullable = false, length = 16)
    private String migrationState;
    @Column(name = "migration_epoch", nullable = false)
    private Long migrationEpoch;
    @Column(name = "pending_key_id", length = 100)
    private String pendingKeyId;
    @Column(name = "pending_key_check", length = 64)
    private String pendingKeyCheck;

    protected UserEmailKeyMetadataEntity() { }
}
