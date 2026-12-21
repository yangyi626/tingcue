import { useState } from "react";
import { ConfirmAction, Sheet } from "../Sheet";
import { Icon } from "../SoundArt";
import {
  study,
  studyError,
  jobState,
  type Board,
  type StudyLink,
  type StudyAction,
  type Quote,
} from "./learning";
import type { Localize } from "./profile";

export function LearningJobs({
  l,
  board,
  busy,
  problem,
  enabled,
  act,
  openSource,
  close,
}: {
  l: Localize;
  board: Board;
  busy: boolean;
  problem: string;
  enabled: boolean;
  act: StudyAction;
  openSource: StudyLink;
  close: () => void;
}) {
  const [scope, choose] = useState("");
  const [query, input] = useState("");
  const [results, result] = useState<{
    board: Board;
    hits: (Quote & { body: string })[];
  }>();
  // A refresh can withdraw any hit, even if the selected job is still present.
  const hits = results?.board === board ? results.hits : undefined;
  const [pending, wait] = useState(false);
  const [error, report] = useState("");
  const selected = board.jobs.find((j) => j.id === scope && j.searchable);
  async function search() {
    if (!selected || !query.trim() || pending) return;
    wait(true);
    report("");
    result(undefined);
    try {
      result({
        board,
        hits: await study<(Quote & { body: string })[]>(
          "search",
          selected.revision,
          {
            id: selected.id,
            query: query.trim(),
          },
        ),
      });
    } catch (e) {
      report(studyError(e, l));
    } finally {
      wait(false);
    }
  }
  return (
    <Sheet
      variant="mePanel studySheet studyFull"
      title={l("授权片段", "Saved exchanges")}
      close={close}
      back={l("返回", "Back")}
    >
      <div className="studyStack">
        <small>
          {l(
            "查询只在本机进行，范围为所选片段的项目资料、角色、场景、语言和目标。",
            "Search stays on your device and uses the selected material, role, scenario, language and goal.",
          )}
        </small>
        {problem && <p role="alert">{problem}</p>}
        {board.jobs.map((job) => (
          <section className="studyPaper" key={job.id}>
            <div className="studyMeta">
              <span>{job.project}</span>
              <span>
                {job.requests} {l("次请求", "calls")}
              </span>
            </div>
            <strong>{job.title}</strong>
            <small>{jobState(job, l)}</small>
            <div className="studyActions">
              <button className="studyLink" onClick={() => openSource(job)}>
                {l("查看原句", "Open quote")}
                <Icon name="right" size={15} />
              </button>
              {enabled && job.searchable && (
                <button
                  className="studyLink"
                  disabled={pending}
                  aria-expanded={selected?.id === job.id}
                  onClick={() => {
                    choose(scope === job.id ? "" : job.id);
                    input("");
                    result(undefined);
                    report("");
                  }}
                >
                  {l("查找相关片段", "Find related")}
                </button>
              )}
              {!job.linked && (
                <ConfirmAction
                  l={l}
                  className="studyDanger"
                  disabled={busy}
                  label={l("撤回", "Withdraw")}
                  title={l("撤回这段授权？", "Withdraw this exchange?")}
                  hint={l(
                    "清除本机副本和关联草稿，保留原始会议。已发送的请求无法收回。",
                    "Removes this local copy and related drafts. Meetings stay. Sent requests cannot be recalled.",
                  )}
                  confirm={l("确认撤回", "Withdraw")}
                  onConfirm={() =>
                    void act("withdraw", job.revision, {
                      id: job.id,
                      stage: job.stage,
                    })
                  }
                />
              )}
            </div>
            {selected?.id === job.id && enabled && (
              <form
                className="studyStack"
                onSubmit={(e) => {
                  e.preventDefault();
                  void search();
                }}
              >
                <input
                  type="search"
                  maxLength={120}
                  aria-label={l("搜索授权片段", "Search saved exchanges")}
                  placeholder={l("输入原句关键词", "Enter keywords")}
                  disabled={pending}
                  value={query}
                  onChange={(e) => {
                    input(e.target.value);
                    result(undefined);
                    report("");
                  }}
                />
                <button
                  className="stageSecondary"
                  type="submit"
                  disabled={!query.trim() || pending}
                >
                  {pending
                    ? l("查找中…", "Searching…")
                    : l("本机检索", "Search on device")}
                </button>
                {error && <p role="alert">{error}</p>}
                {hits?.length === 0 && (
                  <small role="status">
                    {l("没有匹配的授权片段。", "No matching exchanges.")}
                  </small>
                )}
                {hits?.map((hit) => (
                  <button
                    type="button"
                    className="studyResult"
                    key={hit.doc}
                    onClick={() => openSource(hit)}
                  >
                    <small>{hit.title}</small>
                    {hit.body}
                  </button>
                ))}
              </form>
            )}
          </section>
        ))}
        {!board.jobs.length && (
          <p>{l("还没有授权片段。", "No authorized exchanges yet.")}</p>
        )}
      </div>
    </Sheet>
  );
}
