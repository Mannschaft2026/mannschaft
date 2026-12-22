// @vitest-environment node
/**
 * 試練: 確認通知の受信側（CMP-261002-1602 PR2）の純関数。
 *
 * - AC1-1/1-2/2-4: 要対応・確認画面の行き先は `/confirmations/{id}` の1か所で組み立てる
 * - AC1-5: 不正な ID（数値でない・0 以下・安全な整数の範囲外）は API を呼ばずに 404 と同じ表示にするため、ここで弾く
 * - AC1-6: 確認ボタンは「ACTIVE かつ未確認」のときだけ出す
 * - AC1-7: actionUrl はアプリ内パスならアプリ内遷移、http(s) なら外部リンク、それ以外（javascript: など）は出さない
 * - 区分のアイコンは既存の3種類と同じ表で持つ（AC2-8 の後退防止を含む）
 */
import { describe, expect, it } from 'vitest'
import {
  ACTION_REQUIRED_KIND_ICON,
  canConfirmNotification,
  confirmationDetailPath,
  parseConfirmationId,
  resolveConfirmableActionLink,
} from './confirmableReceiver'

describe('confirmationDetailPath', () => {
  it('AC2-4: 数値と文字列のどちらの ID でも /confirmations/{id} を返す', () => {
    expect(confirmationDetailPath(42)).toBe('/confirmations/42')
    expect(confirmationDetailPath('42')).toBe('/confirmations/42')
  })
})

describe('parseConfirmationId', () => {
  it('AC1-4: 正の整数の文字列は数値にする', () => {
    expect(parseConfirmationId('42')).toBe(42)
  })

  it.each(['', 'abc', '0', '-1', '1.5', '1e3', '9007199254740993', ' 42', undefined, null, ['1']])(
    'AC1-5: 不正な ID %s は null（API を呼ばない）',
    (raw) => {
      expect(parseConfirmationId(raw)).toBeNull()
    },
  )
})

describe('canConfirmNotification', () => {
  it('AC1-3: ACTIVE で未確認なら確認できる', () => {
    expect(canConfirmNotification({ status: 'ACTIVE', isConfirmed: false })).toBe(true)
  })

  it('確認済みなら確認ボタンを出さない', () => {
    expect(canConfirmNotification({ status: 'ACTIVE', isConfirmed: true })).toBe(false)
  })

  it.each(['CANCELLED', 'EXPIRED', 'COMPLETED'] as const)('AC1-6: %s は確認ボタンを出さない', (status) => {
    expect(canConfirmNotification({ status, isConfirmed: false })).toBe(false)
  })
})

describe('resolveConfirmableActionLink', () => {
  it('AC1-7: アプリ内パスはアプリ内遷移にする', () => {
    expect(resolveConfirmableActionLink('/teams/a/circulation?x=1')).toEqual({
      kind: 'internal',
      to: '/teams/a/circulation?x=1',
    })
  })

  it('AC1-7: http(s) の URL は外部リンクにする', () => {
    expect(resolveConfirmableActionLink('https://example.com/a')).toEqual({
      kind: 'external',
      href: 'https://example.com/a',
    })
  })

  it.each([null, undefined, '', '   ', '//evil.example.com/x', '/\\evil.example.com', 'javascript:alert(1)', 'data:text/html,x', 'relative/path'])(
    '安全でない・空の actionUrl %s はリンクを出さない',
    (url) => {
      expect(resolveConfirmableActionLink(url)).toBeNull()
    },
  )
})

describe('ACTION_REQUIRED_KIND_ICON', () => {
  it('AC2-8: 既存3種類のアイコンは変えず、CONFIRMABLE を足す', () => {
    expect(ACTION_REQUIRED_KIND_ICON.CIRCULATION).toBe('pi pi-clipboard')
    expect(ACTION_REQUIRED_KIND_ICON.SURVEY).toBe('pi pi-file-edit')
    expect(ACTION_REQUIRED_KIND_ICON.ATTENDANCE).toBe('pi pi-check-square')
    expect(ACTION_REQUIRED_KIND_ICON.CONFIRMABLE).toBe('pi pi-verified')
  })
})
