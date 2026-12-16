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

    /** G2: 同名オーバーロード（引数構成が違う）。シグネチャで別行になるべき。 */
    @GetMapping("/by-query-2")
    public String byQuery(@RequestParam("scope_type") String anyName, @RequestParam("n") Long n) {
        return anyName + n;
    }

    /** G2: 名前が scope の @RequestParam もスコープ種別（?scope=team 形。IcalController 相当）。 */
    @GetMapping("/by-scope-param")
    public String byScopeParam(@RequestParam("scope") String scope) {
        return scope;
    }

    /** G2: 名前が scope の @PathVariable もスコープ種別（/{scope}/{scopeId} 形）。 */
    @GetMapping("/by-scope/{scope}")
    public String byScope(@PathVariable("scope") String scope) {
        return scope;
    }

    /** G3: メソッド参照での解決（getMethodCallsFromSelf に現れない）。 */
    @GetMapping("/resolve-ref")
    public Long resolveByReference(@RequestParam("slug") String slug) {
        return java.util.Optional.of(slug).map(teamService::resolveTeamId).orElse(null);
    }

    /** G3: 同名オーバーロードの直呼び。 */
    @GetMapping("/resolve-direct")
    public Long resolveDirect(@RequestParam("slug") String slug) {
        return teamService.resolveTeamId(slug);
    }

    @GetMapping("/resolve-direct-2")
    public Long resolveDirect(@RequestParam("slug") String slug, @RequestParam("n") Long n) {
        return teamService.resolveTeamId(slug) + n;
    }
}
