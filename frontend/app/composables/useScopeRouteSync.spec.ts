import { createPinia, setActivePinia } from 'pinia'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { useAuthStore } from '~/stores/useAuthStore'
import { useOrganizationStore } from '~/stores/useOrganizationStore'
import { useScopeStore } from '~/stores/useScopeStore'
import { useTeamStore } from '~/stores/useTeamStore'
import { parseScopeRoute, useScopeRouteSync } from './useScopeRouteSync'

function team(id: number, slug: string, name: string, nickname1: string | null = null) {
  return {
    id,
    slug,
    name,
    nickname1,
    iconUrl: null,
    role: 'ADMIN',
    template: 'DEFAULT',
    memberCount: 1,
  }
}

function org(id: number, slug: string, name: string, nickname1: string | null = null) {
  return {
    id,
    slug,
    name,
    nickname1,
    iconUrl: null,
    role: 'ADMIN',
    orgType: 'DEFAULT',
    memberCount: 1,
  }
}

describe('parseScopeRoute', () => {
  it('チーム個別ページを team スコープとして解決する', () => {
    expect(parseScopeRoute('/teams/alpha')).toEqual({ scopeType: 'team', slug: 'alpha' })
    expect(parseScopeRoute('/teams/alpha/schedule')).toEqual({ scopeType: 'team', slug: 'alpha' })
  })

  it('組織個別ページを organization スコープとして解決する', () => {
    expect(parseScopeRoute('/organizations/beta')).toEqual({
      scopeType: 'organization',
      slug: 'beta',
    })
  })

  it('クエリ・ハッシュ付きでも slug を取り違えない', () => {
    expect(parseScopeRoute('/teams/alpha?tab=info#top')).toEqual({
      scopeType: 'team',
      slug: 'alpha',
    })
  })

  it('ハブ・検索・無関係なパスは null', () => {
    expect(parseScopeRoute('/teams')).toBeNull()
    expect(parseScopeRoute('/teams/search')).toBeNull()
    expect(parseScopeRoute('/organizations/search')).toBeNull()
    // BE と共有の予約語（CMP-261010-1813）: 予約語 slug のチーム／組織は存在しない
    expect(parseScopeRoute('/teams/new')).toBeNull()
    expect(parseScopeRoute('/organizations/settings')).toBeNull()
    expect(parseScopeRoute('/admin/receipts')).toBeNull()
    expect(parseScopeRoute('/')).toBeNull()
  })
})

