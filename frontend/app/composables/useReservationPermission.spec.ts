// @vitest-environment happy-dom
import { mockNuxtImport } from '@nuxt/test-utils/runtime'
import { effectScope, ref } from 'vue'
import { afterEach, beforeEach, describe, expect, it } from 'vitest'
import {
  MANAGE_RESERVATIONS_PERMISSION,
  resolveReservationPermission,
  useReservationPermission,
  type ReservationPermissionInput,
} from './useReservationPermission'

/**
 * 予約の管理の出し分け判定（CMP-261225-0240 AC-10）。
 * 管理操作は ADMIN と MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN だけ。MEMBER は権限を持っていても不可。
 * 権限の取得に失敗したら権限なしとして扱う。
 */

const base: ReservationPermissionInput = {
  roleName: 'MEMBER',
  isScopeAdmin: false,
  permissions: [],
  roleLoadFailed: false,
}

describe('resolveReservationPermission（真理値表）', () => {
  it('権限名は BE の ReservationManageAccessGate#MANAGE_RESERVATIONS と同じ', () => {
    expect(MANAGE_RESERVATIONS_PERMISSION).toBe('MANAGE_RESERVATIONS')
  })

  it('ADMIN は管理できる（権限の有無に依らない）', () => {
    expect(resolveReservationPermission({ ...base, roleName: 'ADMIN', isScopeAdmin: true })).toEqual({
      canManageReservation: true,
      isDeputyWithoutManage: false,
    })
  })

  it('MANAGE_RESERVATIONS を持つ DEPUTY_ADMIN は管理できる', () => {
    expect(resolveReservationPermission({
      ...base,
      roleName: 'DEPUTY_ADMIN',
      permissions: ['MANAGE_RESERVATIONS'],
    })).toEqual({
      canManageReservation: true,
      isDeputyWithoutManage: false,
    })
  })

  it('MANAGE_RESERVATIONS を持たない DEPUTY_ADMIN は管理できない（案内文の対象）', () => {
    expect(resolveReservationPermission({
      ...base,
      roleName: 'DEPUTY_ADMIN',
      permissions: ['MANAGE_SHIFTS'],
    })).toEqual({
      canManageReservation: false,
      isDeputyWithoutManage: true,
    })
  })

  it('MEMBER は MANAGE_RESERVATIONS を持っていても管理できない', () => {
    expect(resolveReservationPermission({
      ...base,
      roleName: 'MEMBER',
      permissions: ['MANAGE_RESERVATIONS'],
    })).toEqual({
      canManageReservation: false,
      isDeputyWithoutManage: false,
    })
  })

  it('権限の取得に失敗したら、ADMIN・権限付き DEPUTY の材料が残っていても管理できない', () => {
    expect(resolveReservationPermission({
      roleName: 'DEPUTY_ADMIN',
      isScopeAdmin: true,
      permissions: ['MANAGE_RESERVATIONS'],
      roleLoadFailed: true,
    })).toEqual({
      canManageReservation: false,
      isDeputyWithoutManage: false,
    })
  })

  it('SYSTEM_ADMIN 単独は MANAGE_RESERVATIONS を持っていても管理できない（特別扱いしない）', () => {
    expect(resolveReservationPermission({
      ...base,
      roleName: 'SYSTEM_ADMIN',
      permissions: ['MANAGE_RESERVATIONS'],
    })).toEqual({
      canManageReservation: false,
      isDeputyWithoutManage: false,
    })
  })

  it('isScopeAdmin=true なら roleName が ADMIN 以外（SYSTEM_ADMIN 兼任など）でも管理できる', () => {
    expect(resolveReservationPermission({ ...base, roleName: 'SYSTEM_ADMIN', isScopeAdmin: true })).toEqual({
      canManageReservation: true,
      isDeputyWithoutManage: false,
    })
  })

  it('BE の門の値 canManageReservations=false なら ADMIN でも管理できない（在籍を失ってロールだけ残った ADMIN。Q3）', () => {
    expect(resolveReservationPermission({
      ...base,
      roleName: 'ADMIN',
      isScopeAdmin: true,
      permissions: ['MANAGE_RESERVATIONS'],
      canManageReservationsFromApi: false,
    })).toEqual({
      canManageReservation: false,
      isDeputyWithoutManage: false,
    })
  })

  it('BE の門の値 canManageReservations=true をロールと権限の式より優先する', () => {
    expect(resolveReservationPermission({
      ...base,
      roleName: 'DEPUTY_ADMIN',
      permissions: [],
      canManageReservationsFromApi: true,
    })).toEqual({
      canManageReservation: true,
      isDeputyWithoutManage: false,
    })
  })

  it('BE の門の値 canManageReservations=false の DEPUTY_ADMIN は、権限が見えていても呼び方の設定だけの対象', () => {
    expect(resolveReservationPermission({
      ...base,
      roleName: 'DEPUTY_ADMIN',
      permissions: ['MANAGE_RESERVATIONS'],
      canManageReservationsFromApi: false,
    })).toEqual({
      canManageReservation: false,
      isDeputyWithoutManage: true,
    })
  })

  it('取得失敗は、BE の門の値が true で残っていても管理できない', () => {
    expect(resolveReservationPermission({
      ...base,
      roleName: 'ADMIN',
      isScopeAdmin: true,
      roleLoadFailed: true,
      canManageReservationsFromApi: true,
    }).canManageReservation).toBe(false)
  })

  it('ロール未取得（roleName=null）は管理できない', () => {
    expect(resolveReservationPermission({ ...base, roleName: null }).canManageReservation).toBe(false)
  })
})

