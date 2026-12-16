import { memo } from "react";

const shapes = {
  gear: "M10 2h4l.6 2.4 2 .9 2.2-1.2 2.9 3-1.2 2.2.7 1.8 1.3.4v2.2l-2.1.7-.8 1.9 1.1 2.1-2.8 2.8-2.3-1.1-1.7.7-.4 1.2h-3l-.7-2.1-1.8-.8-2.2 1.1-2.8-2.8 1.1-2.2-.8-1.9-1.8-.5V10l2.2-.7.8-1.9L3.4 5.6l2.8-2.4 2 1.1L10 3.6ZM15.5 12a3.5 3.5 0 1 1-7 0 3.5 3.5 0 1 1 7 0Z",
  contents: "M4 6h.5M4 12h.5M4 18h.5M9 6h11M9 12h11M9 18h11",

  picture:
    "M5 3h14a2 2 0 0 1 2 2v14a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V5a2 2 0 0 1 2-2ZM3 17l5-5 4 4 4-6 5 7M9 8a1.5 1.5 0 1 1-3 0 1.5 1.5 0 1 1 3 0Z",
  person:
    "M16 7a4 4 0 1 1-8 0 4 4 0 1 1 8 0ZM4 21v-1a7 6 0 0 1 7-6h2a7 6 0 0 1 7 6v1Z",
  shield: "M12 2 4 5v6c0 5 3 8 8 11 5-3 8-6 8-11V5ZM8.5 12l2.5 2.5L16 9",
  storage:
    "M3 7c0-5 18-5 18 0s-18 5-18 0v10c0 5 18 5 18 0V7M3 12c0 5 18 5 18 0",
  info: "M22 12a10 10 0 1 1-20 0 10 10 0 1 1 20 0ZM12 11v6m0-10v.3",

  tasks:
    "M20 12v7a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V6a2 2 0 0 1 2-2h10M7.5 11.5l4 4 10-11",
  calendar:
    "M6 5h12q3 0 3 3v10q0 3-3 3H6q-3 0-3-3V8q0-3 3-3ZM7 3v4m10-4v4M3 10h18M8 15h2m4 0h2",
  play: "M7 4.5v15l12-7.5z",
  pause: "M8 5v14M16 5v14",
  more: "M5 12a.8.8 0 1 0 0 .01M12 12a.8.8 0 1 0 0 .01M19 12a.8.8 0 1 0 0 .01",
  clock: "M21.5 12a9.5 9.5 0 1 1-19 0 9.5 9.5 0 1 1 19 0ZM12 6v6l4 2",
  left: "m15 6-6 6 6 6",
  close: "M6 6l12 12M18 6 6 18",
  check: "m5 12 4.5 4.5L19 7",
  chart: "M3 4h18v13H3zM7 13l3-3 3 2 4-5M12 17v4m-3 0h6",
  session: "M3 10v4m4.5-8v12M12 3v18m4.5-14v10M21 9v6",
  prep: "M12 4H6a2 2 0 0 0-2 2v13a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-7M8 16l1-4 9-9a2.1 2.1 0 0 1 3 3l-9 9-4 1Zm8-11 3 3",
  library: "M3 4h4v16H3zM10 4h3v16h-3zM16 6l3-1 3 14-3 1zM3 15h4",
  settings:
    "M4 7h2m6 0h8M4 17h8m6 0h2M12 7a3 3 0 1 1-6 0 3 3 0 1 1 6 0ZM18 17a3 3 0 1 1-6 0 3 3 0 1 1 6 0Z",
  mic: "M9 5a3 3 0 0 1 6 0v7a3 3 0 1 1-6 0zM5 11v1a7 7 0 0 0 14 0v-1m-7 8v3",
  phones:
    "M3 16v-4a9 9 0 0 1 18 0v4M3 16a3 3 0 0 1 3-3h1v7H6a3 3 0 0 1-3-3ZM21 16a3 3 0 0 0-3-3h-1v7h1a3 3 0 0 0 3-3Z",
  stop: "M7 5h10q2 0 2 2v10q0 2-2 2H7q-2 0-2-2V7q0-2 2-2Z",
  down: "m6 9 6 6 6-6",
  right: "m9 6 6 6-6 6",
  globe:
    "M21.5 12a9.5 9.5 0 1 1-19 0 9.5 9.5 0 0 1 19 0ZM2.5 12h19M12 2.5c5.2 4.5 5.2 14.5 0 19-5.2-4.5-5.2-14.5 0-19Z",
  group:
    "M14 8a4 4 0 1 1-8 0 4 4 0 0 1 8 0ZM2.5 20a7.5 6 0 0 1 15 0M17 5a3.5 3.5 0 0 1 0 6.5m1 3a6 6 0 0 1 4 5.5",
  audio:
    "M21.5 12a9.5 9.5 0 1 1-19 0 9.5 9.5 0 0 1 19 0ZM15.5 12a3.5 3.5 0 1 1-7 0 3.5 3.5 0 0 1 7 0Z",
  filter: "M3 9v6m4-9v12m5-9v6m5-9v12m4-9v6M3 21 21 3",
  reply:
    "M10 4c1.5 6 2.5 7 8 8.5-5.5 1.5-6.5 2.5-8 8.5-1.5-6-2.5-7-8-8.5C7.5 11 8.5 10 10 4ZM19 2v6m-3-3h6",
  doc: "M6 2.5h8l5 5v12A2 2 0 0 1 17 21.5H6a2 2 0 0 1-2-2v-15a2 2 0 0 1 2-2ZM14 3v5h5M8 12h7M8 16h5",
  pin: "M14 3l7 7-3 1-4 4-1 5-9-9 5-1 4-4zM9 15l-6 6",
  search: "M18 10.5a7.5 7.5 0 1 1-15 0 7.5 7.5 0 0 1 15 0Zm-2 5.5 5 5",
  plus: "M5 12h14M12 5v14",
  upload: "M12 16V3m-5 5 5-5 5 5M4 14v5a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2v-5",
};
export function Icon({
  name,
  size = 20,
}: {
  name: keyof typeof shapes;
  size?: number;
}) {
  return (
    <svg
      width={size}
      height={size}
      viewBox="0 0 24 24"
      aria-hidden="true"
      fill={name === "stop" || name === "play" ? "currentColor" : "none"}
      stroke="currentColor"
      strokeWidth={name === "session" ? 2.5 : 1.8}
      strokeLinecap="round"
      strokeLinejoin="round"
    >
      <path d={shapes[name]} />
    </svg>
  );
}

