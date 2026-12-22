package com.mannschaft.app.config;

import com.mannschaft.app.organization.service.OrganizationService;
import com.mannschaft.app.team.service.TeamService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.MethodParameter;
import org.springframework.core.convert.TypeDescriptor;
import org.springframework.core.convert.converter.ConditionalGenericConverter;
import org.springframework.http.HttpStatus;
import org.springframework.lang.NonNull;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.HandlerMapping;

import java.util.Set;

/**
 * スコープ識別子（team / organization）の {@code String → Long} 変換器（slug 解決の許可リスト方式）。
 *
 * <h3>規則（CMP-261126-1100・2026-12-02 マスター決定）</h3>
 * <p>非数値の slug を内部 BIGINT ID へ解決してよいのは、<b>マッチしたパターン</b>
 * （{@link HandlerMapping#BEST_MATCHING_PATTERN_ATTRIBUTE}）上で直前のセグメントが<b>リテラル</b>の
 * {@code teams} / {@code organizations} である {@code @PathVariable} だけである。
 * 直前が {@code teams} ならチーム、{@code organizations} なら組織として解決する。
 * 次のものはすべて<b>数値 ID のみ</b>で、非数値は例外（MVC では 400 COMMON_001）とし、
 * {@code TeamService} / {@code OrganizationService} を呼ばない。</p>
 * <ul>
 *   <li>{@code @RequestParam}（{@code scopeId}・{@code organizationId}・{@code organization_id}・{@code teamId} 等）</li>
 *   <li>{@code @RequestHeader}（{@code X-Organization-Id} 等）</li>
 *   <li>注釈なしの単純型、{@code @ModelAttribute} / record のフィールド</li>
 *   <li>scope でないパス変数（{@code id}・{@code userId} 等。直前リテラルが teams / organizations 以外）</li>
 *   <li>種類が変数のパス（{@code /scopes/{scopeType}/{scopeId}}・{@code /{scope}/{scopeId}}・
 *       {@code /{scopeType}/{scopeId}}）。URI の実値が {@code teams} でもパターンが変数なら数値のみ</li>
 *   <li>リクエストコンテキストやパターン属性が無い変換（MVC 外・ハンドラ解決前）</li>
 * </ul>
 *
 * <p><b>なぜ値一致で判定しないのか:</b> 以前は URI 上で値が一致した位置の直前セグメントや引数名
 * （{@code organizationId}）で解決先を推測していたため、同値の slug が複数あると組織とチームを取り違え、
 * クエリ・ヘッダの slug が別テナントの ID に解決される越境があった。判定材料を「パターン上の位置」だけに
 * 絞ることで、解決先が構造から一意に決まる。</p>
 *
 * <p><b>なぜ 1 クラスで両ドメインを扱うのか:</b> Spring MVC は {@code String → Long} の変換器を高々 1 つしか
 * 選べない。team 用と organization 用に別々に登録すると競合するため、本クラスが直前リテラルを見て
 * 解決先を一意に決める。ネスト（{@code OrgScopeId} / {@code TeamScopeId}）は別の変換先型で、本クラスとは競合しない。</p>
 *
 * <p>許可パターンで不在の slug は 404 NOT_FOUND を送出する。許可外の非数値は
 * {@link IllegalArgumentException}（404 の意図ではない）を送出し、Spring の型変換失敗として 400 になる。
 * 判定は {@link #isSlugResolvable(MethodParameter, HttpServletRequest)} に集約し、
 * {@code GlobalExceptionHandler} の 404 / 400 振り分けも同じ判定を使う。</p>
 */
@Component
public class ScopeSlugIdConverter implements ConditionalGenericConverter {

    private final TeamService teamService;
    private final OrganizationService organizationService;

    public ScopeSlugIdConverter(@Lazy TeamService teamService,
                                @Lazy OrganizationService organizationService) {
        this.teamService = teamService;
        this.organizationService = organizationService;
    }

    @Override
    public Set<ConvertiblePair> getConvertibleTypes() {
        return Set.of(new ConvertiblePair(String.class, Long.class));
    }

