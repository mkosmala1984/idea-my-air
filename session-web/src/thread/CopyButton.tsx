import { useEffect, useState } from "react";
import { useActions } from "../actions";

const SHOWN_MS = 1500;

export function CopyButton({ text, label = "Copy" }: { text: string; label?: string }) {
  const { post, announce } = useActions();
  const [copied, setCopied] = useState(false);
  useEffect(() => {
    if (!copied) return;
    const timer = setTimeout(() => setCopied(false), SHOWN_MS);
    return () => clearTimeout(timer);
  }, [copied]);
  const copy = () => {
    post({ type: "copy", text });
    announce("Copied");
    setCopied(true);
  };
  return <button type="button" onClick={copy}>{copied ? "Copied" : label}</button>;
}
