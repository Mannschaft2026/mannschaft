import fs from 'node:fs';
import vm from 'node:vm';
import { fileURLToPath } from 'node:url';
import { extractRows, fsLedgerReader, ledgerText, readLedger, splitTableRow } from '../../scripts/task-list-ledger.mjs';

const prototypeDirectory = new URL('./', import.meta.url);

// 気づき箱の状態ファイル（insight-status.js）の検証（CMP-261124-2306）。data.js 系の検査とは独立しているため最初に実行する。
{
  const optionIndex = process.argv.indexOf('--insight-status');
  const statusUrl = optionIndex >= 0 && process.argv[optionIndex + 1]
    ? new URL(process.argv[optionIndex + 1], `file://${process.cwd()}/`)
    : new URL('insight-status.js', prototypeDirectory);
  const coreContext = { window: {} };
  vm.runInNewContext(fs.readFileSync(new URL('insight-status-core.js', prototypeDirectory), 'utf8'), coreContext, { filename: 'insight-status-core.js' });
  const statusCore = coreContext.window.InsightStatusCore;
  if (!statusCore) throw new Error('insight-status-core.js が window.InsightStatusCore を公開していません');
  let statusFileText;
  try {
    statusFileText = fs.readFileSync(statusUrl, 'utf8');
  } catch (error) {
    console.error(`insight-status: 状態ファイルを読めません: ${error.message}`);
    process.exit(1);
  }
  const statusContext = { window: {} };
  try {
    vm.runInNewContext(statusFileText, statusContext, { filename: 'insight-status.js' });
  } catch (error) {
    console.error(`insight-status: 状態ファイルを評価できません: ${error.message}`);
    process.exit(1);
  }
  const statusFile = statusContext.window.BETA_INSIGHT_STATUS;
  if (statusFile === undefined) {
    console.error('insight-status: window.BETA_INSIGHT_STATUS が定義されていません');
    process.exit(1);
  }
  const statusResult = statusCore.validateStatusFile(JSON.parse(JSON.stringify(statusFile)));
  if (statusResult.warnings.length) {
    console.error(`insight-status: 状態ファイルに不正があります（${statusResult.warnings.length}件）`);
    for (const warning of statusResult.warnings) console.error(`insight-status:   ${warning.key}: ${warning.reason}`);
    process.exit(1);
  }
  console.log(`insight-status.js: OK（${Object.keys(statusResult.items).length}件）`);
}

const dataSource = fs.readFileSync(new URL('beta-inventory-board-data.js', prototypeDirectory), 'utf8');
const html = fs.readFileSync(new URL('beta-inventory-board.html', prototypeDirectory), 'utf8');
// 台帳は両配置（旧: docs/task-list.md / 新: 索引＋docs/task-list/*.md。CMP-261124-1222）を readLedger で読み、全ファイルを連結して行単位で照合する。
const taskList = ledgerText(await readLedger(fsLedgerReader(fileURLToPath(new URL('../../', prototypeDirectory)))));
const b0PlanSource = JSON.parse(fs.readFileSync(new URL('beta-inventory-board-b0-alicization.json', prototypeDirectory), 'utf8'));
const b0Coverage = JSON.parse(fs.readFileSync(new URL('beta-inventory-board-b0-coverage.json', prototypeDirectory), 'utf8'));
const context = { window: {} };
vm.runInNewContext(dataSource, context, { filename: 'beta-inventory-board-data.js' });

