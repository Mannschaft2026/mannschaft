// 先行リリースの範囲外の言及の番人（scope_out_mentions.py）の JS/TS/Vue の読み手。
//
// 手書きの字句解析はしない。.ts は TypeScript のコンパイラ API で、.vue は @vue/compiler-sfc で SFC とテンプレートを
// 構文解析し、テンプレートの式は script setup と同じ仮想の TS ファイルに書き出して TypeScript で読む（v-for は for...of、
// スロットの引数は関数の引数になるので、束縛とスコープは TypeScript の型検査器の記号で正確に取れる）。
//
// 入力（引数で渡すファイルの JSON）: {"files": [{"path": 絶対パス, "rel": frontend/app からのパス}], "rules": {"rel\u0000式": [値]}}
// 出力（標準出力の JSON）: {"files": {rel: {calls, refs, census, keys}}, "usedRules": ["rel\u0000式"]}
//   calls:  翻訳関数の呼び出し [{pos, name, canon, pats|null, display, pass}]（pass は包みの中の素通し）
//   refs:   数え合わせ用の参照 [{pos, name, kind: "call"|"value"}]（呼び出しの取り出しとは別の走査で、識別子の参照から数える）
//   census: 翻訳関数に渡さない文字列 {strings: [値], pats: [型]}
//
// 値を確定してよい形（許可リスト。これ以外は未解決）:
//   文字列・補間の無いテンプレート（中身が KEY_TEXT の文字だけ）、テンプレート・`+` の連結（先頭が解けなければ未解決、
//   先頭以外は任意の文字列 WILD）、三項演算子・`??`・`||`（全ての枝が解けること）、括弧・`as`・`satisfies`・`!`・`<T>x`、
//   `computed(() => 式)`・`() => 式`、名前・`名前.プロパティ`（末尾の `.value` は外す）、展開規則の表。
//   名前は、記号の宣言が 1 つで、ファイルの中でその束縛への書き込みが初期化の 1 回だけのとき:
//     変数（初期化子を解く）、関数の引数（関数が名前付きで、export も値渡しもされず、全ての呼び出しの引数が解けるとき。
//     メソッド・分割代入の引数は未解決）、for...of のループ変数と配列のメソッドの要素の引数（配列が下の形のとき）。
//   `名前.プロパティ`: 名前が const で、参照が全て読み出しで、初期化子が許可リストの形のオブジェクトのリテラル（全ての
//     プロパティが `識別子か文字列: リテラルの値`）か、その配列の要素（ループ変数）。ファイルの中にそのプロパティへの代入が
//     あれば未解決。
import fs from "node:fs";
import ts from "typescript";
import { parse as parseSfc } from "@vue/compiler-sfc";

const T_CALLS = new Set(["t", "$t", "te", "$te", "tm", "$tm", "tc", "$tc", "rt", "$rt"]);
const CANONICAL = { $t: "t", tc: "t", $tc: "t", $te: "te", $tm: "tm", $rt: "rt" };
const canonical = (n) => CANONICAL[n] ?? n;
const I18N_PROPS = new Set(["t", "te", "tm", "tc", "rt", "$t", "$te", "$tm", "$tc", "$rt"]);
const I18N_TYPES = new Set(["Translate", "ComposerTranslation"]);
const KEYPATH = "__KEYPATH__";
const WILD = "\u0003";
const MAX_COMBOS = 2000;
const KEY_TEXT = /^[A-Za-z0-9_.\-]*$/;
const ELEMENT_METHODS = { map: [0], flatMap: [0], forEach: [0], filter: [0], find: [0], findLast: [0], findIndex: [0],
  some: [0], every: [0], sort: [0, 1], reduce: [1] };
const READ_METHODS = new Set(["map", "flatMap", "forEach", "filter", "find", "findLast", "findIndex", "some", "every",
  "includes", "indexOf", "slice", "concat", "join", "length", "at", "entries", "keys", "values", "reduce"]);

const input = JSON.parse(fs.readFileSync(process.argv[2], "utf8"));
const rules = new Map(Object.entries(input.rules ?? {}));
const usedRules = new Set();

// ---------------------------------------------------------------------------------------------
// .vue → 仮想の TS ファイル
// ---------------------------------------------------------------------------------------------

// テンプレートは @vue/compiler-sfc の解析結果を、コンパイラの正規化（transformBind など）と同じ意味の形にそろえてから
// 仮想の TS に書き出す。読めない形は UNREADABLE の呼び出しにして台帳の「要対応」の行へ送る（黙って飛ばす経路は無い）。
//   属性（静的）: keypath は keypath の呼び出し、それ以外は文字列の数え上げ（census）
//   v-bind:x="e"・:x="e"・.x="e" → (e)。属性名だけの :x は、コンパイラと同じく x をキャメルケースにした名前の式
//   動的な引数 :[a]="e"・@[a]="e"・#[a]="p" → 引数の式 (a) も読む。i18n-t の要素では keypath かを示せないので要対応
//   v-bind="obj"（一括の束縛） → (obj)。i18n-t の要素では keypath かを示せないので要対応
//   v-on:x="e"・@x="e" → (($event) => { e })。式の無い @x.stop は読むものが無い
//   v-slot / #x="p" → 子を ((p) => { ... }) で包む。式の無い #x は引数の無い関数
//   v-for="v in e" → for (const v of e) { ... }。解析できない v-for は要対応
//   v-if・v-else-if・v-show・v-model・v-text・v-html・v-memo・カスタムのディレクティブの式 → (e)
//   式の要るディレクティブに式が無い → 要対応。v-else・v-cloak・v-once・v-pre と、式の無いカスタムのディレクティブは読むものが無い
//   テンプレート・スクリプトが外部ファイル（src）か、テンプレートが HTML 以外（lang）→ 要対応
const UNREADABLE = "__UNREADABLE__";
const I18N_T_TAGS = new Set(["i18n-t", "I18nT", "i18n", "I18n", "i18nt"]);
const NEEDS_EXP = new Set(["if", "else-if", "show", "model", "text", "html", "memo", "for"]);
const camelize = (str) => str.replace(/-(\w)/g, (_, c) => (c ? c.toUpperCase() : ""));
const unreadable = (what) => `${UNREADABLE}(${JSON.stringify(what)});`;

function vueToTs(text, path) {
  const { descriptor, errors } = parseSfc(text, { filename: path, ignoreEmpty: false });
  if (errors.length) throw new Error(`SFC を構文解析できない: ${path}: ${errors[0].message ?? errors[0]}`);
  const parts = [];
  const top = [];
  for (const [kind, block] of [["script", descriptor.script], ["script", descriptor.scriptSetup]]) {
    if (!block) continue;
    if (block.src) top.push(unreadable(`外部ファイルの ${kind} src`));
    parts.push(block.content);
  }
  const statics = [];
  const tpl = descriptor.template;
  if (tpl) {
    if (tpl.src) top.push(unreadable("外部ファイルの template src"));
    else if (tpl.lang && tpl.lang !== "html") top.push(unreadable(`テンプレートの lang=${tpl.lang}`));
    else if (!tpl.ast) throw new Error(`テンプレートを構文解析できない: ${path}`);
    else {
      const out = [];
      for (const child of tpl.ast.children) emitNode(child, out, statics);
      parts.push(`\n;function __template__() {\n${out.join("\n")}\n}\n`);
    }
  }
  if (top.length) parts.push(top.join("\n"));
  return { code: parts.join("\n;\n"), statics };
}

