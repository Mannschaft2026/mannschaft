package com.mannschaft.app.notification.credit.entity;

/** 保存カードの利用可能状態。永続化や認可は呼び出し元が担う。 */
public final class SavedCardLifecycle {
    public enum Evidence { CONTRACT, PORTAL }
    public enum Ownership { MANAGER, ORGANIZATION }
    public enum State { REGISTERING, PENDING, CONFIRMED, REVOKED }
    public enum RevocationReason {
        REMOVED, ORGANIZATION_CONFIRMATION_REVOKED, ADMIN_ROLE_LOST, WITHDRAWAL, ORGANIZATION_ARCHIVED, REGISTRATION_EXPIRED
    }

    private final Ownership ownership;
    private final Long ownerId;
    private State state;

    private SavedCardLifecycle(Ownership ownership, Long ownerId, State state) {
        this.ownership = ownership;
        this.ownerId = ownerId;
        this.state = state;
    }

    static SavedCardLifecycle restore(Ownership ownership, Long ownerId, State state) {
        if (ownership == null || state == null || (ownership == Ownership.MANAGER && (ownerId == null || ownerId <= 0))
                || (ownership == Ownership.ORGANIZATION && ownerId != null)) {
            throw new IllegalArgumentException("保存カードの状態が不正です");
        }
        return new SavedCardLifecycle(ownership, ownerId, state);
    }

    public static SavedCardLifecycle organization() {
        return new SavedCardLifecycle(Ownership.ORGANIZATION, null, State.PENDING);
    }

    public static SavedCardLifecycle managedBy(Long ownerId) {
        if (ownerId == null || ownerId <= 0) {
            throw new IllegalArgumentException("責任者が必要です");
        }
        return new SavedCardLifecycle(Ownership.MANAGER, ownerId, State.CONFIRMED);
    }

    static SavedCardLifecycle registering(Ownership ownership, Long ownerId) {
        return restore(ownership, ownerId, State.REGISTERING);
    }

    void finishRegistration() {
        if (state != State.REGISTERING) {
            throw new IllegalStateException("カードは登録処理中ではありません");
        }
        state = ownership == Ownership.ORGANIZATION ? State.PENDING : State.CONFIRMED;
    }

    public void confirm(Evidence evidence, boolean delegated) {
        if (ownership != Ownership.ORGANIZATION || state != State.PENDING) {
            throw new IllegalStateException("確認待ちの法人カードではありません");
        }
        if (evidence == null || !delegated) {
            throw new IllegalArgumentException("根拠と委任の申告が必要です");
        }
        state = State.CONFIRMED;
    }

    public void revoke() {
        state = State.REVOKED;
    }

    public boolean isUsable() { return state == State.CONFIRMED; }
    public Long ownerId() { return ownerId; }
    public Ownership ownership() { return ownership; }
    public State state() { return state; }
}
