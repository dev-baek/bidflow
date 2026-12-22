import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import { checkPreparation } from '../../scripts/check-split-messaging-preparation.mjs';

const mapping = JSON.parse(readFileSync(new URL('../../backend/services/search/runtime/src/main/resources/search-index.json', import.meta.url))).mappings;
const topics = [
  'bid-command', 'bid-event', 'bid-command.DLT', 'bid-event.DLT',
  'auction-creation-command', 'auction-creation-result',
  'auction-creation-command.DLT', 'auction-creation-result.DLT', 'search-state-event',
];
const snapshot = () => ({
  topics: topics.map(topic => `Topic: ${topic}\tTopicId: fixture\tPartitionCount: 3\tReplicationFactor: 3\tConfigs: retention.ms=604800000,cleanup.policy=delete
\tTopic: ${topic}\tPartition: 0\tLeader: 1`).join('\n'),
  aliases: { 'bidflow-search-v1': { aliases: {
    'bidflow-search-read': {}, 'bidflow-search-write': { is_write_index: true },
  } } },
  mapping: { 'bidflow-search-v1': { mappings: structuredClone(mapping) } },
});

test('accepts the same read-only evidence on every run', () => {
  const evidence = snapshot();
  const original = structuredClone(evidence);
  assert.deepEqual(checkPreparation(evidence), []);
  assert.deepEqual(checkPreparation(evidence), []);
  assert.deepEqual(evidence, original);
});

test('blocks missing and duplicated topics and wrong partition, replication or retention counts', () => {
  const evidence = snapshot();
  evidence.topics = evidence.topics.split('\n').filter(line => !line.includes('auction-creation-result.DLT')).join('\n')
    .replace('PartitionCount: 3', 'PartitionCount: 30')
    .replace('ReplicationFactor: 3', 'ReplicationFactor: 31')
    .replace('retention.ms=604800000', 'retention.ms=6048000001');
  const last = evidence.topics.split('\n').at(-2);
  assert.deepEqual(checkPreparation({ ...evidence, topics: `${evidence.topics}\n${last}` }), [
    'TOPIC_CONFIG:bid-command', 'TOPIC_MISSING:auction-creation-result.DLT', 'TOPIC_DUPLICATE:search-state-event',
  ]);
});

test('blocks alias drift and unknown or weakened mappings', () => {
  const evidence = snapshot();
  evidence.aliases['bidflow-search-v2'] = { aliases: { 'bidflow-search-read': {} } };
  evidence.mapping['bidflow-search-v1'].mappings.properties.auctionId.index = true;
  assert.deepEqual(checkPreparation(evidence), ['SEARCH_ALIASES', 'SEARCH_MAPPING']);
  const missing = snapshot();
  delete missing.aliases['bidflow-search-v1'].aliases['bidflow-search-read'];
  assert.deepEqual(checkPreparation(missing), ['SEARCH_ALIASES']);
  const notWritable = snapshot();
  notWritable.aliases['bidflow-search-v1'].aliases['bidflow-search-write'].is_write_index = false;
  assert.deepEqual(checkPreparation(notWritable), ['SEARCH_ALIASES']);
});

test('blocks compacted topic settings even when delete comes first', () => {
  const evidence = snapshot();
  evidence.topics = evidence.topics.replace('cleanup.policy=delete', 'cleanup.policy=delete,compact');
  assert.deepEqual(checkPreparation(evidence), ['TOPIC_CONFIG:bid-command']);
});

test('CLI exits nonzero on malformed captures without printing raw response or file paths', t => {
  const dir = mkdtempSync(join(tmpdir(), 'bidflow-message-check-'));
  t.after(() => rmSync(dir, { recursive: true }));
  const evidence = snapshot();
  const files = ['topics.txt', 'aliases.json', 'mapping.json'].map(name => join(dir, name));
  writeFileSync(files[0], evidence.topics);
  writeFileSync(files[1], JSON.stringify(evidence.aliases));
  writeFileSync(files[2], JSON.stringify(evidence.mapping));
  const cli = fileURLToPath(new URL('../../scripts/check-split-messaging-preparation.mjs', import.meta.url));
  const run = () => spawnSync(process.execPath, [cli, ...files], { encoding: 'utf8' });
  assert.equal(run().stdout.trim(), 'SPLIT_MESSAGING_CONTRACT_MATCHED');
  writeFileSync(files[1], 'untrusted-response-body');
  const result = run();
  assert.equal(result.status, 1);
  assert.match(result.stderr, /^INVALID_INPUT:/);
  assert.doesNotMatch(result.stderr, /untrusted-response-body|aliases\.json/);
});
