// Small icons for the types of files, drawn for this page. Lines on a 16 x 16 grid, in a colour of the theme.
type Kind = "ts" | "react" | "js" | "kotlin" | "java" | "css" | "html" | "json" | "markdown" | "xml" | "shell" | "sql" | "image" | "plain";

const EXTENSIONS: Record<Exclude<Kind, "plain">, string> = {
  ts: "ts mts cts", react: "tsx jsx", js: "js mjs cjs", kotlin: "kt kts", java: "java", css: "css scss sass less", html: "html htm",
  json: "json jsonc jsonl json5", markdown: "md mdx markdown", xml: "xml xsd xsl xslt pom", shell: "sh bash zsh fish ps1 psm1 bat cmd", sql: "sql",
  image: "png jpg jpeg gif webp svg ico bmp avif",
};
const KINDS = new Map(Object.entries(EXTENSIONS).flatMap(([kind, names]) => names.split(" ").map((name) => [name, kind as Kind])));

const DRAWINGS: Record<Kind, string> = {
  ts: "M1 4.5h6.5M4.25 4.5v7.5M14.5 5.6c-.7-.9-1.6-1.2-2.6-1.2-1.4 0-2.3.7-2.3 1.8 0 2.6 5 1.2 5 3.9 0 1.2-1 2-2.5 2-1.2 0-2.2-.5-2.8-1.4",
  js: "M5.5 4.5v5.2c0 1.6-.7 2.4-2 2.4-.9 0-1.6-.4-2-1.2M14 5.6c-.7-.9-1.6-1.2-2.6-1.2-1.4 0-2.3.7-2.3 1.8 0 2.6 5 1.2 5 3.9 0 1.2-1 2-2.5 2-1.2 0-2.2-.5-2.8-1.4",
  react: "M8 7.2a.8.8 0 1 0 0 1.6.8.8 0 0 0 0-1.6M1.2 8a6.8 2.6 0 1 0 13.6 0a6.8 2.6 0 1 0-13.6 0M4.6 2.11a6.8 2.6 60 1 0 6.8 11.78a6.8 2.6 60 1 0-6.8-11.78M11.4 2.11a6.8 2.6 120 1 0-6.8 11.78a6.8 2.6 120 1 0 6.8-11.78",
  kotlin: "M4 2.5v11M12 2.5 4.5 8.3M7.2 6.3l5.3 7.2",
  java: "M3 6.5h8v3.5a3 3 0 0 1-3 3H6a3 3 0 0 1-3-3zM11 7.5h1a1.5 1.5 0 0 1 0 3h-1M5.5 4.5V2.5M8.5 4.5V2.5",
  css: "M6 2.5H5C4 2.5 3.7 3.2 3.7 4v2.2C3.7 7.3 3.2 8 2 8c1.2 0 1.7.7 1.7 1.8V12c0 .8.3 1.5 1.3 1.5h1M10 2.5h1c1 0 1.3.7 1.3 1.5v2.2c0 1.1.5 1.8 1.7 1.8-1.2 0-1.7.7-1.7 1.8V12c0 .8-.3 1.5-1.3 1.5h-1",
  json: "M5.5 2.5h-3v11h3M10.5 2.5h3v11h-3M8 5.5v.1M8 10.5c0 .8-.3 1.3-.8 1.7",
  html: "M4.5 4 1 8l3.5 4M11.5 4 15 8l-3.5 4M9.3 3 6.7 13",
  xml: "M5.5 4 2 8l3.5 4M10.5 4 14 8l-3.5 4",
  markdown: "M1.5 12V4.5l3 3.5 3-3.5V12M12 4.5v7M9.8 9.3l2.2 2.2 2.2-2.2",
  shell: "M2 4l4 4-4 4M8 12.5h6",
  sql: "M2.5 4a5.5 2 0 1 0 11 0a5.5 2 0 1 0-11 0v8a5.5 2 0 0 0 11 0V4M2.5 8a5.5 2 0 0 0 11 0",
  image: "M2 3h12v10H2zM2 11l3.5-3.5 3 3 2-2L14 12M10.5 5.5v.1",
  plain: "M3.5 1.5h6l3 3v10h-9zM9.5 1.5v3h3",
};

export function fileKind(path: string): Kind {
  const name = path.split(/[\\/]/).at(-1)!;
  const dot = name.lastIndexOf(".");
  return (dot < 0 ? undefined : KINDS.get(name.slice(dot + 1).toLowerCase())) ?? "plain";
}

export function FileIcon({ path }: { path: string }) {
  const kind = fileKind(path);
  return <svg className={`file-icon of-${kind}`} viewBox="0 0 16 16" aria-hidden="true"><path d={DRAWINGS[kind]} /></svg>;
}
