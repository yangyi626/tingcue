import "./library.css";
import { useState } from "react";
import { useLocale } from "../../shared/locale";
import type { Note } from "../../shared/types";
import { collections, NoteCard, TopicTree } from "./NoteViews";
import { NoteReader } from "./NoteReader";
import { notes } from "../../entities/note/store";
import type { useLibrary } from "./useLibrary";
export function LibraryPage({
  library,
  canUse,
  onUse,
  active,
}: {
  library: ReturnType<typeof useLibrary>;
  canUse: boolean;
  onUse: (r: Note) => void;
  active: boolean;
}) {
  const { t } = useLocale();
  const { entries, status, extracting } = library;
  const [scope, setScope] = useState<"all" | (typeof collections)[number]>(
    "all",
  );
  const [mode, setMode] = useState<"cards" | "map">("cards");
  const [search, setSearch] = useState("");
  const [limit, setLimit] = useState(24);
  const [selected, open] = useState<string | null>(null);
  const [writing, setWriting] = useState(false);
  const row = entries.find((r) => r.id === selected);
  const q = search.trim().toLocaleLowerCase();
  const matches = entries.filter(
    (r) =>
      (scope === "all" || (r.scene ?? "manual") === scope) &&
      (!q ||
        [r.topic, r.note, ...r.lines.map((l) => l.text)].some((v) =>
          v?.toLocaleLowerCase().includes(q),
        )),
  );
  const empty = entries.length === 0 && !q && scope === "all";
  return (
    <section id="libView" hidden={!active}>
      <div className="heading">
        <h1>{t("library")}</h1>
        <button
          id="add"
          className="dark"
          aria-expanded={writing}
          onClick={() => setWriting(!writing)}
        >
          {t("add")}
        </button>
      </div>
      {writing && (
        <form
          id="noteForm"
          className="panel"
          onSubmit={async (e) => {
            e.preventDefault();
            const data = new FormData(e.currentTarget);
            const note = String(data.get("note") ?? "").trim();
            if (!note) return;
            const r: Note = {
              id: crypto.randomUUID(),
              started: Date.now(),
              topic: String(data.get("topic") ?? "").trim(),
              note,
              lines: [],
            };
            await notes.save(r);
            setWriting(false);
            setScope("all");
            setMode("cards");
            setSearch("");
            setLimit(24);
            open(r.id);
          }}
        >
          <label>
            {t("noteTopic")}
            <input id="noteTopic" name="topic" maxLength={100} />
          </label>
          <label>
            {t("content")}
            <textarea
              autoFocus
              id="noteText"
              name="note"
              rows={4}
              required
              maxLength={3000}
            />
          </label>
          <button className="dark">{t("save")}</button>
        </form>
      )}
      <div className="liblayout">
        <aside className="shelf">
          <h2>{t("collections")}</h2>
          <div id="sceneFilters">
            {(["all", ...collections] as const).map((scene) => (
              <button
                className="shelfItem"
                data-scene={scene}
                key={scene}
                aria-pressed={scope === scene}
                onClick={() => {
                  setScope(scene);
                  setLimit(24);
                }}
              >
                <span>{t(scene)}</span>
                <small>
                  {scene === "all"
                    ? entries.length
                    : entries.filter((r) => (r.scene ?? "manual") === scene)
                        .length}
                </small>
              </button>
            ))}
          </div>
        </aside>
        <div className="libbody">
          <div className="libtools">
            <input
              id="search"
              type="search"
              aria-label={t("search")}
              placeholder={t("search")}
              value={search}
              onChange={(e) => {
                setSearch(e.target.value);
                setLimit(24);
              }}
            />
            <div className="switch" role="group" aria-label={t("library")}>
              {(["cards", "map"] as const).map((v) => (
                <button
                  key={v}
                  id={v + "Mode"}
                  aria-pressed={mode === v}
                  onClick={() => setMode(v)}
                >
                  {t(v)}
                </button>
              ))}
            </div>
          </div>
          <div id="libStatus" role="status">
            {status === "loading" && <small>{t("loadingArchive")}</small>}
            {status === "offline" && (
              <>
                <small>{t("archiveOffline")}</small>
                <button onClick={library.refresh}>{t("retryLoad")}</button>
              </>
            )}
          </div>
          <div id="records">
            {matches.length === 0 ? (
              <div className="libraryEmpty">
                <i className="stackIcon" aria-hidden="true" />
                <h3>
                  {t(
                    empty
                      ? status === "loading"
                        ? "loadingArchive"
                        : "emptyShelf"
                      : "noMatch",
                  )}
                </h3>
                {empty && status !== "loading" && <p>{t("emptyHelp")}</p>}
              </div>
            ) : mode === "map" ? (
              <TopicTree rows={matches} open={open} />
            ) : (
              <>
                <div className="cardGrid">
                  {matches.slice(0, limit).map((r) => (
                    <NoteCard key={r.id} row={r} open={() => open(r.id)} />
                  ))}
                </div>
                {matches.length > limit && (
                  <button className="more" onClick={() => setLimit(limit + 24)}>
                    {t("more")}
                  </button>
                )}
              </>
            )}
          </div>
        </div>
      </div>
      {active && row && (
        <NoteReader
          row={row}
          entries={entries}
          canUse={canUse}
          extracting={extracting.has(row.id)}
          open={open}
          onUse={(r) => {
            open(null);
            onUse(r);
          }}
          close={() => open(null)}
        />
      )}
    </section>
  );
}
