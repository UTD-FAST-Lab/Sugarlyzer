import argparse
import json
import sys
from collections import Counter
from pathlib import Path


def load(path):
    with open(path, "r", encoding="utf-8") as stream:
        data = json.load(stream)
    return data


def pick(*vals):
    for v in vals:
        if v is not None:
            return v
    return None


def key(d):
    oa = d.get("originalAlarm")
    lineNumber = oa.get("line")
    if d.get("lineInputFile") is not None:
        lines = d.get("lineInputFile")
        lineNumber = lines[0]

    return (
        oa.get("alarmType"),
        lineNumber,
        pick(d.get("originalFile"), oa.get("fileLocation")),
    )


def countAlarmTypes(k1, k2):
    print("\n\n\n\n")
    k1Count = Counter(k[0] for k in k1)
    k2Count = Counter(k[0] for k in k2)

    types = k1Count.keys() | k2Count.keys()
    w = max(len(t) for t in types)
    n = 6
    print(f"{'Type':>{w}} {'List1':>{n}} {'List2':>{n}}")
    for t in types:
        print(f"{t:<{w}} {k1Count[t]:>{n}} {k2Count[t]:>{n}}")


def main(argv):
    parser = argparse.ArgumentParser()
    parser.add_argument("r1", help="The file holding the alarm results for a run")
    parser.add_argument("r2", help="The file holding the alarm results for a run")

    args = parser.parse_args(argv)

    print(f"result file 1: {args.r1}")
    print(f"result file 2: {args.r2}")

    paths = [Path(args.r1), Path(args.r2)]
    missing = [str(x) for x in paths if not x.is_file()]
    if missing:
        print(f"Missing {', '.join(missing)}")
        return 2

    d1, d2 = load(paths[0]), load(paths[1])
    k1 = {key(d) for d in d1}
    k2 = {key(d) for d in d2}

    print(f"entries: {len(d1)} / {len(d2)}")
    print(f"unique keys: {len(k1)} / {len(k2)}")

    only_in_1 = sorted(k1 - k2, key=repr)
    only_in_2 = sorted(k2 - k1, key=repr)

    print(f"\n only in {paths[0]}: {len(only_in_1)}")
    for k in only_in_1:
        print("  ", k)
        for alarm in (a for a in d1 if key(a) == k):
            print(f"     {alarm['originalAlarm']['description']}")
    print(f"\n only in {paths[1]}: {len(only_in_2)}")
    for k in only_in_2:
        print("  ", k)
        for alarm in (a for a in d2 if key(a) == k):
            print(f"     {alarm['sanitizedDescription']}")
            print(f"     {alarm['originalAlarm']['line']}")

    countAlarmTypes(k1, k2)
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