const access = {
  roleName: ref<string | null>(null),
  isScopeAdmin: ref(false),
  permissions: ref<string[]>([]),
  roleResolved: ref(false),
  roleLoadFailed: ref(false),
  isMember: ref(false),
  loading: ref(false),
  canManageReservationsFromApi: ref<boolean | null>(null),
}
let loadResult: { ok: true } | { ok: false; error: unknown } = { ok: true }

mockNuxtImport('useRoleAccess', () => () => ({
  ...access,
  loadPermissions: async () => loadResult,
}))

describe('useReservationPermission', () => {
  let scope: ReturnType<typeof effectScope> | null = null

  beforeEach(() => {
    access.roleName.value = null
    access.isScopeAdmin.value = false
    access.permissions.value = []
    access.roleResolved.value = false
    access.roleLoadFailed.value = false
    access.canManageReservationsFromApi.value = null
    loadResult = { ok: true }
  })

  afterEach(() => {
    scope?.stop()
    scope = null
  })

  function setup() {
    scope = effectScope()
    return scope.run(() => useReservationPermission('team-slug'))!
  }

  it('権限付き DEPUTY_ADMIN の取得が済むと canManageReservation が true になる', async () => {
    const result = setup()
    expect(result.canManageReservation.value).toBe(false)
    access.roleName.value = 'DEPUTY_ADMIN'
    access.permissions.value = ['MANAGE_RESERVATIONS']
    access.roleResolved.value = true
    expect(result.canManageReservation.value).toBe(true)
    expect(result.isDeputyWithoutManage.value).toBe(false)
  })

  it('/me/permissions の canManageReservations=false は、ADMIN の材料より優先して false にする', () => {
    const result = setup()
    access.roleName.value = 'ADMIN'
    access.isScopeAdmin.value = true
    access.roleResolved.value = true
    expect(result.canManageReservation.value).toBe(true)
    access.canManageReservationsFromApi.value = false
    expect(result.canManageReservation.value).toBe(false)
  })

  it('権限の取得に失敗したら canManageReservation は false で、失敗を呼び出し元へ返す', async () => {
    const result = setup()
    loadResult = { ok: false, error: new Error('network') }
    access.roleResolved.value = true
    access.roleLoadFailed.value = true
    const loaded = await result.loadPermissions()
    expect(loaded.ok).toBe(false)
    expect(result.canManageReservation.value).toBe(false)
    expect(result.roleLoadFailed.value).toBe(true)
  })
})
