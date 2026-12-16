// SPDX-License-Identifier: AGPL-3.0-only
import { Fragment, useMemo, type ReactNode } from "react";
import { marked, type Token, type MarkedToken, type Tokens } from "marked";
import "./markdown.css";

// Files are untrusted. Map known tokens to React nodes, never HTML or URLs.
// No links, embedded resources, remote image requests or native bridge calls.
function render(tokens: Token[], depth = 0): ReactNode {
  if (depth > 36) throw Error("nesting limit");
  const children = (list: Token[]) => render(list, depth + 1);
  function node(t: MarkedToken): ReactNode {
    switch (t.type) {
      case "space":
      case "def":
        return null;
      case "heading": {
        const Heading = (["h1", "h2", "h3", "h4", "h5", "h6"] as const)[
          t.depth - 1
        ];
        return <Heading>{children(t.tokens)}</Heading>;
      }
      case "paragraph":
        return <p>{children(t.tokens)}</p>;
      case "blockquote":
        return <blockquote>{children(t.tokens)}</blockquote>;
      case "strong":
        return <strong>{children(t.tokens)}</strong>;
      case "em":
        return <em>{children(t.tokens)}</em>;
      case "del":
        return <del>{children(t.tokens)}</del>;
      case "code":
        return (
          <pre>
            <code>{t.text}</code>
          </pre>
        );
      case "codespan":
        return <code>{t.text}</code>;
      case "br":
        return <br />;
      case "hr":
        return <hr />;
      case "list":
        return t.ordered ? (
          <ol start={Number(t.start)}>{children(t.items)}</ol>
        ) : (
          <ul>{children(t.items)}</ul>
        );
      case "list_item":
        return (
          <li className={t.task ? "mdTask" : undefined}>
            {children(t.tokens)}
          </li>
        );
      case "checkbox":
        return <input type="checkbox" disabled checked={t.checked} />;
      case "table": {
        const cells = (row: Tokens.TableCell[], Cell: "th" | "td") =>
          row.map((cell, i) => (
            <Cell key={i} style={{ textAlign: t.align[i] ?? "left" }}>
              {children(cell.tokens)}
            </Cell>
          ));
        return (
          <div className="mdTable">
            <table>
              <thead>
                <tr>{cells(t.header, "th")}</tr>
              </thead>
              <tbody>
                {t.rows.map((row, i) => (
                  <tr key={i}>{cells(row, "td")}</tr>
                ))}
              </tbody>
            </table>
          </div>
        );
      }
      case "image":
        return <span className="mdImage">▧ {t.text}</span>;
      case "link":
        return <span className="mdLink">{children(t.tokens)}</span>;
      case "text":
        return t.tokens ? children(t.tokens) : t.text;
      case "escape":
      case "html":
        return t.text;
    }
  }
  return tokens.map((token, i) => (
    <Fragment key={i}>{node(token as MarkedToken)}</Fragment>
  ));
}

export function useMarkdown(text: string, enabled: boolean) {
  // Avoid constructing an enormous DOM on the WebView thread.
  return useMemo(() => {
    if (!enabled || text.length > 100_000) return null;
    try {
      const tokens = marked.lexer(text);
      return {
        content: render(tokens),
        hasTitle:
          tokens.find((t) => t.type !== "space" && t.type !== "def")?.type ===
          "heading",
        outline: tokens.filter(
          (t): t is Tokens.Heading => t.type === "heading",
        ),
      };
    } catch {
      return null;
    }
  }, [enabled, text]);
}
