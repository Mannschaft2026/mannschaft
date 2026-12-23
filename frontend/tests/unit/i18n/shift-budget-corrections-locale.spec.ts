import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { describe, expect, it } from 'vitest'

/** CMP-260909-2152 UI-17: 訂正画面の 6言語キー。ja 以外に日本語（かな）を置かない。 */

const LOCALES = ['ja', 'en', 'zh', 'ko', 'es', 'de'] as const

const REQUIRED_KEYS = [
  ...[
    'title', 'open', 'periodLabel', 'notClosed', 'invalidTarget', 'viewOnly',
    'originalSection', 'afterSection', 'totalSection', 'originalAmount', 'lineCount', 'closedAt', 'closeActor',
    'addedCount', 'addedAmount', 'addedIsBreakdown', 'correctionDeltaTotal', 'postedTotal',
    'linesTitle', 'linesEmpty', 'addedBadge', 'cancelledBadge', 'periodUnknown', 'modify', 'cancelLine', 'reverse',
    'historyTitle', 'historyEmpty', 'kind.ADD', 'kind.MODIFY', 'kind.CANCEL', 'kind.REVERSAL',
    'hours', 'rate', 'reason', 'content', 'visibilityNote', 'submitError', 'unknownResult',
    'close', 'amountChange',
    ...['dialogTitle', 'submitLabel', 'effect', 'done'].flatMap(g => ['MODIFY', 'CANCEL', 'REVERSE'].map(m => `${g}.${m}`)),
    'conflictRetry', 'unstable', 'reloadFailed', 'reload',
    'closeActorKind.MANUAL', 'closeActorKind.BATCH', 'closeActorKind.UNKNOWN', 'actor', 'delta', 'amount',
    'registeredButSuperseded', 'targetGone', 'latestChanged', 'latestValues', 'confirmLatest',
    'lineStatus.CONFIRMED', 'lineStatus.CANCELLED', 'lineStatus.ABSENT', 'errors.AMOUNT_TOO_LARGE',
    'errors.HOURS_INVALID', 'errors.RATE_INVALID', 'errors.REASON_REQUIRED', 'errors.REASON_TOO_LONG', 'errors.UNCHANGED',
  ].map(k => `shiftBudget.corrections.${k}`),
  'shiftBudget.uncounted.descriptionViewOnly',
  'shiftBudget.allocation.correctionMark',
  'shiftBudget.confirmedConsumption.closedAmount',
  'shiftBudget.confirmedConsumption.correctionTotal',
  'shiftBudget.confirmedConsumption.correctedAmount',
  'shiftBudget.consumption.addedBreakdown',
]

function flatten(value: unknown, prefix = ''): Record<string, string> {
  if (typeof value === 'string') return { [prefix]: value }
  if (!value || typeof value !== 'object') return {}
  return Object.entries(value).reduce<Record<string, string>>(
    (acc, [k, v]) => ({ ...acc, ...flatten(v, prefix ? `${prefix}.${k}` : k) }), {})
}

const load = (locale: string) => flatten(JSON.parse(
  readFileSync(resolve(process.cwd(), 'app', 'locales', locale, 'shiftBudget.json'), 'utf8')))

describe.each(LOCALES)('訂正画面の言語キー (%s)', (locale) => {
  const flat = load(locale)

  it('UI-17: 必要なキーがすべてあり空でない', () => {
    expect(REQUIRED_KEYS.filter(k => !flat[k]?.trim())).toEqual([])
  })

  it('UI-17: 補間変数がある（correctionMark={amount}、addedBreakdown={count}/{amount}）', () => {
    expect(flat['shiftBudget.allocation.correctionMark']).toContain('{amount}')
    expect(flat['shiftBudget.consumption.addedBreakdown']).toContain('{count}')
    expect(flat['shiftBudget.consumption.addedBreakdown']).toContain('{amount}')
  })

  it('UI-17: ja の訂正画面のキーがすべてそろう', () => {
    const jaKeys = Object.keys(load('ja')).filter(k => k.startsWith('shiftBudget.corrections.'))
    expect(jaKeys.filter(k => !flat[k]?.trim())).toEqual([])
  })

  it('UI-17: 金額の見通しの補間変数がある', () => {
    expect(flat['shiftBudget.corrections.amountChange']).toContain('{current}')
    expect(flat['shiftBudget.corrections.amountChange']).toContain('{next}')
  })

  if (locale !== 'ja') {
    it('UI-17: 日本語（かな）が残っていない', () => {
      const offenders = REQUIRED_KEYS.filter(k => /[\u3040-\u30ff]/.test(flat[k] ?? ''))
      expect(REQUIRED_KEYS.every(k => k in flat)).toBe(true)
      expect(offenders).toEqual([])
    })
  }
})
