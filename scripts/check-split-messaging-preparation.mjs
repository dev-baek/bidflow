import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import { isDeepStrictEqual } from 'node:util';

const readJson = file => JSON.parse(readFileSync(file, 'utf8'));
const contract = readJson(new URL('../infra/kafka/split-topics.json', import.meta.url));
const { mappings } = readJson(new URL('../backend/services/search/runtime/src/main/resources/search-index.json', import.meta.url));
const index = 'bidflow-search-v1';
const expectedAliases = { [index]: { aliases: {
  'bidflow-search-read': {},
  'bidflow-search-write': { is_write_index: true },
} } };

export function checkPreparation(evidence) {
  const errors = [];
  const summaries = new Map();
  for (const line of evidence.topics.split(/\r?\n/)) {
    const summary = line.match(/^\s*Topic:\s*(\S+)\s+.*?PartitionCount:\s*(\d+)\s+ReplicationFactor:\s*(\d+)\s+Configs:\s*(.*)$/);
    if (!summary) continue;
    const [, topic, partitions, replicas, settings] = summary;
    const configs = settings.split(/,\s*(?=[a-z0-9._-]+=)/i).map(value => value.trim());
    const retention = configs.filter(value => value.startsWith('retention.ms='));
    const cleanup = configs.filter(value => value.startsWith('cleanup.policy='));
    const matches = Number(partitions) === contract.partitions && Number(replicas) === contract.replicationFactor
      && isDeepStrictEqual(retention, [`retention.ms=${contract.retentionMs}`])
      && isDeepStrictEqual(cleanup, ['cleanup.policy=delete']);
    const previous = summaries.get(topic);
    summaries.set(topic, { count: (previous?.count ?? 0) + 1, matches });
  }
  for (const topic of contract.topics) {
    const summary = summaries.get(topic);
    if (!summary) errors.push(`TOPIC_MISSING:${topic}`);
    else if (summary.count !== 1) errors.push(`TOPIC_DUPLICATE:${topic}`);
    else if (!summary.matches) errors.push(`TOPIC_CONFIG:${topic}`);
  }
  if (!isDeepStrictEqual(evidence.aliases, expectedAliases)) errors.push('SEARCH_ALIASES');
  if (!isDeepStrictEqual(evidence.mapping, { [index]: { mappings } })) errors.push('SEARCH_MAPPING');
  return errors;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  const [topics, aliases, mapping, ...extra] = process.argv.slice(2);
  try {
    if (!mapping || extra.length !== 0) throw new Error('invalid input');
    const errors = checkPreparation({
      topics: readFileSync(topics, 'utf8'),
      aliases: readJson(aliases),
      mapping: readJson(mapping),
    });
    if (errors.length > 0) {
      console.error(errors.join('\n'));
      process.exitCode = 1;
    } else {
      console.log('SPLIT_MESSAGING_CONTRACT_MATCHED');
    }
  } catch {
    console.error('INVALID_INPUT: expected Kafka describe text, alias JSON and mapping JSON');
    process.exitCode = 1;
  }
}
