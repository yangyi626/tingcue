import { test, expect } from "@playwright/test";

test("project timeline, source transcript, note revisions and disabling are independent", async ({
  page,
}) => {
  await page.addInitScript(() => {
    const source = {
      id: "a",
      kind: "meeting",
      title: "蓝鹭会议",
      text: "周五交付",
      updated: 1700000000010,
      enabled: true,
      project: "蓝鹭",
      transcript: ["会上说周五交付。"],
      versions: [] as { excerpt: string; updated: number }[],
    };
    const other = {
      id: "b",
      kind: "meeting",
      title: "白鹭资料",
      project: "白鹭",
      updated: 1700000000000,
    };
    window.TingCueNative = {
      call(id, method, payload) {
        let value: unknown = null;
        if (method === "state")
          value = {
            phase: "idle",
            ui: "zh",
            lang: "zh",
            scene: "discussion",
            topic: "",
            pinned: "",
            lines: [],
            cue: "",
            delay: null,
            refs: [],
            recordingSamples: 0,
            recording: "off",
            key: true,
            notice: "",
            working: 0,
            revision: source.updated,
          };
        if (method === "list")
          value = [{ ...source, excerpt: source.text }, other];
        if (method === "read") value = { ...source };
        if (method === "search") {
          const filter = JSON.parse(payload).project;
          document.body.dataset.searchProject = filter;
          value = [source, other].map((doc) => ({
            ...doc,
            offset: 0,
            page: 1,
            text: source.text,
          }));
        }
        if (method === "pending") value = 0;
        if (method === "revise") {
          const edit = JSON.parse(payload);
          if (edit.id !== "a" || edit.updated !== source.updated)
            throw Error("stale");
          source.versions.push({
            updated: source.updated,
            excerpt: source.text,
          });
          Object.assign(source, edit);
          source.updated++;
          window.dispatchEvent(new Event("tingcue-update"));
          value = true;
        }
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  await page.getByRole("button", { name: "知识库", exact: true }).click();
  await page.getByRole("button", { name: "筛选", exact: true }).click();
  await page.getByRole("button", { name: "按项目查看" }).click();
  await page.getByRole("radio", { name: "蓝鹭", exact: true }).click();
  await page.getByRole("button", { name: "完成", exact: true }).click();
  await expect(page.getByText("白鹭资料")).toHaveCount(0);
  const search = page.getByLabel("搜索原文");
  await search.fill("周五");
  await expect(page.locator(".hitItem")).toHaveCount(1);
  await expect(page.locator("body")).toHaveAttribute(
    "data-search-project",
    "蓝鹭",
  );
  await expect(page.getByText("白鹭资料")).toHaveCount(0);
  await page.getByRole("button", { name: "筛选", exact: true }).click();
  await page.getByRole("button", { name: "按项目查看" }).click();
  await page.getByRole("radio", { name: "全部项目", exact: true }).click();
  await page.getByRole("button", { name: "完成", exact: true }).click();
  await expect(page.locator(".hitItem")).toHaveCount(2);
  await page.getByRole("button", { name: "筛选", exact: true }).click();
  await page.getByRole("button", { name: "按项目查看" }).click();
  await page.getByRole("radio", { name: "白鹭", exact: true }).click();
  await page.getByRole("button", { name: "完成", exact: true }).click();
  await expect(page.locator(".hitItem")).toHaveCount(1);
  await expect(page.getByText("蓝鹭会议")).toHaveCount(0);
  await expect(page.locator("body")).toHaveAttribute(
    "data-search-project",
    "白鹭",
  );
  await search.fill("");
  await page.getByRole("button", { name: "筛选", exact: true }).click();
  await page.getByRole("button", { name: "按项目查看" }).click();
  await page.getByRole("radio", { name: "蓝鹭", exact: true }).click();
  await page.getByRole("button", { name: "完成", exact: true }).click();
  await page.getByText("蓝鹭会议", { exact: true }).click();
  const dialog = page.getByRole("dialog");
  await dialog.getByText("更正与引用设置").click();
  await dialog.getByLabel("当前笔记").fill("改到下周一交付");
  await dialog.getByLabel("允许在备稿和会中引用").uncheck();
  await dialog.getByRole("button", { name: "保存更改" }).click();
  await expect(dialog.locator(".readerText")).toHaveText("改到下周一交付");
  await dialog.getByText("会议原始转写").click();
  await expect(dialog.getByText("会上说周五交付。")).toBeVisible();
  await dialog.getByText(/^历史版本/).click();
  await expect(dialog.getByText("周五交付", { exact: true })).toBeVisible();
  await dialog.getByText("返回").click();
  await expect(page.getByText(/已停用/)).toBeVisible();
  await page.getByRole("button", { name: /更多操作.*蓝鹭/ }).click();
  await expect(page.getByRole("button", { name: "会中引用" })).toBeDisabled();
});

test("Hermes drafts stay pending until explicitly edited and accepted", async ({
  page,
}) => {
  await page.addInitScript(() => {
    let used: { text: string; scene: string; lang: string }[] = [];
    let drafts = [
      {
        id: "a",
        title: "试点汇报",
        text: "我先说结论，再解释理由。",
        sample: "我喜欢汇报时先讲结论",
        scene: "briefing",
        lang: "en",
      },
    ];
    window.TingCueNative = {
      call(id, method, payload) {
        let value: unknown = null;
        if (method === "state")
          value = {
            phase: "idle",
            ui: "zh",
            lang: "zh",
            scene: "discussion",
            topic: "",
            pinned: "",
            lines: [],
            cue: "",
            delay: null,
            refs: [],
            recordingSamples: 0,
            recording: "off",
            key: true,
            notice: "",
            working: 0,
            revision: 1,
            hermes: true,
            styleOptIn: true,
          };
        if (method === "list") value = [];
        if (method === "pending") value = 0;
        if (method === "prefs") value = used;
        if (method === "candidates") value = drafts;
        if (method === "pref") {
          const edit = JSON.parse(payload);
          if (edit.candidate === "a") drafts = [];
          used = edit.text
            ? [{ text: edit.text, scene: edit.scene, lang: edit.lang }]
            : [];
          value = used;
        }
        window.tingcueReply!({ id, value });
      },
    };
  });
  await page.goto("/");
  await page.getByRole("button", { name: "我的" }).click();
  await page.getByRole("button", { name: /表达习惯/ }).click();
  await expect(page.getByText("待确认 · 尚未使用")).toBeVisible();
  await expect(page.getByText("忘记", { exact: true })).toHaveCount(0);
  await expect(page.getByText("说话人未经确认")).toBeVisible();
  await page.getByText("核对转写原句").click();
  await expect(page.getByText("我喜欢汇报时先讲结论")).toBeVisible();
  await expect(page.getByText("说话人未经确认")).toBeVisible();
  await page.getByRole("button", { name: "查看并编辑" }).click();
  await expect(page.getByRole("button", { name: "适用场景" })).toHaveText(
    "向领导汇报",
  );
  await expect(page.getByRole("button", { name: "适用的提示语言" })).toHaveText(
    "English",
  );
  await page.getByLabel("希望提示怎么说？").fill("先说结论");
  await page.getByRole("button", { name: "记住这个偏好" }).click();
  await expect(page.getByText("先说结论", { exact: true })).toBeVisible();
  await expect(page.getByText("待确认 · 尚未使用")).toHaveCount(0);
  await expect(
    page.getByText("向领导汇报 · English · 当前不适用"),
  ).toBeVisible();
  await page.getByRole("button", { name: "编辑", exact: true }).click();
  await expect(page.getByRole("button", { name: "适用场景" })).toHaveText(
    "向领导汇报",
  );
  await expect(page.getByRole("button", { name: "适用的提示语言" })).toHaveText(
    "English",
  );
  await page.getByRole("button", { name: "适用场景" }).click();
  await page
    .getByRole("radio", { name: "群面与小组讨论", exact: true })
    .click();
  await page.getByRole("button", { name: "适用的提示语言" }).click();
  await page.getByRole("radio", { name: "中文", exact: true }).click();
  await page.getByRole("button", { name: "记住这个偏好" }).click();
  await expect(
    page.getByText("群面与小组讨论 · 中文 · 当前适用"),
  ).toBeVisible();
  await page.getByRole("button", { name: "忘记", exact: true }).click();
  await page.getByRole("button", { name: "确认忘记" }).click();
  await expect(page.getByText("先说结论", { exact: true })).toHaveCount(0);
});
