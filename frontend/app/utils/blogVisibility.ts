/**
 * ブログ記事の公開範囲の選択肢（CMP-261008-1704）。
 *
 * FOLLOWERS_ONLY を選べるのは「個人ブログ かつ 実名（作者専用 API の identity=REAL_NAME）」の記事だけ。
 * チーム・組織の記事と匿名名義（SOCIAL_PROFILE）の記事は BE が 400 CMS_035 で拒否するので、選択肢にも出さない。
 */
export const BLOG_VISIBILITY_FOLLOWERS_ONLY = 'FOLLOWERS_ONLY'

interface VisibilityContext {
  /** 個人ブログの記事か（チーム・組織の記事ではない）。 */
  isPersonal: boolean
  /** 作者専用 API が返す名義（REAL_NAME / SOCIAL_PROFILE）。不明なら null。 */
  identity: string | null | undefined
}

export function canSelectFollowersOnly(ctx: VisibilityContext): boolean {
  return ctx.isPersonal && ctx.identity === 'REAL_NAME'
}

/** 個人ブログの選択肢（並び順固定）。現在値が一覧に無ければ、値を保ったまま末尾に加える。 */
export function buildBlogVisibilityOptions(ctx: VisibilityContext & { current: string | null | undefined }): string[] {
  const options = canSelectFollowersOnly(ctx)
    ? ['PUBLIC', BLOG_VISIBILITY_FOLLOWERS_ONLY, 'PRIVATE']
    : ['PUBLIC', 'PRIVATE']
  if (ctx.current && !options.includes(ctx.current)) options.push(ctx.current)
  return options
}

/**
 * 読み込んだ公開範囲を画面に出す値へ直す（AC-47）。匿名名義の個人記事が FOLLOWERS_ONLY なら
 * 安全側の PRIVATE として扱い（広げない）、倒したことを返す。保存すると PRIVATE が書き込まれる。
 */
export function normalizeLoadedBlogVisibility(
  ctx: VisibilityContext & { visibility: string },
): { visibility: string, downgraded: boolean } {
  if (ctx.visibility === BLOG_VISIBILITY_FOLLOWERS_ONLY && ctx.isPersonal && ctx.identity === 'SOCIAL_PROFILE') {
    return { visibility: 'PRIVATE', downgraded: true }
  }
  return { visibility: ctx.visibility, downgraded: false }
}
