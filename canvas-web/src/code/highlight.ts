// Lightweight offline line-level syntax tokenizer for CodePeek (zero external dependencies, safe React tokens).
export type TokenKind = "plain" | "kw" | "str" | "num" | "cmt" | "type";
export interface CodeToken {
  kind: TokenKind;
  text: string;
}

const KEYWORDS = new Set([
  "abstract", "as", "async", "await", "break", "case", "catch", "class", "companion", "const", "continue",
  "data", "def", "default", "defer", "do", "elif", "else", "enum", "export", "extends", "false", "final",
  "finally", "fn", "for", "from", "fun", "function", "go", "if", "implements", "import", "in", "init",
  "interface", "internal", "is", "lateinit", "let", "match", "mut", "new", "nil", "none", "null", "object",
  "open", "override", "package", "private", "protected", "pub", "public", "readonly", "return", "sealed",
  "select", "self", "static", "struct", "super", "suspend", "switch", "this", "throw", "trait", "true",
  "try", "type", "typeof", "undefined", "use", "val", "var", "void", "when", "where", "while", "with", "yield",
]);

const HASH_COMMENT_EXTS = new Set(["py", "rb", "sh", "bash", "zsh", "yml", "yaml", "toml", "properties", "r", "ps1"]);

function usesHashComments(path: string): boolean {
  const ext = path.split(".").pop()?.toLowerCase() ?? "";
  return HASH_COMMENT_EXTS.has(ext);
}

/** Tokenizes a single line of source code into styled spans without using innerHTML. */
export function tokenizeLine(line: string, path: string): CodeToken[] {
  const tokens: CodeToken[] = [];
  const hashComment = usesHashComments(path);
  let i = 0;
  const n = line.length;

  const push = (kind: TokenKind, text: string) => {
    if (!text) return;
    const prev = tokens[tokens.length - 1];
    if (prev && prev.kind === kind) prev.text += text;
    else tokens.push({ kind, text });
  };

  while (i < n) {
    const c = line[i];
    // Line comments
    if ((c === "/" && line[i + 1] === "/") || (hashComment && c === "#") || (c === "-" && line[i + 1] === "-" && path.endsWith(".sql"))) {
      push("cmt", line.slice(i));
      break;
    }
    // Block comment inline
    if (c === "/" && line[i + 1] === "*") {
      const end = line.indexOf("*/", i + 2);
      const stop = end >= 0 ? end + 2 : n;
      push("cmt", line.slice(i, stop));
      i = stop;
      continue;
    }
    // Strings
    if (c === '"' || c === "'" || c === "`") {
      const quote = c;
      let j = i + 1;
      while (j < n) {
        if (line[j] === "\\") j += 2;
        else if (line[j] === quote) { j++; break; }
        else j++;
      }
      push("str", line.slice(i, j));
      i = j;
      continue;
    }
    // Annotations (@Foo)
    if (c === "@" && i + 1 < n && /[A-Za-z_]/.test(line[i + 1])) {
      let j = i + 1;
      while (j < n && /[A-Za-z0-9_]/.test(line[j])) j++;
      push("type", line.slice(i, j));
      i = j;
      continue;
    }
    // Numbers
    if (/[0-9]/.test(c) && (i === 0 || !/[A-Za-z0-9_$]/.test(line[i - 1]))) {
      let j = i + 1;
      while (j < n && /[0-9a-fA-FxXbBoO_.]/.test(line[j])) j++;
      push("num", line.slice(i, j));
      i = j;
      continue;
    }
    // Identifiers / keywords / PascalCase types
    if (/[A-Za-z_$]/.test(c)) {
      let j = i + 1;
      while (j < n && /[A-Za-z0-9_$]/.test(line[j])) j++;
      const word = line.slice(i, j);
      if (KEYWORDS.has(word)) push("kw", word);
      else if (/^[A-Z][A-Za-z0-9_]*$/.test(word) && word.length > 1) push("type", word);
      else push("plain", word);
      i = j;
      continue;
    }
    push("plain", c);
    i++;
  }
  return tokens;
}
