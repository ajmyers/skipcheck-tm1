// SPDX-License-Identifier: Apache-2.0

import { fileURLToPath } from "node:url";
import { defineConfig } from "vitest/config";

export default defineConfig({
  resolve: {
    // The client from its sources, as tsconfig.json's paths
    alias: { "@skipcheck/tm1-client": fileURLToPath(new URL("../tm1-client/src/index.ts", import.meta.url)) },
  },
  test: {
    // With TEST_RESULTS set (./gradlew checkTypescript sets it), a JUnit report too, for
    // scripts/test-summary.py. Naming reporters turns off the ones vitest picks itself, so these are
    // named: default (where vitest would pick minimal under an AI agent: Gradle's log gets the full
    // report either way), and in GitHub Actions the one that annotates a pull request.
    // Without it the key is left out, not set to undefined: vitest reads reporters: undefined as no
    // reporters at all, and a failing run then printed nothing (#456)
    ...(process.env.TEST_RESULTS
      ? {
          reporters: [
            "default",
            ...(process.env.GITHUB_ACTIONS === "true" ? ["github-actions"] : []),
            ["junit", { outputFile: `${process.env.TEST_RESULTS}/tm1-testcontainers.xml` }],
          ],
        }
      : {}),
    include: ["test/**/*.test.ts"],
    // One test file at a time: with their sources set, the container tests of different files would
    // start Cognos, PAW and several TM1 servers at once, and one of them wants nothing run beside it
    fileParallelism: false,
    // Container tests wait for TM1 (a bundle's first install takes minutes); the rest are quick
    testTimeout: 10 * 60_000,
    hookTimeout: 10 * 60_000,
  },
});
