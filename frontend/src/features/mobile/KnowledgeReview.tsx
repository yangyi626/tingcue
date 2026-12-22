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
  ) => Promise<boolean>;
  counterpart?: ReviewCard;
  // Local host context from native reviewSides. Never infer either flag from a missing card or a name.
  standalone?: boolean;
  verifiedAlias?: boolean;
  refresh: () => void;
}

export function KnowledgeReview(props: Props) {
  const { card, counterpart: other } = props;
  if (!isReviewCard(card)) return null;
  const counterpart =
    (card.status === "conflict" || card.status === "draft") &&
    canReviewMemory(props.capabilities) &&
    isReviewCard(other) &&
    other.projectId === card.projectId &&
    (other.factId !== card.factId || other.revision !== card.revision) &&
    other.kind === card.kind &&
    (other.subject.trim() === card.subject.trim() ||
      props.verifiedAlias === true) &&
    other.predicate.trim() === card.predicate.trim() &&
    (other.status === "active" || other.status === "conflict")
      ? other
      : undefined;
  // A new pair or a capability change invalidates all prior view acknowledgements.
  return (
    <Revision
      {...props}
      counterpart={counterpart}
      standalone={props.standalone === true && other === undefined}
      key={JSON.stringify([
        card,
        counterpart,
        props.standalone === true && other === undefined,
        canReviewMemory(props.capabilities),
      ])}
    />
  );
}

function Basis({
  card,
  l,
  open,
  disabled,
}: {
  card: ReviewCard;
  l: Props["l"];
  open?: (index: number) => void;
  disabled: boolean;
}) {
  const [index, select] = useState(0);
  const count = card.evidenceCount;
  return (
    <section>
      <div className="factValue">
        {card.negated && <b>{l("否定", "Negated")}</b>}
        {card.tentative && <b>{l("暂定", "Tentative")}</b>}
        <strong>{[card.value, card.unit].filter(Boolean).join(" ")}</strong>
      </div>
      <div>
        {l("依据", "Evidence")} {index + 1} / {count} · {l("修订", "Revision")}{" "}
        {card.revision}
      </div>
      {open && (
        <div className="reviewActions">
          {count > 1 && (
            <button
              type="button"
              disabled={disabled || !index}
              onClick={() => select(index - 1)}
            >
              {l("上一条", "Previous")}
            </button>
          )}
          <button type="button" disabled={disabled} onClick={() => open(index)}>
            {l("查看依据", "View evidence")}
          </button>
          {count > 1 && (
            <button
              type="button"
              disabled={disabled || index + 1 >= count}
              onClick={() => select(index + 1)}
            >
              {l("下一条", "Next")}
            </button>
          )}
        </div>
      )}
    </section>
  );
}

function Revision({
  card,
  capabilities,
  l,
  requestId,
  review,
  evidence,
  counterpart,
  standalone,
  refresh,
}: Props) {
  const [seen, mark] = useState(new Set<string>());
  const [checked, check] = useState(false);
  const [blocked, block] = useState(false);
  const [opening, show] = useState(false);
  const conflict = card.status === "conflict";
  const paired = conflict || (card.status === "draft" && !standalone);
  const compared =
    counterpart && seen.size === card.evidenceCount + counterpart.evidenceCount;
  const unavailable = blocked || (paired && !counterpart);
  async function open(side: ReviewCard, index: number) {
    if (opening || unavailable || !enabled || pending || result || retry)
      return;
    show(true);
    try {
      const viewed = await evidence(
        side.projectId,
        side.factId,
        side.revision,
        index,
      );
      if (viewed !== true) block(true);
      else
        mark((prior) =>
          new Set(prior).add([side.factId, side.revision, index].join("/")),
        );
    } catch {
      block(true);
    } finally {
      show(false);
    }
  }
  const [result, receive] = useState<ReviewResult>();
  const [retry, remember] = useState<MemoryReview>();
  const [pending, wait] = useState(false);
  const sending = useRef(false);
  const enabled = canReviewMemory(capabilities);
  const { projectId, factId, revision, status } = card;
  const canOpen = enabled && !unavailable && !result && !retry && !pending;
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
    confirm: paired
      ? l("确认此候选", "Confirm this candidate")
      : l("确认", "Confirm"),
    reject: paired
      ? l("否决此候选", "Reject this candidate")
      : l("否决", "Reject"),
    disable: l("停用", "Disable"),
    revoke: l("撤销", "Revoke"),
  };
  const options: MemoryReview["action"][] =
    status === "active"
      ? ["disable", "revoke"]
      : (status === "draft" && !paired) || (paired && compared && checked)
        ? card.tentative
          ? ["reject"]
          : ["confirm", "reject"]
        : [];
  async function send(action: MemoryReview["action"]) {
    if (
      !enabled ||
      unavailable ||
      opening ||
      sending.current ||
      result ||
      !options.includes(action)
    )
      return;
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
      ? result.status === "conflict"
        ? l(
            "争议已登记，请刷新并核对双方依据。",
            "Conflict recorded. Refresh to compare both sources.",
          )
        : labels[result.status]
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

      {paired && <b>{l("此候选", "Candidate")}</b>}
      <Basis
        card={card}
        l={l}
        open={canOpen ? (i) => open(card, i) : undefined}
        disabled={opening}
      />
      {counterpart && !blocked && !result && (
        <>
          <b>
            {conflict
              ? l("另一方", "Other record")
              : l("前次结论", "Previous record")}
          </b>
          <div>{counterpart.subject}</div>
          <Basis
            card={counterpart}
            l={l}
            open={canOpen ? (i) => open(counterpart, i) : undefined}
            disabled={opening}
          />
          <label>
            <input
              type="checkbox"
              checked={checked}
              disabled={!compared || opening || pending || !!retry}
              onChange={(e) => check(e.currentTarget.checked)}
            />
            {l(
              "我已查看并核对双方全部原文和修订版本",
              "I checked all sources and revisions for both records",
            )}
          </label>
          {conflict && (
            <p>
              {l(
                "否决此候选后，仍无已确认的现值。",
                "Rejecting this candidate leaves no confirmed value.",
              )}
            </p>
          )}
        </>
      )}
      {!result && card.tentative && (
        <p>
          {l(
            "提议暂不能生效，请等待明确结论。",
            "A proposal needs a definite decision before it can take effect.",
          )}
        </p>
      )}
      {!enabled ? (
        <p>{l("当前版本不支持复核。", "Review is unavailable.")}</p>
      ) : (
        <>
          {unavailable && (
            <p>
              {l(
                "缺少可核验的依据，请刷新。",
                "Evidence unavailable. Refresh to check again.",
              )}
            </p>
          )}
          <div role="status">
            {pending
              ? l("提交中…", "Submitting…")
              : retry
                ? l("未收到可靠回执。", "No reliable receipt.")
                : message}
          </div>
          <div className="reviewActions">
            {retry ? (
              <button
                type="button"
                disabled={pending}
                onClick={() => send(retry.action)}
              >
                {l("重试", "Retry")}
              </button>
            ) : (
              <>
                {!result &&
                  !unavailable &&
                  options.map((action) => (
                    <button
                      type="button"
                      disabled={pending || opening}
                      key={action}
                      onClick={() => send(action)}
                    >
                      {actions[action]}
                    </button>
                  ))}
                {(result || unavailable || status === "expired" || paired) && (
                  <button
                    type="button"
                    disabled={pending || opening}
                    onClick={refresh}
                  >
                    {l("刷新", "Refresh")}
                  </button>
                )}
              </>
            )}
          </div>
        </>
      )}
    </article>
  );
}
