import { describe, expect, it } from "vitest";
import { sampleTurns } from "../sample";
import { BlockParser } from "./blocks";
import { settle } from "./settle";

describe("half-written Markdown", () => {
  it.each([
    ["open bold", "It is **ver", "It is **ver**"],
    ["bold about to open", "It is **", "It is"],
    ["bold half closed", "It is **very*", "It is **very**"],
    ["bold and italic", "It ***is", "It ***is***"],
    ["italic in bold", "**a *b", "**a *b***"],
    ["open code", "Run `npm te", "Run `npm te`"],
    ["asterisks in code", "Run `a * b` and **c", "Run `a * b` and **c**"],
    ["a product, not emphasis", "2*3 = 6", "2*3 = 6"],
    ["a name, not emphasis", "the file_name", "the file_name"],
    ["a link's label", "See [the do", "See the do"],
    ["a link's address", "See [the docs](https://exa", "See the docs"],
    ["a whole link", "See [the docs](https://x.dev) for", "See [the docs](https://x.dev) for"],
    ["a bold link's address", "See **[the docs](htt", "See **the docs**"],
    ["an image", "See ![a pic](https://exa", "See"],
    ["an index", "list[in", "list[in"],
    ["a list marker", "One:\n\n-", "One:\n\n"],
    ["a numbered marker", "One:\n\n2.", "One:\n\n"],
    ["a line that could underline a heading", "One\n-", "One\n"],
    ["hashes", "One\n\n##", "One\n\n"],
    ["a task's box", "- [", ""],
    ["a table's header", "One\n\n| a | b", "One\n\n"],
    ["a table's delimiter", "One\n\n| a | b |\n|---", "One\n\n"],
    ["a table's row", "| a | b |\n|---|---|\n| **x", "| a | b |\n|---|---|\n| **x**"],
    ["a fence's language", "One\n\n```kot", "One\n\n"],
    ["a fence's end", "```kotlin\nval a\n``", "```kotlin\nval a\n"],
    ["a dash in code", "```\na\n-", "```\na\n-"],
    ["emphasis across a line break", "**one\ntwo", "**one\ntwo**"],
  ])("%s", (_name, written, shown) => expect(settle(written)).toBe(shown));
});

const plain = (blocks: ReturnType<BlockParser["parse"]>) => blocks.map((b) => ({ start: b.start, source: b.source, type: b.node.type }));

describe("a text parsed as it grows", () => {
  const texts = sampleTurns().flatMap((turn) => turn.items).filter((item) => item.kind === "text").map((item) => item.markdown);

  it("ends as the blocks of the whole text, whatever the pieces it came in", () => {
    for (const text of texts) for (const step of [1, 7, 50]) {
      const parser = new BlockParser();
      for (let i = 0; i < text.length; i += step) parser.parse(text.slice(0, i), true);
      expect(plain(parser.parse(text + "\n", true))).toEqual(plain(new BlockParser().parse(text + "\n", false)));
    }
  });

  it("never turns a block it has shown into one of another type, nor shows half a marker", () => {
    const text = texts.reduce((a, b) => (a.length > b.length ? a : b));
    const parser = new BlockParser();
    const types = new Map<number, string>();
    for (let i = 1; i <= text.length; i++) {
      for (const block of parser.parse(text.slice(0, i), true)) {
        expect(types.get(block.start) ?? block.node.type, text.slice(0, i).slice(-40)).toBe(block.node.type);
        types.set(block.start, block.node.type);
        if (block.node.type === "paragraph") expect(JSON.stringify(block.node.children.filter((c) => c.type === "text").map((c) => c.value))).not.toMatch(/\*\*|\]\(|`/);
      }
    }
  });

  it("keeps the blocks before the last two as they are", () => {
    const parser = new BlockParser();
    const first = parser.parse("one\n\ntwo\n\nthree\n\nfour", true);
    const next = parser.parse("one\n\ntwo\n\nthree\n\nfour and more", true);
    expect(next[0]).toBe(first[0]);
    expect(next[1]).toBe(first[1]);
    expect(next[3].source).toBe("four and more");
  });
});
