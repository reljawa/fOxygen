#!/usr/bin/env bash
# Run from a checkout with the API submodule. Uses an installed Kotlin
# compiler, or the Kotlin jars already downloaded by a Gradle build.
set -eu
cd "$(dirname "$0")/.."
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
jars="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
jar_path() { find "$jars" -name "$1.jar" -print -quit; }
coroutines=${COROUTINES_JAR:-$(jar_path kotlinx-coroutines-core-jvm-1.9.0)}
test -f "$coroutines" || { echo "Set COROUTINES_JAR to kotlinx-coroutines-core-jvm.jar" >&2; exit 1; }
ui=manager/src/main/java/frb/axeron/manager/ui
src=(tools/motion/*.kt "$ui/component/BannerWork.kt" server/src/main/java/frb/axeron/server/PluginAssets.kt
     "$ui/util/UidFlags.kt" "$ui/util/TerminalBuffer.kt" "$ui/navigation/PillMotion.kt"
     api/api/src/main/java/frb/axeron/api/utils/AnsiFilter.kt)
if command -v kotlinc >/dev/null; then
    kotlinc -cp "$coroutines" -include-runtime -d "$work/test.jar" "${src[@]}"
    cp=$coroutines
else
    cp="$(jar_path kotlin-stdlib-2.3.21):$coroutines"
    compiler="$cp:$(jar_path kotlin-compiler-embeddable-2.3.21):$(jar_path kotlin-reflect-1.6.10):$(jar_path kotlin-script-runtime-2.3.21):$(jar_path annotations-13.0)"
    java -Xmx512m -cp "$compiler" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
        -no-stdlib -no-reflect -cp "$cp" -d "$work/test.jar" "${src[@]}"
fi
java -cp "$work/test.jar:$cp" motion.RegressionKt
