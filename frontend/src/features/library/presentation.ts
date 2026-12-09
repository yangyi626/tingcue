import type { Note } from "../../shared/types";
import type { Translate } from "../../shared/i18n";
export const clean = (text = "") =>
  text
    .replace(/^\s*[#>*•-]+\s*/gm, "")
    .replaceAll("**", "")
    .trim();
export const title = (r: Note, t: Translate) =>
  r.topic?.trim() ||
  clean(r.note || r.lines.find((l) => l.text)?.text)
    .split("\n")[0]
    .slice(0, 80) ||
  t("pendingNote");
export const sourceLabel = (r: Note) =>
  r.sync === "saved"
    ? "synced"
    : r.sync === "pending"
      ? "pending"
      : "browserOnly";
export function date(r: Note, language: string) {
  return new Intl.DateTimeFormat(language === "zh" ? "zh-CN" : "en", {
    year: "numeric",
    month: "short",
    day: "numeric",
  }).format(r.started);
}
