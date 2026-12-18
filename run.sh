#!/bin/bash

usage () {
    echo "usage: $0 -t clang|infer|cppcheck|codeql -p axtls|toybox|busybox|varbugs [-s product|transformation] [-n samples] [-j jobs] [-o outdir]" >&2
  exit 2
}

TOOL="" PROGRAM="" STRATEGY=product SAMPLES=100 JOBS="" OUT="results"

while getopts "t:p:s:n:j:o:" opt; do
  case $opt in
    t) TOOL=$OPTARG ;;
    p) PROGRAM=$OPTARG ;;
    s) STRATEGY=$OPTARG ;;
    n) SAMPLES=$OPTARG ;;
    j) JOBS=$OPTARG ;;
    o) OUT=$OPTARG ;;
    *) usage ;;
  esac
done
case $TOOL in clang|infer|cppcheck|codeql) ;; *) usage ;; esac
case $PROGRAM in axtls|toybox|busybox|varbugs) ;; *) usage ;; esac
case $STRATEGY in product|transformation) ;; *) usage ;; esac

name="${TOOL}_${PROGRAM}_${STRATEGY}"
mkdir -p "$OUT"
results="$(cd "$OUT" && pwd)"
volume="sugarlyzer_${name}"
trap 'docker volume rm -f "$volume" >/dev/null' EXIT

args=(--program "$PROGRAM" --tool "$TOOL" --strategy "$STRATEGY")
if [[ $STRATEGY == "product" ]]; then
  args+=(--sample_size "$SAMPLES")
fi

[[ -n $JOBS ]] && args+=(--jobs "$JOBS")

phase() {
docker run --rm --pull=never -t \
  -v "$volume:/workspace" \
  -v "$results:/results" \
  "sugarlyzer-$1" --phase "$2" "${args[@]}"
}

{
  echo "== $name: build phase =="
  phase program build
  echo "== $name: analysis phase =="
  phase "$TOOL" analyze
  echo "== $name: done; result in $results =="
} 2>&1
