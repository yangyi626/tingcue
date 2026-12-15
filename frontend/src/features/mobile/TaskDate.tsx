import { useState } from "react";
import { Sheet } from "./Sheet";
import { Icon } from "./SoundArt";
type L = (zh: string, en: string) => string;
const dayKey = (d: Date) =>
  [
    d.getFullYear(),
    String(d.getMonth() + 1).padStart(2, "0"),
    String(d.getDate()).padStart(2, "0"),
  ].join("-");
export const fromKey = (day: string) => new Date(day + "T12:00:00");
export const relative = (days: number) => {
  const d = new Date();
  d.setDate(d.getDate() + days);
  return dayKey(d);
};
export function shortDate(day: string, l: L) {
  if (!day) return l("无截止日期", "No deadline");
  if (day === relative(0)) return l("今天", "Today");
  if (day === relative(1)) return l("明天", "Tomorrow");
  const dt = fromKey(day);
  return dt.toLocaleDateString(l("zh-CN", "en-US"), {
    month: "short",
    day: "numeric",
    year: dt.getFullYear() !== new Date().getFullYear() ? "numeric" : undefined,
  });
}
export function Calendar({
  value,
  l,
  change,
  close,
}: {
  value: string;
  l: L;
  change: (day: string) => void;
  close: () => void;
}) {
  const [month, setMonth] = useState(fromKey(value || relative(0)));
  const year = month.getFullYear(),
    m = month.getMonth();
  const offset = (new Date(year, m, 1).getDay() + 6) % 7;
  const count = new Date(year, m + 1, 0).getDate();
  function choose(day: string) {
    change(day);
    close();
  }
  return (
    <Sheet
      title={l("截止日期", "Due date")}
      back={l("关闭", "Close")}
      close={close}
    >
      <div className="calendarQuick">
        {[relative(0), relative(1), ""].map((day) => (
          <button type="button" key={day} onClick={() => choose(day)}>
            {shortDate(day, l)}
          </button>
        ))}
      </div>
      <div className="calendarTitle">
        <button
          type="button"
          aria-label={l("上个月", "Previous month")}
          onClick={() => setMonth(new Date(year, m - 1, 1))}
        >
          <Icon name="left" />
        </button>
        {month.toLocaleDateString(l("zh-CN", "en-US"), {
          year: "numeric",
          month: "long",
        })}
        <button
          type="button"
          aria-label={l("下个月", "Next month")}
          onClick={() => setMonth(new Date(year, m + 1, 1))}
        >
          <Icon name="right" />
        </button>
      </div>
      <div className="dateGrid">
        {l("一 二 三 四 五 六 日", "Mo Tu We Th Fr Sa Su")
          .split(" ")
          .map((d) => (
            <small key={d}>{d}</small>
          ))}
        {Array.from({ length: count }, (_, i) => {
          const day = dayKey(new Date(year, m, i + 1));
          return (
            <button
              key={day}
              type="button"
              aria-label={day}
              aria-pressed={value === day}
              data-today={day === relative(0)}
              style={i === 0 ? { gridColumn: offset + 1 } : undefined}
              onClick={() => choose(day)}
            >
              {i + 1}
            </button>
          );
        })}
      </div>
    </Sheet>
  );
}
