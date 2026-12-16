// SPDX-License-Identifier: AGPL-3.0-only
import { useEffect, useState } from "react";
import { native, type Doc } from "./bridge";
import { Icon } from "./SoundArt";
import { Sheet, Picker } from "./Sheet";
import "./knowledge-hub.css";

type L = (zh: string, en: string) => string;
type Source = Pick<Doc, "id" | "title"> & { kind?: string };
export function sourceType(doc: Source, l: L) {
  if (doc.id.startsWith("rec-")) return l("录音整理", "Recording notes");
  if (doc.id.startsWith("web-")) return l("网页", "Web");
  if (doc.id.startsWith("media-")) return l("音视频转写", "Transcript");
  if (doc.kind === "markdown") return "Markdown";
  return (
    doc.title.match(/\.(csv|tsv|json|md|txt|pdf)$/i)?.[1].toUpperCase() ??
    l("文件", "File")
  );
}
export const logicFields = ["concept", "basis", "scope", "method"] as const;
export type Logic = Partial<Record<(typeof logicFields)[number], string>>;
export function logicLabel(field: (typeof logicFields)[number], l: L) {
  return {
    concept: l("概念", "Concept"),
    basis: l("判断依据", "Evidence"),
    scope: l("适用条件", "When"),
    method: l("具体做法", "Action"),
  }[field];
}
export function LogicDetails({ item, l }: { item: Logic; l: L }) {
  return (
    <span className="logicLines">
      {logicFields.map((key) =>
        item[key] ? (
          <span key={key}>
            <b>{logicLabel(key, l)}</b>
            {item[key]}
          </span>
        ) : null,
      )}
    </span>
  );
}
export function ImportLink({
  disabled,
  l,
  saved,
  project,
}: {
  disabled: boolean;
  l: L;
  saved: (id: string) => void;
  project: string;
}) {
  const [show, set] = useState(false),
    [value, change] = useState(""),
    [busy, wait] = useState(false),
    [error, report] = useState("");
  const close = () => {
    if (busy) {
      void native("link.cancel").catch(() => {});
      return;
    }
    set(false);
    report("");
    change("");
  };
  async function submit() {
    if (busy || disabled) return;
    report("");
    wait(true);
    try {
      const id = await native<string>("link.import", {
        url: value.trim(),
        project,
        confirmed: true,
      });
      set(false);
      change("");
      saved(id);
    } catch (e) {
      const code = (e as Error).message;
      if (code === "importCancelled") set(false);
      else
        report(
          code === "linkInvalid"
            ? l("请输入公开的 HTTPS 网页地址。", "Enter a public HTTPS page.")
            : l(
                "未能读取正文。仅支持公开静态网页，可尝试复制正文写笔记。",
                "No readable article. Try copying the text into a note.",
              ),
        );
    } finally {
      wait(false);
    }
  }
  return (
    <>
      <button type="button" onClick={() => set(true)} disabled={disabled}>
        <Icon name="globe" size={18} />
        {l("网页链接", "Link")}
      </button>
      {show && (
        <Sheet
          variant="imageSheet"
          title={l("导入网页", "Import web page")}
          back={l("关闭", "Close")}
          close={close}
        >
          <label className="fieldBlock">
            <span className="fieldLabel">
              {l("公开网页地址", "Public URL")}
            </span>
            <input
              type="url"
              autoComplete="off"
              maxLength={2048}
              placeholder="https://…"
              value={value}
              disabled={busy}
              onChange={(e) => change(e.target.value)}
            />
          </label>
          <small>
            {l(
              "手机将访问该网站并保存正文。仅支持公开 HTTPS 文章，不含登录页或视频播放页。请勿粘贴带私密凭证的链接。",
              "Your phone will fetch and save a public HTTPS article. Avoid private links, sign-ins and video pages.",
            )}
          </small>
          {error && <p role="alert">{error}</p>}
          <button
            className="stagePrimary"
            disabled={busy || disabled || !value.trim()}
            onClick={() => void submit()}
          >
            {busy
              ? l("正在读取…", "Reading…")
              : l("读取并保存", "Fetch and save")}
          </button>
          {busy && (
            <button className="stageSecondary" onClick={close}>
              {l("取消导入", "Cancel import")}
            </button>
          )}
        </Sheet>
      )}
    </>
  );
}

type Fact = Logic & {
  id: string;
  updated: number;
  statement: string;
  offset: number;
  length: number;
};
type Group = {
  key: string;
  name: string;
  type: string;
  files: Map<string, Doc>;
  facts: Fact[];
};
function groupsFor(docs: Doc[], facts: Fact[], l: L) {
  const current = new Map(
    docs
      .filter((d) => d.enabled !== false && d.kind !== "recording")
      .map((d) => [d.id, d]),
  );
  const map = new Map<string, Group>();
  function add(type: string, name: string, doc: Doc, fact?: Fact) {
    const key = type + "-" + name.trim().toLowerCase();
    let group = map.get(key);
    if (!group) {
      group = { key, name, type, files: new Map(), facts: [] };
      map.set(key, group);
    }
    group.files.set(doc.id, doc);
    if (fact) group.facts.push(fact);
  }
  for (const row of facts) {
    const d = current.get(row.id);
    if (!d || row.updated !== d.updated) continue;
    if (row.concept) add(l("概念", "Concept"), row.concept, d, row);
    else if (!d.project) add(l("资料", "File"), d.title, d, row);
    if (d.project) add(l("项目", "Project"), d.project, d, row);
  }
  for (const d of current.values())
    if (d.project) add(l("项目", "Project"), d.project, d);
  return [...map.values()].sort(
    (a, b) => b.files.size - a.files.size || b.facts.length - a.facts.length,
  );
}

