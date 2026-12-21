import { useEffect, useRef, useState } from "react";
import { ConfirmAction, Sheet, sceneOptions } from "../Sheet";
import { Icon } from "../SoundArt";
import { Dialogue } from "./StudyExchange";
import {
  topic,
  type StudyLink,
  type StudyAction,
  type Skill,
} from "./learning";
import type { Localize } from "./profile";
import type { MobileState } from "../bridge";

export function methodState(c: Skill, l: Localize) {
  if (c.status === "pending")
    return c.before ? l("建议调整", "Update") : l("新方法", "New method");
  if (c.status === "conflict")
    return l("有相反依据，已停用", "Conflicting evidence · off");
  if (c.status === "paused")
    return c.wrong
      ? l("反馈有误，已暂停", "Flagged as wrong · paused")
      : l("已暂停", "Paused");
  if (c.expired) return l("已过期", "Expired");
  return c.ready ? l("已确认", "Approved") : l("等待同步", "Sync pending");
}
export function LearningMethod({
  c,
  s,
  l,
  busy,
  problem,
  act,
  openSource,
  close,
  paused,
}: {
  c: Skill;
  s: MobileState;
  l: Localize;
  busy: boolean;
  problem: string;
  act: StudyAction;
  openSource: StudyLink;
  close: () => void;
  paused: boolean;
}) {
  const [draft, edit] = useState(c.method);
  const [editing, show] = useState(false);
  const editor = useRef<HTMLFieldSetElement>(null);
  useEffect(() => {
    if (editing) {
      editor.current
        ?.querySelector<HTMLInputElement>("input:checked")
        ?.focus({ preventScroll: true });
      editor.current?.scrollIntoView({ block: "center" });
    }
  }, [editing]);
  const pending = c.status === "pending";
  const writable = s.learningLab && !paused && s.phase === "idle";
  const changed = draft !== c.method;
  const scope = [
    c.project,
    sceneOptions(s.ui).find((opt) => opt.value === c.scene)?.label,
    c.lang === "zh" ? "中文" : "English",
  ]
    .filter(Boolean)
    .join(" · ");
  const revise = (action: string, extras: Record<string, unknown> = {}) =>
    void act("review", c.revision, { action, id: c.id, ...extras });
  const left = editing ? c.method : c.before;
  return (
    <Sheet
      variant="mePanel studySheet studyFull"
      title={
        pending ? l("核对方法", "Review method") : l("我的方法", "My method")
      }
      close={close}
      back={l("返回", "Back")}
    >
      <div className="studyStack">
        <div className="studyLead">
          <div className="studyMeta">
            <span>{topic(c.goal, l)}</span>
            <span>
              {methodState(c, l)}
              {!pending && " · v" + c.revision}
            </span>
          </div>
          {left && (
            <div className="studyOld">
              <span>{l("原来", "Before")}</span>
              {left}
            </div>
          )}
          <h3>{draft}</h3>
          <p>{c.boundary}</p>
          {c.owner === "user" && (
            <small>{l("本人修改", "Edited by you")}</small>
          )}
        </div>
        <section className="studyPaper">
          <h3>{l("适用范围", "When to use")}</h3>
          <p>{scope}</p>
          <small>
            {l(
              "仅限相同角色和同一份参考资料",
              "Same role and pinned material only",
            )}{" "}
            · {c.anchor}
          </small>
          {c.lastUsed > 0 && (
            <small>
              {l("上次引用", "Last used")} ·{" "}
              {new Date(c.lastUsed).toLocaleDateString(s.ui)}
            </small>
          )}
          {c.status === "conflict" && (
            <p className="studyWarning">
              {l(
                "遇到了相反做法。请核对原句，或忘记后重新学习。",
                "A later exchange contradicts this method. Verify the quotes or forget and learn again.",
              )}
            </p>
          )}
        </section>
        {editing && (
          <fieldset className="studyPaper studyEdit" ref={editor}>
            <legend>{l("选择更符合你的说法", "Choose your wording")}</legend>
            {c.choices.map((text) => (
              <label key={text}>
                <input
                  type="radio"
                  name="study-method"
                  checked={draft === text}
                  onChange={() => edit(text)}
                />
                {text}
              </label>
            ))}
            <small>
              {l(
                "只能调整说法。本人修改后，Hermes 不会自行改写这条方法。",
                "Only the phrasing can change. Hermes won’t revise your own edits.",
              )}
            </small>
          </fieldset>
        )}
        <section className="studyStack">
          <h3>
            {l("会议依据", "Evidence")} · {c.sources.length}
          </h3>
          <small>{c.reasoning}</small>
          {c.sources.map((source, i) => (
            <article className="studyPaper" key={source.doc}>
              <div className="studyMeta">
                <span>
                  {source.role === "counter"
                    ? l("反例", "Counterexample")
                    : l("依据 ", "Example ") + (i + 1)}
                </span>
                {source.started > 0 && (
                  <time>
                    {new Date(source.started).toLocaleString(s.ui, {
                      month: "short",
                      day: "numeric",
                      hour: "2-digit",
                      minute: "2-digit",
                    })}
                  </time>
                )}
              </div>
              <strong>{source.title}</strong>
              <Dialogue pair={{ S: source.signal, A: source.response }} l={l} />
              <button className="studyLink" onClick={() => openSource(source)}>
                {l("定位到原句", "Open quote")} <Icon name="right" size={15} />
              </button>
            </article>
          ))}
        </section>
        {!pending && c.history.length > 0 && (
          <details className="studyPaper">
            <summary>
              {l("历史版本", "Version history")} · {c.history.length}
            </summary>
            {c.history.map((row) => (
              <div className="studyPrevious" key={row.revision}>
                <strong>v{row.revision}</strong>
                <span>{row.method}</span>
                <small>{row.boundary}</small>
                {writable &&
                  c.status !== "conflict" &&
                  row.status === "active" && (
                    <ConfirmAction
                      l={l}
                      label={l("恢复 v", "Restore v") + row.revision}
                      title={l("恢复这个版本？", "Restore this version?")}
                      hint={l(
                        "将重新核对原句，确认后创建一个新版本。",
                        "We’ll verify the sources and create a new revision.",
                      )}
                      confirm={l("确认恢复", "Confirm restore")}
                      disabled={busy}
                      className="studyLink"
                      onConfirm={() =>
                        revise("restore", { from: row.revision })
                      }
                    />
                  )}
              </div>
            ))}
          </details>
        )}
        {problem && <p role="alert">{problem}</p>}
        {pending ? (
          <button
            className="studyLink"
            disabled={busy}
            onClick={() => revise("ignore")}
          >
            {l("忽略这组依据", "Dismiss these examples")}
          </button>
        ) : (
          <ConfirmAction
            l={l}
            label={l("忘记这条方法", "Forget method")}
            title={l("忘记这条方法？", "Forget this method?")}
            hint={l(
              "移除所有版本、关联的学习片段和评价。原始会议保留。",
              "Removes all versions, linked exchanges and ratings. Original meetings stay.",
            )}
            confirm={l("确认忘记", "Forget")}
            disabled={busy}
            className="studyDanger"
            onConfirm={() => revise("forget")}
          />
        )}
        {pending && (
          <small>
            {l(
              "仅在开启会中使用后，从下场匹配的会议开始生效。",
              "Applies at the next matching meeting only if live use is enabled.",
            )}
          </small>
        )}
        <div className="studyActions studyFooter">
          {writable &&
            c.status !== "conflict" &&
            (editing ? (
              <>
                <button
                  disabled={busy || !changed}
                  className="stagePrimary"
                  onClick={() =>
                    revise(pending ? "approve" : "edit", {
                      method: draft,
                    })
                  }
                >
                  {c.status === "paused"
                    ? l("保存并保持暂停", "Save and keep paused")
                    : l("保存并确认", "Approve edit")}
                </button>
                <button
                  className="stageSecondary"
                  onClick={() => {
                    show(false);
                    edit(c.method);
                  }}
                >
                  {l("取消修改", "Cancel edit")}
                </button>
              </>
            ) : (
              <>
                {pending && (
                  <button
                    disabled={busy}
                    className="stagePrimary"
                    onClick={() => revise("approve")}
                  >
                    {l("确认方法", "Approve method")}
                  </button>
                )}
                {c.expired && !pending && (
                  <button
                    disabled={busy}
                    className="stagePrimary"
                    onClick={() =>
                      revise("edit", { method: c.method, expires: 0 })
                    }
                  >
                    {c.status === "paused"
                      ? l("重新确认并保持暂停", "Renew and keep paused")
                      : l("重新确认", "Renew method")}
                  </button>
                )}
                {c.status === "paused" && !c.expired && (
                  <button
                    disabled={busy}
                    className="stagePrimary"
                    onClick={() => revise("resume")}
                  >
                    {l("恢复使用", "Resume method")}
                  </button>
                )}
                {!c.expired && (
                  <button className="stageSecondary" onClick={() => show(true)}>
                    {l("修改说法", "Change wording")}
                  </button>
                )}
              </>
            ))}
          {c.status === "active" && !editing && (
            <button
              className="stageSecondary"
              disabled={busy}
              onClick={() => revise("pause")}
            >
              {l("暂停方法", "Pause method")}
            </button>
          )}
        </div>
      </div>
    </Sheet>
  );
}
