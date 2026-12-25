// The images of a prompt and of a tool's result, which the plugin opens in the IDE: their count beside the prompt or the step,
// and in the text claude's marks of them or what stands for them in the result.
import { createContext, useContext, type KeyboardEvent, type ReactNode } from "react";
import { useActions } from "../actions";
import { RESULT_IMAGE, type Prompt, type ToolItem } from "../protocol";
import { useFold } from "./folds";

export function ImageCount({ turn, images }: { turn: string; images: Prompt["images"] }) {
  return <Count turn={turn} item={null} images={images} of="prompt" />;
}

/** The images of the result of [tool]; nothing when it has none. */
export function StepImages({ turn, tool }: { turn: string; tool: ToolItem }) {
  return tool.images.length > 0 && <span className="step-images"><Count turn={turn} item={tool.id} images={tool.images.map(() => null)} of="result" /></span>;
}

/** "1 image" opens it; the count of several shows a number for each beside it, on the same line. */
function Count({ turn, item, images, of }: { turn: string; item: string | null; images: Prompt["images"]; of: string }) {
  const { post } = useActions();
  const [open, toggle] = useFold(`${turn}/${item === null ? "" : `${item}/`}images`);
  if (images.length === 1) return <button type="button" className="images" aria-label={`Open the image of this ${of}`} onClick={() => post({ type: "openImage", turn, item, index: 0 })}>1 image</button>;
  // The numbers of the marks when all have one, or two kinds of numbers would stand side by side.
  const marked = images.every((number) => number !== null);
  return (
    <>
      {open && (
        <span className="choice" role="group" aria-label={`Images of this ${of}`}>
          {images.map((number, index) => (
            <button key={index} type="button" className="images" aria-label={`Open image ${marked ? `#${number}` : `${index + 1} of ${images.length}`}`} onClick={() => post({ type: "openImage", turn, item, index })}>
              {marked ? `#${number}` : index + 1}
            </button>
          ))}
        </span>
      )}
      <button type="button" className="images" aria-expanded={open} onClick={toggle}>{images.length} images</button>
    </>
  );
}

const MarksContext = createContext<{ turn: string; images: Prompt["images"] } | null>(null);

/** Within it the marks of [images] in a [MarkedText] open them. */
export function ImageMarks({ turn, images, children }: { turn: string; images: Prompt["images"]; children: ReactNode }) {
  return <MarksContext.Provider value={{ turn, images }}>{children}</MarksContext.Provider>;
}

const MARK = /(\[Image #\d+\])/;

export const hasMark = (text: string) => MARK.test(text);

/** [text] with each mark of an image the prompt has as a link; any other stays text. */
export function MarkedText({ text }: { text: string }) {
  const marks = useContext(MarksContext);
  if (!marks) return text;
  return text.split(MARK).map((part, i) => {
    const index = i % 2 === 1 ? marks.images.indexOf(Number(part.slice("[Image #".length, -1))) : -1;
    return index < 0 ? part : <Mark key={i} turn={marks.turn} item={null} index={index} text={part} name={`Open ${part.slice(1, -1)}`} />;
  });
}

/** The result of [tool] with a link in place of each image. Its text stays the result's own, letter by letter. */
export function ResultText({ turn, tool }: { turn: string; tool: ToolItem }) {
  const parts: ReactNode[] = [];
  let from = 0;
  tool.images.forEach((at, index) => {
    if (at === null) return;
    parts.push(tool.result!.slice(from, at), <ResultImage key={index} turn={turn} tool={tool} index={index} />);
    from = at + RESULT_IMAGE.length;
  });
  return [...parts, tool.result!.slice(from)];
}

/** Links to the images whose place in the result was cut off. */
export function CutImages({ turn, tool }: { turn: string; tool: ToolItem }) {
  return tool.images.map((at, index) => at === null && <ResultImage key={index} turn={turn} tool={tool} index={index} />);
}

function ResultImage({ turn, tool, index }: { turn: string; tool: ToolItem; index: number }) {
  const several = tool.images.length > 1;
  return <Mark turn={turn} item={tool.id} index={index} text={RESULT_IMAGE} name={several ? `Open image ${index + 1} of ${tool.images.length}` : "Open the image"} />;
}

function Mark({ turn, item, index, text, name }: { turn: string; item: string | null; index: number; text: string; name: string }) {
  const { post } = useActions();
  const open = () => post({ type: "openImage", turn, item, index });
  const onKeyDown = (event: KeyboardEvent) => {
    if (event.key === "Enter") open();
  };
  return <a role="link" className="image-mark" tabIndex={0} title={name} aria-label={name} onClick={open} onKeyDown={onKeyDown}>{text}</a>;
}
