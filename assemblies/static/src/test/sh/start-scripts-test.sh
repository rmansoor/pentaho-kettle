#!/bin/sh
# Tests carte.sh, kitchen.sh, pan.sh, import.sh and spoon.sh with a stand-in for Java that records how it was started
# (CWDI-239, CWDI-242). Needs no build and no Java. Runs on macOS and on Linux, with any POSIX shell:
#
#   sh start-scripts-test.sh                 checks these scripts
#   sh start-scripts-test.sh <older-dir>     and that they start Java exactly as the ones in <older-dir> do
#
# SCRIPT_SHELL=<shell> runs the scripts with that shell instead of the one in their first line.

HERE=$(cd "$(dirname "$0")" && pwd)
NEW="$HERE/../../main/resources-filtered"
OLD="$1"
ALL="spoon pan kitchen import carte"
case "$(uname -s) $(uname -m)" in
  "Linux aarch64"|"Linux arm64")
    ALL="pan kitchen import carte" # no Spoon here; and older scripts refuse to start anything
    [ -z "$OLD" ] || echo "Not comparing with $OLD: scripts from before CWDI-242 don't run on ARM"
    OLD="" ;;
esac

WORK=$(mktemp -d) || exit 1
WORK=$(cd "$WORK" && pwd -P)
trap 'rm -rf "$WORK"' EXIT
FAILED=0
CHECKS=0

ok() { # ok <description> <command...>
  CHECKS=$((CHECKS + 1))
  what="$1"; shift
  if ! "$@"; then
    FAILED=$((FAILED + 1))
    echo "FAILED: $what"
  fi
}

install() { # install <from> <to>
  mkdir -p "$2/launcher"
  for s in spoon carte pan kitchen import set-pentaho-env; do
    cp "$1/$s.sh" "$2/"
    chmod +x "$2/$s.sh"
  done
  : > "$2/launcher/launcher.jar"
}

# The stand-in: says it is Java 21; otherwise records its arguments, directory, environment and process id.
mkdir -p "$WORK/bin" "$WORK/elsewhere"
cat > "$WORK/bin/java" <<'JAVA'
#!/bin/sh
case "$1" in -version) echo 'openjdk version "21.0.5" 64-Bit' >&2; exit 0 ;; esac
echo "$$" > "$REC.pid"
{
  for a in "$@"; do echo "arg <$a>"; done
  echo "dir $(pwd -P)"
  env | grep -vE '^(_|PWD|OLDPWD|SHLVL|REC)=' | sort
} > "$REC"
echo "to stdout"
echo ""
echo "(java:1): Gtk-WARNING **: noise"
echo "to stderr" >&2
if [ -n "$FAKE_WAIT" ]; then
  trap 'echo "SIGTERM" > "$REC.signal"; exit 143' TERM
  : > "$REC.ready"
  n=0
  while [ $n -lt 100 ]; do sleep 0.1; n=$((n + 1)); done
fi
exit "${FAKE_EXIT:-0}"
JAVA
chmod +x "$WORK/bin/java"

# Lets a test pretend to be on another system.
mkdir -p "$WORK/fake"
cat > "$WORK/fake/uname" <<'UNAME'
#!/bin/sh
case "$1" in -m) echo "$FAKE_ARCH" ;; *) echo "$FAKE_OS" ;; esac
UNAME
chmod +x "$WORK/fake/uname"

# run <dir> <script> <record> <args...>: prints nothing; leaves <record>, .out, .err and .code
run() {
  dir="$1"; script="$2"; rec="$3"; shift 3
  ( cd "$WORK/elsewhere" && PENTAHO_JAVA_HOME= JAVA_HOME= JRE_HOME= PENTAHO_JAVA="$WORK/bin/java" SKIP_WEBKITGTK_CHECK=1 \
      REC="$rec" $SCRIPT_SHELL "$dir/$script.sh" "$@" > "$rec.out" 2> "$rec.err" )
  echo $? > "$rec.code"
}

same() { # same <a> <b>, whatever directory the scripts are in
  sed "s#$WORK/old#DIR#g" "$1" > "$WORK/a"
  sed "s#$WORK/new#DIR#g" "$2" > "$WORK/b"
  diff "$WORK/a" "$WORK/b"
}

install "$NEW" "$WORK/new"
unset PENTAHO_DI_EXEC_JAVA FILTER_GTK_WARNINGS FAKE_WAIT OPT

# --- 1. Exit codes and arguments, for every script
for script in $ALL; do
  for code in 0 1 7; do
    for filter in "" 1; do
      name="$script, exit $code${filter:+, FILTER_GTK_WARNINGS}"
      FAKE_EXIT=$code; export FAKE_EXIT
      FILTER_GTK_WARNINGS=$filter; export FILTER_GTK_WARNINGS
      run "$WORK/new" $script "$WORK/n" "-file=/etl/my job.kjb" "-param:A=it's \"quoted\" \$HOME *" ""
      ok "$name: the exit code is Java's" [ "$(cat "$WORK/n.code")" = $code ]
      ok "$name: an argument with spaces, quotes and a star arrives whole" \
        grep -qF "arg <-param:A=it's \"quoted\" \$HOME *>" "$WORK/n"
      ok "$name: the switch isn't passed on to Java" sh -c "! grep -q '^PENTAHO_DI_EXEC_JAVA=' '$WORK/n'"
      if [ -n "$OLD" ]; then
        [ -d "$WORK/old" ] || install "$OLD" "$WORK/old"
        run "$WORK/old" $script "$WORK/o" "-file=/etl/my job.kjb" "-param:A=it's \"quoted\" \$HOME *" ""
        ok "$name: Java is started as before" same "$WORK/o" "$WORK/n"
        ok "$name: same exit code as before" same "$WORK/o.code" "$WORK/n.code"
        if [ $script != carte ] || [ -z "$filter" ]; then # the filter no longer applies to Carte
          ok "$name: same output as before" same "$WORK/o.out" "$WORK/n.out"
          ok "$name: same errors as before" same "$WORK/o.err" "$WORK/n.err"
        fi
      fi
    done
  done
