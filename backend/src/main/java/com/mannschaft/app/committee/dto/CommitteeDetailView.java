package com.mannschaft.app.committee.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 委員会詳細 API が返しうる 2 種類の表示（全項目 / 縮小）の共通型。
 * {@code viewLevel}（FULL / LIMITED）で見分ける。
 */
@Schema(oneOf = {CommitteeResponse.class, CommitteeLimitedResponse.class})
public sealed interface CommitteeDetailView permits CommitteeResponse, CommitteeLimitedResponse {

    /** 表示段階（FULL / LIMITED）。 */
    String getViewLevel();
}
