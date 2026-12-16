import { Calendar, relative, shortDate, fromKey } from "./TaskDate";
import { TaskPlanner } from "./TaskPlanner";
import { useEffect, useState, useRef } from "react";
import { native, type Doc } from "./bridge";
import { ConfirmAction, Picker, Sheet } from "./Sheet";
import { Icon, Ribbon } from "./SoundArt";
import "./organizer.css";

type L = (zh: string, en: string) => string;
export type Task = {
  id: string;
  title: string;
  due: string;
  status: "draft" | "open" | "done";
  meeting: string;
  sourceTurn?: number;
  sourceRevision?: number;
};
type Write = Task | { id: string; status: "delete" };
export const isMeeting = (doc: Doc) =>
  doc.kind === "meeting" || doc.kind === "recording";
export function useTasks(
  ready: boolean,
  revision: number | undefined,
  fail: (s: string) => void,
) {
  const [items, set] = useState<Task[]>([]);
  const [editor, edit] = useState<Task | null>(null);
  const [busy, working] = useState(false);
  const version = useRef(0);
  useEffect(() => {
    if (!ready) return;
    let active = true;
    const request = ++version.current;
    void native<Task[]>("tasks")
      .then((rows) => {
        if (active && version.current === request && Array.isArray(rows))
          set(rows);
      })
      .catch((e: Error) => fail(e.message));
    return () => {
      active = false;
    };
  }, [ready, revision, fail]);
  async function commit(
    method: "addTasks" | "orderTasks" | "changeTask",
    payload: Record<string, unknown>,
  ) {
    if (busy) throw new Error("busy");
    working(true);
    try {
      const rows = await native<Task[]>(method, payload);
      if (!Array.isArray(rows)) throw new Error("operationFailed");
      version.current++;
      set(rows);
    } finally {
      working(false);
    }
  }
  async function change(task: Write) {
    if (busy) return;
    try {
      await commit("changeTask", task);
      edit(null);
    } catch (e) {
      fail((e as Error).message);
    }
  }
  return {
    items,
    commit,
    editor,
    edit,
    busy,
    change,
    add: (meeting = "") =>
      edit({ meeting, id: "", title: "", due: "", status: "open" }),
  };
}
export type TaskStore = ReturnType<typeof useTasks>;

export function TaskEditor({
  store,
  l,
  docs,
}: {
  store: TaskStore;
  l: L;
  docs: Doc[];
}) {
  const current = store.editor!;
  const [date, pick] = useState(false);
  const close = () => store.edit(null);
  const draft = current.status === "draft";
  const action = draft
    ? l("确认加入待办", "Add to my tasks")
    : l("保存", "Save");
  const set = (patch: Partial<Task>) => store.edit({ ...current, ...patch });
  return (
    <Sheet
      title={
        draft
          ? l("确认会议待办", "Review action")
          : current.id
            ? l("编辑待办", "Edit task")
            : l("新建待办", "New task")
      }
      hint={
        draft
          ? current.sourceTurn != null
            ? l(
                "来自标为「我」的发言，请核对原句和截止日期。",
                "From a turn labeled Me. Check the wording and deadline.",
              )
            : l(
                "来自会议摘要，请核对责任人和截止日期。",
                "Check the owner and deadline in the meeting summary.",
              )
          : undefined
      }
      close={close}
      back={l("关闭", "Close")}
    >
      <label className="fieldBlock">
        <span className="fieldLabel">{l("待办内容", "Task")}</span>
        <textarea
          rows={2}
          placeholder={l("接下来要做什么？", "What needs doing?")}
          maxLength={240}
          value={current.title}
          onChange={(e) => set({ title: e.target.value })}
        />
      </label>
      <div className="fieldBlock">
        <span className="fieldLabel">{l("截止日期", "Due date")}</span>
        <button
          className="sheetField"
          type="button"
          aria-label={l("截止日期", "Due date")}
          onClick={() => pick(true)}
        >
          {current.due
            ? shortDate(current.due, l)
            : l("暂不设置", "No deadline")}
          <Icon name="calendar" size={17} />
        </button>
      </div>
      {date && (
        <Calendar
          l={l}
          value={current.due}
          change={(due) => set({ due })}
          close={() => pick(false)}
        />
      )}
      <Picker
        label={l("关联会议", "Linked meeting")}
        options={[
          { value: "", label: l("不关联", "None"), icon: "close" },
          ...docs.filter(isMeeting).map((d) => ({
            value: d.id,
            label: d.title,
            hint: d.started ? new Date(d.started).toLocaleString() : d.project,
          })),
        ]}
        value={current.meeting}
        onChange={(meeting) => set({ meeting })}
        l={l}
      />
      <div className="sheetActions">
        {current.id ? (
          <ConfirmAction
            l={l}
            label={draft ? l("忽略", "Dismiss") : l("删除", "Delete")}
            title={
              draft
                ? l("忽略这项建议？", "Dismiss suggestion?")
                : l("删除这条待办？", "Delete task?")
            }
            hint={l("原始会议记录会保留。", "The source meeting will stay.")}
            confirm={l("确认", "Confirm")}
            onConfirm={() =>
              void store.change({ id: current.id, status: "delete" })
            }
          />
        ) : (
          <button type="button" onClick={close}>
            {l("取消", "Cancel")}
          </button>
        )}
        <button
          type="button"
          className="applyMeeting"
          disabled={store.busy || !current.title.trim()}
          onClick={() =>
            void store.change({
              ...current,
              title: current.title.trim(),
              status: draft ? "open" : current.status,
            })
          }
        >
          {action}
        </button>
      </div>
    </Sheet>
  );
}

