import { test, expect, type Page, type Locator } from "@playwright/test";

// A WebView UI fixture. Native calls, actual persistence and skill execution have separate
// Android tests. These synthetic records have no access to a provider, microphone or real notes.
async function mount(
  page: Page,
  lang: "zh" | "en" = "zh",
  enabled = true,
  pausedMethod = false,
) {
  await page.addInitScript(
    ({ lang, enabled, pausedMethod }) => {
      const en = lang === "en";
      const text = en
        ? "Will external dependencies be ready on time?"
        : "外部依赖能按时就绪吗？";
      const methods = [
        en
          ? "Which external dependencies are still open?"
          : "哪些外部依赖还没落实？",
        text,
        en
          ? "Who can verify external dependencies?"
          : "谁能确认外部依赖的进度？",
      ];
      const sources = [1, 2].map((i) => ({
        doc: "d" + i,
        title: en ? "Release readiness · " + i : "发布评审 · 第 " + i + " 场",
        version: 20 + i,
        started: 1781111400000 + i * 86400000,
        n: i * 10 + 1,
        revision: 2,
        signal: en ? "We plan to launch on Friday." : "我们计划周五上线。",
        response: methods[i - 1],
        role: "support",
        prior: i * 10,
        priorRevision: 2,
      }));
      const sample = {
        id: "d",
        revision: 1,
        status: "pending",
        method: text,
        before: methods[0],
        goal: "DEPENDENCY",
        project: en ? "Lighthouse" : "灯塔计划",
        anchor: en ? "Release readiness checklist" : "项目上线核对清单",
        scene: "discussion",
        lang,
        owner: "agent",
        choices: methods,
        ready: false,
        lastUsed: 0,
        expired: false,
        expires: 0,
        judgment: "",
        reasoning: en
          ? "You asked about this in two independent reviews."
          : "在两场独立评审中，你都主动追问了这一项。",
        boundary: en
          ? "Skip if settled, withdrawn or unrelated to delivery."
          : "已确认、承诺撤回或不影响交付时不问。",
        sources,
        history: [],
      };
      const board = {
        schemaVersion: 1,
        paused: false,
        options: { keep: enabled, reflect: enabled, use: false, revision: 2 },
        remainingTasks: 3,
        remainingCalls: 12,
        tokens: 150,
        usage: { input: 125, output: 25, metered: 1, uncertain: 1, noMeter: 1 },
        drafts: enabled ? [sample] : [],
        methods: enabled
          ? [
              {
                ...sample,
                id: "a",
                status: pausedMethod ? "paused" : "active",
                revision: 2,
                expires: pausedMethod ? 2000000000000 : 0,
                ready: true,
                method: methods[2],
                before: undefined,
                history: [
                  {
                    revision: 1,
                    status: "active",
                    method: methods[0],
                    boundary: sample.boundary,
                  },
                ],
              },
            ]
          : [],
        preferences: [
          {
            id: "p",
            text: en ? "Lead with the conclusion" : "先说结论，再补充依据",
            revision: 2,
            selected: false,
          },
        ],
        sync: { pending: 0, failed: 0, erase: 0 },
        jobs: enabled
          ? [
              {
                ...sources[0],
                id: "j",
                stage: "observed",
                requests: 1,
                project: sample.project,
                linked: true,
                searchable: true,
              },
            ]
          : [],
      };
      const tip = {
        meeting: "m",
        title: "交付例会",
        turn: 40,
        started: 1781122000000,
        rating: "",
        adopted: false,
        text: "先核实外部接口的交付进度。",
        skill: {
          id: "a",
          revision: 1,
          played: true,
          question: "周五能上线吗？",
          method: methods[0],
          version: 0,
          rating: "",
        },
      };
      const state = {
        version: "Lab",
        personal: true,
        twinCenter: true,
        learningLab: true,
        phase: "idle",
        ui: lang,
        lang,
        scene: "discussion",
        key: true,
        hermes: true,
        styleOptIn: false,
        recording: "off",
        recordingSamples: 0,
        revision: 1,
        usageRevision: 0,
        notice: "",
        topic: "",
        working: 0,
        lines: [],
        refs: [],
        cue: "",
        pinned: "",
      };
      window.TingCueNative = {
        call(id, method, payload) {
          const a = JSON.parse(payload);
          let value: unknown = [];
          if (method === "state") value = state;
          if (method === "personal.get")
            value = {
              fields: { nickname: en ? "Researcher" : "林一" },
              flags: { paused: board.paused },
              revision: 1,
              avatar: "",
              welcomed: true,
              shared: [],
            };
          if (method === "personal.stats")
            value = {
              since: 0,
              meetings: 2,
              tips: 1,
              ms: 3000,
              interrupted: 0,
            };
          if (method === "personal.center") value = { items: [], tips: [tip] };
          if (method === "personal.consent") {
            board.paused = a.enabled;
            state.revision++;
            value = {
              fields: {},
              flags: { paused: board.paused },
              revision: 2,
              welcomed: true,
              shared: [],
            };
            window.dispatchEvent(new Event("tingcue-update"));
          }
          if (method === "read") {
            const src = sources.find((v) => v.doc === a.id)!;
            value = {
              id: src.doc,
              kind: "meeting",
              updated: src.version,
              title: src.title,
              text: "测试内容",
              enabled: true,
              speakers: [
                {
                  n: src.prior,
                  revision: 2,
                  text: src.signal,
                  origin: "manual",
                  identity: "OTHER",
                  start: 0,
                },
                {
                  n: src.n,
                  revision: 2,
                  text: src.response,
                  origin: "manual",
                  identity: "SELF",
                  start: 16000,
                },
              ],
            };
          }
          if (method.startsWith("hermes.")) {
            if (
              a.schemaVersion !== 1 ||
              a.requestId.length !== 36 ||
              !Number.isInteger(a.expectedRevision)
            )
              throw Error("missing envelope");
            if (method === "hermes.board") value = board;
            else if (method === "hermes.feedback") {
              if (
                a.id !== "a" ||
                a.revision !== 1 ||
                a.expectedRevision !== tip.skill.version
              )
                throw Error("wrong version");
              tip.skill.rating = a.rating;
              tip.adopted = a.adopted;
              tip.skill.version++;
              value = [tip];
            } else if (method === "hermes.preview")
              value = {
                S: sources[0].signal,
                A: sources[0].response,
                peer: { S: sources[1].signal, A: sources[1].response },
                ticket: "t",
                reflect: true,
                goal: sample.goal,
                project: sample.project,
                method: methods[0],
              };
            else if (method === "hermes.search")
              value = [{ ...sources[0], body: sources[0].response }];
            else {
              if (!a.confirmed) throw Error("Missing opt in");
              if (method === "hermes.options") {
                board.options = { ...a, revision: board.options.revision + 1 };
              }
              if (method === "hermes.review" && a.action === "approve")
                board.drafts = [];
              if (
                method === "hermes.queue" &&
                (!a.allowContext || a.ticket !== "t")
              )
                throw Error("Missing proof");
              if (
                method === "hermes.queue" &&
                sessionStorage.getItem("fullIndex")
              ) {
                window.tingcueReply?.({ id, error: "SESSION_CAPACITY" });
                return;
              }
              value = true;
            }
            if (!["hermes.board", "hermes.preview"].includes(method))
              sessionStorage.setItem(
                "studyEvent",
                JSON.stringify({ endpoint: method, ...a }),
              );
          }
          window.tingcueReply?.({ id, value: structuredClone(value) });
        },
      };
    },
    { lang, enabled, pausedMethod },
  );
  await page.goto("/");
  await page
    .getByRole("navigation")
    .getByRole("button", { name: lang === "zh" ? "我的" : "Me", exact: true })
    .click();
  await expect(page.locator(".studyEntry")).toBeVisible();
}
const dialog = (p: Page) => p.locator("dialog[open]").last();
const btn = (d: Locator, name: string) =>
  d.getByRole("button", { name, exact: true });
