#!/bin/sh
# Fake Core tool used by ProcessRunnerTest: spawns a long-lived descendant, records
# its pid in the file named by the first argument, then waits. A correct
# ProcessRunner kills both this process and the descendant on timeout.
sleep 300 &
child=$!
echo "$child" > "$1"
wait "$child"