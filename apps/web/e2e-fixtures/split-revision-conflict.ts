import { execFile, spawn } from "node:child_process";
import { once } from "node:events";
import { fileURLToPath } from "node:url";
import { promisify } from "node:util";
import { expect } from "@playwright/test";

const root = fileURLToPath(new URL("../../../", import.meta.url));
const execute = promisify(execFile);

function psql(database: "bidflow" | "bidflow_catalog") {
  const project = process.env.COMPOSE_PROJECT_NAME;
  if (!/^bidflow-activity-\d+-\d+$/.test(project ?? "")) {
    throw new Error("Revision fixture requires an isolated marketplace Compose project");
  }
  return ["compose", "--env-file", ".env.example", "-f", "infra/local/compose.yaml",
    "-p", project!, "exec", "-T", "postgres", "psql", "-XqAt", "-v", "ON_ERROR_STOP=1", "-U", "bidflow", "-d", database];
}

async function query(database: "bidflow" | "bidflow_catalog", sql: string) {
  const { stdout } = await execute("docker", [...psql(database), "-c", sql], { cwd: root, timeout: 10_000 });
  return JSON.parse(stdout);
}

export async function catalogRevisionCounts() {
  return query("bidflow_catalog", `select json_build_object(
    'revisions', (select count(*) from catalog_product_revision),
    'images', (select count(*) from catalog_product_revision_image),
    'objects', (select count(distinct object_key) from catalog_product_revision_image)
  )`);
}

export async function auctionRevision() {
  return query("bidflow", `select json_build_object(
    'productId', p.product_id, 'revision', a.catalog_product_revision, 'version', a.version, 'searchVersion', p.search_version,
    'searchEvents', (select count(*) from outbox_event where topic = 'search-state-event')
  ) from auction a join product p on p.product_id = a.product_id`);
}

// Hold the real member trade lock until the Catalog revision commits, then advance the Auction version.
export async function withAuctionVersionConflict<T>(stage: (advanceVersion: () => Promise<void>) => Promise<T>) {
  const child = spawn("docker", psql("bidflow"), { cwd: root, timeout: 35_000 });
  const closed = once(child, "close");
  let stdout = "";
  child.stdout.setEncoding("utf8").on("data", chunk => { stdout += chunk; });
  let errors = "";
  child.stderr.setEncoding("utf8").on("data", chunk => { errors += chunk; });
  try {
    child.stdin.write(`begin;
set local idle_in_transaction_session_timeout = '30s';
select subject as locked_subject from member_account for update
\\gset
\\echo member-locked
`);
    await expect.poll(() => stdout, { timeout: 8_000 }).toContain("member-locked");
    return await stage(async () => {
      child.stdin.end("update auction set version = version + 1; commit;\n");
      const [code] = await closed;
      expect(code, errors).toBe(0);
    });
  } finally {
    if (!child.stdin.writableEnded) child.stdin.end(); // EOF rolls back a still-open transaction.
    await closed;
  }
}
