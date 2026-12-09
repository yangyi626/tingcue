import { Fragment, useEffect, useRef } from "react";
import type { ReactNode } from "react";
import type { Note } from "../../shared/types";
import { useLocale } from "../../shared/locale";
import { Transcript } from "../../shared/Transcript";
import { clean, date, sourceLabel, title } from "./presentation";
import { notes } from "../../entities/note/store";
function inline(line: string) {
  return line
    .split(/(\*\*[^*]+\*\*)/)
    .map((part, i) =>
      part.startsWith("**") && part.endsWith("**") ? (
        <strong key={i}>{part.slice(2, -2)}</strong>
      ) : (
        <Fragment key={i}>{part}</Fragment>
      ),
    );
}
function NoteBody({ text }: { text: string }) {
  const blocks: ReactNode[] = [];
  let items: ReactNode[] = [];
  const flush = () => {
    if (items.length) {
      blocks.push(<ul key={blocks.length}>{items}</ul>);
      items = [];
    }
  };
  for (const line of text.split("\n")) {
    const bullet = line.match(/^\s*[-*•]\s+(.+)/);
    if (bullet) {
      items.push(<li key={items.length}>{inline(bullet[1])}</li>);
      continue;
    }
    flush();
    if (!line.trim()) continue;
    const h = line.match(/^#{1,6}\s+(.+)/);
    blocks.push(
      h ? (
        <h3 key={blocks.length}>{inline(h[1])}</h3>
      ) : (
        <p key={blocks.length}>{inline(line)}</p>
      ),
    );
  }
  flush();
  return <div className="noteBody">{blocks}</div>;
}
export function NoteReader({
  row,
  entries,
  canUse,
  extracting,
  open,
  onUse,
  close,
}: {
  row: Note;
  entries: Note[];
  canUse: boolean;
  extracting: boolean;
  open: (id: string) => void;
  onUse: (r: Note) => void;
  close: () => void;
}) {
  const { t, language } = useLocale();
  const dialog = useRef<HTMLDialogElement>(null);
  useEffect(() => {
    const el = dialog.current;
    if (el && !el.open) el.showModal();
  }, []);
  useEffect(() => {
    dialog.current?.scrollTo(0, 0);
  }, [row.id]);
  const topic = row.topic?.trim().toLocaleLowerCase();
  const related = topic
    ? entries.filter(
        (x) => x.id !== row.id && x.topic?.trim().toLocaleLowerCase() === topic,
      )
    : [];
  const lines = row.lines.filter((l) => l.text);
  return (
    <dialog
      id="reader"
      ref={dialog}
      aria-labelledby="readerTitle"
      onClose={close}
    >
      <div className="readerBar">
        <small id="readerMeta">
          {[
            t(row.scene ?? "manual"),
            date(row, language),
            t(sourceLabel(row)),
          ].join(" · ")}
        </small>
        <button id="closeReader" onClick={() => dialog.current?.close()}>
          {t("close")}
        </button>
      </div>
      <div id="readerBody" className="reading">
        <h2 id="readerTitle">{title(row, t)}</h2>
        {row.note && <NoteBody text={row.note} />}
        {lines.length > 0 ? (
          <details className="sourceLines" key={row.id}>
            <summary>{t("raw")}</summary>
            <Transcript lines={lines} />
          </details>
        ) : (
          row.remote && <p className="stamp">{t("noSource")}</p>
        )}
        <div className="readerActions">
          {row.note && canUse && (
            <button className="dark" onClick={() => onUse(row)}>
              {t("useNext")}
            </button>
          )}
          {row.sync === "pending" && (
            <button onClick={() => void notes.sync(row)}>{t("retry")}</button>
          )}
          {!row.note && lines.some((l) => l.role === "room") && (
            <button
              disabled={extracting}
              onClick={() => void notes.extract(row)}
            >
              {t(extracting ? "working" : "extract")}
            </button>
          )}
        </div>
        {related.length > 0 && (
          <div className="related">
            <h3>{t("sameTopic")}</h3>
            {related.map((r) => (
              <button key={r.id} onClick={() => open(r.id)}>
                {[
                  date(r, language),
                  t(r.scene ?? "manual"),
                  clean(r.note).slice(0, 48) || title(r, t),
                ].join(" · ")}
              </button>
            ))}
          </div>
        )}
      </div>
    </dialog>
  );
}
