#!/bin/sh
# Usage: ./build.sh [test|demo]   (needs JDK 17+)
set -e
rm -rf out && mkdir out
javac -encoding UTF-8 -d out $(find src -name '*.java')
case "$1" in
  test) java -Dfile.encoding=UTF-8 -cp out com.notify.NotificationServiceTest ;;
  demo) java -Dstdout.encoding=UTF-8 -cp out com.notify.Main ;;
  *) echo "Compiled. Run: ./build.sh test | ./build.sh demo" ;;
esac
