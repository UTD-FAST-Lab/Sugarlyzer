import argparse
import json
import sys
from pathlib import Path


def load(path):
    with open(path, "r", encoding="utf-8") as stream:
        data = json.load(stream)
    return data


def clean(d):
    oa = d.get("originalAlarm")
    fl = oa.get("fileLocation")
    if isinstance(fl, str):
        return {
            **d,
            "originalAlarm": {**oa, "fileLocation": fl.replace(".desugared", "")},
        }
    return d


def pick(*vals):
    for v in vals:
        if v is not None:
            return v
    return None


def key(d):
    oa = d.get("originalAlarm")
    return (
        oa.get("alarmType"),
        pick(d.get("sanitizedDescription"), oa.get("description")),
        pick(d.get("originalFile"), oa.get("fileLocation")),
    )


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
    k1 = {key(clean(d)) for d in d1}
    k2 = {key(clean(d)) for d in d2}

    print(f"entries: {len(d1)} / {len(d2)}")
    print(f"unique keys: {len(k1)} / {len(k2)}")

    only_in_1 = sorted(k1 - k2, key=repr)
    only_in_2 = sorted(k2 - k1, key=repr)

    print(f"\n only in {paths[0]}: {len(only_in_1)}")
    for k in only_in_1:
        print("  ", k)
    print(f"\n only in {paths[1]}: {len(only_in_2)}")
    for k in only_in_2:
        print("  ", k)

    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
