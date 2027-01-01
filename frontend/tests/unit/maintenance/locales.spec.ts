import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

/** CMP-261224-2207 AC-33: 第3陣で足す文言が6言語すべてにある。 */
const LANGS = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const
const KEYS: Record<string, string[]> = {
  'common.json': [
    'error.ADMIN_010',
    'error.ADMIN_011',
    'maintenance_mode.screen.title',
    'maintenance_mode.screen.description',
    'maintenance_mode.screen.ends_at',
    'maintenance_mode.banner.read_only',
    'maintenance_mode.banner.upcoming',
    'maintenance_mode.banner.period',
    'maintenance_mode.banner.stopped',
    'maintenance_mode.screen.admin_link',
    'maintenance_mode.screen.operator_login',
    'maintenance_mode.mode.read_only',
    'maintenance_mode.mode.maintenance',
    'maintenance_mode.toast.read_only',
  ],
  'admin_platform.json': [
    'admin_platform.maintenance.current_mode',
    'admin_platform.maintenance.mode_normal',
    'admin_platform.maintenance.switch_normal',
    'admin_platform.maintenance.switch_read_only',
    'admin_platform.maintenance.switch_maintenance',
    'admin_platform.maintenance.switch_confirm_normal',
    'admin_platform.maintenance.switched',
    'admin_platform.maintenance.switch_failed',
    'admin_platform.maintenance.mode_load_failed',
    'admin_platform.maintenance.switch_confirm_read_only',
    'admin_platform.maintenance.switch_confirm_maintenance',
    'admin_platform.maintenance.start_confirm',
    'admin_platform.maintenance.error_overlap',
    'admin_platform.maintenance.error_start_conflict',
  ],
}

const read = (lang: string, file: string) =>
  JSON.parse(readFileSync(resolve(__dirname, `../../../app/locales/${lang}/${file}`), 'utf-8')) as unknown
const pick = (json: unknown, key: string) =>
  key.split('.').reduce<unknown>((node, part) => (node as Record<string, unknown> | undefined)?.[part], json)

describe('AC-33 6言語の文言', () => {
  it.each(LANGS)('%s', (lang) => {
    const missing = Object.entries(KEYS).flatMap(([file, keys]) => {
      const json = read(lang, file)
      return keys.filter((key) => {
        const value = pick(json, key)
        return typeof value !== 'string' || value.trim() === ''
      })
    })
    expect(missing).toEqual([])
  })
})
