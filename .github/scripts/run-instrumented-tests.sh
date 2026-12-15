#!/usr/bin/env bash

# The emulator action runs each line of its script input in a separate shell.
gradle_exit=0
./gradlew connectedDebugAndroidTest --continue || gradle_exit=$?

# Stop crashpad_handler so emulator shutdown does not hang. Its name is too
# long for pkill without -f. The character class avoids matching our shell.
pkill -f '[c]rashpad_handler' || true
sleep 3
pkill -f -SIGKILL '[c]rashpad_handler' || true

exit "$gradle_exit"
