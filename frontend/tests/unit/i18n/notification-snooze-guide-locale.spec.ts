// @vitest-environment node
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { describe, expect, it } from 'vitest'

/** CMP-261231-2120: 通知一覧の使い方が、実際のスヌーズの選択肢・解除の場所と同じ言葉で書かれていること。 */
const read = (locale: string, file: string) =>
  JSON.parse(readFileSync(join(process.cwd(), 'app/locales', locale, file), 'utf8'))

describe('通知一覧の使い方（スヌーズ）', () => {
  it.each(['ja', 'en', 'zh', 'ko', 'es', 'de'])('%s: 選択肢・タブ・解除ボタンの名前が実物と一致する', (locale) => {
    const inbox = read(locale, 'inbox.json').inbox
    const steps = read(locale, 'common.json').notification.guide.snooze.steps

    for (const label of Object.values<string>(inbox.snoozePreset)) expect(steps.step2).toContain(label)
    expect(steps.step4).toContain(inbox.title)
    expect(steps.step4).toContain(inbox.tab.snoozed)
    expect(steps.step4).toContain(inbox.action.unsnooze)
  })
})
