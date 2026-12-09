import { useEffect, useMemo, useState, useSyncExternalStore } from "react";
import { scenarios, type Language } from "../shared/types";
import { translator } from "../shared/i18n";
import { LocaleContext } from "../shared/locale";
import { usePreference } from "../shared/usePreference";
import { SessionPage, type Preferences } from "../features/session/SessionPage";
import { SessionController } from "../features/session/sessionController";
import { LibraryPage } from "../features/library/LibraryPage";
import { useLibrary } from "../features/library/useLibrary";

const pages = ["session", "library"] as const;
const readPage = () => (location.hash === "#library" ? "library" : "session");
function subscribe(fn: () => void) {
  window.addEventListener("hashchange", fn);
  return () => window.removeEventListener("hashchange", fn);
}
export function App() {
  const page = useSyncExternalStore(subscribe, readPage);
  const [language, changeLanguage] = usePreference<Language>(
    "ui",
    ["zh", "en"],
    navigator.language.startsWith("zh") ? "zh" : "en",
  );
  const locale = useMemo(
    () => ({ language, t: translator(language) }),
    [language],
  );
  const { t } = locale;
  const [lang, setLang] = usePreference<Language>("output", ["zh", "en"], "zh");
  const [scene, setScene] = usePreference("scene", scenarios, "discussion");
  const [topic, setTopic] = useState("");
  const [reference, setReference] = useState("");
  const [controller] = useState(() => new SessionController());
  const session = useSyncExternalStore(
    controller.subscribe,
    controller.snapshot,
  );
  const library = useLibrary(page === "library");
  useEffect(() => {
    document.documentElement.lang = language === "zh" ? "zh-CN" : "en";
  }, [language]);
  useEffect(() => () => controller.dispose(), [controller]);
  function change(p: Partial<Preferences>) {
    if (p.lang) setLang(p.lang);
    if (p.scene) setScene(p.scene);
    if (p.topic !== undefined) setTopic(p.topic);
    if (p.reference !== undefined) setReference(p.reference);
  }
  const warning = library.warning ?? session.warning;
  return (
    <LocaleContext.Provider value={locale}>
      <header>
        <div className="top">
          <div className="brand">
            <i className="mark" aria-hidden="true">
              <b />
              <b />
              <b />
              <b />
            </i>
            TingCue
          </div>
          <nav aria-label={language === "zh" ? "主导航" : "Main navigation"}>
            {pages.map((p) => (
              <a
                key={p}
                id={p === "session" ? "liveTab" : "libTab"}
                href={"#" + p}
                aria-current={p === page ? "page" : undefined}
              >
                {t(p === "session" ? "live" : "library")}
              </a>
            ))}
          </nav>
          <select
            id="ui"
            aria-label="Interface language / 界面语言"
            value={language}
            onChange={(e) => changeLanguage(e.target.value as Language)}
          >
            <option value="zh">中文</option>
            <option value="en">English</option>
          </select>
        </div>
      </header>
      <main>
        {page === "session" && (
          <SessionPage
            state={session}
            controller={controller}
            entries={library.entries}
            settings={{ lang, scene, topic, reference }}
            change={change}
          />
        )}
        <LibraryPage
          active={page === "library"}
          library={library}
          canUse={session.phase === "idle"}
          onUse={(r) => {
            setReference(r.id);
            if (r.topic) setTopic(r.topic);
            location.hash = "session";
          }}
        />
        <p id="alert" role="status">
          {warning ? t(warning) : ""}
        </p>
      </main>
    </LocaleContext.Provider>
  );
}
