package com.mannschaft.app.corkboard.dto;

import java.util.List;

/** 所属チームの共有ボードのページ。 */
public record SharedTeamCorkboardPageResponse(
        List<SharedTeamCorkboardItemResponse> content, int page, int size, boolean hasNext) {}
