import { LicenseInfo } from "../../shared/LicenseInfo";
import { useLocale } from "../../shared/locale";
import {
  scenarios,
  type Language,
  type Scenario,
  type Note,
} from "../../shared/types";
import { Transcript } from "../../shared/Transcript";
import { SpeakingPreferences } from "./SpeakingPreferences";
import { PreparationPanel } from "./PreparationPanel";
import { AudioMeter } from "./AudioMeter";
import type { SessionController } from "./sessionController";
export interface Preferences {
  scene: Scenario;
  lang: Language;
  topic: string;
  reference: string;
}
interface Props {
  state: ReturnType<SessionController["snapshot"]>;
  controller: SessionController;
  entries: Note[];
  settings: Preferences;
  change: (patch: Partial<Preferences>) => void;
}
export function SessionPage({
  state,
  controller,
  entries,
  settings,
  change,
}: Props) {
  const { t, language } = useLocale();
  const { record, phase } = state;
  const lines = record?.lines.filter((x) => x.text) ?? [];
  const reference = entries.find((r) => r.id === settings.reference);
  const selected = reference?.note ?? "";
  return (
    <section id="liveView">
      <div className="heading">
        <h1>{t("studio")}</h1>
        <span id="state" className={"chip " + phase} role="status">
          {t(phase)}
        </span>
      </div>
      <div className="grid" data-phase={phase}>
        <article className="console">
          <AudioMeter
            ctx={state.ctx}
            stream={state.stream}
            started={record?.started}
          />
          <div className="cue">
            <small>{t("latest")}</small>
            <p id="cue" aria-live="polite">
              {lines.findLast((l) => l.role === "coach")?.text ?? t("waiting")}
            </p>
            <small
              id="playbackDelay"
              hidden={record?.playbackDelay === undefined}
            >
              {record?.playbackDelay !== undefined &&
                t("playerDelay") +
                  " · " +
                  record.playbackDelay.toFixed(2) +
                  " s"}
            </small>
          </div>
          <button
            className="primary"
            id="start"
            disabled={phase === "ending"}
            onClick={() =>
              void controller.toggle({
                ...settings,
                selected,
                selectedId: reference?.knowledgeId || settings.reference,
                selectedTitle: reference?.topic || selected.slice(0, 64),
              })
            }
          >
            {t(
              (
                {
                  idle: "start",
                  connecting: "cancel",
                  ending: "ending",
                  active: "stop",
                } as const
              )[phase],
            )}
          </button>
          <span className="device">{t("phones")}</span>
          {state.blocked && (
            <button id="unmute" onClick={() => void controller.unmute()}>
              {t("unmute")}
            </button>
          )}
        </article>
        <aside className="panel settings">
          <h2>{t("setup")}</h2>
          <fieldset disabled={phase !== "idle"}>
            <label>
              {t("scene")}
              <select
                id="scene"
                value={settings.scene}
                onChange={(e) => change({ scene: e.target.value as Scenario })}
              >
                {scenarios.map((s) => (
                  <option key={s} value={s}>
                    {t(s)}
                  </option>
                ))}
              </select>
            </label>
            <label>
              {t("output")}
              <select
                id="output"
                value={settings.lang}
                onChange={(e) => change({ lang: e.target.value as Language })}
              >
                <option value="zh">中文 · Mandarin</option>
                <option value="en">English · 英语</option>
              </select>
            </label>
            <label>
              {t("topic")}
              <input
                id="topic"
                value={settings.topic}
                maxLength={100}
                placeholder={t("topicHint")}
                onChange={(e) => change({ topic: e.target.value })}
              />
            </label>
            <label>
              {t("reference")}
              <select
                id="reference"
                value={settings.reference}
                onChange={(e) => change({ reference: e.target.value })}
              >
                <option value="">{t("none")}</option>
                {entries
                  .filter((r) => r.note)
                  .map((r) => (
                    <option key={r.id} value={r.id}>
                      {(r.topic || r.note).slice(0, 64)}
                    </option>
                  ))}
              </select>
            </label>
            <PreparationPanel
              key={JSON.stringify([
                settings.scene,
                settings.lang,
                settings.topic,
                settings.reference,
                selected.slice(0, 850),
              ])}
              settings={settings}
              note={reference}
            />
          </fieldset>
          <SpeakingPreferences
            language={settings.lang}
            latestCue={lines.findLast((l) => l.role === "coach")?.text}
          />
          <p id="recallStatus" role="status">
            {state.recall && [t(state.recall), ...state.titles].join(" · ")}
          </p>
          <div className="rule" />
          <p>{t("privacy")}</p>
          <LicenseInfo language={language} />
        </aside>
        <article className="panel transcript">
          <h2>{t("transcript")}</h2>
          <div id="feed">
            {lines.length ? (
              <Transcript lines={lines.slice(-20)} />
            ) : (
              !state.partial && <p className="empty">{t("emptyFeed")}</p>
            )}
            {state.partial && (
              <div id="partialTranscript" className="line">
                <small>{t("streamingDraft")}</small>
                <span>{state.partial}</span>
              </div>
            )}
          </div>
        </article>
      </div>
    </section>
  );
}
