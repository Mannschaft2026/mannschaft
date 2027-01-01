/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 同じ取得の並行する GET は、確定した喪失（403・404・操作不可）を、ほかの一時的な
 * 失敗より必ず優先する。完了の順によらない。
 */
import { describe, expect, it } from 'vitest'
import { AccessLostError, joinFetches } from '~/utils/joinFetches'

const failure = (status: number) => Object.assign(new Error(String(status)), { statusCode: status })
type Result = 'editable' | 'readonly' | 403 | 404 | 500 | 0
type Expected = 'values' | 'lost' | 403 | 404 | 500 | 0

/** [一覧, 操作可否, 結果] */
const TABLE: [Result, Result, Expected][] = [
  ['editable', 'editable', 'values'],
  ['editable', 'readonly', 'values'],
  ['editable', 403, 403],
  [403, 'editable', 403],
  [404, 'editable', 404],
  [500, 'editable', 500],
  [0, 'editable', 0],
  [500, 'readonly', 'lost'],
  [0, 'readonly', 'lost'],
  [500, 403, 403],
  [403, 500, 403],
  [500, 404, 404],
  [404, 500, 404],
  [403, 'readonly', 403],
  [500, 0, 500],
]

describe('joinFetches', () => {
  it.each(TABLE.flatMap(row => [[...row, '一覧が先'] as const, [...row, '操作可否が先'] as const]))(
    '一覧 %s × 操作可否 %s → %s（%s）', async (list, grant, expected, order) => {
      const gates = [list, grant].map((result) => {
        let settle!: () => void
        const promise = new Promise<string>((resolve, reject) => {
          settle = () => typeof result === 'number' ? reject(failure(result)) : resolve(result)
        })
        return { promise, settle }
      })
      const joined = joinFetches([gates[0]!.promise, gates[1]!.promise], value => value === 'readonly')
      const outcome = joined.then(
        () => 'values' as const,
        (error: unknown) => error instanceof AccessLostError ? 'lost' as const : (error as { statusCode: number }).statusCode,
      )
      for (const index of order === '一覧が先' ? [0, 1] : [1, 0]) {
        gates[index]!.settle()
        await Promise.resolve()
      }
      expect(await outcome).toBe(expected)
    })

  it('喪失は、残りの GET を待たずに知らせる', async () => {
    let lost = 0
    const pending = new Promise<string>(() => {})
    void joinFetches([pending, Promise.resolve('readonly')], value => value === 'readonly', () => lost++)
    void joinFetches([pending, Promise.reject(failure(403))], () => false, () => lost++)
    void joinFetches([pending, Promise.reject(failure(500))], () => false, () => lost++)
    await new Promise(resolve => setTimeout(resolve, 0))
    expect(lost).toBe(2)
  })
})
