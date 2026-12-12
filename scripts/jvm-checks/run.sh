#!/usr/bin/env bash
# Compiles the real overlay helpers against a stub RectF and runs the assertions.
set -euo pipefail
cd "$(dirname "$0")"

REPO=$(cd ../.. && pwd)
CACHE=$HOME/.gradle/caches/modules-2/files-2.1
KC=$CACHE/org.jetbrains.kotlin/kotlin-compiler-embeddable/2.1.10/ee3e5c806617c52ce167bdf96933efef9593853e/kotlin-compiler-embeddable-2.1.10.jar
SL=$CACHE/org.jetbrains.kotlin/kotlin-stdlib/2.1.10/d3028429e7151d7a7c1a0d63a4f60eac86a87b91/kotlin-stdlib-2.1.10.jar
CO=$CACHE/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.10.2/4a9f78ef49483748e2c129f3d124b8fa249dafbf/kotlinx-coroutines-core-jvm-1.10.2.jar
TR=$CACHE/org.jetbrains.intellij.deps/trove4j/1.0.20200330/3afb14d5f9ceb459d724e907a21145e8ff394f02/trove4j-1.0.20200330.jar
AN=$CACHE/org.jetbrains/annotations/23.0.0/8cc20c07506ec18e0834947b84a864bfc094484e/annotations-23.0.0.jar

rm -rf out && mkdir -p out
JAVA=$HOME/jdks/jdk-21.0.13.1+2/Contents/Home/bin/java
"$JAVA" -cp "$KC:$SL:$CO:$TR:$AN" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
  -no-stdlib -classpath "$SL" -d out \
  stubs/android/graphics/RectF.kt \
  stubs/com/pinyinpeek/translation/Annotated.kt \
  "$REPO/app/src/main/java/com/pinyinpeek/camera/AnnotationStabilizer.kt" \
  "$REPO/app/src/main/java/com/pinyinpeek/camera/LabelGeometry.kt" \
  "$REPO/app/src/main/java/com/pinyinpeek/camera/SourcePin.kt" \
  "$REPO/app/src/main/java/com/pinyinpeek/translation/TranslationMemory.kt" \
  "$REPO/app/src/main/java/com/pinyinpeek/floating/Zones.kt" \
  "$REPO/app/src/main/java/com/pinyinpeek/floating/LiveAreas.kt" \
  "$REPO/app/src/main/java/com/pinyinpeek/floating/Picture.kt" \
  "$REPO/app/src/main/java/com/pinyinpeek/floating/Scroll.kt" \
  LiveChecks.kt Assertions.kt
"$JAVA" -cp "out:$SL" AssertionsKt
