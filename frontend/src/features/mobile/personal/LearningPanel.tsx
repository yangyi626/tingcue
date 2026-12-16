import { useEffect, useRef, useState } from "react";
import type { MobileState } from "../bridge";
import { Sheet } from "../Sheet";
import { Icon } from "../SoundArt";
import {
  study,
  studyError,
  topic,
  type Board,
  type StudyLink,
  type StudyAction,
  type Skill,
} from "./learning";
import { LearningSettings } from "./LearningSettings";
import { LearningJobs } from "./LearningJobs";
import { LearningMethod, methodState } from "./LearningMethod";
import type { Localize } from "./profile";
import "./learning.css";

type View = "board" | "settings" | "jobs" | Skill;
export function LearningPanel({
  s,
  l,
  openSource,
  pause,
  toggling,
  profileError,
}: {
  s: MobileState;
  l: Localize;
  openSource: StudyLink;
  pause: (v: boolean) => void;
  toggling: boolean;
  profileError: string;
}) {
  const [board, set] = useState<Board>();
  const [view, go] = useState<View>();
  const [version, reload] = useState(0);
  const [working, lock] = useState(false);
  const [error, fail] = useState("");
  const [message, tell] = useState("");
  const [loadError, report] = useState(false);
  const gate = useRef(false);
  useEffect(() => {
    let live = true;
    void study<Board>("board")
      .then((next) => {
        if (live) {
          set(next);
          report(false);
        }
      })
      .catch(() => {
        if (live) {
          report(true);
          set(undefined);
        }
      });
    return () => {
      live = false;
    };
  }, [version, s.revision, s.phase]);
  const busy = working || toggling;
  const idle = s.phase === "idle";
  const enabled = !!(s.learningLab && idle && !board?.paused);
  function change(next?: View) {
    if (busy) return;
    fail("");
    tell("");
    go(next);
  }
  const act: StudyAction = async (name, revision, args) => {
    if (gate.current || busy) return false;
    gate.current = true;
    lock(true);
    fail("");
    tell("");
    try {
      await study(name, revision, { ...args, confirmed: true });
      if (name !== "mirror" && name !== "withdraw") go("board");
      tell(
        name === "rebuild"
          ? l("已安排重建。", "Rebuild scheduled.")
          : l("已保存更改。", "Changes saved."),
      );
      return true;
    } catch (e) {
      fail(studyError(e, l));
      return false;
    } finally {
      gate.current = false;
      lock(false);
      reload((v) => v + 1);
    }
  };
  const label = l("个人学习", "Personal learning");
  const off = !s.learningLab;
  const state = loadError
    ? l("请重试", "Retry")
    : !board
      ? l("正在读取…", "Loading…")
      : off
        ? l("仅管理已有记录", "Manage existing data")
        : board.paused
          ? l("个性化已暂停", "Personalization paused")
          : board.drafts.length
            ? l(
                board.drafts.length + " 条待确认",
                board.drafts.length + " for review",
              )
            : board.options.reflect
              ? l("已允许逐次反思", "Review by request")
              : board.options.keep
                ? l("仅保存到本机", "Local saving")
                : board.options.use
                  ? l("仅使用已确认方法", "Approved methods only")
                  : l("未开启", "Off");
  const next = <Icon name="right" size={16} />;
  const back = () => change("board");
  const link: StudyLink = (q) => {
    change();
    openSource(q);
  };
  function card(c: Skill) {
    return (
      <button key={c.id} className="studyCard" onClick={() => change(c)}>
        <span className="studyMeta">
          <span>
            {topic(c.goal, l)} · {c.project}
          </span>
          <span>{methodState(c, l)}</span>
        </span>
        <strong>{c.method}</strong>
        <small>
          {c.sources.length} {l("场会议", "meetings")} · {pendingText(c)} {next}
        </small>
      </button>
    );
  }
  function pendingText(c: Skill) {
    return c.status === "pending"
      ? l("核对依据", "Review quotes")
      : l("版本 ", "Revision ") + c.revision;
  }
  const selected =
    typeof view === "object" && board
      ? [...board.drafts, ...board.methods].find(
          (c) => c.id === view.id && c.revision === view.revision,
        )
      : undefined;
  const nested = { l, busy, problem: error, act, close: back };
  return (
    <>
      <button
        className="studyEntry"
        aria-haspopup="dialog"
        onClick={() => change("board")}
      >
        <span className="studyIcon">
          <Icon name="reply" size={20} />
        </span>
        <span>
          <strong>{label}</strong>
          <small>{state}</small>
        </span>
        {next}
      </button>
      {view && (
        <Sheet
          variant="mePanel studySheet studyFull"
          title={label}
          back={l("返回", "Back")}
          close={() => change()}
        >
          {!board ? (
            loadError ? (
              <button
                className="stageSecondary"
                onClick={() => reload((v) => v + 1)}
              >
                {l("重试", "Retry")}
              </button>
            ) : (
              <p role="status">{state}</p>
            )
          ) : (
            <div className="studyStack">
              <section className="studyLead">
                <div className="studyMeta">
                  <span>Hermes · {l("实验", "Lab")}</span>
                  <span>{state}</span>
                </div>
                <h3>
                  {board.paused
                    ? l("个性化已暂停", "Personalization paused")
                    : board.options.use && !off
                      ? l(
                          "会中可参考已确认方法",
                          "Approved methods can inform replies",
                        )
                      : l("会中不引用个人方法", "Live use is off")}
                </h3>
                {off ? (
                  <p>
                    {l(
                      "当前版本仅供查看和清理，不会学习或使用方法。",
                      "This build can only display and remove your data. No learning or live use.",
                    )}
                  </p>
                ) : (
                  <>
                    <p>
                      {l(
                        "今天还可反思 " +
                          board.remainingTasks +
                          " 次 · 剩余 " +
                          board.remainingCalls +
                          " 个请求",
                        board.remainingTasks +
                          " reviews and " +
                          board.remainingCalls +
                          " calls left today",
                      )}
                    </p>
                    <div className="studyActions">
                      <button
                        className="studyLink"
                        disabled={busy}
                        onClick={() => change("settings")}
                      >
                        <Icon name="settings" size={16} />
                        {l("学习设置", "Learning settings")}
                      </button>
                      <button
                        className="studyLink"
                        disabled={busy}
                        onClick={() => pause(!board.paused)}
                      >
                        {board.paused
                          ? l("恢复个性化", "Resume personalization")
                          : l("暂停全部个性化", "Pause personalization")}
                      </button>
                    </div>
                  </>
                )}
              </section>
              {profileError && <p role="alert">{profileError}</p>}
              {message && (
                <p className="studyNotice" role="status">
                  {message}
                </p>
              )}
              {error && view === "board" && <p role="alert">{error}</p>}
              {board.sync.pending > 0 && (
                <section className="studyPaper" role="status">
                  <span>
                    {board.sync.failed
                      ? l(
                          "本机同步未完成。相关内容暂不可用。",
                          "Local sync failed. Related items are unavailable.",
                        )
                      : board.sync.erase
                        ? l("正在清理本机副本…", "Removing local copies…")
                        : board.paused
                          ? l(
                              "恢复后将重建索引。",
                              "Index will update on resume.",
                            )
                          : l("正在同步本机索引…", "Updating local index…")}
                  </span>
                  {board.sync.failed > 0 && enabled && (
                    <button
                      disabled={busy}
                      className="studyLink"
                      onClick={() =>
                        void act("rebuild", board.options.revision, {})
                      }
                    >
                      {l("重新同步", "Retry sync")}
                    </button>
                  )}
                </section>
              )}
              {board.drafts.length > 0 && (
                <section className="studyStack">
                  <h3>
                    {l("待确认", "For review")} · {board.drafts.length}
                  </h3>
                  {board.drafts.map(card)}
                </section>
              )}
              {board.methods.length > 0 && (
                <section className="studyStack">
                  <h3>
                    {l("已确认", "Approved")} · {board.methods.length}
                  </h3>
                  {board.methods.map(card)}
                </section>
              )}
              {!board.drafts.length && !board.methods.length && !off && (
                <section className="studyPaper">
                  <h3>
                    {l("从两场交付评审开始", "Start with two delivery reviews")}
                  </h3>
                  <ol className="studySteps">
                    <li>
                      {l(
                        "开启保存后，开会前选定同一份项目参考资料。",
                        "Enable saving and pin the same project material before each meeting.",
                      )}
                    </li>
                    <li>
                      {l(
                        "会后在「会议详情 → 核对发言人」确认对方和自己的原句，选择「预览学习片段」。",
                        "After each meeting, verify both speakers in meeting details and choose Preview exchange.",
                      )}
                    </li>
                    <li>
                      {l(
                        "分别授权反思。两次都主动核实了同一问题，才可能生成待确认的方法。",
                        "Approve each review. A method may be proposed if you independently checked the same issue twice.",
                      )}
                    </li>
                  </ol>
                  <small>
                    {l(
                      "目前支持外部依赖、回滚预案和剩余工作。",
                      "Covers external dependencies, rollback and remaining work.",
                    )}
                  </small>
                </section>
              )}
              <button className="studyCard" onClick={() => change("jobs")}>
                <span className="studyMeta">
                  <strong>
                    {l("授权片段", "Saved exchanges")} · {board.jobs.length}
                  </strong>
                  {next}
                </span>
                <small>
                  {l(
                    "查看反思进度、查找原句或撤回授权",
                    "Review status, find a quote or withdraw access",
                  )}
                </small>
              </button>
              {off && (
                <button
                  className="studyLink"
                  onClick={() => change("settings")}
                >
                  {l("清理学习数据", "Remove learning data")}
                </button>
              )}
              {view === "settings" && (
                <LearningSettings
                  {...nested}
                  board={board}
                  enabled={enabled}
                  manageOnly={off}
                  hasKey={s.key}
                />
              )}
              {view === "jobs" && (
                <LearningJobs
                  {...nested}
                  board={board}
                  enabled={enabled}
                  openSource={link}
                />
              )}
              {typeof view === "object" &&
                (selected ? (
                  <LearningMethod
                    {...nested}
                    s={s}
                    c={selected}
                    openSource={link}
                    paused={board.paused}
                  />
                ) : (
                  <p role="alert">
                    {l(
                      "内容已变化，请重新打开。",
                      "Content changed. Reopen to review.",
                    )}
                  </p>
                ))}
            </div>
          )}
        </Sheet>
      )}
    </>
  );
}
