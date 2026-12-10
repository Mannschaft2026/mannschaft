import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'

/**
 * CMP-261004-1941: 組織・チームヘッダのモバイル境界は規約（FRONTEND_CODING_CONVENTION.md）の md(768px)。
 * ⋯メニュー（モバイル）とインライン操作（デスクトップ）の切替が sm(640px) に戻らないよう番人を置く。
 * 640〜767px で操作群が二重表示・欠落しないことは、両者が同一境界 md であることで担保する。
 */
const files = [
  'app/components/team/TeamPageHeader.vue',
  'app/components/organization/OrgPageHeader.vue',
]

describe.each(files)('%s のモバイル境界', (file) => {
  const src = readFileSync(resolve(process.cwd(), file), 'utf-8')

  it('⋯メニューは md 以上で隠れ、sm 境界を使わない', () => {
    expect(src).toContain('class="md:hidden"')
    expect(src).not.toMatch(/class="sm:hidden"/)
  })

  it('モバイルで隠す操作は md:inline-flex で出し、sm:inline-flex を使わない', () => {
    expect(src).toMatch(/hidden md:inline-flex/)
    expect(src).not.toMatch(/hidden sm:inline-flex/)
  })
})
