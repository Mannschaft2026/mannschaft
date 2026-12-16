// @vitest-environment node
// fs 走査のみで Nuxt ランタイムを必要としないため、素の node 環境で実行する。
import { describe, it, expect } from 'vitest'
import { readFileSync, readdirSync, existsSync } from 'node:fs'
import { join, sep } from 'node:path'

/**
 * default（group 無し）ConfirmDialog の単一マウント・ガード（CMP-261016-2102）。
 *
 * PrimeVue の ConfirmDialog は group 無しでマウントされたもの全てが、group 無しの
 * `useConfirm().require()` を受信して描画する。app.vue が default の <ConfirmDialog /> を
 * 常設しているため、ページやコンポーネントが group 無しの <ConfirmDialog /> を重ねて置くと
 * 確認ダイアログが2枚（alertdialog 2個・確認ボタン2個）表示される。
 *
 * 規則: group 無しの <ConfirmDialog> は app.vue にちょうど1つだけ置く。
 * 個別に置く必要がある場合は固有の group を付け、`confirm.require({ group })` で呼ぶ。
 */

function resolveFrontendDir(): string {
  let dir = process.cwd()
  for (let i = 0; i < 6; i++) {
    if (existsSync(join(dir, 'app', 'app.vue'))) return dir
    const parent = join(dir, '..')
    if (parent === dir) break
    dir = parent
  }
  return process.cwd()
}

const frontendDir = resolveFrontendDir()
const appDir = join(frontendDir, 'app')

function collectVueFiles(baseDir: string): string[] {
  if (!existsSync(baseDir)) return []
  return readdirSync(baseDir, { recursive: true, withFileTypes: true })
    .filter((d) => d.isFile() && d.name.endsWith('.vue'))
    .map((d) => join(d.parentPath ?? (d as unknown as { path: string }).path, d.name))
}

function toRelPosix(absPath: string): string {
  return absPath.slice(frontendDir.length).split(sep).join('/').replace(/^\/+/, '')
}

/** <template> 部分だけを取り出し、HTML コメントを除いたものを返す（script 内のコメント言及を誤検出しない）。 */
function templatePart(src: string): string {
  const start = src.indexOf('<template')
  const end = src.lastIndexOf('</template>')
  if (start < 0 || end < 0) return ''
  return src.slice(start, end).replace(/<!--[\s\S]*?-->/g, '')
}

/** template 内の <ConfirmDialog ...> 開始タグのうち、group 属性を持たないものの数。 */
function countDefaultConfirmDialogs(src: string): number {
  const tpl = templatePart(src)
  const tags = tpl.match(/<ConfirmDialog(?![\w-])[^>]*>/g) ?? []
  return tags.filter((tag) => !/[\s:]group\s*=/.test(tag)).length
}

describe('default ConfirmDialog の単一マウント・ガード', () => {
  it('判定関数: group 無しを数え、group 付きと script 内コメントは数えない', () => {
    const src = [
      '<script setup lang="ts">',
      '// 新規 <ConfirmDialog> マウント禁止',
      '</script>',
      '<template>',
      '  <!-- <ConfirmDialog /> -->',
      '  <ConfirmDialog />',
      '  <ConfirmDialog group="a" />',
      '  <ConfirmDialog :group="g" :pt="{ root: { class: \'x\' } }" />',
      '  <ConfirmDialog',
      '    :pt="{ pcCloseButton: { root: { class: \'min-h-11\' } } }"',
      '  />',
      '</template>',
    ].join('\n')
    expect(countDefaultConfirmDialogs(src)).toBe(2)
  })

  it('app.vue は default の <ConfirmDialog /> をちょうど1つ持つ', () => {
    const src = readFileSync(join(appDir, 'app.vue'), 'utf-8')
    expect(countDefaultConfirmDialogs(src)).toBe(1)
  })

  it('app.vue 以外の pages / components / layouts は group 無しの <ConfirmDialog> を置かない', () => {
    const targets = [
      ...collectVueFiles(join(appDir, 'pages')),
      ...collectVueFiles(join(appDir, 'components')),
      ...collectVueFiles(join(appDir, 'layouts')),
    ]
    const offenders = targets
      .filter((abs) => countDefaultConfirmDialogs(readFileSync(abs, 'utf-8')) > 0)
      .map(toRelPosix)

    const message =
      `group 無しの <ConfirmDialog> を置いているファイルが ${offenders.length} 件あります。\n` +
      `app.vue の default ConfirmDialog と重なり確認ダイアログが二重表示されます。撤去するか、固有の group を付けてください。\n` +
      offenders.map((f) => `  - ${f}`).join('\n')
    expect(offenders, message).toEqual([])
  }, 30000)
})
