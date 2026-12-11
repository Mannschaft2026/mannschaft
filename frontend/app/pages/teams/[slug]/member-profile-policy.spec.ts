import { computed } from 'vue'
import { beforeEach, describe, expect, it, vi } from 'vitest'
import { flushPromises } from '@vue/test-utils'
import { mockNuxtImport, mountSuspended } from '@nuxt/test-utils/runtime'
import TeamPage from '~/pages/teams/[slug]/member-profiles.vue'

const state = vi.hoisted(() => ({ role: 'ADMIN', delegated: false, allowSelfEdit: false }))
const mocks = vi.hoisted(() => ({ updatePage: vi.fn(), setPageSelfEdit: vi.fn(), listFields: vi.fn(), getPhoto: vi.fn(), getMember: vi.fn(), uploadPhoto: vi.fn(), deleteMember: vi.fn(), selfEdit: vi.fn(), listPages: vi.fn(), listMembers: vi.fn(), getTeam: vi.fn(), showError: vi.fn() }))
const page = { id: 5, teamId: 1, organizationId: null, title: '歴代紹介', slug: 'history', pageType: 'MAIN', status: 'PUBLISHED', visibility: 'MEMBERS_ONLY', allowSelfEdit: false, description: '保存する説明', coverImageS3Key: 'cover-key', sortOrder: 3 }
const member = { id: 51, teamPageId: 5, userId: 42, displayName: '本人', memberNumber: null, photoS3Key: null, bio: '既存紹介', position: '担当', customFieldValues: null, sortOrder: 0, isVisible: true, createdAt: '', updatedAt: '' }
mockNuxtImport('useI18n', () => () => ({ t: (key: string) => key }))
mockNuxtImport('useRoute', () => () => ({ params: { slug: 'team-a' } }))
mockNuxtImport('useRoleAccess', () => () => ({
  roleName: computed(() => state.role),
  isAdmin: computed(() => state.role === 'ADMIN'),
  isScopeAdmin: computed(() => state.role === 'ADMIN'),
  canManageScope: computed(() => ['ADMIN', 'DEPUTY_ADMIN'].includes(state.role)),
  permissions: computed(() => state.delegated ? ['MANAGE_CONTENT'] : []),
  can: (permission: string) => state.delegated && permission === 'MANAGE_CONTENT',
  loadPermissions: vi.fn().mockResolvedValue({ ok: true }),
}))
mockNuxtImport('useAuthStore', () => () => ({ user: { id: 42 }, currentUser: { id: 42 } }))
mockNuxtImport('useTeamApi', () => () => ({ getTeam: mocks.getTeam }))
mockNuxtImport('useMemberProfileApi', () => () => ({ listPages: mocks.listPages, listMembers: mocks.listMembers, updatePage: mocks.updatePage, setPageSelfEdit: mocks.setPageSelfEdit, listFields: mocks.listFields, getPhoto: mocks.getPhoto, getMember: mocks.getMember, uploadPhoto: mocks.uploadPhoto, deleteMember: mocks.deleteMember, selfEdit: mocks.selfEdit }))
mockNuxtImport('useNotification', () => () => ({ success: vi.fn(), error: mocks.showError }))
mockNuxtImport('useScopeNotFound', () => () => ({ markIfDenied: () => false }))

