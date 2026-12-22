// SPDX-License-Identifier: AGPL-3.0-only
import { expect, test, type Page } from "@playwright/test";
import { readFileSync } from "node:fs";

const fixture = JSON.parse(
  readFileSync("../android/qa/memory-contract.json", "utf8"),
);
const calls = (page: Page) =>
  page.evaluate(() => Reflect.get(window, "memoryCalls"));
const button = (page: Page, name: string) =>
  page.getByRole("button", { name, exact: true });
async function launch(page: Page, en = false, mode = "normal") {
  await page.addInitScript(
    ({ en, mode, fixture }) => {
      const calls: unknown[] = [];
      let enabled = mode !== "normal";
      const projects = [
        { id: "none", name: "" },
        { id: "project-b", name: "Pilot" },
      ];
      let projectId = "none";
      let bound = ["withdraw", "move", "conflict"].includes(mode);
      let assigned = bound || mode === "ungranted" || mode === "ungrouped";
      let movedTo = "";
      if (assigned && mode !== "ungrouped") {
        projects.push({ id: "project-a", name: "Pilot" });
        projectId = "project-a";
      }
      let reviewed = false;
      const state = {
        ui: en ? "en" : "zh",
        lang: "zh",
        scene: "discussion",
        phase: "idle",
        key: false,
        notice: "",
        lines: [],
        refs: [],
        knowledgeHub: true,
        working: 0,
        recording: "off",
        recordingSamples: 0,
        revision: 1,
        topic: "",
        pinned: "",
        cue: "",
        memoryEpoch: 1,
        preview: mode === "preview",
      };
      const update = () => {
        state.memoryEpoch++;
        window.dispatchEvent(new Event("tingcue-update"));
      };
      Object.assign(window, {
        memoryCalls: calls,
        interrupt: () => {
          bound = false;
          update();
        },
      });
      window.TingCueNative = {
        call(id, method, payload) {
          const args = JSON.parse(payload);
          let value: unknown = [];
          if (method === "state")
            value = {
              ...state,
              memoryContract: {
                schemaVersion: mode === "future" ? 2 : 1,
                operations:
                  mode === "legacy"
                    ? []
                    : enabled
                      ? ["memory.manage", "memory.review"]
                      : ["memory.manage"],
              },
            };
          if (method === "pending") value = 0;
          if (method.startsWith("memory.")) {
            calls.push([method, args]);
            if (method === "memory.board") {
              value = enabled
                ? {
                    enabled,
                    projectId,
                    projects,
                    sources:
                      movedTo && movedTo !== projectId
                        ? []
                        : [
                            {
                              docId: "doc-01",
                              title: "Notes",
                              bound,
                              assigned,
                              version: 7,
                            },
                          ],
                    reviews:
                      bound || mode === "wrong"
                        ? [
                            {
                              card: {
                                ...fixture.card,
                                tentative: false,
                                ...(mode === "conflict" && !reviewed
                                  ? { status: "conflict" }
                                  : {}),
                                ...(reviewed ? fixture.applied : {}),
                              },
                              counterpart:
                                mode === "conflict" && !reviewed
                                  ? {
                                      ...fixture.card,
                                      factId: "prior",
                                      revision: 3,
                                      status: "active",
                                      value: "86.00",
                                      tentative: false,
                                    }
                                  : null,
                              standalone: mode !== "conflict",
                              requestId: "request-a",
                            },
                          ]
                        : [],
                  }
                : { enabled: false };
            } else if (method === "memory.evidence") value = true;
            else {
              if (method === "memory.enable") enabled = args.enabled;
              if (method === "memory.create")
                projects.push({ id: "project-a", name: args.name });
              if (method === "memory.select") projectId = args.projectId;
              if (method === "memory.extract") bound = assigned = true;
              if (method === "memory.move") {
                movedTo = args.targetProjectId;
                bound = false;
              }
              if (method === "memory.revoke") bound = false;
              if (method === "memory.review") {
                reviewed = true;
                value = fixture.applied;
              }
              update();
            }
          }
          window.tingcueReply!({ id, value });
        },
      };
    },
    { en, mode, fixture },
  );
  await page.goto("/");
  await button(page, en ? "Library" : "知识库").click();
}

