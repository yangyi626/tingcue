import { expect, test } from "@playwright/test";

test("diagnostics show skipped and played turns and export only on request", async ({
  page,
}) => {
  await page.addInitScript(() => {
    let present = true;
    const report = {
      version: "0.1.14",
      session: "ENDED",
      connectionWarmup: "READY",
      warmupMs: 686,
      quoteStatus: "READY",
      quoteMs: 1111,
      quoteRequested: 2,
      quoteReady: 2,
      quoteStarted: 2,
      quoteFirstMs: 734,
      listening: {
        firstFrameMs: 24,
        firstSignalMs: 1024,
        firstLevelMs: 1104,
        startupClock: "MOVING",
        beforeRestartSamples: 1280,
        speechMs: 3200,
        lastSpeechMs: 4700,
        faintPolicy: "SILENCED",
        longestFaintMs: 3800,
        longestFaintStartMs: 4650,
        longestZeroMs: 3650,
        longestZeroStartMs: 4800,
        endingZeroMs: 3650,
        longestReadWaitMs: 903,
        readWaitOffsetMs: 2400,
      },
      stallRestarts: 1,
      recoveries: [
        { offsetMs: 2400, reason: "NO_FRAMES", signalWaitMs: 315 },
        {
          offsetMs: 7800,
          reason: "DIGITAL_SILENCE",
          zeroStartMs: 4800,
          signalWaitMs: null,
        },
      ],
      recording: "INTERRUPTED",
      recordingMs: 8500,
      cloudCorrection: false,
      deadObjectRestarts: 1,
      silenceRestarts: 0,
      earlierTurnsOmitted: 0,
      playerBaseline: {
        total: {
          submitted: 2,
          measured: 2,
          unfinished: 0,
          within2s: 1,
          medianMs: 2025,
          p95Ms: 2200,
        },
        live: {
          submitted: 1,
          measured: 1,
          unfinished: 0,
          within2s: 1,
          medianMs: 1850,
          p95Ms: 1850,
          stageSamples: 1,
          overWithoutDecision: 0,
          inputMedianMs: 940,
          decisionMedianMs: 470,
          synthesisMedianMs: 390,
          playerMedianMs: 50,
        },
        reused: {
          submitted: 1,
          measured: 1,
          unfinished: 0,
          within2s: 0,
          medianMs: 2200,
          p95Ms: 2200,
        },
        unknown: 0,
        replyWithoutSubmission: 1,
      },
      turns: [
        {
          turn: 1,
          offsetMs: 0,
          result: "WAIT",
          asr: "LOCAL",
          draftChars: 9,
          finalChars: 9,
          output: null,
          timings: {},
        },
        {
          turn: 2,
          offsetMs: 1500,
          reviewedNote: true,
          result: "PLAYED",
          asr: "FALLBACK",
          draftChars: 15,
          finalChars: 15,
          output: "BLUETOOTH",
          timings: {
            ttsStartMs: 1850,
            asrStartMs: 401,
            asrDoneMs: 940,
            screenQueuedMs: 940,
            screenWorkerMs: 979,
            ttsRequestMs: 1410,
            briefAsrMs: 401,
            renderingOfferMs: 1000,
            quoteWaitMs: 1400,
            quoteResumeMs: 1410,
            preparedOfferMs: 1000,
            ttsFirstPacketMs: 1770,
            audioReadyMs: 1800,
            ttsFirstWriteMs: 1810,
            approvedMs: 1150,
            sentenceReadyMs: 1400,
          },
          requests: { asr: 1, screen: 1, cue: 1, tts: 1 },
          transport: {
            asr: {
              connectAttempted: false,
              acquireMs: 2,
              writeMs: 7,
              waitMs: 520,
              sentAudioMs: 4320,
              reportedAudioMs: 4320,
            },
            tts: {
              connectAttempted: true,
              acquireMs: 56,
              writeMs: 1,
              waitMs: 299,
            },
          },
        },
        {
          turn: 4,
          offsetMs: 6500,
          result: "PLAYED",
          asr: "CLOUD",
          draftChars: 0,
          finalChars: 15,
          output: "SPEAKER",
          requests: { asr: 1, screen: 1, isolate: 1 },
          profileCount: 2,
          overlapDetected: true,
          overlapSessionOnly: true,
          overlapPermille: 615,
          overlapWorkMs: 38,
          denoiseUsed: true,
          denoiseWorkMs: 82,
          denoiseFinishMs: 2,
          discardedAsr: 1,
          sparseTailSamples: 4,
          discardReason: "SIGNAL_CHANGE",
          timings: {
            correctedDayMs: 840,
            calendarSourceMs: 810,
            calendarRepairMs: 820,
            voteBlockedMs: 441,
            optionBlockedMs: 610,
            limitCheckedMs: 700,
            isolateStartMs: 100,
            isolateDoneMs: 230,
            mixedFilteredMs: 230,
            bundledVoiceMs: 1200,
            ttsStartMs: 1230,
          },
        },
        {
          turn: 3,
          offsetMs: 5000,
          result: "ASR_FAILED",
          asr: "CLOUD",
          draftChars: 0,
          finalChars: 0,
          output: null,
          requests: { asr: 1 },
          failures: { asr: "NETWORK", earlyAsr: "AUDIO_LENGTH" },
          timings: { asrStartMs: 400, asrReconnectMs: 450, asrFailedMs: 555 },
        },
        {
          turn: 8,
          offsetMs: 12000,
          result: "PLAYED",
          asr: "CLOUD",
          draftChars: 0,
          finalChars: 12,
          output: "SPEAKER",
          requests: { asr: 1, screen: 1 },
          timings: { sessionVoiceMs: 1300, ttsStartMs: 1350 },
        },
        {
          turn: 5,
          offsetMs: 7400,
          result: "NOTE",
          asr: "CLOUD",
          draftChars: 0,
          finalChars: 16,
          output: null,
          requests: { asr: 1, screen: 1 },
          timings: { settledMs: 1030 },
        },
        {
          turn: 7,
          offsetMs: 9900,
          result: "EXPIRED",
          asr: "CLOUD",
          draftChars: 0,
          finalChars: 15,
          output: null,
          requests: { asr: 1, screen: 1, tts: 1 },
          timings: {
            audioReadyMs: 2060,
            ttsFirstWriteMs: 2080,
            ttsStartExpiredMs: 6000,
          },
        },
        {
          turn: 6,
          offsetMs: 8400,
          result: "PARTIAL",
          asr: "CLOUD",
          draftChars: 0,
          finalChars: 12,
          output: null,
          timings: {
            abruptTailMs: 410,
            digitalBreaksMs: 410,
            tailWithheldMs: 6100,
            settledMs: 1100,
          },
        },
      ],
    };
    window.TingCueNative = {
      call(id, method) {
        if (method === "clearDiagnostics") present = false;
        if (method === "exportDiagnostics") document.body.dataset.saved = "yes";
        const value =
          method === "state"
            ? {
                phase: "idle",
                version: "0.2.0",
                ui: "zh",
                lang: "zh",
                topic: "",
                scene: "discussion",
                pinned: "",
                lines: [],
                refs: [],
                revision: 0,
                working: 0,
                notice: "",
                key: true,
                recording: "off",
                recordingSamples: 0,
                cue: "",
                delay: null,
              }
            : method === "list" || method === "prefs"
              ? []
              : method === "diagnostics" && present
                ? document.body.dataset.faint
                  ? {
                      ...report,
                      input: "FAINT_ONLY",
                      listening: {
                        ...report.listening,
                        firstLevelMs: null,
                        ignoredFaintTurns: 2,
                        speechMs: 0,
                      },
                      turns: [],
                    }
                  : report
                : null;
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  await page.locator("nav").getByText("我的", { exact: true }).click();
  await expect(page.getByText("0.2.0")).toBeVisible();
  await expect(page.getByText(/Hermes Probe|· Lite/)).toHaveCount(0);
  await expect(page.getByRole("button", { name: /会话诊断/ })).toHaveCount(0);
  await page.getByRole("button", { name: /关于 TingCue/ }).click();
  await page.getByRole("button", { name: /会话诊断/ }).click();
  await page.getByText("查看上一场").click();
  const player = page.getByRole("region", { name: "播放器延迟" });
  await expect(player.getByText(/判定应答后未提交播报/)).toBeVisible();
  await expect(player.getByText(/P50 2025 ms · P95 2200 ms/)).toBeVisible();
  await player.getByText(/现场合成分段中位数/).click();
  await expect(player.getByText("390 ms")).toBeVisible();
  await expect(player.getByText(/预计仍超过两秒的有/)).toContainText("0/1");
  await expect(page.getByText(/较强声音突然变为全零/)).toBeVisible();
  await expect(page.getByText(/发言中多次短暂断音/)).toBeVisible();
  await expect(page.getByText(/疑似残句，未写入会议笔记/)).toBeVisible();
  await expect(page.getByText(/#6 疑似缺字/)).toBeVisible();
  await expect(page.getByText("#1 模型判断应等待")).toBeVisible();
  await expect(page.getByText("播放器起播 1.85 s · 蓝牙")).toBeVisible();
  await expect(page.getByText("录音保存中断 · 8.5 s")).toBeVisible();
  await expect(page.getByText(/麦克风无数据，已重新打开/)).toBeVisible();
  await expect(page.getByText(/首次超过极低音量 1104 ms/)).toBeVisible();
  await expect(page.getByText(/重开检查时读回的排队采样数 1280/)).toBeVisible();
  await expect(page.getByText(/开场静音时的采样时钟 · 正常推进/)).toBeVisible();
  await expect(page.getByText(/最后人声 0:04/)).toBeVisible();
  await expect(
    page.getByText(/麦克风首帧 24 ms · 首个非零帧 1024 ms/),
  ).toBeVisible();
  await expect(
    page.getByText(
      /置顶原句预合成 · 完成 · 2\/2 · 已发起 2 · 首条就绪 734 ms · 1111 ms/,
    ),
  ).toBeVisible();
  await expect(
    page.getByText(/最长接近静音（含全零） 3.8 s 从 0:04/),
  ).toBeVisible();
  await expect(page.getByText(/系统限制了本应用录音/)).toBeVisible();
  await expect(page.getByText(/最长连续全零 3.6 s 从 0:04/)).toBeVisible();
  await expect(page.getByText(/直到结束，连续全零/)).toBeVisible();
  await expect(page.getByText(/最长采样读取间隔 903 ms/)).toBeVisible();
  await expect(page.getByText(/全零始于 0:04/)).toBeVisible();
  await expect(page.getByText(/重开后确认持续信号用时 315 ms/)).toBeVisible();
  await expect(page.getByText(/重开后未确认有持续信号/)).toBeVisible();
  await expect(
    page.getByText("模型判断本轮无需接话，保留为会议内容"),
  ).toBeVisible();
  await expect(page.getByText("已复核是否需要回复")).toBeVisible();
  await page
    .getByRole("listitem")
    .filter({ hasText: "#4 播报完成" })
    .getByText("分段耗时 · 请求次数 3")
    .click();
  await expect(
    page.getByText("检测到同时说话 · 重叠帧占比 61.5% · 本机并行处理 38 ms"),
  ).toBeVisible();
  await expect(page.getByText("重叠较多，本轮文字不写入笔记")).toBeVisible();
  await expect(
    page.getByText("按本轮明确改期作答，未使用旧日期"),
  ).toBeVisible();
  await expect(page.getByText("已排除旁聊")).toBeVisible();
  await expect(page.getByText("已拦截违反禁投票要求的建议")).toBeVisible();
  await expect(page.getByText("已拦截与工期或预算不符的选择")).toBeVisible();
  await expect(
    page.getByText("已按本轮两个方案的用量和上限核算"),
  ).toBeVisible();
  await expect(page.getByText(/本轮已提供的表达偏好 · 2/)).toBeVisible();
  await expect(
    page.getByText("已用本机 AI 降噪 · 累计 82 ms · 收尾 2 ms"),
  ).toBeVisible();
  await expect(
    page.getByText(/已复用内置完整答句，未请求现场合成/),
  ).toBeVisible();
  await expect(
    page.getByText(/停顿中信号变化，撤销提前转写 × 1/),
  ).toBeVisible();
  await page
    .getByRole("listitem")
    .filter({ hasText: "#8 播报完成" })
    .getByText("分段耗时 · 请求次数 2")
    .click();
  await expect(page.getByText(/复用本场已播完的相同答句/)).toBeVisible();
  await page.getByText("分段耗时 · 请求次数 4").click();
  await expect(page.getByText(/短句停顿时已提前请求转写/)).toBeVisible();
  await expect(page.getByText(/静音尾段的微弱脉冲采样数 4/)).toBeVisible();
  await expect(page.getByText(/判断时仍有已选原句正在合成/)).toBeVisible();
  await expect(page.getByText("已按明确改期记录排除旧日程")).toBeVisible();
  await expect(page.getByText("已根据改期原文更正答句日期")).toBeVisible();
  await expect(page.getByText("等待已选原句合成结束 · 10 ms")).toBeVisible();
  await expect(
    page.getByText(/本轮使用现场合成，未复用备稿语音/),
  ).toBeVisible();
  await expect(page.getByText("语音转写 539 ms")).toBeVisible();
  await expect(page.getByText("筛选排队 39 ms")).toBeVisible();
  await expect(page.getByText("语音首包 360 ms")).toBeVisible();
  await expect(page.getByText("写入播放器 10 ms")).toBeVisible();
  await expect(page.getByText("写入后等待起播 40 ms")).toBeVisible();
  await page
    .getByRole("listitem")
    .filter({ hasText: "#7 回答已过时" })
    .getByText("分段耗时 · 请求次数 3")
    .click();
  await expect(page.getByText(/起播前已超时/)).toBeVisible();
  await expect(page.getByText("写入后等待起播 3920 ms")).toBeVisible();
  await page.getByText("网络耗时").click();
  await expect(page.getByText("预连接完成 · 686 ms")).toBeVisible();
  await expect(
    page.getByText("发送音频 4320 ms · 服务端报告 4320 ms"),
  ).toBeVisible();
  await expect(page.getByText("复用连接 2 ms")).toBeVisible();
  await expect(page.getByText("建立连接 56 ms")).toBeVisible();
  await expect(page.getByText("等待响应头 299 ms")).toBeVisible();
  await expect(page.getByText(/首句等待批准/)).toHaveCount(0);
  await page.getByText("分段耗时 · 请求次数 1").click();
  await expect(page.getByText("转写 · 网络异常")).toBeVisible();
  await expect(
    page.getByText("提前转写 · 转写服务返回的音频时长异常"),
  ).toBeVisible();
  await expect(page.getByText("语音转写 155 ms")).toBeVisible();
  await expect(page.getByText("发送语音前连接中断，已重试一次")).toBeVisible();
  await page.getByText("预览导出内容").click();
  await expect(page.locator(".diagnosticCard pre")).toContainText(
    '"ttsStartMs": 1850',
  );
  await expect(page.locator("body")).not.toHaveAttribute("data-saved", "yes");
  await page.getByText("保存诊断文件").click();
  await expect(page.locator("body")).toHaveAttribute("data-saved", "yes");
  await expect(page.getByText(/整场只收到极弱信号/)).toHaveCount(0);
  await page.evaluate(() => {
    document.body.dataset.faint = "yes";
  });
  await page.getByText("查看上一场").click();
  await expect(page.getByText(/整场只收到极弱信号/)).toBeVisible();
  await expect(page.getByText(/未上传的极弱输入片段 · 2/)).toBeVisible();
  await page.getByText("清空诊断").click();
  await page.getByRole("button", { name: "确认清空" }).click();
  await page.getByText("查看上一场").click();
  await expect(page.getByText("暂无诊断记录")).toBeVisible();
  await expect(page.locator(".diagnosticCard pre")).toHaveCount(0);
});

test("local history binds export to the previewed batch and expires an open view", async ({
  page,
}, testInfo) => {
  await page.clock.install({ time: new Date("2026-12-15T07:20:00Z") });
  await page.addInitScript(() => {
    const reports = [
      { batch: "current-qa", ended: Date.now() - 5000 },
      { batch: "older-qa", ended: Date.now() - 7 * 86400000 + 60000 },
    ];
    window.TingCueNative = {
      call(id, method, payload) {
        const { batch } = JSON.parse(payload);
        if (method === "exportDiagnostics") document.body.dataset.batch = batch;
        if (method === "clearDiagnostics") {
          reports.length = 0;
          document.body.dataset.cleared = "yes";
        }
        const value =
          method === "state"
            ? {
                phase: "idle",
                version: "0.2.23",
                ui: "zh",
                lang: "zh",
                topic: "",
                scene: "discussion",
                pinned: "",
                lines: [],
                refs: [],
                revision: 0,
                working: 0,
                notice: "",
                key: false,
                recording: "off",
                recordingSamples: 0,
                cue: "",
                delay: null,
                diagnosticHistory: true,
              }
            : method === "diagnostics.list"
              ? reports
              : method === "diagnostics" &&
                  reports.some((r) => r.batch === batch)
                ? {
                    version: "0.2.23",
                    session: "ENDED",
                    batch,
                    turns: [],
                    recording: "OFF",
                    recordingMs: 0,
                    deadObjectRestarts: 0,
                    silenceRestarts: 0,
                    earlierTurnsOmitted: 0,
                  }
                : method === "list" || method === "prefs"
                  ? []
                  : null;
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  await page.locator("nav").getByText("我的", { exact: true }).click();
  await expect(page.getByRole("button", { name: /会话诊断/ })).toHaveCount(0);
  await page.getByRole("button", { name: /关于 TingCue/ }).click();
  await page.getByRole("button", { name: /会话诊断/ }).click();
  await page.getByText("查看上一场").click();
  const save = page.getByRole("button", { name: "保存诊断文件" });
  const preview = page.getByText("预览导出内容");
  await expect(save).toBeDisabled();
  await preview.click();
  await expect(save).toBeEnabled();
  await expect(page.locator(".diagnosticCard pre")).toContainText("current-qa");
  await page.getByRole("button", { name: "按结束时间选择会话" }).click();
  await page.getByRole("radio").nth(1).click();
  await expect(save).toBeDisabled();
  await preview.click();
  const json = page.locator(".diagnosticCard pre");
  await expect(json).toContainText("older-qa");
  await expect(json).not.toContainText("ended");
  await save.click();
  await expect(page.locator("body")).toHaveAttribute("data-batch", "older-qa");
  if (process.env.ME_QA)
    await page.screenshot({
      path: process.env.ME_QA + "/history-" + testInfo.project.name + ".png",
    });
  await page.clock.fastForward(61000);
  await expect(json).toHaveCount(0);
  await expect(save).toHaveCount(0);
  await page.getByText("清空诊断", { exact: true }).click();
  await expect(page.getByText("清空近 7 天的全部诊断？")).toBeVisible();
  await page.getByText("确认清空").click();
  await expect(page.getByText("暂无诊断记录")).toBeVisible();
  await expect(page.locator("body")).toHaveAttribute("data-cleared", "yes");
});