beforeEach(() => {
  vi.clearAllMocks()
  state.role = 'ADMIN'; state.delegated = false; state.allowSelfEdit = false
  mocks.getTeam.mockResolvedValue({ data: { numericId: 1 } })
  mocks.listPages.mockImplementation(async () => ({ data: [{ ...page, allowSelfEdit: state.allowSelfEdit }] }))
  mocks.listMembers.mockResolvedValue({ data: [member] })
  mocks.listFields.mockResolvedValue([])
  mocks.getMember.mockResolvedValue({ ...member, photoS3Key: 'new-private-key' })
  mocks.getPhoto.mockResolvedValue({ signedUrl: "https://example.test/photo" })
  mocks.uploadPhoto.mockResolvedValue({ signedUrl: "https://example.test/new-photo" })
  mocks.setPageSelfEdit.mockImplementation(async (_id, value) => { state.allowSelfEdit = value })
  mocks.updatePage.mockResolvedValue({ ...page, allowSelfEdit: true })
})
async function mountPage() {
  const w = await mountSuspended(TeamPage, { global: { stubs: { Dialog: { props: ['visible'], template: '<div v-if="visible"><slot /><slot name="footer" /></div>' } } } })
  await flushPromises()
  return w
}
async function openPage(w: Awaited<ReturnType<typeof mountPage>>) {
  const button = w.findAll('button').find(b => b.text().includes('memberProfile.pages.open'))
  expect(button).toBeDefined()
  await button!.trigger('click')
  await flushPromises()
}

