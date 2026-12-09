import { useEffect, useRef, useState } from "react";
import { api } from "../../shared/api";
import { knownError, type Message } from "../../shared/i18n";
import { useLocale } from "../../shared/locale";
import type { Note, Preparation, PreparationItem } from "../../shared/types";
import type { Preferences } from "./SessionPage";

interface Props {
  settings: Preferences;
  note?: Note;
}
export function PreparationPanel({ settings, note }: Props) {
  const { t } = useLocale();
  const [result, setResult] = useState<Preparation>();
  const [error, setError] = useState<Message>();
  const [pending, setPending] = useState(false);
  const current = useRef<AbortController | null>(null);
  useEffect(() => () => current.current?.abort(), []);

  async function prepare() {
    if (current.current) return;
    const call = new AbortController();
    current.current = call;
    setPending(true);
    setError(undefined);
    try {
      const selected = note && {
        id: note.knowledgeId || note.id,
        title: (note.topic || note.note).slice(0, 160),
        text: note.note.slice(0, 850),
      };
      const data = await api.prepare(
        settings.scene,
        settings.topic,
        settings.lang,
        selected,
        call.signal,
      );
      if (!call.signal.aborted) setResult(data);
    } catch (err) {
      if (!call.signal.aborted) setError(knownError(err, "hermesFailed"));
    } finally {
      current.current = null;
      if (!call.signal.aborted) setPending(false);
    }
  }

  function renderItem(item: PreparationItem) {
    return (
      <>
        <p>{item.text}</p>
        <details>
          <summary>
            {t("prepSource")} · {result?.sources[item.source - 1]?.title}
          </summary>
          <blockquote>{item.quote}</blockquote>
        </details>
      </>
    );
  }
  return (
    <section aria-label={t("prepare")}>
      <button type="button" onClick={() => void prepare()} disabled={pending}>
        {t("prepare")}
      </button>
      <p role="status">{pending ? t("preparing") : error ? t(error) : ""}</p>
      {result && (
        <div>
          <h3>{t("opening")}</h3>
          {renderItem(result.opening)}
          <h3>{t("questions")}</h3>
          <ol>
            {result.questions.map((item, i) => (
              <li key={i}>{renderItem(item)}</li>
            ))}
          </ol>
        </div>
      )}
    </section>
  );
}
