// SPDX-License-Identifier: Apache-2.0

import { fileURLToPath } from "node:url";
import { afterEach, describe, expect, test, vi } from "vitest";
import { resolveConfig } from "vitest/node";

/** The package's vitest.config.ts, as vitest resolves it when it runs. */
const root = fileURLToPath(new URL("..", import.meta.url));

async function reporters(): Promise<unknown[]> {
  const config = await resolveConfig({ root });
  return config.test?.reporters ?? [];
}

// #456: with reporters: undefined, vitest ran no reporter at all, and a failing run outside
// ./gradlew checkTypescript (npm test, ./gradlew containerConformance) printed nothing
describe("vitest.config.ts", () => {
  afterEach(() => {
    vi.unstubAllEnvs();
  });

  test("leaves vitest its own reporters without TEST_RESULTS", { timeout: 60_000 }, async () => {
    vi.stubEnv("TEST_RESULTS", undefined);
    const resolved = await reporters();
    expect(resolved).not.toEqual([]);
    expect(resolved).not.toContainEqual(expect.arrayContaining(["junit"]));
  });

  test("adds a JUnit report with TEST_RESULTS", { timeout: 60_000 }, async () => {
    vi.stubEnv("TEST_RESULTS", "/results");
    const resolved = await reporters();
    expect(resolved).toContainEqual(["default", {}]);
    expect(resolved).toContainEqual(["junit", { outputFile: "/results/tm1-testcontainers.xml" }]);
  });
});
