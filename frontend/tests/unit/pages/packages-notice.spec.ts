import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

const page = readFileSync(resolve(process.cwd(), 'app/pages/admin/packages.vue'), 'utf8')
const languages = ['ja', 'en', 'zh', 'ko', 'es', 'de']

describe('旧パッケージ管理の案内', () => {
  it('認証と運営権限を維持し、現行管理画面へ案内する', () => {
    expect(page).toContain("middleware: ['auth', 'system-admin']")
    expect(page).toContain('to="/system-admin/billing"')
    expect(page).toContain('to="/system-admin/price-revisions"')
    expect(page).not.toMatch(/usePackageApi|useSystemAdminApi|onMounted|<Button|<Dialog|<DataTable/)
  })

  it.each(languages)('%s の案内文が揃う', (language) => {
    const messages = JSON.parse(readFileSync(resolve(process.cwd(), `app/locales/${language}/billing.json`), 'utf8'))
    for (const key of ['title', 'notice', 'billingLink', 'priceRevisionsLink']) {
      expect(messages.billing.packageNotice?.[key]).toBeTruthy()
      expect(page).toContain(`billing.packageNotice.${key}`)
    }
  })
})
