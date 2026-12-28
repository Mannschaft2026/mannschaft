import { effectScope } from 'vue'
import { beforeEach, describe, expect, it } from 'vitest'
import {
  beginMemberRowWrite,
  memberRowMarkCount,
  memberRowsWrittenSince,
  memberRowTick,
  registerMemberList,
  resetMemberRowWrites,
  type MemberScopeIds,
} from '~/composables/useMemberRowWrites'

/** 陣 A4-7 T8a（CMP-261217-2355）: 行の印は、まだ反映していない一覧がある間だけ持つ。 */
const row = (slug: string, userId: number) => ({ scopeType: 'team' as const, scopeIds: [slug], userId })
const write = (slug: string, userId: number) => beginMemberRowWrite(row(slug, userId))!(true)

/** 表示中の一覧の代役。`sync` は、いま始めた取得を反映した。 */
function mountList(scopeIds: () => MemberScopeIds) {
  let synced = memberRowTick()
  const scope = effectScope()
  const list = scope.run(() => registerMemberList(() => ({ scopeType: 'team', scopeIds: scopeIds() }), () => synced))!
  return {
    sync() {
      synced = memberRowTick()
      list.synced()
    },
    written: () => [...memberRowsWrittenSince('team', scopeIds(), synced).userIds],
    unmount: () => scope.stop(),
  }
}

describe('useMemberRowWrites: 印の回収', () => {
  beforeEach(() => resetMemberRowWrites())

  it('一覧が無いスコープの書き込みは印を残さず、後から開いた一覧は取得で足りる', () => {
    for (let userId = 1; userId <= 100; userId++) write('a', userId)
    expect(memberRowMarkCount()).toBe(0)
    expect(mountList(() => ['a']).written()).toEqual([])
  })

  it('一覧が書き込み後の取得を反映したら回収する', () => {
    const list = mountList(() => ['a'])
    write('a', 1)
    expect(list.written()).toEqual([1])
    list.sync()
    expect(list.written()).toEqual([])
    expect(memberRowMarkCount()).toBe(0)
  })

  it('反映していない一覧が 1 つでもあれば残し、その一覧が反映するか破棄されたら回収する', () => {
    const first = mountList(() => ['a'])
    const second = mountList(() => ['a'])
    write('a', 1)
    first.sync()
    expect(second.written()).toEqual([1])
    expect(memberRowMarkCount()).toBe(1)
    second.unmount()
    expect(memberRowMarkCount()).toBe(0)
  })

  it('書き込みの途中で開いた一覧には、完了の印が届く', () => {
    const done = beginMemberRowWrite(row('a', 1))!
    const list = mountList(() => ['a'])
    done(true)
    expect(list.written()).toEqual([1])
  })

  it('別のスコープの印は、表示中のスコープの結果に含めない', () => {
    const a = mountList(() => ['a'])
    const b = mountList(() => ['b'])
    write('b', 2)
    expect(a.written()).toEqual([])
    expect(b.written()).toEqual([2])
    a.sync()
    expect(b.written()).toEqual([2])
  })

  it('表示するスコープを切り替えた一覧は、前のスコープの印を引き留めない', () => {
    let slug = 'a'
    const list = mountList(() => [slug])
    write('a', 1)
    slug = 'b'
    list.sync()
    expect(memberRowMarkCount()).toBe(0)
  })
})
