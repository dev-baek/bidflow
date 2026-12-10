import { readFileSync } from 'node:fs';
import { pathToFileURL } from 'node:url';

const maxAgeMs = 5 * 60 * 1000;
const publicArn = /^arn:aws:elasticloadbalancing:ap-northeast-1:(\d{12}):targetgroup\/bidflow-verification-auction-pub\/[a-f0-9]{16}$/;
const privateArn = /^arn:aws:elasticloadbalancing:ap-northeast-1:(\d{12}):targetgroup\/bidflow-verification-auction-int\/[a-f0-9]{16}$/;

function healthyTarget(targets, id) {
  if (!Array.isArray(targets) || targets.length !== 1) return false;
  const item = targets[0];
  return item?.Target?.Id === id && item.Target.Port === 8080 && item.TargetHealth?.State === 'healthy'
    && (item.AdministrativeOverride === undefined || item.AdministrativeOverride?.State === 'no_override');
}

export function checkPublicAuctionReadiness(evidence, expected, now) {
  const account = publicArn.exec(expected?.publicTargetGroupArn)?.[1];
  if (!account || privateArn.exec(expected?.privateTargetGroupArn)?.[1] !== account
    || !/^[a-f0-9]{64}$/.test(expected?.releaseFingerprint)
    || evidence?.releaseFingerprint !== expected.releaseFingerprint
    || evidence.publicTargetGroupArn !== expected.publicTargetGroupArn
    || evidence.privateTargetGroupArn !== expected.privateTargetGroupArn) {
    return ['READINESS_BINDING'];
  }
  const taken = Date.parse(evidence.observedAt);
  if (!Number.isFinite(taken) || !Number.isFinite(now) || new Date(taken).toISOString() !== evidence.observedAt
    || taken > now || now - taken > maxAgeMs) {
    return ['READINESS_CAPTURE_TIME'];
  }
  const asg = evidence.asg;
  const instance = Array.isArray(asg?.Instances) && asg.Instances.length === 1 ? asg.Instances[0] : null;
  const groups = asg?.TargetGroupARNs;
  if (asg?.AutoScalingGroupName !== 'bidflow-verification-auction-split' || asg.DesiredCapacity !== 1 || asg.MaxSize !== 1
    || !Array.isArray(groups) || groups.length !== 2 || !groups.includes(expected.publicTargetGroupArn)
    || !groups.includes(expected.privateTargetGroupArn) || instance?.LifecycleState !== 'InService'
    || instance.HealthStatus !== 'Healthy' || !/^i-[0-9a-f]{17}$/.test(instance.InstanceId)) {
    return ['AUCTION_ASG_NOT_READY'];
  }
  const errors = [];
  if (!healthyTarget(evidence.publicTargets, instance.InstanceId)) errors.push('AUCTION_PUBLIC_TARGET_NOT_READY');
  if (!healthyTarget(evidence.privateTargets, instance.InstanceId)) errors.push('AUCTION_PRIVATE_TARGET_NOT_READY');
  return errors;
}

if (process.argv[1] && import.meta.url === pathToFileURL(process.argv[1]).href) {
  try {
    if (process.argv.length !== 4) throw new Error('invalid input');
    const readJson = file => JSON.parse(readFileSync(file, 'utf8'));
    const errors = checkPublicAuctionReadiness(readJson(process.argv[2]), readJson(process.argv[3]), Date.now());
    if (errors.length > 0) {
      console.error(errors.join('\n'));
      process.exitCode = 1;
    } else {
      console.log('PUBLIC_AUCTION_READINESS_MATCHED');
    }
  } catch {
    console.error('INVALID_INPUT: expected readiness evidence and reviewed deployment JSON');
    process.exitCode = 1;
  }
}
