#!/usr/bin/env bash
# Builds Hermes Go APKs. Every APK that goes onto a phone or emulator comes from
# here, dev and release alike: each build gets a fresh versionCode (the build
# minute, see tooling/build_number.py), so it installs over the previous one and
# the system refreshes what it cached for the old build (icons included).
#
#   tooling/build-apk.sh                       release, arm64 (phone)
#   tooling/build-apk.sh -f x64                release, x64 (emulator)
#   tooling/build-apk.sh -f all                both flavors with one build number (local testing only)
#   tooling/build-apk.sh --debug -f x64 -t lib/main.dart
#   tooling/build-apk.sh --dry-run -f all      print the commands, build nothing
#   tooling/build-apk.sh -- --dart-define=K=V  extra flags for `flutter build apk`
#
# Before any arm64 APK, tooling/prepare_runtime.py rebuilds bridge/dist/bridge.cjs
# from current bridge/src and ensures runtime/out matches it; stale runtime/out is
# never reused silently. Both direct Flutter builds and CI go through the same step.
#
#   -f, --flavor arm64|x64|all       default arm64
#   --release | --debug | --profile  default --release
#   -t, --target FILE                Dart entry point, relative to app/
#   -n, --build-number N             use 2..2100000000 instead of the build minute (never lower than installed)
#   --build-name X.Y.Z               version name instead of app/pubspec.yaml's
#   --keep-daemon                    leave the Gradle daemon running afterwards
#   --dry-run                        print what would run
#
# The version name comes from app/pubspec.yaml; its `+N` is only a placeholder.
# This script takes no machine locks; callers add their own.
set -euo pipefail

ROOT=$(CDPATH= cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
APP="$ROOT/app"
OUT="$APP/build/app/outputs/flutter-apk"

usage() { sed -n '2,24p' "${BASH_SOURCE[0]}" | sed 's/^# \{0,1\}//'; }
die() { echo "build-apk: $*" >&2; exit 1; }

# Python command: honor HERMES_PYTHON, default to python on Windows shells
# (the "python3" alias there can be the Microsoft Store stub) and python3 elsewhere.
case $(uname -s 2>/dev/null || true) in
  MINGW* | MSYS* | CYGWIN* | Windows_NT) default_python=python ;;
  *) default_python=python3 ;;
esac
python=${HERMES_PYTHON:-$default_python}
if ! command -v "$python" >/dev/null 2>&1; then
  if [[ $python == python3 ]] && command -v python >/dev/null 2>&1; then
    python=python
  elif [[ $python == python ]] && command -v python3 >/dev/null 2>&1; then
    python=python3
  elif [[ $python == "$default_python" ]]; then
    die "Python 3 is required (set HERMES_PYTHON or put python3/python on PATH)"
  else
    die "cannot execute Python ($python): set HERMES_PYTHON to a Python 3 interpreter"
  fi
fi

flavor=arm64 mode=release target='' code='' name='' dry=0 keep_daemon=0
extra=()
while (($#)); do
  case "$1" in
    -f | --flavor) flavor=${2:?--flavor needs a value}; shift 2 ;;
    --flavor=*) flavor=${1#*=}; shift ;;
    --release | --debug | --profile) mode=${1#--}; shift ;;
    -t | --target) target=${2:?--target needs a file}; shift 2 ;;
    --target=*) target=${1#*=}; shift ;;
    -n | --build-number) code=${2:?--build-number needs a number}; shift 2 ;;
    --build-number=*) code=${1#*=}; shift ;;
    --build-name) name=${2:?--build-name needs a version}; shift 2 ;;
    --build-name=*) name=${1#*=}; shift ;;
    --keep-daemon) keep_daemon=1; shift ;;
    --dry-run) dry=1; shift ;;
    -h | --help) usage; exit 0 ;;
    --) shift; extra=("$@"); break ;;
    *) usage >&2; die "unknown option: $1" ;;
  esac
done

case "$flavor" in
  arm64 | x64) flavors=("$flavor") ;;
  all) flavors=(arm64 x64) ;;
  *) die "flavor is arm64, x64 or all: $flavor" ;;
esac
for arg in "${extra[@]}"; do
  case "$arg" in
    --build-number* | --build-name* | --flavor* | --target-platform* | \
    --release | --debug | --profile | --release=* | --debug=* | --profile=* | \
    --no-release | --no-debug | --no-profile)
      die "$arg is set by this script; use its own options" ;;
    --split-per-abi) die "--split-per-abi adds an ABI offset to versionCode; flavors already split by ABI" ;;
  esac
done

