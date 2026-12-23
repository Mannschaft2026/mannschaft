package com.mannschaft.app.cms.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.mannschaft.app.cms.Visibility;
import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.AssertTrue;
import jakarta.validation.constraints.NotNull;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

import java.util.EnumSet;
import java.util.Set;

/**
 * 個人記事の掲載申請の要求（CMP-261207-0834。{@code POST /api/v1/users/me/blog/posts/{id}/publication-requests}）。
 *
 * <p>掲載先は {@code teamId}・{@code organizationId} のちょうど一方。希望する閲覧範囲は
 * {@link #PUBLICATION_VISIBILITIES} の 6 つだけを受け付ける（{@code FOLLOWERS_ONLY}・{@code PRIVATE}・有料の
 * {@code CUSTOM}・テンプレート ID の欄が無い {@code CUSTOM_TEMPLATE} は 400）。入力の検証は掲載先の門・記事の門より
 * 先に行う（判定順の 1 行目。F06.1:1586-1597）。</p>
 */
@Getter
@RequiredArgsConstructor
public class PublicationRequestApplyRequest {

    /** 掲載申請・承認で受け付ける閲覧範囲。 */
    public static final Set<Visibility> PUBLICATION_VISIBILITIES = EnumSet.of(Visibility.PUBLIC,
            Visibility.MEMBERS_ONLY, Visibility.SUPPORTERS_AND_ABOVE, Visibility.MEMBERS_AND_ABOVE,
            Visibility.ADMINS_AND_ABOVE, Visibility.SCOPE_AFFILIATED);

    /** 掲載先チームの ID。 */
    private final Long teamId;

    /** 掲載先組織の ID。 */
    private final Long organizationId;

    /** 希望する閲覧範囲（承認者が承認時に決め直せる）。 */
    @NotNull
    private final Visibility requestedVisibility;

    /** teamId・organizationId のちょうど一方だけが指定されていること。 */
    @JsonIgnore
    @Schema(hidden = true)
    @AssertTrue(message = "{cms.validation.share_target_exactly_one}")
    public boolean isTargetExactlyOne() {
        return (teamId != null) != (organizationId != null);
    }

    /** 閲覧範囲が掲載で受け付ける値であること。 */
    @JsonIgnore
    @Schema(hidden = true)
    @AssertTrue(message = "{cms.validation.publication_visibility}")
    public boolean isRequestedVisibilityAllowed() {
        return requestedVisibility == null || PUBLICATION_VISIBILITIES.contains(requestedVisibility);
    }
}
