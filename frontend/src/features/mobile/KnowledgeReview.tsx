// SPDX-License-Identifier: AGPL-3.0-only
import { useRef, useState } from "react";
import {
  canReviewMemory,
  isMemoryReview,
  isReviewCard,
  isReviewResult,
  memorySchemaVersion,
  type MemoryCapabilities,
  type MemoryReview,
  type ReviewCard,
  type ReviewResult,
} from "./memoryContract";
import "./knowledge-review.css";

interface Props {
  card: ReviewCard;
  capabilities?: MemoryCapabilities;
  l: (zh: string, en: string) => string;
  requestId: () => string;
  review: (command: MemoryReview) => Promise<unknown>;
  // Host callbacks only. Native code must recheck HISTORY before displaying the indexed source.
  evidence: (
    projectId: string,
    factId: string,
    revision: number,
    index: number,
  ) => void;
  refresh: () => void;
}

export function KnowledgeReview(props: Props) {
  const { card } = props;
  if (!isReviewCard(card)) return null;
  return (
    <Revision
      key={[card.projectId, card.factId, card.revision].join("/")}
      {...props}
    />
  );
}

function Revision({
  card,
  capabilities,
  l,
  requestId,
  review,
  evidence,
  refresh,
}: Props) {
  const [index, select] = useState(0);
  const [result, receive] = useState<ReviewResult>();
  const [retry, remember] = useState<MemoryReview>();
  const [pending, wait] = useState(false);
  const sending = useRef(false);
  const enabled = canReviewMemory(capabilities);
  const { projectId, factId, revision, status, evidenceCount } = card;
  const labels = {
    draft: l("待复核", "Draft"),
    conflict: l("有冲突", "Conflict"),
    active: l("已生效", "Active"),
    revoked: l("已撤销", "Revoked"),
    disabled: l("已停用", "Disabled"),
    rejected: l("已否决", "Rejected"),
    superseded: l("已取代", "Superseded"),
    expired: l("已过期", "Expired"),
  };
  const actions = {
    confirm: l("确认", "Confirm"),
    reject: l("否决", "Reject"),
    disable: l("停用", "Disable"),
    revoke: l("撤销", "Revoke"),
  };
  const options: MemoryReview["action"][] =
    status === "active"
      ? ["disable", "revoke"]
      : status === "draft" || status === "conflict"
        ? ["confirm", "reject"]
        : [];
  async function send(action: MemoryReview["action"]) {
    if (!enabled || sending.current || result) return;
    const command: MemoryReview = retry ?? {
      schemaVersion: memorySchemaVersion,
      projectId,
      factId,
      expectedRevision: revision,
      action,
      requestId: requestId(),
    };
    if (!isMemoryReview(command)) {
      receive({ schemaVersion: memorySchemaVersion, error: "INVALID" });
      return;
    }
    sending.current = true;
    wait(true);
    try {
      const receipt = await review(command);
      if (
        !isReviewResult(receipt) ||
        ("error" in receipt && receipt.error === "UNCERTAIN")
      ) {
        remember(command);
      } else {
        remember(undefined);
        receive(receipt);
      }
    } catch {
      remember(command);
    } finally {
      sending.current = false;
      wait(false);
    }
  }
  const message =
    result &&
    ("status" in result
      ? labels[result.status]
      : result.error === "STALE" || result.error === "EXPIRED"
        ? l(
            "版本已过期，请刷新后重新核对。",
            "This version is out of date. Refresh and review it again.",
          )
        : result.error === "CONFLICT"
          ? l(
              "有冲突，请刷新核对双方依据。",
              "Conflict. Refresh to check both sources.",
            )
          : l(
              "操作未完成，请刷新。",
              "Action failed. Refresh to check the record.",
            ));
  return (
    <article className="knowledgeReview" aria-busy={pending}>
      <header>
        <strong>{card.subject}</strong>
        {!result && <span>{labels[status]}</span>}
      </header>
      <div>{card.predicate}</div>
      <div className="factValue">
        {card.negated && <b>{l("否定", "Negated")}</b>}
        {card.tentative && <b>{l("暂定", "Tentative")}</b>}
        <strong>{[card.value, card.unit].filter(Boolean).join(" ")}</strong>
      </div>
      {!result && status === "conflict" && (
        <p>
          {l(
            "请对照不同来源的原话。",
            "Compare the original statements before deciding.",
          )}
        </p>
      )}
      <div>
        {l("依据", "Evidence")} {index + 1} / {evidenceCount} ·{" "}
        {l("修订", "Revision")}{" "}
        {result && "revision" in result ? result.revision : revision}
      </div>
      {!enabled ? (
        <p>{l("当前版本不支持复核。", "Review is unavailable.")}</p>
      ) : (
        <>
          {!result && (
            <div className="reviewActions">
              {evidenceCount > 1 && (
                <button
                  type="button"
                  disabled={pending || index === 0}
                  onClick={() => select(index - 1)}
                >
                  {l("上一条", "Previous")}
                </button>
              )}
              <button
                type="button"
                disabled={pending}
                onClick={() => evidence(projectId, factId, revision, index)}
              >
                {l("查看依据", "View evidence")}
              </button>
              {evidenceCount > 1 && (
                <button
                  type="button"
                  disabled={pending || index + 1 >= evidenceCount}
                  onClick={() => select(index + 1)}
                >
                  {l("下一条", "Next")}
                </button>
              )}
            </div>
          )}
          <div role="status">
            {pending
              ? l("提交中…", "Submitting…")
              : retry
                ? l("未收到可靠回执。", "No reliable receipt.")
                : message}
          </div>
          <div className="reviewActions">
            {result || status === "expired" ? (
              <button type="button" onClick={refresh}>
                {l("刷新", "Refresh")}
              </button>
            ) : retry ? (
              <button
                type="button"
                disabled={pending}
                onClick={() => send(retry.action)}
              >
                {l("重试", "Retry")}
              </button>
            ) : (
              options.map((action) => (
                <button
                  type="button"
                  disabled={pending}
                  key={action}
                  onClick={() => send(action)}
                >
                  {actions[action]}
                </button>
              ))
            )}
          </div>
        </>
      )}
    </article>
  );
}
