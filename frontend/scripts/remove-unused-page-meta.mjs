// Nuxt が生成する未参照のメタ import だけを除去する。形式が変わった場合はそのまま残す。
export function removeUnusedPageMetaImports(source) {
  const pattern = /^import\s+\{\s*default\s+as\s+([\w$]+)\s*\}\s+from\s+["'][^"'\n]*\?macro=true["'];?\r?\n/gm
  const body = source.replace(pattern, '')
  const used = new Set(body.match(/[A-Za-z_$][\w$]*/g) || [])
  return source.replace(pattern, (line, name) => used.has(name) ? line : '')
}
