import { useEffect, useState } from "react";
import { api } from "../../shared/api";
import { knownError, type Message } from "../../shared/i18n";
import { useLocale } from "../../shared/locale";
import type { Language } from "../../shared/types";

interface Props {
  language: Language;
  latestCue?: string;
}
function Editor({ language, latestCue }: Props) {
  const { t } = useLocale();
  const [entries, setEntries] = useState<string[]>();
  const [revision, setRevision] = useState(0);
  const [text, setText] = useState("");
  const [previous, setPrevious] = useState<string>();
  const [busy, setBusy] = useState(false);
  const [status, setStatus] = useState<Message>();
  useEffect(() => {
    const controller = new AbortController();
    api
      .preferences(controller.signal)
      .then((value) => {
        if (!controller.signal.aborted) setEntries(value);
      })
      .catch(() => {
        if (!controller.signal.aborted) setStatus("memoryOffline");
      });
    return () => controller.abort();
  }, [revision]);
  function reset() {
    setText("");
    setPrevious(undefined);
    setStatus(undefined);
  }
  async function change(old?: string, next?: string) {
    setBusy(true);
    try {
      setEntries(await api.editPreference(old, next));
      reset();
      setStatus(next ? "savedStyle" : "forgotStyle");
    } catch (err) {
      setStatus(knownError(err, "memoryOffline"));
    } finally {
      setBusy(false);
    }
  }
  async function suggest() {
    if (!latestCue) return;
    setBusy(true);
    try {
      const draft = await api.suggestPreference(
        language,
        latestCue.slice(0, 2200),
      );
      setPrevious(undefined);
      setText(draft);
      setStatus("reviewStyle");
    } catch (err) {
      setStatus(knownError(err));
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <fieldset disabled={busy || !entries}>
        {entries && entries.length > 0 && (
          <ul className="speakingStyles">
            {entries.map((entry) => (
              <li key={entry}>
                <span>{entry}</span>{" "}
                <button
                  type="button"
                  onClick={() => {
                    setPrevious(entry);
                    setText(entry);
                    setStatus(undefined);
                  }}
                >
                  {t("editPreference")}
                </button>{" "}
                <button type="button" onClick={() => void change(entry)}>
                  {t("forgetPreference")}
                </button>
              </li>
            ))}
          </ul>
        )}
        <label>
          {t("speakingStyle")}
          <textarea
            rows={2}
            maxLength={1375}
            placeholder={t("styleExample")}
            value={text}
            onChange={(e) => setText(e.target.value)}
          />
        </label>
        <button
          type="button"
          disabled={!text.trim() || previous === text.trim()}
          onClick={() => void change(previous, text.trim())}
        >
          {t("rememberStyle")}
        </button>{" "}
        {previous && (
          <button type="button" onClick={reset}>
            {t("cancel")}
          </button>
        )}
        {latestCue && !text && (
          <button type="button" onClick={() => void suggest()}>
            {t("suggestStyle")}
          </button>
        )}
      </fieldset>
      {status && ["memoryOffline", "preferenceChanged"].includes(status) && (
        <button
          type="button"
          onClick={() => {
            reset();
            setEntries(undefined);
            setRevision((x) => x + 1);
          }}
        >
          {t("reloadStyle")}
        </button>
      )}
      <p role="status">
        {status ? t(status) : entries ? "" : t("styleLoading")}
      </p>
    </>
  );
}
export function SpeakingPreferences(props: Props) {
  const { t } = useLocale();
  const [open, setOpen] = useState(false);
  return (
    <details onToggle={(event) => setOpen(event.currentTarget.open)}>
      <summary>{t("speakingPreferences")}</summary>
      {open && <Editor {...props} />}
    </details>
  );
}