export function KnowledgeMap({
  docs,
  l,
  open,
  add,
}: {
  docs: Doc[];
  l: L;
  open: (id: string, offset?: number, length?: number) => void;
  add: () => void;
}) {
  const [facts, set] = useState<Fact[]>(),
    [failed, fail] = useState(false);
  const [key, choose] = useState(""),
    [focus, select] = useState(""),
    [page, flip] = useState(0);
  useEffect(() => {
    let active = true;
    void native<Fact[]>("knowledge.graph")
      .then((rows) => {
        if (active) {
          set(rows);
          fail(false);
        }
      })
      .catch(() => {
        if (active) fail(true);
      });
    return () => {
      active = false;
    };
  }, [docs]);
  if (failed || !facts)
    return (
      <p role="status">
        {failed
          ? l("图谱暂时无法加载", "Map unavailable")
          : l("正在整理关联…", "Loading…")}
      </p>
    );
  const groups = groupsFor(docs, facts, l);
  const group = groups.find((g) => g.key === key) ?? groups[0];
  if (!group)
    return (
      <section className="mapEmpty">
        <Icon name="library" size={36} />
        <h3>{l("从一份资料开始", "Start with a source")}</h3>
        <p>
          {l(
            "打开文件，提炼并保存知识要点，或给资料设置项目。相同概念或同一项目的资料会在这里连接。",
            "Save insights or assign a project to connect sources by shared concepts or projects.",
          )}
        </p>
        <button className="stagePrimary" onClick={add}>
          {l("查看我的资料", "Browse my files")}
        </button>
      </section>
    );
  const files = [...group.files.values()];
  const index = page * 3 < files.length ? page : 0;
  const visible = files.slice(index * 3, index * 3 + 3);
  const selected = visible.find((d) => d.id === focus);
  const rows = group.facts.filter((r) => !selected || selected.id === r.id);
  const switchTo = (value: string) => {
    choose(value);
    select("");
    flip(0);
  };
  return (
    <section className="km">
      <Picker
        label={l("图谱中心", "Center")}
        l={l}
        options={groups.map((g) => ({
          value: g.key,
          label: g.name,
          hint: g.type + " · " + g.files.size,
        }))}
        value={group.key}
        onChange={switchTo}
      />
      <div className="kmCanvas">
        <button className="kmRoot" onClick={() => select("")}>
          <small>{group.type}</small>
          <strong>{group.name}</strong>
        </button>
        <svg viewBox="0 0 300 46" preserveAspectRatio="none" aria-hidden="true">
          {visible.map((file, i) => {
            const x = ((i + 0.5) * 300) / visible.length;
            return (
              <path
                key={file.id}
                d={"M150 0 C150 26 " + x + " 14 " + x + " 46"}
                stroke={file.id === selected?.id ? "#275bfb" : "#96b3eb"}
                fill="none"
                strokeWidth="1.7"
              />
            );
          })}
        </svg>
        <div className="kmLeaves">
          {visible.map((d) => (
            <button
              key={d.id}
              aria-pressed={selected?.id === d.id}
              onClick={() => select(d.id === selected?.id ? "" : d.id)}
            >
              <Icon
                name={
                  d.id.startsWith("media-")
                    ? "audio"
                    : d.id.startsWith("web-")
                      ? "globe"
                      : "doc"
                }
                size={17}
              />
              <span>{d.title}</span>
            </button>
          ))}
        </div>
        {files.length > 3 && (
          <div className="kmPages">
            {[index - 1, index + 1].map((n, i) => (
              <button
                key={i}
                disabled={n < 0 || n * 3 >= files.length}
                onClick={() => {
                  select("");
                  flip(n);
                }}
              >
                {i ? l("下一组", "Next") : l("上一组", "Previous")}
              </button>
            ))}
          </div>
        )}
      </div>
      <div className="kmCaption">
        <strong>
          {selected?.title ??
            l(files.length + " 份资料", files.length + " sources")}
        </strong>
        <span>{l(rows.length + " 条要点", rows.length + " insights")}</span>
      </div>
      {selected && (
        <button className="kmLink" onClick={() => open(selected.id)}>
          {l("打开资料", "Open source")}
          <Icon name="right" size={16} />
        </button>
      )}
      {!rows.length && (
        <p>
          {l(
            "点选资料可打开原文。确认保存的要点会在这里显示。",
            "Select a source to open it. Reviewed insights will appear here.",
          )}
        </p>
      )}
      {rows.map((row, i) => (
        <article className="kmFact" key={i}>
          <h3>{row.statement}</h3>
          <LogicDetails item={row} l={l} />
          <button
            className="kmLink"
            onClick={() => open(row.id, row.offset, row.length)}
          >
            <Icon name="doc" size={16} />
            <span>{group.files.get(row.id)?.title}</span>
            <Icon name="right" size={16} />
          </button>
        </article>
      ))}
      {facts.length === 1000 && (
        <small>
          {l("仅展示最近 1000 条要点。", "Showing the latest 1,000 insights.")}
        </small>
      )}
    </section>
  );
}
