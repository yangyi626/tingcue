import { useState } from "react";
import { Sheet } from "../Sheet";
import { PersonalCheck } from "./PersonalCheck";
import {
  study,
  studyError,
  topic,
  type Preview,
  type Exchange,
} from "./learning";
import type { Localize } from "./profile";
import "./learning.css";

export function Dialogue({ pair, l }: { pair: Exchange; l: Localize }) {
  return (
    <dl className="studyDialogue">
      <div>
        <dt>{l("对方", "Other")}</dt>
        <dd>{pair.S}</dd>
      </div>
      <div>
        <dt>{l("我", "Me")}</dt>
        <dd>{pair.A}</dd>
      </div>
    </dl>
  );
}
export function StudyExchange({
  meeting,
  n,
  revision,
  l,
}: {
  meeting: string;
  n: number;
  revision: number;
  l: Localize;
}) {
  const [preview, set] = useState<Preview>();
  const [agree, allow] = useState(false);
  const [busy, lock] = useState(false);
  const [error, fail] = useState("");
  const [status, notify] = useState("");
  async function inspect() {
    lock(true);
    fail("");
    notify("");
    allow(false);
    try {
      set(await study<Preview>("preview", revision, { meeting, n, revision }));
    } catch (e) {
      fail(studyError(e, l));
    } finally {
      lock(false);
    }
  }
  async function save(reflect: boolean) {
    if (!preview || !agree || busy) return;
    lock(true);
    fail("");
    try {
      const queued = await study<boolean>("queue", revision, {
        meeting,
        n,
        revision,
        ticket: preview.ticket,
        confirmed: true,
        allowContext: agree,
        reflect,
      });
      set(undefined);
      notify(
        !queued
          ? l(
              "已有相同片段，不会重复发送。",
              "Already recorded. No duplicate send.",
            )
          : reflect
            ? l(
                "已加入反思队列，可在「我的 → 个人学习」查看进度。",
                "Queued. Check Me → Personal learning for progress.",
              )
            : l(
                "已保存到本机，未发送。",
                "Saved on this device. Nothing sent.",
              ),
      );
    } catch (e) {
      fail(studyError(e, l));
    } finally {
      lock(false);
    }
  }
  return (
    <>
      <button
        className="stageSecondary"
        disabled={busy}
        onClick={() => void inspect()}
      >
        {l("预览学习片段", "Preview exchange")}
      </button>
      {status && <p role="status">{status}</p>}
      {error && !preview && <p role="alert">{error}</p>}
      {preview && (
        <Sheet
          variant="mePanel studySheet"
          title={l("核对学习片段", "Review exchange")}
          back={l("返回", "Back")}
          close={() => {
            if (!busy) {
              set(undefined);
              fail("");
            }
          }}
        >
          <div className="studyStack">
            <section className="studyPaper">
              <h3>
                {preview.project} · {topic(preview.goal, l)}
              </h3>
              <Dialogue pair={preview} l={l} />
            </section>
            {preview.reflect && preview.peer && (
              <section className="studyPaper">
                <h3>
                  {l(
                    "反思时一起发送的上次片段",
                    "Previous exchange included in review",
                  )}
                </h3>
                <Dialogue pair={preview.peer} l={l} />
                {preview.method && (
                  <p>
                    {l("已确认的方法", "Approved method")} · {preview.method}
                  </p>
                )}
              </section>
            )}
            <PersonalCheck
              l={l}
              disabled={busy}
              label={l(
                "允许保存我的原句和对方的上句。对方的话只用作语境。",
                "Save my words and the preceding line. The other speaker provides context only.",
              )}
              checked={agree}
              change={allow}
            />
            {preview.reflect && (
              <p className="studyHint">
                {l(
                  "选择反思会将上方原句和相关方法发给 DeepSeek，最多请求 3 次，按量计费。不会发送录音。",
                  "Review sends the quotes and relevant method above to DeepSeek in up to 3 metered calls. Audio stays here.",
                )}
              </p>
            )}
            {error && <p role="alert">{error}</p>}
            {preview.reflect && (
              <button
                className="stagePrimary"
                disabled={!agree || busy}
                onClick={() => void save(true)}
              >
                {l("发送并反思", "Send for review")}
              </button>
            )}
            <button
              className={preview.reflect ? "stageSecondary" : "stagePrimary"}
              disabled={!agree || busy}
              onClick={() => void save(false)}
            >
              {l("仅保存本次片段到本机", "Save this exchange locally only")}
            </button>
          </div>
        </Sheet>
      )}
    </>
  );
}
