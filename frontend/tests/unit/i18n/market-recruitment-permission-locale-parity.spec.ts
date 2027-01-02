// @vitest-environment node
import { describe, it, expect } from 'vitest'
import { readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { dirname, resolve } from 'node:path'

/**
 * CMP-261217-1436 募集の管理ができない利用者向けの文言（market.json）の 6 言語パリティ。
 *
 * 判定は「管理者、または募集の管理権限を持つ副管理者」（canManageRecruitments）なので、
 * 文言は必要な権限（募集の管理権限）を伝え、「管理者権限が必要」という旧ロール判定の言い方をしない。
 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
type Lang = (typeof LANGS)[number]

const REQUIRED_PERMISSION: Record<Lang, RegExp> = {
  ja: /募集の管理権限/,
  en: /permission to manage recruitments/i,
  zh: /招募管理权限/,
  ko: /모집 관리 권한/,
  es: /permiso para gestionar convocatorias/i,
  de: /Berechtigung zum Verwalten von Ausschreibungen/,
}

const ROLE_BASED_WORDING: Record<Lang, RegExp> = {
  ja: /管理者権限|管理者になる/,
  en: /administrator permission|become an admin/i,
  zh: /管理员权限|成为团队\/组织管理员/,
  ko: /관리자 권한|관리자가 되/,
  es: /permisos de administrador|conviértete en administrador/i,
  de: /Administratorrechte|werde Administrator/i,
}

const localesDir = resolve(dirname(fileURLToPath(import.meta.url)), '../../../app/locales')

interface MarketLocale {
  market: {
    management: { permissionRequired: string }
    empty: { cta: { noPermission: string } }
  }
}

describe('CMP-261217-1436 募集の管理権限の案内文言', () => {
  for (const lang of LANGS) {
    const { market } = JSON.parse(readFileSync(resolve(localesDir, lang, 'market.json'), 'utf-8')) as MarketLocale
    it.each([
      ['market.management.permissionRequired', market.management.permissionRequired],
      ['market.empty.cta.noPermission', market.empty.cta.noPermission],
    ])(`${lang}: %s は募集の管理権限を案内し、ロールでの言い方をしない`, (_key, message) => {
      expect(message).toMatch(REQUIRED_PERMISSION[lang])
      expect(message).not.toMatch(ROLE_BASED_WORDING[lang])
    })
  }
})
