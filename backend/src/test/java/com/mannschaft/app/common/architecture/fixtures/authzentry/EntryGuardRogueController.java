package com.mannschaft.app.common.architecture.fixtures.authzentry;

import com.mannschaft.app.team.service.TeamService;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 番人（G2・G3）の自己検査用ダミー: 違反する Controller。
 * スコープ種別を String で受け取る（G2）、slug を自分で解決する（G3）。
 */
@RestController
@RequestMapping("/api/v1/fixture")
public class EntryGuardRogueController {

    private final TeamService teamService;

    public EntryGuardRogueController(TeamService teamService) {
        this.teamService = teamService;
    }

    /** G2: クエリの scope_type を String で受ける（名前は annotation の値で決まる）。 */
    @GetMapping("/by-query")
    public String byQuery(@RequestParam("scope_type") String anyName) {
        return anyName;
    }

    /** G2: パス変数 scopeType を String で受ける（名前は引数名から決まる）。 */
    @GetMapping("/by-path/{scopeType}")
    public String byPath(@PathVariable String scopeType) {
        return scopeType;
    }

    /** G3: ラムダの中で slug を解決する（外側のメソッド名として検出されるべき）。 */
    @GetMapping("/resolve")
    public Long resolveInLambda(@RequestParam("slug") String slug) {
        return java.util.Optional.of(slug).map(s -> teamService.resolveTeamId(s)).orElse(null);
    }
}
