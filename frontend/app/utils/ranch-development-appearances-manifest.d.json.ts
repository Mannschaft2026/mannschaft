// 型検査用の宣言（allowArbitraryExtensions により同名 JSON の推論型の代わりに使われる）。
// 数万行の JSON をそのまま推論させると型検査のメモリを数百MB消費するが、利用側
// （ranch-development-clips.ts）は entries を RanchDevelopmentClipEntry[] として読み替えるだけで
// 推論型を使わない。内容の正しさは scripts/verify-ranch-development-*.mjs が検証する。
declare const manifest: { readonly entries: readonly unknown[] }
export default manifest