export function TaskRow({
  item,
  store,
  l,
  source,
  open,
}: {
  item: Task;
  store: TaskStore;
  l: L;
  source?: Doc;
  open?: (item: Task) => void;
}) {
  const done = item.status === "done",
    draft = item.status === "draft",
    late = !done && item.due && item.due < relative(0);
  return (
    <div className="taskRow" data-done={done}>
      {draft ? (
        <span className="draftStar">
          <Icon name="reply" size={21} />
        </span>
      ) : (
        <button
          type="button"
          className="taskCheck"
          aria-label={
            l(done ? "恢复 " : "完成 ", done ? "Reopen " : "Complete ") +
            item.title
          }
          aria-pressed={done}
          disabled={store.busy}
          onClick={() =>
            void store.change({ ...item, status: done ? "open" : "done" })
          }
        >
          <i>{done && <Icon name="check" size={16} />}</i>
        </button>
      )}
      <div className="taskCopy">
        <button
          type="button"
          className="taskName"
          onClick={() => store.edit(item)}
        >
          {item.title}
        </button>
        <div className="taskMetadata">
          {item.due && (
            <span data-late={!!late}>
              <Icon name="calendar" size={13} />
              {shortDate(item.due, l)}
            </span>
          )}
          {source && open && (
            <button type="button" onClick={() => open(item)}>
              <Icon name="session" size={13} />
              <span>
                {item.sourceTurn != null ? l("原句 · ", "Quote · ") : ""}
                {source.title}
              </span>
            </button>
          )}
          {!item.due && !source && (
            <span>
              {draft ? l("待确认", "Review") : l("无截止日期", "No deadline")}
            </span>
          )}
        </div>
      </div>
      {draft && (
        <button
          type="button"
          className="reviewTask"
          onClick={() => store.edit(item)}
        >
          {l("核对", "Review")}
        </button>
      )}
    </div>
  );
}
export function TasksPage({
  store,
  l,
  docs,
  open,
}: {
  store: TaskStore;
  l: L;
  docs: Doc[];
  open: (item: Task) => void;
}) {
  const [today, date] = useState(relative(0));
  useEffect(() => {
    const id = setInterval(() => date(relative(0)), 30000);
    return () => clearInterval(id);
  }, []);
  const rows = store.items;
  const completed = rows.filter((t) => t.status === "done");
  const [showDone, expand] = useState(false);
  const active = rows.filter((t) => t.status === "open");
  const [plan, setPlan] = useState<"extract" | "order" | null>(null);
  const [byDate, setByDate] = useState(false);
  const dated = [...active].sort((a, b) => a.due.localeCompare(b.due));
  const groups = [
    {
      title: l("待确认", "To review"),
      items: rows.filter((t) => t.status === "draft"),
      kind: "draft",
    },
    ...(byDate
      ? [
          {
            title: l("已逾期", "Overdue"),
            items: dated.filter((t) => t.due && t.due < today),
            kind: "late",
          },
          {
            title: l("今天", "Today"),
            items: dated.filter((t) => t.due === today),
            kind: "today",
          },
          {
            title: l("接下来", "Upcoming"),
            items: dated.filter((t) => t.due > today),
            kind: "upcoming",
          },
          {
            title: l("未定日期", "Unscheduled"),
            items: dated.filter((t) => !t.due),
            kind: "unscheduled",
          },
        ]
      : [{ title: l("待处理", "To do"), items: active, kind: "open" }]),
  ];
  const row = (item: Task) => (
    <TaskRow
      key={item.id}
      item={item}
      l={l}
      store={store}
      source={docs.find((d) => d.id === item.meeting)}
      open={open}
    />
  );
  const due = rows.filter((t) => t.due === today && t.status !== "draft");
  const finished = due.filter((t) => t.status === "done").length;
  return (
    <div className="mobileStack taskStack">
      <div className="dayHero">
        <Ribbon />
        <div>
          <small>
            {fromKey(today).toLocaleDateString(l("zh-CN", "en-US"), {
              weekday: "long",
              month: "long",
              day: "numeric",
            })}
          </small>
          <h2>
            {due.length
              ? due.length === finished
                ? l("今天的待办已完成", "All done today")
                : l(
                    `今天还有 ${due.length - finished} 项`,
                    `${due.length - finished} left today`,
                  )
              : l("今天没有到期待办", "Nothing due today")}
          </h2>
        </div>
        {due.length > 0 ? (
          <div className="dayProgress">
            <svg aria-hidden="true" viewBox="0 0 72 72">
              <circle cx="36" cy="36" r="31" />
              <circle
                cx="36"
                cy="36"
                r="31"
                pathLength={100}
                strokeDasharray={`${(100 * finished) / due.length} 100`}
              />
            </svg>
            <span>
              {finished}/{due.length}
            </span>
          </div>
        ) : (
          <Icon name="tasks" size={40} />
        )}
      </div>
      <button
        className="extractEntry"
        type="button"
        onClick={() => setPlan("extract")}
      >
        <span>
          <Icon name="reply" size={22} />
        </span>
        <div>
          <strong>{l("AI 提取待办", "Extract tasks")}</strong>
          <small>
            {l(
              "粘贴一段话，自动拆分并排好顺序",
              "Paste text to turn it into an ordered list",
            )}
          </small>
        </div>
        <Icon name="right" size={18} />
      </button>
      {plan && (
        <TaskPlanner
          l={l}
          store={store}
          initial={plan === "order" ? active : undefined}
          close={(saved) => {
            setPlan(null);
            if (saved) setByDate(false);
          }}
        />
      )}
      {active.length > 0 && (
        <div className="taskViews">
          <div>
            {[l("按顺序", "In order"), l("按日期", "By date")].map(
              (name, i) => (
                <button
                  type="button"
                  key={name}
                  aria-pressed={byDate === !!i}
                  onClick={() => setByDate(!!i)}
                >
                  {name}
                </button>
              ),
            )}
          </div>
          {!byDate && active.length > 1 && (
            <button type="button" onClick={() => setPlan("order")}>
              <Icon name="filter" size={15} />
              {l("调整顺序", "Reorder")}
            </button>
          )}
        </div>
      )}
      {!rows.length && (
        <div className="mobileCard emptyCard">
          <p className="emptyText">
            {l(
              "可以新建待办，也可以从会议详情添加。",
              "Add a task here or from a meeting.",
            )}
          </p>
          <button className="addFirst" onClick={() => store.add()}>
            {l("新建待办", "New task")}
          </button>
        </div>
      )}
      {groups.map(
        ({ title, items, kind }) =>
          items.length > 0 && (
            <section key={title} className="taskGroup" data-group={kind}>
              <h2>
                {title}
                <span>{items.length}</span>
              </h2>
              <div className="taskRows">{items.map(row)}</div>
            </section>
          ),
      )}
      {completed.length > 0 && (
        <section className="taskGroup">
          <button
            className="completedTrigger"
            aria-expanded={showDone}
            onClick={() => expand(!showDone)}
          >
            <Icon name={showDone ? "down" : "right"} size={16} />
            {l("已完成", "Completed")} · {completed.length}
          </button>
          {showDone && <div className="taskRows">{completed.map(row)}</div>}
        </section>
      )}
    </div>
  );
}