const event = (p: Page) =>
  p.evaluate(() => JSON.parse(sessionStorage.getItem("studyEvent") ?? "{}"));
async function layout(d: Locator) {
  await expect(d).toBeVisible();
  const excess = await d.evaluate((el) => {
    const body = el.querySelector(":scope>.sheetBody")!;
    const controls = [...body.querySelectorAll("button")].filter(
      (b) => b.closest("dialog") === el && b.getBoundingClientRect().height > 0,
    );
    return [
      ["dialog", el.scrollWidth - el.clientWidth],
      ["body", body.scrollWidth - body.clientWidth],
      ...controls.map((b) => [b.className, b.scrollWidth - b.clientWidth]),
    ].filter((n) => Number(n[1]) > 1);
  });
  expect(excess).toEqual([]);
}

for (const lang of ["zh", "en"] as const) {
  test(
    "study review visible at normal and double text " + lang,
    async ({ page }, info) => {
      const en = lang === "en";
      const sizes = info.project.name === "phone" ? [320, 360, 412] : [1280];
      for (const width of sizes) {
        await page.setViewportSize({ width, height: width > 600 ? 870 : 795 });
        if (width === sizes[0]) await mount(page, lang);
        const capture = async (name: string) => {
          if (process.env.TINGCUE_STUDY_SHOTS)
            await page.screenshot({
              animations: "disabled",
              path:
                process.env.TINGCUE_STUDY_SHOTS +
                "/" +
                width +
                "-" +
                lang +
                "-" +
                name +
                ".png",
            });
        };
        for (const size of [100, 200]) {
          const sheet = await page.addStyleTag({
            content: "html {font-size:" + size + "% !important}",
          });
          const entry = page.locator(".studyEntry");
          await entry.focus();
          await page.keyboard.press("Enter");
          await expect(
            dialog(page).getByText(en ? "For review · 1" : "待确认 · 1"),
          ).toBeVisible();
          await capture("board-" + size);
          await layout(dialog(page));
          await dialog(page).locator("button.studyCard").first().click();
          await layout(dialog(page));
          await capture("draft-" + size);
          const apply = btn(dialog(page), en ? "Approve method" : "确认方法");
          await expect(apply).toBeInViewport({ ratio: 0.98 });
          expect(
            await apply.evaluate((b) =>
              parseFloat(getComputedStyle(b).fontSize),
            ),
          ).toBeGreaterThanOrEqual(size === 200 ? 28 : 14);
          const evidence = dialog(page).getByRole("button", {
            name: en ? "Open quote" : "定位到原句",
          });
          await expect(evidence).toHaveCount(2);
          await btn(dialog(page), en ? "Change wording" : "修改说法").click();
          await layout(dialog(page));
          await dialog(page).getByRole("radio").last().check();
          await expect(
            btn(dialog(page), en ? "Approve edit" : "保存并确认"),
          ).toBeEnabled();
          await page.keyboard.press("Escape");
          await btn(
            dialog(page),
            en ? "Learning settings" : "学习设置",
          ).click();
          await layout(dialog(page));
          await capture("settings-" + size);
          const usage = dialog(page).getByRole("region", {
            name: en ? "Review usage today" : "今日反思用量",
          });
          await expect(usage).toContainText("125");
          await expect(usage).toContainText(
            en ? "No automatic retry" : "不会自动重发",
          );
          await expect(usage).toContainText(
            en ? "missing complete usage" : "未返回完整用量",
          );
          await expect(
            dialog(page).getByRole("checkbox").first(),
          ).toBeChecked();
          await page.keyboard.press("Escape");
          await page.keyboard.press("Escape");
          await expect(entry).toBeFocused();
          await sheet.evaluate((s) => s.remove());
        }
      }
    },
  );
}

