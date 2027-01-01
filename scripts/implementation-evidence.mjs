import {
  MASTER_APPROVED_CHECK_WAIVED,
  TASK_LIST_GATE_BODY_WAIVED,
  inferImplementationScope,
  isSameRepository,
  summarizeImplementationChecks,
  validateBaseFailureWaiversShape,
  validateEvidence,
  verifyBaseFailureWaivers,
  verifyMasterApprovedCheckWaivers,
  verifySupersededTaskListGateChecks,
  verifyTaskListGateBodyWaiver,
} from './completion-evidence.mjs';

function validTimestamp(value) {
  return typeof value === 'string' && value.trim() !== '' && !Number.isNaN(Date.parse(value));
}

function validateLists(checkRuns, statuses, files) {
  for (const check of checkRuns) {
    if (
      !check ||
      typeof check.name !== 'string' ||
      !check.name.trim() ||
      (check.started_at != null && !validTimestamp(check.started_at)) ||
      (check.completed_at != null && !validTimestamp(check.completed_at)) ||
      (check.conclusion != null && !validTimestamp(check.completed_at))
    ) {
      throw new Error('check run の名前または時刻が不正です');
    }
  }
  for (const status of statuses) {
    if (
      !status ||
      typeof status.context !== 'string' ||
      !status.context.trim() ||
      typeof status.state !== 'string' ||
      !status.state.trim() ||
      !validTimestamp(status.created_at)
    ) {
      throw new Error('status の名前、状態または時刻が不正です');
    }
  }
  const filenames = new Set();
  for (const file of files) {
    if (
      !file ||
      typeof file.filename !== 'string' ||
      !file.filename.trim() ||
      (file.previous_filename != null &&
        (typeof file.previous_filename !== 'string' || !file.previous_filename.trim())) ||
      (file.status === 'renamed' && !file.previous_filename)
    ) {
      throw new Error('変更ファイル名が欠落または不正です');
    }
    if (filenames.has(file.filename)) throw new Error('変更ファイル名が重複しています');
    filenames.add(file.filename);
  }
}

