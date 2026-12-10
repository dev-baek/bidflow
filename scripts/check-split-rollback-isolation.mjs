import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';
import { isDeepStrictEqual } from 'node:util';

export function checkSplitRollbackIsolation(service, plan, before, after) {
  if (!['auction', 'catalog'].includes(service) || plan?.errored !== false
    || plan.complete !== true || !Array.isArray(plan.resource_changes) || plan.resource_drift?.length) {
    return ['ROLLBACK_PLAN_INVALID'];
  }
  const address = type => `module.split_runtime[0].${type}.service["${service}"]`;
  const template = address('aws_launch_template');
  const asg = address('aws_autoscaling_group');
  const managed = plan.resource_changes.filter(resource => resource.mode === 'managed'
    && !isDeepStrictEqual(resource.change?.actions, ['no-op']));
  const group = managed.find(resource => resource.address === asg)?.change;
  const launch = managed.find(resource => resource.address === template)?.change;
  const errors = [];
  if (managed.length !== 2 || !group || !launch
    || managed.some(resource => resource.previous_address || !isDeepStrictEqual(resource.change.actions, ['update']))
    || [group.before, group.after].some(size => size?.desired_capacity !== 0 || size?.min_size !== 0 || size?.max_size !== 0)
    || !launch.before?.image_id || launch.before.image_id !== launch.after?.image_id) {
    errors.push('ROLLBACK_PLAN_NOT_ISOLATED');
  }
  for (const database of ['auctionDb', 'catalogDb']) {
    const fingerprint = before?.[database];
    if (typeof fingerprint !== 'string' || !/^[a-f0-9]{64}$/.test(fingerprint) || fingerprint !== after?.[database]) {
      errors.push(`ROLLBACK_DB_CHANGED:${database}`);
    }
  }
  const offsets = before?.offsets;
  if (!offsets || Array.isArray(offsets) || typeof offsets !== 'object' || Object.keys(offsets).length === 0
    || Object.values(offsets).some(value => typeof value !== 'string' || !/^\d+$/.test(value))
    || !isDeepStrictEqual(offsets, after?.offsets)) {
    errors.push('ROLLBACK_OFFSETS_CHANGED');
  }
  if (![before, after].every(state => state?.auctionPhase === 'RETIRED' && state.catalogWritesEnabled === false)) {
    errors.push('ROLLBACK_WRITES_NOT_HELD');
  }
  return errors;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    if (process.argv.length !== 6) throw new Error('invalid input');
    const [service, ...files] = process.argv.slice(2);
    const errors = checkSplitRollbackIsolation(service, ...files.map(file => JSON.parse(readFileSync(file, 'utf8'))));
    if (errors.length > 0) {
      console.error(errors.join('\n'));
      process.exitCode = 1;
    } else {
      console.log('SPLIT_ROLLBACK_ISOLATION_MATCHED');
    }
  } catch {
    console.error('INVALID_INPUT: expected service, plan, and before/after snapshots');
    process.exitCode = 1;
  }
}
