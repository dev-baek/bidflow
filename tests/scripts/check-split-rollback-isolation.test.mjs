import assert from 'node:assert/strict';
import test from 'node:test';
import { checkSplitRollbackIsolation } from '../../scripts/check-split-rollback-isolation.mjs';

const resource = (address, actions, before, after = before) => ({ address, mode: 'managed', change: { actions, before, after } });
const plan = service => ({
  complete: true,
  errored: false,
  resource_changes: [
    resource(`module.split_runtime[0].aws_launch_template.service["${service}"]`, ['update'], { image_id: 'ami-123abc' }),
    resource(`module.split_runtime[0].aws_autoscaling_group.service["${service}"]`, ['update'],
      { desired_capacity: 0, min_size: 0, max_size: 0 }),
    resource('module.private_rds.aws_db_instance.postgres', ['no-op']),
    resource('module.managed_kafka.aws_msk_serverless_cluster.kafka[0]', ['no-op']),
  ],
});
const state = () => ({
  auctionDb: 'a'.repeat(64), catalogDb: 'b'.repeat(64),
  offsets: { 'bid-settlement/bid-command/0': '9007199254740993', 'catalog-auction-result/auction-creation-result/0': '7' },
  auctionPhase: 'RETIRED', catalogWritesEnabled: false,
});

for (const service of ['auction', 'catalog']) {
  test(`${service}: permits only the selected stopped runtime and identical persistence evidence`, () => {
    assert.deepEqual(checkSplitRollbackIsolation(service, plan(service), state(), state()), []);
  });
}

test('denies changes to another service, DB or Kafka infrastructure', () => {
  for (const address of [
    'module.split_runtime[0].aws_launch_template.service["catalog"]',
    'module.private_rds.aws_db_instance.postgres',
    'module.managed_kafka.aws_msk_serverless_cluster.kafka[0]',
  ]) {
    const bad = plan('auction');
    bad.resource_changes.push(resource(address, ['update']));
    assert.deepEqual(checkSplitRollbackIsolation('auction', bad, state(), state()), ['ROLLBACK_PLAN_NOT_ISOLATED']);
  }
});

test('blocks an active group, missing evidence, offset movement, and legacy reopen', () => {
  const live = plan('catalog');
  live.resource_changes[1].change.after = { desired_capacity: 1, min_size: 0, max_size: 1 };
  assert.deepEqual(checkSplitRollbackIsolation('catalog', live, state(), state()), ['ROLLBACK_PLAN_NOT_ISOLATED']);
  const after = state();
  delete after.catalogDb;
  after.offsets['catalog-auction-result/auction-creation-result/0'] = '8';
  after.auctionPhase = 'LEGACY';
  assert.deepEqual(checkSplitRollbackIsolation('catalog', plan('catalog'), state(), after), [
    'ROLLBACK_DB_CHANGED:catalogDb', 'ROLLBACK_OFFSETS_CHANGED', 'ROLLBACK_WRITES_NOT_HELD',
  ]);
});
