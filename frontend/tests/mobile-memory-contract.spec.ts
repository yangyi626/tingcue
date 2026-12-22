// SPDX-License-Identifier: AGPL-3.0-only
import { test, expect } from "@playwright/test";
import { readFileSync } from "node:fs";
import {
  canReviewMemory,
  isReviewCard,
  isMemoryReview,
  isReviewResult,
  type MemoryReview,
} from "../src/features/mobile/memoryContract";

const fixture = JSON.parse(
  readFileSync("../android/qa/memory-contract.json", "utf8"),
);
test("memory v1 sends only review identifiers when authorized", () => {
  expect(isReviewCard(fixture.card)).toBe(true);
  for (const patch of [
    { kind: "other" },
    { evidenceCount: 0 },
    { validUntilMs: 1 },
    { value: 120.5 },
    { tentative: "false" },
    { raw: "private" },
  ]) {
    expect(isReviewCard({ ...fixture.card, ...patch })).toBe(false);
  }
  expect(canReviewMemory()).toBe(false);
  expect(canReviewMemory(fixture.capabilities)).toBe(false);
  expect(
    canReviewMemory({ schemaVersion: 2, operations: ["memory.review"] }),
  ).toBe(false);
  expect(
    canReviewMemory({ schemaVersion: 1, operations: ["memory.review"] }),
  ).toBe(true);
  const review: MemoryReview = {
    schemaVersion: 1,
    requestId: "request-a",
    projectId: "project-a",
    factId: "fact-a",
    expectedRevision: 7,
    action: "confirm",
  };
  expect(review).toEqual(fixture.review);
  expect(isMemoryReview(review)).toBe(true);
  for (const change of fixture.invalidChanges)
    expect(isMemoryReview({ ...review, ...change })).toBe(false);
  for (const key of Object.keys(review)) {
    const partial: Record<string, unknown> = { ...review };
    delete partial[key];
    expect(isMemoryReview(partial)).toBe(false);
  }
});

test("memory v1 rejects unknown or ambiguous receipts", () => {
  for (const result of [fixture.applied, fixture.stale, fixture.reused])
    expect(isReviewResult(result)).toBe(true);
  for (const change of [
    { schemaVersion: 0 },
    { revision: 0 },
    { status: "invented" },
    { error: "STALE" },
  ]) {
    expect(isReviewResult({ ...fixture.applied, ...change })).toBe(false);
  }
  expect(isReviewResult({ schemaVersion: 1, error: "OTHER" })).toBe(false);
});
