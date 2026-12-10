import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { checkPublicAuctionReadiness } from '../../scripts/check-public-auction-readiness.mjs';

const now = Date.parse('2030-01-01T00:01:00.000Z');
const id = 'i-0123456789abcdef0';
const prefix = 'arn:aws:elasticloadbalancing:ap-northeast-1:123456789012:targetgroup/bidflow-verification-auction-';
const expected = {
  releaseFingerprint: 'a'.repeat(64),
  publicTargetGroupArn: prefix + 'pub/1011223344556677',
  privateTargetGroupArn: prefix + 'int/0011223344556677',
};
const capture = () => ({
  ...expected,
  observedAt: '2030-01-01T00:00:00.000Z',
  asg: {
    AutoScalingGroupName: 'bidflow-verification-auction-split',
    DesiredCapacity: 1, MaxSize: 1,
    TargetGroupARNs: [expected.privateTargetGroupArn, expected.publicTargetGroupArn],
    Instances: [{ InstanceId: id, LifecycleState: 'InService', HealthStatus: 'Healthy' }],
  },
  publicTargets: [{ Target: { Id: id, Port: 8080 }, TargetHealth: { State: 'healthy' } }],
  privateTargets: [{ Target: { Id: id, Port: 8080 }, TargetHealth: { State: 'healthy' } }],
});

test('accepts the same healthy ASG member on both exact groups', () => {
  assert.deepEqual(checkPublicAuctionReadiness(capture(), expected, now), []);
});

test('rejects stale, future, or unbound evidence', () => {
  for (const observedAt of ['2029-12-31T23:55:59.999Z', '2030-01-01T00:01:00.001Z', '2030-02-30T00:00:00.000Z', null]) {
    assert.deepEqual(checkPublicAuctionReadiness({ ...capture(), observedAt }, expected, now), ['READINESS_CAPTURE_TIME']);
  }
  assert.deepEqual(checkPublicAuctionReadiness({ ...capture(), releaseFingerprint: 'b'.repeat(64) }, expected, now), ['READINESS_BINDING']);
  assert.deepEqual(checkPublicAuctionReadiness({ ...capture(), publicTargetGroupArn: expected.privateTargetGroupArn }, expected, now), ['READINESS_BINDING']);
});

test('rejects unrelated ASGs and missing or extra members and attachments', () => {
  const evidence = capture();
  for (const asg of [
    { ...evidence.asg, AutoScalingGroupName: 'bidflow-verification-application' },
    { ...evidence.asg, Instances: [] },
    { ...evidence.asg, Instances: [{ ...evidence.asg.Instances[0], LifecycleState: 'Pending' }] },
    { ...evidence.asg, TargetGroupARNs: [expected.publicTargetGroupArn] },
    { ...evidence.asg, TargetGroupARNs: [...evidence.asg.TargetGroupARNs, prefix + 'extra/2011223344556677'] },
  ]) assert.deepEqual(checkPublicAuctionReadiness({ ...evidence, asg }, expected, now), ['AUCTION_ASG_NOT_READY']);
});

test('denies missing, unhealthy, unrelated or duplicate targets', () => {
  const evidence = capture();
  const target = evidence.publicTargets[0];
  for (const publicTargets of [
    [], [target, target],
    [{ ...target, Target: { Id: 'i-0123456789abcdef1', Port: 8080 } }],
    [{ ...target, Target: { Id: id, Port: 8082 } }],
    [{ ...target, TargetHealth: { State: 'initial' } }],
    [{ ...target, AdministrativeOverride: { State: 'zonal_shift_active' } }],
  ]) assert.deepEqual(checkPublicAuctionReadiness({ ...evidence, publicTargets }, expected, now), ['AUCTION_PUBLIC_TARGET_NOT_READY']);
  assert.deepEqual(checkPublicAuctionReadiness({ ...evidence, privateTargets: [] }, expected, now), ['AUCTION_PRIVATE_TARGET_NOT_READY']);
});

test('CLI reads two local files, blocks invalid data, and never logs the capture', t => {
  const dir = mkdtempSync(join(tmpdir(), 'bidflow-auction-readiness-'));
  t.after(() => rmSync(dir, { recursive: true }));
  const evidenceFile = join(dir, 'readiness.json');
  const expectedFile = join(dir, 'reviewed.json');
  const cli = fileURLToPath(new URL('../../scripts/check-public-auction-readiness.mjs', import.meta.url));
  const run = () => spawnSync(process.execPath, [cli, evidenceFile, expectedFile], { encoding: 'utf8' });
  writeFileSync(expectedFile, JSON.stringify(expected));
  writeFileSync(evidenceFile, JSON.stringify({ ...capture(), observedAt: new Date().toISOString() }));
  const success = run();
  assert.equal(success.status, 0);
  assert.equal(success.stdout.trim(), 'PUBLIC_AUCTION_READINESS_MATCHED');
  writeFileSync(evidenceFile, 'untrusted evidence payload');
  const invalid = run();
  assert.equal(invalid.status, 1);
  assert.match(invalid.stderr, /^INVALID_INPUT:/);
  assert.doesNotMatch(invalid.stderr, /untrusted evidence payload|readiness\.json/);
});