for (const en of [false, true]) {
  const l = (zh: string, enText: string) => (en ? enText : zh);
  test(
    "explicit source consent, review and revoke " + l("zh", "en"),
    async ({ page }) => {
      await launch(page, en);
      const click = (name: string) => button(page, name).click();
      expect(await calls(page)).toEqual([]);
      await click(l("项目记忆", "Project memory"));
      await expect(
        page.getByText(/能打开本机应用的人|Anyone with access/),
      ).toBeVisible();
      await click(l("开启项目记忆", "Turn on project memory"));
      await expect(button(page, l("当前项目", "Current project"))).toHaveText(
        l("未分组", "Ungrouped"),
      );
      await expect(
        button(page, l("资料授权", "Source permissions")),
      ).toHaveCount(0);
      await expect(
        page.getByText(/请先新建或选择一个项目|Create or select a project/),
      ).toBeVisible();
      await page.getByText(l("管理项目", "Manage projects")).click();
      await expect(
        button(page, l("重命名当前项目", "Rename current project")),
      ).toHaveCount(0);
      await page.getByLabel(l("项目名称", "Project name")).fill(" Pilot ");
      await click(l("新建项目", "Create project"));
      await click(l("当前项目", "Current project"));
      await expect(page.getByRole("radio", { name: "Pilot" })).toHaveCount(2);
      await page
        .getByRole("radio", { name: "Pilot" })
        .filter({ hasText: "project-a" })
        .click();
      await expect(button(page, l("当前项目", "Current project"))).toHaveText(
        "Pilot · project-a",
      );
      const pick = async () => {
        await click(l("资料授权", "Source permissions"));
        await page.getByRole("radio", { name: "Notes" }).click();
      };
      await pick();
      await expect(
        button(page, l("移动到项目", "Move to project")),
      ).toHaveCount(0);
      await click(l("授权并提炼", "Allow extraction"));
      await expect(page.getByText(/Notes → Pilot/)).toBeVisible();
      expect(JSON.stringify(await calls(page))).not.toContain("memory.extract");
      await click(l("确认授权", "Allow"));
      await expect(page.locator(".knowledgeReview")).toHaveCount(1);
      await click(l("查看依据", "View evidence"));
      await click(l("确认", "Confirm"));
      await expect(page.locator(".knowledgeReview")).toContainText(
        l("已生效", "Active"),
      );
      await pick();
      await click(l("撤销来源授权", "Revoke source access"));
      await click(l("确认撤销", "Confirm revocation"));
      await expect(page.locator(".knowledgeReview")).toHaveCount(0);
      await click(l("关闭项目记忆", "Turn off project memory"));
      await expect(
        button(page, l("开启项目记忆", "Turn on project memory")),
      ).toBeVisible();
      const source = { projectId: "project-a", docId: "doc-01", version: 7 };
      expect(
        (await calls(page)).filter(
          ([method]: [string]) => method !== "memory.board",
        ),
      ).toEqual([
        ["memory.enable", { enabled: true }],
        ["memory.create", { name: "Pilot" }],
        ["memory.select", { projectId: "project-a" }],
        ["memory.extract", source],
        [
          "memory.evidence",
          { projectId: "project-a", factId: "fact-a", revision: 7, index: 0 },
        ],
        ["memory.review", fixture.review],
        ["memory.revoke", source],
        ["memory.enable", { enabled: false }],
      ]);
    },
  );
}
for (const mode of ["preview", "legacy", "future"]) {
  test("project memory unavailable in " + mode, async ({ page }) => {
    await launch(page, false, mode);
    await expect(button(page, "项目记忆")).toHaveCount(0);
    expect(await calls(page)).toEqual([]);
  });
}
test("hide foreign cards until an authorized reload", async ({ page }) => {
  await launch(page, false, "wrong");
  await button(page, "项目记忆").click();
  await expect(
    page.getByText("无法确认当前状态，请刷新后核对。"),
  ).toBeVisible();
  await expect(page.locator(".knowledgeReview")).toHaveCount(0);
});

test("withdrawal invalidates an open source dialog and all visible cards", async ({
  page,
}) => {
  await launch(page, false, "withdraw");
  await button(page, "项目记忆").click();
  await expect(page.locator(".knowledgeReview")).toHaveCount(1);
  await button(page, "资料授权").click();
  await page.getByRole("radio", { name: "Notes" }).click();
  await button(page, "撤销来源授权").click();
  await expect(button(page, "确认撤销")).toBeVisible();
  await page.evaluate(() => Reflect.get(window, "interrupt")());
  await expect(button(page, "确认撤销")).toHaveCount(0);
  await expect(page.locator(".knowledgeReview")).toHaveCount(0);
  expect(JSON.stringify(await calls(page))).not.toContain("memory.revoke");
});

