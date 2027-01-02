package com.mannschaft.app.corkboard.dto;

/** 所属チームのボードとチーム名。 */
public record SharedTeamCorkboardItemResponse(CorkboardResponse board, String teamName) {}