function emitNode(node, out, statics) {
  // 1: 要素, 5: {{ }}。2: 文字・3: コメントは読むものが無い
  if (node.type === 5) { out.push(`(${node.content.content});`); return; }
  if (node.type !== 1) return;
  const inner = [];  // 要素ごとに評価する式（v-for のループの内側・v-slot の外側）
  const before = [];  // v-for より先に評価する式（同じ要素の v-if・v-else-if）
  const isI18nT = I18N_T_TAGS.has(node.tag);
  let vfor = null;
  let slot = null;
  for (const p of node.props) {
    if (p.type === 6) {
      const value = p.value ? p.value.content : "";
      if (p.name === "keypath") inner.push(`${KEYPATH}(${JSON.stringify(value)});`);
      else statics.push(value);
      continue;
    }
    // 7: ディレクティブ
    let exp = p.exp ? p.exp.content : null;
    const staticArg = p.arg && p.arg.type === 4 && p.arg.isStatic ? p.arg.content : null;
    const dynamicArg = p.arg && !staticArg ? p.arg.content ?? p.arg.loc?.source ?? "" : null;
    if (dynamicArg !== null) {
      inner.push(`(${dynamicArg});`);
      if (isI18nT && p.name === "bind") inner.push(unreadable(`i18n-t の動的な引数 ${p.rawName}`));
    }
    if (p.name === "for") {
      if (!p.forParseResult || !p.forParseResult.source) { inner.push(unreadable(`v-for="${exp ?? ""}"`)); continue; }
      vfor = p;
      continue;
    }
    if (p.name === "slot") { slot = p; continue; }
    if (p.name === "bind" && exp === null) {
      if (staticArg !== null) exp = camelize(staticArg);  // 属性名だけの :x（Vue 3.4 以降。transformBind と同じ）
      else { inner.push(unreadable(`${p.rawName} の式が無い`)); continue; }
    }
    if (p.name === "bind" && !p.arg && isI18nT) { inner.push(`(${exp});`); inner.push(unreadable(`i18n-t の一括の束縛 v-bind="${exp}"`)); continue; }
    if (exp === null) {
      if (NEEDS_EXP.has(p.name)) inner.push(unreadable(`v-${p.name} の式が無い`));
      continue;  // v-else・v-cloak・v-once・v-pre・式の無い @x・カスタムのディレクティブは読むものが無い
    }
    if (p.name === "bind" && staticArg === "keypath") inner.push(`${KEYPATH}(${exp});`);
    else if (p.name === "on") inner.push(`(($event: any) => { ${exp}\n});`);
    else if (p.name === "if" || p.name === "else-if") before.push(`(${exp});`);  // Vue 3 は v-if を v-for より先に評価する
    else inner.push(`(${exp});`);
  }
  // Vue の評価のスコープに合わせて置く:
  //   v-if・v-else-if → v-for の外（ループの束縛は見えない）
  //   v-for の右辺 → ループの束縛の外（`for (const v of v.items)` の TDZ で内側に束縛されないよう、先に一時の const に置く）
  //   要素の属性・イベント・v-show・v-model など → ループの内側、v-slot の外
  //   v-slot の引数 → 子の範囲だけ
  const kids = [];
  for (const c of node.children) emitNode(c, kids, statics);
  let children = kids.join("\n");
  if (slot) children = `((${slot.exp ? slot.exp.content : ""}) => {\n${children}\n});`;  // 動的なスロットの名前は上で読んだ
  let body = [...inner, children].join("\n");
  if (vfor) {
    const r = vfor.forParseResult;
    const src = `__vsrc${++vforCounter}`;
    const value = r.value?.content;
    const rest = [r.key?.content, r.index?.content].filter(Boolean);
    const head = value ? `for (const ${value} of ${src}) {` : `for (const __v of ${src}) {`;
    body = `const ${src} = (${r.source.content});\n${head}\n${rest.map((n) => `let ${n}: any;`).join("\n")}\n${body}\n}`;
  }
  out.push(`${before.join("\n")}\n{\n${body}\n}`);
}
let vforCounter = 0;

// ---------------------------------------------------------------------------------------------
// TypeScript のプログラム（1 回で全ファイル。型の解決はしない: noLib・noResolve）
// ---------------------------------------------------------------------------------------------

const sources = new Map();  // 仮想のファイル名 → {rel, code, statics}
for (const f of input.files) {
  const text = fs.readFileSync(f.path, "utf8");
  let entry;
  if (f.path.endsWith(".vue")) entry = { rel: f.rel, ...vueToTs(text, f.path) };
  else entry = { rel: f.rel, code: text, statics: [] };
  // どのファイルもモジュールにする（スクリプトのままだと、ファイルをまたいだ大域の名前に束縛されてしまう）
  entry.code += "\n;export {};\n";
  sources.set(`/v/${f.rel}.ts`, entry);
}
const options = { noLib: true, noResolve: true, target: ts.ScriptTarget.Latest, allowJs: true, types: [],
  jsx: ts.JsxEmit.Preserve };
const host = ts.createCompilerHost(options);
host.getSourceFile = (name, lang) => {
  const e = sources.get(name);
  return e ? ts.createSourceFile(name, e.code, lang, true, ts.ScriptKind.TS) : undefined;
};
host.fileExists = (name) => sources.has(name);
host.readFile = (name) => sources.get(name)?.code;
const program = ts.createProgram([...sources.keys()], options, host);
const checker = program.getTypeChecker();

// ---------------------------------------------------------------------------------------------
// 1 つのファイル
// ---------------------------------------------------------------------------------------------

const isFn = (n) => ts.isArrowFunction(n) || ts.isFunctionExpression(n) || ts.isFunctionDeclaration(n) ||
  ts.isMethodDeclaration(n) || ts.isConstructorDeclaration(n) || ts.isGetAccessor(n) || ts.isSetAccessor(n);

function strip(n) {
  while (ts.isParenthesizedExpression(n) || ts.isAsExpression(n) || ts.isSatisfiesExpression(n) ||
         ts.isNonNullExpression(n) || ts.isTypeAssertionExpression(n)) n = n.expression;
  return n;
}

function symbolOf(id) {
  if (ts.isShorthandPropertyAssignment(id.parent) && id.parent.name === id) {
    return checker.getShorthandAssignmentValueSymbol(id.parent);
  }
  return checker.getSymbolAtLocation(id);
}

