import assert from 'node:assert/strict';
import { createHash } from 'node:crypto';
import { appendFileSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';

const env = process.env;
const { bindRelease, requireArtifact, mavenCentralV1 } = await import(env.SDK_PUBLISHER_API);
const { api, validateRequest, openRelease, markPrepared, plan: approvedPlan, verifyMerge, receipt } = bindRelease({
  repository: 'amplitude/experiment-android-client', repositoryId: 370462801, branch: 'main',
});
const { MODE, SOURCE_SHA, REVISION, RELEASE_PR, PREPARE_RUN_ID, RECEIPT_RUN_ID,
  GITHUB_RUN_ID, VERSION, SIGNED_ID, DIGEST } = env;
const id = /^[1-9]\d{0,14}$/, sha = /^(?!0{40}$)[a-f0-9]{40}$/;
const stable = /^\d+\.\d+\.\d+$/;
const output = (key, value) => appendFileSync(env.GITHUB_OUTPUT, key + '=' + value + '\n');
const digest = text => createHash('sha256').update(text).digest('hex');
const central = () => mavenCentralV1({ version: VERSION, components: ['experiment-android-client:aar'],
  sources: false, publishingType: 'USER_MANAGED' });

async function request() {
  await validateRequest();
  if (MODE === 'dry-run' || MODE === 'prepare') {
    assert(!RELEASE_PR && !PREPARE_RUN_ID && !RECEIPT_RUN_ID);
    assert(SOURCE_SHA === REVISION);
    return;
  }
  assert(!SOURCE_SHA && id.test(RELEASE_PR) && id.test(PREPARE_RUN_ID));
  let plan;
  if (MODE === 'recover') {
    assert(id.test(RECEIPT_RUN_ID));
    const receipt = await loadReceipt();
    plan = receipt.plan;
    assert(receipt.merge === REVISION && plan.workflow === env.CALLEE && plan.prepareWorkflowSha === env.PIN);
    output('signed', receipt.artifact);
    output('digest', receipt.digest);
  } else {
    assert(MODE === 'publish' && !RECEIPT_RUN_ID);
    plan = await approvedPlan();
    const tag = await reservation(plan.version, REVISION);
    assert(!tag, 'Release reserved. Use recover with the original signing run.');
  }
  assert(plan.lane === 'stable' && stable.test(plan.version));
  output('version', plan.version);
  output('source', plan.sourceSha);
}

async function prepare() {
  const { sourceSha, version, previousVersion, notes, files } = JSON.parse(readFileSync('candidate.json'));
  assert(sourceSha === SOURCE_SHA && stable.test(version) && stable.test(previousVersion) && notes);
  const previous = await api('/releases/tags/' + previousVersion);
  assert(previous.published_at && !previous.draft && !previous.prerelease, 'Finish previous release first');
  const plan = await openRelease({ sourceSha, lane: 'stable', version, notes, files,
    head: 'sdk-publisher/stable/' + version + '/' + GITHUB_RUN_ID + '/' + sourceSha,
    title: 'chore(release): ' + version,
    paths: ['CHANGELOG.md', 'sdk/build.gradle'] });
  writeFileSync('release-plan.json', JSON.stringify(plan), { flag: 'wx' });
  output('pr', plan.releasePr);
  appendFileSync(env.GITHUB_STEP_SUMMARY, 'https://github.com/amplitude/experiment-android-client/pull/' + plan.releasePr + '\n');
}

async function reservation(version, revision) {
  assert(stable.test(version) && sha.test(revision));
  const tag = version;
  const ref = await api('/git/ref/tags/' + tag, null, true);
  if (!ref) return null;
  assert(ref.ref === 'refs/tags/' + tag && ref.object.type === 'tag' && sha.test(ref.object.sha));
  const object = await api('/git/tags/' + ref.object.sha);
  assert(object.tag === tag && object.object.type === 'commit' && object.object.sha === revision);
  const record = JSON.parse(object.message);
  assert(record.prepare === PREPARE_RUN_ID && id.test(record.run) && /^[a-f0-9]{64}$/.test(record.digest) &&
    /^[a-f0-9]{64}$/.test(record.receiptHash));
  return record;
}

async function saveReceipt() {
  const plan = await approvedPlan();
  assert(plan.version === VERSION && plan.lane === 'stable');
  await verifyMerge(plan);
  await requireArtifact(SIGNED_ID, 'signed');
  const manifest = readFileSync('signed/SHA256SUMS', 'utf8');
  // Validate the exact file list and manifest digest before reserving a permanent tag.
  central();
  assert(/^[0-9a-f]{40}$/i.test(env.FINGERPRINT));
  const receipt = { plan, merge: REVISION, artifact: SIGNED_ID, digest: DIGEST, manifest, fingerprint: env.FINGERPRINT };
  writeFileSync('release-receipt.json', JSON.stringify(receipt), { flag: 'wx' });
}

// Never reserve a public version until the private receipt is available.
async function reserve() {
  assert(MODE === 'publish' && !RECEIPT_RUN_ID && env.GITHUB_RUN_ATTEMPT === '1');
  await requireArtifact(env.RECEIPT_ID, 'release-receipt-' + env.SDK_ID);
  const saved = await receipt(GITHUB_RUN_ID);
  assert.deepEqual(saved, JSON.parse(readFileSync('release-receipt.json')));
  const record = { prepare: PREPARE_RUN_ID, run: GITHUB_RUN_ID, digest: DIGEST, receiptHash: digest(JSON.stringify(saved)) };
  const tag = VERSION;
  const object = await api('/git/tags', { tag, message: JSON.stringify(record), object: REVISION, type: 'commit' });
  assert(sha.test(object.sha));
  await api('/git/refs', { ref: 'refs/tags/' + tag, sha: object.sha });
  assert.deepEqual(await reservation(VERSION, REVISION), record);
}

// The protected public tag binds the private receipt to the original signing run.
async function loadReceipt() {
  const r = await receipt(RECEIPT_RUN_ID), p = r.plan;
  assert(id.test(r.artifact) && p.lane === 'stable' && stable.test(p.version) && digest(r.manifest) === r.digest);
  assert.deepEqual(await reservation(p.version, r.merge), {
    prepare: PREPARE_RUN_ID, run: RECEIPT_RUN_ID, digest: r.digest, receiptHash: digest(JSON.stringify(r)) });
  return r;
}

async function finish() {
  const r = await loadReceipt();
  assert(r.plan.version === VERSION && r.merge === REVISION && r.digest === DIGEST && r.artifact === SIGNED_ID);
  assert(MODE === 'recover' && RECEIPT_RUN_ID);
  if (process.argv[2] === 'manifest') {
    mkdirSync('signed');
    writeFileSync('signed/SHA256SUMS', r.manifest, { flag: 'wx' });
    return;
  }
  const tag = VERSION;
  const result = await api('/releases/tags/' + tag, null, true) ??
    await api('/releases', { tag_name: tag, name: tag, target_commitish: REVISION, body: r.plan.notes });
  assert(result.tag_name === tag && !result.draft && !result.prerelease &&
    result.body.replaceAll('\r\n', '\n').trim() === r.plan.notes, 'Conflicting release');
}

const command = process.argv[2];
if (command === 'upload' || command === 'verify') {
  await central()[command]();
} else {
  await ({ request, prepare, saveReceipt, reserve, manifest: finish, finalize: finish,
    ready: () => markPrepared(JSON.parse(readFileSync('release-plan.json')), env.PLAN_ID),
  })[command]();
}
