package com.mannschaft.app.committee.dto;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 委員会一覧の 1 行が取りうる 2 種類の表示（全項目 / 縮小）の共通型。
 * {@code viewLevel}（FULL / LIMITED）で見分ける。
 */
@Schema(oneOf = {CommitteeSummaryResponse.class, CommitteeLimitedResponse.class})
public sealed interface CommitteeListItem
        permits CommitteeSummaryResponse, CommitteeResponse, CommitteeLimitedResponse {

    /** 表示段階（FULL / LIMITED）。 */
    String getViewLevel();
}
