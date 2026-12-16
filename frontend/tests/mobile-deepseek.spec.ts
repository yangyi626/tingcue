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
  await page.getByRole("button", { name: "AI 回复语言" }).click();
  await expect(page.getByText(/现场语言仍会自动识别/)).toBeVisible();
  await page.keyboard.press("Escape");
  await page.locator("nav").getByText("我的", { exact: true }).click();
  await page.getByRole("button", { name: /模型配置/ }).click();
  await expect(page.getByText(/每段人声会在筛选前上传/)).toBeVisible();
  await page.keyboard.press("Escape");
  await page.getByRole("button", { name: /关于/ }).click();
  await page.locator(".licenseInfo > summary").click();
  await expect(page.locator(".licenseInfo > pre")).toContainText(
    "SPDX-License-Identifier: AGPL-3.0-only",
  );
  await expect(page.locator(".licenseInfo > pre")).toContainText(
    "END OF TERMS AND CONDITIONS",
  );
  await expect(page.locator(".licenseInfo code")).toHaveText(/^https?:\/\//);
  await page.locator(".licenseInfo details > summary").click();
  await expect(page.locator(".licenseInfo details pre")).toContainText(
    "Nous Research",
  );
  await expect(page.getByText("会话设置", { exact: true })).toHaveCount(0);
  await expect(page.getByText(/仅本机转写|本机实时字幕|本机兜底/)).toHaveCount(
    0,
  );
  await expect(page.getByRole("combobox", { name: /转写与播报/ })).toHaveCount(
    0,
  );
});

test("web users can read the AGPL and locate source", async ({ page }) => {
  await page.goto("/#session");
  await page.locator(".licenseInfo > summary").click();
  await expect(page.locator(".licenseInfo > pre")).toContainText(
    "GNU AFFERO GENERAL PUBLIC LICENSE",
  );
  await expect(page.locator(".licenseInfo a")).toHaveAttribute(
    "href",
    /^https?:\/\//,
  );
});
