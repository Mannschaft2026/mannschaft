import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

/** CMP-261226-0551（L1）: チームの /forms の入口は、組織と同じ名前・同じモジュールで出す。 */
const read = (path: string) => readFileSync(resolve(process.cwd(), path), 'utf8')
const lineOf = (file: string) => read(`app/components/${file}`).split('\n').find(line => line.includes("path: 'forms',"))!

describe('サイドバーの「フォーム」の入口', () => {
  it('チームも組織も form モジュールに紐付く', () => {
    expect(lineOf('OrganizationSidebar.vue')).toContain("moduleSlug: 'form'")
    expect(lineOf('TeamSidebar.vue')).toContain("moduleSlug: 'form'")
  })

  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'])('%s のチームの名前は組織の「フォーム」と同じ', (locale) => {
    const team = JSON.parse(read(`app/locales/${locale}/team_sidebar.json`)) as { teamSidebar: { item: { forms: string } } }
    const all = read(`app/locales/${locale}/org_sidebar.json`)
    const org = (JSON.parse(all) as { orgSidebar?: { forms?: string } }).orgSidebar?.forms
    expect(org, 'orgSidebar.forms').toBeTruthy()
    expect(team.teamSidebar.item.forms).toBe(org)
  })
})
