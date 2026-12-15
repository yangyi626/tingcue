import { TaskOrder } from "./TaskOrder";
import { useState } from "react";
import type { TaskStore, Task } from "./Tasks";
import { native } from "./bridge";
import { Sheet } from "./Sheet";
import { Icon } from "./SoundArt";
import { Calendar, shortDate } from "./TaskDate";

type Suggestion = Pick<Task, "title" | "due"> & { quote: string };
type Entry = Suggestion & { id: string; included: boolean };
type L = (zh: string, en: string) => string;

function extractionError(code: string, l: L) {
  switch (code) {
    case "noKey":
      return l(
        "请先在设置中配置 DeepSeek API Key。",
        "Set your DeepSeek API key in Settings first.",
      );
    case "keyDenied":
      return l(
        "请在设置中检查 DeepSeek 密钥。",
        "Check your DeepSeek API key in Settings.",
      );
    case "balance":
      return l("DeepSeek 余额不足。", "Insufficient DeepSeek balance.");
    case "busy":
      return l("请求繁忙，请稍后重试。", "Service busy. Try again shortly.");
    case "tooManyTasks":
      return l(
        "超过 20 项，请把原文分段提取。",
        "More than 20 tasks. Try shorter excerpts.",
      );
    default:
      return l(
        "未能提取待办，请检查网络或缩短原文后重试。",
        "Couldn’t extract tasks. Check your connection or try a shorter text.",
      );
  }
}

