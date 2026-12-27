/**
 * 陣 A4-7 T8a（CMP-261217-2355）: SSR ではコンポーネントの破棄（onScopeDispose）が走らないので、モジュールで持つ状態へ
 * 何も登録しない（登録するとサーバーのプロセスに溜まり続ける）。
 */
import { defineComponent, h, ref } from 'vue'
import { describe, expect, it, vi } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import {
  subscribeScopeWrites,
  useInputRegistration,
  useViewWriteOperations,
  viewTargetKeys,
  viewWriteRegistrySizes,
} from '~/composables/useViewWriteOperations'
import { beginMemberRowWrite, memberRowRegistrySizes, registerMemberList } from '~/composables/useMemberRowWrites'

vi.mock('~/utils/isClientRuntime', () => ({ isClientRuntime: () => false }))

describe('SSR 相当: モジュール共有の状態へ登録しない', () => {
  it('何度マウントしても、書き込みを呼んでも、件数が増えない', async () => {
    const write = vi.fn().mockResolvedValue(undefined)
    const open = ref(true)
    let run!: () => Promise<void>
    const Probe = defineComponent({
      setup() {
        useInputRegistration(() => open.value)
        subscribeScopeWrites(() => ['team#1:groups'], () => {})
        const writes = useViewWriteOperations({ reloading: () => false, reloadSince: async () => 'applied', scope: () => ({ type: 'team', id: 1 }) })
        run = () => writes.run({
          target: viewTargetKeys.group({ type: 'team', id: 1 }, 1), hold: 'refetch', effect: { kind: 'groupCreate', content: { name: 'g', targetRole: 'MEMBER', permissions: [], knownIds: null } }, sendable: () => 'target', write, onSuccess: () => {}, onFailure: () => {},
        })
        return () => h('div')
      },
    })
    for (let i = 0; i < 3; i++) {
      await mountSuspended(Probe)
      await run()
    }
    expect(write).not.toHaveBeenCalled()
    expect(viewWriteRegistrySizes()).toEqual({ subscribers: 0, inputs: 0, idleTasks: 0, locks: 0, writing: 0, unsettled: 0 })
  })

  it('メンバーの行のストアにも、一覧・書き込み中・印を登録しない', async () => {
    const row = { scopeType: 'team', scopeIds: [1, 'team-1'], userId: 42 } as const
    const Probe = defineComponent({
      setup() {
        registerMemberList(() => ({ scopeType: 'team', scopeIds: [1] }), () => 0).synced()
        beginMemberRowWrite(row)?.(true)
        beginMemberRowWrite({ ...row, userId: 43 })
        return () => h('div')
      },
    })
    for (let i = 0; i < 3; i++) await mountSuspended(Probe)
    expect(memberRowRegistrySizes()).toEqual({ writing: 0, lists: 0, marks: 0 })
  })
})
