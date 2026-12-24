// Where a link of an answer may lead. The page itself never follows one: it asks the plugin.
import type { PageMessage } from "../protocol";

/** The message that opens [url], or null when it is neither http(s) nor a path of this machine. */
export function linkMessage(url: string): PageMessage | null {
  if (/^https?:\/\//i.test(url)) return URL.canParse(url) ? { type: "openUrl", url } : null;
  // A network path would make Windows log in to the host it names; neither a drive letter nor the name in "Main.kt:12" is a scheme.
  const scheme = /^[a-z][a-z\d+.-]*:/i.test(url) && !/^[a-z]:[\\/]/i.test(url) && !/^[\w-]+(\.[\w-]+)+:\d+([:-]\d+)?$/.test(url);
  if (scheme || /^[\\/]{2}/.test(url)) return null;
  const match = /^([^#?]+?)(?:#L(\d+)(?:-L?\d+)?|:(\d+)(?::\d+|-\d+)?)?$/.exec(decoded(url));
  if (!match || /^[\\/]{2}/.test(match[1])) return null;
  const line = match[2] ?? match[3];
  return { type: "openFile", path: match[1], line: line === undefined ? null : Number(line) };
}

function decoded(url: string): string {
  try {
    return decodeURI(url);
  } catch {
    return url; // a path with a bare % in its name
  }
}
