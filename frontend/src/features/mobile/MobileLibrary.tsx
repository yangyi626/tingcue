import { ProjectMemory } from "./ProjectMemory";
import { KnowledgeMap, ImportLink, sourceType } from "./KnowledgeHub";
import type { PassageLink } from "./TipSources";
import { useState, useEffect, useMemo } from "react";
import { SourceDeleteSheet } from "./SourceDeleteSheet";
import { ImageImport } from "./ImageImport";
import { Icon } from "./SoundArt";
import { native, type Doc, type MobileRef, type MobileState } from "./bridge";
import { ConfirmAction, Picker, Sheet } from "./Sheet";
import { isMeeting, type Task } from "./Tasks";
import { WavePreview } from "./RecordingWave";
import { clockTime } from "./RecordingPanel";
type PickText = (zh: string, en: string) => string;
function stamp(d: Doc) {
  return d.started || d.updated || 0;
}
function dateLabel(d: Doc, l: PickText) {
  const ts = stamp(d);
  if (!ts) return l("更早", "Earlier");
  const date = new Date(ts);
  for (const i of [0, 1]) {
    const v = new Date();
    v.setDate(v.getDate() - i);
    if (date.toDateString() === v.toDateString())
      return i ? l("昨天", "Yesterday") : l("今天", "Today");
  }
  return date.toLocaleDateString(l("zh-CN", "en-US"), {
    year:
      date.getFullYear() === new Date().getFullYear() ? undefined : "numeric",
    month: "short",
    day: "numeric",
  });
}
import { ReviewCenter, type ReviewJob } from "./RecordingReview";
export function MobileLibrary({
  memoryContract,
  memoryEpoch,
  revision,
  jobs,
  hub,
  imageImport,
  cloudOcr,
  scan,
  sourceDeletion,
  hasKey,
  docs,
  tasks,
  pinnedId,
  working,
  pending,
  l,
  fail,
  open,
  select,
  idle,
}: {
  memoryContract?: MobileState["memoryContract"];
  memoryEpoch?: number;
  revision: number;
  jobs?: ReviewJob[];
  hub: boolean;
  imageImport: boolean;
  cloudOcr: boolean;
  scan: MobileState["scan"];
  sourceDeletion: boolean;
  hasKey: boolean;
  docs: Doc[];
  tasks: Task[];
  pinnedId: string;
  working: number;
  pending: number;
  l: PickText;
  fail: (e: string) => void;
  open: (
    id: string,
    offset?: number,
    len?: number,
    autoPlay?: boolean,
    target?: { link: PassageLink },
  ) => void;
  select: (id: string) => void;
  idle: boolean;
}) {
  const [search, setSearch] = useState("");
  const [project, setProject] = useState("");
  const graphDocs = useMemo(
    () => (project ? docs.filter((d) => d.project === project) : docs),
    [docs, project],
  );
  const [graph, showGraph] = useState(false);
  const [meetings, category] = useState(true);
  const [filter, filters] = useState(false);
  const [onlyAudio, audio] = useState(false);
  const [onlyTasks, linked] = useState(false);
  const [deleting, setDeleting] = useState(false);
  const [menu, more] = useState<Doc | null>(null);
  const [renaming, rename] = useState<Doc | null>(null);
  const [meetingName, changeName] = useState("");
  const [saving, save] = useState(false);
  const [error, report] = useState(false);
  const inTab = docs.filter((d) => isMeeting(d) === meetings);
  const projects = Array.from(
    new Set(inTab.map((d) => d.project).filter((v): v is string => !!v)),
  );
  const counts = new Map<string, number>();
  for (const task of tasks)
    if (task.meeting && task.status !== "done")
      counts.set(task.meeting, (counts.get(task.meeting) || 0) + 1);
  const visibleDocs = inTab
    .filter(
      (d) =>
        (!project || d.project === project) &&
        (!onlyAudio || !!d.audioMs) &&
        (!onlyTasks || counts.has(d.id)),
    )
    .sort((a, b) => stamp(b) - stamp(a));
  function reset() {
    setProject("");
    audio(false);
    linked(false);
  }
  function switchTab(value: boolean) {
    showGraph(false);
    if (value === meetings) return;
    reset();
    setSearch("");
    category(value);
    write(false);
  }
  const [results, setResults] = useState<{
    query: string;
    project: string;
    rows: MobileRef[];
  }>();
  const hits =
    results?.query === search && results.project === project
      ? results.rows.flatMap((row) => {
          const doc = visibleDocs.find((item) => item.id === row.id);
          return doc ? [{ ...row, doc }] : [];
        })
      : [];
  // Titles of recording-only meetings have no FTS passage.
  const query = search.trim().toLocaleLowerCase();
  if (query)
    for (const doc of visibleDocs) {
      if (
        doc.title.toLocaleLowerCase().includes(query) &&
        !hits.some((row) => row.id === doc.id)
      )
        hits.push({
          id: doc.id,
          title: doc.title,
          text: "",
          offset: 0,
          page: 1,
          doc,
        });
    }
  const [title, setTitle] = useState("");
  const [body, setBody] = useState("");

  const [writing, write] = useState(false);

  useEffect(() => {
    if (!search.trim()) {
      setResults(undefined);
      return;
    }
    let valid = true;
    const timer = setTimeout(() => {
      void native<MobileRef[]>("search", { q: search, project })
        .then((rows) => {
          if (valid) setResults({ query: search, project, rows });
        })
        .catch((e: Error) => {
          if (valid) fail(e.message);
        });
    }, 120);
    return () => {
      valid = false;
      clearTimeout(timer);
    };
  }, [search, project, docs, fail]);

  const action = (m: string, p?: Record<string, unknown>) =>
    native(m, p).catch((e: Error) => fail(e.message));

  return (
    <div className="mobileStack">
      <div className="docSwitch">
        <button
          type="button"
          aria-pressed={!graph && meetings}
          onClick={() => switchTab(true)}
        >
          {l("会议记录", "Meetings")}
        </button>
        <button
          type="button"
          aria-pressed={!graph && !meetings}
          onClick={() => switchTab(false)}
        >
          {l("我的资料", "My files")}
        </button>
        {hub && (
          <button
            type="button"
            aria-pressed={graph}
            onClick={() => showGraph(true)}
          >
            {l("知识图谱", "Map")}
          </button>
        )}
      </div>
      {idle && (
        <ProjectMemory
          capabilities={memoryContract}
          epoch={memoryEpoch}
          revision={revision}
          l={l}
        />
      )}
      {graph ? (
        <KnowledgeMap
          docs={graphDocs}
          l={l}
          open={open}
          add={() => switchTab(false)}
        />
      ) : (
        <>
          {meetings && jobs && (
            <ReviewCenter jobs={jobs} docs={docs} l={l} open={open} />
          )}
          <section className="libraryTools">
            <div className="findDocs">
              <label className="fieldBlock searchField">
                <Icon name="search" />
                <span className="fieldLabel">
                  {l("搜索原文", "Search notes and files")}
                </span>
                <input
                  type="search"
                  value={search}
                  placeholder={
                    meetings
                      ? l("搜索会议标题或摘要", "Search titles or summaries")
                      : l("搜索笔记和文件", "Search notes and files")
                  }
                  onChange={(e) => setSearch(e.target.value)}
                />
              </label>

              {(meetings || projects.length > 0 || project) && (
                <button
                  type="button"
                  className="filterTrigger"
                  aria-label={l("筛选", "Filters")}
                  aria-haspopup="dialog"
                  data-filtered={!!(project || onlyTasks || onlyAudio)}
                  onClick={() => filters(true)}
                >
                  <Icon name="settings" size={20} />
                </button>
              )}
            </div>
            {filter && (
              <Sheet
                title={l("筛选", "Filters")}
                back={l("关闭", "Close")}
                close={() => filters(false)}
              >
                {meetings && (
                  <div>
                    <label className="optionRow">
                      <Icon name="session" />
                      {l("有录音", "Has recording")}
                      <input
                        type="checkbox"
                        checked={onlyAudio}
                        onChange={(e) => audio(e.target.checked)}
                      />
                    </label>
                    <label className="optionRow">
                      <Icon name="tasks" />
                      {l("有待办", "Has unfinished tasks")}
                      <input
                        type="checkbox"
                        checked={onlyTasks}
                        onChange={(e) => linked(e.target.checked)}
                      />
                    </label>
                  </div>
                )}
                {(projects.length > 0 || project) && (
                  <Picker
                    l={l}
                    label={l("按项目查看", "Filter by project")}
                    value={project}
                    onChange={setProject}
                    options={[
                      {
                        value: "",
                        label: l("全部项目", "All projects"),
                        icon: "library",
                      },
                      ...projects.map((v) => ({ value: v, label: v })),
                    ]}
                  />
                )}
                <div className="sheetActions">
                  <button onClick={() => reset()}>{l("重置", "Reset")}</button>
                  <button
                    className="applyMeeting"
                    onClick={() => filters(false)}
                  >
                    {l("完成", "Done")}
                  </button>
                </div>
              </Sheet>
            )}
            {(project || onlyAudio || onlyTasks) && (
              <button className="activeFilters" onClick={() => reset()}>
                {[
                  project,
                  onlyAudio && l("有录音", "Audio"),
                  onlyTasks && l("有待办", "Tasks"),
                ]
                  .filter(Boolean)
                  .join(" · ")}{" "}
                <Icon name="close" size={13} />
              </button>
            )}
            {!meetings && (
              <div
                className={
                  hub
                    ? "inlineActions withImage hubActions"
                    : imageImport
                      ? "inlineActions withImage"
                      : "inlineActions"
                }
              >
                {imageImport && (
                  <ImageImport
                    cloudOcr={cloudOcr}
                    l={l}
                    idle={idle && working === 0}
                    hasKey={hasKey}
                    project={project}
                    fail={fail}
                    saved={(scope) => {
                      write(false);
                      setSearch("");
                      setProject(scope);
                    }}
                  />
                )}
                <button
                  type="button"
                  onClick={() => void action("import")}
                  disabled={!idle || working > 0}
                >
                  <Icon name="upload" size={18} />
                  {working ? (
                    l("正在导入…", "Importing…")
                  ) : (
                    <span className={hub ? undefined : "importFormats"}>
                      {l("导入文件", "Import file")}
                      {!hub && <small>MD · TXT · PDF</small>}
                    </span>
                  )}
                </button>
                {hub && (
                  <>
                    <ImportLink
                      l={l}
                      disabled={!idle || working > 0}
                      project={project}
                      saved={(id) => {
                        setSearch("");
                        open(id);
                      }}
                    />
                    <button
                      type="button"
                      disabled={!idle || working > 0}
                      onClick={() => void action("media.pick")}
                    >
                      <Icon name="play" size={18} />
                      {l("音视频", "Media")}
                    </button>
                    <button
                      type="button"
                      disabled={!idle || working > 0}
                      onClick={() => void action("import", { data: true })}
                    >
                      <Icon name="chart" size={18} />
                      {l("数据文件", "Data")}
                    </button>
                  </>
                )}
                <button
                  type="button"
                  className="emeraldBtn"
                  onClick={() => write(!writing)}
                >
                  <Icon name="plus" size={18} />
                  {l("写笔记", "Write a note")}
                </button>
              </div>
            )}
            {!meetings && scan && "page" in scan && (
              <div className="pendingBanner" role="status">
                <span>
                  {scan.stopping
                    ? l("正停止导入…", "Stopping import…")
                    : (scan.mediaSeconds
                        ? l("转写音轨", "Transcribing")
                        : l("DeepSeek 识别页码", "DeepSeek OCR")) +
                      " · " +
                      scan.page +
                      " / " +
                      scan.total}
                </span>
                <button
                  type="button"
                  disabled={scan.stopping}
                  onClick={() => void action("import.cancel")}
                >
                  {l("停止导入", "Stop import")}
                </button>
              </div>
            )}
            {meetings && pending > 0 && (
              <div className="pendingBanner">
                <span>
                  {l("待整理会话", "Pending meetings")} · {pending}
                </span>
                <button type="button" onClick={() => void action("retry")}>
                  {l("重试", "Retry")}
                </button>
              </div>
            )}

            {writing && (
              <form
                className="noteComposer"
                onSubmit={(e) => {
                  e.preventDefault();
                  void native("saveNote", {
                    title: title.trim(),
                    text: body.trim(),
                  })
                    .then(() => {
                      setTitle("");
                      setBody("");
                      write(false);
                    })
                    .catch((err: Error) => fail(err.message));
                }}
              >
                <label className="fieldBlock">
                  <span className="fieldLabel">{l("标题", "Title")}</span>
                  <input
                    maxLength={180}
                    required
                    value={title}
                    onChange={(e) => setTitle(e.target.value)}
                  />
                </label>
                <label className="fieldBlock">
                  <span className="fieldLabel">{l("正文", "Note")}</span>
                  <textarea
                    rows={4}
                    required
                    value={body}
                    onChange={(e) => setBody(e.target.value)}
                  />
                </label>
                <button
                  type="submit"
                  className="darkBtn"
                  disabled={!title.trim() || !body.trim()}
                >
                  {l("保存", "Save")}
                </button>
              </form>
            )}
          </section>

          {search.trim() ? (
            <section className="mobileCard">
              {hits.length ? (
                <div className="hitList">
                  {hits.map((r) => (
                    <div className="hitItem" key={r.id + ":" + r.offset}>
                      <button
                        type="button"
                        className="docTitle"
                        onClick={() => open(r.id, r.offset, r.text.length)}
                      >
                        {r.title}
                      </button>
                      <small className="docMeta">
                        {[
                          r.doc.project,
                          r.doc.updated
                            ? new Date(r.doc.updated).toLocaleString()
                            : "",
                          r.doc.enabled === false
                            ? l("已停用", "Disabled")
                            : "",
                        ]
                          .filter(Boolean)
                          .join(" · ")}
                      </small>
                      <p className="docExcerpt">{r.takeaways || r.text}</p>
                    </div>
                  ))}
                </div>
              ) : (
                <p className="emptyText">
                  {l("没有找到相关段落。", "No matching passages.")}
                </p>
              )}
            </section>
          ) : visibleDocs.length ? (
            visibleDocs.map((d, i) => {
              const isPinned = pinnedId === d.id;
              const stampLabel = dateLabel(d, l);
              const count = counts.get(d.id) || 0;
              return (
                <div key={d.id}>
                  {(!i || stampLabel !== dateLabel(visibleDocs[i - 1], l)) && (
                    <h2 className="dateLabel">{stampLabel}</h2>
                  )}
                  <article
                    className={`mobileCard docCard ${isPinned ? "isPinned" : ""}`}
                  >
                    <div className="docTop">
                      <button
                        type="button"
                        className="docTitle"
                        onClick={() => open(d.id)}
                      >
                        <span className="docIcon">
                          <Icon
                            name={
                              isPinned
                                ? "pin"
                                : meetings
                                  ? "session"
                                  : d.kind === "image"
                                    ? "picture"
                                    : d.kind === "note"
                                      ? "prep"
                                      : "doc"
                            }
                            size={19}
                          />
                        </span>
                        {d.title}
                      </button>
                      <button
                        className="docMore"
                        aria-label={
                          l("更多操作", "More actions") + " · " + d.title
                        }
                        onClick={() => more(d)}
                      >
                        <Icon name="more" />
                      </button>
                    </div>
                    <small className="docInfo">
                      {[
                        stamp(d)
                          ? new Date(stamp(d)).toLocaleTimeString(
                              l("zh-CN", "en-US"),
                              {
                                hour: "2-digit",
                                minute: "2-digit",
                                hour12: false,
                              },
                            )
                          : "",
                        !meetings &&
                          (d.kind === "note"
                            ? l("笔记", "Note")
                            : d.kind === "image"
                              ? l("图片笔记", "Image note")
                              : sourceType(d, l)),
                        d.project,
                        d.enabled === false && l("已停用", "Disabled"),
                        isPinned && l("已带入本场", "Pinned"),
                      ]
                        .filter(Boolean)
                        .join("  ·  ")}
                    </small>
                    {d.excerpt && <p className="docExcerpt">{d.excerpt}</p>}
                    {!!d.audioMs && (
                      <button
                        type="button"
                        disabled={!idle}
                        aria-label={
                          l("播放录音", "Play recording") + " · " + d.title
                        }
                        className="audioStrip"
                        onClick={() => open(d.id, 0, 0, true)}
                      >
                        <span>
                          <Icon name="play" size={15} />
                        </span>
                        <WavePreview
                          id={d.id}
                          label={l("播放录音", "Play recording")}
                        />
                        {clockTime(d.audioMs)}
                      </button>
                    )}
                    {meetings && (
                      <button
                        type="button"
                        className="openSummary"
                        onClick={() => open(d.id)}
                      >
                        <Icon name="doc" size={15} />
                        {d.kind === "recording"
                          ? l("录音详情", "Recording")
                          : l("会议详情", "Meeting details")}
                        {count > 0 && (
                          <span>
                            <Icon name="tasks" size={15} />
                            {l(count + " 条待办", count + " open")}
                          </span>
                        )}
                        <Icon name="right" size={15} />
                      </button>
                    )}
                  </article>
                </div>
              );
            })
          ) : (
            <div className="mobileCard emptyCard">
              <p className="emptyText">
                {inTab.length
                  ? l(
                      "没有符合筛选条件的内容。",
                      "No items match these filters.",
                    )
                  : meetings
                    ? l(
                        "会话结束后，在这里查看摘要、转写和保存的录音。",
                        "Find summaries, transcripts and saved recordings here after a session.",
                      )
                    : l(
                        "导入一份文件，或者写下第一条笔记。",
                        "Import a file or write your first note.",
                      )}
              </p>
            </div>
          )}
          {renaming && (
            <Sheet
              title={l("重命名会议", "Rename meeting")}
              back={l("关闭", "Close")}
              close={() => {
                if (!saving) rename(null);
              }}
            >
              <form
                className="renameMeeting"
                onSubmit={async (e) => {
                  e.preventDefault();
                  if (saving || !meetingName.trim()) return;
                  save(true);
                  report(false);
                  try {
                    await native("renameMeeting", {
                      id: renaming.id,
                      title: meetingName.trim(),
                    });
                    rename(null);
                  } catch {
                    report(true);
                  } finally {
                    save(false);
                  }
                }}
              >
                <label className="fieldBlock">
                  <span className="fieldLabel">
                    {l("会议标题", "Meeting title")}
                  </span>
                  <input
                    type="text"
                    maxLength={180}
                    value={meetingName}
                    onChange={(e) => changeName(e.target.value)}
                    onFocus={(e) => e.target.select()}
                  />
                </label>
                {error && (
                  <span className="planError" role="alert">
                    {l(
                      "标题保存失败，请重试。",
                      "Could not save title. Try again.",
                    )}
                  </span>
                )}
                <div className="sheetActions">
                  <button
                    type="button"
                    disabled={saving}
                    onClick={() => rename(null)}
                  >
                    {l("取消", "Cancel")}
                  </button>
                  <button
                    type="submit"
                    className="applyMeeting"
                    disabled={
                      saving ||
                      !meetingName.trim() ||
                      meetingName.trim() === renaming.title
                    }
                  >
                    {l("保存", "Save")}
                  </button>
                </div>
              </form>
            </Sheet>
          )}
          {menu && deleting && (
            <SourceDeleteSheet
              item={menu}
              l={l}
              cancel={() => setDeleting(false)}
              done={() => {
                setDeleting(false);
                more(null);
                setResults(undefined);
              }}
            />
          )}
          {menu && !deleting && (
            <Sheet
              title={menu.title}
              close={() => more(null)}
              back={l("关闭", "Close")}
            >
              {isMeeting(menu) && (
                <button
                  type="button"
                  className="sheetField"
                  onClick={() => {
                    report(false);
                    rename(menu);
                    changeName(menu.title);
                    more(null);
                  }}
                >
                  {l("重命名会议", "Rename meeting")}
                  <Icon name="prep" />
                </button>
              )}
              <button
                type="button"
                className="sheetField"
                disabled={
                  !idle || menu.kind === "recording" || menu.enabled === false
                }
                onClick={() => {
                  select(menu.id);
                  more(null);
                }}
              >
                {pinnedId === menu.id
                  ? l("取消引用", "Unpin")
                  : l("会中引用", "Use in session")}
                <Icon name="pin" />
              </button>
              {sourceDeletion ? (
                <button
                  type="button"
                  className="ghostDangerBtn"
                  aria-haspopup="dialog"
                  onClick={() => setDeleting(true)}
                >
                  {l("删除", "Delete")}
                </button>
              ) : (
                <ConfirmAction
                  l={l}
                  className="ghostDangerBtn"
                  label={l("删除", "Delete")}
                  title={l("删除这份资料？", "Delete this item?")}
                  hint={l(
                    `将删除「${menu.title}」和关联录音。未确认的待办会移除，已确认的待办保留。此操作无法撤销。`,
                    `Remove “${menu.title}”, linked audio and unconfirmed suggestions? Confirmed tasks will stay. This cannot be undone.`,
                  )}
                  confirm={l("确认删除", "Confirm deletion")}
                  onConfirm={() => {
                    void action("delete", { id: menu.id });
                    more(null);
                  }}
                />
              )}
            </Sheet>
          )}
        </>
      )}
    </div>
  );
}