for (const en of [false, true]) {
  const l = (zh: string, english: string) => (en ? english : zh);
  test(
    "move a versioned source only after explicit confirmation " + l("zh", "en"),
    async ({ page }) => {
      await launch(page, en, en ? "ungranted" : "move");
      const click = (name: string) => button(page, name).click();
      await click(l("项目记忆", "Project memory"));
      await click(l("资料授权", "Source permissions"));
      await page.getByRole("radio", { name: "Notes" }).click();
      await click(l("移动到项目", "Move to project"));
      await expect(page.getByRole("radio", { name: "Pilot" })).toHaveCount(1);
      await page
        .getByRole("radio", { name: "Pilot" })
        .filter({ hasText: "project-b" })
        .click();
      await click(l("移动资料", "Move source"));
      await expect(
        page.getByText(/Pilot · project-a → Pilot · project-b/),
      ).toContainText(l("重新授权提炼", "Allow extraction again"));
      await click(l("取消", "Cancel"));
      expect(JSON.stringify(await calls(page))).not.toContain("memory.move");
      await click(l("移动资料", "Move source"));
      await click(l("确认移动", "Confirm move"));
      await expect(
        button(page, l("资料授权", "Source permissions")),
      ).toHaveCount(0);
      await expect(page.locator(".knowledgeReview")).toHaveCount(0);
      await click(l("当前项目", "Current project"));
      await page
        .getByRole("radio", { name: "Pilot" })
        .filter({ hasText: "project-b" })
        .click();
      await click(l("资料授权", "Source permissions"));
      await page.getByRole("radio", { name: "Notes" }).click();
      await expect(
        button(page, l("授权并提炼", "Allow extraction")),
      ).toBeVisible();
      expect(
        (await calls(page)).filter(
          ([method]: [string]) => method !== "memory.board",
        ),
      ).toEqual([
        [
          "memory.move",
          {
            projectId: "project-a",
            docId: "doc-01",
            version: 7,
            targetProjectId: "project-b",
          },
        ],
        ["memory.select", { projectId: "project-b" }],
      ]);
    },
  );
  test(
    "resolve a conflict only after checking both original revisions " +
      l("zh", "en"),
    async ({ page }) => {
      await launch(page, en, "conflict");
      await button(page, l("项目记忆", "Project memory")).click();
      const card = page.locator(".knowledgeReview");
      const check = card.getByRole("checkbox");
      const open = card.getByRole("button", {
        name: l("查看依据", "View evidence"),
      });
      const confirm = button(page, l("确认此候选", "Confirm this candidate"));
      await expect(card).toContainText("86.00 CNY");
      await expect(check).toBeDisabled();
      await open.first().click();
      await expect(check).toBeDisabled();
      await open.last().click();
      await expect(check).toBeEnabled();
      await expect(confirm).toHaveCount(0);
      await check.check();
      await confirm.click();
      await expect(card).toContainText(l("已生效", "Active"));
      expect(
        (await calls(page)).filter(
          ([method]: [string]) => method !== "memory.board",
        ),
      ).toEqual([
        [
          "memory.evidence",
          { projectId: "project-a", factId: "fact-a", revision: 7, index: 0 },
        ],
        [
          "memory.evidence",
          { projectId: "project-a", factId: "prior", revision: 3, index: 0 },
        ],
        ["memory.review", fixture.review],
      ]);
    },
  );
}
test("ungrouped assignments may move but cannot be extracted, stale dialogs cannot submit", async ({
  page,
}) => {
  await launch(page, false, "ungrouped");
  await button(page, "项目记忆").click();
  await button(page, "资料授权").click();
  await page.getByRole("radio", { name: "Notes" }).click();
  await expect(button(page, "授权并提炼")).toHaveCount(0);
  await button(page, "移动到项目").click();
  await page.getByRole("radio", { name: "Pilot" }).click();
  await button(page, "移动资料").click();
  await expect(button(page, "确认移动")).toBeVisible();
  await page.evaluate(() => Reflect.get(window, "interrupt")());
  await expect(button(page, "确认移动")).toHaveCount(0);
  expect(JSON.stringify(await calls(page))).not.toContain("memory.move");
});
