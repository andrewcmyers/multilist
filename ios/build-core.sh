#!/bin/sh
# Xcode's "Build the core" phase: builds the shared Kotlin core as the MultiListCore framework
# for the configuration and platform that Xcode is building, in
# core/build/xcode-frameworks/$CONFIGURATION/$SDK_NAME, where the app links it.
set -e

# Gradle's :ios:build has already built the framework, and passes its location to xcodebuild.
# Running Gradle again from inside that build could deadlock on Gradle's locks.
if [ "$MULTILIST_CORE_BUILT" = YES ]; then exit 0; fi

# Xcode does not run this with the login shell's environment, so find a JDK if none is set.
if [ -z "$JAVA_HOME" ] && [ -x /usr/libexec/java_home ]; then
    JAVA_HOME=$(/usr/libexec/java_home 2>/dev/null) || true
    export JAVA_HOME
fi

cd "$SRCROOT/.."
exec ./gradlew --quiet :core:embedAndSignAppleFrameworkForXcode
