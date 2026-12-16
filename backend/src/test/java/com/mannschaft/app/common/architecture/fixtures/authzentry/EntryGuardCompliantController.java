package com.mannschaft.app.common.architecture.fixtures.authzentry;

import com.mannschaft.app.team.service.TeamService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 番人（G2・G3）の自己検査用ダミー: 違反しない Controller。
 * 種別は enum、スコープID は Long（変換は ScopeSlugIdConverter 任せ）、スコープ種別と無関係な String は許される。
 * 解決メソッドと無関係な {@code TeamService} の呼び出し（解決ではない）も検出されない。
 */
@RestController
@RequestMapping("/api/v1/fixture-ok")
public class EntryGuardCompliantController {

    private final TeamService teamService;

    public EntryGuardCompliantController(TeamService teamService) {
        this.teamService = teamService;
    }

    public enum Kind { TEAM, ORGANIZATION }

    @GetMapping("/typed")
    public String typed(@RequestParam("scope_type") Kind scopeType, @RequestParam("scope_id") Long scopeId) {
        return scopeType + ":" + scopeId;
    }

    @GetMapping("/keyword")
    public String keyword(@RequestParam("keyword") String keyword, @PathVariable("sortType") String sortType) {
        return keyword + sortType;
    }

    @GetMapping("/not-resolve")
    public Object notResolve(@RequestParam("id") Long id) {
        return teamService.isProvisioned(id);
    }

    /** ハンドラではない補助メソッド（マッピング注釈が無い）の String scopeType は G2 の対象外。 */
    String helper(String scopeType) {
        return scopeType;
    }
}
