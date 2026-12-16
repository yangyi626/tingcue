import { test, expect } from "@playwright/test";

test("meeting removal shows actual impact and requires a new confirmation after a change", async ({
  page,
}, testInfo) => {
  await page.addInitScript(() => {
    const state = {
      phase: "idle",
      ui: "zh",
      lang: "zh",
      scene: "discussion",
      topic: "",
      pinned: "meeting1",
      lines: [],
      refs: [],
      cue: "",
      key: false,
      notice: "",
      revision: 0,
      working: 0,
      recording: "off",
      delay: null,
      sourceDeletion: true,
    };
    const doc = {
      id: "meeting1",
      title: "蓝鹭项目第一阶段交付复盘",
      kind: "meeting",
      excerpt: "示例材料",
      enabled: true,
    };
    let previews = 0;
    window.TingCueNative = {
      call(id, method, payload) {
        const args = JSON.parse(payload);
        let value: unknown = [];
        if (method === "state") value = state;
        if (method === "list") value = [doc];
        if (method === "delete.preview")
          value = {
            title: doc.title,
            turns: 12,
            meeting: true,
            pinned: true,
            versions: 1,
            diagnostics: 1,
            drafts: previews ? 2 : 1,
            retained: 3,
            pending: 1,
            paused: 2,
            tips: 3,
            learning: 1,
            audioBytes: 3355443,
            token: String(++previews),
          };
        if (method === "delete") {
          if (
            !args.confirmed ||
            args.id !== doc.id ||
            args.token !== String(previews)
          )
            throw Error("missing approval");
          if (previews === 1) {
            window.tingcueReply!({ id, error: "STALE", value: null });
            return;
          }
          document.body.dataset.remove = doc.id;
          value = { audioPending: false };
        }
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  await page.getByRole("button", { name: "知识库", exact: true }).click();
  await page.getByRole("button", { name: /更多操作/ }).click();
  await page.getByRole("button", { name: "删除", exact: true }).click();
  const preview = page.locator("dialog.sourceDelete");
  await expect(preview.getByText("会话诊断")).toBeVisible();
  await expect(preview.getByText("3.2 MB")).toBeVisible();
  await expect(preview.getByText(/3 条已确认待办会保留/)).toBeVisible();
  await expect(preview.getByText(/2 条已确认的记忆/)).toBeVisible();
  await expect(preview.getByText("将取消会中引用。")).toBeVisible();
  await expect(page.getByRole("dialog")).toHaveCount(1);
  await expect(preview.getByText("确认删除")).toBeInViewport();
  if (process.env.ME_QA)
    await page.screenshot({
      animations: "disabled",
      path: process.env.ME_QA + "/delete-" + testInfo.project.name + ".png",
    });
  await preview.getByText("确认删除").click();
  await expect(preview.getByRole("alert")).toContainText("重新核对");
  await expect(page.locator("body")).not.toHaveAttribute("data-remove", /.+/);
  await preview.getByRole("button", { name: "重新核对" }).click();
  await expect(
    preview.locator("dl > div").filter({ hasText: "待办草稿" }),
  ).toHaveText(/2/);
  await preview.getByText("确认删除").click();
  await expect(page.locator("body")).toHaveAttribute("data-remove", "meeting1");
  await expect(page.getByRole("dialog")).toHaveCount(0);
});
