#!/usr/bin/env bash
# Drives the sandbox IDE started by `gradlew runIde` in this worktree: ui.sh <command> [name=value ...]
#   ui.sh windows                          the shown windows with their numbers; without w=<number> a command takes the newest
#   ui.sh tree                             the texts of a window with their places
#   ui.sh click text='Pause'               also nth=1, button=right, count=2, drag=40 (pixels to the right), dragDown=40, or x=.. y=..
#   ui.sh hover x=530 y=300                the mouse over a place, which what shows only under it needs
#   ui.sh tip text='5h'                   the tooltip of what click would click
#   ui.sh set nth=0 value='My project'     a text field, combo box or spinner, counted from 0
#   ui.sh say session=<id> text='Fix it'   a prompt to a session open in a tab; without text it presses Enter there, or keys=down+enter
#   ui.sh folder kind=Plan id=<folder id>    opens the tab of a plan, Review, Canvas or Bot folder
#   ui.sh js code='document.title'   an expression in the shown thread's page, its value written into idea.log; nth=1 for the second view shown
#   ui.sh cost seconds=5                   processor time of the event thread and the IDE, and how long events waited
#   ui.sh type text='hello'                into what has the focus
#   ui.sh key key=ESCAPE                   also mods=alt (ctrl, shift, joined by +)
#   ui.sh wheel x=600 y=400 turns=-1 mods=ctrl    the mouse wheel over a place of the window, up below 0
#   ui.sh drop file=C:/tmp/a.png           a file dropped on text field nth=0, without the mouse or the clipboard
#   ui.sh drop file=C:/tmp/a.txt as=text   the text of the file, as a paste would bring it
#   ui.sh action id=dev.myair.TrySessionInput    an action by its id
#   ui.sh edit file=C:/tmp/A.kt lines=10-12   a file (or jar:// address) in a code editor with these lines selected, none without lines
#   ui.sh size width=600 height=700        resizes a window
#   ui.sh theme name=Light                 switches the theme; an unknown name lists them
#   ui.sh shot file=C:/tmp/a.png
#   ui.sh load                             puts a changed SandboxUi.java into the running IDE; the first command does it by itself
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
# Without the drive: the IDE writes it in another way.
worktree=$(cd "$here/../.." && pwd | sed 's|^/[a-zA-Z]/|/|')
# Sandboxes of other worktrees may run at the same time, each with a port of its own.
port=${SANDBOX_UI_PORT:-$((64000 + $(echo "$worktree" | cksum | cut -d' ' -f1) % 1000))}
command=$1; shift

load() {
  local jbr out pid jar config
  # Properties are printed with escaped backslashes and colons: compare the letters only.
  config="$(cd "$here/../.." && pwd -W | tr -d '/\\:').intellijPlatformsandbox"
  jbr=$(sed -n 's/^org.gradle.java.installations.paths=//p' "$here/../../gradle.properties" | tr -d '\r')
  pid=$("$jbr/bin/jcmd.exe" -l | tr -d '\r' | grep 'com.intellij.idea.Main' | while read -r id _; do
    "$jbr/bin/jcmd.exe" "$id" VM.system_properties | tr -d '/\\:' | grep '^idea.config.path=.*config_runIde' | grep -qF "=$config" && echo "$id" || true
  done)
  [ "$(echo "$pid" | grep -c .)" = 1 ] || { echo "expected one sandbox IDE of this checkout, found: ${pid:-none}" >&2; exit 1; }
  out="$here/../../build/sandbox-ui"
  jar="driver-$(date +%s).jar"
  mkdir -p "$out"
  "$jbr/bin/javac.exe" -d "$out" "$here/SandboxUi.java"
  # The IDE's runtime has no jar tool.
  (cd "$out" && python -c "
import glob, sys, zipfile
with zipfile.ZipFile(sys.argv[1], 'w') as z:
    z.writestr('META-INF/MANIFEST.MF', 'Manifest-Version: 1.0\nAgent-Class: SandboxUi\$Agent\n\n')
    for f in glob.glob('SandboxUi*.class'): z.write(f)" "$jar")
  jar="$(cd "$out" && pwd -W)/$jar"
  "$jbr/bin/jcmd.exe" "$pid" JVMTI.agent_load "$jar" "\"$port=$jar\"" >&2
}

if [ "$command" = load ]; then load; exit; fi
curl -s -o /dev/null -H "X-Sandbox-Ui: 1" "http://127.0.0.1:$port/windows" || load
args=()
for a in "$@"; do args+=(--data-urlencode "$a"); done
# A value starting with / is text, not a path to turn into a Windows one.
MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL="*" curl -s -G -H "X-Sandbox-Ui: 1" "http://127.0.0.1:$port/$command" "${args[@]}"
