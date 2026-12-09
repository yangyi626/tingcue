import { silentWav } from "./audio-fixture";
import { expect, test } from "@playwright/test";

for (const disconnect of [false, true]) {
  test(
    disconnect
      ? "socket loss recovers the complete turn over HTTP"
      : "live partials, pause revision and confirmed playback",
    async ({ page }) => {
      let packets = 0,
        ends = 0,
        resumes = 0,
        uploads = 0;
      const cues: string[] = [];
      const contexts: string[] = [];
      const source = {
        id: "fixture",
        title: "试点",
        text: "第一阶段。周五回收数据。",
      };
      await page.routeWebSocket("**/api/speech/stream", (socket) => {
        socket.send(JSON.stringify({ type: "ready" }));
        socket.onMessage((data) => {
          if (typeof data !== "string") {
            packets++;
            if (packets === 3)
              socket.send(
                JSON.stringify({ type: "partial", turn: 1, text: "预算" }),
              );
            if (disconnect && packets === 5)
              socket.close({ code: 1011, reason: "test disconnect" });
          } else if (data === "preview") {
            socket.send(
              JSON.stringify({
                type: "candidate",
                turn: 1,
                attempt: resumes + 1,
                text: resumes ? "完整问题" : "未说完",
              }),
            );
          } else if (data === "resume") resumes++;
          else if (data === "end") {
            ends++;
            socket.send(
              JSON.stringify({ type: "final", turn: 1, text: "完整问题" }),
            );
          }
        });
      });
      await page.route("**/api/**", async (route) => {
        const path = new URL(route.request().url()).pathname;
        if (path === "/api/cue") {
          const text = route.request().postDataJSON().transcript;
          cues.push(text);
          contexts.push(route.request().postDataJSON().context);
          return route.fulfill({
            json: { cue: text === "完整问题" ? "完整回答" : "过期回答" },
          });
        }
        if (path === "/api/transcribe") {
          uploads++;
          expect(route.request().postDataBuffer()!.length).toBeGreaterThan(
            60000,
          );
          return route.fulfill({ json: { text: "完整问题" } });
        }
        if (path === "/api/speak") {
          return route.fulfill({ contentType: "audio/wav", body: silentWav() });
        }
        const responses: Record<string, unknown> = {
          "/api/status": {
            ready: true,
            provider: "deepseek",
            streaming_asr: true,
          },
          "/api/knowledge/recall": { notes: [source] },
          "/api/preparation": {
            sources: [source],
            questions: [{ text: "完整问题", quote: "周五回收数据", source: 1 }],
          },
          "/api/extract": { note: "笔记" },
          "/api/knowledge/save": { id: "saved" },
        };
        return route.fulfill({ json: responses[path] });
      });
      await page.addInitScript(() => {
        const start = AudioBufferSourceNode.prototype.start;
        AudioBufferSourceNode.prototype.start = function (...args) {
          document.body.dataset.plays = String(
            Number(document.body.dataset.plays ?? "0") + 1,
          );
          return start.apply(this, args);
        };
        navigator.mediaDevices.getUserMedia = async () => {
          const ctx = new AudioContext();
          await ctx.resume();
          const dest = ctx.createMediaStreamDestination();
          window.addEventListener(
            "say-test",
            () => {
              for (const [at, length] of [
                [0, 1],
                [1.29, 1],
              ]) {
                const osc = ctx.createOscillator();
                osc.connect(dest);
                osc.start(ctx.currentTime + at);
                osc.stop(ctx.currentTime + at + length);
              }
            },
            { once: true },
          );
          return dest.stream;
        };
      });
      await page.goto("/#session");
      await page.locator("#start").click();
      await expect(page.locator("#state")).toHaveText("聆听中");
      await page.evaluate(() => window.dispatchEvent(new Event("say-test")));
      if (!disconnect) {
        await expect(page.locator("#partialTranscript")).toContainText("预算");
        expect(ends).toBe(0);
      }
      await expect(page.locator("#playbackDelay")).toBeVisible();
      await expect(page.locator("#cue")).toHaveText("完整回答");
      expect(uploads).toBe(disconnect ? 1 : 0);
      expect(contexts.at(-1)).toMatch(/^试点\n周五回收数据/);
      expect(packets).toBeGreaterThan(3);
      if (!disconnect) {
        expect(resumes).toBe(1);
        expect(ends).toBe(1);
        expect(cues).toEqual(["未说完", "完整问题"]);
      }
      await expect(page.locator("body")).toHaveAttribute("data-plays", "1");
      await expect(page.locator("#feed")).not.toContainText("过期回答");
      await expect(page.locator("#feed")).not.toContainText("未说完");
      await expect(page.locator("#partialTranscript")).toHaveCount(0);
    },
  );
}
