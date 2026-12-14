import { expect, test } from "@playwright/test";
test("DeepSeek speech is the only route and explains audio transfer", async ({
  page,
}) => {
  await page.addInitScript(() => {
    const state = {
      phase: "idle",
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
      delay: null,
      recording: "off",
      cue: "",
      recordingSamples: 0,
    };
    window.TingCueNative = {
      call(id, method, payload) {
        if (method === "settings") Object.assign(state, JSON.parse(payload));
        window.tingcueReply!({
          id,
          value:
            method === "state" || method === "settings"
              ? { ...state }
              : method === "list" || method === "prefs"
                ? []
                : 0,
        });
      },
    };
  });
  await page.goto("/");
  await expect(page.getByText(/即使不保存录音/)).toBeVisible();
  await page.getByText("设置", { exact: true }).click();
  await expect(page.getByText(/每段人声会在筛选前上传/)).toBeVisible();
  await expect(page.getByLabel("现场发言语言")).toHaveValue("自动识别");
  await expect(page.getByText(/仅本机转写|本机实时字幕|本机兜底/)).toHaveCount(
    0,
  );
  await expect(page.getByRole("combobox", { name: /转写与播报/ })).toHaveCount(
    0,
  );
});
