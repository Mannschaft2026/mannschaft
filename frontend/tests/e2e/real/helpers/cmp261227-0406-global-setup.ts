import { api, attackBody, EMAILS, login, must, ORG, saveSessions, stackedBody, TEAM, TOC_BODY, wideBody, writeWorld, type Session, type Who, type World } from './cmp261227-0406-world'

interface Seal { sealId: number }

export default async function globalSetup(): Promise<void> {
  const sessions: Record<string, Session> = {}
  for (const who of Object.keys(EMAILS) as Who[]) sessions[who] = await login(who)
  saveSessions(sessions)

  const run = Date.now().toString(36)
  const adminId = sessions.admin!.userId
  const world: World = {
    run, cleanup: [], posts: {}, previewToken: '', kb: { team: 0, org: 0 }, threads: { team: 0, org: 0, stack: 0, wide: 0 }, activity: 0,
    announcements: { blog: 0, bulletin: 0 }, circulation: 0, workflow: 0, sealIds: [], notes: [],
  }
  // 途中で失敗しても後始末できるように、作るたびに書き出す
  const created = (who: Who, label: string, url: string) => {
    world.cleanup.push({ who, label, url })
    writeWorld(world)
  }

  async function post(key: string, who: Who, scope: Record<string, string>, body: string, publish: boolean) {
    const slug = `c0406-${run}-${key}`
    const data = await must(who, 'POST', Object.keys(scope).length ? '/api/v1/blog/posts' : '/api/v1/users/me/blog/posts', {
      ...scope, title: `検査0406 ${key} ${run}`, slug, body, visibility: 'PUBLIC',
    })
    created(who, `blog ${key}`, Object.keys(scope).length ? `/api/v1/blog/posts/${data.id}` : `/api/v1/users/me/blog/posts/${data.id}`)
    if (publish) await must(who, 'PATCH', `/api/v1/blog/posts/${data.id}/publish`, { status: 'PUBLISHED' })
    world.posts[key] = { id: data.id, slug: data.content?.slug ?? slug }
    writeWorld(world)
    return data.id as number
  }

  // ダッシュボードの「最新」は後から作ったものが出るので、専用の本文は先に作る
  await post('stack', 'admin', { teamId: String(TEAM.id) }, stackedBody('印STACKBLOG'), true)
  await post('wide', 'admin', { teamId: String(TEAM.id) }, wideBody('印WIDEBLOG'), true)
  for (const [key, body] of [['stack', stackedBody('印STACKBBS')], ['wide', wideBody('印WIDEBBS')]] as const) {
    const thread = await must('teamMember', 'POST', `/api/v1/teams/${TEAM.id}/bulletin/threads`, {
      title: `検査0406掲示板 ${key} ${run}`, body, priority: 'INFO', readTrackingMode: 'COUNT_ONLY',
    })
    created('admin', `thread ${key}`, `/api/v1/teams/${TEAM.id}/bulletin/threads/${thread.id}`)
    world.threads[key] = thread.id
  }

  await post('team', 'admin', { teamId: String(TEAM.id) }, attackBody('印BLOGTEAM'), true)
  await post('org', 'admin', { organizationId: String(ORG.id) }, attackBody('印BLOGORG'), true)
  await post('toc', 'admin', { teamId: String(TEAM.id) }, TOC_BODY, true)
  const draft = await post('draft', 'admin', { teamId: String(TEAM.id) }, attackBody('印DRAFT'), false)
  world.previewToken = (await must('admin', 'POST', `/api/v1/blog/posts/${draft}/preview-token`)).previewToken
  try {
    await post('member', 'teamMember', {}, attackBody('印MEMBERDRAFT'), false)
  }
  catch (error) {
    world.notes.push(`一般 MEMBER の個人記事（編集プレビュー用）を作れない: ${String(error)}`)
  }

  for (const [key, who, scope, path] of [['team', 'admin', TEAM, 'teams'], ['org', 'admin', ORG, 'organizations']] as const) {
    const page = await must(who, 'POST', `/api/v1/${path}/${scope.id}/knowledge-base/pages`, {
      title: `検査0406KB ${key} ${run}`, slug: `c0406-${run}-${key}`, body: attackBody(`印KB${key}`), accessLevel: 'ALL_MEMBERS',
    })
    created(who, `kb ${key}`, `/api/v1/${path}/${scope.id}/knowledge-base/pages/${page.id}`)
    await must(who, 'PATCH', `/api/v1/${path}/${scope.id}/knowledge-base/pages/${page.id}/publish`)
    world.kb[key] = page.id
  }

  // 掲示板は一般 MEMBER が書く
  for (const [key, who, scope, path] of [['team', 'teamMember', TEAM, 'teams'], ['org', 'orgMember', ORG, 'organizations']] as const) {
    const thread = await must(who, 'POST', `/api/v1/${path}/${scope.id}/bulletin/threads`, {
      title: `検査0406掲示板 ${key} ${run}`, body: attackBody(`印BBS${key}`), priority: 'INFO', readTrackingMode: 'COUNT_ONLY',
    })
    created('admin', `thread ${key}`, `/api/v1/${path}/${scope.id}/bulletin/threads/${thread.id}`)
    world.threads[key] = thread.id
  }

  const activity = await must('admin', 'POST', `/api/v1/activities/draft?scope_type=TEAM&scope_id=${TEAM.id}`, {
    title: `検査0406活動 ${run}`, activityDate: new Date().toISOString().slice(0, 10), description: attackBody('印ACT'), visibility: 'MEMBERS_ONLY',
  })
  created('admin', 'activity', `/api/v1/activities/${activity.id}`)
  await must('admin', 'POST', `/api/v1/activities/${activity.id}/publish`)
  world.activity = activity.id

  for (const [key, sourceType, sourceId] of [['blog', 'BLOG_POST', world.posts.team!.id], ['bulletin', 'BULLETIN_THREAD', world.threads.team]] as const) {
    const feed = await must('admin', 'POST', `/api/v1/teams/${TEAM.id}/announcements`, { sourceType, sourceId })
    created('admin', `announcement ${key}`, `/api/v1/teams/${TEAM.id}/announcements/${feed.id}`)
    world.announcements[key] = feed.id
  }

  // 印影: BE が氏名から作る本物の SVG（細工 SVG は API からは作れない）
  const seals = await must<Seal[]>('admin', 'GET', `/api/v1/users/${adminId}/seals`)
  if (seals.length === 0) {
    for (const seal of await must<Seal[]>('admin', 'POST', `/api/v1/users/${adminId}/seals/regenerate`)) {
      created('admin', `seal ${seal.sealId}`, `/api/v1/users/${adminId}/seals/${seal.sealId}`)
      world.sealIds.push(seal.sealId)
    }
  }
  else {
    world.sealIds = seals.map(seal => seal.sealId)
  }

  try {
    const doc = await must('admin', 'POST', `/api/v1/teams/${TEAM.id}/circulations`, {
      title: `検査0406回覧 ${run}`, body: '検査用の回覧', circulationMode: 'SIMULTANEOUS', recipients: [{ userId: adminId, sortOrder: 1 }],
    })
    created('admin', 'circulation', `/api/v1/teams/${TEAM.id}/circulations/${doc.id}`)
    await must('admin', 'POST', `/api/v1/teams/${TEAM.id}/circulations/${doc.id}/activate`)
    world.circulation = doc.id
  }
  catch (error) {
    world.notes.push(`回覧を作れない: ${String(error)}`)
  }

  try {
    const template = await must('admin', 'POST', `/api/v1/teams/${TEAM.id}/workflow-templates`, {
      name: `検査0406承認 ${run}`, isSealRequired: true,
      steps: [{ stepOrder: 1, name: '承認', approvalType: 'ALL', approverType: 'USER', approverUserIds: JSON.stringify([adminId]) }],
    })
    created('admin', 'workflow template', `/api/v1/teams/${TEAM.id}/workflow-templates/${template.id}`)
    await api('admin', 'POST', `/api/v1/teams/${TEAM.id}/workflow-templates/${template.id}/activate`)
    const request = await must('admin', 'POST', `/api/v1/teams/${TEAM.id}/workflow-requests`, { templateId: template.id, title: `検査0406申請 ${run}` })
    created('admin', 'workflow request', `/api/v1/teams/${TEAM.id}/workflow-requests/${request.id}`)
    await must('admin', 'POST', `/api/v1/teams/${TEAM.id}/workflow-requests/${request.id}/submit`)
    world.workflow = request.id
  }
  catch (error) {
    world.notes.push(`ワークフローを作れない: ${String(error)}`)
  }
  writeWorld(world)
  if (world.notes.length) console.log(`[0406] 前提の一部が作れなかった:\n${world.notes.join('\n')}`)
}
