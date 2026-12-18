import { describe, expect, it } from 'vitest'
import { useBlogVisibilityDraft } from './useBlogVisibilityDraft'

// CMP-261008-1704 差し戻し: 公開範囲の「未保存の変更」の管理。
// 未変更なら visibility を送らない／匿名の FOLLOWERS_ONLY は PRIVATE を保存する／保存中の変更を取りこぼさない。

describe('useBlogVisibilityDraft', () => {
  it('未変更なら送信ボディに visibility を含めない', () => {
    const d = useBlogVisibilityDraft()
    d.load({ isPersonal: true, identity: 'REAL_NAME', visibility: 'PUBLIC' })
    expect(d.beginSave().body).toEqual({})
  })

  it('チーム・組織の記事は変更しても送らない', () => {
    const d = useBlogVisibilityDraft()
    d.load({ isPersonal: false, identity: 'REAL_NAME', visibility: 'MEMBERS_ONLY' })
    d.change('PRIVATE')
    expect(d.beginSave().body).toEqual({})
  })

  it('匿名の FOLLOWERS_ONLY は PRIVATE に倒し、保存で PRIVATE を送る', () => {
    const d = useBlogVisibilityDraft()
    d.load({ isPersonal: true, identity: 'SOCIAL_PROFILE', visibility: 'FOLLOWERS_ONLY' })
    expect(d.visibility.value).toBe('PRIVATE')
    expect(d.downgraded.value).toBe(true)
    const save = d.beginSave()
    expect(save.body).toEqual({ visibility: 'PRIVATE' })
    d.commit(save)
    expect(d.dirty.value).toBe(false)
    expect(d.downgraded.value).toBe(false)
  })

  it('保存中に変更した値は、先行する保存の成功で dirty を解除されない', () => {
    const d = useBlogVisibilityDraft()
    d.load({ isPersonal: true, identity: 'REAL_NAME', visibility: 'PUBLIC' })
    d.change('FOLLOWERS_ONLY')
    const first = d.beginSave()
    expect(first.body).toEqual({ visibility: 'FOLLOWERS_ONLY' })
    d.change('PRIVATE') // 保存中の変更
    d.commit(first)
    expect(d.dirty.value).toBe(true)
    expect(d.beginSave().body).toEqual({ visibility: 'PRIVATE' })
  })

  it('保存中に変更が無ければ commit で dirty を解除する', () => {
    const d = useBlogVisibilityDraft()
    d.load({ isPersonal: true, identity: 'REAL_NAME', visibility: 'PUBLIC' })
    d.change('PRIVATE')
    d.commit(d.beginSave())
    expect(d.dirty.value).toBe(false)
  })
})
