#!/usr/bin/env bash
# Builds the course's bundled calculator example (pom.xml, EvalMain.java, DemoCalculator.java,
# EvalTrace.java, ModelMessageBridge.java from KUMA-Java) and copies it into course-demo as
# my-agent.jar, for the Stage 3 step "run the bundled example" (section 3 of the instructions).
#
#   kuma-eval/build_bundled_example.sh <folder to search for the course files> <path to course-demo>
#
# The course files may be loose (not in a Maven folder layout), so they are copied into a temporary
# Maven project and built there. Afterwards, put SmartPlate back with kuma-eval/prepare.sh <course-demo>.
set -euo pipefail

ROOT="${1:?give a folder that contains the course files (pom.xml and EvalMain.java), e.g. \$HOME/YorkU}"
DEMO="${2:?give the path to KUMA-Java/course-demo}"
[ -f "$DEMO/Dockerfile" ] || { echo "No Dockerfile in $DEMO: is this course-demo?" >&2; exit 1; }

find_one() {
    find "$ROOT" -name "$1" -not -path "*/target/*" -not -path "*EECS-3311-AI-Smart-Recipe*" 2>/dev/null | head -1
}

POM=""
while IFS= read -r candidate; do
    if grep -q "<artifactId>kuma-course-eval</artifactId>" "$candidate"; then POM="$candidate"; break; fi
done < <(find "$ROOT" -name pom.xml -not -path "*/target/*" -not -path "*EECS-3311-AI-Smart-Recipe*" 2>/dev/null)
[ -n "$POM" ] || { echo "The course pom.xml (artifactId kuma-course-eval) was not found under $ROOT" >&2; exit 1; }
echo "Course pom.xml: $POM"

WORK="$(mktemp -d)"
trap 'rm -rf "$WORK"' EXIT
mkdir -p "$WORK/src/main/java"
cp "$POM" "$WORK/pom.xml"
for name in EvalMain DemoCalculator EvalTrace ModelMessageBridge; do
    # prefer the file next to the pom (or in its src/main/java), else any copy under ROOT
    file="$(find "$(dirname "$POM")" -name "$name.java" -not -path "*/target/*" 2>/dev/null | head -1)"
    [ -n "$file" ] || file="$(find_one "$name.java")"
    [ -n "$file" ] || { echo "$name.java was not found under $ROOT" >&2; exit 1; }
    echo "  $name.java: $file"
    cp "$file" "$WORK/src/main/java/$name.java"
done

(cd "$WORK" && mvn -q -DskipTests package)
unzip -p "$WORK/target/my-agent.jar" META-INF/MANIFEST.MF | grep -q "Main-Class: EvalMain" \
    || { echo "The built jar does not start EvalMain" >&2; exit 1; }
cp "$WORK/target/my-agent.jar" "$DEMO/my-agent.jar"
echo "Copied the bundled calculator example to $DEMO/my-agent.jar (Main-Class: EvalMain)."
echo "When done, restore SmartPlate with: kuma-eval/prepare.sh \"$DEMO\""