done
unset FAKE_EXIT FILTER_GTK_WARNINGS

# --- 2. SIGTERM sent to the script only
stop() { # stop <script> <args...>: starts it, sends the script SIGTERM, and says in $HEARD whether Java got it
  script="$1"; shift
  rm -f "$WORK/s" "$WORK"/s.*
  ( cd "$WORK/elsewhere" && PENTAHO_JAVA_HOME= JAVA_HOME= JRE_HOME= PENTAHO_JAVA="$WORK/bin/java" SKIP_WEBKITGTK_CHECK=1 \
      FAKE_WAIT=1 REC="$WORK/s" exec $SCRIPT_SHELL "$WORK/new/$script.sh" "$@" > /dev/null 2>&1 ) &
  script_pid=$!
  n=0
  while [ ! -f "$WORK/s.ready" ] && [ $n -lt 150 ]; do sleep 0.1; n=$((n + 1)); done
  java_pid=$(cat "$WORK/s.pid")
  kill -TERM $script_pid
  wait $script_pid 2> /dev/null
  CODE=$?
  sleep 0.5
  HEARD=$(cat "$WORK/s.signal" 2> /dev/null)
  [ "$java_pid" = "$script_pid" ] || kill -KILL "$java_pid" 2> /dev/null
}

stop carte
ok "carte: Java runs in the script's own process" [ "$java_pid" = "$script_pid" ]
ok "carte: Java gets the script's SIGTERM" [ "$HEARD" = "SIGTERM" ]
ok "carte: the exit code is Java's" [ $CODE = 143 ]

stop kitchen
ok "kitchen: Java runs as a child, as ever" [ "$java_pid" != "$script_pid" ]

# The switch set by hand, as the comment in spoon.sh describes
PENTAHO_DI_EXEC_JAVA=Y; export PENTAHO_DI_EXEC_JAVA
stop spoon -main org.pentaho.di.kitchen.Kitchen
ok "spoon.sh -main Kitchen with the switch: Java gets the script's SIGTERM" [ "$HEARD" = "SIGTERM" ]
FAKE_EXIT=7; export FAKE_EXIT
run "$WORK/new" kitchen "$WORK/n" -file=x.kjb
ok "kitchen.sh with the switch inherited: the exit code is still Java's" [ "$(cat "$WORK/n.code")" = 7 ]
unset FAKE_EXIT
PENTAHO_DI_EXEC_JAVA=no
stop spoon -main org.pentaho.di.kitchen.Kitchen
ok "any other value: Java runs as a child" [ "$java_pid" != "$script_pid" ]
unset PENTAHO_DI_EXEC_JAVA

# --- 3. Other systems: a refusal is a failure, so nobody takes a run that never started for a good one
REAL_PATH="$PATH"
on() { # on <system> <processor> <script> <args...>
  FAKE_OS="$1"; FAKE_ARCH="$2"; export FAKE_OS FAKE_ARCH; shift 2
  PATH="$WORK/fake:$REAL_PATH"; script="$1"; shift
  rm -f "$WORK/n"
  run "$WORK/new" "$script" "$WORK/n" "$@"
  PATH="$REAL_PATH"; CODE=$(cat "$WORK/n.code")
}

for script in pan kitchen import carte; do
  FAKE_EXIT=7; export FAKE_EXIT
  on Linux aarch64 $script -file=x
  ok "$script on Linux on ARM: Java starts, and the exit code is Java's" [ "$CODE" = 7 ]
  ok "$script on Linux on ARM: its own library folder" grep -q 'libswt/linux/aarch64/>' "$WORK/n"
done
unset FAKE_EXIT
on Linux aarch64 spoon
ok "spoon on Linux on ARM: refuses with a failure" [ "$CODE" = 1 ]
ok "spoon on Linux on ARM: Java isn't started" [ ! -f "$WORK/n" ]

while read -r system processor; do
  on "$system" "$processor" kitchen -file=x.kjb
  ok "$system on $processor: refuses with a failure" [ "$CODE" = 1 ]
  ok "$system on $processor: Java isn't started" [ ! -f "$WORK/n" ]
done <<'SYSTEMS'
Linux riscv64
Darwin riscv64
AIX riscv64
FreeBSD x86_64
FreeBSD ppc
FreeBSD riscv64
Plan9 x86_64
SYSTEMS

echo "$CHECKS checks on $(uname -s)${SCRIPT_SHELL:+ with $SCRIPT_SHELL}, $FAILED failed"
[ $FAILED = 0 ]