# Version name: pubspec's `version:` without the `+N` placeholder.
if [[ -z $name ]]; then
  name=$(sed -n 's/^version:[[:space:]]*\([^+[:space:]]*\).*/\1/p' "$APP/pubspec.yaml")
fi
[[ $name =~ ^[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.-]+)?$ ]] || die "not a version name: '$name'"

# Build number: the build minute unless given.
if [[ -z $code ]]; then
  code=$("$python" "$ROOT/tooling/build_number.py")
else
  [[ $code =~ ^[0-9]+$ ]] || die "build number is a positive integer: $code"
  "$python" "$ROOT/tooling/build_number.py" --check "$code" || exit 1
  code=$((10#$code))
  # Gradle treats 1 as pubspec's placeholder and replaces it with the build minute.
  ((code != 1)) || die "build number 1 is reserved for the pubspec placeholder; omit --build-number for automatic numbering"
fi
when=$("$python" "$ROOT/tooling/build_number.py" --decode "$code" 2>/dev/null || echo "custom")

platform_of() { case "$1" in arm64) echo android-arm64 ;; x64) echo android-x64 ;; esac; }

needs_runtime=0
for f in "${flavors[@]}"; do [[ $f == arm64 ]] && needs_runtime=1; done
prepare_cmd=("$python" "$ROOT/tooling/prepare_runtime.py" --abi arm64-v8a)

commands=()
for f in "${flavors[@]}"; do
  cmd=(flutter build apk "--$mode" --flavor "$f" --target-platform "$(platform_of "$f")"
    --build-name "$name" --build-number "$code" "--dart-define=HERMES_APP_VERSION=$name+$code")
  [[ -n $target ]] && cmd+=(-t "$target")
  cmd+=("${extra[@]}")
  commands+=("$(printf '%q ' "${cmd[@]}")")
done

echo "Hermes Go $name ($code, $when) · $mode · ${flavors[*]}"
if ((dry)); then
  ((needs_runtime)) && echo "(cd $ROOT && $(printf '%q ' "${prepare_cmd[@]}"))"
  for c in "${commands[@]}"; do echo "(cd app && ${c% })"; done
  ((keep_daemon)) || echo "(cd app/android && ./gradlew --stop)"
  exit 0
fi

# Toolchain: use what's on PATH; the gitignored tooling/env.sh is the fallback.
if ! command -v flutter >/dev/null 2>&1; then
  [[ -f $ROOT/tooling/env.sh ]] && source "$ROOT/tooling/env.sh"
  command -v flutter >/dev/null 2>&1 || die "flutter is not on PATH"
fi

stop_daemon() {
  ((keep_daemon)) && return 0
  (cd "$APP/android" && ./gradlew --stop -q >/dev/null 2>&1) || true
}
trap stop_daemon EXIT

# ARM64 APKs embed the headless runtime: build the bridge from current src and
# make sure runtime/out was generated from that bridge before Flutter/Gradle runs.
if ((needs_runtime)); then
  command -v "$python" >/dev/null 2>&1 || die "$python is required to prepare the headless runtime"
  echo "→ preparing headless runtime (bridge/src -> bridge/dist -> runtime/out)"
  (cd "$ROOT" && "${prepare_cmd[@]}") || die "headless runtime preparation failed"
fi

# aapt2 to read back what was built (optional).
aapt2=$(command -v aapt2 || true)
if [[ -z $aapt2 ]]; then
  sdk=${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}
  [[ -n $sdk ]] || sdk=$(sed -n 's/^sdk\.dir=//p' "$APP/android/local.properties" 2>/dev/null || true)
  aapt2=$(ls -1d "$sdk"/build-tools/*/aapt2{,.exe} 2>/dev/null | sort -V | tail -n 1 || true)
fi
[[ -n $aapt2 ]] || echo "build-apk: aapt2 not found; the APKs' versionCode won't be read back" >&2

built=()
for i in "${!flavors[@]}"; do
  f=${flavors[$i]}
  echo "→ ${commands[$i]% }"
  (cd "$APP" && eval "${commands[$i]}")
  apk="$OUT/app-$f-$mode.apk"
  [[ -f $apk ]] || die "$f: no APK at $apk"
  if [[ -n $aapt2 ]]; then
    badge=$("$aapt2" dump badging "$apk" 2>/dev/null | sed -n '/^package:/p' || true)
    [[ $badge == *"versionCode='$code'"* && $badge == *"versionName='$name'"* ]] ||
      die "$f: APK says ${badge:-nothing}; expected versionName '$name' versionCode '$code'"
  fi
  built+=("$apk")
done

echo
echo "Hermes Go $name ($code, $when)"
for apk in "${built[@]}"; do echo "  ${apk#"$ROOT/"}"; done
