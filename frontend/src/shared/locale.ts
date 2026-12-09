import { createContext, useContext } from "react";
import { translator, type Translate } from "./i18n";
import type { Language } from "./types";
export const LocaleContext = createContext<{
  language: Language;
  t: Translate;
}>({ language: "zh", t: translator("zh") });
export const useLocale = () => useContext(LocaleContext);