// Decorative line art. Movement follows the speech state, not a volume measurement.
export const Ribbon = memo(function Ribbon() {
  return (
    <svg
      className="soundRibbon"
      viewBox="0 0 400 128"
      preserveAspectRatio="none"
      aria-hidden="true"
      fill="none"
    >
      {Array.from({ length: 32 }, (_, i) => {
        const t = i / 31;
        return (
          <path
            key={i}
            d={`M-5 ${64 + t * 21} C48 ${16 + t * 50} 92 ${142 - 86 * t} 151 ${58 - t * 18} S229 ${26 + t * 85} 274 ${66 + t * 12} S338 ${-22 + t * 160} 405 ${69 - t * 21}`}
            stroke={i < 17 ? "#5096ff" : "#5c67fd"}
            strokeOpacity={0.12 + Math.abs(t - 0.5) * 0.32}
            strokeWidth=".65"
          />
        );
      })}
    </svg>
  );
});
export const SoundOrb = memo(function SoundOrb() {
  return (
    <div className="soundArt" aria-hidden="true">
      <Ribbon />
      <svg className="soundOrb" viewBox="0 0 200 200" fill="none">
        <defs>
          <radialGradient id="pool" cx=".28" cy=".18" r=".87">
            <stop stopColor="#f3ffff" />
            <stop offset=".22" stopColor="#8ae9ff" />
            <stop offset=".53" stopColor="#469dff" />
            <stop offset=".85" stopColor="#4359ff" />
            <stop offset="1" stopColor="#a59aff" />
          </radialGradient>
          <linearGradient id="surf" x1="0" y1="0" x2=".9" y2=".35">
            <stop stopColor="#cffeff" />
            <stop offset=".48" stopColor="#d7f7ff" />
            <stop offset=".76" stopColor="#f3f6ff" />
            <stop offset="1" stopColor="#e5cdff" />
          </linearGradient>
          <clipPath id="sphere">
            <circle cx="100" cy="100" r="83" />
          </clipPath>
        </defs>
        <circle
          cx="100"
          cy="100"
          r="93"
          stroke="white"
          strokeWidth="1.2"
          opacity=".8"
        />
        <circle cx="100" cy="100" r="88" stroke="#679eff" opacity=".24" />
        <g clipPath="url(#sphere)">
          <circle cx="100" cy="100" r="83" fill="url(#pool)" />
          <path
            d="M15 62Q30 9 122 18Q178 25 192 116C114 31 80 203 15 62Z"
            fill="#124bff"
            opacity=".27"
          />
          <path
            d="M-10 48Q32 128 105 93T185 51L161 9H33Z"
            fill="#b9f6ff"
            opacity=".22"
          />
          {Array.from({ length: 50 }, (_, i) => {
            const t = i / 49;
            return (
              <g
                key={i}
                stroke="url(#surf)"
                strokeWidth=".65"
                opacity={0.15 + 0.53 * t}
              >
                <path
                  d={`M4 ${30 + t * 70} C58 ${205 - t * 38} 106 ${37 + 155 * t} 195 ${37 + t * 42}`}
                />
                <path
                  d={`M10 ${76 - t * 22} C50 ${5 + t * 19} 129 ${159 - 119 * t} 189 ${15 + t * 95}`}
                />
              </g>
            );
          })}
          <ellipse
            cx="100"
            cy="100"
            rx="80"
            ry="82"
            stroke="white"
            strokeOpacity=".56"
            strokeWidth="2"
          />
        </g>
        <g stroke="#fff" strokeLinecap="round" strokeWidth="6.5">
          {[14, 34, 55, 26, 41, 17].map((h, i) => (
            <path key={i} d={`M${67.5 + i * 13} ${100 - h / 2}v${h}`} />
          ))}
        </g>
      </svg>
    </div>
  );
});
