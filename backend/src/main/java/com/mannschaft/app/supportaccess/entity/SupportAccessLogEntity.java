package com.mannschaft.app.supportaccess.entity;

import com.mannschaft.app.supportaccess.SupportAccessEventKind;
import com.mannschaft.app.common.entity.UuidV7Entity;
import com.mannschaft.app.gdpr.PersonalData;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.PrePersist;
import jakarta.persistence.Table;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.experimental.SuperBuilder;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;
import java.util.UUID;

/** F10.9 代理中の閲覧記録（support_access_logs）。本人も閲覧できる。 */
@Entity
@PersonalData(category = "support_access_logs")
@Table(name = "support_access_logs")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
@SuperBuilder(toBuilder = true)
public class SupportAccessLogEntity extends UuidV7Entity {

    /** 退会30日後の匿名化（SupportAccessRetentionService の一括 UPDATE）で NULL になる（許可を物理削除するため。本人との紐付けを断つ）。 */
    @Column(name = "grant_id", columnDefinition = "BINARY(16)")
    private UUID grantId;

    @Column(name = "operator_user_id", nullable = false)
    private Long operatorUserId;

    /** 退会30日後の匿名化で NULL になる（運営者・時刻・route・状態は残す）。 */
    @Column(name = "target_user_id")
    private Long targetUserId;

    @Enumerated(EnumType.STRING)
    @Column(name = "event_kind", nullable = false, length = 20)
    private SupportAccessEventKind eventKind;

    @Column(name = "http_method", length = 10)
    private String httpMethod;

    /** クエリ文字列は保存しない（PII 回避）。 */
    @Column(name = "request_path", length = 512)
    private String requestPath;

    @Column(name = "route_pattern", length = 255)
    private String routePattern;

    @Column(name = "scope_type", length = 20)
    private String scopeType;

    /** 退会30日後の匿名化で NULL になる（パスで伏せた ID が戻る経路を断つ。scope_type は残す）。 */
    @Column(name = "scope_id")
    private Long scopeId;

    @Column(name = "http_status")
    private Short httpStatus;

    @Column(name = "deny_code", length = 30)
    private String denyCode;

    @Column(name = "occurred_at", nullable = false)
    private Instant occurredAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    /**
     * 新しく作る行は、本人・許可の紐付けを必ず持つ（NULL は退会30日後の匿名化だけが一括 UPDATE で作る）。
     * DB の CHECK（chk_support_access_logs_grant_target_pair）は「両方 NULL か両方値あり」までしか見ないため、
     * 「新規の行が両方 NULL」はここで止める。
     */
    @PrePersist
    void requireLinkOnCreate() {
        if (grantId == null || targetUserId == null) {
            throw new IllegalStateException("閲覧記録の新規作成には grantId と targetUserId が必要です（NULL は退会時の匿名化専用）");
        }
    }

    /** chain の後に応答状態と最適一致パターンを書き足す。 */
    public void complete(int httpStatus, String routePattern) {
        this.httpStatus = (short) httpStatus;
        this.routePattern = routePattern != null && routePattern.length() > 255 ? routePattern.substring(0, 255) : routePattern;
    }
}
