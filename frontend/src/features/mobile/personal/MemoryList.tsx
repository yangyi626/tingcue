import { useEffect, useState } from "react";
import { native, type MobileState } from "../bridge";
import {
  Picker,
  Sheet,
  languages,
  ConfirmAction,
  sceneOptions,
} from "../Sheet";
import { type Localize, errorText } from "./profile";

type Memory = {
  id: string;
  kind: string;
  scene: string;
  lang: string;
  project: string;
  body: string;
  origin: string;
  revision: number;
  status: string;
  sources: { title: string; sample: string; turn: number }[];
};
const empty: Memory = {
  id: "",
  kind: "decision",
  scene: "",
  lang: "",
  project: "",
  body: "",
  origin: "manual",
  revision: 0,
  status: "active",
  sources: [],
};
function SupportingStatements({ item, l }: { item: Memory; l: Localize }) {
  if (!item.sources.length) return null;
  return (
    <details className="memoryEvidence">
      <summary>
        {l("依据的本人发言", "Your supporting statements")} ·{" "}
        {item.sources.length}
      </summary>
      {item.sources.map((source) => (
        <blockquote key={source.turn}>
          <small>{source.title}</small>
          <p>{source.sample}</p>
        </blockquote>
      ))}
    </details>
  );
}

export function MemoryList({
  s,
  l,
  enabled,
  styles,
}: {
  s: MobileState;
  l: Localize;
  enabled: boolean;
  styles: () => void;
}) {
  const [records, set] = useState<Memory[]>([]);
  const [draft, edit] = useState<Memory>();
  const [problem, fail] = useState("");
  const [busy, lock] = useState(false);
  const [discard, ask] = useState(false);
  useEffect(() => {
    let live = true;
    void native<Memory[]>("memory.list")
      .then((data) => {
        if (live) set(data);
      })
      .catch(() => {
        if (live) fail("error");
      });
    return () => {
      live = false;
    };
  }, [s.revision]);
  const kinds = [
    { value: "decision", label: l("决策习惯", "Decision preferences") },
    { value: "experience", label: l("经历", "Experience") },
    { value: "constraint", label: l("约束", "Constraints") },
  ];
  const scenarios = [
    { value: "", label: l("所有场景", "All scenarios") },
    ...sceneOptions(s.ui),
  ];
  const langs = [
    { value: "", label: l("中英文", "Both languages") },
    ...languages,
  ];
  const sameScope = draft
    ? records.filter(
        (item) =>
          item.id !== draft.id &&
          item.kind === draft.kind &&
          item.project === draft.project.trim() &&
          item.scene === draft.scene &&
          item.lang === draft.lang &&
          ["active", "paused"].includes(item.status),
      )
    : [];
  const duplicate = sameScope.find((item) => item.body === draft?.body.trim());
  const conflict =
    draft?.kind === "decision" && draft.status !== "paused" && !duplicate
      ? sameScope.find((item) => item.status === "active")
      : undefined;
  const stale =
    !!draft?.id &&
    !records.some(
      (item) => item.id === draft.id && item.revision === draft.revision,
    );
  const action =
    draft?.status === "pending"
      ? "accept"
      : draft?.status === "invalid"
        ? "detach"
        : "save";
  async function apply(item: Memory, operation: string, replace?: Memory) {
    if (busy) return;
    lock(true);
    fail("");
    try {
      const { id, kind, body, project, lang, scene, revision } = item;
      const next = await native<Memory[]>("memory.apply", {
        id,
        body,
        kind,
        project,
        lang,
        scene,
        replace: replace?.id,
        replaceRevision: replace?.revision,
        action: operation,
        confirmed: operation === "detach",
        expectedRevision: revision,
        opId: crypto.randomUUID(),
      });
      set(next);
      edit(undefined);
    } catch (e) {
      const reason = (e as Error).message;
      fail(reason);
      if (["STALE", "CONFLICT", "DUPLICATE_MEMORY"].includes(reason)) {
        try {
          set(await native<Memory[]>("memory.list"));
        } catch {
          fail("error");
        }
      }
    } finally {
      lock(false);
    }
  }
  function close() {
    if (busy || !draft) return;
    const saved = records.find((item) => item.id === draft.id) ?? empty;
    if (
      (["body", "project", "kind", "scene", "lang"] as const).some(
        (key) => draft[key] !== saved[key],
      )
    )
      ask(true);
    else edit(undefined);
  }
  const warning = problem && (
    <p role="alert">{errorText(new Error(problem), l)}</p>
  );
  return (
    <>
      <small>
        {enabled
          ? l(
              "已启用的记忆可用于会中提示。",
              "Active memories may be used for suggestions.",
            )
          : l(
              "目前仅在本机保存。在数据与隐私中可开启会中使用。",
              "Local only. Enable use in Data & privacy.",
            )}
      </small>
      <button
        className="stagePrimary"
        disabled={busy}
        onClick={() => {
          fail("");
          edit(empty);
        }}
      >
        {l("添加记忆", "Add memory")}
      </button>
      {!draft && warning}
      {records.map((item) => (
        <section key={item.id} className="meSummary">
          <strong>
            {kinds.find((k) => k.value === item.kind)?.label} ·{" "}
            {item.status === "invalid"
              ? l("来源失效", "Source changed")
              : item.status === "pending"
                ? l("待确认", "Pending")
                : item.status === "active"
                  ? l("已启用", "Active")
                  : l("已暂停", "Paused")}
          </strong>
          <p>{item.body}</p>
          <small>
            {[
              item.project,
              scenarios.find((v) => v.value === item.scene)?.label,
              langs.find((v) => v.value === item.lang)?.label,
            ]
              .filter(Boolean)
              .join(" · ")}
          </small>
          <SupportingStatements item={item} l={l} />
          <div className="profilePhoto">
            <button
              disabled={busy}
              onClick={() => {
                fail("");
                edit(item);
              }}
            >
              {item.status === "pending"
                ? l("核对并采纳", "Review")
                : item.status === "invalid"
                  ? l("转为手填", "Make independent")
                  : l("编辑", "Edit")}
            </button>
            {["active", "paused"].includes(item.status) && (
              <button
                disabled={busy}
                onClick={() =>
                  void apply(
                    item,
                    item.status === "active" ? "pause" : "resume",
                  )
                }
              >
                {item.status === "active"
                  ? l("暂停", "Pause")
                  : l("恢复", "Resume")}
              </button>
            )}
            {item.origin === "derived" && item.status === "active" && (
              <ConfirmAction
                l={l}
                disabled={busy}
                label={l("转为手填", "Make independent")}
                title={l("与原会议解除关联？", "Unlink the original meetings?")}
                hint={l(
                  "这条记忆会继续生效，更正原句或删除会议将不再停用它。",
                  "The memory will stay active even if you change or delete the original meetings.",
                )}
                confirm={l("确认转为手填", "Make independent")}
                onConfirm={() => void apply(item, "detach")}
              />
            )}
            {item.status === "pending" ? (
              <button
                disabled={busy}
                onClick={() => void apply(item, "dismiss")}
              >
                {l("忽略", "Dismiss")}
              </button>
            ) : (
              <ConfirmAction
                l={l}
                disabled={busy}
                label={l("忘记", "Forget")}
                title={l("忘记这条记忆？", "Forget this memory?")}
                hint={item.body}
                confirm={l("确认忘记", "Confirm removal")}
                onConfirm={() => void apply(item, "delete")}
              />
            )}
          </div>
        </section>
      ))}
      <button className="stageSecondary" onClick={styles}>
        {l("管理表达习惯", "Manage speaking style")}
      </button>
      {draft && (
        <Sheet
          variant="mePanel"
          title={l("记忆内容", "Memory details")}
          back={l("返回", "Back")}
          close={close}
        >
          {draft.status === "pending" && !stale && (
            <div className="meSummary">
              <small>
                {l(
                  "在不同会议中，你多次表达了相同的取舍。请先核对原句。",
                  "You expressed a consistent preference in different meetings. Review your statements.",
                )}
              </small>
              <SupportingStatements item={draft} l={l} />
            </div>
          )}
          <Picker
            l={l}
            label={l("类别", "Category")}
            value={draft.kind}
            disabled={!!draft.id}
            options={kinds}
            onChange={(kind) => edit({ ...draft, kind })}
          />
          <textarea
            aria-label={l("记忆内容", "Memory text")}
            maxLength={180}
            rows={3}
            value={draft.body}
            onChange={(e) => edit({ ...draft, body: e.target.value })}
          />
          <label className="meInput">
            {l("所属项目（留空通用）", "Project (blank for all)")}
            <input
              maxLength={120}
              value={draft.project}
              onChange={(e) => edit({ ...draft, project: e.target.value })}
            />
          </label>
          <Picker
            l={l}
            label={l("适用场景", "Scenario")}
            value={draft.scene}
            options={scenarios}
            onChange={(scene) => edit({ ...draft, scene })}
          />
          <Picker
            l={l}
            label={l("回复语言", "Response language")}
            value={draft.lang}
            options={langs}
            onChange={(lang) => edit({ ...draft, lang })}
          />
          {stale ? (
            <p role="alert">
              {l(
                "这条记忆或其依据已变化，请返回列表重新核对。",
                "This memory or its evidence changed. Return to the list to review it.",
              )}
            </p>
          ) : (
            warning
          )}
          {action === "detach" && (
            <small>
              {l(
                "转为手填后，将与原会议脱钩。删除会议将不再停用此条记忆。",
                "Saving an independent copy removes the link to the original meeting.",
              )}
            </small>
          )}
          {duplicate && (
            <p role="alert">
              {l(
                "此范围已有相同记忆。可以修改适用范围，或保留原项。",
                "An identical memory already exists in this scope. Change the scope or keep the existing one.",
              )}
            </p>
          )}
          {conflict && (
            <section className="meSummary memoryConflict">
              <strong>
                {l("同一范围已有决策习惯", "Existing preference in this scope")}
              </strong>
              <p>{conflict.body}</p>
              <small>
                {l(
                  "替换会暂停原项。也可以修改项目、场景或语言，让两条记忆分别生效。",
                  "Replacing pauses this preference. Change the project, scenario or language to use both in different situations.",
                )}
              </small>
            </section>
          )}
          <div className="memoryActions">
            {(conflict || duplicate) && (
              <button
                className="stageSecondary"
                disabled={busy || stale}
                onClick={() => {
                  if (action === "accept") void apply(draft, "dismiss");
                  else {
                    fail("");
                    edit(undefined);
                  }
                }}
              >
                {action === "accept"
                  ? l("保留原项并忽略建议", "Keep existing and dismiss")
                  : l("保留原项", "Keep existing")}
              </button>
            )}
            {!duplicate && (
              <button
                className="stagePrimary"
                disabled={!draft.body.trim() || busy || stale}
                onClick={() => void apply(draft, action, conflict)}
              >
                {conflict
                  ? l("确认替换", "Replace")
                  : action === "detach"
                    ? l("确认转为手填", "Save independently")
                    : action === "accept"
                      ? l("确认采纳", "Accept")
                      : l("保存记忆", "Save memory")}
              </button>
            )}
          </div>
          {discard && (
            <Sheet
              title={l("放弃更改？", "Discard changes?")}
              back={l("返回", "Back")}
              close={() => ask(false)}
            >
              <button className="stagePrimary" onClick={() => ask(false)}>
                {l("继续编辑", "Keep editing")}
              </button>
              <button
                className="stageSecondary"
                onClick={() => {
                  ask(false);
                  edit(undefined);
                }}
              >
                {l("放弃更改", "Discard changes")}
              </button>
            </Sheet>
          )}
        </Sheet>
      )}
    </>
  );
}
