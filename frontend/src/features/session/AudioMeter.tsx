import { useEffect, useState } from "react";
import { useLocale } from "../../shared/locale";
const quiet = Array<number>(48).fill(3);
export function AudioMeter({
  ctx,
  stream,
  started,
}: {
  ctx?: AudioContext;
  stream?: MediaStream;
  started?: number;
}) {
  const { t } = useLocale();
  const [levels, setLevels] = useState(quiet);
  const [seconds, setSeconds] = useState(0);
  useEffect(() => {
    if (!ctx || !stream || !started) {
      setLevels(quiet);
      setSeconds(0);
      return;
    }
    const input = ctx.createMediaStreamSource(stream);
    const analyser = ctx.createAnalyser();
    analyser.fftSize = 256;
    input.connect(analyser);
    const bins = new Uint8Array(analyser.frequencyBinCount);
    const timer = setInterval(() => {
      analyser.getByteFrequencyData(bins);
      setLevels(Array.from(bins.subarray(0, 48), (v) => 3 + v * 0.22));
      setSeconds(Math.floor((Date.now() - started) / 1000));
    }, 120);
    return () => {
      clearInterval(timer);
      input.disconnect();
      analyser.disconnect();
    };
  }, [ctx, stream, started]);
  const time = [Math.floor(seconds / 60), seconds % 60]
    .map((v) => String(v).padStart(2, "0"))
    .join(":");
  return (
    <>
      <div className="meterhead">
        <span>{t("mic")}</span>
        <time id="timer">{time}</time>
      </div>
      <div id="meter" aria-hidden="true">
        {levels.map((height, i) => (
          <i key={i} style={{ height }} />
        ))}
      </div>
    </>
  );
}
