// SPDX-License-Identifier: AGPL-3.0-only
import type { Localize } from "./personal/profile";
import type { TipInput } from "./SourceHistory";
import type { MobileRef } from "./bridge";
import { Icon } from "./SoundArt";
import "./tip-sources.css";

export type PassageLink = {
  id: string;
  updated?: number;
  citation?: { offset: number; length: number; passage?: string };
};

export function liveLink(ref: MobileRef): PassageLink {
  const range = ref.citation;
  const at = range ? range.offset - ref.offset : 0;
  return {
    id: ref.id,
    updated: ref.updated,
    citation: range
      ? { ...range, passage: ref.text.slice(at, at + range.length) }
      : undefined,
  };
}

export function TipSources({
  entries,
  open,
  l,
}: {
  entries: TipInput[];
  open: (link: PassageLink) => void;
  l: Localize;
}) {
  const cited = entries.filter((item) => item.cited);
  const rest = entries.filter((item) => !item.cited);
  const stale = l("来源已移除或更改", "Source changed or removed");
  return (
    <>
      {cited.length > 0 && (
        <details className="turnReview tipSources" open>
          <summary>
            {l("回答明确引用", "Cited in replies")} · {cited.length}
          </summary>
          {cited.map((item) => (
            <div key={item.turn} className="tipCitation">
              <strong>
                {l("提示", "Cue")} {item.turn}
              </strong>
              {item.id && item.citation ? (
                <>
                  <p>{item.citation.answer}</p>
                  <button
                    type="button"
                    className="tipExcerpt"
                    onClick={() => open(item)}
                  >
                    <span>
                      <Icon name="doc" size={15} />
                      {item.label}
                      <Icon name="right" size={15} />
                    </span>
                    <span>{item.citation.passage}</span>
                  </button>
                </>
              ) : (
                <p>{stale}</p>
              )}
            </div>
          ))}
        </details>
      )}
      {rest.length > 0 && (
        <details className="turnReview tipSources">
          <summary>
            {l("提供给助手的资料", "Inputs supplied to the assistant")} ·{" "}
            {rest.length}
          </summary>
          <small>
            {l(
              "以下内容提供给了助手，回答未标注直接引用。",
              "Available to the assistant without an explicit citation.",
            )}
          </small>
          {rest.map((item, i) => (
            <div className="tipInput" key={i}>
              <strong>
                {l("提示", "Cue")} {item.turn}
              </strong>
              {item.id ? (
                <button type="button" onClick={() => open(item)}>
                  {item.label}
                  <Icon name="right" size={14} />
                </button>
              ) : (
                <span>
                  {item.label ||
                    (item.kind === "session"
                      ? l("本场临时角色", "Temporary role")
                      : stale)}
                </span>
              )}
            </div>
          ))}
        </details>
      )}
    </>
  );
}