function analyzeFile(sf, rel) {
  const text = sf.text;
  const diags = sf.parseDiagnostics ?? [];
  if (diags.length) {
    const d = diags[0];
    const pos = d.start ?? 0;
    throw new Error(`構文解析できない: ${rel}: ${ts.flattenDiagnosticMessageText(d.messageText, " ")}` +
      ` 付近: ${JSON.stringify(text.slice(Math.max(0, pos - 40), pos + 40))}`);
  }
  // 識別子の参照を記号ごとに集める
  const refs = new Map();  // symbol → [Identifier]
  const idents = [];
  const visit = (n) => {
    if (ts.isIdentifier(n)) {
      idents.push(n);
      const s = symbolOf(n);
      if (s) { if (!refs.has(s)) refs.set(s, []); refs.get(s).push(n); }
    }
    ts.forEachChild(n, visit);
  };
  visit(sf);
  const assignedProps = new Set();
  const walkProps = (n) => {
    if (ts.isPropertyAccessExpression(n) && isWriteTarget(n)) assignedProps.add(n.name.text);
    if (ts.isElementAccessExpression(n) && isWriteTarget(n) && ts.isStringLiteralLike(n.argumentExpression)) {
      assignedProps.add(n.argumentExpression.text);
    }
    ts.forEachChild(n, walkProps);
  };
  walkProps(sf);

  const declOf = (s) => (s && s.declarations && s.declarations.length === 1 ? s.declarations[0] : null);
  const isDeclName = (id) => {
    const p = id.parent;
    return (p.name === id && (ts.isVariableDeclaration(p) || ts.isParameter(p) || ts.isBindingElement(p) ||
      ts.isFunctionDeclaration(p) || ts.isFunctionExpression(p) || ts.isClassDeclaration(p) ||
      ts.isImportSpecifier(p) || ts.isImportClause(p) || ts.isNamespaceImport(p) || ts.isMethodDeclaration(p) ||
      ts.isPropertyDeclaration(p) || ts.isPropertyAssignment(p) || ts.isPropertySignature(p) ||
      ts.isMethodSignature(p) || ts.isTypeAliasDeclaration(p) || ts.isInterfaceDeclaration(p) ||
      ts.isEnumDeclaration(p) || ts.isEnumMember(p) || ts.isGetAccessor(p) || ts.isSetAccessor(p))) ||
      (ts.isBindingElement(p) && p.propertyName === id) || (ts.isImportSpecifier(p) && p.propertyName === id);
  };
  const COMPUTED = Symbol("computed");
  const staticName = (node) => {  // プロパティ名の値。示せなければ COMPUTED
    if (!node) return null;
    if (ts.isIdentifier(node) || ts.isPrivateIdentifier(node)) return node.text;
    if (ts.isStringLiteralLike(node) || ts.isNumericLiteral(node)) return node.text;
    if (ts.isComputedPropertyName(node)) return literalName(node.expression);
    return COMPUTED;
  };
  const literalName = (e) => {  // 計算の中・添字の式の値。リテラルでなければ COMPUTED
    e = strip(e);
    return ts.isStringLiteralLike(e) || ts.isNumericLiteral(e) ? e.text : COMPUTED;
  };
  const writesOf = (s) => (refs.get(s) ?? []).filter((id) => !isDeclName(id) && isWriteTarget(id));
  // export された記号（`export const`・`export function`・宣言と別の `export { x }`・別名の `export { x as y }`・
  // `export default x`）。型検査器のモジュールの export の一覧から、別名を元の記号まで辿って集める
  const exportedSyms = new Set();
  const moduleSym = checker.getSymbolAtLocation(sf);
  for (const e of moduleSym ? checker.getExportsOfModule(moduleSym) : []) {
    exportedSyms.add(e);
    let a = e;
    for (let i = 0; i < 8 && a && a.flags & ts.SymbolFlags.Alias; i++) {
      a = checker.getImmediateAliasedSymbol(a);
      if (a) exportedSyms.add(a);
    }
  }
  const isExported = (s) => !!s && exportedSyms.has(s);

  // --- 翻訳関数・i18n のオブジェクトの出所 -------------------------------------------------
  const funcs = new Map();  // symbol → canon
  const objs = new Set();   // symbol
  const nuxts = new Set();  // useNuxtApp() の戻り値の symbol
  const passthrough = new Set();  // 包みの中の素通しの呼び出しの位置
  const wrapFail = new Map();  // 素通しにできない包みの中の呼び出しの位置 → 台帳の対象
  const isCall = (n, name) => ts.isCallExpression(n) && ts.isIdentifier(strip(n.expression)) && strip(n.expression).text === name;
  const isObjExpr = (e) => {
    e = strip(e);
    if (isCall(e, "useI18n")) return true;
    if (ts.isIdentifier(e)) { const s = symbolOf(e); return (s && objs.has(s)) || (!s && e.text === "$i18n"); }
    if (ts.isPropertyAccessExpression(e) && e.name.text === "$i18n") {
      const o = strip(e.expression);
      if (isCall(o, "useNuxtApp") || o.kind === ts.SyntaxKind.ThisKeyword) return true;
      if (ts.isIdentifier(o)) { const s = symbolOf(o); return !!(s && nuxts.has(s)); }
    }
    return false;
  };
  const funcOf = (e) => {  // 式が翻訳関数なら canon、そうでなければ null
    e = strip(e);
    if (ts.isIdentifier(e)) {
      const s = symbolOf(e);
      if (s && funcs.has(s)) return funcs.get(s);
      return T_CALLS.has(e.text) ? canonical(e.text) : null;  // 翻訳関数の名前なら束縛によらず翻訳関数とみなす（保守側）
    }
    // `i18n.t`・`this.$t` など、末尾が翻訳関数の名前のもの（保守側）
    if (ts.isPropertyAccessExpression(e) && T_CALLS.has(e.name.text)) return canonical(e.name.text);
    if (ts.isElementAccessExpression(e) && ts.isStringLiteralLike(e.argumentExpression) &&
        T_CALLS.has(e.argumentExpression.text)) return canonical(e.argumentExpression.text);  // `i18n['t']`
    return null;
  };
  // 型が Translate / ComposerTranslation（`| undefined` などとの合併も含む）
  const i18nType = (t) => !!t && ((ts.isTypeReferenceNode(t) && ts.isIdentifier(t.typeName) && I18N_TYPES.has(t.typeName.text)) ||
    (ts.isUnionTypeNode(t) && t.types.some(i18nType)) || (ts.isParenthesizedTypeNode(t) && i18nType(t.type)));
  const typedI18n = (node) => i18nType(node.type);
  const fault = input.fault && input.fault.rel === rel ? input.fault.kind : null;
  let grown = fault !== "no-aliases";
  for (let round = 0; grown && round < 8; round++) {
    grown = false;
    const add = (id, canon) => {
      const s = symbolOf(id);
      if (s && funcs.get(s) !== canon) { funcs.set(s, canon); grown = true; }
    };
    const addObj = (id, set = objs) => {
      const s = symbolOf(id);
      if (s && !set.has(s)) { set.add(s); grown = true; }
    };
    const scan = (n) => {
      if (ts.isVariableDeclaration(n) && n.initializer) {
        const init = n.initializer;
        if (ts.isIdentifier(n.name)) {
          if (isCall(strip(init), "useNuxtApp")) addObj(n.name, nuxts);
          else if (isObjExpr(init)) addObj(n.name);
          else if (!ts.isCallExpression(strip(init))) { const c = funcOf(init); if (c) add(n.name, c); }
        } else if (ts.isObjectBindingPattern(n.name)) {
          const fromObj = isObjExpr(init);
          const fromNuxt = isCall(strip(init), "useNuxtApp") ||
            (ts.isIdentifier(strip(init)) && nuxts.has(symbolOf(strip(init))));
          for (const el of n.name.elements) {
            if (!ts.isIdentifier(el.name) || el.dotDotDotToken) continue;
            const prop = staticName(el.propertyName ?? el.name);  // 識別子・文字列・数・計算の中のリテラル
            if (fromObj && I18N_PROPS.has(prop)) add(el.name, canonical(prop));
            if (fromNuxt && prop === "$i18n") addObj(el.name);
          }
        }
      }
      if ((ts.isParameter(n) || ts.isVariableDeclaration(n)) && ts.isIdentifier(n.name) && typedI18n(n)) add(n.name, "t");
      // 代入: `x = i18n.t`
      if (ts.isBinaryExpression(n) && n.operatorToken.kind === ts.SyntaxKind.EqualsToken && ts.isIdentifier(n.left)) {
        const c = funcOf(n.right);
        if (c && !ts.isCallExpression(strip(n.right))) add(n.left, c);
      }
      // 包み: `const W = (P, ...) => 翻訳関数(P, ...)` / `function W(P, ...) { return 翻訳関数(P, ...) }`
      // 素通しにするのは、次の全てを満たすときだけ（1 つでも欠ければ、包みの中の呼び出しを要対応の行にする）:
      //   ファイルの中の参照が全て呼び出し・export しない・宣言が 1 つ・どの呼び出しも第 1 引数が実際にあり展開でない・
      //   包みの引数に既定値も残余の引数も無い
      const wrap = wrapperOf(n);
      if (wrap) {
        const { nameId, fn, call, canon } = wrap;
        const s = symbolOf(nameId);
        const uses = (refs.get(s) ?? []).filter((id) => id !== nameId);
        const callOf = (id) => (ts.isCallExpression(id.parent) && id.parent.expression === id ? id.parent : null);
        const reasons = [];
        if (!uses.every(callOf)) reasons.push("値として使う");
        if (isExported(s)) reasons.push("export");
        if (!s || s.declarations.length !== 1) reasons.push("宣言が複数");
        const sites = uses.map(callOf).filter(Boolean);
        if (sites.some((c) => !c.arguments.length)) reasons.push("引数の無い呼び出し");
        if (sites.some((c) => c.arguments.length && ts.isSpreadElement(c.arguments[0]))) reasons.push("展開の引数");
        if (fn.parameters.some((q) => q.initializer)) reasons.push("既定値");
        if (fn.parameters.some((q) => q.dotDotDotToken)) reasons.push("残余の引数");
        const pos = call.getStart(sf);
        if (!reasons.length) {
          if (funcs.get(s) !== canon) { funcs.set(s, canon); grown = true; }
          passthrough.add(pos);
          wrapFail.delete(pos);
        } else if (!passthrough.has(pos)) {
          wrapFail.set(pos, `<包み ${nameId.text}: 素通しにできない（${reasons.join("・")}）>`);
        }
      }
      ts.forEachChild(n, scan);
    };
    scan(sf);
  }
  function wrapperOf(n) {
    let nameId = null, fn = null;
    if (ts.isFunctionDeclaration(n) && n.name) { nameId = n.name; fn = n; }
    else if (ts.isVariableDeclaration(n) && ts.isIdentifier(n.name) && n.initializer &&
             (ts.isArrowFunction(n.initializer) || ts.isFunctionExpression(n.initializer))) { nameId = n.name; fn = n.initializer; }
    if (!fn || !fn.parameters.length || !ts.isIdentifier(fn.parameters[0].name)) return null;
    let body = fn.body;
    if (body && ts.isBlock(body)) {
      if (body.statements.length !== 1 || !ts.isReturnStatement(body.statements[0])) return null;
      body = body.statements[0].expression;
    }
    if (!body) return null;
    const call = strip(body);
    if (!ts.isCallExpression(call) || !call.arguments.length) return null;
    const arg = call.arguments[0];
    if (!ts.isIdentifier(arg) || symbolOf(arg) !== symbolOf(fn.parameters[0].name)) return null;
    const canon = funcOf(call.expression);
    return canon ? { nameId, fn, call, canon } : null;
  }

  // --- 値の解決 -----------------------------------------------------------------------------
  const resolve = (node, seen) => {
    node = strip(node);
    if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) {
      return KEY_TEXT.test(node.text) ? [node.text] : null;
    }
    if (ts.isTemplateExpression(node) || (ts.isBinaryExpression(node) && node.operatorToken.kind === ts.SyntaxKind.PlusToken)) {
      return concat(pieces(node), seen);
    }
    if (ts.isConditionalExpression(node)) return union([node.whenTrue, node.whenFalse], seen);
    if (ts.isBinaryExpression(node) && (node.operatorToken.kind === ts.SyntaxKind.QuestionQuestionToken ||
        node.operatorToken.kind === ts.SyntaxKind.BarBarToken)) return union([node.left, node.right], seen);
    if (ts.isArrowFunction(node) && !node.parameters.length && !ts.isBlock(node.body)) return resolve(node.body, seen);
    if (ts.isCallExpression(node) && isCall(node, "computed") && node.arguments.length === 1) {
      const a = strip(node.arguments[0]);
      if (ts.isArrowFunction(a) && !a.parameters.length && !ts.isBlock(a.body)) return resolve(a.body, seen);
      return null;
    }
    return concat([{ expr: node }], seen);
  };
  const union = (nodes, seen) => {
    const out = new Set();
    for (const n of nodes) {
      const r = resolve(n, seen);
      if (r === null) return null;
      r.forEach((x) => out.add(x));
    }
    return [...out].sort();
  };
  function pieces(node) {
    node = strip(node);
    if (ts.isBinaryExpression(node) && node.operatorToken.kind === ts.SyntaxKind.PlusToken) {
      return [...pieces(node.left), ...pieces(node.right)];
    }
    if (ts.isTemplateExpression(node)) {
      const out = [{ lit: node.head.text }];
      for (const span of node.templateSpans) { out.push({ expr: span.expression }); out.push({ lit: span.literal.text }); }
      return out.filter((p) => p.expr || p.lit !== "");
    }
    if (ts.isStringLiteral(node) || ts.isNoSubstitutionTemplateLiteral(node)) return [{ lit: node.text }];
    return [{ expr: node }];
  }
  function concat(ps, seen) {
    const alts = [];
    let first = true;
    for (const p of ps) {
      if (p.expr === undefined) {
        if (!KEY_TEXT.test(p.lit)) return null;
        alts.push([p.lit]);
      } else {
        let v = placeholder(p.expr, seen);
        if (v === null) { if (first) return null; v = [WILD]; }
        alts.push(v);
      }
      first = false;
    }
    let total = 1;
    for (const a of alts) total *= Math.max(1, a.length);
    const use = total > MAX_COMBOS ? alts.map((a) => (a.length === 1 ? a : [WILD])) : alts;
    let acc = [""];
    for (const a of use) { const next = []; for (const x of acc) for (const y of a) next.push(x + y); acc = next; }
    return [...new Set(acc)].sort();
  }
  function placeholder(expr, seen) {
    const key = expr.getText(sf).replace(/\s+/g, "");
    const rk = `${rel}\u0000${key}`;
    if (rules.has(rk)) { usedRules.add(rk); return rules.get(rk).map(String); }
    if (seen.has(expr)) return null;
    seen = new Set(seen).add(expr);
    const e = strip(expr);
    if (e !== expr || ts.isStringLiteral(e) || ts.isNoSubstitutionTemplateLiteral(e) || ts.isTemplateExpression(e) ||
        ts.isBinaryExpression(e) || ts.isConditionalExpression(e) || ts.isCallExpression(e) || ts.isArrowFunction(e)) {
      if (!ts.isIdentifier(e) && !ts.isPropertyAccessExpression(e)) {
        if (ts.isCallExpression(e) && !isCall(e, "computed")) return null;
        if (ts.isBinaryExpression(e) && ![ts.SyntaxKind.PlusToken, ts.SyntaxKind.QuestionQuestionToken,
          ts.SyntaxKind.BarBarToken].includes(e.operatorToken.kind)) return null;
        return resolve(e, seen);
      }
    }
    const chain = memberChain(e);
    if (!chain) return null;
    if (chain.length > 1 && chain[chain.length - 1].text === "value") chain.pop();
    if (chain.length === 1) return nameValues(chain[0], seen);
    if (chain.length === 2) {
      const objsrc = objectSources(chain[0], seen);
      return objsrc === null ? null : propValues(objsrc, chain[1].text, seen);
    }
    return null;
  }
  function memberChain(e) {  // a / a.b / a?.b → [Identifier...]
    const out = [];
    while (ts.isPropertyAccessExpression(e)) { out.unshift(e.name); e = strip(e.expression); }
    if (!ts.isIdentifier(e)) return null;
    out.unshift(e);
    return out;
  }
  function nameValues(id, seen) {
    const s = symbolOf(id);
    const d = declOf(s);
    if (!d || writesOf(s).length) return null;
    if (ts.isVariableDeclaration(d) && ts.isIdentifier(d.name)) {
      const loop = d.parent && d.parent.parent;
      if (loop && ts.isForOfStatement(loop) && loop.initializer === d.parent) {
        const els = arrayElements(loop.expression);
        return els === null ? null : union(els, seen);
      }
      if (loop && ts.isForInStatement(loop)) return null;
      return d.initializer ? resolve(d.initializer, seen) : null;
    }
    if (ts.isParameter(d) && ts.isIdentifier(d.name) && !d.dotDotDotToken) {
      const fn = d.parent;
      const index = fn.parameters.indexOf(d);
      const el = elementParam(fn, index);
      if (el !== undefined) return el === null ? null : union(el, seen);
      const callers = callSites(fn);
      if (!callers || !callers.length) return null;
      const args = [];
      for (const c of callers) { if (c.arguments.length <= index || c.arguments.slice(0, index + 1).some(ts.isSpreadElement)) return null; args.push(c.arguments[index]); }
      return union(args, seen);
    }
    return null;
  }
  function elementParam(fn, index) {  // 配列のメソッドに渡した関数の要素の引数 → 要素の一覧 / null（解けない）/ undefined（該当しない）
    if (!(ts.isArrowFunction(fn) || ts.isFunctionExpression(fn))) return undefined;
    const call = fn.parent;
    if (!ts.isCallExpression(call) || call.arguments[0] !== fn) return undefined;
    const callee = strip(call.expression);
    if (!ts.isPropertyAccessExpression(callee) || !(callee.name.text in ELEMENT_METHODS)) return undefined;
    if (!ELEMENT_METHODS[callee.name.text].includes(index)) return undefined;
    return arrayElements(callee.expression);
  }
  function callSites(fn) {  // 名前付きの関数の全ての呼び出し。値として使う・export しているなら null
    let nameId = null;
    if (ts.isFunctionDeclaration(fn) && fn.name) nameId = fn.name;
    else if ((ts.isArrowFunction(fn) || ts.isFunctionExpression(fn)) && ts.isVariableDeclaration(fn.parent) &&
             fn.parent.initializer === fn && ts.isIdentifier(fn.parent.name)) nameId = fn.parent.name;
    if (!nameId) return null;
    const s = symbolOf(nameId);
    if (!s || s.declarations.length !== 1 || isExported(s) || writesOf(s).length) return null;
    const out = [];
    for (const id of refs.get(s) ?? []) {
      if (id === nameId) continue;
      if (!(ts.isCallExpression(id.parent) && id.parent.expression === id)) return null;
      out.push(id.parent);
    }
    return out;
  }
  function frozenConst(id, depth = 0) {  // 変更の可能性が無いと示せる const の初期化子
    const s = symbolOf(id);
    const d = declOf(s);
    if (!d || !ts.isVariableDeclaration(d) || !ts.isIdentifier(d.name) || !d.initializer) return null;
    if (!(d.parent.flags & ts.NodeFlags.Const)) return null;
    if (isExported(s)) return null;  // 他のファイルがオブジェクト・配列の中身を変えうる
    for (const r of refs.get(s) ?? []) {
      if (r === d.name) continue;
      if (!readOnlyRef(r, depth)) return null;
    }
    return d.initializer;
  }
  function readOnlyRef(r, depth = 0) {
    while (ts.isParenthesizedExpression(r.parent) || ts.isAsExpression(r.parent) || ts.isSatisfiesExpression(r.parent) ||
           ts.isNonNullExpression(r.parent)) r = r.parent;
    const p = r.parent;
    if (ts.isPropertyAccessExpression(p) && p.expression === r) {
      if (isWriteTarget(p)) return false;
      const gp = p.parent;
      if (ts.isCallExpression(gp) && gp.expression === p) return READ_METHODS.has(p.name.text);
      return true;
    }
    if (ts.isElementAccessExpression(p) && p.expression === r) return !isWriteTarget(p);
    if (ts.isForOfStatement(p) && p.expression === r) return true;
    // 別の const の初期化子（v-for の右辺の一時の const など）: その const も読み出しだけなら読み出し
    if (ts.isVariableDeclaration(p) && p.initializer === r && ts.isIdentifier(p.name) && depth < 4) {
      return frozenConst(p.name, depth + 1) !== null;
    }
    if (ts.isSpreadElement(p)) return true;
    return false;
  }
  function literalValue(n) {
    n = strip(n);
    if (ts.isStringLiteral(n) || ts.isNoSubstitutionTemplateLiteral(n) || ts.isNumericLiteral(n)) return true;
    if ([ts.SyntaxKind.TrueKeyword, ts.SyntaxKind.FalseKeyword, ts.SyntaxKind.NullKeyword].includes(n.kind)) return true;
    if (ts.isIdentifier(n) && n.text === "undefined") return true;
    if (ts.isPrefixUnaryExpression(n) && n.operator === ts.SyntaxKind.MinusToken && ts.isNumericLiteral(n.operand)) return true;
    if (ts.isObjectLiteralExpression(n)) return literalObject(n) !== null;
    if (ts.isArrayLiteralExpression(n)) return literalArray(n) !== null;
    return false;
  }
  function unwrapInit(n) {
    n = strip(n);
    while (ts.isCallExpression(n) && ts.isIdentifier(n.expression) &&
           ["computed", "ref", "shallowRef", "readonly", "reactive"].includes(n.expression.text) && n.arguments.length === 1) {
      let a = strip(n.arguments[0]);
      if (ts.isArrowFunction(a) && !a.parameters.length && !ts.isBlock(a.body)) a = strip(a.body);
      n = a;
    }
    return n;
  }
  function literalObject(n) {
    n = unwrapInit(n);
    if (!ts.isObjectLiteralExpression(n)) return null;
    const out = new Map();
    for (const p of n.properties) {
      if (!ts.isPropertyAssignment(p)) return null;  // 展開・短縮形・メソッド・getter / setter
      let k;
      if (ts.isIdentifier(p.name) || ts.isStringLiteral(p.name)) k = p.name.text;
      else return null;  // 計算したキー・数のキー
      if (out.has(k) || !literalValue(p.initializer)) return null;
      out.set(k, p.initializer);
    }
    return out;
  }
  function literalArray(n) {
    n = unwrapInit(n);
    if (!ts.isArrayLiteralExpression(n)) return null;
    const out = [];
    for (const e of n.elements) {
      if (ts.isSpreadElement(e) || ts.isOmittedExpression(e) || !literalValue(e)) return null;
      out.push(e);
    }
    return out;
  }
  function arrayElements(expr, depth = 0) {
    expr = strip(expr);
    if (ts.isArrayLiteralExpression(expr)) return literalArray(expr);
    if (ts.isIdentifier(expr)) {  // const の連鎖（v-for の右辺の一時の const を含む）
      const init = frozenConst(expr);
      if (!init) return null;
      return ts.isIdentifier(strip(init)) && depth < 4 ? arrayElements(strip(init), depth + 1) : literalArray(init);
    }
    return null;
  }
  function objectSources(id, seen) {
    const init = frozenConst(id);
    if (init) { const o = literalObject(init); return o ? [o] : null; }
    const s = symbolOf(id);
    const d = declOf(s);
    if (!d) return null;
    let els = null;
    if (ts.isVariableDeclaration(d) && ts.isIdentifier(d.name) && ts.isForOfStatement(d.parent.parent) &&
        d.parent.parent.initializer === d.parent && !writesOf(s).length && (refs.get(s) ?? []).every((r) => r === d.name || readOnlyRef(r))) {
      els = arrayElements(d.parent.parent.expression);
    } else if (ts.isParameter(d) && ts.isIdentifier(d.name) && !writesOf(s).length &&
               (refs.get(s) ?? []).every((r) => r === d.name || readOnlyRef(r))) {
      const el = elementParam(d.parent, d.parent.parameters.indexOf(d));
      els = el === undefined ? null : el;
    }
    if (!els) return null;
    const out = [];
    for (const e of els) { const o = literalObject(e); if (!o) return null; out.push(o); }
    return out;
  }
  function propValues(objsrc, prop, seen) {
    if (assignedProps.has(prop)) return null;
    const out = new Set();
    for (const o of objsrc) {
      if (!o.has(prop)) return null;
      const r = resolve(o.get(prop), seen);
      if (r === null) return null;
      r.forEach((x) => out.add(x));
    }
    return [...out].sort();
  }

  // --- 翻訳関数の呼び出し（取り出し） -------------------------------------------------------
  const calls = [];
  const census = { strings: [], pats: [] };
  // 翻訳関数の呼び出しは、どれも calls に載せる（解けなければ動的キー。数えずに外す経路は無い）:
  //   包みの中の素通し → pass（呼び出し側で照合）／素通しにできない包みの中 → 要対応の行
  //   引数の無い呼び出し・先頭が展開の呼び出し → 要対応の行／UNREADABLE（テンプレートの読めない形）→ 要対応の行
  const collect = (n) => {
    if (ts.isCallExpression(n)) {
      const callee = strip(n.expression);
      let canon = null, name = null;
      if (ts.isIdentifier(callee) && callee.text === KEYPATH) { canon = "keypath"; name = "keypath"; }
      else if (ts.isIdentifier(callee) && callee.text === UNREADABLE) { canon = "unreadable"; name = UNREADABLE; }
      else {
        canon = funcOf(callee);
        name = ts.isIdentifier(callee) ? callee.text : ts.isPropertyAccessExpression(callee) ? callee.name.text :
          ts.isElementAccessExpression(callee) ? callee.argumentExpression.text : null;
      }
      if (canon) {
        const pos = n.getStart(sf);
        const arg = n.arguments[0];
        const row = (display) => calls.push({ pos, name, canon, pats: null, display, pass: false });
        if (canon === "unreadable") row(`<読めない形: ${arg.text}>`);
        else if (!arg) row(`<引数の無い呼び出し ${name}>`);
        else if (ts.isSpreadElement(arg)) row(`<展開の引数 ${n.getText(sf).replace(/\s+/g, "")}>`);
        else if (passthrough.has(pos)) calls.push({ pos, name, canon, pats: null, display: display(arg), pass: true });
        else if (wrapFail.has(pos)) row(wrapFail.get(pos));
        else calls.push({ pos, name, canon, pats: resolve(arg, new Set()), display: display(arg), pass: false });
      }
    }
    if (ts.isStringLiteral(n) || ts.isNoSubstitutionTemplateLiteral(n)) census.strings.push(n.text);
    if (ts.isTemplateExpression(n)) {
      const pats = resolve(n, new Set());
      if (pats) census.pats.push(...pats);
    }
    ts.forEachChild(n, collect);
  };
  collect(sf);

  // --- 数え合わせ（取り出しとは別の走査。記号で数える） --------------------------------------
  // 形の判定（funcOf・isObjExpr）は使わない。種の記号を型検査器の記号で追い、その参照を全て拾う:
  //   種: useI18n() の戻り値・`$i18n`（どのオブジェクトのメンバーでも、分割代入の名前でも）・束縛の無い翻訳関数の名前
  //     （テンプレートの $t など）・`$t` などの `$` 付きのメンバー・型が Translate の名前
  //   i18n のオブジェクトの記号のメンバー: 名前（識別子・文字列・数・計算の中のリテラル。書き方は問わない）が翻訳関数なら
  //     翻訳関数、`$i18n`・`global` なら i18n のオブジェクト、それ以外（locale・d・n など）はキーを取らない。名前が計算で
  //     示せないメンバーは、その位置で要対応
  //   分割代入: 翻訳関数の名前のプロパティは、どこからでも翻訳関数とみなす（保守側）。i18n のオブジェクトから取った
  //     名前を示せないプロパティは要対応、残余（...rest）は i18n のオブジェクト
  // 拾った参照のうち、済みにするのは、同じ位置の呼び出しが取り出し（calls）にあるものと、別名を作る参照で番人も同じ元の
  // 関数として追えているものだけ。値として渡す・返す・export する・計算されたメンバーなどは、どの形でも要対応の行。
  const DOLLAR_CALLS = new Set([...T_CALLS].filter((n) => n.startsWith("$")));
  const OBJ_MEMBERS = new Set(["$i18n", "global"]);
  const memberName = (e) => (ts.isPropertyAccessExpression(e) ? e.name.text : literalName(e.argumentExpression));
  const fT = new Map();  // 記号 → 元の翻訳関数の名前
  const oT = new Set();  // i18n のオブジェクトの記号
  const isUseI18n = (e) => ts.isCallExpression(e) && ts.isIdentifier(strip(e.expression)) && strip(e.expression).text === "useI18n";
  const kindOf = (e) => {  // {kind: "func", src} | {kind: "obj"} | {kind: "computed"} | null
    e = strip(e);
    if (ts.isIdentifier(e)) {
      const s = symbolOf(e);
      if (s && s.declarations && s.declarations.length) {
        if (fT.has(s)) return { kind: "func", src: fT.get(s) };
        return oT.has(s) ? { kind: "obj" } : null;
      }
      if (T_CALLS.has(e.text) || e.text === KEYPATH) return { kind: "func", src: e.text };
      return e.text === "$i18n" ? { kind: "obj" } : null;
    }
    if (isUseI18n(e)) return { kind: "obj" };
    if (ts.isPropertyAccessExpression(e) || ts.isElementAccessExpression(e)) {
      const name = memberName(e);
      if (name === "$i18n") return { kind: "obj" };
      if (DOLLAR_CALLS.has(name)) return { kind: "func", src: name };
      const o = kindOf(e.expression);
      if (!o || o.kind !== "obj") return null;
      if (name === COMPUTED) return { kind: "computed" };
      if (T_CALLS.has(name)) return { kind: "func", src: name };
      return OBJ_MEMBERS.has(name) ? { kind: "obj" } : null;
    }
    return null;
  };
  for (let changed = true, round = 0; changed && round < 8; round++) {
    changed = false;
    const taint = (id, k) => {
      const s = symbolOf(id);
      if (!s || !k) return;
      if (k.kind === "func" && fT.get(s) !== k.src) { fT.set(s, k.src); changed = true; }
      if (k.kind === "obj" && !oT.has(s)) { oT.add(s); changed = true; }
    };
    const bindPattern = (pat, fromObj) => {
      for (const el of pat.elements) {
        if (ts.isOmittedExpression(el)) continue;
        if (ts.isArrayBindingPattern(pat)) continue;  // 配列の分割代入は下の参照で要対応
        const name = el.dotDotDotToken ? null : staticName(el.propertyName ?? el.name);
        let k = null;
        if (el.dotDotDotToken) k = fromObj ? { kind: "obj" } : null;
        else if (T_CALLS.has(name)) k = { kind: "func", src: name };
        else if (name === "$i18n" || (fromObj && OBJ_MEMBERS.has(name))) k = { kind: "obj" };
        if (ts.isIdentifier(el.name)) taint(el.name, k);
        else if (k && k.kind === "obj") bindPattern(el.name, true);
      }
    };
    const walk = (n) => {
      if ((ts.isVariableDeclaration(n) || ts.isParameter(n)) && ts.isIdentifier(n.name)) {
        if (ts.isVariableDeclaration(n) && n.initializer) taint(n.name, kindOf(n.initializer));
        if (typedI18n(n)) taint(n.name, { kind: "func", src: "t" });
      }
      if ((ts.isVariableDeclaration(n) || ts.isParameter(n) || ts.isBindingElement(n)) && ts.isObjectBindingPattern(n.name)) {
        const k = n.initializer ? kindOf(n.initializer) : null;
        bindPattern(n.name, !!(k && k.kind === "obj"));
      }
      if (ts.isBinaryExpression(n) && n.operatorToken.kind === ts.SyntaxKind.EqualsToken && ts.isIdentifier(n.left)) {
        taint(n.left, kindOf(n.right));
      }
      ts.forEachChild(n, walk);
    };
    walk(sf);
  }
  const refRows = [];
  const exprName = (e) => {
    e = strip(e);
    if (ts.isCallExpression(e)) e = strip(e.expression);
    if (ts.isIdentifier(e)) return e.text;
    if (e.kind === ts.SyntaxKind.ThisKeyword) return "this";
    if (ts.isPropertyAccessExpression(e)) return e.name.text;
    if (ts.isElementAccessExpression(e)) return exprName(e.expression);
    return "式";
  };
  const refName = (e) => {
    e = strip(e);
    if (ts.isIdentifier(e)) return e.text;
    if (ts.isPropertyAccessExpression(e)) return `${exprName(e.expression)}.${e.name.text}`;
    if (ts.isElementAccessExpression(e)) {
      const name = memberName(e);
      return name === COMPUTED ? `${exprName(e.expression)}[${e.argumentExpression.getText(sf).replace(/\s+/g, "")}]`
        : `${exprName(e.expression)}.${name}`;
    }
    return exprName(e);
  };
  const outer = (ref) => {
    let c = ref;
    while (ts.isParenthesizedExpression(c.parent) || ts.isNonNullExpression(c.parent) || ts.isAsExpression(c.parent) ||
           ts.isSatisfiesExpression(c.parent) || ts.isTypeAssertionExpression(c.parent)) c = c.parent;
    return c;
  };
  const benign = (c) => {  // 型・有無を確かめるだけ（typeof・!・if や三項演算子の条件・&& の左辺）と、代入の左辺
    const p = c.parent;
    if (ts.isTypeOfExpression(p)) return true;
    if (ts.isPrefixUnaryExpression(p) && p.operator === ts.SyntaxKind.ExclamationToken) return true;
    if ((ts.isIfStatement(p) || ts.isWhileStatement(p) || ts.isConditionalExpression(p)) && (p.expression === c || p.condition === c)) return true;
    return ts.isBinaryExpression(p) && p.left === c && (p.operatorToken.kind === ts.SyntaxKind.AmpersandAmpersandToken ||
      p.operatorToken.kind === ts.SyntaxKind.EqualsToken);
  };
  const isMemberObject = (c) => (ts.isPropertyAccessExpression(c.parent) || ts.isElementAccessExpression(c.parent)) && c.parent.expression === c;
  const onFunc = (ref, name, src) => {
    const c = outer(ref);
    const p = c.parent;
    if (ts.isCallExpression(p) && p.expression === c) { refRows.push({ pos: p.getStart(sf), name: canonical(src), kind: "call" }); return; }
    if (benign(c)) return;
    const target = ts.isVariableDeclaration(p) && p.initializer === c && ts.isIdentifier(p.name) ? p.name
      : ts.isBinaryExpression(p) && p.right === c && p.operatorToken.kind === ts.SyntaxKind.EqualsToken && ts.isIdentifier(p.left) ? p.left : null;
    if (target) { refRows.push({ pos: target.getStart(sf), name: target.text, kind: "alias", canon: canonical(src), guard: funcOf(target) }); return; }
    refRows.push({ pos: ref.getStart(sf), name, kind: "value" });
  };
  const onObj = (ref, name) => {
    const c = outer(ref);
    if (isMemberObject(c)) return;  // メンバーは、そのメンバーの式で数える
    if (benign(c)) return;
    const p = c.parent;
    if (ts.isVariableDeclaration(p) && p.initializer === c && (ts.isIdentifier(p.name) || ts.isObjectBindingPattern(p.name))) return;  // 記号を追う
    if (ts.isBinaryExpression(p) && p.right === c && p.operatorToken.kind === ts.SyntaxKind.EqualsToken && ts.isIdentifier(p.left)) return;
    refRows.push({ pos: ref.getStart(sf), name, kind: "value" });
  };
  const isPropName = (id) => {
    const p = id.parent;
    return (ts.isPropertyAccessExpression(p) && p.name === id) || (ts.isQualifiedName(p) && p.right === id) ||
      ts.isTypeReferenceNode(p) || ts.isTypeQueryNode(p);
  };
  const refWalk = (n) => {
    if (ts.isBindingElement(n) && ts.isIdentifier(n.name) && fT.has(symbolOf(n.name))) {
      refRows.push({ pos: n.name.getStart(sf), name: n.name.text, kind: "alias", canon: canonical(fT.get(symbolOf(n.name))), guard: funcOf(n.name) });
    }
    if (ts.isBindingElement(n) && ts.isObjectBindingPattern(n.parent) && !n.dotDotDotToken &&
        staticName(n.propertyName ?? n.name) === COMPUTED) {
      const d = n.parent.parent;
      const k = d && d.initializer ? kindOf(d.initializer) : null;
      if (k && k.kind === "obj") refRows.push({ pos: n.getStart(sf), name: n.getText(sf).replace(/\s+/g, ""), kind: "computed" });
    }
    let k = null;
    if (ts.isPropertyAccessExpression(n) || ts.isElementAccessExpression(n) || isUseI18n(n)) k = kindOf(n);
    else if (ts.isIdentifier(n) && !isPropName(n) && !isDeclName(n)) k = kindOf(n);
    if (k && k.kind === "func") onFunc(n, ts.isIdentifier(n) && n.text === KEYPATH ? "keypath" : refName(n), k.src === KEYPATH ? "keypath" : k.src);
    else if (k && k.kind === "obj") onObj(n, refName(n));
    else if (k && k.kind === "computed") refRows.push({ pos: n.getStart(sf), name: refName(n), kind: "computed" });
    ts.forEachChild(n, refWalk);
  };
  refWalk(sf);
  // 試験だけが使う: 番人の索引に穴を開ける（数え合わせが赤になることを確かめる）
  if (fault === "drop-last-call" && calls.length) calls.pop();
  if (fault === "no-calls") calls.length = 0;
  return { calls, refs: refRows, census };
}