test("preview two quotes, require context consent and send no unselected material", async ({
  page,
}) => {
  await mount(page);
  await page.locator(".studyEntry").click();
  await dialog(page).locator("button.studyCard").first().click();
  await dialog(page).getByText("定位到原句").first().click();
  const turn = page.locator(".turnReview button[aria-current=true]");
  await expect(turn).toContainText("哪些外部依赖");
  await turn.click();
  await btn(dialog(page), "预览学习片段").click();
  await expect(dialog(page).locator(".studyDialogue")).toHaveCount(2);
  const send = btn(dialog(page), "发送并反思");
  await expect(send).toBeDisabled();
  await dialog(page).getByRole("checkbox").check();
  await send.click();
  await expect(page.getByText(/已加入反思队列/)).toBeVisible();
  expect(await event(page)).toMatchObject({
    endpoint: "hermes.queue",
    meeting: "d1",
    n: 11,
    expectedRevision: 2,
    reflect: true,
    confirmed: true,
    allowContext: true,
  });
});
test("editable scoped approval and feedback remain revision bound", async ({
  page,
}) => {
  await mount(page);
  await page.locator(".studyEntry").click();
  await dialog(page).locator("button.studyCard").first().click();
  await btn(dialog(page), "修改说法").click();
  await dialog(page).getByRole("radio").last().check();
  await btn(dialog(page), "保存并确认").click();
  await expect(page.getByText("已保存更改。")).toBeVisible();
  expect(await event(page)).toMatchObject({
    endpoint: "hermes.review",
    method: "谁能确认外部依赖的进度？",
    id: "d",
    expectedRevision: 1,
    action: "approve",
    confirmed: true,
  });
  await page.keyboard.press("Escape");
  await page.getByRole("button", { name: "错误", exact: true }).click();
  await expect(page.getByText(/该版本已停用/)).toBeVisible();
  expect(await event(page)).toMatchObject({
    endpoint: "hermes.feedback",
    revision: 1,
    rating: "wrong",
    adopted: false,
  });
  await page.getByRole("button", { name: "错误", exact: true }).click();
  expect(await event(page)).toMatchObject({
    expectedRevision: 1,
    rating: "",
    adopted: false,
  });
});
test("saving, paid reflection and live use are separate", async ({ page }) => {
  await mount(page, "zh", false);
  await page.locator(".studyEntry").click();
  await btn(dialog(page), "学习设置").click();
  const settings = dialog(page);
  const boxes = settings.getByRole("checkbox");
  await expect(boxes.nth(0)).not.toBeChecked();
  await expect(boxes.nth(1)).toBeDisabled();
  await expect(boxes.nth(2)).not.toBeChecked();
  await boxes.first().check();
  await btn(settings, "保存设置").click();
  await expect(page.getByText("已保存更改。")).toBeVisible();
  expect(await event(page)).toMatchObject({
    endpoint: "hermes.options",
    keep: true,
    reflect: false,
    use: false,
    expectedRevision: 2,
  });
});

