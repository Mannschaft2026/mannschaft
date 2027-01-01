package com.mannschaft.app.config;

import com.mannschaft.app.common.featuregate.ExtendedScopeView;
import com.mannschaft.app.common.featuregate.ExtendedScopeViewTargets;
import com.mannschaft.app.common.featuregate.ExtendedScopeViewTargets.HeaderKind;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.headers.Header;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.HeaderParameter;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * {@link ExtendedScopeViewTargets} の一覧に載る操作へ、表示版ヘッダ（陣 A4-7 T0）の契約を OpenAPI に書く。
 *
 * <ul>
 *   <li>すべての対象: 2xx の応答ヘッダ {@value ExtendedScopeView#HEADER_NAME}（{@code OPEN}／{@code CLOSED}）。</li>
 *   <li>OPTIONAL・REQUIRED（書き込み）のうち照合を導入済み（{@code matchWired}）の操作だけ: 要求ヘッダ（REQUIRED のときだけ {@code required: true}）と、400 {@code FEATURE_GATE_003}・
 *       409 {@code FEATURE_GATE_002} の応答。既に 400・409 の記述があれば、残したまま説明を追記する。</li>
 * </ul>
 * <p>Controller には注釈を足さない。一覧の区分を変えれば生成物が追従する。何度適用しても結果は変わらない（冪等）。</p>
 */
@Component
@Order(Ordered.LOWEST_PRECEDENCE - 2)
public class ExtendedScopeViewOpenApiCustomizer implements OpenApiCustomizer {

    private static final String HEADER = ExtendedScopeView.HEADER_NAME;
    private static final String RESPONSE_HEADER_DESCRIPTION =
            "範囲外機能の表示版（OPEN=開放中、CLOSED=閉鎖中）。この応答を作った時点の確定値。"
                    + "保存のときは、取得時に受け取った値を同じ名前の要求ヘッダで送る";
    private static final String BAD_REQUEST_NOTE = "FEATURE_GATE_003: 表示版ヘッダの形式が不正（OPEN／CLOSED 以外）";
    private static final String BAD_REQUEST_NOTE_REQUIRED = "FEATURE_GATE_003: 表示版ヘッダが無い、または形式が不正（OPEN／CLOSED 以外）";
    private static final String CONFLICT_NOTE = "FEATURE_GATE_002: 取得時の表示版と現在の表示版が違う（画面の読み直しが必要）";

    private final List<ExtendedScopeViewTargets.Target> targets;

    public ExtendedScopeViewOpenApiCustomizer() {
        this(ExtendedScopeViewTargets.all());
    }

    /** 試験用。対象の一覧を差し替える。 */
    public ExtendedScopeViewOpenApiCustomizer(List<ExtendedScopeViewTargets.Target> targets) {
        this.targets = targets;
    }

    @Override
    public void customise(OpenAPI openApi) {
        if (openApi.getPaths() == null) {
            return;
        }
        for (Map.Entry<String, PathItem> path : openApi.getPaths().entrySet()) {
            String normalized = ExtendedScopeViewTargets.normalize(path.getKey());
            for (Map.Entry<PathItem.HttpMethod, Operation> operation : path.getValue().readOperationsMap().entrySet()) {
                String method = operation.getKey().name();
                targets.stream()
                        .filter(t -> t.method().equals(method) && t.pathPattern().equals(normalized))
                        .findFirst()
                        .ifPresent(t -> apply(operation.getValue(), t.kind(), t.matchWired()));
            }
        }
    }

    private static void apply(Operation operation, HeaderKind kind, boolean matchWired) {
        if (operation.getResponses() == null) {
            operation.setResponses(new ApiResponses());
        }
        for (Map.Entry<String, ApiResponse> response : operation.getResponses().entrySet()) {
            ApiResponse value = response.getValue();
            if (response.getKey().startsWith("2") && (value.getHeaders() == null || !value.getHeaders().containsKey(HEADER))) {
                value.addHeaderObject(HEADER, new Header().description(RESPONSE_HEADER_DESCRIPTION).schema(modeSchema()));
            }
        }
        // 要求ヘッダと 400・409 は、業務 Service が照合を呼ぶ操作だけ公開する（未導入の操作に契約だけ出さない）
        if (kind == HeaderKind.RESPONSE_ONLY || !matchWired) {
            return;
        }
        boolean required = kind == HeaderKind.REQUIRED;
        if (operation.getParameters() == null
                || operation.getParameters().stream().noneMatch(p -> HEADER.equals(p.getName()) && "header".equals(p.getIn()))) {
            Parameter parameter = new HeaderParameter().name(HEADER).required(required).schema(modeSchema())
                    .description(required
                            ? "取得時に受け取った範囲外機能の表示版（必須。無ければ 400）。現在と違えば 409。"
                                    + "必須の要求ヘッダは破壊的な契約変更（ヘッダを送らない旧クライアントやネイティブアプリの保存は 400 になる）"
                            : "取得時に受け取った範囲外機能の表示版（任意。送ったときだけ照合し、現在と違えば 409）");
            operation.addParametersItem(parameter);
        }
        note(operation.getResponses(), "400", "表示版ヘッダの不正",
                required ? BAD_REQUEST_NOTE_REQUIRED : BAD_REQUEST_NOTE);
        note(operation.getResponses(), "409", "範囲外機能の表示版の不一致", CONFLICT_NOTE);
    }

    private static void note(ApiResponses responses, String code, String newDescription, String note) {
        ApiResponse existing = responses.get(code);
        if (existing == null) {
            responses.addApiResponse(code, new ApiResponse().description(newDescription + "（" + note + "）"));
        } else if (existing.getDescription() == null || !existing.getDescription().contains(note)) {
            String base = existing.getDescription();
            existing.setDescription(base == null || base.isBlank() ? note : base + " / " + note);
        }
    }

    private static Schema<String> modeSchema() {
        Schema<String> schema = new Schema<>();
        schema.setTypes(Set.of("string"));
        schema.setEnum(List.of(ExtendedScopeView.Mode.OPEN.name(), ExtendedScopeView.Mode.CLOSED.name()));
        return schema;
    }
}
