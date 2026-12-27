#!/bin/sh
# Runs Gradle for the Android app with a Java that can build it (this PC: the one inside Unity).
export JAVA_HOME="${ANDROID_JAVA:-D:/Unity3D/Editor/6000.7.0f1/Editor/Data/PlaybackEngines/AndroidPlayer/OpenJDK}"
cd "$(dirname "$0")/../android" && exec ./gradlew "$@"
