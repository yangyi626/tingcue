import { useLocale } from "../../shared/locale";
import { scenarios, type Note } from "../../shared/types";
import { clean, date, sourceLabel, title } from "./presentation";
export const collections = [...scenarios, "manual"] as const;
export function NoteCard({ row, open }: { row: Note; open: () => void }) {
  const { t, language } = useLocale();
  const headline = title(row, t);
  const first = clean(row.note || row.lines.find((l) => l.text)?.text);
  const excerpt = first.startsWith(headline)
    ? first.slice(headline.length).trim()
    : first;
  return (
    <button
      className="noteCard"
      data-scene={row.scene ?? "manual"}
      onClick={open}
    >
      <span className="cardMeta">
        <span className="category">{t(row.scene ?? "manual")}</span>
        <span>{date(row, language)}</span>
      </span>
      <strong className="cardTitle">{headline}</strong>
      {excerpt && <span className="excerpt">{excerpt.slice(0, 180)}</span>}
      <small className="sourceLabel">{t(sourceLabel(row))}</small>
    </button>
  );
}
export function TopicTree({
  rows,
  open,
}: {
  rows: Note[];
  open: (id: string) => void;
}) {
  const { t, language } = useLocale();
  return (
    <div className="topicTree">
      {collections.map((scene) => {
        const groups = new Map<string, Note[]>();
        for (const row of rows.filter((r) => (r.scene ?? "manual") === scene)) {
          const key = row.topic?.trim().toLocaleLowerCase() ?? "";
          const group = groups.get(key) ?? [];
          group.push(row);
          groups.set(key, group);
        }
        if (!groups.size) return null;
        return (
          <section className="treeScene" key={scene} data-scene={scene}>
            <h3>{t(scene)}</h3>
            {[...groups].map(([key, group]) => (
              <details key={key} className="branch">
                <summary>
                  {group[0].topic?.trim() || t("untitledTopic")}
                  <small>{group.length}</small>
                </summary>
                {group.map((r) => (
                  <button
                    className="leaf"
                    key={r.id}
                    onClick={() => open(r.id)}
                  >
                    {date(r, language)} ·{" "}
                    {(
                      clean(r.note || r.lines[0]?.text).split("\n")[0] ||
                      title(r, t)
                    ).slice(0, 72)}
                  </button>
                ))}
              </details>
            ))}
          </section>
        );
      })}
    </div>
  );
}
