// SPDX-License-Identifier: AGPL-3.0-only
import type { Language } from "./types";
import license from "../../../LICENSE?raw";
import notice from "../../../NOTICE?raw";
import reactLicense from "@notices/React-LICENSE.txt?raw";
import markedLicense from "@notices/Marked-LICENSE.txt?raw";
import components from "@notices/components.txt?raw";
import "./license.css";

const source =
  import.meta.env.VITE_TINGCUE_SOURCE_URL ||
  "https://github.com/yangyi626/tingcue";

export function LicenseInfo({
  language,
  embedded = false,
}: {
  language: Language;
  embedded?: boolean;
}) {
  const zh = language === "zh";
  return (
    <details className="licenseInfo">
      <summary>
        {zh ? "开源许可与源码" : "License and source"} · AGPL-3.0-only
      </summary>
      <p>
        {zh
          ? "可按协议修改和再分发。软件不提供任何担保。"
          : "Modification and redistribution are permitted under the license. No warranty is provided."}
      </p>
      <p>
        {zh ? "源码" : "Source code"} ·{" "}
        {embedded ? (
          <code>{source}</code>
        ) : (
          <a href={source} target="_blank" rel="noopener noreferrer">
            {source}
          </a>
        )}
      </p>
      <pre tabIndex={0}>
        {notice}
        {"\n"}
        {license}
      </pre>
      <details>
        <summary>{zh ? "第三方组件声明" : "Third-party notices"}</summary>
        <pre tabIndex={0}>
          {embedded ? components + "\n" : ""}
          {reactLicense}
          {"\n"}
          {markedLicense}
        </pre>
      </details>
    </details>
  );
}
