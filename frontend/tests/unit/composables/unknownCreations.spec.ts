/**
 * 陣 A4-7 T8a（CMP-261217-2355）: 結果が分からない作成・複製の記録は、一覧の 1 グループ（ID）で 1 件だけ解消する。
 * 対応付けは古い順で、同じ ID を 2 回使わない。送る前から一覧にあったグループは数えない。
 */
import { beforeEach, describe, expect, it } from 'vitest'
import {
  claimCreatedGroup,
  clearUnknownCreations,
  confirmUnknownCreations,
  recordUnknownCreation,
  unknownCreationSession,
  unknownCreationsOf,
  type UnknownCreation,
} from '~/composables/unknownCreations'

type Kind = UnknownCreation['kind']
const KINDS: readonly Kind[] = ['groupCreate', 'groupDuplicate']
const LISTS = ['team#1:groups']
/** i 番目の内容。`same` ならすべて同じ。 */
const permissionsOf = (index: number, same: boolean) => [`P${same ? 0 : index}`]
const group = (id: number, permissions: string[]) => ({ id, name: 'g', targetRole: 'MEMBER', permissions })
const record = (kind: Kind, permissions: string[], knownIds: number[] = []) => recordUnknownCreation({
  kind, scope: 'team:1', lists: LISTS, tick: 1, name: 'g', targetRole: 'MEMBER', permissions, knownIds: new Set(knownIds),
}, unknownCreationSession())!
const remaining = (kind: Kind) => unknownCreationsOf('team:1', kind).map(item => item.id)

beforeEach(() => clearUnknownCreations())

const TABLE = KINDS.flatMap(kind => [1, 2, 3].flatMap(records => [0, 1, 2, 3].flatMap(groups =>
  [true, false].map(same => ({ kind, records, groups, same })))))

describe('記録の数 × 一致するグループの数 × 内容', () => {
  it.each(TABLE)('$kind: 記録 $records 件・グループ $groups 件・同じ内容=$same', ({ kind, records, groups, same }) => {
    const made = Array.from({ length: records }, (_, i) => record(kind, permissionsOf(i, same)))
    // i 番目のグループは i 番目の記録の内容。記録より多い分は 1 件目と同じ内容。
    const listed = Array.from({ length: groups }, (_, i) => group(10 + i, permissionsOf(i < records ? i : 0, same)))
    const expected = made.slice(Math.min(records, groups)).map(item => item.id)
    confirmUnknownCreations(LISTS, 2, listed)
    expect(remaining(kind)).toEqual(expected)
    // 同じ一覧を取り直しても、使った ID では解消しない。
    confirmUnknownCreations(LISTS, 3, listed)
    expect(remaining(kind)).toEqual(expected)
  })
})

describe.each(KINDS)('%s: 数えないグループ', (kind) => {
  it('送る前から一覧にあったグループは数えない', () => {
    const made = [record(kind, ['P'], [10]), record(kind, ['P'], [10])]
    confirmUnknownCreations(LISTS, 2, [group(10, ['P'])])
    expect(remaining(kind)).toEqual(made.map(item => item.id))
  })

  it('確定した作成でできたグループは、記録に対応付けない', () => {
    const made = record(kind, ['P'])
    claimCreatedGroup(10)
    confirmUnknownCreations(LISTS, 2, [group(10, ['P'])])
    expect(remaining(kind)).toEqual([made.id])
  })
})

/**
 * 権限の集合が完全に一致すると確かめられた行でだけ解消する。範囲外の名前が隠れた行（`restrictedByExtendedScope`）は
 * 候補にしない（一致とも別物とも言わず、記録を残す）。
 */
describe.each(KINDS)('%s: 範囲外の名前が隠れた行', (kind) => {
  const hidden = (id: number, permissions: string[]) => ({ ...group(id, permissions), restrictedByExtendedScope: true })
  /** [場合, 記録の権限, 一覧, 残るか] */
  it.each([
    ['隠れた行の見えている分が記録と同じ', ['A'], [hidden(10, ['A'])], true],
    ['記録が範囲外を含み、隠れた行は範囲内だけ見える', ['A', 'MANAGE_FILES'], [hidden(10, ['A'])], true],
    ['隠れた行と、隠れていない一致行（隠れた行が先）', ['A'], [hidden(10, ['A']), group(11, ['A'])], false],
    ['範囲外まで見えている閉鎖中の行（旧い応答の形）は確かめられる', ['A', 'MANAGE_FILES'], [{ ...hidden(10, ['A', 'MANAGE_FILES']) }], false],
    ['隠れていない行で、範囲外まで一致', ['A', 'MANAGE_FILES'], [group(10, ['A', 'MANAGE_FILES'])], false],
  ] as const)('%s', (_, permissions, listed, remains) => {
    const made = record(kind, [...permissions])
    confirmUnknownCreations(LISTS, 2, listed)
    expect(remaining(kind)).toEqual(remains ? [made.id] : [])
  })

  it('隠れた行で残した記録は、同じ ID が後で見えたときに確かめて解消できる（隠れた行は ID を使わない）', () => {
    const made = record(kind, ['A', 'MANAGE_FILES'])
    confirmUnknownCreations(LISTS, 2, [hidden(10, ['A'])])
    expect(remaining(kind)).toEqual([made.id])
    confirmUnknownCreations(LISTS, 3, [group(10, ['A', 'MANAGE_FILES'])])
    expect(remaining(kind)).toEqual([])
  })
})