// 台帳の表示（`+` で連結した断片ごとに、文字列は中身、それ以外は ${式}）。文字列は生の綴り（エスケープはそのまま）。
function display(arg) {
  const sf = arg.getSourceFile();
  const out = [];
  const walk = (n) => {
    const s = n;
    if (ts.isBinaryExpression(s) && s.operatorToken.kind === ts.SyntaxKind.PlusToken) { walk(s.left); walk(s.right); return; }
    if (ts.isStringLiteral(s) || ts.isNoSubstitutionTemplateLiteral(s) || ts.isTemplateExpression(s)) {
      const raw = s.getText(sf);
      out.push(raw.slice(1, -1).replace(/\r/g, "\\r").replace(/\n/g, "\\n").replace(/\t/g, "\\t"));
      return;
    }
    out.push("${" + s.getText(sf).replace(/\s+/g, "") + "}");
  };
  walk(arg);
  return out.join("");
}

function isWriteTarget(n) {
  let c = n;
  for (;;) {
    const p = c.parent;
    if (!p) return false;
    if ((ts.isPrefixUnaryExpression(p) || ts.isPostfixUnaryExpression(p)) &&
        (p.operator === ts.SyntaxKind.PlusPlusToken || p.operator === ts.SyntaxKind.MinusMinusToken)) return true;
    if (ts.isBinaryExpression(p) && p.left === c &&
        p.operatorToken.kind >= ts.SyntaxKind.FirstAssignment && p.operatorToken.kind <= ts.SyntaxKind.LastAssignment) return true;
    if ((ts.isForOfStatement(p) || ts.isForInStatement(p)) && p.initializer === c) return true;
    // 分割代入の左辺の中を上へ辿る
    if (ts.isParenthesizedExpression(p) || ts.isArrayLiteralExpression(p) || ts.isObjectLiteralExpression(p) ||
        ts.isSpreadElement(p) || ts.isSpreadAssignment(p) || ts.isNonNullExpression(p) || ts.isAsExpression(p) ||
        (ts.isPropertyAssignment(p) && p.initializer === c) || (ts.isShorthandPropertyAssignment(p) && p.name === c) ||
        (ts.isBinaryExpression(p) && p.operatorToken.kind === ts.SyntaxKind.EqualsToken && p.left === c)) {
      c = p;
      continue;
    }
    return false;
  }
}

// ---------------------------------------------------------------------------------------------

const result = { files: {}, usedRules: [] };
try {
  for (const [name, entry] of sources) {
    const sf = program.getSourceFile(name);
    const r = analyzeFile(sf, entry.rel);
    r.census.strings.push(...entry.statics);
    result.files[entry.rel] = r;
  }
} catch (e) {
  process.stderr.write(String(e.message ?? e) + "\n");
  process.exit(2);
}
result.usedRules = [...usedRules].sort();
process.stdout.write(JSON.stringify(result));