describe('CMP-260918-0508 チーム紹介管理', () => {
  it('管理者がページ単位の本人編集許可を設定し、既存のページ項目を保つ', async () => {
    const w = await mountPage()
    const toggle = w.get('[data-testid="member-page-self-edit-5"]')
    await toggle.trigger('click')
    await flushPromises()
    expect(mocks.setPageSelfEdit).toHaveBeenCalledWith(5, true)
    expect(mocks.updatePage).not.toHaveBeenCalled()
  })
  it('委任あり副管理者には個別削除のみ許可する', async () => {
    state.role = 'DEPUTY_ADMIN'; state.delegated = true
    const w = await mountPage()
    await openPage(w)
    expect(w.find('[data-testid="member-card-delete-51"]').exists()).toBe(true)
    expect(w.find('[data-testid="member-profile-self-edit-51"]').exists()).toBe(false)
  })
  it('MANAGE_CONTENTがない副管理者には個別削除を出さない', async () => {
    state.role = 'DEPUTY_ADMIN'
    const w = await mountPage()
    await openPage(w)
    expect(w.find('[data-testid="member-card-delete-51"]').exists()).toBe(false)
  })
  it('所属MEMBERが許可された自分の紹介を編集できる', async () => {
    state.role = 'MEMBER'; state.allowSelfEdit = true
    const w = await mountPage()
    await openPage(w)
    expect(w.find('[data-testid="member-profile-self-edit-51"]').exists()).toBe(true)
  })
  it('本人編集は許可された欄のみを送信し管理用更新APIを使わない', async () => {
    state.role = 'MEMBER'; state.allowSelfEdit = true
    mocks.selfEdit.mockResolvedValue({ ...member, bio: '新しい紹介' })
    const w = await mountPage()
    await openPage(w)
    await w.get('[data-testid="member-profile-self-edit-51"]').trigger('click')
    await flushPromises()
    expect(w.find('[data-testid="member-self-edit-display-name"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-self-edit-position"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-self-edit-visible"]').exists()).toBe(false)
    await w.get('[data-testid="member-self-edit-bio"]').setValue('新しい紹介')
    await w.get('[data-testid="member-self-edit-save"]').trigger('click')
    await flushPromises()
    expect(mocks.selfEdit).toHaveBeenCalledWith(51, { bio: '新しい紹介' })
  })

  it('有効な同チーム項目の変更だけを本人 API に送る', async () => {
    state.role = 'MEMBER'; state.allowSelfEdit = true
    mocks.listMembers.mockResolvedValue({ data: [{ ...member, customFieldValues: '{"7":"前","8":"保持"}' }] })
    mocks.listFields.mockResolvedValue([
      { id: 7, teamId: 1, organizationId: null, isActive: true, fieldName: '趣味', fieldType: 'TEXT' },
      { id: 8, teamId: 1, organizationId: null, isActive: false, fieldName: '無効', fieldType: 'TEXT' },
      { id: 9, teamId: 2, organizationId: null, isActive: true, fieldName: '別チーム', fieldType: 'TEXT' },
    ])
    mocks.selfEdit.mockResolvedValue(member)
    const w = await mountPage()
    await openPage(w)
    await w.get('[data-testid="member-profile-self-edit-51"]').trigger('click')
    await flushPromises()
    expect(w.find('#self-field-8').exists()).toBe(false)
    expect(w.find('#self-field-9').exists()).toBe(false)
    await w.get('#self-field-7').setValue('後')
    await w.get('[data-testid="member-self-edit-save"]').trigger('click')
    await flushPromises()
    expect(mocks.selfEdit).toHaveBeenCalledWith(51, { customFieldValues: '{"7":"後"}' })
  })
  it('委任済みの削除は確認後だけ実行する', async () => {
    state.role = 'DEPUTY_ADMIN'; state.delegated = true
    mocks.deleteMember.mockResolvedValue(undefined)
    const w = await mountPage()
    await openPage(w)
    await w.get('[data-testid="member-card-delete-51"]').trigger('click')
    expect(mocks.deleteMember).not.toHaveBeenCalled()
    await w.get('[data-testid="member-delete-confirm-submit"]').trigger('click')
    await flushPromises()
    expect(mocks.deleteMember).toHaveBeenCalledWith(51)
  })

  it('本人の写真を独立してアップロードし、署名 URL の写真を表示する', async () => {
    state.role = 'MEMBER'; state.allowSelfEdit = true
    mocks.listMembers.mockResolvedValue({ data: [{ ...member, photoS3Key: 'private-key' }] })
    const w = await mountPage()
    await openPage(w)
    expect(mocks.getPhoto).toHaveBeenCalledWith(51)
    expect(w.get('[data-testid="member-profile-photo-51"]').attributes('src')).toBe('https://example.test/photo')
    await w.get('[data-testid="member-profile-self-edit-51"]').trigger('click')
    await flushPromises()
    const input = w.get('[data-testid="member-self-edit-photo"]')
    const file = new File(['image'], 'profile.png', { type: 'image/png' })
    Object.defineProperty(input.element, 'files', { value: [file], configurable: true })
    await input.trigger('change')
    await w.get('[data-testid="member-self-edit-photo-upload"]').trigger('click')
    await flushPromises()
    expect(mocks.uploadPhoto).toHaveBeenCalledWith(51, file)
    expect(mocks.selfEdit).not.toHaveBeenCalled()
  })

  it('写真未設定のカードは写真 API を呼ばない', async () => {
    state.role = 'MEMBER'; state.allowSelfEdit = true
    const w = await mountPage()
    await openPage(w)
    expect(mocks.getPhoto).not.toHaveBeenCalled()
  })
  it('写真の更新後は対象プロフィールだけ写真を再取得する', async () => {
    state.role = 'MEMBER'; state.allowSelfEdit = true
    mocks.listMembers.mockResolvedValue({ data: [member, { ...member, id: 52, userId: 43, photoS3Key: 'other-key' }] })
    const w = await mountPage()
    await openPage(w)
    expect(mocks.getPhoto).toHaveBeenCalledTimes(1)
    expect(mocks.getPhoto).toHaveBeenCalledWith(52)
    await w.get('[data-testid="member-profile-self-edit-51"]').trigger('click')
    await flushPromises()
    const input = w.get('[data-testid="member-self-edit-photo"]')
    Object.defineProperty(input.element, 'files', { value: [new File(['image'], 'profile.png', { type: 'image/png' })], configurable: true })
    await input.trigger('change')
    await w.get('[data-testid="member-self-edit-photo-upload"]').trigger('click')
    await flushPromises()
    expect(mocks.getMember).toHaveBeenCalledWith(51)
    expect(mocks.getPhoto.mock.calls.filter(([id]) => id === 52)).toHaveLength(1)
    expect(mocks.getPhoto.mock.calls.filter(([id]) => id === 51)).toHaveLength(1)
  })

})
