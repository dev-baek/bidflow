import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { checkSplitCutover } from '../../scripts/check-split-cutover.mjs';

const report = () => ({
  database: { database: 'bidflow', phase: 'PAUSED', pendingOutbox: 0, pendingLegacyListing: 0 },
  legacyRuntime: { asgName: 'bidflow-verification-application', desiredCapacity: 0, maxSize: 0, instances: 0 },
  groups: Object.fromEntries(
    ['bid-settlement', 'realtime-projection', 'auction-finalization', 'search-projection']
      .map(group => [group, { members: 0, lag: 0 }]),
  ),
});

test('permits review of a drained and still reversible PAUSED snapshot', () => {
  const evidence = report();
  const original = structuredClone(evidence);
  assert.deepEqual(checkSplitCutover(evidence), []);
  assert.deepEqual(evidence, original);
});

test('rejects legacy, retired, pending, or missing DB evidence', () => {
  for (const database of [
    { ...report().database, phase: 'LEGACY' },
    { ...report().database, phase: 'RETIRED' },
    { ...report().database, pendingOutbox: 1 },
    { ...report().database, pendingLegacyListing: 1 },
    { ...report().database, pendingOutbox: null },
    { ...report().database, database: 'bidflow_catalog' },
    undefined,
  ]) assert.deepEqual(checkSplitCutover({ ...report(), database }), ['AUCTION_DATABASE_NOT_DRAINED']);
});

test('denies overlapping Auction runtimes and missing or undrained Kafka groups', () => {
  const evidence = report();
  evidence.legacyRuntime.instances = 1;
  evidence.groups['bid-settlement'].members = 1;
  evidence.groups['realtime-projection'].lag = 4;
  delete evidence.groups['auction-finalization'];
  evidence.groups['search-projection'].lag = null;
  assert.deepEqual(checkSplitCutover(evidence), [
    'LEGACY_RUNTIME_NOT_STOPPED', 'KAFKA_GROUP_NOT_DRAINED:bid-settlement', 'KAFKA_GROUP_NOT_DRAINED:realtime-projection',
    'KAFKA_GROUP_NOT_DRAINED:auction-finalization', 'KAFKA_GROUP_NOT_DRAINED:search-projection',
  ]);
});

test('CLI fails closed on unreadable evidence and never prints input content', t => {
  const tmp = mkdtempSync(join(tmpdir(), 'bidflow-cutover-'));
  t.after(() => rmSync(tmp, { recursive: true }));
  const capture = join(tmp, 'cutover.json');
  const cli = fileURLToPath(new URL('../../scripts/check-split-cutover.mjs', import.meta.url));
  const run = () => spawnSync(process.execPath, [cli, capture], { encoding: 'utf8' });
  writeFileSync(capture, JSON.stringify(report()));
  assert.equal(run().stdout.trim(), 'SPLIT_CUTOVER_SNAPSHOT_MATCHED');
  writeFileSync(capture, 'untrusted payload');
  const malformed = run();
  assert.equal(malformed.status, 1);
  assert.match(malformed.stderr, /^INVALID_INPUT:/);
  assert.doesNotMatch(malformed.stderr, /untrusted payload|cutover\.json/);
});