const data = context.window.BETA_INVENTORY_DATA;
if (!data?.verification?.passed) throw new Error('正本データの検算が完了していません。');
if (data.features.length !== data.sourceCounts.features) throw new Error('機能件数が一致しません。');
if (!Array.isArray(data.capabilities) || data.capabilities.length <= data.features.length) throw new Error('能力単位の表示データが親43件から展開されていません');
if (data.sourceCounts.features !== data.verification.raw.features) throw new Error('正本親feature件数の集計がraw件数と一致しません');
if (data.sourceCounts.capabilities !== data.capabilities.length) throw new Error('能力件数の集計が不一致です');
if (new Set(data.capabilities.map((item) => item.key)).size !== data.capabilities.length) throw new Error('能力keyが重複しています');
const parentKeys = new Set(data.features.map((item) => item.key));
if (data.capabilities.some((item) => !parentKeys.has(item.parentFeatureKey))) throw new Error('能力の親feature_keyが正本にありません');
const splitParents = new Set(data.capabilities.filter((item) => item.isCapability).map((item) => item.parentFeatureKey));
for (const parent of ['account-settings', 'auth', 'organization-manage', 'organization-members', 'notification-inbox', 'pointcard', 'tournament', 'facility', 'corkboard', 'property-repairplan', 'weather-health', 'billing-payment', 'shift', 'skill-resume', 'succession-proxy', 'translation-search', 'todo-memo', 'promotion', 'workflow-forms', 'family-care', 'moderation-incident', 'webhook-sync', 'gamification', 'team-create', 'team-invite', 'team-admin', 'team-modules', 'village-join', 'village-members', 'village-events', 'survey']) {
  if (!splitParents.has(parent)) throw new Error(`複合親が未分割です: ${parent}`);
}
if (data.campaigns.length !== data.sourceCounts.campaigns) throw new Error('CMP件数が一致しません。');
if (new Set(data.features.map((feature) => feature.key)).size !== data.features.length) throw new Error('feature_keyが重複しています。');
if (new Set(data.campaigns.map((campaign) => campaign.id)).size !== data.campaigns.length) throw new Error('CMP IDが重複しています。');

