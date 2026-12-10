import type { Line } from "./types";
import { useLocale } from "./locale";
export function Transcript({ lines }: { lines: Line[] }) {
  const { t } = useLocale();
  return lines.map((l, i) => (
    <div className="line" data-role={l.role} key={l.id ?? i}>
      <small>{t(l.role)}</small>
      <span>{l.text}</span>
    </div>
  ));
}
