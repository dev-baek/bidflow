import { writeFileSync } from "node:fs";
import { join } from "node:path";
import type { FullConfig, FullResult, Reporter, Suite } from "@playwright/test/reporter";

const productEdit = "seller edits Catalog product details and photos across split services";

export default class SplitE2eReporter implements Reporter {
  private suite?: Suite;

  onBegin(_config: FullConfig, suite: Suite) {
    this.suite = suite;
  }

  async onEnd(result: FullResult) {
    const tests = this.suite?.allTests() ?? [];
    const passed = tests.filter((test) => test.expectedStatus === "passed"
      && test.results.length === 1 && test.results[0]?.status === "passed");
    const skipped = tests.filter((test) => test.outcome() === "skipped");
    const requiredTestPassed = tests.length === 1 && passed[0]?.title === productEdit;
    const status = result.status === "passed" && !requiredTestPassed ? "failed" : result.status;
    writeFileSync(join(process.env.BIDFLOW_SPLIT_E2E_REPORT_DIR!, "browser.txt"), [
      `Browser verification: ${status}`,
      `Required test passed: ${requiredTestPassed ? "yes" : "no"}`,
      `Selected: ${tests.length}`,
      `Passed: ${passed.length}`,
      `Skipped or not run: ${skipped.length}`,
      `Other: ${tests.length - passed.length - skipped.length}`,
      "",
    ].join("\n"));

    return { status };
  }
}
