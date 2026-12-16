import { useEffect, useState, type ReactNode, type Ref } from "react";
import { native, type MobileState } from "../bridge";
import { Icon } from "../SoundArt";
import { Sheet, sceneOptions, languages } from "../Sheet";
import { errorText, type Profile, type Localize } from "./profile";
import {
  category,
  meetings,
  updateInsight,
  type Insight,
  type Snapshot,
  type Tip,
} from "./centerData";
import { study } from "./learning";
import "./twinCenter.css";

type Props = {
  l: Localize;
  s: MobileState;
  profile?: Profile;
  identity: Ref<HTMLButtonElement>;
  show: (name: string) => void;
  panel?: string;
  intro: ReactNode;
};
type View =
  "practice" | "style" | "memory" | "pending" | "all" | "proof" | "recap";
const keyOf = (item: Insight) => item.kind + ":" + item.id;
function lead(item: Insight, l: Localize) {
  if (item.project) return item.project + " · ";
  if (item.scene === "briefing") return l("汇报时，", "In briefings, ");
  if (item.scene === "discussion") return l("讨论时，", "In discussions, ");
  if (item.scene === "speech") return l("演讲时，", "In speeches, ");
  switch (item.kind) {
    case "decision":
      return l("做决定时，", "When deciding, ");
    case "constraint":
      return l("需要注意，", "Keep in mind, ");
    case "experience":
      return l("我的经历 · ", "Experience · ");
    case "method":
      return l("应对方法 · ", "Method · ");
    case "style":
      return l("表达习惯 · ", "Speaking style · ");
  }
}
export function TwinCenter({
  s,
  l,
  profile,
  identity,
  show,
  panel,
  intro,
}: Props) {
  const [snapshot, set] = useState<Snapshot>();
  const [refresh, reload] = useState(0);
  const [loadError, failed] = useState(false);
  const [view, open] = useState<View>();
  const [selected, select] = useState<Insight>();
  const [draft, edit] = useState("");
  const [busy, lock] = useState(false);
  const [problem, report] = useState("");
  useEffect(() => {
    if (panel) return;
    let live = true;
    void native<Snapshot>("personal.center")
      .then((data) => {
        if (live) {
          set(data);
          failed(false);
        }
      })
      .catch(() => {
        if (live) {
          set(undefined);
          failed(true);
        }
      });
    return () => {
      live = false;
    };
  }, [
    panel,
    refresh,
    s.revision,
    s.usageRevision,
    s.phase,
    s.styleOptIn,
    s.deliveryLab,
  ]);
  const items = snapshot?.items ?? [];
  const confirmed = items.filter((i) => i.status !== "pending");
  const active = confirmed.filter((i) => i.status === "active");
  const pending = items.filter((i) => i.status === "pending");
  const tabs = ["practice", "style", "memory"] as const;
  const titles = {
    practice: l("我的经验", "My methods"),
    style: l("表达习惯", "Speaking style"),
    memory: l("长期记忆", "Memory"),
    pending: l("待你确认", "For review"),
    proof: l("画像依据", "Profile sources"),
    all: l("校正分身", "Review profile"),
    recap: l("个人复盘", "Cue review"),
  };
  const label = (item: Insight) =>
    ({
      style: l("表达习惯", "Speaking style"),
      decision: l("做决定时", "Decisions"),
      experience: l("个人经历", "Experience"),
      constraint: l("需要注意", "Constraints"),
      method: l("应对方法", "Method"),
    })[item.kind];
  const scope = (i: Insight) =>
    [
      i.project,
      sceneOptions(s.ui).find((o) => o.value === i.scene)?.label,
      languages.find((o) => o.value === i.lang)?.label,
    ]
      .filter(Boolean)
      .join(" · ");
  // Prefer one entry per category. Count only the evidence for visible entries.
  const featured = new Set<Insight>();
  for (const tab of ["style", "practice", "memory"]) {
    const item = active.find((i) => category(i) === tab);
    if (item) featured.add(item);
  }
  const portrait = [...new Set([...featured, ...active])].slice(0, 3);
  const docs = meetings(portrait);
  const first = pending[0];
  const tips = snapshot?.tips ?? [];
  const paused = profile?.flags.paused;
  const learning = !!(s.styleOptIn && s.key && !paused);
  const fields = profile?.fields;
  const title =
    fields?.nickname ||
    fields?.role ||
    fields?.occupation ||
    l("完善个人资料", "Complete profile");
  const role = fields?.nickname && (fields.role || fields.occupation);
  const counts = tabs.map((tab) => ({
    tab,
    count: active.filter((item) => category(item) === tab).length,
  }));
  const listing =
    view === "proof"
      ? portrait
      : view === "pending"
        ? pending
        : view === "all"
          ? confirmed
          : confirmed.filter((i) => category(i) === view);
  const stale =
    selected &&
    !items.some(
      (i) =>
        keyOf(i) === keyOf(selected) &&
        i.status === selected.status &&
        i.revision === selected.revision &&
        i.reviewKey === selected.reviewKey,
    );
  function review(item: Insight) {
    report("");
    select(item);
    edit(item.text);
  }
  function close() {
    if (busy) return;
    report("");
    if (selected) select(undefined);
    else open(undefined);
  }
  async function save(item: Insight, apply: boolean) {
    if (busy) return;
    report("");
    lock(true);
    try {
      await updateInsight(item, draft.trim(), apply);
      select(undefined);
      reload((n) => n + 1);
    } catch (e) {
      report((e as Error).message);
      reload((n) => n + 1);
    } finally {
      lock(false);
    }
  }
  async function rate(
    tip: Tip,
    rating: Tip["rating"] | NonNullable<Tip["skill"]>["rating"],
    adopted: boolean,
  ) {
    if (busy) return;
    report("");
    lock(true);
    try {
      const next = tip.skill
        ? await study<Tip[]>("feedback", tip.skill.version, {
            turn: tip.turn,
            meeting: tip.meeting,
            id: tip.skill.id,
            revision: tip.skill.revision,
            rating,
            adopted,
          })
        : await native<Tip[]>("personal.rateCue", {
            turn: tip.turn,
            meeting: tip.meeting,
            rating,
            adopted,
          });
      set((previous) => previous && { ...previous, tips: next });
    } catch (e) {
      report((e as Error).message);
      reload((n) => n + 1);
    } finally {
      lock(false);
    }
  }
  const alert = problem && (
    <p role="alert">
      {problem === "CONFLICT"
        ? l(
            "同一范围已有冲突记录，请先暂停原记录或在管理页调整范围。",
            "Pause the conflicting record or change its scope in the full editor.",
          )
        : errorText(new Error(problem), l)}
    </p>
  );
  const arrow = <Icon name="right" size={14} />;
  function tipCard(tip: Tip) {
    const rating = tip.skill?.rating ?? tip.rating;
    const choices = tip.skill
      ? (["helpful", "repeated", "wrong", "intrusive"] as const)
      : (["helpful", "known", "irrelevant"] as const);
    const captions = {
      helpful: l("有帮助", "Helpful"),
      known: l("已了解", "Knew it"),
      irrelevant: l("不适用", "Not relevant"),
      repeated: l("重复", "Repetitive"),
      wrong: l("错误", "Wrong"),
      intrusive: l("打扰", "Intrusive"),
    };
    return (
      <article key={tip.turn} className="tcBox tcTip">
        <div className="tcLine">
          <span>
            <Icon name="session" size={17} />
            {tip.title}
            {tip.started > 0 && " · "}
            {tip.started > 0 &&
              new Date(tip.started).toLocaleDateString(s.ui, {
                month: "short",
                day: "numeric",
              })}
          </span>
          <button
            aria-pressed={tip.adopted}
            disabled={busy}
            onClick={() => void rate(tip, rating, !tip.adopted)}
          >
            {tip.adopted ? l("已采用", "Used") : l("标记采用", "Mark used")}
          </button>
        </div>
        {tip.skill && (
          <small>
            {l("当时的问题", "Question")} · {tip.skill.question}
          </small>
        )}
        <p>{tip.text}</p>
        {tip.skill && (
          <small>
            {tip.skill.played
              ? l("已播报", "Played")
              : l("未记录播报", "No playback recorded")}{" "}
            · {l("方法", "Method")} v{tip.skill.revision} · {tip.skill.method}
          </small>
        )}
        {tip.skill && rating === "wrong" && (
          <small>
            {l(
              "该版本已停用。撤回评价不会自动恢复使用。",
              "This version is off. Withdrawing the rating won't resume it.",
            )}
          </small>
        )}
        <div className="tcChoices">
          {choices.map((value) => (
            <button
              key={value}
              disabled={busy}
              aria-pressed={rating === value}
              onClick={() =>
                void rate(tip, rating === value ? "" : value, tip.adopted)
              }
            >
              {captions[value]}
            </button>
          ))}
        </div>
      </article>
    );
  }
  const manage = (tab: View) => (
    <button
      className="stageSecondary"
      onClick={() => {
        open(undefined);
        show(tab === "style" ? "style" : "memory");
      }}
    >
      {tab === "style"
        ? l("管理表达习惯", "Manage speaking style")
        : l("管理记忆与决策习惯", "Manage memories & decisions")}
      {arrow}
    </button>
  );
  return (
    <div className="tcCenter">
      <div className="tcIdentity">
        <button
          className="tcName"
          ref={identity}
          disabled={!profile}
          aria-label={l("编辑个人资料", "Edit profile")}
          onClick={() => show("profile")}
        >
          <span className="tcPortrait">
            {profile?.avatar ? (
              <img src={profile.avatar} alt="" />
            ) : (
              <Icon name="session" size={25} />
            )}
          </span>
          <strong>{title}</strong>
          {role && <span>{role}</span>}
          <Icon name="prep" size={13} />
        </button>
        <button
          className="tcLearning"
          data-enabled={learning}
          onClick={() =>
            show(
              paused ? "privacy" : s.styleOptIn && !s.key ? "model" : "style",
            )
          }
        >
          {paused
            ? l("个性化已暂停", "Personalization paused")
            : !s.hermes
              ? l("管理表达习惯", "Speaking preferences")
              : !s.styleOptIn
                ? l("设置会后学习", "Learning settings")
                : !s.key
                  ? l("设置会后学习密钥", "Set learning API key")
                  : l("会后学习已开启", "Learning on")}
          {arrow}
        </button>
        <button
          className="tcSettings"
          aria-label={l("系统设置", "Settings")}
          onClick={() => show("settings")}
        >
          <Icon name="gear" size={22} />
        </button>
      </div>
      {intro}
      {loadError ? (
        <div role="alert">
          {l("暂时无法读取分身数据", "Could not load your twin")}
          <button onClick={() => reload((n) => n + 1)}>
            {l("重试", "Retry")}
          </button>
        </div>
      ) : !snapshot ? (
        <p role="status">{l("正在读取本机记录…", "Loading records…")}</p>
      ) : (
        <>
          <section className="tcBox tcSummary">
            <div className="tcLine">
              <h2>
                <Icon name="reply" size={20} />
                {l("分身眼中的我", "How my twin sees me")}
              </h2>
              {confirmed.length > 0 && (
                <button onClick={() => open("all")}>
                  <Icon name="prep" size={14} />
                  {l("校正", "Edit")}
                </button>
              )}
            </div>
            {portrait.length ? (
              <>
                {portrait.map((item) => (
                  <button
                    className="tcFact"
                    key={keyOf(item)}
                    onClick={() => review(item)}
                  >
                    <span>{lead(item, l)}</span>
                    <b>{item.text}</b>
                  </button>
                ))}
                <button className="tcProof" onClick={() => open("proof")}>
                  <Icon name="doc" size={14} />
                  {docs > 0 &&
                    l("依据 " + docs + " 场会议 · ", docs + " meetings · ")}
                  {l(
                    portrait.length + " 条已确认记录",
                    portrait.length + " confirmed",
                  )}
                  {arrow}
                </button>
              </>
            ) : (
              <div className="tcEmpty">
                <p>
                  {fields?.goals
                    ? l("我的目标 · ", "My goal · ") + fields.goals
                    : l(
                        "你希望分身怎么提醒你？",
                        "What should your twin keep in mind?",
                      )}
                </p>
                <button onClick={() => show("style")}>
                  <Icon name="plus" size={16} />
                  {l("设置表达习惯", "Set speaking preferences")}
                  {arrow}
                </button>
              </div>
            )}
            <div className="tcCounts">
              {counts.map(({ tab, count }) => (
                <button key={tab} onClick={() => open(tab)}>
                  {titles[tab]}
                  {count > 0 ? <b>{count}</b> : arrow}
                </button>
              ))}
            </div>
          </section>
          {first && (
            <section>
              <div className="tcLine">
                <h2>
                  {titles.pending}
                  <span>{pending.length}</span>
                </h2>
                {pending.length > 1 && (
                  <button onClick={() => open("pending")}>
                    {l("查看全部", "View all")}
                    {arrow}
                  </button>
                )}
              </div>
              <article className="tcBox tcPending">
                <h3>{first.text}</h3>
                <small>
                  {label(first)} ·{" "}
                  {l(
                    "来自 " + meetings([first]) + " 场会议",
                    "From " + meetings([first]) + " meetings",
                  )}
                  {scope(first) && " · " + scope(first)}
                </small>
                <div className="tcLine">
                  <button onClick={() => review(first)}>
                    <Icon name="session" size={17} />
                    {l("查看会议原句", "View quotes")}
                    {arrow}
                  </button>
                  <button className="tcPrimary" onClick={() => review(first)}>
                    {l("去核对", "Review")}
                    {arrow}
                  </button>
                </div>
              </article>
            </section>
          )}
          {tips[0] && (
            <section>
              <div className="tcLine">
                <h2>{l("最近的提示", "Recent cue")}</h2>
                <button
                  onClick={() => {
                    report("");
                    open("recap");
                  }}
                >
                  {titles.recap}
                  {arrow}
                </button>
              </div>
              {tipCard(tips[0])}
            </section>
          )}
          {!view && !selected && alert}
        </>
      )}
      <div className="tcLinks">
        <button onClick={() => show("history")}>
          <Icon name="clock" size={17} />
          {l("学习记录", "Learning history")}
          {arrow}
        </button>
        <button onClick={() => show("privacy")}>
          <Icon name="shield" size={17} />
          {l("学习与隐私", "Learning & privacy")}
          {arrow}
        </button>
      </div>
      {view && (
        <Sheet
          variant="mePanel tcReview"
          title={titles[view]}
          back={l("返回", "Back")}
          close={close}
        >
          {view === "recap" ? (
            <>
              <small>
                {l(
                  "仅展示最近 20 条已归档提示。反馈保存在本机，点选后可再次点击撤销。",
                  "The last 20 archived cues. Feedback stays on this device. Tap again to undo.",
                )}
              </small>
              {alert}
              {tips.map(tipCard)}
            </>
          ) : (
            <>
              {view === "practice" && (
                <small>
                  {s.deliveryLab
                    ? l(
                        "包括已确认的决策习惯和经验方法。",
                        "Confirmed decisions and methods.",
                      )
                    : l(
                        "这里展示你确认的决策习惯。",
                        "Your confirmed decision preferences.",
                      )}
                </small>
              )}
              {!listing.length && <p>{l("暂无记录", "No records yet")}</p>}
              {listing.map((item) => (
                <button
                  className="tcEntry"
                  key={keyOf(item)}
                  onClick={() => review(item)}
                >
                  <small>
                    {label(item)}
                    {scope(item) && " · " + scope(item)}
                    {item.status === "paused" && l(" · 已暂停", " · Paused")}
                  </small>
                  <b>{item.text}</b>
                  {view === "proof" &&
                    item.sources.map((src, i) => (
                      <span className="tcQuote" key={i}>
                        <small>{src.title}</small>
                        {src.sample}
                      </span>
                    ))}
                  <small>
                    {item.sources.length
                      ? view === "proof"
                        ? l("校正", "Edit")
                        : l("查看会议原句", "View quotes")
                      : l("手动添加", "Added manually")}
                    {arrow}
                  </small>
                </button>
              ))}
              {view !== "pending" && view !== "proof" && (
                <>
                  {(view === "all" || view === "style") && manage("style")}
                  {view !== "style" && manage("memory")}
                </>
              )}
            </>
          )}
        </Sheet>
      )}
      {selected && (
        <Sheet
          variant="mePanel tcReview"
          title={
            selected.status === "pending"
              ? l("核对分身理解", "Review insight")
              : l("校正记录", "Edit record")
          }
          close={close}
          back={l("返回", "Back")}
        >
          <small>
            {label(selected)}
            {scope(selected) && " · " + scope(selected)}
          </small>
          <textarea
            className="sheetField"
            aria-label={l("分身理解", "Insight")}
            rows={3}
            value={draft}
            maxLength={selected.kind === "method" ? 140 : 180}
            disabled={
              busy ||
              stale ||
              (selected.kind === "method" && selected.status === "paused")
            }
            onChange={(e) => edit(e.target.value)}
          />
          {selected.boundary && (
            <p>
              {l("适用边界 · ", "Boundary · ")}
              {selected.boundary}
            </p>
          )}
          {selected.sources.length ? (
            <>
              <strong>{l("会议原句", "Meeting quotes")}</strong>
              {selected.sources.map((source, i) => (
                <blockquote key={i}>
                  <small>{source.title}</small>
                  <p>{source.sample}</p>
                </blockquote>
              ))}
            </>
          ) : (
            <small>{l("手动添加", "Added manually")}</small>
          )}
          <small>
            {selected.kind === "style"
              ? l(
                  "启用的表达习惯会随适用的提示请求发给 DeepSeek。",
                  "Active preferences go to DeepSeek for applicable cues.",
                )
              : l(
                  "允许会中使用个人资料时，适用的已确认记录可能随请求发给 DeepSeek。",
                  "With profile use enabled, applicable confirmed records may go to DeepSeek.",
                )}
          </small>
          {stale ? (
            <p role="alert">{errorText(new Error("STALE"), l)}</p>
          ) : (
            alert
          )}
          <div className="tcChoices">
            <button
              disabled={busy || stale}
              onClick={() => void save(selected, false)}
            >
              {selected.status === "pending"
                ? l("忽略", "Ignore")
                : selected.status === "active"
                  ? l("暂停使用", "Pause")
                  : l("恢复使用", "Resume")}
            </button>
            {!(selected.kind === "method" && selected.status === "paused") && (
              <button
                className="tcPrimary"
                disabled={busy || stale || !draft.trim()}
                onClick={() => void save(selected, true)}
              >
                {selected.status === "pending"
                  ? l("确认记录", "Confirm")
                  : l("保存修改", "Save")}
              </button>
            )}
          </div>
        </Sheet>
      )}
    </div>
  );
}
