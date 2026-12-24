import { describe, it, expect } from 'vitest'
import { mountSuspended } from '@nuxt/test-utils/runtime'
import AuthorIdentity from '~/components/AuthorIdentity.vue'
import AnonymousAvatar from '~/components/AnonymousAvatar.vue'
import ScheduleCommentItem from '~/components/schedule/comments/ScheduleCommentItem.vue'
import TimelinePostCard from '~/components/timeline/TimelinePostCard.vue'
import { toScheduleCommentAuthor } from '~/types/scheduleComment'
import { anonymousText, makePost, makeComment } from './fixtures'

/** CMP-261222-2300 AC9（表示）/ AC1: 名無しの行は文言・匿名の絵・リンクなし。在籍者は今と同じ。 */
describe('AuthorIdentity', () => {
  it('名無しは文言と匿名の絵を出し、サーバーの名前・画像は使わず、リンクを張らない', async () => {
    const w = await mountSuspended(AuthorIdentity, {
      props: { anonymous: true, name: '漏れてはいけない名前', avatarUrl: 'https://example.invalid/a.png' },
    })
    expect(anonymousText()).not.toBe('common.anonymousAuthor')
    expect(w.text()).toContain(anonymousText())
    expect(w.text()).not.toContain('漏れてはいけない名前')
    expect(w.findComponent(AnonymousAvatar).exists()).toBe(true)
    expect(w.html()).not.toContain('example.invalid')
    expect(w.find('a').exists()).toBe(false)
  })

  it('在籍者は名前を出し、匿名の絵は出さない', async () => {
    const w = await mountSuspended(AuthorIdentity, { props: { anonymous: false, name: '山田 太郎' } })
    expect(w.text()).toContain('山田 太郎')
    expect(w.findComponent(AnonymousAvatar).exists()).toBe(false)
  })
})

describe('各面の名無しの行', () => {
  it('タイムライン: 投稿者とリポスト元が名無し', async () => {
    const post = makePost({
      user: { id: null, displayName: null, avatarUrl: null, anonymous: true },
      repostOf: { id: 1, contentPreview: '元', user: { id: null, displayName: null, avatarUrl: null, anonymous: true } },
    })
    const w = await mountSuspended(TimelinePostCard, { props: { post } })
    expect(w.find('[data-testid="timeline-post-author-name"]').text()).toBe(anonymousText())
    expect(w.text().split(anonymousText()).length - 1).toBe(2)
    expect(w.findComponent(AnonymousAvatar).exists()).toBe(true)
  })

  it('予定コメント: 名無しの author は文言と匿名の絵', async () => {
    const author = toScheduleCommentAuthor({ anonymous: true })
    expect(author.userId).toBeNull()
    const w = await mountSuspended(ScheduleCommentItem, {
      props: { comment: makeComment({ author }), canReply: true, editing: false, editSubmitting: false },
    })
    expect(w.text()).toContain(anonymousText())
    expect(w.findComponent(AnonymousAvatar).exists()).toBe(true)
  })
})
