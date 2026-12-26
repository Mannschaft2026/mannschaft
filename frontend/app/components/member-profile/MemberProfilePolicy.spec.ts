import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import MemberProfileList from '~/components/member-profile/MemberProfileList.vue'
import type { MemberProfile } from '~/types/member-profile'

const own: MemberProfile = { id: 51, teamPageId: 5, userId: 42, displayName: '本人', memberNumber: null, photoS3Key: null, bio: '自己紹介', position: null, customFieldValues: null, sortOrder: 0, isVisible: true, createdAt: '', updatedAt: '' }
const other: MemberProfile = { ...own, id: 52, userId: 43, displayName: '別の人' }

/** 委任の判定は呼び出し元で行い、一覧は操作ごとの権限を別々に受け取る。 */
async function render(canDelete: boolean, canSelfEdit: boolean, editable = false) {
  const props = { profiles: [own, other], editable, canDelete, canSelfEdit, currentUserId: 42 }
  return mountSuspended(MemberProfileList, { props })
}

describe('CMP-260918-0508 紹介の本人編集と個別削除', () => {
  it('本人編集が許可されたとき本人行だけに編集入口を表示する', async () => {
    const w = await render(false, true)
    expect(w.find('[data-testid="member-profile-self-edit-51"]').exists()).toBe(true)
    expect(w.find('[data-testid="member-profile-self-edit-52"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-card-delete-51"]').exists()).toBe(false)
  })
  it('許可OFFでは本人に編集と削除の入口を出さない', async () => {
    const w = await render(false, false)
    expect(w.find('[data-testid="member-profile-self-edit-51"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-card-delete-51"]').exists()).toBe(false)
  })
  it('委任を持つ副管理者に削除のみを出し、管理者の編集・追加を与えない', async () => {
    const w = await render(true, false)
    expect(w.find('[data-testid="member-card-delete-51"]').exists()).toBe(true)
    expect(w.find('[data-testid="member-card-delete-52"]').exists()).toBe(true)
    expect(w.find('[data-testid="member-profile-self-edit-51"]').exists()).toBe(false)
    expect(w.find('[data-testid="member-profile-create"]').exists()).toBe(false)
    const editable = await render(true, false, true)
    expect(editable.find('[data-testid="member-profile-create"]').exists()).toBe(true)
  })
})
