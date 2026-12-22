// SPDX-License-Identifier: AGPL-3.0-only
import { useEffect, useState } from "react";
import { native } from "./bridge";
import { KnowledgeReview } from "./KnowledgeReview";
import {
  canReviewMemory,
  isReviewCard,
  memorySchemaVersion,
  type MemoryCapabilities,
  type ReviewCard,
} from "./memoryContract";
import { ConfirmAction, Picker, Sheet } from "./Sheet";
import { Icon } from "./SoundArt";
import "./project-memory.css";

type Localize = (zh: string, en: string) => string;
interface Board {
  enabled: boolean;
  projectId: string;
  projects: { id: string; name: string }[];
  sources: {
    docId: string;
    version: number;
    title: string;
    bound: boolean;
    assigned?: boolean;
  }[];
  reviews: {
    card: ReviewCard;
    counterpart?: ReviewCard | null;
    standalone?: boolean;
    verifiedAlias?: boolean;
    requestId: string;
  }[];
}

function valid(board: Board) {
  if (board.enabled === false) return true;
  return (
    board.enabled === true &&
    Array.isArray(board.projects) &&
    board.projects.every(
      (p) => typeof p.id === "string" && p.id && typeof p.name === "string",
    ) &&
    board.projects.some((p) => p.id === board.projectId) &&
    Array.isArray(board.sources) &&
    board.sources.every(
      (s) =>
        typeof s.docId === "string" &&
        s.docId &&
        typeof s.title === "string" &&
        Number.isSafeInteger(s.version) &&
        s.version > 0 &&
        typeof s.bound === "boolean",
    ) &&
    Array.isArray(board.reviews) &&
    board.reviews.every(
      (r) =>
        isReviewCard(r.card) &&
        r.card.projectId === board.projectId &&
        (r.counterpart == null ||
          (isReviewCard(r.counterpart) &&
            r.counterpart.projectId === board.projectId)),
    )
  );
}

export function ProjectMemory({
  capabilities,
  epoch,
  revision,
  l,
}: {
  capabilities?: MemoryCapabilities;
  epoch?: number;
  revision: number;
  l: Localize;
}) {
  const [open, show] = useState(false);
  const [generation, reload] = useState(0);
  if (
    capabilities?.schemaVersion !== memorySchemaVersion ||
    !Array.isArray(capabilities.operations) ||
    !capabilities.operations.includes("memory.manage")
  )
    return null;
  const title = l("项目记忆", "Project memory");
  return (
    <>
      <button
        type="button"
        className="sheetField"
        aria-haspopup="dialog"
        aria-expanded={open}
        onClick={() => show(true)}
      >
        <Icon name="shield" />
        <span>{title}</span>
        <Icon name="right" size={16} />
      </button>
      {open && (
        <Sheet
          variant="projectMemory"
          title={title}
          close={() => show(false)}
          back={l("关闭", "Close")}
        >
          {/* Never retain evidence acknowledgements across an authority, source or epoch change. */}
          <MemoryBoard
            key={JSON.stringify([
              generation,
              epoch,
              revision,
              capabilities.operations,
            ])}
            capabilities={capabilities}
            l={l}
            refresh={() => reload((n) => n + 1)}
          />
        </Sheet>
      )}
    </>
  );
}

