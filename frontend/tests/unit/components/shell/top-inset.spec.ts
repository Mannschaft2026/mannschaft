// F10.9 アリシゼーション ALIC-2: 閲覧中のバナー（画面最上部に固定）が上部ヘッダーとぴったり重なり、
// ロゴ・検索・通知・ログアウトがほぼ見えなかった。バナーが入れる --app-top-inset（既定 0）の分だけ、
// シェル全体を下げ、sticky のヘッダー・サイドバー・モバイル Drawer もその分だけ下に置く（構造の検査）。
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'
import appShell from '~/components/shell/AppShell.vue?raw'
import appHeader from '~/components/shell/AppHeader.vue?raw'
import globalSidebar from '~/components/shell/GlobalSidebar.vue?raw'
import banner from '~/components/admin/SupportAccessBanner.vue?raw'

// CSS の ?raw はテスト環境で空になるため、main.css は直接読む
const mainCss = readFileSync(resolve(__dirname, '../../../../app/assets/css/main.css'), 'utf-8')

describe('ALIC-2 画面最上部の帯（--app-top-inset）の分だけシェルを下げる', () => {
  it('ALIC-2 既定値 0 を :root に持つ（帯が無い画面の見た目は変えない）', () => {
    expect(mainCss).toMatch(/--app-top-inset:\s*0px;/)
  })

  it('ALIC-2 AppShell は全体を帯の高さだけ下げる', () => {
    const root = appShell.slice(appShell.indexOf('<template>'))
    expect(root).toMatch(/<div class="[^"]*\bpt-\[var\(--app-top-inset\)\]/)
  })

  it('ALIC-2 ヘッダーは帯の下に sticky する（top-0 で帯の下に潜らない）', () => {
    const header = appHeader.match(/<header class="([^"]+)"/)
    expect(header).not.toBeNull()
    expect(header![1]).toContain('sticky')
    expect(header![1]).toContain('top-[var(--app-top-inset)]')
    expect(header![1]).not.toMatch(/\btop-0\b/)
  })

  it('ALIC-2 デスクトップのサイドバーとモバイル Drawer は帯＋ヘッダーの下から始まる', () => {
    expect(globalSidebar).toContain('sticky top-[calc(var(--app-top-inset)+var(--app-header-h))]')
    expect(appShell).toContain("top: 'calc(var(--app-top-inset) + var(--app-header-h))'")
  })

  it('ALIC-2 バナーは自分の高さを --app-top-inset に入れる', () => {
    expect(banner).toContain("'--app-top-inset'")
    expect(banner).toContain('ref="bannerEl"')
  })
})
