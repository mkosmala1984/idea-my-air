// An answer's Markdown as React elements. Raw HTML stays text, an image is only named, and a link asks the plugin.
import { Component, createContext, Fragment, memo, useContext, useState, type KeyboardEvent, type ReactNode } from "react";
import type { Nodes, Parents, Table } from "mdast";
import { useActions } from "../actions";
import { Guard } from "../thread/Guard";
import { hasMark, MarkedText } from "../thread/PromptImages";
import { BlockParser, type Block } from "./blocks";
import { FenceView } from "./fences";
import { FileIcon } from "./FileIcon";
import { linkMessage } from "./links";

/** [tail] goes into the last line of the text, or below what has none, as a table. */
export function Markdown({ text, streaming, tail = null }: { text: string; streaming: boolean; tail?: ReactNode }) {
  const [parser] = useState(() => new BlockParser());
  const blocks = parser.parse(text, streaming);
  const last = blocks.at(-1);
  const inside = last && (last.node.type === "paragraph" || last.node.type === "list") ? last : null;
  return (
    <KeepSelection>
      <div className="md">
        {blocks.map((block) => (
          <Guard key={block.start} source={block.source}><BlockView block={block} tail={block === inside && tail} /></Guard>
        ))}
        {!inside && tail}
      </div>
    </KeepSelection>
  );
}

const BlockView = memo(
  function BlockView({ block, tail }: { block: Block; tail: ReactNode }) {
    return render(block.node, block, 0, tail);
  },
  (a, b) => a.block.source === b.block.source && a.block.definitionsKey === b.block.definitionsKey && a.tail === b.tail,
);

/**
 * Text React rewrites loses the selection in it, although the selected characters are the same: the selection is
 * remembered before an update and put back after it.
 */
class KeepSelection extends Component<{ children: ReactNode }> {
  getSnapshotBeforeUpdate() {
    const selection = getSelection();
    if (!selection || selection.isCollapsed) return null;
    const { anchorNode, anchorOffset, focusNode, focusOffset } = selection;
    return { anchorNode, anchorOffset, focusNode, focusOffset };
  }

  componentDidUpdate(_props: unknown, _state: unknown, was: ReturnType<KeepSelection["getSnapshotBeforeUpdate"]>) {
    const selection = getSelection();
    if (!was || !selection || !holds(was.anchorNode, was.anchorOffset) || !holds(was.focusNode, was.focusOffset)) return;
    if (selection.anchorNode === was.anchorNode && selection.anchorOffset === was.anchorOffset && selection.focusNode === was.focusNode && selection.focusOffset === was.focusOffset) return;
    selection.setBaseAndExtent(was.anchorNode!, was.anchorOffset, was.focusNode!, was.focusOffset);
  }

  render() {
    return this.props.children;
  }
}

function holds(node: Node | null, offset: number): boolean {
  return !!node?.isConnected && offset <= (node.nodeType === Node.TEXT_NODE ? node.nodeValue!.length : node.childNodes.length);
}

function children(node: Parents, block: Block): ReactNode[] {
  return node.children.map((child, i) => render(child, block, i));
}

