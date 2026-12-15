#!/usr/bin/env bash
# Builds SmartPlate and copies what the course runner needs into the course-demo folder:
#   my-agent.jar   (java -jar my-agent.jar --eval-session)
#   requirement.md (the KUMA agent profile)
# Usage, from the project folder:  kuma-eval/prepare.sh /path/to/KUMA-Java/course-demo
set -euo pipefail
demo="${1:?give the path to KUMA-Java/course-demo}"
here="$(cd "$(dirname "$0")/.." && pwd)"
(cd "$here" && mvn -q package -DskipTests)
cp "$here/target/smartplate-1.0.0.jar" "$demo/my-agent.jar"
cp "$here/kuma-eval/requirement.md" "$demo/requirement.md"
echo "Copied my-agent.jar and requirement.md to $demo"
echo "Quick protocol check (offline Mock AI):"
printf '%s\n' '{"id":"1","input":"Plan 5 vegetarian dinners","otlp":{}}' \
  | SMARTPLATE_AI_PROVIDER=mock java -jar "$demo/my-agent.jar" --eval-session 2>/dev/null | head -c 200
echo
