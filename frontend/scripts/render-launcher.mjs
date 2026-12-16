// SPDX-License-Identifier: AGPL-3.0-only
// From frontend, run `node scripts/render-launcher.mjs` after changing SoundOrb.
// CHROMIUM_PATH may point to a local Chrome. No network or running app required.
import { chromium } from "@playwright/test";
import { createElement } from "react";
import { renderToStaticMarkup } from "react-dom/server";
import { createServer } from "vite";
import { writeFile } from "node:fs/promises";
import { fileURLToPath } from "node:url";

const root = fileURLToPath(new URL("../", import.meta.url));
const res = fileURLToPath(
  new URL("../../android/app/src/main/res/", import.meta.url),
);
const server = await createServer({
  root,
  server: { middlewareMode: true, hmr: false },
  appType: "custom",
});
let browser;
try {
  const { SoundOrb } = await server.ssrLoadModule(
    "/src/features/mobile/SoundArt.tsx",
  );
  const art = renderToStaticMarkup(createElement(SoundOrb));
  browser = await chromium.launch({
    executablePath: process.env.CHROMIUM_PATH,
  });
  const page = await browser.newPage();
  await page.route("**/*", (route) => route.abort());
  // Android masks the middle 72 dp of the 108 dp adaptive foreground.
  // Keep the glass rim just inside the circular mask. Older launchers get a
  // trimmed, transparent fallback without the adaptive foreground padding.
  for (const [side, size, path] of [
    [432, 302, "drawable-nodpi/tingcue_orb.png"],
    [192, 202, "mipmap-xxxhdpi/ic_tingcue.png"],
  ]) {
    await page.setContent(art);
    const png = await page.evaluate(
      async ({ side, size }) => {
        const svg = document.querySelector(".soundOrb");
        svg.setAttribute("width", String(size));
        svg.setAttribute("height", String(size));
        // Give the waveform a little more weight at home-screen size.
        svg.querySelector("g[stroke='#fff']").setAttribute("stroke-width", "8");
        const image = new Image();
        image.src =
          "data:image/svg+xml;charset=utf-8," +
          encodeURIComponent(new XMLSerializer().serializeToString(svg));
        await image.decode();
        const canvas = document.createElement("canvas");
        canvas.width = canvas.height = side;
        const ctx = canvas.getContext("2d");
        const inset = (side - size) / 2;
        ctx.drawImage(image, inset, inset, size, size);
        const pixels = ctx.getImageData(0, 0, side, side).data;
        for (let y = 0; y < side; y++) {
          for (let x = 0; x < side; x++) {
            if (
              pixels[(side * y + x) * 4 + 3] &&
              Math.hypot(x + 0.5 - side / 2, y + 0.5 - side / 2) >
                size * 0.47 + 1
            ) {
              throw Error("Unexpected pixels outside the glass rim");
            }
          }
        }
        if (!pixels[((side * side) / 2 + side / 2) * 4 + 3])
          throw Error("Missing sphere");
        return canvas.toDataURL().split(",")[1];
      },
      { side, size },
    );
    await writeFile(res + path, Buffer.from(png, "base64"));
  }
} finally {
  await browser?.close();
  await server.close();
}
