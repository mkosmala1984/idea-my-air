# remarks

## Overview

Remarks the user writes at lines of the diff of a turn (`sessionpage`, "Files changed in a turn") and brings to the session
as one message. The gutter, the shortcut, the menu item, the inlays and the text field are the platform's own of code
reviews (module `intellij.platform.collaborationTools.shared`). Behaviour: `docs/internals/session-view.md`, "Remarks on changed lines".

## Interface

- `RemarkViewer.kt`: `takeRemarks(request, project, session, file)` makes a diff request take remarks; `RemarksDiffExtension` (in `plugin.xml`) puts them into its viewer.
- `RemarkedFile.kt`: `RemarkedFile(turn, path, shown, before, after, whole)`: `remark(side, first, last)`, `placeOf(remark)`, `holds`, `has`; `remarkedLines(selected, locate)`. Pure.
- `Remark.kt`: `Remark`, `RemarkSide`, `FileNow` with `fileNow(remark, now)`, `contentSum(text)`, `remarksMessage(remarks, now)`: the message. Pure.
- `Remarks.kt`: `Remarks` (`@Service(APP)`): `of(session)`, `keep`, `delete`, `written`, `move`, `reload`; `RemarkedSession(dir, id)`: `id`, `remarks`, `moveTo(next)`.
- `RemarkStore.kt`: `RemarkStore(dir)`: `read`, `change`.
- `PutRemarks.kt`: `PutRemarks` (`@Service(APP)`): `put(project, session)`, `writes(session)`; `PutRemarksAction` in the diff's toolbar; `remarkCount(count)`.
- `RemarksBar.kt`: `RemarksBar(project, session, parent, showDiff)`, above the message field of a session's view.

## Invariants

- Nothing is sent: the message goes into the field, and the remarks are forgotten only after it is there.
- A line number is given only where the side was the whole file.
- A remark keeps the lines it quotes; a diff that shows other text finds it by them.

## Side Effects

- Reads and writes `~/.my-air/remarks/<session>.json`; a file with a version this build does not know is refused, not overwritten.
- Reads the remarked files when the message is written.

## Verification

- `./gradlew test --tests 'dev.myair.remarks.*'`; the viewers without a screen: `tools/headless-ide/run.sh RemarksScenario <dir>`.
