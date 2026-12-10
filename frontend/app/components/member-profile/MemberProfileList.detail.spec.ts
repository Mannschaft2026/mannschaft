import { describe, expect, it } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import MemberProfileList from './MemberProfileList.vue'

describe('メンバー紹介の詳細', () => {
  it('選択したページのカードから詳細を開き、編集操作も維持する', async () => {
    const profile = { id: 3, teamPageId: 44, userId: 9, displayName: '名前', memberNumber: '7', photoS3Key: null, bio: '紹介文', position: '担当', customFieldValues: null, sortOrder: 0, isVisible: true, createdAt: '', updatedAt: '' }
    const w = await mountSuspended(MemberProfileList, { props: { profiles: [profile], editable: true } })
    await w.get('[data-testid="member-profile-card-open-3"]').trigger('click')
    expect(document.body.querySelector('[data-testid="member-profile-detail"]')).not.toBeNull()
    expect(w.find('[data-testid="member-card-delete-3"]').exists()).toBe(true)
  })
})