/** Of the nodes only a paragraph and a list, in its last point, take a [tail]. */
function render(node: Nodes, block: Block, key: number, tail: ReactNode = null): ReactNode {
  switch (node.type) {
    case "text": return hasMark(node.value) ? <MarkedText key={key} text={node.value} /> : node.value;
    case "paragraph": return <p key={key}>{children(node, block)}{tail}</p>;
    case "heading": {
      // The page's own headings are h2 (one per prompt), so an answer's start at h3.
      const Tag = `h${Math.min(node.depth + 2, 6)}` as "h3";
      return <Tag key={key} className={`h${node.depth}`}>{children(node, block)}</Tag>;
    }
    case "strong": return <strong key={key}>{children(node, block)}</strong>;
    case "emphasis": return <em key={key}>{children(node, block)}</em>;
    case "delete": return <del key={key}>{children(node, block)}</del>;
    case "inlineCode": return <code key={key}>{node.value}</code>;
    case "break": return <br key={key} />;
    case "thematicBreak": return <hr key={key} />;
    case "blockquote": return <blockquote key={key}>{children(node, block)}</blockquote>;
    case "list": {
      const points = node.children.map((child, i) => render(child, block, i, i === node.children.length - 1 && tail));
      return node.ordered ? <ol key={key} start={node.start ?? 1}>{points}</ol> : <ul key={key}>{points}</ul>;
    }
    case "listItem": {
      const tight = !node.spread;
      const last = node.children.at(-1);
      const inside = last?.type === "paragraph" || last?.type === "list" ? last : null;
      const content = [
        ...node.children.map((child, i) => (tight && child.type === "paragraph" ? <span key={i}>{children(child, block)}{child === inside && tail}</span> : render(child, block, i, child === inside && tail))),
        !inside && tail && <Fragment key="tail">{tail}</Fragment>,
      ];
      return typeof node.checked === "boolean"
        ? <li key={key} className="task"><input type="checkbox" checked={node.checked} disabled aria-label={node.checked ? "Done" : "To do"} /><div>{content}</div></li>
        : <li key={key}>{content}</li>;
    }
    case "table": return <TableView key={key} node={node} block={block} />;
    case "code": {
      const source = block.source.slice(node.position!.start.offset! - block.origin, node.position!.end.offset! - block.origin);
      const fenced = /^(`{3,}|~{3,})/.exec(source);
      const closed = !fenced || new RegExp(`\\n[ \\t>]*${fenced[1]}[\`~]*[ \\t]*$`).test(source);
      return <FenceView key={key} lang={(node.lang ?? "").toLowerCase()} code={node.value} closed={closed} />;
    }
    case "html":
      // Never markup, except the line break that a table cell has no other way to write.
      return /^<br\s*\/?>$/i.test(node.value) ? <br key={key} /> : <span key={key} className="raw">{node.value}</span>;
    case "link": return <Link key={key} url={node.url}>{children(node, block)}</Link>;
    case "linkReference": return <Link key={key} url={urlOf(node.identifier, block)}>{children(node, block)}</Link>;
    case "image": return <Image key={key} alt={node.alt} url={node.url} />;
    case "imageReference": return <Image key={key} alt={node.alt} url={urlOf(node.identifier, block)} />;
    case "definition": return null;
    case "footnoteReference": return <sup key={key}>[{node.label ?? node.identifier}]</sup>;
    case "footnoteDefinition": return <div key={key} className="footnote"><sup>[{node.label ?? node.identifier}]</sup><div>{children(node, block)}</div></div>;
    default: throw new Error(`Markdown node ${node.type} has no rendering`);
  }
}

/** The parser makes a reference only of a name that is defined. */
function urlOf(identifier: string, block: Block): string {
  const definition = block.definitions.get(identifier);
  if (!definition) throw new Error(`Markdown reference ${identifier} has no definition`);
  return definition.url;
}

function TableView({ node, block }: { node: Table; block: Block }) {
  const [head, ...rows] = node.children;
  const align = (i: number) => ({ textAlign: node.align?.[i] ?? undefined });
  return (
    <div className="table">
      <table>
        <thead><tr>{head.children.map((cell, i) => <th key={i} scope="col" style={align(i)}>{children(cell, block)}</th>)}</tr></thead>
        <tbody>{rows.map((row, r) => <tr key={r}>{head.children.map((_, i) => <td key={i} style={align(i)}>{row.children[i] && children(row.children[i], block)}</td>)}</tr>)}</tbody>
      </table>
    </div>
  );
}

/** Whether an element is inside a link, where an image is no link of its own. */
const InLink = createContext(false);

/** A link has no href, so nothing (a middle click, a drag, the browser's menu) can follow it past the plugin. */
export function Link({ url, children }: { url: string; children: ReactNode }) {
  const { post } = useActions();
  const message = linkMessage(url);
  if (!message) return <span title={url}>{children}</span>;
  const open = () => post(message);
  const onKeyDown = (event: KeyboardEvent) => {
    if (event.key === "Enter") open();
  };
  const file = message.type === "openFile" ? message.path : null;
  return <a role="link" className={file === null ? undefined : "file"} tabIndex={0} title={url} onClick={open} onKeyDown={onKeyDown}>{file !== null && <FileIcon path={file} />}<InLink.Provider value={true}>{children}</InLink.Provider></a>;
}

function Image({ alt, url }: { alt?: string | null; url: string }) {
  const label = <span className="image">Image: {alt || url}</span>;
  return useContext(InLink) ? label : <Link url={url}>{label}</Link>;
}