const sourceRefs = new Map();
for (const line of taskList.split(/\r?\n/)) {
  const match = line.match(/^\|\s*(CMP(?:-|$).*?)\s*\|/);
  if (!match) continue;
  const referenceLine = line.replace(/\[[^\]\n]*\]\(https:\/\/github\.com\/[^/\s)]+\/[^/\s)]+\/actions\/runs\/\d+\)/g, '');
  sourceRefs.set(match[1], [...new Set([...referenceLine.matchAll(/(?<![A-Za-z0-9])#(\d+)/g)].map((item) => Number(item[1])).filter((number) => number >= 100))].sort((a, b) => a - b));
}
if (sourceRefs.size !== data.campaigns.length) throw new Error('CMP正本行数と参照抽出数が一致しません');
// 参照番号が同じでも、更新された状態やセル内のエスケープによる列ずれを検出する。
const sourceRows = new Map(extractRows(taskList, 'docs/task-list.md').map(({ id, line }) =>
  [id, splitTableRow(line).slice(1, -1).map(cell => cell.trim())]));
for (const campaign of data.campaigns) {
  const cells = sourceRows.get(campaign.id);
  if (cells?.length !== 7) throw new Error(`CMP正本の7列を取得できません: ${campaign.id}`);
  const [, title, status, prerequisite, acceptance, evidence, refs] = cells;
  const fields = {
    title, statusLabel: status || '未設定', blocker: prerequisite || '未設定',
    acceptance: acceptance ? [acceptance] : [], prs: [evidence || '未設定'], refs: refs ? [refs] : [],
  };
  for (const [field, value] of Object.entries(fields)) {
    if (JSON.stringify(campaign[field]) !== JSON.stringify(value)) {
      throw new Error(`CMP正本と表示内容が不一致です: ${campaign.id} / ${field}`);
    }
  }
  const expected = sourceRefs.get(campaign.id);
  if (!expected || JSON.stringify(expected) !== JSON.stringify(campaign.githubRefs || [])) throw new Error(`CMPのGitHub参照が不一致です: ${campaign.id}`);
}
const github = data.githubSync || {};
const expectedGithubNumbers = [...new Set([...sourceRefs.values()].flat())].sort((a, b) => a - b).map(String);
const actualGithubNumbers = Object.keys(github.items || {}).sort((a, b) => Number(a) - Number(b));
// 同期失敗時は外部APIの古いスナップショットを保持する。成功扱いでの不一致だけを回帰として検出する。
if (github.status === 'synced' && github.lastAttempt?.status !== 'error' && JSON.stringify(actualGithubNumbers) !== JSON.stringify(expectedGithubNumbers)) throw new Error('GitHubスナップショットの参照集合が正本と不一致です');
const allowedGithubKinds = new Set(['issue', 'pull_request', 'missing', 'unsynced']);
const allowedCiStatuses = new Set(['success', 'failure', 'pending', 'empty', 'unavailable']);
for (const item of Object.values(github.items || {})) {
  if (!allowedGithubKinds.has(item.kind)) throw new Error(`GitHub区分が不正です: ${item.kind}`);
  if (!['open', 'closed', 'merged', '', 'unknown'].includes(item.state)) throw new Error(`GitHub stateが不正です: ${item.state}`);
  if (item.kind === 'pull_request' && !allowedCiStatuses.has(item.ci?.status)) throw new Error(`PRのCI状態が不正です: #${item.number}`);
}
if (github.status === 'synced' && !github.synchronizedAt) throw new Error('同期済みなのに同期時刻がありません');

const gateItems = data.gateFoundation;
if (!Array.isArray(gateItems) || gateItems.length === 0) throw new Error('Gate overlayが空です。');
if (new Set(gateItems.map((item) => item.id)).size !== gateItems.length) throw new Error('Gate IDが重複しています。');
const allowedGateStatuses = new Set(['done', 'working', 'blocked', 'unknown']);
const allowedGateDecisionStatuses = new Set(['proposed', 'confirmed']);
for (const item of gateItems) {
  if (!item.id || !item.title || !item.detail || !Array.isArray(item.sourceRefs) || item.sourceRefs.length === 0) {
    throw new Error(`Gateの根拠または表示項目がありません: ${item.id}`);
  }
  if (!allowedGateStatuses.has(item.status)) throw new Error(`Gate statusが不正です: ${item.id}`);
  if (!allowedGateDecisionStatuses.has(item.decisionStatus)) throw new Error(`Gate decisionStatusが不正です: ${item.id}`);
  if (item.status !== 'unknown' && (!Array.isArray(item.evidence) || item.evidence.length === 0)) {
    throw new Error(`Gateの判定にevidenceがありません: ${item.id}`);
  }
}

const decisions = data.decisions;
if (!decisions || Object.keys(decisions.features || {}).length !== data.features.length) throw new Error('Phase 2分類が43機能と一致しません');
if (decisions.capabilityOverrides && Object.keys(decisions.capabilityOverrides).some((key) => !data.capabilities.some((item) => item.key === key))) throw new Error('capabilityOverridesに存在しない能力keyがあります');
if (Object.keys(decisions.capabilities || {}).length !== data.capabilities.length) throw new Error('能力単位のPhase 2分類が表示能力と一致しません');
const allowedStages = new Set(['B0', 'B1', 'B2', 'B3', 'B4']);
const allowedAudiences = new Set(['soccer', 'alumni', 'both']);
const allowedPriorities = new Set(['must', 'should', 'could', 'defer']);
const allowedDecisionStatuses = new Set(['proposed', 'confirmed']);
for (const feature of data.features) {
  const decision = decisions.features[feature.key];
  if (!decision) throw new Error(`Phase 2分類なし: ${feature.key}`);
  if (!allowedStages.has(decision.stage) || !allowedAudiences.has(decision.audience) || !allowedPriorities.has(decision.priority)) throw new Error(`Phase 2分類の許可値不正: ${feature.key}`);
  if (!allowedDecisionStatuses.has(decision.decisionStatus || decisions.decisionStatusDefault) || !decision.reason) throw new Error(`Phase 2分類の根拠または状態なし: ${feature.key}`);
}
for (const capability of data.capabilities) {
  const decision = decisions.capabilities[capability.key];
  if (!decision || !['proposed', 'confirmed'].includes(decision.decisionStatus) || !decision.reason) throw new Error(`能力単位のdecisionがありません: ${capability.key}`);
  if (capability.isCapability && (!capability.parentFeatureKey || !capability.statusSource.includes('子能力未実測'))) throw new Error(`親由来状態の明示がありません: ${capability.key}`);
}

const b0Plan = data.b0Alicization;
const strategy = b0Plan?.autonomousTestStrategy;
if (!strategy || strategy.coordinatorCount !== 1 || strategy.personaCount !== 20) throw new Error('B0自律テスト戦略の統括数・人数が不正です');
if (JSON.stringify(strategy.stages?.map((stage) => [stage.id, stage.personas])) !== JSON.stringify([['Phase3C', 3], ['Phase3D', 5], ['Phase3E', 10], ['Phase3F', 20], ['Phase3G', 20]])) throw new Error('B0自律テスト戦略の人数段階が不正です');
if (!Array.isArray(strategy.personas) || strategy.personas.length !== 20 || new Set(strategy.personas.map((persona) => persona.id)).size !== 20) throw new Error('B0自律テスト戦略のpersonaが20人一意ではありません');
const personaFields = ['age', 'itProficiency', 'adhdTendency', 'useCase', 'role', 'permission', 'membership', 'notificationResponse', 'usagePattern', 'relationships', 'history', 'account', 'browserContext'];
for (const persona of strategy.personas) if (!persona.id || personaFields.some((field) => persona[field] === undefined || persona[field] === '')) throw new Error(`B0 persona項目不足: ${persona.id}`);
const personaIds = new Set(strategy.personas.map((persona) => persona.id));
const journeyIds = new Set((b0Plan.journeys || []).map((journey) => journey.id));
function validateRunOverlay(overlay) {
  const residentRegistration = overlay?.registrationSource === 'actual-resident-artifacts';
  let overlayPersonas;
  let overlayJourneys;
  if (residentRegistration) {
    if (overlay.trusted !== false || overlay.status !== 'observed-unverified' || !overlay.runId || !overlay.environment?.sourceHead) throw new Error('住民観測の未検証状態・runId・sourceが不足しています');
    const personas = overlay.personas || [];
    const journeys = overlay.journeys || [];
    overlayPersonas = new Map(personas.map((persona) => [persona.id, persona]));
    overlayJourneys = new Map(journeys.map((journey) => [journey.id, journey]));
    if (!personas.length || overlayPersonas.size !== personas.length || !journeys.length || overlayJourneys.size !== journeys.length) throw new Error('住民観測のpersona/journey宣言が空または重複しています');
    for (const persona of personas) {
      if (!persona.id || !persona.personaArchetype || !persona.runId || !persona.sourceHead || !persona.evidencePath) throw new Error('住民personaの軸・runId・source・証拠が不足しています');
    }
    for (const journey of journeys) {
      const persona = overlayPersonas.get(journey.personaId);
      if (!journey.id || !persona || !journey.purpose || !journey.runId || !journey.sourceHead || !journey.evidencePath || journey.runId !== persona.runId || journey.sourceHead !== persona.sourceHead) throw new Error('住民journeyの宣言・目的・runId・source・証拠が不整合です');
    }
  }
  for (const insight of overlay?.insights || []) {
    if (!insight.id || !insight.featureKey || !insight.title || !insight.detail) throw new Error('B0気づきの必須項目が不足しています');
    if (insight.urgency && !['urgent', 'normal', 'when-free'].includes(insight.urgency)) throw new Error(`B0気づきの対応タイミングが不正です: ${insight.id}`);
    if (residentRegistration) {
      const persona = overlayPersonas.get(insight.personaId);
      const journey = overlayJourneys.get(insight.journeyId);
      if (!persona || !journey || journey.personaId !== persona.id || insight.personaArchetype !== persona.personaArchetype || insight.originalRunId !== journey.runId || !insight.evidencePath || insight.status !== 'observed-unverified') throw new Error(`住民気づきのpersona/journey・軸・runId・証拠が不整合です: ${insight.id}`);
      continue;
    }
    if (insight.personaId && !personaIds.has(insight.personaId)) throw new Error(`B0気づきのpersonaが未定義です: ${insight.personaId}`);
    if (!journeyIds.has(insight.journeyId)) throw new Error(`B0気づきのjourneyが未定義です: ${insight.journeyId}`);
  }
}
validateRunOverlay(data.b0RunOverlay);
if (process.argv.includes('--self-test-overlay')) {
  if (data.b0RunOverlay?.registrationSource !== 'actual-resident-artifacts') throw new Error('自己検証には実住民の宣言overlayが必要です');
  const emptyInsights = structuredClone(data.b0RunOverlay);
  emptyInsights.insights = [];
  validateRunOverlay(emptyInsights);
  // 合成insightは自己検証用cloneだけに置き、実観測・生成データを変更しない。
  const baseline = structuredClone(data.b0RunOverlay);
  const journey = baseline.journeys[0];
  const persona = baseline.personas.find((item) => item.id === journey.personaId);
  baseline.insights = [{
    id: 'self-test-insight',
    featureKey: data.features[0].key,
    title: '自己検証専用',
    detail: '宣言済みpersonaとjourneyを使う検証用insight',
    personaId: persona.id,
    journeyId: journey.id,
    personaArchetype: persona.personaArchetype,
    originalRunId: journey.runId,
    evidencePath: journey.evidencePath,
    status: 'observed-unverified',
  }];
  validateRunOverlay(baseline);
  const multiRun = structuredClone(baseline);
  multiRun.personas = ['a', 'b'].map((suffix) => ({
    ...persona,
    id: `self-test-persona-${suffix}`,
    runId: `self-test-run-${suffix}`,
    sourceHead: suffix.repeat(40),
  }));
  multiRun.journeys = multiRun.personas.map((item) => ({
    ...journey,
    id: `self-test-journey-${item.id}`,
    personaId: item.id,
    runId: item.runId,
    sourceHead: item.sourceHead,
  }));
  multiRun.insights = multiRun.journeys.map((item) => ({
    ...baseline.insights[0],
    id: `self-test-insight-${item.id}`,
    personaId: item.personaId,
    journeyId: item.id,
    originalRunId: item.runId,
  }));
  validateRunOverlay(multiRun);
  const mutations = [
    (overlay) => { overlay.insights[0].personaId = 'undeclared-persona'; },
    (overlay) => { overlay.insights[0].journeyId = 'undeclared-journey'; },
    (overlay) => { overlay.personas[0].personaArchetype = ''; },
    (overlay) => { overlay.journeys[0].runId = ''; },
    (overlay) => { overlay.environment.sourceHead = ''; },
    (overlay) => { overlay.insights[0].evidencePath = ''; },
    (overlay) => { overlay.personas.push({ ...overlay.personas[0] }); },
    (overlay) => { overlay.trusted = true; },
    (overlay) => { overlay.journeys[0].sourceHead = 'mismatched-persona-head'; },
    (overlay) => { overlay.insights[0].originalRunId = 'mismatched-journey-run'; },
  ];
  for (const mutate of mutations) {
    const invalid = structuredClone(baseline);
    mutate(invalid);
    let rejected = false;
    try { validateRunOverlay(invalid); } catch { rejected = true; }
    if (!rejected) throw new Error('住民overlayの不正な宣言を拒否できませんでした');
  }
  console.log(JSON.stringify({ residentOverlayAccepted: true, emptyInsightsAccepted: true, syntheticBaselineAccepted: true, multipleSourceHeadsAndRunsAccepted: true, invalidOverlaysRejected: mutations.length }));
}
if (!Array.isArray(strategy.timeline) || strategy.timeline.length < 6 || !Array.isArray(strategy.evidence) || strategy.evidence.length < 4) throw new Error('B0自律テスト戦略の時間軸・証拠定義が不足しています');
if (strategy.safety?.database !== '開発DB限定' || strategy.safety?.externalSending !== false || strategy.safety?.cookies !== 'personaごとに分離' || !String(strategy.safety?.passCriteria || '').includes('0件・全skip・途中停止は非合格')) throw new Error('B0自律テスト戦略の安全条件が不正です');
if (JSON.stringify(b0Plan) !== JSON.stringify(b0PlanSource)) throw new Error('B0アリシゼーション計画と生成データが不一致です');
if (JSON.stringify(data.b0Coverage) !== JSON.stringify(b0Coverage)) throw new Error('B0カバレッジmanifestと生成データが不一致です');
if (JSON.stringify(Object.keys(b0Coverage.journeys || {}).sort()) !== JSON.stringify((b0Plan.journeys || []).map((journey) => journey.id).sort())) throw new Error('B0 coverage journey ID集合が計画と一致しません');
for (const journey of b0Plan.journeys || []) {
  const coverage = b0Coverage.journeys?.[journey.id];
  if (!coverage || !['covered', 'partial', 'missing'].includes(coverage.coverageStatus)) throw new Error(`B0 coverageStatusが不正です: ${journey.id}`);
  if (!Array.isArray(coverage.specPaths) || new Set(coverage.specPaths).size !== coverage.specPaths.length) throw new Error(`B0 specPathsが配列または一意ではありません: ${journey.id}`);
  if (['covered', 'partial'].includes(coverage.coverageStatus) && coverage.specPaths.length === 0) throw new Error(`B0カバレッジにspecがありません: ${journey.id}`);
  for (const specPath of coverage.specPaths || []) if (!fs.existsSync(new URL(`../../${specPath}`, import.meta.url))) throw new Error(`B0 spec参照が存在しません: ${journey.id} / ${specPath}`);
  if (journey.status === 'passed' && coverage.coverageStatus !== 'covered') throw new Error(`未カバレッジのB0 journeyをpassedにできません: ${journey.id}`);
}
if (!b0Plan || b0Plan.stage !== 'B0' || b0Plan.status !== 'planned') throw new Error('B0アリシゼーション計画が未定義または未実測状態でありません');
const b0CapabilityKeys = new Set(data.capabilities.map((capability) => capability.key));
for (const journey of b0Plan.journeys || []) {
  if (!['planned', 'runnable', 'running', 'passed', 'failed'].includes(journey.status)) throw new Error(`B0 journey状態が不正です: ${journey.id}`);
  if ((journey.capabilities || []).some((key) => !b0CapabilityKeys.has(key))) throw new Error(`B0 journeyの能力keyが未分割です: ${journey.id}`);
  for (const key of journey.capabilities || []) {
    const decision = decisions.capabilities[key];
    if (!decision || decision.stage !== 'B0' || !['must', 'should'].includes(decision.priority)) throw new Error(`B0 journey能力がB0/must|shouldではありません: ${journey.id} / ${key}`);
  }
}
if (!b0CapabilityKeys.has('village-events-attendance-response') || !b0CapabilityKeys.has('village-events-attendance-summary')) throw new Error('出欠回答・集計の分割能力がありません');
if (!b0CapabilityKeys.has('survey-response') || !b0CapabilityKeys.has('survey-results')) throw new Error('アンケート回答・結果の分割能力がありません');
if ((b0Plan.journeys || []).some((journey) => (journey.capabilities || []).includes('reservation'))) throw new Error('予約を出欠journeyに含めています');
for (const key of ['timeline-post', 'timeline-view', 'timeline-sharing', 'notification-inbox-notification-delivery', 'notification-inbox-inbox', 'todo-memo-todo-create', 'todo-memo-todo-share', 'todo-memo-memo-quick-create', 'todo-memo-memo-view', 'village-events-calendar-view', 'village-events-calendar-sharing-level', 'village-events-calendar-visibility-boundary']) {
  if (!b0CapabilityKeys.has(key)) throw new Error(`B0共有機能の能力がありません: ${key}`);
  const decision = decisions.capabilities[key];
  if (!decision || decision.stage !== 'B0' || !['must', 'should'].includes(decision.priority) || !['proposed', 'confirmed'].includes(decision.decisionStatus || decisions.decisionStatusDefault) || !decision.reason) throw new Error(`B0共有機能の判断がB0/must|should/reason非空ではありません: ${key}`);
  if (!(b0Plan.journeys || []).some((journey) => (journey.capabilities || []).includes(key))) throw new Error(`B0 journeyに共有機能がありません: ${key}`);
}
if ((b0Plan.journeys || []).some((journey) => (journey.capabilities || []).some((key) => key.startsWith('village-events-calendar-') && key.includes('attendance')))) throw new Error('カレンダー能力に出欠能力を混在させないでください');
const allowedStatuses = new Set(['blocked', 'unknown', 'incomplete', 'verifying', 'ready']);
for (const [key, decision] of Object.entries(decisions.features || {}).concat(Object.entries(decisions.capabilityOverrides || {}))) {
  if (decision.decisionStatus === 'confirmed') {
    if (decision.confirmedBy !== 'user' || !decision.confirmedAt || Number.isNaN(Date.parse(decision.confirmedAt)) || !decision.confirmationNote?.trim()) {
      throw new Error(`confirmed判断にはconfirmedBy=user、confirmedAt、confirmationNoteが必要です: ${key}`);
    }
  }
}
if (data.features.some((feature) => !allowedStatuses.has(feature.status))) throw new Error('公式5状態以外の機能があります。');
for (const feature of data.features) {
  for (const [axis, verification] of Object.entries(feature.verification || {})) {
    if (!Array.isArray(verification.evidence) || verification.evidence.some((item) => typeof item !== 'string' || !item.trim())) {
      throw new Error(`検証証拠が文字列配列ではありません: ${feature.key} / ${axis}`);
    }
    if (verification.evidence.some((item) => /["']\s*,\s*["']/.test(item))) {
      throw new Error(`複数の検証証拠が1要素へ連結されています: ${feature.key} / ${axis}`);
    }
  }
}

const campaignTagByStatus = { blocked: '停止中', working: '進行中', done: '完了', 'not-started': '未着手', 'on-hold': '保留', unknown: '未整理' };
if (data.campaigns.some((campaign) => campaign.tags?.length !== 1 || campaign.tags[0] !== campaignTagByStatus[campaign.status])) {
  throw new Error('CMPの進捗タグと正規化状態が一致しません。');
}
for (const campaign of data.campaigns) {
  const sourceStatus = campaign.statusLabel.replaceAll('**', '').trim().replace(/^P[1-5]\s+/, '');
  const expectedStatus = sourceStatus.startsWith('未着手') ? 'not-started'
    : sourceStatus.startsWith('保留') ? 'on-hold' : null;
  if (expectedStatus && campaign.status !== expectedStatus) {
    throw new Error(`CMPの未着手・保留が正本から独立分類されていません: ${campaign.id}`);
  }
  if (['not-started', 'on-hold'].includes(campaign.status) && campaign.status !== expectedStatus) {
    throw new Error(`CMPの下位作業や曖昧な状態を未着手・保留へ誤分類しています: ${campaign.id}`);
  }
}

const inlineScripts = [...html.matchAll(/<script(?:\s[^>]*)?>([\s\S]*?)<\/script>/g)]
  .map((match) => match[1])
  .filter((source) => source.trim());
inlineScripts.forEach((source) => new Function(source));

for (const requiredUiSource of [
  "localStorage.getItem('mannschaft-beta-inventory-theme')",
  'localStorage.setItem(THEME_STORAGE_KEY',
  'id="insightSource"',
  'id="insightPersona"',
  'id="insightFeatureDetail"',
  'id="insightUrgency"',
  'insightUrgencyDetails',
  'registrationSource',
  'syncAlicizationInsights',
  'data-insight-source="self"',
  'data-insight-source="alicization"',
  'selectedInsightSource',
  'personaArchetype',
  'journeyId',
  'runId',
  'id="exportInsightStatus"',
  'id="insightStatusWarnings"',
  'InsightStatusCore',
  'insight-status.js',
  'insight-status-core.js',
  '修正中'
]) {
  if (!html.includes(requiredUiSource)) throw new Error(`テーマ・気づき統合UIの必須要素がありません: ${requiredUiSource}`);
}

for (const label of ['不備あり', '未棚卸', '実装未完', '検証中', 'β準備完了']) {
  if (!html.includes(label)) throw new Error(`5状態レーンが不足しています: ${label}`);
}

console.log(JSON.stringify({
  features: data.features.length,
  campaigns: data.campaigns.length,
  core: data.features.filter((feature) => feature.classification === 'core').length,
  noncore: data.features.filter((feature) => feature.classification === 'noncore').length,
  blockers: data.sourceCounts.blockers,
  coreStatus: data.sourceCounts.coreStatus,
}, null, 2));
