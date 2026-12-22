"""Fit a compact movement profile from one demonstration and validate on a separate session.
Reads camera telemetry locally. The saved model contains only aggregate statistics.
"""
import argparse
import gzip
import json
import math
import os
from pathlib import Path
from statistics import median, quantiles

EDGES = [5, 10, 20, 35, 55, 80, 110, 150, 195]
KNOTS = 12


def bucket(degrees):
    return next(i for i, size in enumerate(EDGES) if degrees <= size)


def strokes(root):
    # Isolated aimed turns, separated by a quiet interval. Reject capture
    # gaps, mixed screens, clip discontinuities and non-first-person views.
    segment, previous, last = [], None, None
    for part in sorted((root / "data").glob("*.jsonl.gz")):
        with gzip.open(part) as stream:
            for raw in stream:
                if b'"t":"frame"' not in raw:
                    continue
                row = json.loads(raw)
                if (row["view"] != "world" or row["pov"] != "FIRST_PERSON" or row["spyglass"]
                        or row["smoothCamera"] or row["f3"]):
                    segment, previous = [], None
                    continue
                at = row["us"] * 1e-6
                frame = (at, row["yaw"], row["pitch"], row["leg"])
                if previous is not None and 0 < at - previous[0] <= .05 and previous[3] == frame[3]:
                    dy = frame[1] - previous[1]
                    dp = frame[2] - previous[2]
                    if abs(dy) > 60 or abs(dp) > 60:
                        segment = []
                    elif math.hypot(dy, dp) >= .11:
                        if not segment:
                            segment = [previous]
                        segment.append(frame)
                        last = at
                    elif segment and at - last > .075:
                        if len(segment) >= 6:
                            yield segment
                        segment = []
                else:
                    segment = []
                previous = frame


def feature(turn):
    start, yaw, pitch, _ = turn[0]
    duration = turn[-1][0] - start
    x, y = turn[-1][1] - yaw, turn[-1][2] - pitch
    arc = math.hypot(x, y)
    if not (.045 <= duration <= 1.2 and 2 <= arc <= EDGES[-1]):
        return
    path = sum(math.hypot(b[1]-a[1], b[2]-a[2]) for a, b in zip(turn, turn[1:]))
    if arc < path * .85:
        return
    progress, bend = [0], [0]
    cursor = 1
    for i in range(1, KNOTS):
        t = start + i * duration / KNOTS
        while cursor + 1 < len(turn) and t > turn[cursor][0]:
            cursor += 1
        a, b = turn[cursor-1], turn[cursor]
        f = (t-a[0])/(b[0]-a[0])
        dx = a[1]+(b[1]-a[1])*f-yaw
        dy = a[2]+(b[2]-a[2])*f-pitch
        progress.append((x*dx+y*dy)/(arc*arc))
        bend.append((x*dy-y*dx)/(arc*arc) * (-1 if x < 0 else 1))
    return arc, duration, progress+[1], bend+[0], abs(y) > abs(x)


def fit(rows):
    groups = []
    for vertical in [False, True]:
        for i, maximum in enumerate(EDGES):
            band = [r for r in rows if bucket(r[0]) == i]
            examples = [r for r in band if r[4] == vertical]
            if len(examples) < 30:
                examples = band
            if len(examples) < 16:
                raise ValueError(f"Too few examples in the {maximum} degree band")
            seconds = quantiles([r[1] for r in examples], n=4)
            mean = lambda col, k: round(median(r[col][k] for r in examples), 5)
            curve = [max(0, min(1, mean(2,k))) for k in range(KNOTS+1)]
            for j in range(1, len(curve)):
                curve[j] = max(curve[j-1], curve[j])
            groups.append(dict(vertical=vertical, maximum=maximum, examples=len(examples),
                               seconds=[round(n,5) for n in seconds], progress=curve,
                               bend=[max(-.15,min(.15,mean(3,k))) for k in range(KNOTS+1)]))
    return groups


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("train", type=Path)
    parser.add_argument("holdout", type=Path)
    parser.add_argument("output", type=Path)
    args = parser.parse_args()
    if args.train.samefile(args.holdout):
        raise ValueError("An independent held-out recording is required")
    train, test = ([r for t in strokes(path) if (r := feature(t))] for path in (args.train, args.holdout))
    groups = fit(train)
    def score(feature):
        arc, duration, trace, bend, vertical = feature
        g = groups[int(vertical)*len(EDGES)+bucket(arc)]
        return [abs(duration-(.074+.028*math.sqrt(arc))), abs(duration-g["seconds"][1]),
                sum(abs(a-b) for a,b in zip(trace,g["progress"])) / len(trace)]
    if not test:
        raise ValueError("No validation data")
    errors = list(zip(*(score(r) for r in test)))
    print(json.dumps(dict(training=len(train),holdout=len(test),
                          meanErrors=[round(sum(a)/len(a),5) for a in errors])))
    for g in groups:
        print(g["vertical"],g["maximum"],g["examples"],g["seconds"])
    with args.output.open("x") as handle:
        os.chmod(args.output,0o600)
        json.dump({"version":1,"bands":groups},handle,allow_nan=False)


if __name__ == "__main__":
    main()