function MemoryBoard({
  capabilities,
  l,
  refresh,
}: {
  capabilities: MemoryCapabilities;
  l: Localize;
  refresh: () => void;
}) {
  const [board, set] = useState<Board>();
  const [busy, wait] = useState(false);
  const [failed, fail] = useState(false);
  const [name, edit] = useState("");
  const [doc, pick] = useState("");
  const [destination, choose] = useState("");
  useEffect(() => {
    let current = true;
    void native<Board>("memory.board")
      .then((data) => {
        if (!current) return;
        if (valid(data)) set(data);
        else fail(true);
      })
      .catch(() => {
        if (current) fail(true);
      });
    return () => {
      current = false;
    };
  }, []);
  async function change(action: string, input: Record<string, unknown>) {
    if (busy) return;
    wait(true);
    try {
      await native("memory." + action, input);
      refresh();
    } catch {
      fail(true);
    }
  }
  if (failed)
    return (
      <>
        <p role="alert">
          {l(
            "无法确认当前状态，请刷新后核对。",
            "Status unavailable. Refresh to check again.",
          )}
        </p>
        <button type="button" onClick={refresh}>
          {l("刷新", "Refresh")}
        </button>
      </>
    );
  if (!board || busy) return <p role="status">{l("处理中…", "Working…")}</p>;
  const toggle = (
    <button
      type="button"
      onClick={() => void change("enable", { enabled: !board.enabled })}
    >
      {board.enabled
        ? l("关闭项目记忆", "Turn off project memory")
        : l("开启项目记忆", "Turn on project memory")}
    </button>
  );
  const scope = (
    <p className="sheetHint">
      {l(
        "能打开本机应用的人都可以查看项目记忆。逐份授权提炼后，只有你确认的事实会用于当前项目的实时回答。",
        "Anyone with access to this app on this device can view project memory. Choose each source separately. Only confirmed facts can inform live answers for the current project.",
      )}
    </p>
  );
  if (!board.enabled)
    return (
      <>
        {scope}
        {toggle}
      </>
    );
  const { projectId, projects, sources, reviews } = board;
  const current = projects.find((p) => p.id === projectId)!;
  const project = (name: string) => name || l("未分组", "Ungrouped");
  const projectLabel = (item: Board["projects"][number]) =>
    projects.some(
      (p) => p.id !== item.id && project(p.name) === project(item.name),
    )
      ? project(item.name) + " · " + item.id
      : project(item.name);
  const currentLabel = projectLabel(current);
  const targets = projects.filter((p) => p.id !== projectId);
  const target = targets.find((p) => p.id === destination);
  const available = current.name
    ? sources
    : sources.filter((s) => s.bound || s.assigned === true);
  const source = available.find((s) => s.docId === doc);
  const sourceLabel =
    source && sources.some((s) => s.docId !== doc && s.title === source.title)
      ? source.title + " · " + doc
      : source?.title;
  const label = name.trim();
  return (
    <>
      {scope}
      <Picker
        label={l("当前项目", "Current project")}
        value={projectId}
        caption={currentLabel}
        l={l}
        options={projects.map((p) => ({
          value: p.id,
          label: project(p.name),
          hint: p.id,
        }))}
        onChange={(id) => void change("select", { projectId: id })}
      />
      <details>
        <summary>{l("管理项目", "Manage projects")}</summary>
        <label className="fieldBlock">
          <span className="fieldLabel">{l("项目名称", "Project name")}</span>
          <input
            type="text"
            value={name}
            maxLength={120}
            onChange={(e) => edit(e.target.value)}
          />
        </label>
        <div className="memoryActions">
          <button
            type="button"
            disabled={!label}
            onClick={() => void change("create", { name: label })}
          >
            {l("新建项目", "Create project")}
          </button>
          {current.name && (
            <button
              type="button"
              disabled={!label || label === current.name}
              onClick={() => void change("rename", { projectId, name: label })}
            >
              {l("重命名当前项目", "Rename current project")}
            </button>
          )}
        </div>
      </details>
      {!current.name && (
        <p className="sheetHint">
          {l(
            "请先新建或选择一个项目，再授权提炼。",
            "Create or select a project before allowing extraction.",
          )}
        </p>
      )}
      {!!available.length && (
        <Picker
          label={l("资料授权", "Source permissions")}
          value={doc}
          caption={sourceLabel}
          l={l}
          options={available.map((s) => ({
            value: s.docId,
            label: s.title,
            hint:
              (s.bound ? l("已授权", "Allowed") : l("未授权", "Not allowed")) +
              " · " +
              s.docId,
          }))}
          onChange={(id) => {
            pick(id);
            choose("");
          }}
        />
      )}
      {source && (source.bound || !!current.name) && (
        <ConfirmAction
          key={source.docId}
          l={l}
          title={
            source.bound
              ? l("撤销来源授权？", "Revoke source access?")
              : l("授权并提炼？", "Allow extraction?")
          }
          label={
            source.bound
              ? l("撤销来源授权", "Revoke source access")
              : l("授权并提炼", "Allow extraction")
          }
          confirm={
            source.bound
              ? l("确认撤销", "Confirm revocation")
              : l("确认授权", "Allow")
          }
          hint={
            source.bound
              ? l(
                  "当前项目将停止使用这份资料和同源副本。",
                  "This project will stop using this source and its copies.",
                ) +
                " " +
                sourceLabel +
                " · " +
                currentLabel
              : l(
                  "将资料绑定到当前项目并提炼待复核的事实。",
                  "Link this source to the current project and extract drafts for review.",
                ) +
                " " +
                sourceLabel +
                " → " +
                currentLabel
          }
          onConfirm={() =>
            void change(source.bound ? "revoke" : "extract", {
              projectId,
              docId: source.docId,
              version: source.version,
            })
          }
        />
      )}
      {source?.assigned === true && targets.length > 0 && (
        <>
          <Picker
            label={l("移动到项目", "Move to project")}
            value={destination}
            caption={target && projectLabel(target)}
            l={l}
            options={targets.map((p) => ({
              value: p.id,
              label: project(p.name),
              hint: p.id,
            }))}
            onChange={choose}
          />
          {target && (
            <ConfirmAction
              key={JSON.stringify([doc, source.version, target.id])}
              l={l}
              label={l("移动资料", "Move source")}
              title={l("移动这份资料？", "Move this source?")}
              hint={[
                sourceLabel,
                currentLabel + " → " + projectLabel(target),
                l(
                  "原项目中依赖这份资料的事实将失效，其他同源副本留在原项目。",
                  "Facts based on this source will no longer apply in the original project. Other copies stay there.",
                ),
                target.name
                  ? l(
                      "请在目标项目重新授权提炼。",
                      "Allow extraction again in the destination project.",
                    )
                  : l(
                      "未分组资料需先移入具名项目，才能重新授权提炼。",
                      "Move this source to a named project before allowing extraction again.",
                    ),
              ].join(" ")}
              confirm={l("确认移动", "Confirm move")}
              onConfirm={() =>
                void change("move", {
                  projectId,
                  docId: source.docId,
                  version: source.version,
                  targetProjectId: target.id,
                })
              }
            />
          )}
        </>
      )}
      <div className="memoryHeading">
        <strong>{l("事实与历史", "Facts and history")}</strong>
        <button type="button" onClick={refresh}>
          {l("刷新", "Refresh")}
        </button>
      </div>
      {!canReviewMemory(capabilities) ? (
        <p>
          {l(
            "暂时无法复核，请刷新。",
            "Review unavailable. Refresh to try again.",
          )}
        </p>
      ) : !reviews.length ? (
        <p className="sheetHint">
          {current.name && available.some((s) => !s.bound)
            ? l(
                "暂无事实。请先选择资料并授权提炼。",
                "No facts yet. Choose a source and allow extraction.",
              )
            : l("暂无可见事实。", "No visible facts yet.")}
        </p>
      ) : (
        reviews.map(
          ({ card, counterpart, standalone, verifiedAlias, requestId }) => (
            <KnowledgeReview
              key={card.factId + "/" + card.revision}
              card={card}
              counterpart={counterpart ?? undefined}
              standalone={standalone}
              verifiedAlias={verifiedAlias}
              l={l}
              capabilities={capabilities}
              requestId={() => requestId}
              review={(command) => native("memory.review", { ...command })}
              evidence={(projectId, factId, revision, index) =>
                native("memory.evidence", {
                  projectId,
                  factId,
                  revision,
                  index,
                })
              }
              refresh={refresh}
            />
          ),
        )
      )}
      {toggle}
    </>
  );
}
