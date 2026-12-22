import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const legacyGroups = ['bid-settlement', 'realtime-projection', 'auction-finalization', 'auction-notifications', 'search-projection'];

export function checkSplitCutover(evidence) {
  const { database, legacyRuntime, groups } = evidence ?? {};
  const errors = [];
  if (database?.database !== 'bidflow' || database.phase !== 'PAUSED'
    || database.pendingOutbox !== 0 || database.pendingLegacyListing !== 0) {
    errors.push('AUCTION_DATABASE_NOT_DRAINED');
  }
  if (legacyRuntime?.asgName !== 'bidflow-verification-application' || legacyRuntime.desiredCapacity !== 0
    || legacyRuntime.maxSize !== 0 || legacyRuntime.instances !== 0) {
    errors.push('LEGACY_RUNTIME_NOT_STOPPED');
  }
  for (const group of legacyGroups) {
    if (groups?.[group]?.members !== 0 || groups[group].lag !== 0) {
      errors.push(`KAFKA_GROUP_NOT_DRAINED:${group}`);
    }
  }
  return errors;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    if (process.argv.length !== 3) throw new Error('invalid input');
    const errors = checkSplitCutover(JSON.parse(readFileSync(process.argv[2], 'utf8')));
    if (errors.length > 0) {
      console.error(errors.join('\n'));
      process.exitCode = 1;
    } else {
      console.log('SPLIT_CUTOVER_SNAPSHOT_MATCHED');
    }
  } catch {
    console.error('INVALID_INPUT: expected one cutover evidence JSON file');
    process.exitCode = 1;
  }
}
