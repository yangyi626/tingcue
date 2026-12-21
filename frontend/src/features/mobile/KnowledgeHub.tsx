// SPDX-License-Identifier: AGPL-3.0-only
import { useEffect, useState, useMemo } from "react";
import { native, type Doc } from "./bridge";
import { Icon } from "./SoundArt";
import { Sheet, Picker } from "./Sheet";
import { groupsFor, timeline, type Fact } from "./KnowledgeTimeline";
import type { PassageLink } from "./TipSources";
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

export function KnowledgeMap({
  docs,
  l,
  open,
  add,
}: {
  docs: Doc[];
  l: L;
  open: (
    id: string,
    offset?: number,
    length?: number,
    autoPlay?: boolean,
    target?: { link: PassageLink },
  ) => void;
  add: () => void;
}) {
  const [facts, set] = useState<Fact[]>(),
    [failed, fail] = useState(false);
  const [request, retry] = useState(0);
  const [query, search] = useState("");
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
  }, [docs, request]);
  const groups = useMemo(
    () => groupsFor(docs, facts ?? [], l),
    [docs, facts, l],
  );
  const group = groups.find((g) => g.key === key) ?? groups[0];
  const entries = useMemo(() => (group ? timeline(group) : []), [group]);
  if (failed || !facts)
    return (
      <p role="status">
        {failed
          ? l("图谱暂时无法加载", "Map unavailable")
          : l("正在整理关联…", "Loading…")}
        {failed && (
          <button
            className="kmLink"
            onClick={() => {
              set(undefined);
              fail(false);
              retry(request + 1);
            }}
          >
            {l("重试", "Retry")}
          </button>
        )}
      </p>
    );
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
  const needle = query.trim().toLowerCase();
  const matches = entries
    .map((entry) => ({
      ...entry,
      sources: entry.sources.filter(
        (r) =>
          !needle ||
          [
            r.statement,
            r.concept,
            r.scope,
            r.basis,
            r.method,
            r.quote,
            r.stamp,
            group.files.get(r.id)?.title,
          ].some((s) => s?.toLowerCase().includes(needle)),
      ),
    }))
    .filter((entry) => entry.sources.length);
  const hits = new Set(
    matches.flatMap((entry) => entry.sources.map((r) => r.id)),
  );
  const files = [...group.files.values()].filter(
    (d) => !needle || hits.has(d.id),
  );
  const index = page * 3 < files.length ? page : 0;
  const visible = files.slice(index * 3, index * 3 + 3);
  const selected = visible.find((d) => d.id === focus);
  const rows = selected
    ? matches
        .map((entry) => ({
          ...entry,
          sources: entry.sources.filter((r) => selected.id === r.id),
        }))
        .filter((entry) => entry.sources.length)
    : matches;
  function visit(row: Fact) {
    const citation = row.quote
      ? { offset: row.offset, length: row.length, passage: row.quote }
      : undefined;
    open(row.id, row.offset, row.length, false, {
      link: { id: row.id, updated: row.updated, citation },
    });
  }
  const switchTo = (value: string) => {
    choose(value);
    search("");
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
      <input
        type="search"
        aria-label={l("查找关联要点", "Find related insights")}
        placeholder={l(
          "在本组查找日期、观点或来源",
          "Find a date, insight or source",
        )}
        value={query}
        onChange={(e) => {
          search(e.target.value);
          select("");
          flip(0);
        }}
      />
      {!!files.length && (
        <div className="kmCanvas">
          <button className="kmRoot" onClick={() => select("")}>
            <small>{group.type}</small>
            <strong>{group.name}</strong>
          </button>
          <svg
            viewBox="0 0 300 46"
            preserveAspectRatio="none"
            aria-hidden="true"
          >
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
      )}
      <div className="kmCaption">
        <strong>
          {selected?.title ??
            l(files.length + " 份资料", files.length + " sources")}
        </strong>
        <span>{l(rows.length + " 条要点", rows.length + " insights")}</span>
      </div>
      {selected && (
        <button
          className="kmLink"
          onClick={() =>
            open(selected.id, 0, 0, false, {
              link: { id: selected.id, updated: selected.updated },
            })
          }
        >
          {l("打开资料", "Open source")}
          <Icon name="right" size={16} />
        </button>
      )}
      {!rows.length && needle && (
        <p role="status">{l("没有匹配的要点", "No matching insights")}</p>
      )}
      {!rows.length && !needle && (
        <p>
          {l(
            "点选资料可打开原文。确认保存的要点会在这里显示。",
            "Select a source to open it. Reviewed insights will appear here.",
          )}
        </p>
      )}
      {rows.map(({ fact: row, status, sources }) => (
        <article
          className="kmFact"
          key={JSON.stringify([row.id, row.offset, row.statement])}
        >
          {status && (
            <strong className="kmStatus" data-state={status}>
              {status === "correction"
                ? l("最新更正", "Latest correction")
                : status === "earlier"
                  ? l("早期记录", "Earlier record")
                  : l("冲突待核对", "Check conflict")}
            </strong>
          )}
          <h3>{row.statement}</h3>
          <LogicDetails item={row} l={l} />
          {sources.map((source) => {
            const doc = group.files.get(source.id)!;
            const where =
              source.stamp ||
              (source.page && (source.page > 1 || /\.pdf$/i.test(doc.title))
                ? l("第 " + source.page + " 页", "Page " + source.page)
                : l("字符 ", "Character ") + (source.offset + 1));
            return (
              <button
                className="kmLink"
                key={JSON.stringify([source.id, source.offset])}
                onClick={() => visit(source)}
              >
                <Icon name="doc" size={16} />
                <span>
                  {doc.title}
                  <small>
                    {source.excerpt
                      ? l("原文摘录", "Excerpt")
                      : l("已审核", "Reviewed")}{" "}
                    · {where} ·{" "}
                    {new Date(
                      doc.started || source.created || source.updated,
                    ).toLocaleDateString(l("zh-CN", "en-US"))}
                  </small>
                </span>
                <Icon name="right" size={16} />
              </button>
            );
          })}
        </article>
      ))}
      {facts.some((f) => f.excerpt) && (
        <small>
          {l(
            "摘录取自最近 200 份项目笔记，每份最多查找前 12,000 个字符中的 12 条。请对照原文核实更正。",
            "Excerpts cover up to 12 matches in the first 12,000 characters of each of the latest 200 project notes. Verify changes against the source.",
          )}
        </small>
      )}
      {facts.length === 1000 && (
        <small>
          {l("仅展示最近 1000 条记录。", "Showing the latest 1,000 entries.")}
        </small>
      )}
    </section>
  );
}
