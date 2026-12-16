import { useState } from "react";
import { ConfirmAction, Sheet } from "../Sheet";
import { PersonalCheck } from "./PersonalCheck";
import type { Board, Flags, StudyAction } from "./learning";
import type { Localize } from "./profile";

export function LearningSettings({
  board,
  l,
  busy,
  problem,
  act,
  close,
  enabled,
  hasKey,
  manageOnly,
}: {
  board: Board;
  l: Localize;
  busy: boolean;
  problem: string;
  act: StudyAction;
  close: () => void;
  enabled: boolean;
  hasKey: boolean;
  manageOnly: boolean;
}) {
  const [edit, set] = useState<Flags>(board.options);
  const { keep, reflect, use, revision } = edit;
  const usage = board.usage;
  const dirty =
    keep !== board.options.keep ||
    reflect !== board.options.reflect ||
    use !== board.options.use;
  const closing =
    (board.options.keep && !keep) || (board.options.reflect && !reflect);
  const save = () => void act("options", revision, { keep, reflect, use });
  return (
    <Sheet
      variant="mePanel studySheet studyFull"
      title={l("学习设置", "Learning settings")}
      close={close}
      back={l("返回", "Back")}
    >
      <div className="studyStack">
        <section className="studyPaper studyToggles">
          <div>
            <PersonalCheck
              l={l}
              label={l("保存授权片段", "Save selected exchanges")}
              checked={keep}
              disabled={manageOnly || busy || (!enabled && !keep)}
              change={(v) => set({ ...edit, keep: v, reflect: v && reflect })}
            />
            <small>
              {l(
                "仅限开启后、选定项目资料的会议。在会议详情核对相邻发言，再逐次选择。不会扫描旧会议。",
                "For new meetings with pinned project material. Verify consecutive speakers and approve each exchange. No history scan.",
              )}
            </small>
          </div>
          <div>
            <PersonalCheck
              l={l}
              label={l("允许联网反思", "Allow online review")}
              checked={reflect}
              disabled={manageOnly || busy || !keep || (!enabled && !reflect)}
              change={(v) => set({ ...edit, reflect: v })}
            />
            <small>
              {l(
                "每次反思需单独确认。最多两组原句和一条方法会发给 DeepSeek。每天最多 5 次反思，每次最多发出 3 个计费请求。",
                "Approve each review separately. Up to two exchanges and one method go to DeepSeek. Up to five reviews daily, three metered calls each.",
              )}
            </small>
            {reflect && !hasKey && (
              <p className="studyWarning">
                {l(
                  "请在「系统设置 → 模型配置」配置密钥后再发送。",
                  "Set a key in Settings → Model before sending.",
                )}
              </p>
            )}
          </div>
          <div>
            <PersonalCheck
              l={l}
              label={l("会中使用已确认的方法", "Use approved methods live")}
              checked={use}
              disabled={manageOnly || busy || (!enabled && !use)}
              change={(v) => set({ ...edit, use: v })}
            />
            <small>
              {l(
                "下场符合条件时，现有 DeepSeek 回复请求会带上一条简短方法。不会附上历史原句。随时可停用。",
                "Starting next meeting, a matching short method may join the existing DeepSeek request. No past quotes. Turn off anytime.",
              )}
            </small>
          </div>
        </section>
        {closing && (
          <p className="studyWarning">
            {l(
              "关闭后撤销待分析任务和草稿，无法收回已发送的请求。",
              "Pending reviews and drafts will be removed. Sent requests cannot be recalled.",
            )}{" "}
            {use
              ? l("已确认方法仍可用于会中。", "Approved methods stay on.")
              : l("会中将不使用方法。", "Live use will be off.")}
          </p>
        )}
        {problem && <p role="alert">{problem}</p>}
        <button
          disabled={manageOnly || busy || !dirty}
          className="stagePrimary"
          onClick={save}
        >
          {l("保存设置", "Save settings")}
        </button>
        {usage && usage.metered + usage.uncertain + usage.noMeter > 0 && (
          <section
            className="studyPaper"
            aria-label={l("今日反思用量", "Review usage today")}
          >
            <h3>{l("今日反思用量", "Review usage today")}</h3>
            {usage.metered > 0 && (
              <p>
                {l(
                  `已收到 ${usage.metered} 次用量明细，共输入 ${usage.input}、输出 ${usage.output} 个 token。`,
                  `Usage reports received · ${usage.metered}. Total usage includes ${usage.input} input and ${usage.output} output tokens.`,
                )}
              </p>
            )}
            {usage.uncertain > 0 && (
              <p className="studyWarning">
                {l(
                  `${usage.uncertain} 个请求尚未收到结果，可能已计费，不会自动重发。`,
                  `Requests without a response · ${usage.uncertain}. Charges may apply. No automatic retry.`,
                )}
              </p>
            )}
            {usage.noMeter > 0 && (
              <p>
                {l(
                  `另有 ${usage.noMeter} 个请求未返回完整用量。`,
                  `Responses missing complete usage data · ${usage.noMeter}`,
                )}
              </p>
            )}
            <small>
              {l(
                "费用请以 DeepSeek 账单为准。清空学习数据后仍保留每日用量统计，不含会议内容。",
                "Check your DeepSeek bill for charges. Daily totals remain after clearing learning data. They contain no meeting content.",
              )}
            </small>
          </section>
        )}
        {board.options.keep && board.preferences.length > 0 && (
          <section className="studyPaper studyToggles">
            <h3>{l("本机偏好记忆", "Local memory")}</h3>
            <small>
              {l(
                "只将选中的通用表达偏好同步到本机 Hermes。取消勾选可移除副本。",
                "Copy selected general preferences into Hermes on this device. Uncheck to remove a copy.",
              )}
            </small>
            {board.preferences.map((p) => (
              <div key={p.id}>
                <PersonalCheck
                  l={l}
                  label={p.text}
                  checked={p.selected}
                  disabled={
                    manageOnly || busy || dirty || (!enabled && !p.selected)
                  }
                  change={(v) =>
                    void act("mirror", p.revision, { id: p.id, enabled: v })
                  }
                />
              </div>
            ))}
          </section>
        )}
        <ConfirmAction
          l={l}
          disabled={busy}
          label={l("清空个人学习", "Clear personal learning")}
          title={l("清空个人学习？", "Clear personal learning?")}
          hint={l(
            "清除本机 Hermes 副本、关联评价和全部方法，关闭学习与使用。原始会议和已有表达偏好保留。",
            "Removes all Hermes copies, methods and linked feedback. Learning and live use turn off. Original meetings and speaking preferences stay.",
          )}
          confirm={l("确认清空", "Clear")}
          className="studyDanger"
          onConfirm={() => void act("reset", revision, {})}
        />
      </div>
    </Sheet>
  );
}