    @Override
    public boolean matches(@NonNull TypeDescriptor sourceType, @NonNull TypeDescriptor targetType) {
        return true;
    }

    @Override
    public Object convert(Object value, @NonNull TypeDescriptor sourceType, @NonNull TypeDescriptor targetType) {
        if (value == null) {
            return null;
        }
        String source = (String) value;
        // 数値はそのまま解釈する（どこでも共通の高速パス）
        try {
            return Long.parseLong(source);
        } catch (NumberFormatException ignored) {
            // 非数値 → 許可パターンの @PathVariable だけ slug として解決する
        }
        MethodParameter parameter = targetType.getResolvableType().getSource() instanceof MethodParameter p ? p : null;
        Scope scope = scopeOf(parameter, currentRequest());
        if (scope == null) {
            // 許可外は数値のみ。404（不在 slug）の意図ではない例外で拒否する
            throw new IllegalArgumentException("数値のIDのみ指定できます");
        }
        return resolve(source, scope);
    }

    /**
     * 対象引数が slug 解決を許す入口（パターン上の直前リテラルが teams / organizations の {@code @PathVariable}）か。
     *
     * @param parameter 変換対象のハンドラ引数（null 可。null は許可外）
     * @param request   現在のリクエスト（null 可。null・パターン属性なしは許可外）
     */
    public static boolean isSlugResolvable(@Nullable MethodParameter parameter, @Nullable HttpServletRequest request) {
        return scopeOf(parameter, request) != null;
    }

    /** 現在のリクエストに対する {@link #isSlugResolvable(MethodParameter, HttpServletRequest)}。 */
    public static boolean isSlugResolvable(@Nullable MethodParameter parameter) {
        return isSlugResolvable(parameter, currentRequest());
    }

    private enum Scope { TEAM, ORGANIZATION }

    @Nullable
    private static Scope scopeOf(@Nullable MethodParameter parameter, @Nullable HttpServletRequest request) {
        if (parameter == null || request == null) {
            return null;
        }
        PathVariable pathVariable = parameter.getParameterAnnotation(PathVariable.class);
        if (pathVariable == null) {
            return null;
        }
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (pattern == null) {
            return null;
        }
        String name = !pathVariable.name().isEmpty() ? pathVariable.name() : pathVariable.value();
        if (name.isEmpty()) {
            name = parameter.getParameterName();
        }
        if (name == null) {
            return null;
        }
        String[] segments = pattern.toString().split("/");
        for (int i = 1; i < segments.length; i++) {
            if (name.equals(variableName(segments[i]))) {
                return switch (segments[i - 1]) {
                    case "teams" -> Scope.TEAM;
                    case "organizations" -> Scope.ORGANIZATION;
                    default -> null;
                };
            }
        }
        return null;
    }

    /** セグメントが {@code {name}} / {@code {name:regex}} 全体ならその変数名、それ以外は null。 */
    @Nullable
    private static String variableName(String segment) {
        if (!segment.startsWith("{") || !segment.endsWith("}")) {
            return null;
        }
        String body = segment.substring(1, segment.length() - 1);
        int colon = body.indexOf(':');
        return colon >= 0 ? body.substring(0, colon) : body;
    }

    @Nullable
    private static HttpServletRequest currentRequest() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attrs
                ? attrs.getRequest() : null;
    }

    private Long resolve(String source, Scope scope) {
        try {
            return switch (scope) {
                case ORGANIZATION -> organizationService.resolveOrgId(source);
                case TEAM -> teamService.resolveTeamId(source);
            };
        } catch (ResponseStatusException e) {
            // 既に適切なステータスを持つ例外はそのまま伝播させる
            throw e;
        } catch (Exception e) {
            // 解決失敗（不在 slug 等）は 404 に統一する（型変換失敗の 400 に落とさない）
            String label = scope == Scope.ORGANIZATION ? "組織が見つかりません: " : "チームが見つかりません: ";
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, label + source);
        }
    }
}
