// SPDX-License-Identifier: AGPL-3.0-only
export const memorySchemaVersion = 1;
export interface MemoryCapabilities {
  schemaVersion: number;
  operations: string[];
}

export function canReviewMemory(capabilities?: MemoryCapabilities): boolean {
  return (
    capabilities?.schemaVersion === memorySchemaVersion &&
    Array.isArray(capabilities.operations) &&
    capabilities.operations.includes("memory.review")
  );
}

const actions = ["confirm", "reject", "revoke", "disable"] as const;
const statuses = [
  "draft",
  "active",
  "conflict",
  "superseded",
  "disabled",
  "rejected",
  "revoked",
  "expired",
] as const;
const errors = [
  "INVALID",
  "UNSUPPORTED",
  "STALE",
  "ID_REUSED",
  "DENIED",
  "WRONG_SCOPE",
  "MISSING",
  "CONFLICT",
  "REVOKED",
  "EXPIRED",
  "OVER_BUDGET",
  "CANCELLED",
  "UNCERTAIN",
] as const;

export interface MemoryReview {
  schemaVersion: typeof memorySchemaVersion;
  requestId: string;
  projectId: string;
  factId: string;
  expectedRevision: number;
  action: (typeof actions)[number];
}

export type ReviewResult = { schemaVersion: typeof memorySchemaVersion } & (
  | { revision: number; status: (typeof statuses)[number] }
  | { error: (typeof errors)[number] }
);

function hasFields(
  value: unknown,
  fields: string[],
): value is Record<string, unknown> {
  return (
    typeof value === "object" &&
    value !== null &&
    !Array.isArray(value) &&
    Object.keys(value).length === fields.length &&
    fields.every((key) => Object.hasOwn(value, key))
  );
}

function id(value: unknown) {
  return typeof value === "string" && /^[A-Za-z0-9_-]{1,96}$/.test(value);
}

function revision(value: unknown) {
  return typeof value === "number" && Number.isSafeInteger(value) && value > 0;
}

export function isMemoryReview(value: unknown): value is MemoryReview {
  return (
    hasFields(value, [
      "schemaVersion",
      "requestId",
      "projectId",
      "factId",
      "expectedRevision",
      "action",
    ]) &&
    value.schemaVersion === memorySchemaVersion &&
    id(value.requestId) &&
    id(value.projectId) &&
    id(value.factId) &&
    revision(value.expectedRevision) &&
    actions.some((a) => a === value.action)
  );
}

export function isReviewResult(value: unknown): value is ReviewResult {
  if (hasFields(value, ["schemaVersion", "error"])) {
    return (
      value.schemaVersion === memorySchemaVersion &&
      errors.some((e) => e === value.error)
    );
  }
  return (
    hasFields(value, ["schemaVersion", "revision", "status"]) &&
    value.schemaVersion === memorySchemaVersion &&
    revision(value.revision) &&
    statuses.some((s) => s === value.status)
  );
}

const kinds = ["date", "amount", "owner", "decision"] as const;
export interface ReviewCard {
  schemaVersion: typeof memorySchemaVersion;
  projectId: string;
  factId: string;
  revision: number;
  kind: (typeof kinds)[number];
  subject: string;
  predicate: string;
  value: string;
  unit: string | null;
  negated: boolean;
  tentative: boolean;
  status: (typeof statuses)[number];
  validFromMs: number | null;
  validUntilMs: number | null;
  evidenceCount: number;
}

export function isReviewCard(item: unknown): item is ReviewCard {
  if (
    !hasFields(item, [
      "schemaVersion",
      "projectId",
      "factId",
      "revision",
      "kind",
      "subject",
      "predicate",
      "value",
      "unit",
      "negated",
      "tentative",
      "status",
      "validFromMs",
      "validUntilMs",
      "evidenceCount",
    ])
  )
    return false;
  const { validFromMs: from, validUntilMs: until } = item;
  return (
    item.schemaVersion === memorySchemaVersion &&
    id(item.projectId) &&
    id(item.factId) &&
    revision(item.revision) &&
    revision(item.evidenceCount) &&
    kinds.some((k) => k === item.kind) &&
    statuses.some((s) => s === item.status) &&
    [item.subject, item.predicate, item.value].every(
      (v) => typeof v === "string" && v.trim().length > 0,
    ) &&
    (item.unit === null || typeof item.unit === "string") &&
    typeof item.negated === "boolean" &&
    typeof item.tentative === "boolean" &&
    (from === null || Number.isSafeInteger(from)) &&
    (until === null || Number.isSafeInteger(until)) &&
    (from === null ||
      until === null ||
      (typeof from === "number" && typeof until === "number" && from < until))
  );
}
