#!/usr/bin/env bash
# Runs a scenario in a headless IDE with this worktree's build of My Air, for checks while the machine has no screen (runIde then
# ends with "Unable to detect graphics environment"): run.sh <Scenario> <output directory>
#   run.sh RemarksScenario C:/tmp/remarks
# <Scenario>.java beside this script has a static void run(Project), called off the EDT; HeadlessCheck.java has the helpers.
# The output directory gets log.txt, the screenshots, the IDE's config and logs, and a home of its own: the real ~/.my-air and
# ~/.claude are not touched. Editors, diffs and Swing work; JCEF pages, windows, focus and key presses do not exist here.
# Needs `./gradlew prepareSandbox` first, and a JDK 25 or later in JDK (default: the IDE's own runtime).
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd -W)
scenario=$1
mkdir -p "$2"; out=$(cd "$2" && pwd -W)
jbr=$(sed -n 's/^org.gradle.java.installations.paths=//p' "$here/../../gradle.properties" | tr -d '\r')
ide=$(dirname "$jbr")
sandbox=$(ls -d "$here"/../../.intellijPlatform/sandbox/my-air/*/plugins/my-air)
[ "$(echo "$sandbox" | wc -l)" = 1 ] || { echo "expected one sandbox, found: $sandbox" >&2; exit 1; }
rm -rf "$out/classes" "$out/plugins"
mkdir -p "$out/classes" "$out/plugins/check/lib" "$out/home/.claude/sessions" "$out/home/.claude/projects"
cp -r "$sandbox" "$out/plugins/"
python - "$ide" "$out" "$scenario" <<'P'
import glob, json, sys
ide, out, scenario = sys.argv[1:]
launch = json.load(open(ide + "/product-info.json", encoding="utf8"))["launch"][0]
def write(name, args):
    with open(f"{out}/{name}", "w", encoding="utf8") as f:
        f.write("\n".join('"' + a.replace("\\", "/") + '"' for a in args))
own = glob.glob(out + "/plugins/my-air/lib/my-air-*.jar")
write("javac.args", ["-cp", ";".join(glob.glob(ide + "/lib/*.jar") + own)])
settings = {
    "java.awt.headless": "true", "myair.sandbox": "true", "user.home": out + "/home", "idea.trust.all.projects": "true",
    "idea.config.path": out + "/ide/config", "idea.system.path": out + "/ide/system", "idea.log.path": out + "/ide/log", "idea.plugins.path": out + "/plugins",
}
write("java.args", ["-cp", ";".join(f"{ide}/lib/{j}" for j in launch["bootClassPathJarNames"])]
      + [a.replace("%IDE_HOME%", ide) for a in launch["additionalJvmArguments"] if "splash" not in a]
      + ["-Xmx1500m"] + [f"-D{k}={v}" for k, v in settings.items()] + ["com.intellij.idea.Main", "myAirHeadlessCheck", scenario, out])
P
"${JDK:-$jbr}/bin/javac.exe" -nowarn -proc:none -d "$out/classes" "@$out/javac.args" "$here/HeadlessCheck.java" "$here/$scenario.java"
mkdir -p "$out/classes/META-INF" && cp "$here/plugin.xml" "$out/classes/META-INF/"
python -c "import shutil, sys; shutil.make_archive(sys.argv[1] + '/check', 'zip', sys.argv[1] + '/classes'); shutil.move(sys.argv[1] + '/check.zip', sys.argv[1] + '/plugins/check/lib/check.jar')" "$out"
code=0
env $(env | grep -o '^CLAUDE[A-Z_]*' | sed 's/^/-u /') timeout "${LIMIT:-120}" "$jbr/bin/java.exe" "@$out/java.args" > "$out/console.txt" 2>&1 || code=$?
cat "$out/log.txt" || tail -20 "$out/console.txt"
exit $code