export function TaskPlanner({
  store,
  l,
  initial,
  close,
}: {
  store: TaskStore;
  l: L;
  initial?: Task[];
  close: (saved: boolean) => void;
}) {
  const [text, setText] = useState("");
  const [list, setList] = useState<Entry[] | null>(
    () => initial?.map((t) => ({ ...t, included: true, quote: "" })) ?? null,
  );
  const [editing, edit] = useState<Entry | null>(null);
  const [calendar, pick] = useState(false);
  const [error, fail] = useState("");
  const [loading, load] = useState(false);
  const selected = list?.filter((t) => t.included) ?? [];
  const dismiss = () => {
    if (!store.busy) close(false);
  };
  async function extract() {
    if (!text.trim() || loading) return;
    fail("");
    load(true);
    try {
      const data = await native<Suggestion[]>("extractTasks", {
        text: text.trim(),
      });
      if (!Array.isArray(data)) throw new Error();
      if (!data.length) {
        fail(
          l(
            "没有发现还需要做的事。可以补充具体动作再试。",
            "No pending actions found. Try adding more detail.",
          ),
        );
        return;
      }
      setList(data.map((t, i) => ({ ...t, included: true, id: String(i) })));
    } catch (e) {
      fail(extractionError((e as Error).message, l));
    } finally {
      load(false);
    }
  }
  async function save() {
    if (!selected.length || store.busy) return;
    fail("");
    try {
      if (initial)
        await store.commit("orderTasks", { ids: selected.map((t) => t.id) });
      else
        await store.commit("addTasks", {
          tasks: selected.map(({ title, due }) => ({ title, due })),
        });
      close(true);
    } catch (e) {
      fail(
        (e as Error).message === "stale"
          ? l(
              "列表有变化，请重新打开调整顺序。",
              "Tasks changed. Reopen to reorder.",
            )
          : l("暂时无法保存，请重试。", "Couldn’t save. Try again."),
      );
    }
  }
  const template = l(
    "今天把报价发给客户，发之前先和财务核对折扣。明天再整理会议纪要。",
    "Send the quote to the client today. Check the discount with finance first. Write up meeting notes tomorrow.",
  );
  const back = l("关闭", "Close");
  if (!list)
    return (
      <Sheet
        title={l("AI 提取待办", "Extract tasks")}
        hint={l(
          "输入一段话，AI 会按先后关系、紧急程度和截止日期排好顺序。",
          "AI orders tasks by dependencies, urgency and deadlines.",
        )}
        close={dismiss}
        back={back}
      >
        <label className="fieldBlock">
          <span className="fieldLabel">{l("原文", "Source text")}</span>
          <textarea
            rows={6}
            readOnly={loading}
            value={text}
            placeholder={template}
            onChange={(e) => {
              setText(e.target.value);
              fail("");
            }}
          />
        </label>
        <div className="planMeta">
          <button
            type="button"
            disabled={loading}
            onClick={() => {
              setText(text ? "" : template);
              fail("");
            }}
          >
            {text ? l("清空", "Clear") : l("试用示例", "Use example")}
          </button>
          <small>{text.length} / 6000</small>
        </div>
        <p className="planInfo">
          {l(
            "点击提取后，原文将发送给 DeepSeek。确认前不会写入待办。",
            "Extraction sends this text to DeepSeek. Tasks are saved only after you confirm.",
          )}
        </p>
        {(text.length > 6000 || error) && (
          <div role="alert" className="planError">
            {text.length > 6000
              ? l(
                  "超过 6000 字，请分段提取。",
                  "Use up to 6,000 characters at a time.",
                )
              : error}
          </div>
        )}
        <div className="sheetActions">
          <button type="button" onClick={dismiss}>
            {l("取消", "Cancel")}
          </button>
          <button
            type="button"
            className="applyMeeting"
            disabled={!text.trim() || text.length > 6000 || loading}
            onClick={extract}
          >
            {loading
              ? l("正在提取…", "Extracting…")
              : l("提取并排序", "Extract & sort")}
          </button>
        </div>
      </Sheet>
    );
  return (
    <Sheet
      title={
        initial
          ? l("调整顺序", "Reorder tasks")
          : l("建议顺序", "Suggested order")
      }
      variant="orderSheet"
      back={back}
      close={dismiss}
      hint={
        initial
          ? l(
              "拖动右侧手柄排序，轻点可直接选位置。",
              "Drag the handles or tap one to pick a position.",
            )
          : l(
              "拖动排序，点开修改，取消勾选可跳过。选中项将加入列表顶部。",
              "Drag to reorder, tap to edit or uncheck to skip. Selected tasks go to the top.",
            )
      }
    >
      <TaskOrder items={list} update={setList} l={l} disabled={store.busy}>
        {(t, i) => (
          <>
            {initial ? (
              <span className="planIndex">{i + 1}</span>
            ) : (
              <button
                type="button"
                className="taskCheck"
                aria-pressed={t.included}
                aria-label={l("选择 ", "Include ") + t.title}
                disabled={store.busy}
                onClick={() =>
                  setList(
                    list.map((item) =>
                      item === t ? { ...t, included: !t.included } : item,
                    ),
                  )
                }
              >
                <i>{t.included && <Icon name="check" size={15} />}</i>
              </button>
            )}
            <button
              className="planCopy"
              type="button"
              disabled={!!initial || store.busy}
              onClick={() => edit(t)}
            >
              <strong>{t.title}</strong>
              {(t.due || !initial) && (
                <small>
                  <Icon name="calendar" size={13} />
                  {shortDate(t.due, l)}
                </small>
              )}
            </button>
          </>
        )}
      </TaskOrder>
      {error && (
        <div role="alert" className="planError">
          {error}
        </div>
      )}
      <div className="sheetActions">
        <button
          type="button"
          disabled={store.busy}
          onClick={() => {
            if (initial) dismiss();
            else {
              setList(null);
              fail("");
            }
          }}
        >
          {initial ? l("取消", "Cancel") : l("返回原文", "Back to text")}
        </button>
        <button
          type="button"
          disabled={!selected.length || store.busy}
          className="applyMeeting"
          onClick={save}
        >
          {initial
            ? l("保存顺序", "Save order")
            : l("添加 " + selected.length + " 项", "Add " + selected.length)}
        </button>
      </div>
      {editing && (
        <Sheet
          title={l("修改待办", "Edit task")}
          close={() => edit(null)}
          back={back}
        >
          <label className="fieldBlock">
            <span className="fieldLabel">{l("待办内容", "Task")}</span>
            <textarea
              rows={2}
              maxLength={240}
              value={editing.title}
              onChange={(e) => edit({ ...editing, title: e.target.value })}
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
              {shortDate(editing.due, l)}
              <Icon name="calendar" size={17} />
            </button>
          </div>
          <div className="planQuote">
            {l("原文摘录", "Source excerpt")}
            <p>{editing.quote}</p>
          </div>
          <div className="sheetActions">
            <button type="button" onClick={() => edit(null)}>
              {l("取消", "Cancel")}
            </button>
            <button
              type="button"
              className="applyMeeting"
              disabled={!editing.title.trim()}
              onClick={() => {
                setList(
                  list.map((t) =>
                    t.id === editing.id
                      ? { ...editing, title: editing.title.trim() }
                      : t,
                  ),
                );
                edit(null);
              }}
            >
              {l("完成", "Done")}
            </button>
          </div>
          {calendar && (
            <Calendar
              l={l}
              value={editing.due}
              change={(due) => edit({ ...editing, due })}
              close={() => pick(false)}
            />
          )}
        </Sheet>
      )}
    </Sheet>
  );
}
