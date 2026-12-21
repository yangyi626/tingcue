// SPDX-License-Identifier: AGPL-3.0-only
import { useState } from "react";
import { native } from "./bridge";

export type TipInput = {
  turn: number;
  kind: string;
  label: string;
  id: string;
  updated?: number;
  cited?: boolean;
  citation?: {
    offset: number;
    length: number;
    passage: string;
    answer: string;
  };
};

export interface VersionInfo {
  insights?: import("./FileInsights").Insight[];
  insightBatches?: number;
  personalPaused?: boolean;
  kind?: string;
  updated?: number;
  enabled?: boolean;
  project?: string;
  versions?: {
    updated: number;
    excerpt: string;
    enabled: boolean;
    project: string;
  }[];
  transcript?: string[];
  tipInputs?: TipInput[];
  speakers?: import("./personal/TurnReview").SpeakerTurn[];
}

export function SourceHistory({
  source,
  l,
  refresh,
  fail,
}: {
  source: VersionInfo & { id: string; text: string };
  l: (zh: string, en: string) => string;
  refresh: () => Promise<void>;
  fail: (reason: string) => void;
}) {
  const [text, setText] = useState(source.text);
  const [project, setProject] = useState(source.project ?? "");
  const [enabled, setEnabled] = useState(source.enabled !== false);
  const [saving, setSaving] = useState(false);
  const editable =
    source.kind === "note" ||
    source.kind === "image" ||
    source.kind === "meeting";
  if (source.updated == null) return null;
  const changed =
    text !== source.text ||
    project.trim() !== (source.project ?? "") ||
    enabled !== (source.enabled !== false);
  async function save() {
    setSaving(true);
    try {
      await native("revise", {
        id: source.id,
        updated: source.updated,
        enabled,
        project: project.trim(),
        ...(editable ? { text } : {}),
      });
      await refresh();
    } catch (e) {
      fail((e as Error).message);
    } finally {
      setSaving(false);
    }
  }
  return (
    <div className="sourceHistory">
      {source.transcript && source.transcript.length > 0 && (
        <details>
          <summary>{l("会议原始转写", "Meeting transcript")}</summary>
          {source.transcript.map((line, i) => (
            <p key={i}>{line}</p>
          ))}
        </details>
      )}
      <details>
        <summary>{l("更正与引用设置", "Edit and manage use")}</summary>
        <fieldset disabled={saving}>
          <label className="fieldBlock">
            {l("所属项目", "Project")}
            <input
              maxLength={120}
              value={project}
              onChange={(e) => setProject(e.target.value)}
            />
          </label>
          <small>
            {l(
              "填写项目后，会前将主题设为项目名，或固定该项目的资料。留空的资料在未指定项目时可用。",
              "Set the meeting topic to the project name or pin a project source. Unassigned sources are available outside projects.",
            )}
          </small>
          {editable && (
            <label className="fieldBlock">
              {l("当前笔记", "Current note")}
              <textarea
                value={text}
                rows={5}
                onChange={(e) => setText(e.target.value)}
              />
            </label>
          )}
          <label className="keepAudio">
            <input
              type="checkbox"
              checked={enabled}
              onChange={(e) => setEnabled(e.target.checked)}
            />
            {l("允许在备稿和会中引用", "Use in preparation and live cues")}
          </label>
          <small>
            {l(
              "更正保留历史版本和原始转写。停用后仍可浏览，知识图谱和会中提示将不再引用。",
              "Corrections preserve prior versions and original transcripts. Disabled items stay readable and leave the map and live cues.",
            )}
          </small>
          <button
            className="emeraldBtn"
            type="button"
            disabled={!changed || !text.trim()}
            onClick={() => void save()}
          >
            {l("保存更改", "Save changes")}
          </button>
        </fieldset>
      </details>
      {!!source.versions?.length && (
        <details>
          <summary>
            {l("历史版本", "Prior versions")} · {source.versions.length}
          </summary>
          {source.versions.map((v) => (
            <article key={v.updated}>
              <small>
                {new Date(v.updated).toLocaleString(l("zh-CN", "en-US"))} ·{" "}
                {l("仅供查阅", "Reference only")}
                {v.project && " · " + v.project}
                {v.enabled === false &&
                  l(" · 当时已停用", " · Disabled at the time")}
              </small>
              <p>{v.excerpt}</p>
            </article>
          ))}
        </details>
      )}
    </div>
  );
}