test("can inspect revisions, search on device and go back to a verified quote", async ({
  page,
}) => {
  await mount(page);
  await page.locator(".studyEntry").click();
  await dialog(page).locator("button.studyCard").nth(1).click();
  await dialog(page).locator("summary").click();
  await btn(dialog(page), "恢复 v1").click();
  await expect(btn(dialog(page), "确认恢复")).toBeVisible();
  await btn(dialog(page), "取消").click();
  expect(await event(page)).toEqual({});
  await page.keyboard.press("Escape");
  await dialog(page).locator("button.studyCard").last().click();
  await btn(dialog(page), "查找相关片段").click();
  await dialog(page).getByRole("searchbox").fill("外部依赖");
  await btn(dialog(page), "本机检索").click();
  await dialog(page).locator(".studyResult").click();
  await expect(page.locator(".turnReview [aria-current=true]")).toHaveText(
    /我.*哪些外部依赖/,
  );
  expect(await event(page)).toMatchObject({
    endpoint: "hermes.search",
    id: "j",
    query: "外部依赖",
  });
});

test("a full index leaves the reviewed quotes open and gives a way to recover", async ({
  page,
}) => {
  await mount(page);
  await page.evaluate(() => sessionStorage.setItem("fullIndex", "1"));
  await page.locator(".studyEntry").click();
  await dialog(page).locator("button.studyCard").first().click();
  await dialog(page).getByText("定位到原句").first().click();
  await page.locator(".turnReview button[aria-current=true]").click();
  await btn(dialog(page), "预览学习片段").click();
  await dialog(page).getByRole("checkbox").check();
  await btn(dialog(page), "发送并反思").click();
  const sheet = dialog(page);
  await expect(sheet.getByRole("alert")).toContainText("未保存，也未发送");
  await expect(sheet.getByRole("alert")).toContainText("授权片段");
  await expect(sheet.locator(".studyDialogue")).toHaveCount(2);
  await expect(btn(sheet, "返回")).toBeEnabled();
  await expect(page.getByText(/已加入反思队列/)).toHaveCount(0);
});

test("changing the search clears old quotes before the next request", async ({
  page,
}) => {
  await mount(page);
  await page.locator(".studyEntry").click();
  await dialog(page).locator("button.studyCard").last().click();
  await btn(dialog(page), "查找相关片段").click();
  const field = dialog(page).getByRole("searchbox");
  await field.fill("外部依赖");
  await btn(dialog(page), "本机检索").click();
  await expect(dialog(page).locator(".studyResult")).toHaveCount(1);
  await field.fill("回滚");
  await expect(dialog(page).locator(".studyResult")).toHaveCount(0);
});

test("editing a paused method preserves its expiry and needs a separate resume", async ({
  page,
}) => {
  await mount(page, "zh", true, true);
  await page.locator(".studyEntry").click();
  await dialog(page).locator("button.studyCard").nth(1).click();
  await btn(dialog(page), "修改说法").click();
  await dialog(page).getByRole("radio").first().check();
  await btn(dialog(page), "保存并保持暂停").click();
  await expect(page.getByText("已保存更改。")).toBeVisible();
  const saved = await event(page);
  expect(saved).toMatchObject({ action: "edit", expectedRevision: 2 });
  expect(saved).not.toHaveProperty("expires");
});