describe('useScopeRouteSync', () => {
  beforeEach(() => {
    setActivePinia(createPinia())
    localStorage.clear()
    // 所属スコープはログイン済みの利用者にだけある。既定はログイン済みで検証する。
    useAuthStore().user = {
      id: 1,
      email: 'member@example.com',
      fullName: 'メンバー',
      profileImageUrl: null,
    }
  })

  it('未ログインでは所属一覧を取りに行かず、現在スコープも変えない（CMP-261201-2347 A4-1 T5）', async () => {
    // 未ログインで /teams/{slug}/** を開くと、認証必須の /me/teams が 401 になり、
    // useApi の 401 処理が /login へ誘導してしまう（閉鎖表示・公開ページが上書きされる）。
    useAuthStore().user = null
    const teamStore = useTeamStore()
    const orgStore = useOrganizationStore()
    const teamFetch = vi.spyOn(teamStore, 'fetchMyTeams').mockResolvedValue(undefined)
    const orgFetch = vi.spyOn(orgStore, 'fetchMyOrganizations').mockResolvedValue(undefined)
    const sync = useScopeRouteSync()

    expect(await sync.syncFromPath('/teams/alpha/shifts')).toBe(false)
    expect(await sync.syncFromPath('/organizations/beta')).toBe(false)

    expect(teamFetch).not.toHaveBeenCalled()
    expect(orgFetch).not.toHaveBeenCalled()
    expect(useScopeStore().current.type).toBe('personal')
  })

  it('未ログインで踏んだ後にログインすれば、所属一覧を取りに行く', async () => {
    const authStore = useAuthStore()
    const user = authStore.user
    authStore.user = null
    const teamStore = useTeamStore()
    const teamFetch = vi.spyOn(teamStore, 'fetchMyTeams').mockImplementation(async () => {
      teamStore.myTeams = [team(12, 'alpha', '朝練チーム')]
    })
    const sync = useScopeRouteSync()
    await sync.syncFromPath('/teams/alpha')

    authStore.user = user
    expect(await sync.syncFromPath('/teams/alpha')).toBe(true)
    expect(teamFetch).toHaveBeenCalledTimes(1)
  })

  it('所属チームのページへ入ると team スコープへ切り替わる', async () => {
    const teamStore = useTeamStore()
    teamStore.myTeams = [team(12, 'alpha', '朝練チーム', 'あされん')]
    const scopeStore = useScopeStore()

    const changed = await useScopeRouteSync().syncFromPath('/teams/alpha/schedule')

    expect(changed).toBe(true)
    expect(scopeStore.current).toEqual({ type: 'team', id: '12', name: 'あされん' })
  })

  it('所属組織のページへ入ると organization スコープへ切り替わる', async () => {
    const orgStore = useOrganizationStore()
    orgStore.myOrganizations = [org(7, 'beta', 'ベータ連盟')]
    const scopeStore = useScopeStore()

    const changed = await useScopeRouteSync().syncFromPath('/organizations/beta')

    expect(changed).toBe(true)
    expect(scopeStore.current).toEqual({ type: 'organization', id: '7', name: 'ベータ連盟' })
  })

  it('スコープ外のパス（/admin/*）では現在スコープを解除しない', async () => {
    const orgStore = useOrganizationStore()
    orgStore.myOrganizations = [org(7, 'beta', 'ベータ連盟')]
    const sync = useScopeRouteSync()
    const scopeStore = useScopeStore()
    await sync.syncFromPath('/organizations/beta')

    const changed = await sync.syncFromPath('/admin/receipts')

    expect(changed).toBe(false)
    expect(scopeStore.current).toEqual({ type: 'organization', id: '7', name: 'ベータ連盟' })
  })

  // CMP-260909-0545: 既存URL同期のcharacterization。新しい切替処理は追加しない。
  it('個人から所属組織を選んだ利用者はneutralなシフト予算3画面で数値組織スコープを保持する', async () => {
    const orgStore = useOrganizationStore()
    orgStore.myOrganizations = [org(7, 'beta', 'ベータ連盟')]
    const scopeStore = useScopeStore()
    const sync = useScopeRouteSync()
    expect(scopeStore.current.type).toBe('personal')

    expect(await sync.syncFromPath('/organizations/beta')).toBe(true)
    for (const path of ['/admin/shift-budget/dashboard', '/admin/shift-budget/allocations', '/admin/shift-budget/failed-events']) {
      expect(await sync.syncFromPath(path)).toBe(false)
      expect(scopeStore.current).toEqual({ type: 'organization', id: '7', name: 'ベータ連盟' })
    }
  })

  it('所属していない slug では現在スコープを変えない', async () => {
    const teamStore = useTeamStore()
    const fetchSpy = vi.spyOn(teamStore, 'fetchMyTeams').mockResolvedValue(undefined)
    const scopeStore = useScopeStore()

    const changed = await useScopeRouteSync().syncFromPath('/teams/unknown')

    expect(changed).toBe(false)
    expect(fetchSpy).toHaveBeenCalledTimes(1)
    expect(scopeStore.current.type).toBe('personal')
  })

  it('所属一覧が空のときの再フェッチはセッション中1度きり', async () => {
    const teamStore = useTeamStore()
    const fetchSpy = vi.spyOn(teamStore, 'fetchMyTeams').mockResolvedValue(undefined)
    const sync = useScopeRouteSync()

    await sync.syncFromPath('/teams/unknown')
    await sync.syncFromPath('/teams/unknown2')

    expect(fetchSpy).toHaveBeenCalledTimes(1)
  })

  it('同じスコープへの再遷移では書き込まない', async () => {
    const teamStore = useTeamStore()
    teamStore.myTeams = [team(12, 'alpha', '朝練チーム')]
    const sync = useScopeRouteSync()
    await sync.syncFromPath('/teams/alpha')

    expect(await sync.syncFromPath('/teams/alpha/members')).toBe(false)
  })
  it('TEAMの所属取得中に画面が離れた場合、旧スコープを書き込まない', async () => {
    const teamStore = useTeamStore()
    let finishFetch: () => void = () => {}
    const fetched = new Promise<void>((resolve) => { finishFetch = resolve })
    vi.spyOn(teamStore, 'fetchMyTeams').mockImplementation(async () => {
      await fetched
      teamStore.myTeams = [team(12, 'alpha', '朝練チーム')]
    })
    let current = true
    const pending = useScopeRouteSync().syncFromPath('/teams/alpha', () => current)
    current = false
    finishFetch()

    expect(await pending).toBe(false)
    expect(useScopeStore().current).toMatchObject({ type: 'personal', id: null })
    expect(localStorage.getItem('currentScope')).toBeNull()
  })

  it('ORGの所属取得中に画面が離れた場合、旧スコープを書き込まない', async () => {
    const orgStore = useOrganizationStore()
    let finishFetch: () => void = () => {}
    const fetched = new Promise<void>((resolve) => { finishFetch = resolve })
    vi.spyOn(orgStore, 'fetchMyOrganizations').mockImplementation(async () => {
      await fetched
      orgStore.myOrganizations = [org(7, 'beta', 'ベータ連盟')]
    })
    let current = true
    const pending = useScopeRouteSync().syncFromPath('/organizations/beta', () => current)
    current = false
    finishFetch()

    expect(await pending).toBe(false)
    expect(useScopeStore().current).toMatchObject({ type: 'personal', id: null })
    expect(localStorage.getItem('currentScope')).toBeNull()
  })

  it('TEAMの所属取得中に別チームへ移った場合、移動先のチームを書き込む', async () => {
    const teamStore = useTeamStore()
    let finishFetch: () => void = () => {}
    const fetched = new Promise<void>((resolve) => { finishFetch = resolve })
    const fetchSpy = vi.spyOn(teamStore, 'fetchMyTeams').mockImplementation(async () => {
      await fetched
      teamStore.myTeams = [team(12, 'alpha', '朝練チーム'), team(13, 'gamma', '夕練チーム')]
    })
    const sync = useScopeRouteSync()
    let currentSlug = 'alpha'
    const first = sync.syncFromPath('/teams/alpha', () => currentSlug === 'alpha')
    currentSlug = 'gamma'
    const second = sync.syncFromPath('/teams/gamma', () => currentSlug === 'gamma')
    finishFetch()

    expect(await first).toBe(false)
    expect(await second).toBe(true)
    expect(fetchSpy).toHaveBeenCalledTimes(1)
    expect(useScopeStore().current).toMatchObject({ type: 'team', id: '13' })
  })

  it('ORGの所属取得中に別組織へ移った場合、移動先の組織を書き込む', async () => {
    const orgStore = useOrganizationStore()
    let finishFetch: () => void = () => {}
    const fetched = new Promise<void>((resolve) => { finishFetch = resolve })
    const fetchSpy = vi.spyOn(orgStore, 'fetchMyOrganizations').mockImplementation(async () => {
      await fetched
      orgStore.myOrganizations = [org(7, 'beta', 'ベータ連盟'), org(8, 'delta', 'デルタ連盟')]
    })
    const sync = useScopeRouteSync()
    let currentSlug = 'beta'
    const first = sync.syncFromPath('/organizations/beta', () => currentSlug === 'beta')
    currentSlug = 'delta'
    const second = sync.syncFromPath('/organizations/delta', () => currentSlug === 'delta')
    finishFetch()

    expect(await first).toBe(false)
    expect(await second).toBe(true)
    expect(fetchSpy).toHaveBeenCalledTimes(1)
    expect(useScopeStore().current).toMatchObject({ type: 'organization', id: '8' })
  })
})