/** 実装PRの証拠候補を収集し、既存の証拠があれば公式検証器で照合する。 */
export async function inspectImplementation({ pr, cmpId, evidence, get, repository, fileExists }) {
  if (
    !Number.isSafeInteger(pr) ||
    pr < 1 ||
    typeof get !== 'function' ||
    !/^[^/]+\/[^/]+$/.test(repository ?? '') ||
    !/^CMP-(?:\d{6}-\d{4}|\d{3})$/.test(cmpId ?? '')
  )
    throw new Error('PR、CMP ID、repository、get が不正です');
  if (evidence !== undefined) {
    if (typeof fileExists !== 'function') throw new Error('証拠ファイルの存在確認が必要です');
    validateEvidence(evidence, cmpId, { repository, fileExists });
    if (evidence.implementation.pr !== pr) throw new Error('証拠JSONの実装PRが指定PRと一致しません');
  }
  const pull = await get(`/pulls/${pr}`);
  if (pull?.number !== pr || !isSameRepository(pull?.base?.repo?.full_name, repository))
    throw new Error('取得した実装PRまたはリポジトリが一致しません');
  if (!pull.merged_at || Number.isNaN(Date.parse(pull.merged_at)))
    throw new Error('実装PRは未マージかマージ時刻が不正です');
  const sha = pull.head?.sha;
  if (!/^[a-f\d]{40}$/i.test(sha ?? '')) throw new Error('実装PRのhead SHAが欠落または不正です');
  const [checksResponse, statuses, files, candidates] = await Promise.all([
    get(`/commits/${sha}/check-runs?filter=all&per_page=100`),
    get(`/commits/${sha}/statuses?per_page=100`),
    get(`/pulls/${pr}/files?per_page=100`),
    get(`/actions/runs?head_sha=${sha}&per_page=100`),
  ]);
  const checkRuns = checksResponse?.check_runs;
  if (!Array.isArray(checkRuns) || !Array.isArray(statuses) || !Array.isArray(files) || !Array.isArray(candidates))
    throw new Error('GitHubの一覧取得結果が不正です');
  if (!Number.isSafeInteger(pull.changed_files) || files.length !== pull.changed_files)
    throw new Error('実装PRの変更ファイル一覧が不完全です');
  validateLists(checkRuns, statuses, files);
  const scope = inferImplementationScope(files);
  const getRun = (id) => get(`/actions/runs/${id}`);
  const listJobs = (id) => get(`/actions/runs/${id}/jobs?filter=latest&per_page=100`);
  let waivedFailures = [];
  const waivers = evidence?.implementation?.baseFailureWaivers;
  if (waivers !== undefined) {
    validateBaseFailureWaiversShape(waivers, cmpId);
    const runs = {};
    const pulls = {};
    for (const waiver of waivers) {
      for (const id of [waiver.failedRunId, ...waiver.baseEvidenceRunIds]) {
        if (runs[id]) continue;
        const [run, jobs] = await Promise.all([getRun(id), listJobs(id)]);
        if (!Array.isArray(jobs)) throw new Error(`run ${id} のジョブ一覧が不正です`);
        runs[id] = {
          id: run.id,
          repository: run.repository?.full_name,
          workflowId: run.workflow_id,
          headSha: run.head_sha,
          headBranch: run.head_branch,
          event: run.event,
          status: run.status,
          conclusion: run.conclusion,
          createdAt: run.created_at,
          startedAt: run.run_started_at,
          checkSuiteId: run.check_suite_id,
          pullRequests: (run.pull_requests || []).map((item) => item.number),
          jobs: jobs.map((job) => ({
            name: job.name,
            conclusion: job.conclusion,
            steps: (job.steps || []).map((step) => ({ name: step.name, conclusion: step.conclusion })),
          })),
        };
      }
      if (!pulls[waiver.fixPr]) {
        const fix = await get(`/pulls/${waiver.fixPr}`);
        pulls[waiver.fixPr] = {
          number: fix.number,
          repository: fix.base?.repo?.full_name,
          merged: Boolean(fix.merged_at),
          mergedAt: fix.merged_at,
        };
      }
    }
    waivedFailures = verifyBaseFailureWaivers({
      waivers,
      repository,
      implementation: { pr, sha, headBranch: pull.head.ref, mergedAt: pull.merged_at },
      runs,
      pulls,
    });
  }
  const supersededTaskListGateChecks = await verifySupersededTaskListGateChecks({
    checkRuns,
    repository,
    prNumber: pr,
    headSha: sha,
    mergedAt: pull.merged_at,
    getRun,
    listJobs,
  });
  let waivedTaskListGateFailure = null;
  const gateWaiver = evidence?.implementation?.taskListGateBodyWaiver;
  if (gateWaiver !== undefined) {
    waivedTaskListGateFailure = await verifyTaskListGateBodyWaiver({
      waiver: gateWaiver,
      checkRuns,
      statuses,
      repository,
      prNumber: pr,
      headSha: sha,
      mergedAt: pull.merged_at,
      getRun,
      listJobs,
      listAnnotations: (id) => get(`/check-runs/${id}/annotations?per_page=100`),
    });
  }
  let masterApprovedCheckWaivers = [];
  const masterWaivers = evidence?.implementation?.masterApprovedCheckWaivers;
  if (masterWaivers !== undefined) {
    masterApprovedCheckWaivers = await verifyMasterApprovedCheckWaivers({
      waivers: masterWaivers,
      checkRuns,
      repository,
      prNumber: pr,
      headSha: sha,
      mergedAt: pull.merged_at,
      implementationMergeSha: pull.merge_commit_sha,
      getRun,
      listJobs,
      getPull: (number) => get(`/pulls/${number}`),
      compareCommits: (baseRef, headRef) => get(`/compare/${baseRef}...${headRef}`),
    });
  }
  const checks = summarizeImplementationChecks({
    checkRuns,
    statuses,
    mergedAt: pull.merged_at,
    waivedFailures,
    supersededTaskListGateChecks,
    waivedTaskListGateFailure,
    masterApprovedCheckWaivers,
  });
  if (
    !checks.includes('success') ||
    checks.some(
      (result) =>
        ![
          'success',
          'skipped',
          'neutral',
          ...(waivers ? ['waived'] : []),
          ...(gateWaiver ? [TASK_LIST_GATE_BODY_WAIVED] : []),
          ...(masterWaivers ? [MASTER_APPROVED_CHECK_WAIVED] : []),
        ].includes(result),
    )
  )
    throw new Error('実装PRのチェックに失敗・未完了があるか成功チェックがありません');
  const ciCandidates = candidates
    .filter(
      (run) =>
        Number.isSafeInteger(run?.id) &&
        run.id > 0 &&
        run.head_sha === sha &&
        run.status === 'completed' &&
        run.conclusion === 'success' &&
        isSameRepository(run.repository?.full_name, repository),
    )
    .map((run) => ({
      runId: run.id,
      name: run.name,
      conclusion: run.conclusion,
      sha: run.head_sha,
      url: run.html_url,
    }));
  if (!ciCandidates.length) throw new Error('実装SHAの成功CI runがありません');
  if (evidence !== undefined) {
    const runs = {};
    for (const { runId } of evidence.ci) {
      if (runs[runId]) continue;
      const run = await getRun(runId);
      if (run.id !== runId) throw new Error(`CI run ${runId} のIDが一致しません`);
      runs[runId] = { repository: run.repository?.full_name, sha: run.head_sha, conclusion: run.conclusion };
    }
    validateEvidence(evidence, cmpId, {
      repository,
      fileExists,
      implementation: {
        repository: pull.base.repo.full_name,
        merged: true,
        sha,
        checks,
        files,
        waivedTaskListGateFailure,
        masterApprovedCheckWaivers,
      },
      runs,
    });
  }
  return {
    pr,
    merged: true,
    headSha: sha,
    mergedAt: pull.merged_at,
    checks,
    scope,
    ciCandidates,
    evidenceValidated: evidence !== undefined,
  };
}
