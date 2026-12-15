interface Group {
  submitted: number;
  measured: number;
  unfinished: number;
  within2s: number;
  medianMs?: number;
  p95Ms?: number;
}

export interface Baseline {
  total: Group;
  live: Group & {
    stageSamples?: number;
    overWithoutDecision?: number;
    inputMedianMs?: number;
    decisionMedianMs?: number;
    synthesisMedianMs?: number;
    playerMedianMs?: number;
  };
  reused: Group;
  unknown: number;
  replyWithoutSubmission: number;
}

export function PlayerBaseline({
  data,
  omitted,
  l,
}: {
  data: Baseline;
  omitted: number;
  l: (zh: string, en: string) => string;
}) {
  const { total, live, reused, replyWithoutSubmission } = data;
  if (!total.submitted && !replyWithoutSubmission) return null;
  const stages = [
    [l("断句与转写", "Endpoint and ASR"), live.inputMedianMs],
    [l("判断至提交合成", "Decision to TTS request"), live.decisionMedianMs],
    [l("合成至语音就绪", "TTS to audio ready"), live.synthesisMedianMs],
    [l("播放缓冲", "Player buffering"), live.playerMedianMs],
  ] as const;
  const largest = Math.max(1, ...stages.map(([, value]) => value ?? 0));
  function stats(title: string, group: Group) {
    if (!group.submitted) return null;
    return (
      <div className="playerGroup">
        <div>
          <strong>{title}</strong>{" "}
          <b>
            {group.within2s}/{group.submitted}
          </b>
        </div>
        {group.measured > 0 && (
          <div>
            {l("完整计时", "Timed")} {group.measured} · P50 {group.medianMs} ms
            · P95 {group.p95Ms} ms
          </div>
        )}
        {group.unfinished > 0 && (
          <div>
            {l("未播完", "Unfinished")} {group.unfinished}
          </div>
        )}
        {group.measured + group.unfinished < group.submitted && (
          <div>
            {l("计时不全", "Incomplete timing")}{" "}
            {group.submitted - group.measured - group.unfinished}
          </div>
        )}
      </div>
    );
  }
  return (
    <section
      className="playerBaseline"
      aria-label={l("播放器延迟", "Player latency")}
    >
      <strong>{l("播放器延迟", "Player latency")}</strong>
      {omitted > 0 && (
        <div>
          {l("已略过较早语段", "Earlier segments omitted")} · {omitted}
        </div>
      )}
      {!!total.submitted && (
        <>
          <div>
            {l(
              "两秒内起播且播完 / 已提交播报",
              "Started within 2s and finished / submitted",
            )}
          </div>
          {stats(l("合计", "Overall"), total)}
          {stats(l("现场合成", "Live synthesis"), live)}
          {stats(l("复用语音", "Reused audio"), reused)}
          {data.unknown > 0 && (
            <div>
              {l("来源未确定", "Unclassified")} · {data.unknown}
            </div>
          )}
        </>
      )}
      {replyWithoutSubmission > 0 && (
        <div>
          {l(
            "判定应答后未提交播报",
            "Reply decisions without playback submission",
          )}{" "}
          · {replyWithoutSubmission}
        </div>
      )}
      {!!live.stageSamples && (
        <details>
          <summary>
            {l("现场合成分段中位数", "Live synthesis stage medians")} ·{" "}
            {live.stageSamples}
          </summary>
          {stages.map(
            ([label, value]) =>
              value != null && (
                <div key={label} className="playerStage">
                  <span>{label}</span>
                  <b>{value} ms</b>
                  <div aria-hidden="true">
                    <div style={{ width: (value / largest) * 100 + "%" }} />
                  </div>
                </div>
              ),
          )}
          <p>
            {l(
              "断句与转写同时进行，取较晚结束的时间。各段中位数不能相加。",
              "Endpoint and ASR overlap. The later finish is used. Stage medians do not add up.",
            )}
          </p>
          {live.overWithoutDecision != null && (
            <p>
              {l(
                "按当时的服务速度，假设断句与转写完成后立即请求合成，预计仍超过两秒的有",
                "At observed speeds, starting synthesis immediately after endpoint and ASR would still exceed 2s for",
              )}{" "}
              <strong>
                {live.overWithoutDecision}/{live.stageSamples}
              </strong>
            </p>
          )}
        </details>
      )}
      <small>
        {l(
          "只统计保留的语段。延迟从检测到的句尾算到播放器起播，无法判断耳机出声、漏答或回答质量。",
          "Retained segments only. Measured from detected speech end to player start. This cannot assess earbud onset, missed questions or answer quality.",
        )}
      </small>
    </section>
  );
}
