// The images of a prompt, which the plugin opens in the IDE: over the prompt their count, in its text claude's marks of them.
import { createContext, useContext, type KeyboardEvent, type ReactNode } from "react";
import { useActions } from "../actions";
import type { Prompt } from "../protocol";
import { useFold } from "./folds";

/** "1 image" opens it; the count of several shows a number for each beside it, on the same line. */
export function ImageCount({ turn, images }: { turn: string; images: Prompt["images"] }) {
  const { post } = useActions();
  const [open, toggle] = useFold(`${turn}/images`);
  if (images.length === 1) return <button type="button" className="images" aria-label="Open the image of this prompt" onClick={() => post({ type: "openImage", turn, index: 0 })}>1 image</button>;
  // The numbers of the marks when all have one, or two kinds of numbers would stand side by side.
  const marked = images.every((number) => number !== null);
  return (
    <>
      {open && (
        <span className="choice" role="group" aria-label="Images of this prompt">
          {images.map((number, index) => (
            <button key={index} type="button" className="images" aria-label={`Open image ${marked ? `#${number}` : `${index + 1} of ${images.length}`}`} onClick={() => post({ type: "openImage", turn, index })}>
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
    return index < 0 ? part : <Mark key={i} turn={marks.turn} index={index} text={part} />;
  });
}

function Mark({ turn, index, text }: { turn: string; index: number; text: string }) {
  const { post } = useActions();
  const open = () => post({ type: "openImage", turn, index });
  const onKeyDown = (event: KeyboardEvent) => {
    if (event.key === "Enter") open();
  };
  return <a role="link" className="image-mark" tabIndex={0} title="Open the image" aria-label={`Open ${text.slice(1, -1)}`} onClick={open} onKeyDown={onKeyDown}>{text}</a>;
}
