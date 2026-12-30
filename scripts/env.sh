#!/usr/bin/env bash
export ANDROID_DEV_ROOT="/run/media/aditya/New Volume/android-dev"
export JAVA_HOME="$ANDROID_DEV_ROOT/jdk/current"
export ANDROID_HOME="$ANDROID_DEV_ROOT/sdk"
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export GRADLE_HOME="$ANDROID_DEV_ROOT/gradle/current"
export GRADLE_USER_HOME="$ANDROID_DEV_ROOT/gradle-home"
export PATH="$JAVA_HOME/bin:$GRADLE_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$HOME/.local/android-platform-tools:$PATH"
